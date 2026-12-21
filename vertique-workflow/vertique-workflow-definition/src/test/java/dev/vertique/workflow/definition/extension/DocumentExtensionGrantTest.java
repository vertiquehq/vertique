// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

import static dev.vertique.workflow.definition.parser.DocumentFormat.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.ElementsIntoSet;
import dagger.multibindings.IntoSet;
import dev.vertique.workflow.contract.WorkflowContract;
import dev.vertique.workflow.definition.callbacks.FailMessageFactoryContributor;
import dev.vertique.workflow.definition.callbacks.NamedFailMessageFactory;
import dev.vertique.workflow.definition.callbacks.NamedStartStateMapper;
import dev.vertique.workflow.definition.callbacks.StartStateMapperContributor;
import dev.vertique.workflow.definition.di.WorkflowDefinitionModule;
import dev.vertique.workflow.definition.parser.DocumentFormat;
import dev.vertique.workflow.definition.parser.WorkflowDefinitionParser;
import dev.vertique.workflow.definition.schema.WorkflowDefinitionDocument;
import dev.vertique.workflow.definition.validator.Violation;
import dev.vertique.workflow.definition.validator.WorkflowDefinitionDocumentValidator;
import dev.vertique.workflow.definition.validator.WorkflowDefinitionLoadException;
import dev.vertique.workflow.di.WorkflowCoreModule;
import dev.vertique.workflow.dsl.WorkflowStep;
import dev.vertique.workflow.engine.testsupport.InMemoryDefinitionRegistryModule;
import dev.vertique.workflow.types.WorkflowType;
import dev.vertique.workflow.types.WorkflowTypeCatalog;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry.Kind;
import jakarta.inject.Singleton;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Verifies host registration and scoped validation without translating any placement. */
class DocumentExtensionGrantTest {
    private static final String KIND = "warehouse.cooling-hold";
    private static final Map<String, ScalarType> FIELDS = Map.of("holdMs", ScalarType.LONG);
    private static final Set<String> EXITS = Set.of("release", "quarantine");

    private static final String HOLD = """
            {"type":"extension","id":"cool","kind":"warehouse.cooling-hold","version":1,
             "inputs":{"holdMs":1800000},"exits":{"release":"pack","quarantine":"isolate"}}
            """;
    private static final String TERMINALS = """
            {"type":"complete","id":"pack"},
            {"type":"fail","id":"isolate","errorType":"BrokenSeal","messageFactory":"lot.broken"}
            """;
    private static final String COOLING = document(HOLD, TERMINALS);

    private final EmptyReader empty = DaggerDocumentExtensionGrantTest_EmptyReader.create();
    private int factoryCalls;

    private final Function<ExtensionInput, WorkflowStep<Lot>> factory = input -> {
        factoryCalls++;
        throw new AssertionError("Validation invoked the factory");
    };

    private WorkflowDocumentExtensionContributor coolingHold() {
        return (WorkflowDocumentExtensionRegistrar registry) ->
                registry.register("default", KIND, 1, Lot.class, FIELDS, EXITS, Map.of(), factory);
    }

    @AfterEach
    void noTranslation() {
        assertThat(factoryCalls).isZero();
    }

