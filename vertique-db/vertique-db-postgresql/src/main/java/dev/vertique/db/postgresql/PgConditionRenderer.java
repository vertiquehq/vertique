// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.postgresql;

import dev.vertique.db.exception.InvalidDataAccessUsageException;
import dev.vertique.db.query.Condition;
import dev.vertique.db.query.ConditionRenderer;
import dev.vertique.db.query.SqlScanner;
import dev.vertique.db.query.SqlScanner.Token;
import io.vertx.sqlclient.Tuple;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;

/** One instance per PostgreSQL statement. */
final class PgConditionRenderer extends ConditionRenderer {
    @Override
    protected void placeholder(int position) {
        sql.append('$').append(position);
    }

    Result compose(String base, Tuple values, List<Condition> filters, boolean paged) {
        var scan = SqlScanner.scan(base);

        int where = validate(scan.tokens(), values.size(), paged);
        for (int i = 0; i < values.size(); i++) {
            params.addValue(values.getValue(i));
        }
        if (where < 0) {
            sql.append(scan.sql());
        } else {
            sql.append(scan.sql(), 0, where)
                    .append(" (")
                    .append(scan.sql(), where, scan.sql().length())
                    .append(')');
        }
        boolean filtered = render(filters, where < 0 ? " WHERE " : " AND (", " AND ");
        if (where >= 0 && filtered) {
            sql.append(')');
        }
        return new Result(sql.toString(), params, true, where >= 0 || filtered);
    }

    @Override
    protected void membership(String column, String[] values) {
        sql.append(column).append(" = ");
        if (values.length == 1) {
            bind(values[0]);
        } else {
            sql.append("ANY(");
            bind(values);
            sql.append("::varchar[])");
        }
    }

    /** Return the end of the outer WHERE keyword, or -1. Nested clauses retain their own scope. */
    private static int validate(List<Token> tokens, int arity, boolean paged) {
        if (tokens.isEmpty() || !(is(tokens, 0, "SELECT") || is(tokens, 0, "WITH"))) {
            throw unsupported();
        }
        boolean selected = false;
        int where = -1;
        BitSet positions = new BitSet();
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            String word = token.text().toUpperCase(Locale.ROOT);
            if (word.startsWith("$") && word.length() > 1) {
                positions.set(position(word, arity) - 1);
                continue;
            }
            if (word.equals(";") || word.equals("INTO")) {
                throw unsupported();
            }
            if (token.depth() != 0) {
                // A write in a WITH body is independent of the outer WHERE.
                if (is(tokens, i - 1, "(")
                        && switch (word) {
                            case "INSERT", "UPDATE", "DELETE", "MERGE" -> true;
                            default -> false;
                        }) {
                    throw unsupported();
                }
                continue;
            }
            if (!selected) {
                switch (word) {
                    case "SELECT" -> selected = true;
                    case "INSERT", "UPDATE", "DELETE", "MERGE", "VALUES", "TABLE" -> throw unsupported();
                    default -> {}
                }
                continue;
            }
            switch (word) {
                case "WHERE" -> {
                    if (where >= 0 || i + 1 == tokens.size()) {
                        throw unsupported();
                    }
                    where = token.start() + word.length();
                }
                case "FOR", "NOWAIT" -> throw new IllegalArgumentException("Apply locks through queryClause");
                case "SKIP" -> {
                    if (is(tokens, i + 1, "LOCKED")) {
                        throw new IllegalArgumentException("Apply locks through queryClause");
                    }
                }
                case "ORDER", "LIMIT", "OFFSET" -> {
                    if (word.equals("ORDER") && !is(tokens, i + 1, "BY")) {
                        continue;
                    }
                    if (paged) {
                        throw new IllegalArgumentException("Pagination owns ordering and limits");
                    }
                    throw unsupported();
                }
                case "SELECT", "UNION", "INTERSECT", "EXCEPT", "FETCH", "WINDOW", "GROUP", "HAVING" ->
                    throw unsupported();
                default -> {}
            }
        }
        if (!selected || positions.cardinality() != arity) {
            throw unsupported();
        }
        return where;
    }

    private static boolean is(List<Token> tokens, int index, String word) {
        return index < tokens.size() && tokens.get(index).text().equalsIgnoreCase(word);
    }

    private static int position(String token, int arity) {
        try {
            int value = Integer.parseInt(token, 1, token.length(), 10);
            if (value > 0 && value <= arity) {
                return value;
            }
        } catch (NumberFormatException ignored) {
            // Discard the exception, which includes the original input.
        }
        throw new InvalidDataAccessUsageException("Invalid base parameter position");
    }

    private static InvalidDataAccessUsageException unsupported() {
        return new InvalidDataAccessUsageException("Expected a supported SELECT for where");
    }
}
