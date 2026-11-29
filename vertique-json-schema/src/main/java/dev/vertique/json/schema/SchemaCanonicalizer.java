// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json.schema;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.vertique.core.json.CanonicalJson;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns a freshly generated schema tree into this package's canonical document text.
 *
 * <p>Canonicalization is one rewrite, one conversion and one serialization:
 *
 * <ol>
 *   <li>every object member whose key is {@code default} and whose value is exactly the string
 *       {@code ##default} — the Swagger 2 sentinel for an unset annotation default — is removed,
 *       recursively, preserving the behavior REST has today;
 *   <li>the tree is converted node by node into {@code Map}, {@code List} and scalar values, each number
 *       keeping its class and exact text (a {@code DecimalNode} stays a {@link BigDecimal}); and
 *   <li>the converted value is written by core's {@link CanonicalJson}, which orders every object's keys by
 *       {@link String#compareTo(String)} (UTF-16 code-unit order), recursively, never reorders arrays, and
 *       writes compact JSON — never through a profile's payload mapper.
 * </ol>
 *
 * <p>The conversion builds fresh values rather than mutating the supplied tree, so the caller's tree is
 * untouched and every intermediate is call-local. All state used here is call-local, which is what
 * lets the generator hold only one instance-wide lock over the whole operation.
 */
final class SchemaCanonicalizer {

    /** The object key whose sentinel value is stripped. */
    private static final String DEFAULT_KEYWORD = "default";

    /** The Swagger 2 sentinel emitted for an unset {@code @Schema} default value. */
    private static final String DEFAULT_SENTINEL = "##default";

    private SchemaCanonicalizer() {}

    /**
     * Canonicalizes a generated schema tree into its compact document text.
     *
     * @param document the generated schema tree; not mutated
     * @return the canonical, compact document text
     * @throws JsonProcessingException if the rebuilt tree cannot be serialized
     */
    static String canonicalize(JsonNode document) throws JsonProcessingException {
        return CanonicalJson.write(convert(document));
    }

    /**
     * Converts one node into plain values, dropping the Swagger sentinel default from every object.
     *
     * <p>{@code node} is never {@code null}: the top-level call passes the generated document itself,
     * and every recursive call passes either an array element (Jackson never yields a {@code null}
     * array element — an explicit JSON {@code null} is a non-null {@code NullNode} instance) or an object
     * member's value.
     *
     * @param node the node to convert
     * @return a fresh {@code Map} or {@code List}, or the node's scalar value
     */
    private static Object convert(JsonNode node) {
        if (node.isObject()) {
            Map<String, Object> converted = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> member : node.properties()) {
                if (!isSentinelDefault(member.getKey(), member.getValue())) {
                    converted.put(member.getKey(), convert(member.getValue()));
                }
            }
            return converted;
        }
        if (node.isArray()) {
            List<Object> converted = new ArrayList<>(node.size());
            for (JsonNode element : node) {
                converted.add(convert(element));
            }
            return converted;
        }
        if (node.isNumber()) {
            return number(node);
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return null;
    }

    /**
     * Returns a number node's value in the node's own class, so its text is never re-derived.
     *
     * @param node a number node
     * @return a {@link BigDecimal}, {@link BigInteger}, {@link Long}, {@link Integer}, {@link Double} or
     *         {@link Float}; a narrower integral node is widened to {@link Integer}
     */
    private static Number number(JsonNode node) {
        Number value = node.numberValue();
        if (value instanceof Short || value instanceof Byte) {
            return value.intValue();
        }
        return value;
    }

    /**
     * Returns whether a member is the Swagger unset-default sentinel.
     *
     * <p>{@code value} is never {@code null}: it is always an object member's value read from {@link
     * JsonNode#properties()}, and Jackson represents an explicit JSON {@code null} as a non-null
     * {@code NullNode} instance rather than a Java {@code null} reference.
     *
     * @param key   the member key
     * @param value the member value
     * @return {@code true} when the member is {@code "default": "##default"}
     */
    private static boolean isSentinelDefault(String key, JsonNode value) {
        return DEFAULT_KEYWORD.equals(key) && value.isTextual() && DEFAULT_SENTINEL.equals(value.textValue());
    }
}
