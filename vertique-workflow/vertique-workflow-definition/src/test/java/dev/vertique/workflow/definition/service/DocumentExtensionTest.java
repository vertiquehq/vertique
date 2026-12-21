// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.service;

import static dev.vertique.workflow.definition.service.ServiceTestHelpers.await;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.workflow.contract.WorkflowContract;
import dev.vertique.workflow.definition.callbacks.BranchResultReducerContributor;
import dev.vertique.workflow.definition.callbacks.FailMessageFactoryContributor;
import dev.vertique.workflow.definition.callbacks.NamedBranchResultReducer;
import dev.vertique.workflow.definition.callbacks.NamedFailMessageFactory;
import dev.vertique.workflow.definition.callbacks.NamedStartStateMapper;
import dev.vertique.workflow.definition.callbacks.NamedStateReducer;
import dev.vertique.workflow.definition.callbacks.StartStateMapperContributor;
import dev.vertique.workflow.definition.callbacks.StateReducerContributor;
import dev.vertique.workflow.definition.compiler.WorkflowDefinitionCompiler;
import dev.vertique.workflow.definition.di.WorkflowDefinitionModule;
import dev.vertique.workflow.definition.extension.ExtensionInput;
import dev.vertique.workflow.definition.extension.ScalarType;
import dev.vertique.workflow.definition.extension.WorkflowDocumentExtensionContributor;
import dev.vertique.workflow.definition.parser.DocumentFormat;
import dev.vertique.workflow.definition.parser.WorkflowDefinitionParseException;
import dev.vertique.workflow.definition.parser.WorkflowDefinitionParser;
import dev.vertique.workflow.definition.pipeline.CompiledDefinition;
import dev.vertique.workflow.definition.pipeline.WorkflowDefinitionPipeline;
import dev.vertique.workflow.definition.source.DefinitionResource;
import dev.vertique.workflow.definition.source.SourceMetadata;
import dev.vertique.workflow.definition.source.WorkflowDefinitionSource;
import dev.vertique.workflow.definition.validator.Violation;
import dev.vertique.workflow.definition.validator.WorkflowDefinitionDocumentValidator;
import dev.vertique.workflow.definition.validator.WorkflowDefinitionLoadException;
import dev.vertique.workflow.di.WorkflowCoreModule;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.dsl.WorkflowStep;
import dev.vertique.workflow.dsl.WorkflowStepContext;
import dev.vertique.workflow.engine.testsupport.InMemoryDefinitionRegistryModule;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.plan.CompleteNode;
import dev.vertique.workflow.plan.DecisionNode;
import dev.vertique.workflow.plan.FailNode;
import dev.vertique.workflow.plan.HumanTaskNode;
import dev.vertique.workflow.plan.ServiceDispatchNode;
import dev.vertique.workflow.plan.TimerNode;
import dev.vertique.workflow.plan.TimerSpec;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.RuntimeWorkflow;
import dev.vertique.workflow.registry.WorkflowRegistry;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.DefinitionStatus;
import dev.vertique.workflow.registry.store.WorkflowDefinitionDocument;
import dev.vertique.workflow.registry.store.WorkflowDefinitionRegistryStore;
import dev.vertique.workflow.types.DefaultWorkflowTypeNames;
import dev.vertique.workflow.types.WorkflowType;
import dev.vertique.workflow.types.WorkflowTypeCatalog;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry.Kind;
import dev.vertique.workflow.types.WorkflowTypeNames;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Checks that only scoped, validated document placements can emit native workflow steps. */
class DocumentExtensionTest {
    private static final String KIND = "warehouse.cooling-hold";
    private static final DefinitionKey KEY = new DefinitionKey("default", "cooling", 1);
    private static final SourceMetadata SOURCE =
            new SourceMetadata("default", "test://default", null, "default", null, Instant.EPOCH);
    private static final String HOLD = """
            {"type":"extension","id":"cool","kind":"warehouse.cooling-hold","version":1,
             "inputs":{"holdMs":1800000},"exits":{"release":"pack","quarantine":"isolate"}}
            """;
    private static final String PACK = """
            {"type":"complete","id":"pack"}
            """;
    private static final String FAIL = """
            {"type":"fail","id":"isolate","errorType":"BrokenSeal","messageFactory":"lot.broken"}
            """;
    private static final String COOLING = document(HOLD, PACK, FAIL);

    private static final String COOLING_YAML = """
            definitionId: cooling
            definitionVersion: 1
            stateType: lot
            contract: warehouse
            startPayloadType: lot
            initialStateMapper: lot.identity
            initialStep: cool
            steps:
              - type: extension
                id: cool
                kind: warehouse.cooling-hold
                version: 1
                inputs: {holdMs: 1800000}
                exits: {release: pack, quarantine: isolate}
              - {type: complete, id: pack}
              - {type: fail, id: isolate, errorType: BrokenSeal, messageFactory: lot.broken}
            """;

    private int translations;

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("Only the indexed service with matching scope, kind, version and state inserts a candidate")
    void enforceScope(DocumentFormat format) {
        Reader graph = reader(holdGrant());
        var candidate = submit(graph, "default", COOLING, format);
        var row = await(graph.store().find(KEY)).orElseThrow();
        assertThat(row.status()).isEqualTo(DefinitionStatus.CANDIDATE);
        assertThat(row.planHash()).isEqualTo(candidate.planHash());
        assertThat(await(graph.store().findDocument(KEY)))
                .contains(new WorkflowDefinitionDocument(KEY, COOLING, format.name()));
        assertThat(translations).isPositive();

        Reader denied = reader(holdGrant());
        translations = 0;
        reject("EXTENSION_UNAVAILABLE", () -> submit(denied, "east", COOLING, format));
        for (String invalid :
                List.of(COOLING.replace("\"version\":1,", ""), COOLING.replace("\"version\":1", "\"version\":0"))) {
            reject("EXTENSION_INVALID", () -> submit(denied, "default", invalid, format));
        }
        for (String unavailable :
                List.of(COOLING.replace(KIND, "other.kind"), COOLING.replace("\"version\":1", "\"version\":2"))) {
            reject("EXTENSION_UNAVAILABLE", () -> submit(denied, "default", unavailable, format));
        }
        Reader disabled = reader(registry -> {});
        reject("EXTENSION_UNAVAILABLE", () -> submit(disabled, "default", COOLING, format));
        noCandidate(disabled);
        reject(
                "EXTENSION_STATE_TYPE_MISMATCH",
                () -> submit(
                        denied,
                        "default",
                        COOLING.replace("\"stateType\":\"lot\"", "\"stateType\":\"other\""),
                        format));

        var resource = resource(COOLING, format);
        var fallback = new WorkflowDefinitionPipeline(denied.parser(), denied.validator(), denied.compiler());
        reject("EXTENSION_UNAVAILABLE", () -> denied.pipeline().load(resource));
        reject("EXTENSION_UNAVAILABLE", () -> denied.pipeline().load(resource, doc -> {}));
        reject("EXTENSION_UNAVAILABLE", () -> fallback.load(resource));
        reject("EXTENSION_UNAVAILABLE", () -> fallback.loadScoped("default", resource, null));
        var parsed = denied.parser().parse(resource.content(), format);
        assertThrows(WorkflowDefinitionException.class, () -> denied.compiler()
                .emit(new WorkflowBuilder<>(), Lot.class, Warehouse.class, parsed));
        assertThat(translations).isZero();
        noCandidate(denied);
    }

