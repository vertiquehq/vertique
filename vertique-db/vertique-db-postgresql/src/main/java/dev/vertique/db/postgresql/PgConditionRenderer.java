// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.postgresql;

import dev.vertique.db.exception.InvalidDataAccessUsageException;
import dev.vertique.db.query.Condition;
import dev.vertique.db.query.ConditionRenderer;
import dev.vertique.db.query.SqlScanner;
import io.vertx.sqlclient.Tuple;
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
        var tokens = scan.tokens();
        if (tokens.isEmpty() || !tokens.getFirst().text().equalsIgnoreCase("select") || values.size() != 0) {
            throw unsupported();
        }
        for (int i = 1; i < tokens.size(); i++) {
            var token = tokens.get(i);
            String word = token.text().toUpperCase(Locale.ROOT);
            if (word.startsWith("$") || word.equals(";")) {
                throw unsupported();
            }
            if (token.depth() != 0) {
                continue;
            }
            String next = i + 1 < tokens.size() ? tokens.get(i + 1).text() : "";
            switch (word) {
                case "FOR" -> throw new IllegalArgumentException("Apply locks through queryClause");
                case "ORDER", "LIMIT", "OFFSET" -> {
                    if (word.equals("ORDER") && !next.equalsIgnoreCase("BY")) {
                        continue;
                    }
                    if (paged) {
                        throw new IllegalArgumentException("Pagination owns ordering and limits");
                    }
                    throw unsupported();
                }
                case "WHERE", "JOIN", "INTO", "UNION", "INTERSECT", "EXCEPT", "FETCH", "WINDOW", "GROUP", "HAVING" ->
                    throw unsupported();
                default -> {}
            }
        }
        sql.append(scan.sql()).append(" WHERE ");
        render(filters);
        return new Result(sql.toString(), params, true, true);
    }

    private static InvalidDataAccessUsageException unsupported() {
        return new InvalidDataAccessUsageException("Expected a supported SELECT for where");
    }
}
