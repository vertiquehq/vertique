// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.mcp.tool.McpAccessMode;
import dev.vertique.mcp.tool.McpToolAccess;
import dev.vertique.mcp.tool.McpToolAnnotations;
import dev.vertique.mcp.tool.McpToolDescriptor;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pins the hardened schema text MCP publishes: every input document of the hardening tests, every
 * annotation shape, the seeded determinism documents and the schemas of the canonical schema
 * consumption fixture, each after {@link McpSchemaHardener} and written by {@link McpCanonicalJsonWriter}.
 * The expected bytes were captured before the canonical writer was consolidated and must never be
 * re-baselined; a difference is a defect in the writer or the hardener.
 *
 * <p>A corpus entry is named {@code <source>/<case>}: {@code fixture} (the hardening test documents),
 * {@code differential} (the generator-produced corpus lines), {@code shape} (the annotation shapes),
 * {@code determinism} (one per committed seed) and {@code consumption} (the tool descriptor's schemas).
 */
@DisplayName("MCP hardened schema bytes")
class McpHardenedSchemaBytesTest {

    private static final String CORPUS = "/mcp/schema/hardened-schema-bytes/hardened-schema-bytes.json";

    /** The hardening test documents and the parameter descriptions each is hardened with. */
    private static final Map<String, List<McpToolParameterMetadata>> FIXTURE_DOCUMENTS = fixtureDocuments();

    private static Map<String, List<McpToolParameterMetadata>> fixtureDocuments() {
        Map<String, List<McpToolParameterMetadata>> documents = new LinkedHashMap<>();
        documents.put("NESTED_OBJECT_TOOL_DOCUMENT", List.of());
        documents.put(
                "RECORD_TOOL_DOCUMENT",
                List.of(
                        new McpToolParameterMetadata("argument0", "city", "The city name."),
                        new McpToolParameterMetadata("argument1", "zip", "The zip code.")));
        documents.put("MAP_VALUED_TOOL_DOCUMENT", List.of());
        documents.put("POLYMORPHIC_TOOL_DOCUMENT", List.of());
        documents.put("DECLARED_EXTRAS_SCHEMA_DOCUMENT", List.of());
        documents.put("DECLARED_EXTRAS_TRUE_DOCUMENT", List.of());
        documents.put("DECLARED_EXTRAS_FALSE_DOCUMENT", List.of());
        documents.put("DTO_VALUED_EXTRAS_DOCUMENT", List.of());
        documents.put("PROPERTY_NAMES_AND_BRANCHES_DOCUMENT", List.of());
        return documents;
    }

    /** The parameter descriptions the determinism test hardens with. */
    private static final List<McpToolParameterMetadata> DETERMINISM_PARAMETERS = List.of(
            new McpToolParameterMetadata("argument0", "label", "The label."),
            new McpToolParameterMetadata("argument1", "address", "The address."));

    /** Every subject the corpus must hold, with the supplier of today's hardened text. */
    static Map<String, Supplier<String>> subjects() {
        Map<String, Supplier<String>> subjects = new LinkedHashMap<>();
        FIXTURE_DOCUMENTS.forEach((name, parameters) -> subjects.put(
                "fixture/" + name,
                () -> harden(McpCanonicalJsonWriter.read(fixtureDocument(name)).deepCopy(), parameters)));
        McpSchemaHardeningDifferentialTestFixture.readCorpus()
                .forEach(entry -> subjects.put(
                        "differential/" + entry.name(),
                        () -> harden(McpCanonicalJsonWriter.read(entry.input()), List.of())));
        McpHardenedAnnotationShapesTest.annotationShapes()
                .forEach(shape -> subjects.put(
                        "shape/" + shape.name(),
                        () -> McpHardenedAnnotationShapesTest.hardenedDocumentFor(shape.type())));
        McpSchemaDeterminismTestFixture.readSeeds()
                .forEach(seed -> subjects.put(
                        "determinism/seed-" + seed,
                        () -> harden(McpSchemaDeterminismTestFixture.orderedDocument(seed), DETERMINISM_PARAMETERS)));
        subjects.put("consumption/input", () -> consumptionDescriptor().inputSchema());
        subjects.put("consumption/output", () -> consumptionDescriptor().outputSchema());
        return subjects;
    }

    private static String fixtureDocument(String name) {
        try {
            Field field = McpSchemaHardeningTestFixture.class.getDeclaredField(name);
            field.setAccessible(true);
            return (String) field.get(null);
        } catch (ReflectiveOperationException failed) {
            throw new IllegalStateException(failed);
        }
    }

    private static String harden(JsonNode document, List<McpToolParameterMetadata> parameters) {
        ObjectNode hardened = McpSchemaHardener.harden(document, parameters);
        return McpCanonicalJsonWriter.writeCanonical(hardened);
    }

    private static McpToolDescriptor consumptionDescriptor() {
        List<McpToolParameterMetadata> parameters = List.of(
                new McpToolParameterMetadata("argument0", "addr", "The address."),
                new McpToolParameterMetadata("argument1", "counts", "Item counts by key."));
        return McpCanonicalSchemaConsumptionITFixture.factory()
                .create(
                        "consumption.tool",
                        null,
                        "Exercises real canonical generator consumption.",
                        new McpToolAnnotations(false, false, true, false),
                        McpCanonicalSchemaConsumptionIT.ConsumptionInput.class,
                        McpCanonicalSchemaConsumptionIT.ConsumptionOutput.class,
                        parameters,
                        null,
                        new McpToolAccess(McpAccessMode.PERMIT_ALL, List.of(), null))
                .descriptor();
    }

    static Map<String, String> storedCorpus() throws IOException {
        Map<String, String> stored = new LinkedHashMap<>();
        try (InputStream in = McpHardenedSchemaBytesTest.class.getResourceAsStream(CORPUS)) {
            JsonArray array = new JsonArray(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            for (Object element : array) {
                JsonObject entry = (JsonObject) element;
                stored.put(entry.getString("subject"), entry.getString("expected"));
            }
        }
        return stored;
    }

    static Stream<Arguments> corpus() throws IOException {
        List<Arguments> entries = new ArrayList<>();
        storedCorpus().forEach((subject, expected) -> entries.add(Arguments.of(subject, expected)));
        return entries.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("corpus")
    @DisplayName("every hardened schema is published as its stored canonical bytes")
    void publishesStoredHardenedBytes(String subject, String expected) {
        // Given: a hardening input and the hardened bytes stored for it
        Supplier<String> subjectUnderTest = subjects().get(subject);
        assertThat(subjectUnderTest).as("subject %s must still exist", subject).isNotNull();

        // When: it is hardened and written by the canonical writer
        String actual = subjectUnderTest.get();

        // Then: the bytes are identical to the stored bytes
        assertThat(actual).as(subject).isEqualTo(expected);
    }

    @Test
    @DisplayName("the corpus holds exactly the subjects of the hardening tests and the consumption fixture")
    void corpusCoversEverySubject() throws IOException {
        // Given: the stored corpus and the subjects the sources define today
        // When / Then: no subject is missing from the corpus and none is stale
        assertThat(storedCorpus().keySet())
                .containsExactlyInAnyOrderElementsOf(subjects().keySet());
    }
}