    @WorkflowContract("warehouse.temporary")
    interface TemporaryWarehouse {}

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A refused package releases all temporary names and leaves no partial origins")
    void loadPackaged(DocumentFormat format) {
        WorkflowDocumentExtensionContributor grants = registry -> {
            holdGrant().contribute(registry);
            registry.register(
                    "east",
                    "warehouse.east",
                    1,
                    Lot.class,
                    Map.of("holdMs", ScalarType.LONG),
                    Set.of("release", "quarantine"),
                    Map.of(),
                    this::hold);
        };
        String valid = COOLING.replace("\"warehouse\"", "\"" + TemporaryWarehouse.class.getName() + "\"");
        String east = valid.replace(KIND, "warehouse.east").replace("\"cooling\"", "\"second\"");
        var resources = new ArrayList<>(List.of(resource(valid, format), resource(east, format)));
        var graph = reader(grants, null, resources);
        assertThat(graph.names().findContract("warehouse.temporary")).isEmpty();

        var failure = assertThrows(WorkflowDefinitionLoadException.class, graph::registry);
        assertThat(failure.violations().toList())
                .extracting(Violation::definitionId)
                .containsExactly("second");
        assertThat(failure.violations().toList()).extracting(Violation::code).containsExactly("EXTENSION_UNAVAILABLE");
        assertThat(graph.loader().documentOrigins()).isEmpty();
        assertThat(graph.names().findContract("warehouse.temporary")).isEmpty();
        assertThat(graph.names().findContract(TemporaryWarehouse.class.getName()))
                .isEmpty();

        resources.removeLast();
        var registry = graph.registry();
        assertThat(graph.names().findContract("warehouse.temporary").orElseThrow())
                .isEqualTo(TemporaryWarehouse.class);
        assertThat(graph.loader().documentOrigins()).singleElement().satisfies(origin -> {
            assertThat(origin.key()).isEqualTo(KEY);
            assertThat(origin.document()).isEqualTo(new WorkflowDefinitionDocument(KEY, valid, format.name()));
            assertThat(origin.provenance()).isEqualTo(DefaultWorkflowDefinitionService.provenance(SOURCE));
            var rebuilt = ServiceTestHelpers.buildPackaged(registry, graph.loader(), "cooling", 1);
            assertThat(rebuilt.plan().planHash()).isEqualTo(origin.planHash());
        });
    }

    private static final String ONE_EXIT = document("""
            {"type":"extension","id":"cool","kind":"warehouse.check","version":1,
             "inputs":{},"exits":{"done":"pack"}}
            """, PACK);

    @WorkflowType("inventory.receipt")
    record Receipt(boolean accepted) {}

    @WorkflowType("inventory.receipt")
    record OtherReceipt() {}

    private WorkflowDocumentExtensionContributor checkGrant(Function<ExtensionInput, WorkflowStep<Lot>> factory) {
        return registry -> registry.register(
                "default",
                "warehouse.check",
                1,
                Lot.class,
                Map.of(),
                Set.of("done"),
                Map.of("inventory", Receipt.class),
                input -> {
                    translations++;
                    return factory.apply(input);
                });
    }

    private static void inventory(WorkflowStepContext<Lot> c, String local, String next) {
        c.call(
                local,
                "inventory",
                lot -> lot,
                Receipt.class,
                (lot, receipt) -> new Lot(receipt.accepted()),
                next,
                (lot, failure) -> lot,
                next,
                Duration.ofSeconds(1),
                lot -> lot,
                next);
    }