    @Test
    @DisplayName("An empty graph accepts built-ins, and host declarations are frozen once per application")
    void freezeRegistrations() {
        var builtIn = parse(document("{\"type\":\"complete\",\"id\":\"cool\"}"));
        assertThat(empty.validator().validateScoped("default", builtIn)).isEmpty();
        reject(empty.validator(), "default", parse(COOLING), "EXTENSION_UNAVAILABLE");

        var calls = new AtomicInteger();
        var retained = new AtomicReference<WorkflowDocumentExtensionRegistrar>();
        var fields = new HashMap<>(FIELDS);
        var exits = new HashSet<>(EXITS);
        var replies = new HashMap<String, Class<?>>();
        replies.put("inventory", Lot.class);
        var graph = graph(registry -> {
            calls.incrementAndGet();
            retained.set(registry);
            registry.register("default", KIND, 1, Lot.class, fields, exits, replies, factory);
            fields.clear();
            exits.clear();
            replies.clear();
            registry.register("east", KIND, 1, Lot.class, Map.of(), EXITS, Map.of(), factory);
            registry.register(
                    "default", KIND, 2, Lot.class, Map.of("holdMs", ScalarType.STRING), EXITS, Map.of(), factory);
        });

        var validator = graph.validator();
        var original = parse(COOLING);
        var checked = validator.validateScoped("default", original);
        assertThat(checked.keySet()).containsExactly("cool");
        var allowedReplies = checked.get("cool").grant.serviceReplies();
        assertThat(allowedReplies).isEqualTo(Map.of("inventory", Lot.class));
        assertThrows(UnsupportedOperationException.class, allowedReplies::clear);
        assertThrows(UnsupportedOperationException.class, checked::clear);
        assertThat(validator.validateScoped("east", parse(COOLING.replace("\"holdMs\":1800000", ""))))
                .containsOnlyKeys("cool");
        var v2 = parse(COOLING.replace("\"version\":1", "\"version\":2").replace("1800000", "\"later\""));
        assertThat(graph.validator().validateScoped("default", v2)).containsOnlyKeys("cool");
        reject(validator, "east", original, "EXTENSION_INPUT_INVALID");
        reject(validator, "east", v2, "EXTENSION_UNAVAILABLE");
        assertThat(calls.get()).isOne();

        assertThrows(IllegalStateException.class, () -> retained.get()
                .register("west", KIND, 1, Lot.class, FIELDS, EXITS, Map.of(), factory));
        reject(validator, "west", original, "EXTENSION_UNAVAILABLE");
        assertThat(validator.validateScoped("default", original)).containsOnlyKeys("cool");

        assertThrows(IllegalStateException.class, () -> graph(registry -> {
                    coolingHold().contribute(registry);
                    throw new IllegalArgumentException("failed after a valid grant");
                })
                .validator());
        assertInvalidRegistrations();

        var caught = new AtomicReference<IllegalStateException>();
        var failedRegistration = assertThrows(IllegalStateException.class, () -> graph(registry -> {
                    coolingHold().contribute(registry);
                    try {
                        registry.register("default", "private-token", 1, Lot.class, FIELDS, EXITS, Map.of(), factory);
                    } catch (IllegalStateException invalid) {
                        caught.set(invalid);
                    }
                })
                .validator());
        assertThat(caught.get()).isNotNull();
        assertThat(failedRegistration.getMessage()).doesNotContain("private-token");
        assertThat(failedRegistration.getCause()).isNull();

        var failedContributor = assertThrows(IllegalStateException.class, () -> graph(registry -> {
                    coolingHold().contribute(registry);
                    throw new AssertionError("private-token");
                })
                .validator());
        assertThat(failedContributor.getMessage()).doesNotContain("private-token");
        assertThat(failedContributor.getCause()).isNull();
    }

    @Test
    @DisplayName("An identical duplicate identifies only the conflicting registration key")
    void identifyDuplicateRegistration() {
        var duplicate = assertThrows(IllegalStateException.class, () -> graph(
                        coolingHold(),
                        registry -> registry.register("default", KIND, 1, Lot.class, FIELDS, EXITS, Map.of(), factory))
                .validator());

        assertThat(duplicate.getMessage())
                .containsIgnoringCase("duplicate")
                .contains("default", KIND, "1")
                .doesNotContain("Lot", "holdMs", "quarantine", "release");
        assertThat(duplicate.getCause()).isNull();
    }

