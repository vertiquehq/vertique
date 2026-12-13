// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.query;

import dev.vertique.db.exception.InvalidDataAccessUsageException;
import jakarta.annotation.Nullable;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * An immutable predicate for repository reads. Columns are application-selected, unquoted
 * identifier paths. Values are bound separately. Arrays are copied, other driver values
 * must remain stable until execution. A condition can be reused across queries.
 */
public final class Condition {
    private static final Condition OMITTED = new Condition(renderer -> {});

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
        return comparison(columnName(column), " = ", value);
    }

    /**
     * Compares a column with a strict upper bound, including a bound SQL null.
     *
     * @param column column path to quote
     * @param value exclusive upper bound
     * @return the comparison
     * @throws InvalidDataAccessUsageException if the column is invalid
     */
    public static Condition lt(String column, @Nullable Object value) {
        return comparison(columnName(column), " < ", value);
    }

    /**
     * Tests a column for SQL NULL without binding a parameter.
     *
     * @param column column path to quote
     * @return the null test
     * @throws InvalidDataAccessUsageException if the column is invalid
     */
    public static Condition isNull(String column) {
        String name = columnName(column);
        return new Condition(renderer -> renderer.sql.append(name).append(" IS NULL"));
    }

    /**
     * Compares a column with a non-null value.
     *
     * @param column column path to quote, validated even on omission
     * @param value value to bind, or null to omit
     * @return the equality predicate or an omission
     * @throws InvalidDataAccessUsageException if the column is invalid
     */
    public static Condition eqIfPresent(String column, @Nullable Object value) {
        return optional(columnName(column), " = ", value);
    }

    /**
     * Tests a strict upper bound when present.
     *
     * @param column column path to quote, validated even on omission
     * @param value exclusive upper bound, or null to omit
     * @return the comparison or an omission
     * @throws InvalidDataAccessUsageException if the column is invalid
     */
    public static Condition ltIfPresent(String column, @Nullable Object value) {
        return optional(columnName(column), " < ", value);
    }

    /**
     * Tests an inclusive lower bound when present.
     *
     * @param column column path to quote, validated even on omission
     * @param value inclusive lower bound, or null to omit
     * @return the comparison or an omission
     * @throws InvalidDataAccessUsageException if the column is invalid
     */
    public static Condition gteIfPresent(String column, @Nullable Object value) {
        return optional(columnName(column), " >= ", value);
    }

    private static Condition optional(String name, String operator, Object value) {
        return value == null ? OMITTED : comparison(name, operator, value);
    }

    private static Condition comparison(String name, String operator, Object value) {
        Object snapshot = copyValue(value);
        return new Condition(renderer -> {
            renderer.sql.append(name).append(operator);
            renderer.bind(snapshot);
        });
    }

    /**
     * Tests membership in a snapshot of varchar values. An empty selection matches no rows.
     *
     * @param column column path to quote
     * @param values non-null strings in iteration order
     * @return the membership predicate
     * @throws InvalidDataAccessUsageException for an invalid path, null collection or null element
     */
    public static Condition in(String column, Collection<String> values) {
        if (values == null) {
            throw new InvalidDataAccessUsageException("Missing membership values");
        }
        return inIfPresent(column, values);
    }

    /**
     * Tests membership when a collection is supplied. An empty selection matches no rows.
     *
     * @param column column path to quote, validated even on omission
     * @param values non-null strings in iteration order, or null to omit
     * @return a snapshot of the selection or an omission
     * @throws InvalidDataAccessUsageException for an invalid column or null element
     */
    public static Condition inIfPresent(String column, @Nullable Collection<String> values) {
        String name = columnName(column);
        if (values == null) {
            return OMITTED;
        }
        String[] snapshot = values.toArray(String[]::new);
        for (String value : snapshot) {
            if (value == null) {
                throw new InvalidDataAccessUsageException("Null membership element");
            }
        }
        return new Condition(renderer -> renderer.membership(name, snapshot));
    }

    /**
     * Skips an optional filter without affecting the other children.
     *
     * @return a condition that contributes no SQL or values
     */
    public static Condition omit() {
        return OMITTED;
    }

    /**
     * Combines present children with AND.
     *
     * @param children one or more conditions
     * @return the group, omitted if every child is omitted
     * @throws InvalidDataAccessUsageException for an empty list or a missing child
     */
    public static Condition and(Condition... children) {
        return group(" AND ", children);
    }

    /**
     * Combines present children with OR.
     *
     * @param children one or more conditions
     * @return the group, omitted if every child is omitted
     * @throws InvalidDataAccessUsageException for an empty list or a missing child
     */
    public static Condition or(Condition... children) {
        return group(" OR ", children);
    }

    private static Condition group(String separator, Condition[] children) {
        var present = new ArrayList<Condition>();
        appendTo(present, children);
        present.removeIf(child -> child == OMITTED);
        if (present.isEmpty()) {
            return OMITTED;
        }
        return new Condition(renderer -> {
            renderer.render(present, "(", separator);
            renderer.sql.append(')');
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
        Collections.addAll(target, conditions);
    }

    void render(ConditionRenderer renderer) {
        expression.accept(renderer);
    }
}
