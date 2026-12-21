// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.parser;

import static dev.vertique.workflow.definition.parser.DocumentFormat.JSON;
import static dev.vertique.workflow.definition.parser.DocumentFormat.YAML;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.workflow.contract.WorkflowContract;
import dev.vertique.workflow.definition.callbacks.FailMessageFactoryContributor;
import dev.vertique.workflow.definition.callbacks.NamedFailMessageFactory;
import dev.vertique.workflow.definition.callbacks.NamedStartStateMapper;
import dev.vertique.workflow.definition.callbacks.StartStateMapperContributor;
import dev.vertique.workflow.definition.compiler.WorkflowDefinitionCompiler;
import dev.vertique.workflow.definition.di.WorkflowDefinitionModule;
import dev.vertique.workflow.definition.pipeline.WorkflowDefinitionPipeline;
import dev.vertique.workflow.definition.schema.ExtensionStep;
import dev.vertique.workflow.definition.schema.WorkflowDefinitionDocument;
import dev.vertique.workflow.definition.service.DocumentDefinitionLoader;
import dev.vertique.workflow.definition.service.WorkflowDefinitionBootstrap;
import dev.vertique.workflow.definition.service.WorkflowDefinitionService;
import dev.vertique.workflow.definition.source.DefinitionResource;
import dev.vertique.workflow.definition.source.SourceMetadata;
import dev.vertique.workflow.definition.validator.Violation;
import dev.vertique.workflow.definition.validator.WorkflowDefinitionLoadException;
import dev.vertique.workflow.di.WorkflowCoreModule;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.engine.testsupport.InMemoryDefinitionRegistryModule;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.DefinitionKind;
import dev.vertique.workflow.registry.store.DefinitionProvenance;
import dev.vertique.workflow.registry.store.DefinitionStatus;
import dev.vertique.workflow.registry.store.WorkflowDefinitionRecord;
import dev.vertique.workflow.registry.store.WorkflowDefinitionRegistryStore;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import dev.vertique.workflow.types.WorkflowType;
import dev.vertique.workflow.types.WorkflowTypeCatalog;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry.Kind;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Verifies the literal extension wire format and the boundary between new and stored documents. */
class ExtensionEnvelopeTest {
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

    private static final String COOLING_JSON = """
            {
              "definitionId": "cooling", "definitionVersion": 1,
              "stateType": "lot", "contract": "warehouse",
              "startPayloadType": "lot", "initialStateMapper": "lot.identity",
              "initialStep": "cool",
              "steps": [
                {"type": "extension", "id": "cool", "kind": "warehouse.cooling-hold", "version": 1,
                 "inputs": {"holdMs": 1800000}, "exits": {"release": "pack", "quarantine": "isolate"}},
                {"type": "complete", "id": "pack"},
                {"type": "fail", "id": "isolate", "errorType": "BrokenSeal", "messageFactory": "lot.broken"}
              ]
            }
            """;

    private final WorkflowDefinitionParser parser = ProductionParserFixture.parser();
    private final Reader reader = DaggerExtensionEnvelopeTest_Reader.create();

    @Test
    @DisplayName("YAML and JSON encode the same cooling hold")
    void readBothFormats() {
        WorkflowDefinitionDocument yaml = parser.parse(COOLING_YAML.getBytes(UTF_8), YAML);
        WorkflowDefinitionDocument json = parser.parse(COOLING_JSON.getBytes(UTF_8), JSON);

        assertThat(json).isEqualTo(yaml);
        var hold = assertInstanceOf(ExtensionStep.class, yaml.steps().getFirst());
        assertThat(hold)
                .isEqualTo(new ExtensionStep(
                        "cool",
                        "warehouse.cooling-hold",
                        1,
                        Map.of("holdMs", 1800000L),
                        Map.of("release", "pack", "quarantine", "isolate")));
        assertThat(hold.inputs().get("holdMs")).isEqualTo(1800000L);
        assertThrows(UnsupportedOperationException.class, () -> hold.inputs().clear());
        assertThrows(UnsupportedOperationException.class, () -> hold.exits().clear());
    }