    private void assertInvalidRegistrations() {
        for (String kind : List.of("hold", "bad..name", "a.3", "a." + "b".repeat(65), "a.".repeat(64) + "b")) {
            invalid(r -> r.register("default", kind, 1, Lot.class, FIELDS, EXITS, Map.of(), factory));
        }
        invalid(r -> r.register(" ", KIND, 1, Lot.class, FIELDS, EXITS, Map.of(), factory));
        invalid(r -> r.register("x".repeat(256), KIND, 1, Lot.class, FIELDS, EXITS, Map.of(), factory));
        invalid(r -> r.register("default", KIND, 0, Lot.class, FIELDS, EXITS, Map.of(), factory));
        invalid(r -> r.register("default", KIND, 1, null, FIELDS, EXITS, Map.of(), factory));
        invalid(r -> r.register("default", KIND, 1, int.class, FIELDS, EXITS, Map.of(), input -> null));
        invalid(r -> r.register("default", KIND, 1, Lot.class, FIELDS, EXITS, Map.of(), null));
        invalid(r -> r.register(
                "default", KIND, 1, Lot.class, Map.of("bad.key", ScalarType.LONG), EXITS, Map.of(), factory));
        invalid(r -> r.register("default", KIND, 1, Lot.class, FIELDS, Set.of("bad.key"), Map.of(), factory));
        invalid(r -> r.register("default", KIND, 1, Lot.class, FIELDS, Set.of(), Map.of(), factory));
        invalid(r -> r.register("default", KIND, 1, Lot.class, FIELDS, EXITS, Map.of(" ", Lot.class), factory));
        invalid(r -> r.register("default", KIND, 1, Lot.class, FIELDS, EXITS, Map.of("inventory", int.class), factory));

        var fields = new HashMap<String, ScalarType>();
        fields.put("holdMs", null);
        invalid(r -> r.register("default", KIND, 1, Lot.class, fields, EXITS, Map.of(), factory));
        fields.clear();
        for (int i = 0; i < 17; i++) fields.put("field" + i, ScalarType.STRING);
        invalid(r -> r.register("default", KIND, 1, Lot.class, fields, EXITS, Map.of(), factory));
        invalid(r -> r.register("default", KIND, 1, Lot.class, FIELDS, fields.keySet(), Map.of(), factory));
    }

    private static void invalid(WorkflowDocumentExtensionContributor contribution) {
        assertThrows(IllegalStateException.class, () -> graph(contribution).validator());
    }

