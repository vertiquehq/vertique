// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

import dev.vertique.workflow.definition.schema.ExtensionStep;
import dev.vertique.workflow.definition.validator.Violation;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Report trusted field paths only. Neither unknown keys nor submitted values are diagnostics. */
record PlacementCheck(String definition, long version, ExtensionStep step, int index, List<Violation> violations) {
    private void error(String code, String path, String reason) {
        String id = ExtensionRegistry.name(step.id()) ? step.id() : "<invalid>";
        violations.add(
                new Violation(definition, version, id, null, code, "steps[" + index + "]" + path + ": " + reason));
    }

    void unavailable() {
        error("EXTENSION_UNAVAILABLE", "", "Extension is unavailable");
    }

    boolean header(int ordinal) {
        if (ordinal > 32) error("EXTENSION_LIMIT", "", "Too many placements");
        if (!ExtensionRegistry.name(step.id())) error("EXTENSION_INVALID", ".id", "Invalid placement name");
        boolean kind = ExtensionRegistry.qualified(step.kind());
        boolean positive = step.version() != null && step.version() > 0;
        if (!kind) error("EXTENSION_INVALID", ".kind", "Expected a qualified name");
        if (!positive) error("EXTENSION_INVALID", ".version", "Expected a positive version");
        limits(step.inputs(), ".inputs");
        limits(step.exits(), ".exits");
        return kind && positive;
    }

    private void limits(Map<String, ?> values, String path) {
        if (values == null) return;
        if (values.size() > 16) error("EXTENSION_LIMIT", path, "Too many entries");
        for (Object value : values.values()) {
            if (value instanceof String text && text.codePointCount(0, text.length()) > 255) {
                error("EXTENSION_LIMIT", path, "String is too long");
                break;
            }
        }
    }

    void arguments(ExtensionRegistry.Grant<?> grant, Class<?> state, Set<String> ids) {
        if (ExtensionRegistry.name(step.id()) && !ids.contains(step.id()))
            error("EXTENSION_PLACEMENT_INVALID", ".id", "Placement must be outside fork branches");
        if (state != null && state != grant.stateType())
            error("EXTENSION_STATE_TYPE_MISMATCH", "", "Incompatible state type");
        if (step.inputs() == null) {
            error("EXTENSION_INPUT_INVALID", ".inputs", "Required input map");
        } else {
            grant.fields().forEach((field, type) -> {
                Object value = step.inputs().get(field);
                boolean matches =
                        switch (type) {
                            case STRING -> value instanceof String;
                            case LONG -> value instanceof Long;
                            case BOOLEAN -> value instanceof Boolean;
                        };
                if (!matches) error("EXTENSION_INPUT_INVALID", ".inputs." + field, "Missing or mistyped field");
            });
            if (!grant.fields().keySet().containsAll(step.inputs().keySet()))
                error("EXTENSION_INPUT_INVALID", ".inputs.<unknown>", "Undeclared input");
        }
        if (step.exits() == null) {
            error("EXTENSION_EXIT_INVALID", ".exits", "Required exit map");
        } else {
            for (String exit : grant.exits()) {
                String target = step.exits().get(exit);
                if (target == null || target.isBlank() || target.equals(step.id()) || !ids.contains(target))
                    error("EXTENSION_EXIT_INVALID", ".exits." + exit, "Expected another top-level host step");
            }
            if (!grant.exits().containsAll(step.exits().keySet()))
                error("EXTENSION_EXIT_INVALID", ".exits.<unknown>", "Undeclared exit");
        }
    }
}
