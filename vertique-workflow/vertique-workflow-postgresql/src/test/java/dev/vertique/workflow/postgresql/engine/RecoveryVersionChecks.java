// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.migration.WorkflowMigrationHandler;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.plan.CompleteNode;
import dev.vertique.workflow.plan.ServiceDispatchNode;
import dev.vertique.workflow.plan.TimerSpec;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.plan.WorkflowNode;
import dev.vertique.workflow.plan.WorkflowPlan;
import dev.vertique.workflow.registry.CallbackId;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import dev.vertique.workflow.types.DefaultWorkflowTypeNames;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.assertj.core.api.SoftAssertions;

/**
 * Version identity under replay: what a plan hash is made of, and what a stored pin does when a node rebuilds or
 * drifts.
 *
 * <p>The first part needs no database. The archived ordinary plan, and a bounded plan, are rebuilt from their
 * definitions and written again as the stream of length-prefixed fields the hash covers, by code of this class that
 * shares nothing with the builder. The hash of that stream must be the hash the plan carries and, for the archived
 * ordinary plan and for the bounded plan, the literal written down here. Varying one component of the bounded call at
 * a time (the resolver id, the elapsed step, the reply budget, one reply route, the version) must each change the
 * identity, while a change of body alone must not.
 *
 * <p>The second part runs real nodes. Two versions of a bounded definition are pinned by two visits; a node that is
 * rebuilt over the same database resumes both on their own version and leaves the stored hashes as they were. A visit
 * whose pin names a hash that no plan of the node has cannot execute: its recorded reply stays unapplied, no reducer
 * runs, and the visit completes once the pin is whole again. A node whose code compiles to another hash than the one
 * pinned by a visit that is still waiting is refused at startup and changes nothing.
 */
final class RecoveryVersionChecks {

    /** The tag the bounded call writes after its dispatch successor. */
    private static final String TRAILER_TAG = "workflow-call-before-v1";

    /** The hash of the bounded definition of version 1 with its long reply budget of ten minutes, written down once; the budget is part of the hash. */
    static final String BOUNDED_HASH = "c1d4a720f73edb7d660db87fc9ee53da0b07f90cc7d0f43f28d14ca0d1db489d";

    private static final Duration AMPLE = Duration.ofHours(1);

    private RecoveryVersionChecks() {}