    @Test
    @DisplayName("Both exits are reachable and an unknown entry suppresses reachability errors")
    void followExits() {
        var validator = graph(coolingHold()).validator();
        assertThat(validator.validateScoped("default", parse(COOLING))).containsOnlyKeys("cool");

        var shared = parse(COOLING.replace("\"quarantine\":\"isolate\"", "\"quarantine\":\"pack\""));
        var unreachable = reject(validator, "default", shared, "UNREACHABLE_STEP");
        assertThat(unreachable.violations().toList())
                .extracting(Violation::stepId)
                .containsExactly("isolate");

        for (String target : List.of("missing-private-target", " ", "cool")) {
            var badExit = parse(COOLING.replace("\"release\":\"pack\"", "\"release\":\"" + target + "\""));
            var failure = reject(validator, "default", badExit, "EXTENSION_EXIT_INVALID");
            assertThat(failure.getMessage())
                    .contains("steps[0].exits.release")
                    .doesNotContain("missing-private-target");
        }
        var extra = parse(COOLING.replace("\"release\":", "\"private-key\":\"pack\",\"release\":"));
        assertThat(reject(validator, "default", extra, "EXTENSION_EXIT_INVALID").getMessage())
                .contains("steps[0].exits")
                .doesNotContain("private-key");

        var absent = parse(COOLING.replace("\"initialStep\":\"cool\"", "\"initialStep\":\"absent\""));
        var unknown = reject(validator, "default", absent, "INITIAL_STEP_UNKNOWN");
        assertThat(unknown.violations().toList()).extracting(Violation::code).containsExactly("INITIAL_STEP_UNKNOWN");
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("An extension exit cannot enter a join, a branch or a compensation step")
    void rejectRestrictedExitTargets(DocumentFormat format) {
        var validator = graph(coolingHold()).validator();
        var ordinary = empty.parser().parse(COOLING.getBytes(UTF_8), format);
        assertThat(validator.validateScoped("default", ordinary)).containsOnlyKeys("cool");

        String branches = """
                {"type":"timer","id":"left","fireAt":"PT1S","next":"inside"},
                {"type":"timer","id":"inside","fireAt":"PT1S","next":"merge"}
                """;
        for (String target : List.of("merge", "left", "inside")) {
            String hold = HOLD.replace("\"pack\"", "\"" + target + "\"").replace("\"isolate\"", "\"split\"");
            String text = document(hold, forkAndJoin("left"), branches, TERMINALS);
            var parsed = empty.parser().parse(text.getBytes(UTF_8), format);

            var failure = reject(validator, "default", parsed, "JOIN_REDUCER_UNKNOWN");

            assertInvalidExit(failure, target);
        }

        String compensation = """
                {"type":"compensation","id":"undo","forwardStep":"reserve","target":"cancel","payloadMapper":"lot"}
                """;
        String text = document(HOLD.replace("\"pack\"", "\"undo\""), compensation, TERMINALS);
        var parsed = empty.parser().parse(text.getBytes(UTF_8), format);
        assertInvalidExit(reject(validator, "default", parsed, "EXTENSION_EXIT_INVALID"), "undo");
    }

    private static void assertInvalidExit(WorkflowDefinitionLoadException failure, String target) {
        assertThat(failure.violations().toList()).as(target).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo("EXTENSION_EXIT_INVALID");
            assertThat(v.stepId()).isEqualTo("cool");
            assertThat(v.message()).contains("steps[0].exits.release");
        });
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A fork branch cannot start at or lead to an extension")
    void rejectBranchPlacements(DocumentFormat format) {
        var validator = graph(coolingHold()).validator();
        String timer = """
                {"type":"timer","id":"left","fireAt":"PT1S","next":"cool"}
                """;
        for (String scenario : List.of(
                document(forkAndJoin("cool"), HOLD, TERMINALS),
                document(forkAndJoin("left"), HOLD, timer, TERMINALS))) {
            String text = scenario.replace("\"initialStep\":\"cool\"", "\"initialStep\":\"split\"");
            var parsed = empty.parser().parse(text.getBytes(UTF_8), format);

            var failure = reject(validator, "default", parsed, "EXTENSION_PLACEMENT_INVALID");

            assertThat(failure.violations().toList()).anySatisfy(v -> {
                assertThat(v.code()).isEqualTo("EXTENSION_PLACEMENT_INVALID");
                assertThat(v.stepId()).isEqualTo("cool");
                assertThat(v.message()).contains("steps[3].id");
            });
        }
    }