    private static WorkflowStep<Lot> inventoryStep(String target) {
        return c -> {
            c.exit("done", target);
            inventory(c, "entry", "@done");
        };
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("Java and document placements yield equal plans, callback ids, outcomes and reload hashes")
    void matchJava(DocumentFormat format) {
        var original = javaPlan(coolingHold(Duration.ofMinutes(30), "pack", "isolate"), true);
        var swapped = javaPlan(coolingHold(Duration.ofMinutes(30), "isolate", "pack"), true);
        assertThat(swapped.plan().planHash()).isNotEqualTo(original.plan().planHash());
        assertThat(swapped.nodeById().get("cool.check"))
                .isNotEqualTo(original.nodeById().get("cool.check"));

        var hold = reload(reader(holdGrant()), COOLING, format);
        if (format == DocumentFormat.YAML) {
            assertThat(reload(reader(holdGrant()), COOLING_YAML, format).plan()).isEqualTo(original.plan());
        }
        var reversed = reload(reader(holdGrant()), swapExits(COOLING), format);
        assertThat(hold.plan()).isEqualTo(original.plan());
        assertThat(reversed.plan()).isEqualTo(swapped.plan());
        for (var runtime : List.of(original, hold, swapped, reversed)) {
            boolean normal = runtime.plan().equals(original.plan());
            assertThat(runtime.nodeById().get("cool"))
                    .isEqualTo(new TimerNode("cool", "cool.check", new TimerSpec.After(Duration.ofMinutes(30))));
            assertThat(destination(runtime, true)).isEqualTo(normal ? "pack" : "isolate");
            assertThat(destination(runtime, false)).isEqualTo(normal ? "isolate" : "pack");
            var end = (FailNode) runtime.nodeById().get("isolate");
            assertThat(runtime.callbacks()
                            .failMessageFactory(end.messageFactoryCallbackId())
                            .apply(new Lot(false)))
                    .isEqualTo("The seal is damaged");
        }

        var calls = reader(checkGrant(input -> inventoryStep(input.exit("done"))), Receipt.class, List.of());
        var service = reload(calls, ONE_EXIT, format);
        var javaService = javaPlan(inventoryStep("pack"), false);
        assertThat(service.plan()).isEqualTo(javaService.plan());
        assertThat(await(calls.store().find(KEY)).orElseThrow().nameBinding())
                .containsEntry(Receipt.class.getName(), "inventory.receipt");
        for (var runtime : List.of(service, javaService)) {
            var wait = (WaitSignalNode) runtime.nodeById().get("cool.reply");
            assertThat(wait.payloadTypeName()).isEqualTo("inventory.receipt");
            assertThat(runtime.signalPayloadTypes().get(wait.signalName())).isEqualTo(Receipt.class);
            assertThat(runtime.callbacks()
                            .stateUpdater(wait.stateUpdaterCallbackId())
                            .apply(new Lot(false), new Receipt(true)))
                    .isEqualTo(new Lot(true));
        }
    }

    private static RuntimeWorkflow javaPlan(WorkflowStep<Lot> step, boolean withFailure) {
        var builder = new WorkflowBuilder<Lot>(new DefaultWorkflowTypeNames());
        builder.init(Lot.class, lot -> lot).step("cool", step).complete("pack");
        if (withFailure) builder.fail("isolate", "BrokenSeal", lot -> "The seal is damaged");
        return RuntimeWorkflow.of(
                builder.build("cooling", 1, "lot"),
                "warehouse",
                Lot.class,
                builder.startPayloadType(),
                builder.initialState(),
                builder.signalPayloadTypes(),
                builder.callbackRegistry());
    }

    private static RuntimeWorkflow reload(Reader graph, String text, DocumentFormat format) {
        var candidate = submit(graph, "default", text, format);
        var row = await(graph.store().find(KEY)).orElseThrow();
        var source = await(graph.store().findDocument(KEY)).orElseThrow();
        var restored = graph.loader().load(row, source);
        var built = ((DefaultWorkflowRegistry) graph.registry()).build("default", restored, row.nameBinding());
        assertThat(candidate.planHash())
                .isEqualTo(row.planHash())
                .isEqualTo(built.plan().planHash());
        return built;
    }

    private static String destination(RuntimeWorkflow runtime, boolean intact) {
        var check = (DecisionNode) runtime.nodeById().get("cool.check");
        return runtime.callbacks()
                .decisionResolver(check.nextStepResolverCallbackId())
                .apply(runtime.initialState().apply(new Lot(intact)));
    }

    private static String swapExits(String text) {
        return text.replace(
                "\"release\":\"pack\",\"quarantine\":\"isolate\"", "\"release\":\"isolate\",\"quarantine\":\"pack\"");
    }

    private static RuntimeWorkflow compile(Reader graph, String text, DocumentFormat format) {
        var compiled = graph.pipeline().loadScoped("default", resource(text, format), null);
        var runtime = graph.pipeline().runtime(compiled);
        assertThat(runtime.plan().planHash()).isEqualTo(compiled.planHash());
        return runtime;
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("Callback semantics and task type may change without changing the native plan hash")
    void compareCallbackVersions(DocumentFormat format) {
        var graph = reader(registry -> {
            holdGrant().contribute(registry);
            registry.register(
                    "default",
                    KIND,
                    2,
                    Lot.class,
                    Map.of("holdMs", ScalarType.LONG),
                    Set.of("release", "quarantine"),
                    Map.of(),
                    input -> variant(input, true));
            registry.register(
                    "default",
                    KIND,
                    3,
                    Lot.class,
                    Map.of("holdMs", ScalarType.LONG, "invert", ScalarType.BOOLEAN),
                    Set.of("release", "quarantine"),
                    Map.of(),
                    input -> variant(input, input.booleanValue("invert")));
        });
        String changed = COOLING.replace("\"version\":1", "\"version\":2");
        var first = compile(graph, COOLING, format);
        var second = compile(graph, changed, format);
        assertThat(compile(graph, COOLING, format).plan()).isEqualTo(first.plan());
        assertThat(second.plan()).isEqualTo(first.plan());
        assertThat(destination(second, true)).isEqualTo("isolate");
        assertThat(destination(second, false)).isEqualTo("pack");
        assertThat(compile(graph, swapExits(changed), format).plan().planHash())
                .isNotEqualTo(first.plan().planHash());
        var released = compile(graph, changed.replace("\"definitionVersion\":1", "\"definitionVersion\":2"), format);
        assertThat(released.plan().planHash()).isNotEqualTo(first.plan().planHash());
        assertThat(destination(released, true)).isEqualTo("isolate");
        assertThat(destination(first, true)).isEqualTo("pack");
        assertThat(destination(first, false)).isEqualTo("isolate");

        var delayed = compile(graph, COOLING.replace("1800000", "1800001"), format);
        assertThat(delayed.nodeById().get("cool")).isNotEqualTo(first.nodeById().get("cool"));
        assertThat(delayed.plan().planHash()).isNotEqualTo(first.plan().planHash());
        String literal =
                COOLING.replace("\"version\":1", "\"version\":3").replace("1800000", "1800000,\"invert\":true");
        var inverted = compile(graph, literal, format);
        var ordinary = compile(graph, literal.replace("true", "false"), format);
        assertThat(inverted.plan()).isEqualTo(ordinary.plan());
        assertThat(destination(inverted, true)).isEqualTo("isolate");
        assertThat(destination(ordinary, true)).isEqualTo("pack");

        String task = document(HOLD.replace("\"pack\"", "\"inspect\""), """
                {"type":"human-task","id":"inspect","taskType":"inspection","assignment":{"mode":"role","value":"staff"},
                 "decisions":[{"name":"accept","payloadType":"lot","applicator":"lot.apply","next":"pack"}]}
                """, PACK, FAIL);
        var inspection = compile(graph, task, format);
        var review = compile(graph, task.replace("inspection", "review"), format);
        assertThat(((HumanTaskNode) inspection.nodeById().get("inspect")).taskType())
                .isEqualTo("inspection");
        assertThat(((HumanTaskNode) review.nodeById().get("inspect")).taskType())
                .isEqualTo("review");
        assertThat(inspection.plan().planHash()).isEqualTo(review.plan().planHash());
    }

    private static WorkflowStep<Lot> variant(ExtensionInput input, boolean invert) {
        var delay = Duration.ofMillis(input.longValue("holdMs"));
        String release = input.exit("release");
        String quarantine = input.exit("quarantine");
        return c -> {
            c.exit("release", release);
            c.exit("quarantine", quarantine);
            c.timer("entry", delay, "check");
            c.decide(
                    "check",
                    lot -> lot.sealIntact() != invert ? "ok" : "damaged",
                    Map.of("ok", "@release", "damaged", "@quarantine"));
        };
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A top-level extension can enter a fork and share a terminal after the join")
    void allowTopLevelForkExit(DocumentFormat format) {
        var graph = reader(holdGrant());
        String text = document(HOLD.replace("pack", "split"), """
                {"type":"fork","id":"split","branches":[
                    {"branchId":"a","startStep":"left"},{"branchId":"b","startStep":"right"}],"join":"merge"},
                {"type":"timer","id":"left","fireAt":"PT1S","next":"merge"},
                {"type":"timer","id":"right","fireAt":"PT1S","next":"merge"},
                {"type":"join","id":"merge","policy":"all-required","reducer":"lot.combine",
                 "next":"pack","onFailure":"isolate"}
                """, PACK, FAIL);
        var parsed = graph.parser().parse(text.getBytes(UTF_8), format);
        assertThat(graph.validator().validateScoped("default", parsed)).containsOnlyKeys("cool");

        var built = reload(graph, text, format);

        assertThat(destination(built, true)).isEqualTo("split");
        assertThat(destination(built, false)).isEqualTo("isolate");
        assertThat(built.nodeById()).containsKeys("left", "right", "merge", "pack");
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A reachable native step cannot occupy an id generated by a placement")
    void rejectGeneratedIdCollision(DocumentFormat format) {
        var graph = reader(holdGrant());
        String text = COOLING.replace("\"pack\"", "\"cool.check\"");

        var failure = assertThrows(WorkflowDefinitionLoadException.class, () -> submit(graph, "default", text, format));

        assertThat(failure.violations().toList()).singleElement().satisfies(v -> {
            assertThat(v.code()).isEqualTo("EXTENSION_PLACEMENT_INVALID");
            assertThat(v.stepId()).isEqualTo("cool");
            assertThat(v.message()).contains("steps[0].id");
        });
        assertThat(failure.getMessage()).doesNotContain("cool.check");
        assertThat(failure.getCause()).isNull();
        noCandidate(graph);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("An adapter can report a declared field outside its domain without exposing the literal")
    void reportInvalidHoldDuration(DocumentFormat format) {
        var graph = reader(holdGrant(input -> {
            long ms = input.longValue("holdMs");
            if (ms < 1 || ms > 86_400_000) throw input.invalid("holdMs");
            return hold(input);
        }));
        String text = COOLING.replace("1800000", "86400001");

        var failure = assertThrows(WorkflowDefinitionLoadException.class, () -> submit(graph, "default", text, format));

        assertThat(failure.violations().toList()).singleElement().satisfies(v -> {
            assertThat(v.code()).isEqualTo("EXTENSION_INPUT_INVALID");
            assertThat(v.stepId()).isEqualTo("cool");
            assertThat(v.message()).contains("steps[0].inputs.holdMs");
        });
        assertThat(failure.getMessage()).doesNotContain("86400001");
        assertThat(failure.getCause()).isNull();
        noCandidate(graph);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("An adapter cannot inject an undeclared field into an input diagnostic")
    void redactUndeclaredInputName(DocumentFormat format) {
        var graph = reader(checkGrant(input -> {
            throw input.invalid("private-token");
        }));

        refused(graph, ONE_EXIT, format);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("The cooling adapter accepts one millisecond through one day inclusive")
    void checkCoolingRange(DocumentFormat format) {
        var unbounded = reader(registry -> registry.register(
                "default",
                KIND,
                1,
                Lot.class,
                Map.of("holdMs", ScalarType.LONG),
                Set.of("release", "quarantine"),
                Map.of(),
                input -> coolingHold(
                        Duration.ofMillis(input.longValue("holdMs")),
                        input.exit("release"),
                        input.exit("quarantine"))));
        var longer = reload(unbounded, COOLING.replace("1800000", "86400001"), format);
        assertThat(longer.nodeById().get("cool"))
                .isEqualTo(new TimerNode("cool", "cool.check", new TimerSpec.After(Duration.ofMillis(86_400_001L))));

        for (long ms : List.of(1L, 86_400_000L)) {
            var runtime = reload(reader(holdGrant()), COOLING.replace("1800000", Long.toString(ms)), format);
            assertThat(runtime.nodeById().get("cool"))
                    .isEqualTo(new TimerNode("cool", "cool.check", new TimerSpec.After(Duration.ofMillis(ms))));
        }
        for (long ms : List.of(0L, -1L, 86_400_001L, Long.MAX_VALUE)) {
            var graph = reader(holdGrant());
            var failure = refused(graph, COOLING.replace("1800000", Long.toString(ms)), format);
            assertThat(failure.getMessage()).doesNotContain("Invalid cooling hold", Long.toString(ms));
        }
    }

    private static WorkflowDefinitionException refused(Reader graph, String text, DocumentFormat format) {
        var failure = assertThrows(WorkflowDefinitionException.class, () -> submit(graph, "default", text, format));
        assertThat(failure.getMessage())
                .contains("cool")
                .doesNotContain("private-token", "Receipt", "inventory.receipt");
        assertThat(failure.getCause()).isNull();
        noCandidate(graph);
        return failure;
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A valid grant cannot admit a duplicate anywhere in a stored or submitted extension")
    void rejectDuplicateExtensions(DocumentFormat format) {
        var graph = reader(holdGrant());
        var compiled = graph.pipeline().loadScoped("default", resource(COOLING, format), null);
        var row = DefaultWorkflowDefinitionService.record(
                KEY, compiled, format.name(), graph.pipeline().nameBinding(compiled.definition()));
        var control = graph.loader().load(row, new WorkflowDefinitionDocument(KEY, COOLING, format.name()));
        assertThat(graph.loader().planHash(control, row.nameBinding())).isEqualTo(row.planHash());
        assertThat(translations).isPositive();
        translations = 0;

        String steps = "\"steps\":";
        String complete = "[{\"type\":\"complete\",\"id\":\"cool\"}]";
        String extension = "\"type\":\"extension\"";
        String other = "\"type\":\"complete\"";
        var rejected = new ArrayList<>(List.of(
                COOLING.replace("\"definitionId\":", "\"definitionId\":\"private-token\",\"definitionId\":"),
                COOLING.replace("\"holdMs\":", "\"holdMs\":0,\"holdMs\":"),
                COOLING.replace("\"release\":", "\"release\":\"private-token\",\"release\":"),
                COOLING.replace("\"id\":\"pack\"", "\"id\":\"private-token\",\"id\":\"pack\""),
                COOLING.replace("\"errorType\":", "\"errorType\":\"private-token\",\"errorType\":"),
                COOLING.replace(steps, steps + complete + "," + steps),
                COOLING.replace("]}", "],\"st\\u0065ps\":" + complete + "}"),
                COOLING.replace(extension, extension + "," + other),
                COOLING.replace(extension, other + "," + extension),
                COOLING.replace(extension, extension + ",\"t\\u0079pe\":\"extension\""),
                COOLING.replace(steps, steps + "[[\"extension\",{\"id\":\"cool\"}]]," + steps)));
        if (format == DocumentFormat.YAML) {
            rejected.add("definitionId: private-token\n" + COOLING_YAML.replace("- type: extension", "- !extension"));
            rejected.add("definitionId: &hold extension\n" + COOLING_YAML.replace("type: extension", "type: *hold"));
            rejected.add(
                    "definitionId: &extension old\n" + COOLING_YAML.replace("type: extension", "type: *extension"));
        }
        for (String text : rejected) {
            var stored = new WorkflowDefinitionDocument(KEY, text, format.name());
            var packaged = reader(holdGrant(), null, List.of(resource(text, format)));
            reject("DOCUMENT_PARSE_FAILURE", packaged::registry);
            for (var failure : List.of(
                    assertThrows(WorkflowDefinitionParseException.class, () -> graph.loader()
                            .load(row, stored)),
                    assertThrows(
                            WorkflowDefinitionParseException.class, () -> submit(graph, "default", text, format)))) {
                assertThat(failure.getMessage()).doesNotContain("private-token");
                assertThat(failure.getCause()).isNull();
            }
        }
        assertThat(translations).isZero();
        noCandidate(graph);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("Source, placement, field and Unicode limits are inclusive and precede every translation")
    void limitInputs(DocumentFormat format) {
        int limit = 262_144;
        String bytes = COOLING + " ".repeat(limit - COOLING.length());
        var graph = reader(holdGrant());
        submit(graph, "default", bytes, format);
        var row = await(graph.store().find(KEY)).orElseThrow();
        translations = 0;
        var oversized = reader(holdGrant());
        assertThrows(WorkflowDefinitionException.class, () -> submit(oversized, "default", bytes + " ", format));
        noCandidate(oversized);
        assertThat(translations).isZero();

        // A two-byte character in the native failure type keeps the source below the code point cap.
        int envelope = limit + limit / 2;
        String wide =
                COOLING.replace("BrokenSeal", "é".repeat((envelope - COOLING.length() + "BrokenSeal".length()) / 2));
        String stored = wide + " ".repeat(envelope - wide.getBytes(UTF_8).length);
        graph.loader().load(row, new WorkflowDefinitionDocument(KEY, stored, format.name()));
        var packaged = reader(holdGrant(), null, List.of(resource(stored, format)));
        packaged.registry();
        assertThat(packaged.loader().documentOrigins()).hasSize(1);
        translations = 0;
        assertThrows(WorkflowDefinitionException.class, () -> graph.loader()
                .load(row, new WorkflowDefinitionDocument(KEY, stored + " ", format.name())));
        var excess = reader(holdGrant(), null, List.of(resource(stored + " ", format)));
        assertThrows(WorkflowDefinitionLoadException.class, excess::registry);
        assertThat(excess.loader().documentOrigins()).isEmpty();
        assertThat(translations).as("oversize package and stored row").isZero();

        String points = COOLING.stripTrailing();
        String full = "\n".repeat(limit - points.length()) + points;
        compile(graph, full, format);
        translations = 0;
        if (format == DocumentFormat.YAML) {
            assertThrows(WorkflowDefinitionParseException.class, () -> compile(graph, "\n" + full, format));
        }
        assertThrows(WorkflowDefinitionException.class, () -> graph.loader()
                .load(row, new WorkflowDefinitionDocument(KEY, full + " ", format.name())));
        var longPackage = reader(holdGrant(), null, List.of(resource(full + " ", format)));
        assertThrows(WorkflowDefinitionLoadException.class, longPackage::registry);
        assertThat(translations).as("over the code point limit").isZero();

        var passes = reader(checkGrant(input -> c -> {
            c.exit("done", input.exit("done"));
            c.timer("entry", Duration.ofSeconds(1), "@done");
        }));
        assertThat(compile(passes, chain(32), format).plan().nodes()).hasSize(33);
        translations = 0;
        reject("EXTENSION_LIMIT", () -> compile(passes, chain(33), format));
        assertThat(translations).isZero();
        checkScalarLimits(format);
    }

    private static String chain(int size) {
        var placements = new StringJoiner(",");
        for (int i = 0; i < size; i++) {
            String id = i == 0 ? "cool" : "pass" + i;
            String next = i + 1 == size ? "pack" : "pass" + (i + 1);
            placements.add("""
                    {"type":"extension","id":"%s","kind":"warehouse.check","version":1,"inputs":{},"exits":{"done":"%s"}}
                    """.formatted(id, next));
        }
        return document(placements.toString(), PACK);
    }

    private void checkScalarLimits(DocumentFormat format) {
        String label = "\uD83D\uDE9A".repeat(255);
        String terminal = "\uD83D\uDCE6".repeat(255);
        var fields = new LinkedHashMap<String, ScalarType>();
        var exits = new LinkedHashMap<String, String>();
        var values = new StringJoiner(",");
        var destinations = new StringJoiner(",");
        for (int i = 0; i < 16; i++) {
            fields.put("field" + i, i == 0 ? ScalarType.STRING : i == 1 ? ScalarType.BOOLEAN : ScalarType.LONG);
            values.add("\"field" + i + "\":" + (i == 0 ? "\"" + label + "\"" : i == 1 ? "true" : "42"));
            exits.put("exit" + i, "@exit" + i);
            destinations.add("\"exit" + i + "\":\"" + terminal + "\"");
        }
        var graph = reader(
                r -> r.register("default", "warehouse.check", 1, Lot.class, fields, exits.keySet(), Map.of(), input -> {
                    translations++;
                    assertThat(input.stringValue("field0")).isEqualTo(label);
                    assertThat(input.booleanValue("field1")).isTrue();
                    assertThat(input.longValue("field2")).isEqualTo(42L);
                    return c -> {
                        for (var name : exits.keySet()) c.exit(name, input.exit(name));
                        c.decide("entry", lot -> "exit0", exits);
                    };
                }));
        String boundary = document("""
                {"type":"extension","id":"cool","kind":"warehouse.check","version":1,"inputs":{%s},"exits":{%s}}
                """.formatted(values, destinations), PACK.replace("pack", terminal));
        var runtime = compile(graph, boundary, format);
        assertThat(runtime.nodeById()).containsOnlyKeys("cool", terminal);
        translations = 0;
        for (String invalid : List.of(
                boundary.replace("\"field0\":", "\"extra\":1,\"field0\":"),
                boundary.replace("\"exit0\":", "\"extra\":\"" + terminal + "\",\"exit0\":"),
                boundary.replace(label, label + "x"),
                boundary.replace(terminal, terminal + "x"))) {
            reject("EXTENSION_LIMIT", () -> compile(graph, invalid, format));
        }
        assertThat(translations).isZero();
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("An adapter cannot change its granted service, reply or exits, even after catching a guard error")
    void checkDeclarations(DocumentFormat format) {
        for (boolean recover : List.of(false, true)) {
            refuseCall(format, Receipt.class, "private-token", Receipt.class, recover);
            refuseCall(format, Receipt.class, "inventory", Lot.class, recover);
            var rename = reader(checkGrant(input -> c -> {
                String name = "other";
                try {
                    c.exit(name, "pack");
                } catch (RuntimeException invalid) {
                    if (!recover) throw invalid;
                    name = "done";
                    c.exit(name, input.exit(name));
                }
                c.timer("entry", Duration.ofSeconds(1), "@" + name);
            }));
            refused(rename, ONE_EXIT, format);
            var changed = reader(r -> r.register(
                    "default",
                    KIND,
                    1,
                    Lot.class,
                    Map.of("holdMs", ScalarType.LONG),
                    Set.of("release", "quarantine"),
                    Map.of(),
                    input -> c -> {
                        try {
                            c.exit("release", input.exit("quarantine"));
                        } catch (RuntimeException invalid) {
                            if (!recover) throw invalid;
                            c.exit("release", input.exit("release"));
                        }
                        c.exit("quarantine", input.exit("quarantine"));
                        c.decide("entry", lot -> "ok", Map.of("ok", "@release", "bad", "@quarantine"));
                    }));
            refused(changed, COOLING, format);
        }
        // Both approved exits share a target. Core sees a valid graph when one is omitted.
        var missing = reader(r -> r.register(
                "default",
                KIND,
                1,
                Lot.class,
                Map.of("holdMs", ScalarType.LONG),
                Set.of("release", "quarantine"),
                Map.of(),
                input -> c -> {
                    c.exit("release", input.exit("release"));
                    c.timer("entry", Duration.ofSeconds(1), "@release");
                }));
        refused(missing, document(HOLD.replace("\"isolate\"", "\"pack\""), PACK), format);

        refused(
                reader(checkGrant(input -> {
                    throw new IllegalStateException("private-token");
                })),
                ONE_EXIT,
                format);
        refused(reader(checkGrant(input -> null)), ONE_EXIT, format);
        var wrongType = reader(r -> r.register(
                "default",
                KIND,
                1,
                Lot.class,
                Map.of("holdMs", ScalarType.LONG),
                Set.of("release", "quarantine"),
                Map.of(),
                input -> {
                    input.stringValue("holdMs");
                    return hold(input);
                }));
        refused(wrongType, COOLING, format);

        translations = 0;
        var injection = reader(checkGrant(input -> inventoryStep("pack")), Receipt.class, List.of());
        String forged = ONE_EXIT.replace("\"inputs\":{}", "\"inputs\":{\"applyReply\":\"lot.broken\"}");
        reject("EXTENSION_INPUT_INVALID", () -> submit(injection, "default", forged, format));
        assertThat(translations).isZero();
        noCandidate(injection);
    }

    private Reader refuseCall(
            DocumentFormat format, Class<?> catalogued, String target, Class<?> reply, boolean recover) {
        AtomicBoolean caught = new AtomicBoolean();
        Reader graph = reader(
                checkGrant(input -> c -> {
                    c.exit("done", input.exit("done"));
                    try {
                        c.call(
                                "entry",
                                target,
                                lot -> "private-token",
                                reply,
                                (lot, receipt) -> lot,
                                "@done",
                                (lot, failure) -> lot,
                                "@done",
                                Duration.ofSeconds(1),
                                lot -> lot,
                                "@done");
                    } catch (RuntimeException invalid) {
                        if (!recover) throw invalid;
                        caught.set(true);
                        c.timer("entry", Duration.ofSeconds(1), "@done");
                    }
                }),
                catalogued,
                List.of());
        var loader = new RecordingClassLoader();
        var failure = loader.callWithContextLoader(() -> refused(graph, ONE_EXIT, format));
        assertThat(failure.getMessage()).doesNotContain("inventory", "Lot", "warehouse.check");
        assertThat(caught.get()).as("refused at call emission").isEqualTo(recover);
        assertThat(loader.requested())
                .doesNotContain("inventory.receipt", Receipt.class.getName(), OtherReceipt.class.getName());
        return graph;
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A reply annotation confers no membership, and every new builder checks the index again")
    void rejectUnindexedReply(DocumentFormat format) {
        for (boolean recover : List.of(false, true)) {
            var graph = refuseCall(format, null, "inventory", Receipt.class, recover);
            assertThat(graph.names().find("inventory.receipt")).isEmpty();
            assertThat(graph.names().find(Receipt.class.getName())).isEmpty();
        }
        var graph = reader(checkGrant(input -> inventoryStep(input.exit("done"))));
        var index = (DefaultWorkflowTypeNames) graph.names();
        Runnable release = index.add(null, List.of(Receipt.class));
        CompiledDefinition permitted;
        try {
            permitted = graph.pipeline().loadScoped("default", resource(ONE_EXIT, format), null);
            assertThat(graph.pipeline().runtime(permitted).plan().planHash()).isEqualTo(permitted.planHash());
        } finally {
            release.run();
        }
        assertThat(index.find("inventory.receipt")).isEmpty();
        var failure = assertThrows(
                WorkflowDefinitionException.class, () -> graph.pipeline().runtime(permitted));
        assertThat(failure.getMessage()).contains("cool").doesNotContain("Receipt", "inventory.receipt");
        assertThat(failure.getCause()).isNull();
        noCandidate(graph);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("The reply name must resolve to the granted class, even when another class has the same annotation")
    void rejectWrongReplyBinding(DocumentFormat format) {
        for (boolean recover : List.of(false, true)) {
            var graph = refuseCall(format, OtherReceipt.class, "inventory", Receipt.class, recover);
            assertThat(graph.names().find("inventory.receipt").orElseThrow()).isEqualTo(OtherReceipt.class);
            assertThat(graph.names().find(Receipt.class.getName())).isEmpty();
        }
        var exact = reader(checkGrant(input -> inventoryStep(input.exit("done"))), Receipt.class, List.of());
        assertThat(reload(exact, ONE_EXIT, format).signalPayloadTypes()).containsValue(Receipt.class);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("The per-placement budget counts both halves of each call and every label of a decision")
    void limitExpansion(DocumentFormat format) {
        assertExpansion(format, c -> timers(c, 32, "@done"), 0, new Cost(32, 32, 0));
        assertExpansion(format, c -> calls(c, 16, "@done"), 0, new Cost(32, 64, 64));
        assertExpansion(format, c -> routes(c, "entry", 64), 64, new Cost(1, 64, 1));
        assertExpansion(
                format,
                c -> {
                    inventory(c, "entry", "fixed");
                    c.timer("fixed", Duration.ofSeconds(1), "state");
                    c.timerAt("state", lot -> Instant.EPOCH, "check");
                    routes(c, "check", 2);
                },
                2,
                new Cost(5, 8, 6));
        assertExpansion(
                format,
                c -> {
                    inventory(c, "entry", "check");
                    routes(c, "check", 60);
                },
                60,
                new Cost(3, 64, 5));

        for (WorkflowStep<Lot> over : List.<WorkflowStep<Lot>>of(
                c -> timers(c, 33, "@done"), c -> calls(c, 17, "@done"), c -> routes(c, "entry", 65), c -> {
                    timers(c, 32, "extra");
                    c.timerAt("extra", lot -> Instant.EPOCH, "@done");
                })) {
            refused(expansion(over), ONE_EXIT, format);
        }
        // Each recovery would complete a valid graph within budget if the first rejection were forgotten.
        caughtOverflow(format, c -> {}, c -> routes(c, "entry", 65), "entry");
        caughtOverflow(format, c -> inventory(c, "entry", "check"), c -> routes(c, "check", 61), "check");
        caughtOverflow(format, c -> timers(c, 31, "check"), c -> inventory(c, "check", "@done"), "check");
    }

    private Reader expansion(WorkflowStep<Lot> operations) {
        return reader(
                checkGrant(input -> c -> {
                    c.exit("done", input.exit("done"));
                    operations.contribute(c);
                }),
                Receipt.class,
                List.of());
    }

    private void caughtOverflow(
            DocumentFormat format, WorkflowStep<Lot> prefix, WorkflowStep<Lot> overflow, String local) {
        var caught = new AtomicBoolean();
        var graph = expansion(c -> {
            prefix.contribute(c);
            try {
                overflow.contribute(c);
            } catch (RuntimeException invalid) {
                caught.set(true);
                c.timer(local, Duration.ofSeconds(1), "@done");
            }
        });
        refused(graph, ONE_EXIT, format);
        assertThat(caught.get()).isTrue();
    }

    private static void timers(WorkflowStepContext<Lot> c, int count, String last) {
        for (int i = 0; i < count; i++) {
            c.timer(i == 0 ? "entry" : "timer" + i, Duration.ofSeconds(1), i + 1 == count ? last : "timer" + (i + 1));
        }
    }

    private static void calls(WorkflowStepContext<Lot> c, int count, String last) {
        for (int i = 0; i < count; i++) {
            inventory(c, i == 0 ? "entry" : "call" + i, i + 1 == count ? last : "call" + (i + 1));
        }
    }

    private static void routes(WorkflowStepContext<Lot> c, String local, int labels) {
        var routes = new LinkedHashMap<String, String>();
        for (int i = 0; i < labels; i++) routes.put("route" + i, "@done");
        c.decide(local, lot -> "route" + lot.route(), routes);
    }

    private record Cost(int nodes, int edges, int callbacks) {}

    private void assertExpansion(DocumentFormat format, WorkflowStep<Lot> operations, int labels, Cost expected) {
        var graph = expansion(operations);
        translations = 0;
        var compiled = graph.pipeline().loadScoped("default", resource(ONE_EXIT, format), null);
        assertThat(translations).isOne();
        for (int build = 1; build <= 2; build++) {
            var cost = measure(compiled.definition(), graph.names(), compiled.planHash(), labels);
            assertThat(cost).isEqualTo(expected);
            assertThat(translations).isEqualTo(1 + build);
        }
    }

    private static <S> Cost measure(
            WorkflowDefinition<S, ?> definition, WorkflowTypeNames names, String hash, int labels) {
        var builder = new WorkflowBuilder<S>(names);
        definition.define(builder);
        var plan = builder.build("cooling", 1, "lot");
        assertThat(plan.planHash()).isEqualTo(hash);
        var edges = new ArrayList<String>();
        for (var node : plan.nodes()) {
            switch (node) {
                case ServiceDispatchNode call -> edges.add(call.nextStepId());
                case WaitSignalNode wait -> {
                    edges.add(wait.nextStepId());
                    edges.add(wait.reply().failureNextStepId());
                    edges.add(wait.timeout().timeoutNextStepId());
                }
                case TimerNode timer -> edges.add(timer.nextStepId());
                case DecisionNode decision -> {
                    var select = builder.callbackRegistry().decisionResolver(decision.nextStepResolverCallbackId());
                    for (int i = 0; i < labels; i++) {
                        String next = select.apply(new Lot(true, i));
                        assertThat(next).isEqualTo("pack");
                        edges.add(next);
                    }
                }
                case CompleteNode end -> assertThat(end.stepId()).isEqualTo("pack");
                default -> throw new AssertionError(node);
            }
        }
        assertThat(edges).doesNotContainNull();
        int callbacks = builder.payloadFactoryMap().size()
                + builder.stateUpdaterMap().size()
                + builder.stateMutatorMap().size()
                + builder.decisionResolverMap().size()
                + builder.timerResolverMap().size();
        return new Cost(plan.nodes().size() - 1, edges.size(), callbacks);
    }

    private static void reject(String code, Executable operation) {
        var failure = assertThrows(WorkflowDefinitionLoadException.class, operation);
        assertThat(failure.violations().toList()).extracting(Violation::code).contains(code);
        assertThat(failure.getMessage()).doesNotContain(KIND, "other.kind");
        assertThat(failure.getCause()).isNull();
    }

    private static void noCandidate(Reader graph) {
        for (var key : List.of(KEY, new DefinitionKey("east", "cooling", 1))) {
            assertThat(graph.registry().find(key)).isEmpty();
            assertThat(await(graph.store().find(key))).isEmpty();
            assertThat(await(graph.store().findDocument(key))).isEmpty();
        }
    }

    private static CompiledDefinitionRef submit(Reader graph, String scope, String text, DocumentFormat format) {
        return await(graph.service().load(scope, text.getBytes(UTF_8), format, SOURCE));
    }

    private static DefinitionResource resource(String text, DocumentFormat format) {
        return new DefinitionResource(text.getBytes(UTF_8), format, SOURCE);
    }

    private static String document(String... steps) {
        return """
                {"definitionId":"cooling","definitionVersion":1,"stateType":"lot","contract":"warehouse",
                 "startPayloadType":"lot","initialStateMapper":"lot.identity","initialStep":"cool","steps":[%s]}
                """.formatted(String.join(",", steps));
    }

    private WorkflowDocumentExtensionContributor holdGrant() {
        return holdGrant(this::hold);
    }

    private static WorkflowDocumentExtensionContributor holdGrant(Function<ExtensionInput, WorkflowStep<Lot>> factory) {
        return registry -> registry.register(
                "default",
                KIND,
                1,
                Lot.class,
                Map.of("holdMs", ScalarType.LONG),
                Set.of("release", "quarantine"),
                Map.of(),
                factory);
    }

    private WorkflowStep<Lot> hold(ExtensionInput input) {
        translations++;
        long holdMs = input.longValue("holdMs");
        if (holdMs < 1 || holdMs > 86_400_000) {
            throw new IllegalArgumentException("Invalid cooling hold");
        }
        return coolingHold(Duration.ofMillis(holdMs), input.exit("release"), input.exit("quarantine"));
    }

    private static WorkflowStep<Lot> coolingHold(Duration delay, String release, String quarantine) {
        return c -> {
            c.exit("release", release);
            c.exit("quarantine", quarantine);
            c.timer("entry", delay, "check");
            c.decide(
                    "check",
                    lot -> lot.sealIntact() ? "ok" : "damaged",
                    Map.of("ok", "@release", "damaged", "@quarantine"));
        };
    }

    @WorkflowType("lot")
    record Lot(boolean sealIntact, int route) {
        Lot(boolean sealIntact) {
            this(sealIntact, 0);
        }
    }

    @WorkflowType("other")
    record OtherLot() {}

    @WorkflowContract("warehouse")
    interface Warehouse {}

    private static Reader reader(WorkflowDocumentExtensionContributor grants) {
        return reader(grants, null, List.of());
    }

    private static Reader reader(
            WorkflowDocumentExtensionContributor grants, Class<?> reply, List<DefinitionResource> resources) {
        return DaggerDocumentExtensionTest_Reader.builder()
                .host(new Host(grants, reply, resources))
                .build();
    }

    @Module(
            includes = {WorkflowDefinitionModule.class, InMemoryDefinitionRegistryModule.class, WorkflowCoreModule.class
            })
    static class Host {
        private final WorkflowDocumentExtensionContributor grants;
        private final Class<?> reply;
        private final List<DefinitionResource> resources;

        Host(WorkflowDocumentExtensionContributor grants, Class<?> reply, List<DefinitionResource> resources) {
            this.grants = grants;
            this.reply = reply;
            this.resources = resources;
        }

        @Provides
        @IntoSet
        WorkflowDocumentExtensionContributor grants() {
            return grants;
        }

        @Provides
        @IntoSet
        WorkflowDefinitionSource source() {
            return () -> resources;
        }

        @Provides
        @IntoSet
        WorkflowTypeCatalog catalog() {
            return () -> {
                var entries = new ArrayList<WorkflowTypeCatalogEntry>();
                entries.add(new WorkflowTypeCatalogEntry(Kind.CONTRACT, "warehouse", Warehouse.class));
                entries.add(new WorkflowTypeCatalogEntry(Kind.TYPE, "lot", Lot.class));
                entries.add(new WorkflowTypeCatalogEntry(Kind.TYPE, "other", OtherLot.class));
                if (reply != null) entries.add(new WorkflowTypeCatalogEntry(Kind.TYPE, "inventory.receipt", reply));
                return entries;
            };
        }

        @Provides
        @IntoSet
        static StartStateMapperContributor identity() {
            return b -> b.register(new NamedStartStateMapper<>("lot.identity", Lot.class, Lot.class, lot -> lot));
        }

        @Provides
        @IntoSet
        static BranchResultReducerContributor join() {
            return b -> b.register(new NamedBranchResultReducer<>("lot.combine", Lot.class, (lot, results) -> lot));
        }

        @Provides
        @IntoSet
        static StateReducerContributor reducer() {
            return b -> b.register(new NamedStateReducer<>("lot.apply", Lot.class, (lot, payload) -> lot));
        }

        @Provides
        @IntoSet
        static FailMessageFactoryContributor broken() {
            return b ->
                    b.register(new NamedFailMessageFactory<>("lot.broken", Lot.class, lot -> "The seal is damaged"));
        }
    }

    @Singleton
    @Component(modules = Host.class)
    interface Reader {
        WorkflowDefinitionPipeline pipeline();

        WorkflowDefinitionService service();

        WorkflowDefinitionRegistryStore store();

        WorkflowDefinitionParser parser();

        WorkflowDefinitionDocumentValidator validator();

        WorkflowDefinitionCompiler compiler();

        WorkflowTypeNames names();

        WorkflowRegistry registry();

        DocumentDefinitionLoader loader();
    }
}
