// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.json.CanonicalJson;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The frozen hardening contract matrix.
 *
 * <p>Every row hardens one hand-authored canonical schema document — a record tool, a
 * nested-object tool, a map-valued tool, and a polymorphic tool, exactly matching the shape
 * {@code AnnotationJsonSchemaGenerator.generateCanonical(Type)} produces (proven against real
 * generator output by the differential corpus in {@link McpSchemaHardeningDifferentialTest} and end
 * to end by {@code McpCanonicalSchemaConsumptionIT}) — through {@link McpSchemaHardener#harden} and
 * {@link CanonicalJson#write(Object)}, and compares the full result against a pinned
 * expectation.
 *
 * <p>The nested-object fixture's adjacent-object marker is the {@code address} property's
 * non-empty {@code properties} member: it is what makes that nested object schema a candidate for
 * closure. The sensitivity proof empties it, which must flip
 * {@link #shouldCloseAdjacentArgumentObjects()}'s closed-object assertion while leaving
 * {@link #shouldPreserveAnyOfBranchesExactly()}'s independent branch-count assertion
 * unaffected.
 */
@DisplayName("MCP schema hardening — contract matrix")
class McpSchemaHardeningTest {

    static Stream<MatrixRow> contractMatrix() {
        return Stream.of(
                new MatrixRow(
                        "shouldCloseAdjacentArgumentObjects",
                        McpSchemaHardeningTest::shouldCloseAdjacentArgumentObjects),
                new MatrixRow(
                        "shouldAttachParameterDescriptions", McpSchemaHardeningTest::shouldAttachParameterDescriptions),
                new MatrixRow(
                        "shouldLeaveBareMapValueSchemasUntouched",
                        McpSchemaHardeningTest::shouldLeaveBareMapValueSchemasUntouched),
                new MatrixRow(
                        "shouldPreserveAnyOfBranchesExactly",
                        McpSchemaHardeningTest::shouldPreserveAnyOfBranchesExactly));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("contractMatrix")
    @DisplayName("enforces the contract matrix")
    void shouldEnforceContractMatrix(MatrixRow row) throws Throwable {
        row.proof().execute();
    }

    /** A canonical document whose root is not a JSON object is rejected before any hardening runs. */
    @Test
    @DisplayName("rejects a canonical document whose root is not a JSON object")
    void shouldRejectNonObjectCanonicalDocument() {
        Object arrayRoot = CanonicalJson.read("[]");

        assertThatThrownBy(() -> McpSchemaHardener.harden(arrayRoot, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("the canonical schema document must be a JSON object");
    }

    // --- Row 1: adjacent argument objects, root and nested, both closed ---

    /**
     * Given the nested-object tool document — a root carrier with a nested {@code address} object
     * schema declaring a non-empty {@code properties} member — hardening closes both the root and the
     * nested object, and every other canonical-schema construct (the {@code $schema} keyword, both property
     * shapes) is byte-preserved.
     */
    private static void shouldCloseAdjacentArgumentObjects() {
        String hardened = harden(McpSchemaHardeningTestFixture.NESTED_OBJECT_TOOL_DOCUMENT, List.of());

        assertThat(hardened)
                .as("the root and the nested adjacent object must both be closed, and nothing else changed")
                .isEqualTo(McpSchemaHardeningTestFixture.NESTED_OBJECT_TOOL_HARDENED);
    }

    // --- Row 2: parameter descriptions attach to root-carrier properties only ---

    /**
     * Given the record-tool document and two parameter descriptions, hardening attaches each
     * description to its matching root property (keyed by external name) and closes the root; every
     * other construct is byte-preserved.
     */
    private static void shouldAttachParameterDescriptions() {
        List<McpToolParameterMetadata> parameters = List.of(
                new McpToolParameterMetadata("argument0", "city", "The city name."),
                new McpToolParameterMetadata("argument1", "zip", "The zip code."));

        String hardened = harden(McpSchemaHardeningTestFixture.RECORD_TOOL_DOCUMENT, parameters);

        assertThat(hardened)
                .as("each root property must carry its matching description, and the root must be closed")
                .isEqualTo(McpSchemaHardeningTestFixture.RECORD_TOOL_HARDENED);
    }

    // --- Row 3: a bare map-value schema stays open ---

    /**
     * Given the map-valued tool document — a root carrier whose {@code counts} property is the
     * generator's bare {@code {"type":"object"}} representation of a resolved {@code Map<K,V>} —
     * hardening closes only the root; the property-less {@code counts} object stays open and schema-unconstrained.
     */
    private static void shouldLeaveBareMapValueSchemasUntouched() {
        String hardened = harden(McpSchemaHardeningTestFixture.MAP_VALUED_TOOL_DOCUMENT, List.of());

        assertThat(hardened)
                .as("the bare map-value schema must stay open; only the root is closed")
                .isEqualTo(McpSchemaHardeningTestFixture.MAP_VALUED_TOOL_HARDENED);
    }

    // --- Row 4: anyOf branches are closed individually, and preserved exactly otherwise ---

    /**
     * Given the polymorphic-tool document — a root carrier whose {@code pet} property is an
     * {@code anyOf} of two closed-polymorphism branches — hardening closes the root and each branch
     * individually; the {@code pet} wrapper itself (no {@code properties} member of its own) stays
     * open, the branch count and order are preserved, and every other construct is byte-preserved.
     */
    private static void shouldPreserveAnyOfBranchesExactly() {
        String hardened = harden(McpSchemaHardeningTestFixture.POLYMORPHIC_TOOL_DOCUMENT, List.of());

        assertThat(hardened)
                .as("the root and each anyOf branch must be closed individually, with branch order preserved")
                .isEqualTo(McpSchemaHardeningTestFixture.POLYMORPHIC_TOOL_HARDENED);

        JsonNode reparsed = new ObjectMapper().valueToTree(CanonicalJson.read(hardened));
        assertThat(reparsed.at("/properties/pet/anyOf"))
                .as("hardening must not add, remove, or reorder anyOf branches")
                .hasSize(2);
    }

    // --- A declared additionalProperties is kept, and the walk descends into it ---

    /**
     * Given a non-root object declaring {@code properties} beside a typed {@code additionalProperties}
     * schema (the any-setter description), hardening leaves that declaration untouched and closes
     * the root carrier alone.
     */
    @Test
    @DisplayName("a declared additionalProperties schema is never overwritten")
    void shouldKeepADeclaredAdditionalPropertiesSchema() {
        String hardened = harden(McpSchemaHardeningTestFixture.DECLARED_EXTRAS_SCHEMA_DOCUMENT, List.of());

        assertThat(hardened)
                .as("a declared additionalProperties schema must survive hardening, so the typed extras "
                        + "description reaches the client; only the root carrier is closed")
                .isEqualTo(McpSchemaHardeningTestFixture.DECLARED_EXTRAS_SCHEMA_HARDENED);
    }

    /**
     * Given a non-root object declaring {@code additionalProperties: true} — what an
     * application-authored profile override fragment declares — hardening keeps it open.
     */
    @Test
    @DisplayName("a declared additionalProperties true is never overwritten")
    void shouldKeepADeclaredAdditionalPropertiesTrue() {
        String hardened = harden(McpSchemaHardeningTestFixture.DECLARED_EXTRAS_TRUE_DOCUMENT, List.of());

        assertThat(hardened)
                .as("an application fragment's declared additionalProperties:true must stay true")
                .isEqualTo(McpSchemaHardeningTestFixture.DECLARED_EXTRAS_TRUE_HARDENED);
    }

    /**
     * Given a non-root object declaring {@code additionalProperties: false} — what a class-level
     * {@code @Schema(additionalProperties = FALSE)} declares — hardening keeps it closed.
     */
    @Test
    @DisplayName("a declared additionalProperties false is kept")
    void shouldKeepADeclaredAdditionalPropertiesFalse() {
        String hardened = harden(McpSchemaHardeningTestFixture.DECLARED_EXTRAS_FALSE_DOCUMENT, List.of());

        assertThat(hardened)
                .as("a declared additionalProperties:false must stay false")
                .isEqualTo(McpSchemaHardeningTestFixture.DECLARED_EXTRAS_FALSE_HARDENED);
    }

    /**
     * Given a non-root object whose declared {@code additionalProperties} is a plain DTO schema with
     * {@code properties} of its own, hardening keeps the declaration and closes
     * the DTO inside it, exactly as it closes an {@code items} subschema.
     */
    @Test
    @DisplayName("the walk descends into a declared additionalProperties")
    void shouldCloseAPlainTypeUsedAsAnAdditionalPropertiesValue() {
        String hardened = harden(McpSchemaHardeningTestFixture.DTO_VALUED_EXTRAS_DOCUMENT, List.of());

        assertThat(hardened)
                .as("a plain DTO used as an any-setter's value type must itself be closed, so an unknown "
                        + "nested key is rejected at the schema stage")
                .isEqualTo(McpSchemaHardeningTestFixture.DTO_VALUED_EXTRAS_HARDENED);
    }

    /**
     * Given a non-root object carrying the {@code propertyNames} reservation and the alias
     * rule — an {@code allOf} of a {@code oneOf} whose branches hold only {@code required} or
     * {@code not} — hardening closes the object and leaves both constructs byte-identical.
     */
    @Test
    @DisplayName("propertyNames and required-only rule branches are untouched")
    void shouldLeavePropertyNamesAndRequiredOnlyBranchesUntouched() {
        String hardened = harden(McpSchemaHardeningTestFixture.PROPERTY_NAMES_AND_BRANCHES_DOCUMENT, List.of());

        assertThat(hardened)
                .as("propertyNames and every required-only or not-only rule branch must be byte-preserved, "
                        + "while the object declaring properties is closed")
                .isEqualTo(McpSchemaHardeningTestFixture.PROPERTY_NAMES_AND_BRANCHES_HARDENED);
    }

    // --- Shared action: harden + canonicalize, exactly once ---

    private static String harden(String canonicalDocument, List<McpToolParameterMetadata> parameters) {
        return CanonicalJson.write(McpSchemaHardener.harden(CanonicalJson.read(canonicalDocument), parameters));
    }

    /** One named row of the contract matrix. */
    private record MatrixRow(String rowName, Executable proof) {
        @Override
        public String toString() {
            return rowName;
        }
    }
}