    @Test
    @DisplayName("An extension owns snapshots of its literal inputs and exits")
    void snapshotMaps() {
        var inputs = new HashMap<String, Object>(Map.of("holdMs", 1L));
        var exits = new HashMap<>(Map.of("release", "pack"));
        var step = new ExtensionStep("cool", "warehouse.cooling-hold", 1, inputs, exits);

        inputs.clear();
        exits.clear();

        assertThat(step.inputs()).containsEntry("holdMs", 1L);
        assertThat(step.exits()).containsEntry("release", "pack");
    }

    @Test
    @DisplayName("Quoted YAML strings stay distinct from booleans and signed integer tokens")
    void retainScalarTypes() {
        String text = COOLING_YAML.replace(
                "holdMs: 1800000",
                "a: yes, b: on, c: 'yes', d: 'on', e: '1800000', f: -9223372036854775808, g: 9223372036854775807");
        var parsed = parser.parse(text.getBytes(UTF_8), YAML);
        var step = assertInstanceOf(ExtensionStep.class, parsed.steps().getFirst());
        assertThat(step.inputs())
                .isEqualTo(Map.of(
                        "a",
                        true,
                        "b",
                        true,
                        "c",
                        "yes",
                        "d",
                        "on",
                        "e",
                        "1800000",
                        "f",
                        Long.MIN_VALUE,
                        "g",
                        Long.MAX_VALUE));
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("New documents reject duplicates, undeclared properties and scalar coercion safely")
    void rejectInvalidSyntax(DocumentFormat format) {
        reject(format, legacy(format));
        reject(format, builtIn(format).replace("complete", "private-token"));
        reject(format, COOLING_JSON.replace("\"extension\"", "\"private-token\""));
        reject(format, COOLING_JSON.replace("\"steps\":", "\"private-token\": 1, \"steps\":"));
        for (String key : List.of("scope", "target", "callback", "class", "expression", "credential", "$schema")) {
            reject(format, COOLING_JSON.replace("\"kind\":", "\"" + key + "\": \"private-token\", \"kind\":"));
        }
        for (String value : List.of("null", "[]", "{}", "0.5", "9223372036854775808", "-9223372036854775809")) {
            reject(format, COOLING_JSON.replace("1800000", value));
        }
        for (String version : List.of("\"1\"", "true", "1.0", "null", "2147483648", "-2147483649")) {
            reject(format, COOLING_JSON.replace("\"version\": 1", "\"version\": " + version));
        }
        reject(format, COOLING_JSON.replace("\"id\": \"cool\"", "\"id\": true"));
        reject(format, COOLING_JSON.replace("\"warehouse.cooling-hold\"", "42"));
        reject(format, COOLING_JSON.replace("\"release\": \"pack\"", "\"release\": 1"));
        reject(format, COOLING_JSON.replace("{\"holdMs\": 1800000}", "null"));
        reject(format, COOLING_JSON.replace("{\"release\": \"pack\", \"quarantine\": \"isolate\"}", "[]"));
    }

    @Test
    @DisplayName("YAML integers must be decimal even before the extension discriminator")
    void rejectNonDecimalIntegers() {
        String lateType =
                COOLING_YAML.replace("type: extension\n    ", "").replace("exits:", "type: extension\n    exits:");
        for (String token : List.of("0x1F", "1_000", "012")) {
            for (String source : List.of(COOLING_YAML, lateType)) {
                reject(YAML, source.replace("1800000", token));
                reject(YAML, source.replace("version: 1", "version: " + token));
            }
        }
    }

    private void reject(DocumentFormat format, String text) {
        var failure = assertThrows(
                WorkflowDefinitionParseException.class, () -> parser.parse(text.getBytes(UTF_8), format), text);
        assertSafe(format, failure);
    }

    private static void assertSafe(DocumentFormat format, WorkflowDefinitionParseException failure) {
        assertThat(failure.getMessage())
                .contains(format.name())
                .doesNotContain("private-token")
                .containsPattern("(?i)line\\D*[1-9]\\d*\\D+column\\D*[1-9]\\d*");
        assertThat(failure.getCause()).isNull();
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A complete step cannot redefine its id")
    void rejectRepeatedStepId(DocumentFormat format) {
        reject(format, repeatedId(format));
    }

    @Test
    @DisplayName("A duplicate JSON header points within the repeated key's source line without exposing source text")
    void locateDuplicateJsonHeader() {
        String text = """
                {
                  "definitionId": "private-token",
                  "definitionVersion": 1,
                  "definitionId": "cooling",
                  "steps": []
                }
                """;

        var failure =
                assertThrows(WorkflowDefinitionParseException.class, () -> parser.parse(text.getBytes(UTF_8), JSON));

        assertSafe(JSON, failure);
        assertThat(failure.getMessage()).doesNotContain("definitionId", "cooling");
        var position = Pattern.compile("line (\\d+), column (\\d+)").matcher(failure.getMessage());
        assertThat(position.find()).isTrue();
        assertThat(Integer.parseInt(position.group(1))).isEqualTo(4);
        assertThat(Integer.parseInt(position.group(2)))
                .isBetween(3, text.lines().toList().get(3).length());
    }

    @Test
    @DisplayName("An unknown JSON step type reports the binding location without revealing the discriminator")
    void locateUnknownJsonType() {
        String text = """
                {
                  "definitionId": "cooling",
                  "definitionVersion": 1,
                  "steps": [
                    {"type": "private-token", "id": "cool"}
                  ]
                }
                """;
        var failure =
                assertThrows(WorkflowDefinitionParseException.class, () -> parser.parse(text.getBytes(UTF_8), JSON));

        assertSafe(JSON, failure);
        assertThat(failure.getMessage()).doesNotContain("known type ids", "cooling");
        var position = Pattern.compile("line (\\d+), column (\\d+)").matcher(failure.getMessage());
        assertThat(position.find()).isTrue();
        assertThat(Integer.parseInt(position.group(1))).isEqualTo(5);
        assertThat(Integer.parseInt(position.group(2)))
                .isBetween(5, text.lines().toList().get(4).length());
    }

    @Test
    @DisplayName("An ungranted hold reaches both terminals but cannot be loaded or emitted directly")
    void followParsedExits() {
        var source = resource(COOLING_YAML, YAML);
        var failure = assertThrows(
                WorkflowDefinitionLoadException.class, () -> reader.pipeline().load(source));

        assertThat(failure.violations().toList()).extracting(Violation::code).containsExactly("EXTENSION_UNAVAILABLE");
        var document = parser.parse(source.content(), YAML);
        assertThrows(WorkflowDefinitionException.class, () -> reader.compiler()
                .emit(new WorkflowBuilder<Lot>(), Lot.class, Warehouse.class, document));
    }

    @Test
    @DisplayName("An already emitted id cannot hide an unchecked extension from the compiler")
    void rejectShadowedExtensionBeforeInit() {
        String text = COOLING_YAML.replace("steps:\n", "steps:\n  - {type: complete, id: cool}\n");
        var document = parser.parse(text.getBytes(UTF_8), YAML);
        var builder = new WorkflowBuilder<Lot>();

        assertThrows(WorkflowDefinitionException.class, () -> reader.compiler()
                .emit(builder, Lot.class, Warehouse.class, document));

        assertThat(builder.startPayloadType()).isNull();
        assertThat(builder.initialState()).isNull();
    }

    @Test
    @DisplayName("A definition id cannot repeat an unsafe extension id in structured or formatted errors")
    void redactMatchingDefinitionId() {
        String text = COOLING_YAML
                .replace("definitionId: cooling", "definitionId: \"private-token\\nnext\"")
                .replace("id: cool", "id: \"private-token\\nnext\"");

        var failure = assertThrows(
                WorkflowDefinitionLoadException.class, () -> reader.pipeline().load(resource(text, YAML)));

        assertThat(failure.violations().toList()).isNotEmpty().allSatisfy(v -> {
            assertThat(v.definitionId()).doesNotContain("private-token");
            assertThat(v.message()).doesNotContain("private-token");
        });
        assertThat(failure.getMessage()).doesNotContain("private-token");
    }

    @Test
    @DisplayName("A blank extension id leaves the native timer's unknown destination diagnostic intact")
    void preserveTimerReasonAlongsideBlankId() {
        String text = COOLING_YAML
                .replace("id: cool", "id: ' '")
                .replace("steps:\n", "steps:\n  - {type: timer, id: cool, fireAt: PT1S, next: missing}\n");

        var failure = assertThrows(
                WorkflowDefinitionLoadException.class, () -> reader.pipeline().load(resource(text, YAML)));

        assertThat(failure.violations().toList())
                .filteredOn(v -> v.code().equals("STEP_NEXT_UNKNOWN"))
                .singleElement()
                .satisfies(v -> {
                    assertThat(v.stepId()).isEqualTo("cool");
                    assertThat(v.message()).contains("next", "missing");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"next", "known step ids: ["})
    @DisplayName("Duplicate and unreachable diagnostics hide newline-bearing extension ids")
    void redactInvalidIds(String suffix) {
        String hold = """
                  - type: extension
                    id: "private-token\\n%s"
                    kind: warehouse.cooling-hold
                    version: 1
                    inputs: {holdMs: 1800000}
                    exits: {release: cool, quarantine: cool}
                """.formatted(suffix);
        String text = builtIn(YAML)
                .replace(
                        "steps: [{type: complete, id: cool}]",
                        "steps:\n  - {type: complete, id: cool}\n" + hold.repeat(2));

        var failure = assertThrows(
                WorkflowDefinitionLoadException.class, () -> reader.pipeline().load(resource(text, YAML)));

        assertThat(failure.getMessage()).contains("<invalid>").doesNotContain("private-token");
        assertThat(failure.violations().toList()).allSatisfy(v -> {
            assertThat(v.stepId()).isEqualTo("<invalid>");
            assertThat(v.message()).doesNotContain("private-token");
        });
        assertThat(failure.violations().toList())
                .filteredOn(v -> !v.code().startsWith("EXTENSION_"))
                .extracting(Violation::code)
                .containsExactlyInAnyOrder("STEP_ID_DUPLICATE", "UNREACHABLE_STEP");
    }

    @Test
    @DisplayName("The public parser and pipeline cannot accept unchecked stored source directly")
    void requireCheckedStoredSource() {
        var storedType = dev.vertique.workflow.registry.store.WorkflowDefinitionDocument.class;
        for (Class<?> entryPoint : List.of(WorkflowDefinitionParser.class, WorkflowDefinitionPipeline.class)) {
            assertThat(entryPoint.getMethods())
                    .as("public methods of %s accepting unchecked stored source", entryPoint.getSimpleName())
                    .noneMatch(method -> List.of(method.getParameterTypes()).contains(storedType));
        }
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("Only stored built-ins retain typed binding of a repeated definition id")
    void preserveStoredBuiltIns(DocumentFormat format) {
        var row = storedRow(format);
        var source = storedText(row, legacy(format));
        var loader = reader.loader();

        var definition = loader.load(row, source);

        assertThat(definition.definitionId()).isEqualTo("cooling");
        assertThat(reader.pipeline().nameBinding(definition)).isEqualTo(row.nameBinding());
        assertThat(loader.planHash(definition, row.nameBinding())).isEqualTo(row.planHash());
        assertThat(source.document()).isEqualTo(legacy(format));
        assertSafe(
                format,
                assertThrows(
                        WorkflowDefinitionParseException.class,
                        () -> loader.load(row, storedText(row, repeatedId(format)))));
    }

    @Test
    @DisplayName("A YAML tag can still select a built-in complete step")
    void preserveTaggedBuiltIn() {
        String text = builtIn(YAML).replace("steps: [{type: complete, id: cool}]", "steps:\n  - !complete {id: cool}");
        assertBuiltInReplay(YAML, text);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A wrapper array can still select a built-in complete step")
    void preserveWrappedBuiltIn(DocumentFormat format) {
        String text = format == YAML
                ? builtIn(YAML).replace("{type: complete, id: cool}", "[complete, {id: cool}]")
                : builtIn(JSON)
                        .replace("{\"type\": \"complete\", \"id\": \"cool\"}", "[\"complete\", {\"id\": \"cool\"}]");
        assertBuiltInReplay(format, text);
    }

    private void assertBuiltInReplay(DocumentFormat format, String text) {
        assertBuiltInReplay(format, text, storedRow(format));
    }

    private void assertBuiltInReplay(DocumentFormat format, String text, WorkflowDefinitionRecord row) {
        String repeated = withRepeatedHeader(format, text);
        var loader = reader.loader();

        assertThat(reader.pipeline().load(resource(text, format)).planHash()).isEqualTo(row.planHash());
        reject(format, repeated);
        for (String source : List.of(text, repeated)) {
            var definition = loader.load(row, storedText(row, source));
            assertThat(definition.definitionId()).isEqualTo("cooling");
            assertThat(reader.pipeline().nameBinding(definition)).isEqualTo(row.nameBinding());
            assertThat(loader.planHash(definition, row.nameBinding())).isEqualTo(row.planHash());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{type: *complete, id: complete}", "[*complete, {id: complete}]"})
    @DisplayName("A built-in YAML alias keeps the typed reader's meaning with and without a repeated stored header")
    void preserveBuiltInAlias(String step) throws IOException {
        String canonical = builtIn(YAML)
                .replace("initialStep: cool", "initialStep: complete")
                .replace("id: cool", "id: complete");
        String text = canonical
                .replace("initialStep: complete", "initialStep: &complete complete")
                .replace("{type: complete, id: complete}", step);
        var mapper = new WorkflowDefinitionMapperFactory().yamlMapper();
        var expected = mapper.readValue(canonical.getBytes(UTF_8), WorkflowDefinitionDocument.class);

        var row = storedRow(YAML, canonical);
        String shadowed =
                text.replace("initialStateMapper: lot.identity", "initialStateMapper: &complete lot.identity");
        String afterSelector =
                text.replace("initialStateMapper: lot.identity\n", "") + "\ninitialStateMapper: &complete lot.identity";
        String aliasInId = text.replace("id: complete", "&complete id: *complete");
        for (String variant : List.of(text, shadowed, afterSelector, aliasInId)) {
            for (String source : List.of(variant, withRepeatedHeader(YAML, variant))) {
                assertThat(mapper.readValue(source.getBytes(UTF_8), WorkflowDefinitionDocument.class))
                        .isEqualTo(expected);
            }
            assertBuiltInReplay(YAML, variant, row);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{type: *complete, id: complete}", "[*complete, {id: complete}]"})
    @DisplayName("A YAML selector after multibyte text in a flow sequence still requires a matching anchor")
    void checkAliasAfterMultibyteText(String step) {
        String canonical = builtIn(YAML)
                .replace("initialStep: cool", "initialStep: café🚚")
                .replace("{type: complete, id: cool}", """
                        {type: timer, id: café🚚, fireAt: PT1S, next: complete}, {type: complete, id: complete}""");
        var row = storedRow(YAML, canonical);
        String alias = canonical.replace("{type: complete, id: complete}", step);
        String matching = alias.replace("next: complete", "next: &complete complete");
        String conflicting = alias.replace("id: café🚚", "id: &complete café🚚");

        assertBuiltInReplay(YAML, matching, row);
        rejectBoth(row, conflicting);
        rejectBoth(row, withRepeatedHeader(YAML, conflicting));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{type: *complete, id: cool}", "[*complete, {id: cool}]"})
    @DisplayName("Neither an extension anchor value nor an extension alias name permits stored duplicate binding")
    void rejectExtensionAlias(String step) {
        String text = builtIn(YAML).replace("{type: complete, id: cool}", step);
        var row = storedRow(YAML);
        rejectBoth(row, "definitionId: &complete extension\n" + text);
        rejectBoth(row, "definitionId: &extension private-token\n" + text.replace("*complete", "*extension"));
        rejectBoth(row, text.replace("initialStep: cool", "initialStep: &complete extension"));
        rejectBoth(
                row,
                text.replace("initialStep: cool", "initialStep: &extension complete")
                        .replace("*complete", "*extension"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{type: *complete, id: complete}", "[*complete, {id: complete}]"})
    @DisplayName("A YAML discriminator alias needs a matching scalar anchor before it is used")
    void rejectAmbiguousBuiltInAlias(String step) {
        String text = builtIn(YAML)
                .replace("initialStep: cool", "initialStep: complete")
                .replace("{type: complete, id: cool}", step);
        var row = storedRow(YAML);
        rejectBoth(row, text);
        rejectBoth(row, text.replace("id: complete", "id: &complete complete"));
        rejectBoth(row, text.replace("initialStep: complete", "initialStep: &complete private-token"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{type: *complete, id: complete}", "[*complete, {id: complete}]"})
    @DisplayName("A later scalar or container cannot reuse a trusted built-in anchor before the discriminator")
    void rejectRedefinedAlias(String step) {
        String text = builtIn(YAML)
                .replace("initialStep: cool", "initialStep: &complete complete")
                .replace("{type: complete, id: cool}", step);
        var row = storedRow(YAML);
        rejectBoth(
                row,
                text.replace("initialStateMapper: lot.identity\n", "")
                        .replace("steps:", "initialStateMapper: &complete lot.identity\nsteps:"));
        rejectBoth(row, text.replace("steps:", "steps: &complete"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{type: *complete, id: complete}", "[*complete, {id: complete}]"})
    @DisplayName("A second selector sees a conflicting rebind even when a later steps list overwrites it")
    void rejectReboundSecondSelector(String step) {
        String first = step.replace("id: complete", "id: &complete private-token");
        String text = builtIn(YAML)
                .replace("initialStep: cool", "initialStep: &complete complete")
                .replace("{type: complete, id: cool}", first + ", " + step);
        var row = storedRow(YAML);
        rejectBoth(row, text);
        rejectBoth(row, text + "\nsteps: [{type: complete, id: complete}]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{type: *complete, id: complete}", "[*complete, {id: complete}]"})
    @DisplayName("A matching anchor after the selector cannot repair a conflicting earlier binding")
    void rejectSelectorBeforeMatchingRebind(String step) {
        String text = builtIn(YAML)
                .replace("initialStateMapper: lot.identity", "initialStateMapper: &complete lot.identity")
                .replace("initialStep: cool\n", "")
                .replace("{type: complete, id: cool}", step);
        rejectBoth(storedRow(YAML), text + "\ninitialStep: &complete complete");
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A stored built-in can overwrite an earlier null step if typed binding discards it")
    void preserveOverwrittenNullStep(DocumentFormat format) throws IOException {
        String clean = builtIn(format);
        String repeated = format == YAML
                ? clean.replace("steps:", "steps: [null]\nsteps:")
                : clean.replace("\"steps\":", "\"steps\": [null], \"steps\":");
        var mappers = new WorkflowDefinitionMapperFactory();
        var mapper = format == YAML ? mappers.yamlMapper() : mappers.jsonMapper();
        assertThat(mapper.readValue(repeated.getBytes(UTF_8), WorkflowDefinitionDocument.class))
                .isEqualTo(mapper.readValue(clean.getBytes(UTF_8), WorkflowDefinitionDocument.class));
        reject(format, repeated);

        var row = storedRow(format);
        var definition = reader.loader().load(row, storedText(row, repeated));

        assertThat(reader.pipeline().nameBinding(definition)).isEqualTo(row.nameBinding());
        assertThat(reader.loader().planHash(definition, row.nameBinding())).isEqualTo(row.planHash());
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A null step that survives binding is rejected on both paths")
    void rejectSurvivingNullStep(DocumentFormat format) {
        String text = builtIn(format).replace("[{", "[null, {");
        rejectBoth(storedRow(format), text);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("Repeated steps cannot hide a wrapped extension behind a built-in")
    void rejectHiddenWrappedExtension(DocumentFormat format) {
        String text = format == YAML
                ? builtIn(YAML)
                        .replace("steps:", "steps: [[extension, {id: cool, inputs: {private-token: 1}}]]\nsteps:")
                : builtIn(JSON)
                        .replace(
                                "\"steps\":",
                                "\"st\\u0065ps\": [[\"extension\", {\"id\": \"cool\", \"inputs\": {\"private-token\": 1}}]], \"steps\":");
        rejectBoth(storedRow(format), text);
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("Stored source metadata cannot relax package, pipeline or service admission")
    void rejectLegacyAdmissions(DocumentFormat format) throws Exception {
        var source = resource(legacy(format), format);
        var bootstrap = new WorkflowDefinitionBootstrap(
                reader.pipeline(), Set.of(() -> List.of(source)), reader.store(), Optional.empty());

        assertThrows(
                WorkflowDefinitionParseException.class, () -> reader.pipeline().load(source));
        var failure = assertThrows(
                WorkflowDefinitionLoadException.class, () -> bootstrap.contribute(new DefaultWorkflowRegistry()));
        assertThat(failure.violations().toList()).extracting(Violation::code).containsExactly("DOCUMENT_PARSE_FAILURE");
        var result = reader.service().load(WorkflowScopes.DEFAULT, source.content(), format, source.metadata());
        assertThatThrownBy(
                        () -> result.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(WorkflowDefinitionParseException.class);
        var key = new DefinitionKey(WorkflowScopes.DEFAULT, "cooling", 1);
        assertThat(reader.store()
                        .find(key)
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(5, TimeUnit.SECONDS))
                .isEmpty();
    }

    @ParameterizedTest
    @EnumSource(DocumentFormat.class)
    @DisplayName("A duplicate anywhere excludes an extension from stored compatibility in either key order")
    void rejectAmbiguousStoredSteps(DocumentFormat format) {
        var row = storedRow(format);
        String steps = "\"steps\":";
        String complete = "[{\"type\": \"complete\", \"id\": \"cool\"}]";
        String type = "\"type\": \"extension\"";
        String other = "\"type\": \"complete\"";
        for (String text : List.of(
                COOLING_JSON.replace("\"definitionId\":", "\"definitionId\": \"old\", \"definitionId\":"),
                COOLING_JSON.replace("\"holdMs\":", "\"holdMs\": 0, \"holdMs\":"),
                COOLING_JSON.replace("\"release\":", "\"release\": \"private-token\", \"release\":"),
                COOLING_JSON.replace("\"id\": \"pack\"", "\"id\": \"old\", \"id\": \"pack\""),
                COOLING_JSON.replace("\"errorType\":", "\"errorType\": \"old\", \"errorType\":"),
                COOLING_JSON.replace(steps, steps + complete + ", " + steps),
                COOLING_JSON.replace("]\n}", "], \"st\\u0065ps\": " + complete + "}"),
                COOLING_JSON.replace(type, type + ", " + other),
                COOLING_JSON.replace(type, other + ", " + type),
                COOLING_JSON.replace(type, type + ", \"t\\u0079pe\": \"extension\""))) {
            rejectBoth(row, text);
        }
    }

    @Test
    @DisplayName("Tagged steps and aliased type values cannot hide a stored YAML extension")
    void rejectAmbiguousYaml() {
        var row = storedRow(YAML);
        rejectBoth(row, "definitionId: old\n" + COOLING_YAML.replace("- type: extension", "- !extension"));
        rejectBoth(row, "definitionId: &hold extension\n" + COOLING_YAML.replace("type: extension", "type: *hold"));
        rejectBoth(row, "definitionId: &extension old\n" + COOLING_YAML.replace("type: extension", "type: *extension"));
    }

    private void rejectBoth(WorkflowDefinitionRecord row, String text) {
        var format = DocumentFormat.valueOf(row.documentFormat());
        reject(format, text);
        var failure = assertThrows(
                WorkflowDefinitionParseException.class, () -> reader.loader().load(row, storedText(row, text)), text);
        assertSafe(format, failure);
    }

    private WorkflowDefinitionRecord storedRow(DocumentFormat format) {
        return storedRow(format, builtIn(format));
    }

    private WorkflowDefinitionRecord storedRow(DocumentFormat format, String text) {
        var compiled = reader.pipeline().load(resource(text, format));
        return new WorkflowDefinitionRecord(
                new DefinitionKey(WorkflowScopes.DEFAULT, "cooling", 1),
                DefinitionKind.DOCUMENT,
                compiled.contractName(),
                compiled.stateTypeName(),
                compiled.planHash(),
                DefinitionStatus.AVAILABLE,
                new DefinitionProvenance("stored", null, null, null, null, Instant.EPOCH),
                format.name(),
                Instant.EPOCH,
                Instant.EPOCH,
                reader.pipeline().nameBinding(compiled.definition()),
                null);
    }

    private static dev.vertique.workflow.registry.store.WorkflowDefinitionDocument storedText(
            WorkflowDefinitionRecord row, String text) {
        return new dev.vertique.workflow.registry.store.WorkflowDefinitionDocument(
                row.key(), text, row.documentFormat());
    }

    private static DefinitionResource resource(String text, DocumentFormat format) {
        return new DefinitionResource(
                text.getBytes(UTF_8), format, new SourceMetadata("stored", null, null, null, null, Instant.EPOCH));
    }

    private static String builtIn(DocumentFormat format) {
        return format == YAML
                ? COOLING_YAML.substring(0, COOLING_YAML.indexOf("steps:")) + "steps: [{type: complete, id: cool}]"
                : COOLING_JSON.substring(0, COOLING_JSON.indexOf("\"steps\""))
                        + "\"steps\": [{\"type\": \"complete\", \"id\": \"cool\"}]}";
    }

    private static String legacy(DocumentFormat format) {
        return withRepeatedHeader(format, builtIn(format));
    }

    private static String withRepeatedHeader(DocumentFormat format, String text) {
        return format == YAML ? "definitionId: old\n" + text : "{\"definitionId\": \"old\"," + text.substring(1);
    }

    private static String repeatedId(DocumentFormat format) {
        String text = builtIn(format);
        return format == YAML
                ? text.replace("id: cool", "id: old, id: cool")
                : text.replace("\"id\": \"cool\"", "\"id\": \"old\", \"id\": \"cool\"");
    }

    @WorkflowType("lot")
    record Lot(String id) {}

    @WorkflowContract("warehouse")
    interface Warehouse {}

    @Module
    static class WarehouseModule {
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

    @Singleton
    @Component(
            modules = {
                WorkflowDefinitionModule.class,
                InMemoryDefinitionRegistryModule.class,
                WorkflowCoreModule.class,
                WarehouseModule.class
            })
    interface Reader {
        WorkflowDefinitionPipeline pipeline();

        DocumentDefinitionLoader loader();

        WorkflowDefinitionCompiler compiler();

        WorkflowDefinitionRegistryStore store();

        WorkflowDefinitionService service();
    }
}
