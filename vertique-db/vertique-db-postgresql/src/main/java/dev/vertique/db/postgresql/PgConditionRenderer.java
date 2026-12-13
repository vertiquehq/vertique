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
        BitSet awaitingCommand = new BitSet();
        awaitingCommand.set(0);
        int where = -1;
        BitSet positions = new BitSet();
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            String word = token.text().toUpperCase(Locale.ROOT);
            if (word.startsWith("$") && word.length() > 1) {
                positions.set(position(word, arity) - 1);
                continue;
            }
            if (word.equals("AS") || word.equals(".")) {
                // Consume only the name itself. Even AS can be a column label.
                if (i + 1 < tokens.size() && isName(tokens.get(i + 1).text())) {
                    i++;
                }
                continue;
            }
            if (word.equals(";") || word.equals("INTO")) {
                throw unsupported();
            }
            int depth = token.depth();
            boolean startsBody = is(tokens, i - 1, "(");
            // A WITH list may itself precede the command in a CTE body.
            if (startsBody && word.equals("WITH")) {
                awaitingCommand.set(depth);
            }
            if (awaitingCommand.get(depth) || startsBody) {
                switch (word) {
                    case "SELECT" -> awaitingCommand.clear(depth);
                    case "TABLE", "VALUES" -> {
                        if (depth == 0) {
                            throw unsupported();
                        }
                        awaitingCommand.clear(depth);
                    }
                    case "INSERT", "UPDATE", "DELETE", "MERGE" -> throw unsupported();
                    default -> {}
                }
                continue;
            }
            if (depth != 0) {
                continue;
            }
            switch (word) {
                case "WHERE" -> {
                    if (where >= 0 || i + 1 == tokens.size()) {
                        throw unsupported();
                    }
                    where = token.start() + word.length();
                }
                case "FOR", "NOWAIT", "SKIP" -> {
                    if (isLock(tokens, i, paged)) {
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
        if (awaitingCommand.get(0) || positions.cardinality() != arity) {
            throw unsupported();
        }
        return where;
    }

    private static boolean isName(String token) {
        return !token.isEmpty() && (Character.isLetter(token.charAt(0)) || token.charAt(0) == '_');
    }

    private static boolean isLock(List<Token> tokens, int i, boolean paged) {
        if (is(tokens, i, "SKIP")) {
            return is(tokens, i + 1, "LOCKED");
        }
        if (is(tokens, i, "NOWAIT")) {
            return !paged && i == tokens.size() - 1;
        }
        return is(tokens, i + 1, "UPDATE")
                || is(tokens, i + 1, "SHARE")
                || (is(tokens, i + 1, "KEY") && is(tokens, i + 2, "SHARE"))
                || (is(tokens, i + 1, "NO") && is(tokens, i + 2, "KEY") && is(tokens, i + 3, "UPDATE"));
    }

    private static boolean is(List<Token> tokens, int index, String word) {
        return index >= 0 && index < tokens.size() && tokens.get(index).text().equalsIgnoreCase(word);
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
