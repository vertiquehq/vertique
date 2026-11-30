// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server.runtime;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Applies MCP's protocol-owned hardening pass to a {@code vertique-json-schema} canonical schema document.
 *
 * <p>Hardening is document-driven, never type-graph-driven, and never dereferences a {@code $ref}:
 * it descends a fixed, fixture-backed schema grammar — {@code properties}, {@code items},
 * {@code additionalProperties}, {@code prefixItems}, {@code anyOf}, {@code oneOf}, {@code allOf},
 * {@code $defs} — keyed on schema position, with visited-node tracking so a structural cycle would
 * still terminate the walk. Two rewrites are applied:
 *
 * <ol>
 *   <li>the root carrier object is closed unconditionally by provenance — including a zero-argument
 *       carrier — by setting {@code additionalProperties: false}; a non-root object schema is closed
 *       the same way exactly when it declares a non-empty {@code properties} member, no sibling
 *       {@code $ref} (a sibling {@code false} beside a {@code $ref} would reject the referenced
 *       object's entire property set), and no {@code additionalProperties} member of its own. A
 *       declared {@code additionalProperties} — a schema, {@code true}, or {@code false} — is never
 *       overwritten, so a type that publishes its typed extra keys keeps accepting them; the walk
 *       descends into that declared schema, closing the value type like any other subschema. A
 *       property-less non-root object — a resolved map included — is never closed this way: the
 *       hardener never treats a map's own absence of a {@code properties} member as
 *       under-description. On the input direction a resolved map already carries its
 *       own {@code additionalProperties} — the value type's own schema, or an open schema for an
 *       unconstrained value type — which the rule above respects and never overwrites, exactly like a
 *       {@code @JsonAnySetter} type's own extras.
 *   <li>parameter descriptions are attached to root-carrier properties only, as a separate pass
 *       keyed on {@link McpToolParameterMetadata#externalName()}.
 * </ol>
 *
 * <p>The supplied document is mutated in place: the caller owns a private tree read by
 * {@code CanonicalJson.read} from the schema generator's own output, so no caller-visible alias
 * is affected. This is not a re-serialization step — {@code CanonicalJson.write} owns the canonical
 * re-encoding afterward.
 */
final class McpSchemaHardener {

    /** The three subschema-array positions whose branches are each closed individually. */
    private static final List<String> SUBSCHEMA_ARRAY_KEYWORDS = List.of("anyOf", "oneOf", "allOf");

    private McpSchemaHardener() {}

    /**
     * Hardens one canonical schema document: closes the argument-object boundary and attaches the
     * declared parameter descriptions to the root carrier's properties.
     *
     * @param canonicalDocument the document as read by {@code CanonicalJson.read}; must be a
     *     {@code Map}, and is mutated in place
     * @param parameters the position-stable declared-parameter metadata whose descriptions apply to
     *     root-carrier properties only
     * @return the same map, hardened
     * @throws NullPointerException if either argument is {@code null}
     * @throws IllegalArgumentException if {@code canonicalDocument} is not a JSON object
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> harden(Object canonicalDocument, List<McpToolParameterMetadata> parameters) {
        Objects.requireNonNull(canonicalDocument, "canonicalDocument");
        Objects.requireNonNull(parameters, "parameters");
        if (!(canonicalDocument instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("the canonical schema document must be a JSON object");
        }
        Map<String, Object> root = (Map<String, Object>) canonicalDocument;
        closeRecursively(root, true, Collections.newSetFromMap(new IdentityHashMap<>()));
        applyParameterDescriptions(root, parameters);
        return root;
    }

    /**
     * Closes {@code node} when its position requires it, then descends the fixed grammar.
     *
     * @param node the schema node being visited
     * @param isRoot whether {@code node} is the document root
     * @param visited the identity-keyed visited set guarding against a structural cycle
     */
    private static void closeRecursively(Map<String, Object> node, boolean isRoot, Set<Object> visited) {
        if (!visited.add(node)) {
            // Defensive cycle guard: a tree read from the schema generator's own document text cannot
            // structurally cycle (no dereferencing happens here), but the walk stays terminating.
            return;
        }
        if (isRoot) {
            close(node);
        } else if (hasNonEmptyProperties(node)
                && !node.containsKey("$ref")
                && !node.containsKey("additionalProperties")) {
            close(node);
        }
        descendInto(node.get("properties"), visited);
        descendIntoSingle(node.get("items"), visited);
        descendIntoSingle(node.get("additionalProperties"), visited);
        descendInto(node.get("prefixItems"), visited);
        for (String keyword : SUBSCHEMA_ARRAY_KEYWORDS) {
            descendInto(node.get(keyword), visited);
        }
        descendInto(node.get("$defs"), visited);
    }

    private static void close(Map<String, Object> node) {
        node.put("additionalProperties", Boolean.FALSE);
    }

    private static boolean hasNonEmptyProperties(Map<String, Object> node) {
        return node.get("properties") instanceof Map<?, ?> properties && !properties.isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static void descendIntoSingle(Object child, Set<Object> visited) {
        if (child instanceof Map<?, ?> schema) {
            closeRecursively((Map<String, Object>) schema, false, visited);
        }
    }

    /** Descends each member of an object holder or each element of an array holder; scalars are skipped. */
    private static void descendInto(Object holder, Set<Object> visited) {
        Iterable<?> children = holder instanceof Map<?, ?> object
                ? object.values()
                : holder instanceof List<?> array ? array : List.of();
        for (Object child : children) {
            descendIntoSingle(child, visited);
        }
    }

    /**
     * Attaches each parameter's description to its matching root-carrier property, when the property
     * is present and the description is non-blank. Never descends past the root's direct properties.
     *
     * @param root the document root
     * @param parameters the declared-parameter metadata
     */
    @SuppressWarnings("unchecked")
    private static void applyParameterDescriptions(
            Map<String, Object> root, List<McpToolParameterMetadata> parameters) {
        if (!(root.get("properties") instanceof Map<?, ?> properties)) {
            return;
        }
        for (McpToolParameterMetadata parameter : parameters) {
            if (properties.get(parameter.externalName()) instanceof Map<?, ?> propertySchema
                    && !parameter.description().isBlank()) {
                ((Map<String, Object>) propertySchema).put("description", parameter.description());
            }
        }
    }
}
