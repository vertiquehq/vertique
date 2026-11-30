// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.core.json.CanonicalJson;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Pins the hardener's rules with schema documents written as JSON text: closing objects, descent
 * through {@code anyOf}, {@code oneOf}, {@code allOf} and {@code properties} (and the other
 * positions the hardener walks), parameter descriptions, and visiting a shared subschema once.
 *
 * <p>Inputs and expected outputs are JSON text literals. Only {@link #toHardenerInput(String)} and
 * {@link #toCanonicalText(Object)} know the in-memory representation, so a change of that
 * representation touches those two helpers and the one shared-node test.
 */
@DisplayName("McpSchemaHardener — rules on canonical schema documents")
class McpSchemaHardenerTest {

    /** Given JSON text, returns what the hardener takes as input. */
    private static Object toHardenerInput(String json) {
        return CanonicalJson.read(json);
    }

    /** Given the hardener's output, returns compact JSON text with sorted keys. */
    private static String toCanonicalText(Object hardened) {
        return CanonicalJson.write(hardened);
    }

    private static String harden(String json) {
        return harden(json, List.of());
    }

    private static String harden(String json, List<McpToolParameterMetadata> parameters) {
        return toCanonicalText(McpSchemaHardener.harden(toHardenerInput(json), parameters));
    }

    private static String canonical(String json) {
        return toCanonicalText(toHardenerInput(json));
    }

    @Test
    @DisplayName("closes the root carrier, including a carrier without properties")
    void shouldCloseRootCarrierUnconditionally() {
        // Given a root with properties and a root with none; When hardened; Then both are closed
        assertThat(harden("{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}}}"))
                .isEqualTo(
                        canonical(
                                "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"additionalProperties\":false}"));
        assertThat(harden("{\"type\":\"object\"}"))
                .isEqualTo(canonical("{\"type\":\"object\",\"additionalProperties\":false}"));
    }

    @Test
    @DisplayName("closes a nested object that declares properties, in a properties position")
    void shouldCloseNestedObjectWithProperties() {
        assertThat(harden("{\"type\":\"object\",\"properties\":{\"address\":{\"type\":\"object\","
                        + "\"properties\":{\"city\":{\"type\":\"string\"}}}}}"))
                .isEqualTo(canonical("{\"type\":\"object\",\"properties\":{\"address\":{\"type\":\"object\","
                        + "\"properties\":{\"city\":{\"type\":\"string\"}},\"additionalProperties\":false}},"
                        + "\"additionalProperties\":false}"));
    }

    @Test
    @DisplayName("does not close a property-less object, a $ref sibling, or a declared additionalProperties")
    void shouldLeaveNonClosableObjectsAlone() {
        String input = "{\"type\":\"object\",\"properties\":{"
                + "\"map\":{\"type\":\"object\"},"
                + "\"emptyProps\":{\"type\":\"object\",\"properties\":{}},"
                + "\"ref\":{\"$ref\":\"#/$defs/X\",\"properties\":{\"a\":{\"type\":\"string\"}}},"
                + "\"open\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"additionalProperties\":true},"
                + "\"typed\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},"
                + "\"additionalProperties\":{\"type\":\"integer\"}}}}";
        String expected = "{\"type\":\"object\",\"properties\":{"
                + "\"map\":{\"type\":\"object\"},"
                + "\"emptyProps\":{\"type\":\"object\",\"properties\":{}},"
                + "\"ref\":{\"$ref\":\"#/$defs/X\",\"properties\":{\"a\":{\"type\":\"string\"}}},"
                + "\"open\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},\"additionalProperties\":true},"
                + "\"typed\":{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\"}},"
                + "\"additionalProperties\":{\"type\":\"integer\"}}},\"additionalProperties\":false}";
        assertThat(harden(input)).isEqualTo(canonical(expected));
    }

    @Test
    @DisplayName("descends anyOf, oneOf and allOf, closing each branch that declares properties")
    void shouldDescendThroughCombinators() {
        String branch = "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}}}";
        String closedBranch =
                "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}},\"additionalProperties\":false}";
        String plain = "{\"type\":\"string\"}";
        String input = "{\"type\":\"object\",\"properties\":{"
                + "\"a\":{\"anyOf\":[" + branch + "," + plain + "]},"
                + "\"o\":{\"oneOf\":[" + branch + "," + plain + "]},"
                + "\"l\":{\"allOf\":[" + branch + "," + plain + "]}}}";
        String expected = "{\"type\":\"object\",\"properties\":{"
                + "\"a\":{\"anyOf\":[" + closedBranch + "," + plain + "]},"
                + "\"o\":{\"oneOf\":[" + closedBranch + "," + plain + "]},"
                + "\"l\":{\"allOf\":[" + closedBranch + "," + plain + "]}},\"additionalProperties\":false}";
        assertThat(harden(input)).isEqualTo(canonical(expected));
    }

    @Test
    @DisplayName("descends nested combinators and the other walked positions")
    void shouldDescendItemsAdditionalPropertiesPrefixItemsAndDefs() {
        String obj = "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}}}";
        String closed =
                "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}},\"additionalProperties\":false}";
        String input = "{\"type\":\"object\",\"properties\":{"
                + "\"list\":{\"type\":\"array\",\"items\":" + obj + "},"
                + "\"tuple\":{\"type\":\"array\",\"prefixItems\":[" + obj + "]},"
                + "\"map\":{\"type\":\"object\",\"additionalProperties\":" + obj + "},"
                + "\"deep\":{\"anyOf\":[{\"oneOf\":[{\"allOf\":[" + obj + "]}]}]}},"
                + "\"$defs\":{\"D\":" + obj + "}}";
        String expected = "{\"type\":\"object\",\"properties\":{"
                + "\"list\":{\"type\":\"array\",\"items\":" + closed + "},"
                + "\"tuple\":{\"type\":\"array\",\"prefixItems\":[" + closed + "]},"
                + "\"map\":{\"type\":\"object\",\"additionalProperties\":" + closed + "},"
                + "\"deep\":{\"anyOf\":[{\"oneOf\":[{\"allOf\":[" + closed + "]}]}]}},"
                + "\"$defs\":{\"D\":" + closed + "},\"additionalProperties\":false}";
        assertThat(harden(input)).isEqualTo(canonical(expected));
    }

    @Test
    @DisplayName("attaches non-blank descriptions to root properties only")
    void shouldApplyParameterDescriptionsToRootPropertiesOnly() {
        String input = "{\"type\":\"object\",\"properties\":{"
                + "\"name\":{\"type\":\"string\"},"
                + "\"blank\":{\"type\":\"string\"},"
                + "\"nested\":{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}}}}}";
        String expected = "{\"type\":\"object\",\"properties\":{"
                + "\"name\":{\"type\":\"string\",\"description\":\"The name.\"},"
                + "\"blank\":{\"type\":\"string\"},"
                + "\"nested\":{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},"
                + "\"additionalProperties\":false}},\"additionalProperties\":false}";
        List<McpToolParameterMetadata> parameters = List.of(
                new McpToolParameterMetadata("name", "name", "The name."),
                new McpToolParameterMetadata("blank", "blank", "  "),
                new McpToolParameterMetadata("absent", "absent", "Not in the schema."));
        assertThat(harden(input, parameters)).isEqualTo(canonical(expected));
    }

    @Test
    @DisplayName("visits a subschema reachable twice exactly once")
    void shouldVisitSharedSubschemaOnce() {
        // Given one map reachable under two properties (aliasing cannot be written as text).
        // The map counts reads of "items", which the walk performs once per visit. A second
        // visit would raise the count to two.
        AtomicInteger itemsReads = new AtomicInteger();
        Map<String, Object> shared = new LinkedHashMap<>() {
            @Override
            public Object get(Object key) {
                if ("items".equals(key)) {
                    itemsReads.incrementAndGet();
                }
                return super.get(key);
            }
        };
        shared.put("properties", toHardenerInput("{\"x\":{\"type\":\"string\"}}"));
        Map<String, Object> root = asMap(toHardenerInput("{\"type\":\"object\",\"properties\":{}}"));
        Map<String, Object> rootProperties = asMap(root.get("properties"));
        rootProperties.put("first", shared);
        rootProperties.put("second", shared);

        // When hardened
        String out = toCanonicalText(McpSchemaHardener.harden(root, List.of()));

        // Then the shared node was walked once and is closed at both positions
        assertThat(itemsReads).hasValue(1);
        assertThat(out)
                .isEqualTo(canonical("{\"type\":\"object\",\"properties\":{"
                        + "\"first\":{\"properties\":{\"x\":{\"type\":\"string\"}},\"additionalProperties\":false},"
                        + "\"second\":{\"properties\":{\"x\":{\"type\":\"string\"}},\"additionalProperties\":false}},"
                        + "\"additionalProperties\":false}"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }
}
