// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.query;

import dev.vertique.db.exception.InvalidDataAccessUsageException;
import jakarta.annotation.Nullable;
import java.lang.reflect.Array;
import java.util.List;
import java.util.function.Consumer;

/**
 * An immutable predicate for repository reads. Columns are application-selected, unquoted
 * identifier paths. Values are bound separately. Arrays are copied, other driver values
 * must remain stable until execution. A condition can be reused across queries.
 */
public final class Condition {
    private final Consumer<ConditionRenderer> expression;

    private Condition(Consumer<ConditionRenderer> expression) {
        this.expression = expression;
    }

    /**
     * Compares a column with a bound value. A null value binds SQL NULL.
     *
     * @param column column path to quote
     * @param value value to bind
     * @return the equality predicate
     * @throws InvalidDataAccessUsageException if the column is invalid
     */
    public static Condition eq(String column, @Nullable Object value) {
        String name = columnName(column);
        Object snapshot = copyValue(value);
        return new Condition(renderer -> {
            renderer.sql.append(name).append(" = ");
            renderer.bind(snapshot);
        });
    }

    private static String columnName(String column) {
        try {
            return SqlIdentifier.quote(SqlIdentifier.validate(column));
        } catch (NullPointerException | InvalidDataAccessUsageException ignored) {
            throw new InvalidDataAccessUsageException("Invalid condition column");
        }
    }

    static Object copyValue(Object value) {
        if (value == null || !value.getClass().isArray()) {
            return value;
        }
        int length = Array.getLength(value);
        Object copy = Array.newInstance(value.getClass().getComponentType(), length);
        System.arraycopy(value, 0, copy, 0, length);
        return copy;
    }

    static void appendTo(List<Condition> target, Condition[] conditions) {
        if (conditions == null || conditions.length == 0) {
            throw new InvalidDataAccessUsageException("Expected one or more conditions");
        }
        for (Condition condition : conditions) {
            if (condition == null) {
                throw new InvalidDataAccessUsageException("Missing condition");
            }
        }
        target.addAll(List.of(conditions));
    }

    void render(ConditionRenderer renderer) {
        expression.accept(renderer);
    }
}
