// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.registry;

import static dev.vertique.workflow.postgresql.registry.DefinitionScenario.await;
import static dev.vertique.workflow.postgresql.registry.DefinitionScenario.failureOf;
import static dev.vertique.workflow.postgresql.registry.DefinitionScenario.source;
import static dev.vertique.workflow.registry.store.WorkflowScopes.DEFAULT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityContexts;
import dev.vertique.security.SystemIdentities;
import dev.vertique.workflow.definition.parser.DocumentFormat;
import dev.vertique.workflow.definition.parser.WorkflowDefinitionParseException;
import dev.vertique.workflow.definition.source.DefinitionResource;
import dev.vertique.workflow.definition.validator.Violation;
import dev.vertique.workflow.definition.validator.WorkflowDefinitionLoadException;
import dev.vertique.workflow.exception.WorkflowDefinitionLifecycleException;
import dev.vertique.workflow.ops.CorrelatedSignalReceipt;
import dev.vertique.workflow.ops.SignalProvenance;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.postgresql.registry.DefinitionScenario.Boot;
import dev.vertique.workflow.postgresql.registry.DocumentExtensionGraph.Lot;
import dev.vertique.workflow.postgresql.registry.DocumentExtensionGraph.Receipt;
import dev.vertique.workflow.postgresql.registry.DocumentExtensionGraph.Worker;
import dev.vertique.workflow.postgresql.registry.ManagedDefinitionDatabase.AppComponent;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.DefinitionKind;
import dev.vertique.workflow.registry.store.DefinitionProvenance;
import dev.vertique.workflow.registry.store.DefinitionStatus;
import dev.vertique.workflow.registry.store.ReconcileOutcome;
import dev.vertique.workflow.registry.store.WorkflowDefinitionDocument;
import dev.vertique.workflow.registry.store.WorkflowDefinitionRecord;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.json.Json;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Rebuild stored document plans on independent workers and resume their original PostgreSQL pins. */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class DocumentExtensionIT {
    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("workflow_document_extension_it")
            .withMigration("classpath:db/migration/workflow");

    private static final DefinitionKey EAST = new DefinitionKey("east", "cooling", 1);
    private static final DefinitionKey CANDIDATE = new DefinitionKey("east", "another-hold", 1);
    private static final Instant LOADED = Instant.parse("2026-10-21T12:00:00Z");
    private DefinitionScenario scenario;
    private Vertx vertx;

    @BeforeEach
    void open(Vertx vertx) {
        this.vertx = vertx;
        scenario = new DefinitionScenario(vertx, db);
        scenario.ownRows(EAST.definitionId(), CANDIDATE.definitionId());
    }

    @AfterEach
    void close() {
        if (scenario != null) scenario.close();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(DocumentFormat.class)
    @DisplayName("A cold worker resumes the hold with only the owning scope's exact adapter")
    void restartWithExactBinding(DocumentFormat format) {
        var writer = new DocumentExtensionGraph(true);
        var first = boot(writer);
        String text = hold(format);
        String hash = publish(first.app(), text, format);
        var id = start(first.app(), EAST, true);
        assertPin(id, EAST, hash, "cool", "WAITING", true);
        assertSource(first.app(), EAST, hash, text, format);
        assertOnlyEastV1(writer);
        first.close();

        var reader = new DocumentExtensionGraph(true);
        var second = boot(reader);
        assertThat(reader.eastV1).hasValue(0);
        resume(second.app(), id);

        assertOnlyEastV1(reader);
        assertPin(id, EAST, hash, "pack", "COMPLETED", true);
        assertSource(second.app(), EAST, hash, text, format);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(DocumentFormat.class)
    @DisplayName("A missing grant releases the publication claim and leaves an independent pin resumable")
    void refuseMissingBinding(DocumentFormat format) {
        var first = boot(new DocumentExtensionGraph(true));
        String text = hold(format);
        String hash = publish(first.app(), text, format);
        var id = start(first.app(), EAST, true);
        assertPin(id, EAST, hash, "cool", "WAITING", true);
        String candidate = text.replaceFirst("cooling", CANDIDATE.definitionId());
        String candidateHash = load(first.app(), candidate, format);
        first.close();

        var incompatible = new DocumentExtensionGraph(false);
        var second = boot(incompatible);
        assertViolation(failureOf(second.app().definitionService().publish(CANDIDATE)), "EXTENSION_UNAVAILABLE");
        var row = scenario.stored("east", CANDIDATE.definitionId(), 1);
        assertThat(row.status()).isEqualTo("CANDIDATE");
        assertThat(row.publishToken()).isNull();
        assertSource(second.app(), CANDIDATE, candidateHash, candidate, format);
        assertViolation(failureOf(second.app().workflowRegistry().load(EAST)), "EXTENSION_UNAVAILABLE");
        assertThat(incompatible.eastV2).hasValue(0);
        assertThat(incompatible.defaultV1).hasValue(0);
        assertPin(id, EAST, hash, "cool", "WAITING", true);
        assertSource(second.app(), EAST, hash, text, format);
        second.close();

        var compatible = new DocumentExtensionGraph(true);
        var third = boot(compatible);
        resume(third.app(), id);
        assertOnlyEastV1(compatible);
        assertPin(id, EAST, hash, "pack", "COMPLETED", true);
        await(third.app().definitionService().publish(CANDIDATE));
        assertThat(scenario.stored("east", CANDIDATE.definitionId(), 1).status())
                .isEqualTo("AVAILABLE");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(DocumentFormat.class)
    @DisplayName("The restored inventory wait resolves a catalogued receipt and runs its typed reducer")
    void restoreCataloguedReply(DocumentFormat format) {
        var writer = new DocumentExtensionGraph(true);
        var first = boot(writer);
        String text = inventory(format);
        String hash = publish(first.app(), text, format);
        var id = start(first.app(), EAST, false);
        assertPin(id, EAST, hash, "cool.reply", "WAITING", false);
        var stored = assertSource(first.app(), EAST, hash, text, format);
        assertThat(stored.nameBinding()).containsEntry(Receipt.class.getName(), "inventory.receipt");
        UUID waitId = await(scenario.admin()
                        .preparedQuery(
                                "SELECT wait_id FROM workflow_signal_waits WHERE instance_id=$1 AND step_id='cool.reply'")
                        .execute(Tuple.of(id.value())))
                .iterator()
                .next()
                .getUUID("wait_id");
        first.close();

        var reader = new DocumentExtensionGraph(true);
        var second = boot(reader);
        var app = (Worker) second.app();
        var restored = await(app.workflowRegistry().load(EAST));
        assertThat(restored.plan().planHash()).isEqualTo(hash);
        var wait = (WaitSignalNode) restored.nodeById().get("cool.reply");
        assertThat(wait.payloadTypeName()).isEqualTo("inventory.receipt");
        assertThat(restored.signalPayloadTypes().get(wait.signalName())).isEqualTo(Receipt.class);
        assertThat(assertSource(app, EAST, hash, text, format).nameBinding()).isEqualTo(stored.nameBinding());

        reply(app, id, waitId);

        assertThat(writer.reductions).hasValue(0);
        assertThat(reader.reductions).hasValue(1);
        assertPin(id, EAST, hash, "pack", "COMPLETED", true);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(DocumentFormat.class)
    @DisplayName("Only stored built-ins retain duplicate headers and a corrected package needs a new version")
    void replayStoredBuiltIns(DocumentFormat format) {
        String clean = document(format, """
                - {type: timer, id: cool, fireAt: PT30M, next: pack}
                """, """
                {"type":"timer","id":"cool","fireAt":"PT30M","next":"pack"}
                """);
        String original = format == DocumentFormat.YAML
                ? "definitionId: old\n" + clean
                : "{\"definitionId\":\"old\"," + clean.substring(1);
        var corrected = new DefinitionResource(clean.getBytes(UTF_8), format, source("package", LOADED));
        var legacy = new DefinitionResource(original.getBytes(UTF_8), format, corrected.metadata());
        refuseNewAdmissions(legacy);

        // Only the clean equivalent goes through the new compiler when creating the pre-existing rows.
        var packaged = new DefinitionKey(DEFAULT, "cooling", 1);
        var seed = boot(new DocumentExtensionGraph(true));
        var candidate = seedLegacy(seed.app(), EAST, corrected, original, DefinitionStatus.CANDIDATE);
        var deployed = seedLegacy(seed.app(), packaged, corrected, original, DefinitionStatus.AVAILABLE);
        seed.close();

        var publisher = boot(new DocumentExtensionGraph(true));
        var service = publisher.app().definitionService();
        await(service.publish(EAST));
        assertLegacy(publisher.app(), candidate, original, format, DefinitionStatus.AVAILABLE);
        await(service.deprecate(EAST));
        assertLegacy(publisher.app(), candidate, original, format, DefinitionStatus.DEPRECATED);
        await(service.retire(EAST));
        assertLegacy(publisher.app(), candidate, original, format, DefinitionStatus.RETIRED);
        await(service.reinstate(EAST));
        assertLegacy(publisher.app(), candidate, original, format, DefinitionStatus.AVAILABLE);
        await(service.activate("east", "cooling", "east", 1));
        publisher.close();

        var reader = boot(new DocumentExtensionGraph(true));
        var eastPin = start(reader.app(), EAST, true);
        assertPin(eastPin, EAST, candidate.planHash(), "cool", "WAITING", true);
        resume(reader.app(), eastPin);
        assertPin(eastPin, EAST, candidate.planHash(), "pack", "COMPLETED", true);
        assertLegacy(reader.app(), candidate, original, format, DefinitionStatus.AVAILABLE);
        var oldPin = start(reader.app(), packaged, false);
        assertPin(oldPin, packaged, deployed.planHash(), "cool", "WAITING", false);
        assertLegacy(reader.app(), deployed, original, format, DefinitionStatus.AVAILABLE);
        reader.close();

        var drift = scenario.attemptOf(pool -> new DocumentExtensionGraph(true).build(vertx, pool, corrected));
        assertThat(drift.failure()).isInstanceOfSatisfying(WorkflowDefinitionLifecycleException.class, failure -> {
            assertThat(failure.reason()).isEqualTo(WorkflowDefinitionLifecycleException.Reason.DRIFT);
            assertThat(failure.key()).isEqualTo(packaged);
            assertThat(failure.getMessage()).contains("equal plan hash", deployed.planHash());
        });
        drift.close();

        String next = format == DocumentFormat.YAML
                ? clean.replace("definitionVersion: 1", "definitionVersion: 2\nactivateOnDeploy: false")
                : clean.replace("\"definitionVersion\":1", "\"definitionVersion\":2,\"activateOnDeploy\":false");
        var replacement = new DefinitionResource(next.getBytes(UTF_8), format, source("package-v2", LOADED));
        var upgraded = scenario.nodeOf(pool -> new DocumentExtensionGraph(true).build(vertx, pool, replacement));
        var v2 = scenario.stored("cooling", 2);
        assertThat(v2.status()).isEqualTo("AVAILABLE");
        assertThat(v2.document()).isEqualTo(next);
        assertThat(await(upgraded.app().definitionService().activations(Set.of(DEFAULT))))
                .singleElement()
                .satisfies(active -> {
                    assertThat(active.definitionId()).isEqualTo("cooling");
                    assertThat(active.version()).isEqualTo(1);
                });
        resume(upgraded.app(), oldPin);
        assertPin(oldPin, packaged, deployed.planHash(), "pack", "COMPLETED", false);
        assertLegacy(upgraded.app(), deployed, original, format, DefinitionStatus.AVAILABLE);
    }

    private void refuseNewAdmissions(DefinitionResource legacy) {
        var submitter = boot(new DocumentExtensionGraph(true));
        assertThat(failureOf(submitter
                        .app()
                        .definitionService()
                        .load(DEFAULT, legacy.content(), legacy.format(), legacy.metadata())))
                .isInstanceOf(WorkflowDefinitionParseException.class);
        submitter.close();
        var rejected = scenario.attemptOf(pool -> new DocumentExtensionGraph(true).build(vertx, pool, legacy));
        assertViolation(rejected.failure(), "DOCUMENT_PARSE_FAILURE");
        rejected.close();
        assertThat(scenario.rowCount("cooling")).isZero();
        assertThat(scenario.rowCount("old")).isZero();
    }

    private static WorkflowDefinitionRecord seedLegacy(
            AppComponent app,
            DefinitionKey key,
            DefinitionResource corrected,
            String original,
            DefinitionStatus status) {
        var pipeline = app.definitionPipeline();
        var clean = pipeline.loadScoped(key.scopeKey(), corrected, null);
        var binding = pipeline.nameBinding(clean.definition());
        assertThat(binding).containsEntry(Lot.class.getName(), "lot");
        var record = new WorkflowDefinitionRecord(
                key,
                DefinitionKind.DOCUMENT,
                clean.contractName(),
                clean.stateTypeName(),
                clean.planHash(),
                status,
                new DefinitionProvenance(
                        "digest-test", "memory:package", "revision-package", "test-suite", null, LOADED),
                corrected.format().name(),
                LOADED,
                LOADED,
                binding,
                null);
        var document =
                new WorkflowDefinitionDocument(key, original, corrected.format().name());
        var store = app.definitionRegistryStore();
        if (status == DefinitionStatus.CANDIDATE) {
            await(store.insertCandidate(record, document));
        } else {
            assertThat(await(store.upsertDocument(record, document, true)))
                    .isEqualTo(ReconcileOutcome.INSERTED_AND_ACTIVATED);
        }
        assertLegacy(app, record, original, corrected.format(), status);
        return record;
    }

    private static void assertLegacy(
            AppComponent app,
            WorkflowDefinitionRecord expected,
            String original,
            DocumentFormat format,
            DefinitionStatus status) {
        var stored = assertSource(app, expected.key(), expected.planHash(), original, format);
        assertThat(stored.nameBinding()).isEqualTo(expected.nameBinding());
        assertThat(stored.status()).isEqualTo(status);
    }

    private Boot boot(DocumentExtensionGraph graph) {
        return scenario.nodeOf(pool -> graph.build(vertx, pool));
    }

    private static String load(AppComponent app, String text, DocumentFormat format) {
        return await(app.definitionService().load("east", text.getBytes(UTF_8), format, source("default", LOADED)))
                .planHash();
    }

    private static String publish(AppComponent app, String text, DocumentFormat format) {
        String hash = load(app, text, format);
        await(app.definitionService().publish(EAST));
        await(app.definitionService().activate("east", "cooling", "east", 1));
        return hash;
    }

    private static WorkflowInstanceId start(AppComponent app, DefinitionKey key, boolean intact) {
        var id = await(app.workflowOperations()
                .start(new StartCommand(
                        key.definitionId(),
                        "warehouse",
                        new Lot(intact),
                        UUID.randomUUID().toString(),
                        null,
                        null,
                        null,
                        key.scopeKey(),
                        null)));
        await(app.executionProbe().awaitIdle(id, Duration.ofSeconds(5)));
        return id;
    }

    private void resume(AppComponent app, WorkflowInstanceId id) {
        // Make the scheduled timer and its command due together, before the executor can see either change.
        var due = await(scenario.admin().preparedQuery("""
                WITH due AS (
                    UPDATE workflow_timers SET fire_at=now()
                    WHERE workflow_id=$1 AND purpose='STANDALONE' AND status='SCHEDULED'
                    RETURNING command_id, fire_at
                )
                UPDATE workflow_commands c SET fire_at=due.fire_at, available_at=due.fire_at
                FROM due WHERE c.id=due.command_id AND c.kind='TIMER'
                """).execute(Tuple.of(id.value())));
        assertThat(due.rowCount()).isOne();
        await(app.executionProbe().awaitIdle(id, Duration.ofSeconds(5)));
    }

    private void reply(Worker app, WorkflowInstanceId id, UUID waitId) {
        Promise<CorrelatedSignalReceipt> recorded = Promise.promise();
        var context = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        context.runOnContext(ignored -> {
            var scope = app.contextHolder()
                    .bind(
                            SecurityContext.class,
                            SecurityContexts.unauthenticated(SystemIdentities.internal("outbox reply")));
            try {
                app.pool()
                        .withTransaction(tx -> app.replies()
                                .signalWait(
                                        id, waitId, new Receipt(true), SignalProvenance.outbox("inventory", 7L), tx))
                        .onComplete(result -> {
                            scope.close();
                            recorded.handle(result);
                        });
            } catch (Throwable failure) {
                scope.close();
                recorded.tryFail(failure);
            }
        });
        assertThat(await(recorded.future()).outcome()).isEqualTo(CorrelatedSignalReceipt.Outcome.RECORDED);
        await(app.executionProbe().awaitIdle(id, Duration.ofSeconds(5)));
    }

    private void assertPin(
            WorkflowInstanceId id, DefinitionKey key, String hash, String step, String status, boolean intact) {
        Row row = await(scenario.admin()
                        .preparedQuery("SELECT * FROM workflow_instances WHERE id=$1")
                        .execute(Tuple.of(id.value())))
                .iterator()
                .next();
        assertThat(row.getString("definition_scope_key")).isEqualTo(key.scopeKey());
        assertThat(row.getString("definition_id")).isEqualTo(key.definitionId());
        assertThat(row.getLong("definition_version")).isEqualTo(key.definitionVersion());
        assertThat(row.getString("plan_hash")).isEqualTo(hash);
        assertThat(row.getString("current_step_id")).isEqualTo(step);
        assertThat(row.getString("status")).isEqualTo(status);
        assertThat(Json.decodeValue(row.getValue("state_json").toString(), Lot.class))
                .isEqualTo(new Lot(intact));
    }

    private static WorkflowDefinitionRecord assertSource(
            AppComponent app, DefinitionKey key, String hash, String text, DocumentFormat format) {
        var store = app.definitionRegistryStore();
        var stored = await(store.find(key)).orElseThrow();
        assertThat(stored.key()).isEqualTo(key);
        assertThat(stored.planHash()).isEqualTo(hash);
        assertThat(await(store.findDocument(key))).contains(new WorkflowDefinitionDocument(key, text, format.name()));
        return stored;
    }

    private static void assertOnlyEastV1(DocumentExtensionGraph graph) {
        assertThat(graph.eastV1.get()).isPositive();
        assertThat(graph.eastV2).hasValue(0);
        assertThat(graph.defaultV1).hasValue(0);
    }

    private static void assertViolation(Throwable failure, String code) {
        assertThat(failure).isInstanceOfSatisfying(WorkflowDefinitionLoadException.class, rejected -> assertThat(
                        rejected.violations().toList())
                .extracting(Violation::code)
                .containsExactly(code));
    }

    private static String hold(DocumentFormat format) {
        return document(format, """
                - type: extension
                  id: cool
                  kind: warehouse.cooling-hold
                  version: 1
                  inputs: {holdMs: 1800000}
                  exits: {release: pack, quarantine: isolate}
                - {type: fail, id: isolate, errorType: BrokenSeal, messageFactory: lot.broken}
                """, """
                {"type":"extension","id":"cool","kind":"warehouse.cooling-hold","version":1,
                 "inputs":{"holdMs":1800000},"exits":{"release":"pack","quarantine":"isolate"}},
                {"type":"fail","id":"isolate","errorType":"BrokenSeal","messageFactory":"lot.broken"}
                """);
    }

    private static String inventory(DocumentFormat format) {
        return document(format, """
                - type: extension
                  id: cool
                  kind: warehouse.check
                  version: 1
                  inputs: {}
                  exits: {done: pack}
                """, """
                {"type":"extension","id":"cool","kind":"warehouse.check","version":1,"inputs":{},"exits":{"done":"pack"}}
                """);
    }

    private static String document(DocumentFormat format, String yamlSteps, String jsonSteps) {
        return switch (format) {
            case YAML -> """
                    definitionId: cooling
                    definitionVersion: 1
                    stateType: lot
                    contract: warehouse
                    startPayloadType: lot
                    initialStateMapper: lot.identity
                    initialStep: cool
                    steps:
                    %s- {type: complete, id: pack}
                    """.formatted(yamlSteps);
            case JSON -> """
                    {"definitionId":"cooling","definitionVersion":1,"stateType":"lot","contract":"warehouse",
                     "startPayloadType":"lot","initialStateMapper":"lot.identity","initialStep":"cool",
                     "steps":[%s,{"type":"complete","id":"pack"}]}
                    """.formatted(jsonSteps);
        };
    }
}
