// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.schema;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A request for a host-provided step. Parsing a request grants no permission to execute it.
 *
 * @param id placement name
 * @param kind qualified registration name
 * @param version exact schema version
 * @param inputs literal arguments, with integer values normalized to Long
 * @param exits declared exit names mapped to host step ids
 */
public record ExtensionStep(
        String id, String kind, Integer version, Map<String, Object> inputs, Map<String, String> exits)
        implements StepNode {
    /** Snapshot the wire values before validation. */
    public ExtensionStep {
        if (inputs != null) {
            var values = new LinkedHashMap<String, Object>();
            inputs.forEach((key, value) -> values.put(key, literal(value)));
            inputs = Map.copyOf(values);
        }
        if (exits != null) exits = Map.copyOf(exits);
    }

    private static Object literal(Object value) {
        return switch (value) {
            case String s -> s;
            case Boolean b -> b;
            case Integer i -> i.longValue();
            case Long l -> l;
            case java.math.BigInteger n -> n.longValueExact();
            default -> throw new IllegalArgumentException("Expected a literal extension input");
        };
    }
}