    /**
     * Runs the identity checks and the node checks.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void replayScopedVersions(Vertx vertx, PostgresContainer db) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        archivedOrdinaryPlan(softly);
        boundedIdentity(softly);
        resumeOnTheirOwnVersion(vertx, db, softly);
        AdmissionRig.reset(db);
        refuseDriftedPin(vertx, db, softly);
        softly.assertAll();
    }

    // --- The archived ordinary plan ---

    private static void archivedOrdinaryPlan(SoftAssertions softly) {
        // Given the ordinary call as it was archived, rebuilt twice from its definition
        WorkflowPlan first = ParcelFixture.compile();
        WorkflowPlan second = ParcelFixture.compile();

        // Then its hash is the archived literal, its bytes hash to it, and they carry no trace of a bounded call
        softly.assertThat(first.planHash())
                .as("archived ordinary plan: the hash of the rebuilt plan")
                .isEqualTo(ParcelFixture.PLAN_HASH);
        softly.assertThat(ParcelFixture.describe(first))
                .as("archived ordinary plan: the graph of the rebuilt plan")
                .isEqualTo(ParcelFixture.PLAN_GRAPH);
        byte[] bytes = canonical(first);
        softly.assertThat(sha256(bytes))
                .as("archived ordinary plan: the hash of the bytes written independently")
                .isEqualTo(ParcelFixture.PLAN_HASH);
        softly.assertThat(contains(bytes, TRAILER_TAG))
                .as("archived ordinary plan: an ordinary call writes no bounded trailer")
                .isFalse();
        softly.assertThat(second.planHash())
                .as("archived ordinary plan: a second rebuild")
                .isEqualTo(first.planHash());
        softly.assertThat(canonical(second))
                .as("archived ordinary plan: the bytes of a second rebuild")
                .isEqualTo(bytes);
    }

    // --- The identity of a bounded call ---

    private static void boundedIdentity(SoftAssertions softly) {
        // Given the bounded call, and one variation of one component at a time
        RecoveryGraph.Reducers reducers = new RecoveryGraph.Reducers();
        WorkflowPlan base = compile(call(reducers, 1, RecoveryGraph.LONG_BUDGET, "closed", "received"));
        Map<String, String> hashes = new LinkedHashMap<>();
        hashes.put("base", base.planHash());
        hashes.put(
                "another elapsed step",
                compile(call(reducers, 1, RecoveryGraph.LONG_BUDGET, "unavailable", "received"))
                        .planHash());
        hashes.put(
                "another reply budget",
                compile(call(reducers, 1, RecoveryGraph.SHORT_BUDGET, "closed", "received"))
                        .planHash());
        hashes.put(
                "another reply route",
                compile(call(reducers, 1, RecoveryGraph.LONG_BUDGET, "closed", "delivered"))
                        .planHash());
        hashes.put(
                "another resolver id",
                WorkflowBuilder.computePlanHashForTesting(withDeadline(
                        base, new ServiceDispatchNode.Deadline(new CallbackId("probe.otherResolver"), "closed"))));
        hashes.put(
                "another version",
                compile(call(reducers, 2, RecoveryGraph.LONG_BUDGET, "closed", "received"))
                        .planHash());
        hashes.put(
                "no cutoff",
                compile(new RecoveryGraph.Call(RecoveryGraph.BOUNDED_LONG, RecoveryGraph.LONG_BUDGET, false, reducers))
                        .planHash());

        // Then each variation changes the identity, the base is the literal, and its own bytes hash to it
        hashes.forEach((name, hash) -> {
            if (!"base".equals(name)) {
                softly.assertThat(hash)
                        .as("bounded identity: varying only %s", name)
                        .isNotEqualTo(base.planHash());
            }
        });
        softly.assertThat(Set.copyOf(hashes.values()))
                .as("bounded identity: no two of %s share a hash", hashes.keySet())
                .hasSize(hashes.size());
        softly.assertThat(base.planHash())
                .as("bounded identity: the hash of the bounded definition")
                .isEqualTo(BOUNDED_HASH);
        softly.assertThat(WorkflowBuilder.computePlanHashForTesting(base))
                .as("bounded identity: the hash the test seam recomputes")
                .isEqualTo(base.planHash());
        byte[] bytes = canonical(base);
        softly.assertThat(sha256(bytes))
                .as("bounded identity: the hash of the bytes written independently")
                .isEqualTo(base.planHash());
        softly.assertThat(contains(bytes, TRAILER_TAG))
                .as("bounded identity: the bounded call writes its trailer")
                .isTrue();
        softly.assertThat(canonical(compile(call(reducers, 1, RecoveryGraph.LONG_BUDGET, "closed", "received"))))
                .as("bounded identity: the bytes of a rebuild")
                .isEqualTo(bytes);

        // And a change of body alone is invisible to the identity, so only a new version tells it apart
        WorkflowPlan bodyOnly = compile(call(reducers, 1, RecoveryGraph.LONG_BUDGET, "closed", "received")
                .withBody("-changed"));
        WorkflowPlan bodyOnlyNewVersion = compile(call(reducers, 2, RecoveryGraph.LONG_BUDGET, "closed", "received")
                .withBody("-changed"));
        softly.assertThat(bodyOnly.planHash())
                .as("body-only change: the same version keeps the same identity")
                .isEqualTo(base.planHash());
        softly.assertThat(bodyOnlyNewVersion.planHash())
                .as("body-only change: a new version has another identity")
                .isNotEqualTo(base.planHash());
    }

    private static RecoveryGraph.Call call(
            RecoveryGraph.Reducers reducers, long version, Duration budget, String elapsedStep, String receivedStep) {
        return new RecoveryGraph.Call(
                RecoveryGraph.BOUNDED_LONG, version, budget, true, reducers, elapsedStep, receivedStep);
    }

    private static WorkflowPlan compile(WorkflowDefinition<?, ?> definition) {
        DefaultWorkflowRegistry registry = new DefaultWorkflowRegistry(null, Set.of(), new DefaultWorkflowTypeNames());
        registry.register(definition);
        return registry.resolve(new DefinitionKey(
                        WorkflowScopes.DEFAULT, definition.definitionId(), definition.definitionVersion()))
                .plan();
    }

    private static WorkflowPlan withDeadline(WorkflowPlan plan, ServiceDispatchNode.Deadline deadline) {
        List<WorkflowNode> nodes = new ArrayList<>(plan.nodes());
        for (int index = 0; index < nodes.size(); index++) {
            if (nodes.get(index) instanceof ServiceDispatchNode dispatch) {
                nodes.set(
                        index,
                        new ServiceDispatchNode(
                                dispatch.stepId(),
                                dispatch.targetId(),
                                dispatch.payloadCallbackId(),
                                dispatch.compensationStepId(),
                                dispatch.nextStepId(),
                                deadline));
            }
        }
        return new WorkflowPlan(
                plan.definitionId(),
                plan.definitionVersion(),
                "",
                plan.stateTypeName(),
                plan.initialStepId(),
                nodes,
                plan.subjectResolverCallbackId());
    }

    // --- The bytes the hash covers, written without the builder's code ---

    /**
     * The stream of length-prefixed UTF-8 fields the identity covers, for the shapes the proofs use: dispatch, reply
     * wait with a relative timeout and completion. The bounded trailer follows the dispatch successor, and only a call
     * with a bound has one.
     */
    private static byte[] canonical(WorkflowPlan plan) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        field(out, plan.definitionId());
        field(out, Long.toString(plan.definitionVersion()));
        field(out, plan.stateTypeName());
        field(out, plan.initialStepId());
        for (WorkflowNode node : plan.nodes()) {
            field(out, node.getClass().getSimpleName());
            field(out, node.stepId());
            switch (node) {
                case ServiceDispatchNode dispatch -> {
                    field(out, dispatch.targetId());
                    field(out, dispatch.payloadCallbackId().value());
                    field(out, dispatch.compensationStepId() == null ? "" : dispatch.compensationStepId());
                    field(out, dispatch.nextStepId());
                    if (dispatch.deadline() != null) {
                        field(out, TRAILER_TAG);
                        field(out, dispatch.deadline().resolver().value());
                        field(out, dispatch.deadline().elapsedStepId());
                    }
                }
                case WaitSignalNode wait -> {
                    field(out, wait.signalName());
                    field(out, wait.payloadTypeName());
                    field(out, wait.stateUpdaterCallbackId().value());
                    field(out, wait.nextStepId());
                    TimerSpec.After after = (TimerSpec.After) wait.timeout().timeout();
                    field(out, "After");
                    field(out, Long.toString(after.delay().getSeconds()));
                    field(out, Integer.toString(after.delay().getNano()));
                    field(out, wait.timeout().onTimeoutMutatorCallbackId().value());
                    field(out, wait.timeout().timeoutNextStepId());
                    field(out, "reply");
                    field(out, wait.reply().callStepId());
                    field(out, wait.reply().failureSignalName());
                    field(
                            out,
                            wait.reply().failureUpdaterCallbackId() == null
                                    ? ""
                                    : wait.reply().failureUpdaterCallbackId().value());
                    field(out, wait.reply().failureNextStepId());
                    field(out, Boolean.toString(wait.reply().completesLater()));
                }
                case CompleteNode ignored -> {
                    // A completion adds no field.
                }
                default -> throw new AssertionError("The independent writer does not describe " + node);
            }
        }
        return out.toByteArray();
    }

    private static void field(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeBytes(ByteBuffer.allocate(4).putInt(bytes.length).array());
        out.writeBytes(bytes);
    }

    private static boolean contains(byte[] bytes, String text) {
        return new String(bytes, StandardCharsets.ISO_8859_1)
                .contains(new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1));
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    // --- Two versions pinned, a node rebuilt ---

    /** What the node adds: a second version of the bounded definition with another reply route. */
    private static final RecoveryGraph.Variant SECOND_VERSION = new RecoveryGraph.Variant() {
        @Override
        public List<WorkflowDefinition<?, ?>> definitions(RecoveryGraph.Reducers reducers) {
            return List.of(call(reducers, 2, RecoveryGraph.LONG_BUDGET, "closed", "receivedV2"));
        }

        @Override
        public Set<WorkflowMigrationHandler<?, ?>> migrations() {
            return Set.of();
        }
    };

    private static void resumeOnTheirOwnVersion(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        WorkflowInstanceId first;
        WorkflowInstanceId second;
        String hashOfFirst;
        String hashOfSecond;
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L, SECOND_VERSION)) {
            // Given two visits, one pinned to each version, with their calls not yet delivered
            node.pauseRelay();
            first = node.startVersion(RecoveryGraph.BOUNDED_LONG, 1L, "version-one", node.ahead(AMPLE));
            second = node.startVersion(RecoveryGraph.BOUNDED_LONG, 2L, "version-two", node.ahead(AMPLE));
            AdmissionRig.until(
                    "both calls to be admitted", () -> node.outbox(first) != null && node.outbox(second) != null);

            // Then each pin is the scope, the id, the version and the hash of the stored version
            Row one = node.instance(first);
            Row two = node.instance(second);
            hashOfFirst = one.getString("plan_hash");
            hashOfSecond = two.getString("plan_hash");
            softly.assertThat(hashOfFirst)
                    .as("pinned versions: the hash version 1 is pinned to")
                    .isEqualTo(BOUNDED_HASH);
            softly.assertThat(hashOfSecond)
                    .as("pinned versions: version 2 is pinned to another hash")
                    .isNotEqualTo(hashOfFirst);
            softly.assertThat(List.of(
                            one.getString("definition_scope_key"),
                            one.getString("definition_id"),
                            String.valueOf(one.getLong("definition_version"))))
                    .as("pinned versions: the pin of the first visit")
                    .containsExactly("default", RecoveryGraph.BOUNDED_LONG, "1");
            softly.assertThat(List.of(
                            two.getString("definition_scope_key"),
                            two.getString("definition_id"),
                            String.valueOf(two.getLong("definition_version"))))
                    .as("pinned versions: the pin of the second visit")
                    .containsExactly("default", RecoveryGraph.BOUNDED_LONG, "2");
            softly.assertThat(storedHashes(node))
                    .as("pinned versions: the stored hash of each version is the hash it is pinned to")
                    .containsExactly(hashOfFirst, hashOfSecond);
        }

        // When the node is rebuilt over the same database and the calls are delivered
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L, SECOND_VERSION)) {
            softly.assertThat(storedHashes(node))
                    .as("rebuilt node: the stored hashes are not rewritten")
                    .containsExactly(hashOfFirst, hashOfSecond);
            AdmissionRig.until(
                    "both visits to complete",
                    () -> "COMPLETED".equals(node.status(first)) && "COMPLETED".equals(node.status(second)));

            // Then each visit completed on the plan it was pinned to, with its pin intact
            Row one = node.instance(first);
            Row two = node.instance(second);
            softly.assertThat(one.getString("current_step_id"))
                    .as("rebuilt node: version 1 ends on its own reply route")
                    .isEqualTo("received");
            softly.assertThat(two.getString("current_step_id"))
                    .as("rebuilt node: version 2 ends on its own reply route")
                    .isEqualTo("receivedV2");
            softly.assertThat(List.of(one.getString("plan_hash"), two.getString("plan_hash")))
                    .as("rebuilt node: the pins are unchanged")
                    .containsExactly(hashOfFirst, hashOfSecond);
            softly.assertThat(node.reducers().ran("version-one"))
                    .as("rebuilt node: the reply of version 1 applied once")
                    .containsExactly(RecoveryGraph.RAN_REPLY);
            softly.assertThat(node.reducers().ran("version-two"))
                    .as("rebuilt node: the reply of version 2 applied once")
                    .containsExactly(RecoveryGraph.RAN_REPLY);
        }
    }

    private static List<String> storedHashes(RecoveryNode node) {
        return node
                .rows(
                        "SELECT plan_hash FROM workflow_definitions WHERE scope_key = 'default' AND definition_id = $1"
                                + " ORDER BY definition_version",
                        RecoveryGraph.BOUNDED_LONG)
                .stream()
                .map(row -> row.getString("plan_hash"))
                .toList();
    }

    // --- A pin no plan of the node has ---

    private static final String DRIFTED = "deadbeef".repeat(8);

    private static void refuseDriftedPin(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        WorkflowInstanceId waiting;
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
            // Given a visit whose call is admitted and whose pin names a hash that no plan of the node has
            node.pauseRelay();
            WorkflowInstanceId drifted = node.start(RecoveryGraph.BOUNDED_LONG, "drifted", node.ahead(AMPLE));
            waiting = node.start(RecoveryGraph.BOUNDED_LONG, "waiting", node.ahead(AMPLE));
            AdmissionRig.until(
                    "both calls to be admitted", () -> node.outbox(drifted) != null && node.outbox(waiting) != null);
            node.pauseExecutor();
            String original = node.instance(drifted).getString("plan_hash");
            node.exec("UPDATE workflow_instances SET plan_hash = $2 WHERE id = $1", drifted.value(), DRIFTED);

            // When its reply is recorded and the executor runs
            node.resumeRelay();
            AdmissionRig.until(
                    "the reply to be recorded", () -> node.signals(drifted).size() == 1);
            node.resumeExecutor();
            AdmissionRig.until("the intact visit to complete", () -> "COMPLETED".equals(node.status(waiting)));

            // Then the drifted visit did not execute: nothing applied, nothing completed, nothing written again
            softly.assertThat(node.status(drifted))
                    .as("drifted pin: the visit stays waiting")
                    .isEqualTo("WAITING");
            softly.assertThat(node.reducers().ran("drifted"))
                    .as("drifted pin: no reducer ran")
                    .isEmpty();
            softly.assertThat(node.signals(drifted).stream().map(row -> row.getString("state")))
                    .as("drifted pin: the recorded reply is not applied")
                    .doesNotContain("COMPLETE");
            softly.assertThat(node.outboxRows(drifted))
                    .as("drifted pin: no row was written again")
                    .hasSize(1);
            softly.assertThat(node.instance(drifted).getString("plan_hash"))
                    .as("drifted pin: the pin is not rewritten by a node that cannot run it")
                    .isEqualTo(DRIFTED);

            // And once the pin is whole again the reply is applied, once
            node.exec("UPDATE workflow_instances SET plan_hash = $2 WHERE id = $1", drifted.value(), original);
            node.exec(
                    "UPDATE workflow_commands SET available_at = NOW() WHERE workflow_id = $1 AND state IN"
                            + " ('PENDING','DEFERRED')",
                    drifted.value());
            untilDescribed(
                    node, drifted, "the repaired pin to be applied", () -> "COMPLETED".equals(node.status(drifted)));
            softly.assertThat(node.reducers().ran("drifted"))
                    .as("drifted pin: the reply applied once after the repair")
                    .containsExactly(RecoveryGraph.RAN_REPLY);
        }

        // Given a visit that is still waiting, pinned to a hash the code of the next node does not compile to
        WorkflowInstanceId stranded;
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
            node.pauseRelay();
            stranded = node.start(RecoveryGraph.BOUNDED_LONG, "stranded", node.ahead(AMPLE));
            AdmissionRig.until("the call to be admitted", () -> node.outbox(stranded) != null);
            node.exec(
                    "UPDATE workflow_definitions SET plan_hash = $2 WHERE scope_key = 'default' AND definition_id = $1"
                            + " AND definition_version = 1",
                    RecoveryGraph.BOUNDED_LONG,
                    DRIFTED);
            node.exec("UPDATE workflow_instances SET plan_hash = $2 WHERE id = $1", stranded.value(), DRIFTED);
        }

        // When another node starts with the code that compiles to the real hash
        Throwable refusal = null;
        try (RecoveryNode refused = new RecoveryNode(vertx, db, 10, 25_000L)) {
            softly.fail("drifted pin: a node started although a waiting visit is pinned to another hash");
        } catch (RuntimeException | Error failure) {
            refusal = failure;
        }

        // Then startup is refused for the drift, and nothing the visit holds is changed
        softly.assertThat(chain(refusal))
                .as("drifted pin: the refusal names the drift")
                .contains("DRIFT");
        softly.assertThat(read(
                        db,
                        "SELECT plan_hash FROM workflow_definitions WHERE definition_id = '"
                                + RecoveryGraph.BOUNDED_LONG + "' AND definition_version = 1"))
                .as("drifted pin: the stored hash is kept, never replaced under a waiting visit")
                .containsExactly(DRIFTED);
        softly.assertThat(read(db, "SELECT status FROM workflow_instances WHERE id = '" + stranded.value() + "'"))
                .as("drifted pin: the waiting visit is untouched")
                .containsExactly("WAITING");
    }

    private static List<String> read(PostgresContainer db, String sql) {
        List<String> values = new ArrayList<>();
        try (java.sql.Connection connection = ParcelFixture.connect(db);
                java.sql.Statement statement = connection.createStatement();
                java.sql.ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) values.add(rows.getString(1));
        } catch (java.sql.SQLException e) {
            throw new AssertionError("The database could not be read", e);
        }
        return values;
    }

    /** Waits on a database predicate and, when it never holds, reports the commands of the visit. */
    private static void untilDescribed(
            RecoveryNode node, WorkflowInstanceId id, String label, java.util.function.BooleanSupplier predicate) {
        try {
            AdmissionRig.until(label, predicate);
        } catch (AssertionError timeout) {
            String commands = node
                    .rows(
                            "SELECT kind, state, attempts, deferral_count, available_at, last_error FROM workflow_commands"
                                    + " WHERE workflow_id = $1 ORDER BY seq",
                            id.value())
                    .stream()
                    .map(Row::toJson)
                    .toList()
                    .toString();
            throw new AssertionError(timeout.getMessage() + "; status " + node.status(id) + "; commands " + commands);
        }
    }

    private static String chain(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable next = failure; next != null; next = next.getCause()) {
            text.append(next.getClass().getSimpleName())
                    .append(": ")
                    .append(next.getMessage())
                    .append('\n');
            for (Throwable suppressed : next.getSuppressed()) text.append(chain(suppressed));
        }
        return text.toString();
    }
}