    private static String forkAndJoin(String start) {
        return """
                {"type":"fork","id":"split","branches":[
                    {"branchId":"a","startStep":"%s"},{"branchId":"b","startStep":"right"}],"join":"merge"},
                {"type":"timer","id":"right","fireAt":"PT1S","next":"merge"},
                {"type":"join","id":"merge","policy":"all-required","reducer":"unregistered",
                 "next":"pack","onFailure":"isolate"}
                """.formatted(start);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("Native and extension errors retain their locations without exposing submitted values")
    void accumulateErrors(DocumentFormat format) {
        var validator = graph(coolingHold()).validator();
        String first = HOLD.replace("\"release\":\"pack\"", "\"release\":\"second\"");
        String invalidTerminals = TERMINALS.replace("lot.broken", "unregistered");
        for (String hold : List.of("\"holdMs\":\"1800000\",", "")) {
            String second = """
                    {"type":"extension","id":"second","kind":"warehouse.cooling-hold","version":1,
                     "inputs":{%s"private-key":"private-value"},"exits":{"release":"pack"}}
                    """.formatted(hold);
            var parsed = empty.parser()
                    .parse(document(first, second, invalidTerminals).getBytes(UTF_8), format);

            var failure = reject(validator, "default", parsed, "FAIL_MESSAGE_FACTORY_UNKNOWN");

            var violations = failure.violations().toList();
            assertThat(violations)
                    .extracting(Violation::code)
                    .containsExactlyInAnyOrder(
                            "EXTENSION_INPUT_INVALID",
                            "EXTENSION_INPUT_INVALID",
                            "EXTENSION_EXIT_INVALID",
                            "FAIL_MESSAGE_FACTORY_UNKNOWN");
            assertThat(violations).allSatisfy(v -> {
                assertThat(v.definitionId()).isEqualTo("cooling");
                assertThat(v.definitionVersion()).isOne();
                assertThat(v.routeIndex()).isNull();
                assertThat(v.message()).doesNotContain("private-key", "private-value", "1800000");
                if (v.code().startsWith("EXTENSION_")) {
                    assertThat(v.stepId()).isEqualTo("second");
                    assertThat(v.message())
                            .contains(
                                    v.code().equals("EXTENSION_INPUT_INVALID")
                                            ? "steps[1].inputs"
                                            : "steps[1].exits.quarantine");
                } else {
                    assertThat(v.stepId()).isEqualTo("isolate");
                }
            });
            assertThat(failure.getMessage())
                    .contains("steps[1].inputs.holdMs", "steps[1].exits.quarantine")
                    .doesNotContain("private-key", "private-value", "1800000");
        }

        for (String unnamed :
                List.of(HOLD.replace("\"id\":\"cool\",", ""), HOLD.replace("\"id\":\"cool\"", "\"id\":\" \""))) {
            var document =
                    empty.parser().parse(document(HOLD, unnamed, TERMINALS).getBytes(UTF_8), format);
            var missing = reject(validator, "default", document, "STEP_ID_MISSING");
            assertThat(missing.violations().toList())
                    .filteredOn(v -> v.code().equals("STEP_ID_MISSING"))
                    .singleElement()
                    .satisfies(v -> {
                        assertThat(v.stepId()).isEqualTo("<invalid>");
                        assertThat(v.message()).contains("position 1");
                    });
        }

        assertIdentityErrors(validator, format);

        String unsafeIdentity = COOLING.replace("\"cooling\"", "\"private-token\\nnext\"");
        for (String text : List.of(unsafeIdentity.replace("1800000", "\"1800000\""), unsafeIdentity)) {
            var document = empty.parser().parse(text.getBytes(UTF_8), format);
            var rejected = assertThrows(
                    WorkflowDefinitionLoadException.class, () -> validator.validateScoped("default", document));
            var errors = rejected.violations().toList();
            assertThat(errors).isNotEmpty().allSatisfy(v -> {
                assertThat(v.definitionId()).doesNotContain("private-token");
                if (v.stepId() != null) assertThat(v.stepId()).doesNotContain("private-token");
                assertThat(v.code()).doesNotContain("private-token");
                assertThat(v.message()).doesNotContain("private-token");
            });
            if (!text.equals(unsafeIdentity)) {
                assertThat(errors).anySatisfy(v -> {
                    assertThat(v.code()).isEqualTo("EXTENSION_INPUT_INVALID");
                    assertThat(v.stepId()).isEqualTo("cool");
                    assertThat(v.message()).contains("steps[0].inputs.holdMs");
                });
            }
            assertThat(rejected.getMessage()).doesNotContain("private-token");
            assertThat(rejected.getCause()).isNull();
        }

        String unsafe = HOLD.replace("\"id\":\"cool\"", "\"id\":\"private-token\\nnext\"")
                .replace("\"pack\"", "\"cool\"")
                .replace("\"isolate\"", "\"cool\"");
        String duplicates = document("{\"type\":\"complete\",\"id\":\"cool\"}", unsafe, unsafe);
        var parsed = empty.parser().parse(duplicates.getBytes(UTF_8), format);
        var failure = reject(validator, "default", parsed, "EXTENSION_INVALID");
        assertThat(failure.getMessage()).contains("<invalid>").doesNotContain("private-token");
        assertThat(failure.violations().toList()).allSatisfy(v -> {
            assertThat(v.stepId()).isEqualTo("<invalid>");
            assertThat(v.message()).doesNotContain("private-token");
            if (!v.code().startsWith("EXTENSION_")) assertThat(v.message()).contains("<invalid>");
        });
        assertThat(failure.violations().toList())
                .filteredOn(v -> !v.code().startsWith("EXTENSION_"))
                .extracting(Violation::code)
                .containsExactlyInAnyOrder("STEP_ID_DUPLICATE", "UNREACHABLE_STEP");
    }

    private void assertIdentityErrors(WorkflowDefinitionDocumentValidator validator, DocumentFormat format) {
        String nativeOnly = document("{\"type\":\"decision\",\"id\":\"pack\"}")
                .replace("\"initialStep\":\"cool\"", "\"initialStep\":\"pack\"");
        String mixed = COOLING.replace("1800000", "\"1800000\"").replace("\"complete\"", "\"decision\"");
        record Identity(String field, String group, String error) {}
        for (var identity : List.of(
                new Identity("", "<unknown>", "DEFINITION_ID_BLANK"),
                new Identity("\"definitionId\":\"\",", "<unknown>", "DEFINITION_ID_BLANK"),
                new Identity("\"definitionId\":\"  \",", "<unknown>", "DEFINITION_ID_BLANK"),
                new Identity("\"definitionId\":\"cooling\",", "cooling", null),
                new Identity("\"definitionId\":\"private-token\\nnext\",", "<invalid>", "DEFINITION_ID_INVALID"))) {
            for (boolean hasExtension : List.of(true, false)) {
                String text =
                        (hasExtension ? mixed : nativeOnly).replace("\"definitionId\":\"cooling\",", identity.field());
                var doc = empty.parser().parse(text.getBytes(UTF_8), format);
                boolean nativeControl = !hasExtension && "DEFINITION_ID_INVALID".equals(identity.error());
                for (boolean scoped : List.of(true, false)) {
                    var failure = assertThrows(WorkflowDefinitionLoadException.class, () -> {
                        if (scoped) validator.validateScoped("default", doc);
                        else validator.validateOrThrow(doc);
                    });
                    var expected = new HashMap<String, String>();
                    expected.put("DECISION_DEFAULT_MISSING", "pack");
                    if (hasExtension)
                        expected.put(scoped ? "EXTENSION_INPUT_INVALID" : "EXTENSION_UNAVAILABLE", "cool");
                    if (!nativeControl && identity.error() != null) expected.put(identity.error(), null);
                    var violations = failure.violations().toList();
                    assertThat(violations)
                            .extracting(Violation::code)
                            .containsExactlyInAnyOrderElementsOf(expected.keySet());
                    assertThat(violations).allSatisfy(v -> {
                        assertThat(v.stepId()).isEqualTo(expected.get(v.code()));
                        assertThat(v.routeIndex()).isNull();
                        assertThat(v.definitionVersion()).isOne();
                        if (!nativeControl) assertThat(v.definitionId()).isEqualTo(identity.group());
                    });
                    if (!nativeControl)
                        assertThat(failure.getMessage())
                                .contains(identity.group())
                                .doesNotContain("private-token");
                    if (hasExtension && scoped) assertThat(failure.getMessage()).contains("steps[0].inputs.holdMs");
                }
            }
        }
    }

    @Test
    @DisplayName("A grant requires the exact scope, kind, version and indexed state, even for an assignable type")
    void rejectForeignGrant() {
        var validator = graph(coolingHold()).validator();
        var original = parse(COOLING);
        assertThat(validator.validateScoped("default", original)).containsOnlyKeys("cool");
        assertThat(validator.validate(original).toList())
                .extracting(Violation::code)
                .containsExactly("EXTENSION_UNAVAILABLE");

        var foreign = reject(validator, "east", original, "EXTENSION_UNAVAILABLE");
        assertThat(foreign.getMessage()).doesNotContain(KIND, "default", "holdMs", "Lot");
        reject(validator, "default", parse(COOLING.replace("\"version\":1", "\"version\":2")), "EXTENSION_UNAVAILABLE");
        var unknown =
                reject(validator, "default", parse(COOLING.replace(KIND, "private.kind")), "EXTENSION_UNAVAILABLE");
        assertThat(unknown.getMessage()).doesNotContain(KIND, "private.kind");

        for (String invalid : List.of(
                COOLING.replace("\"version\":1,", ""),
                COOLING.replace("\"version\":1", "\"version\":0"),
                COOLING.replace("\"kind\":\"" + KIND + "\",", ""),
                COOLING.replace(KIND, "hold"))) {
            reject(validator, "default", parse(invalid), "EXTENSION_INVALID");
        }

        var assignable = graph(r -> r.register("default", KIND, 1, Object.class, FIELDS, EXITS, Map.of(), input -> {
                    factoryCalls++;
                    throw new AssertionError("Wrong state selected");
                }))
                .validator();
        var mismatch = reject(assignable, "default", original, "EXTENSION_STATE_TYPE_MISMATCH");
        assertThat(mismatch.getMessage()).doesNotContain("java.lang.Object", "Lot");

        var noState = parse(COOLING.replace("\"stateType\":\"lot\",", "").replace("1800000", "\"1800000\""));
        var unresolved = reject(validator, "default", noState, "STATE_TYPE_MISSING");
        assertThat(unresolved.violations().toList())
                .extracting(Violation::code)
                .contains("EXTENSION_INPUT_INVALID")
                .doesNotContain("EXTENSION_STATE_TYPE_MISMATCH");
        assertThat(unresolved.getMessage()).contains("steps[0].inputs.holdMs");
    }

    @Test
    @DisplayName("Input and exit counts, Unicode lengths and placement counts have inclusive limits")
    void boundCheckedInputs() {
        var fields = new HashMap<String, ScalarType>();
        var exits = new HashSet<String>();
        var inputs = new StringJoiner(",");
        var targets = new StringJoiner(",");
        String label = "\uD83D\uDE9A".repeat(255);
        String terminal = "\uD83D\uDCE6".repeat(255);
        for (int i = 0; i < 16; i++) {
            fields.put(
                    "field" + i,
                    switch (i) {
                        case 0 -> ScalarType.STRING;
                        case 1 -> ScalarType.BOOLEAN;
                        default -> ScalarType.LONG;
                    });
            exits.add("exit" + i);
            String value =
                    switch (i) {
                        case 0 -> "\"" + label + "\"";
                        case 1 -> "true";
                        default -> "42";
                    };
            inputs.add("\"field" + i + "\":" + value);
            targets.add("\"exit" + i + "\":\"" + terminal + "\"");
        }
        var validator = graph(r -> {
                    r.register("default", KIND, 1, Lot.class, fields, exits, Map.of(), factory);
                    r.register("default", "warehouse.pass", 1, Lot.class, Map.of(), Set.of("next"), Map.of(), factory);
                })
                .validator();
        String boundary =
                document("""
                {"type":"extension","id":"cool","kind":"warehouse.cooling-hold","version":1,
                 "inputs":{%s},"exits":{%s}}
                """.formatted(inputs, targets), "{\"type\":\"complete\",\"id\":\"" + terminal + "\"}");

        assertThat(validator.validateScoped("default", parse(boundary))).containsOnlyKeys("cool");
        for (String excess : List.of(
                boundary.replace("\"field0\":", "\"extra\":1,\"field0\":"),
                boundary.replace("\"exit0\":", "\"extra\":\"" + terminal + "\",\"exit0\":"),
                boundary.replace(label, label + "x"),
                boundary.replace(terminal, terminal + "x"))) {
            reject(validator, "default", parse(excess), "EXTENSION_LIMIT");
        }
        reject(validator, "default", parse(boundary.replace("true", "\"true\"")), "EXTENSION_INPUT_INVALID");
        reject(validator, "default", parse(boundary.replace("\"" + label + "\"", "1")), "EXTENSION_INPUT_INVALID");

        var bindings = validator.validateScoped("default", parse(chain(32)));
        assertThat(bindings).hasSize(32).containsKeys("cool", "pass31");
        reject(validator, "default", parse(chain(33)), "EXTENSION_LIMIT");
        reject(validator, "default", parse(chain(1).replace("\"inputs\":{},", "")), "EXTENSION_INPUT_INVALID");
        reject(
                validator,
                "default",
                parse(chain(1).replace(",\"exits\":{\"next\":\"pack\"}", "")),
                "EXTENSION_EXIT_INVALID");
    }

    private static String chain(int size) {
        var steps = new StringJoiner(",");
        for (int i = 0; i < size; i++) {
            String id = i == 0 ? "cool" : "pass" + i;
            String next = i + 1 == size ? "pack" : "pass" + (i + 1);
            steps.add("""
                    {"type":"extension","id":"%s","kind":"warehouse.pass","version":1,
                     "inputs":{},"exits":{"next":"%s"}}
                    """.formatted(id, next));
        }
        return document(steps.toString(), "{\"type\":\"complete\",\"id\":\"pack\"}");
    }

    private static String document(String... steps) {
        return """
                {"definitionId":"cooling","definitionVersion":1,"stateType":"lot","contract":"warehouse",
                 "startPayloadType":"lot","initialStateMapper":"lot.identity","initialStep":"cool","steps":[%s]}
                """.formatted(String.join(",", steps));
    }

    private WorkflowDefinitionDocument parse(String text) {
        return empty.parser().parse(text.getBytes(UTF_8), JSON);
    }

    private static WorkflowDefinitionLoadException reject(
            WorkflowDefinitionDocumentValidator validator,
            String scope,
            WorkflowDefinitionDocument document,
            String code) {
        var failure =
                assertThrows(WorkflowDefinitionLoadException.class, () -> validator.validateScoped(scope, document));
        assertThat(failure.violations().toList()).extracting(Violation::code).contains(code);
        return failure;
    }

    private static Reader graph(WorkflowDocumentExtensionContributor... contributors) {
        return DaggerDocumentExtensionGrantTest_Reader.builder()
                .grants(new Grants(Set.of(contributors)))
                .build();
    }

    @WorkflowType("lot")
    record Lot(String id) {}

    @WorkflowContract("warehouse")
    interface Warehouse {}

    @Module(
            includes = {WorkflowDefinitionModule.class, InMemoryDefinitionRegistryModule.class, WorkflowCoreModule.class
            })
    abstract static class WarehouseModule {
        @Provides
        @IntoSet
        static WorkflowTypeCatalog catalog() {
            return () -> List.of(
                    new WorkflowTypeCatalogEntry(Kind.CONTRACT, "warehouse", Warehouse.class),
                    new WorkflowTypeCatalogEntry(Kind.TYPE, "lot", Lot.class));
        }

        @Provides
        @IntoSet
        static StartStateMapperContributor identity() {
            return b -> b.register(new NamedStartStateMapper<>("lot.identity", Lot.class, Lot.class, lot -> lot));
        }

        @Provides
        @IntoSet
        static FailMessageFactoryContributor broken() {
            return b -> b.register(new NamedFailMessageFactory<>("lot.broken", Lot.class, lot -> "broken seal"));
        }
    }

    @Module
    static class Grants {
        private final Set<WorkflowDocumentExtensionContributor> contributors;

        Grants(Set<WorkflowDocumentExtensionContributor> contributors) {
            this.contributors = contributors;
        }

        @Provides
        @ElementsIntoSet
        Set<WorkflowDocumentExtensionContributor> contributors() {
            return contributors;
        }
    }

    @Singleton
    @Component(modules = WarehouseModule.class)
    interface EmptyReader {
        WorkflowDefinitionParser parser();

        WorkflowDefinitionDocumentValidator validator();
    }

    @Singleton
    @Component(modules = {WarehouseModule.class, Grants.class})
    interface Reader {
        WorkflowDefinitionDocumentValidator validator();
    }
}
