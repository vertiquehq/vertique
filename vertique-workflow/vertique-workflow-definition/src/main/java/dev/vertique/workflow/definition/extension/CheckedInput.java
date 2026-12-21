// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

import dev.vertique.workflow.definition.schema.ExtensionStep;

record CheckedInput(ExtensionStep step) implements ExtensionInput {
    static final class Rejection extends IllegalArgumentException {
        final String field;

        Rejection(String field) {
            super("Invalid extension input");
            this.field = field;
        }
    }

    private <T> T get(String name, Class<T> type) {
        Object value = name == null ? null : step.inputs().get(name);
        if (!type.isInstance(value)) throw new IllegalArgumentException("Invalid extension field");
        return type.cast(value);
    }

    @Override
    public String stringValue(String field) {
        return get(field, String.class);
    }

    @Override
    public long longValue(String field) {
        return get(field, Long.class);
    }

    @Override
    public boolean booleanValue(String field) {
        return get(field, Boolean.class);
    }

    @Override
    public String exit(String name) {
        if (name == null || !step.exits().containsKey(name))
            throw new IllegalArgumentException("Invalid extension exit");
        return step.exits().get(name);
    }
}
