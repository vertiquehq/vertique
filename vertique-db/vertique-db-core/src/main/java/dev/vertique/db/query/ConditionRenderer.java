// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.query;

import io.vertx.sqlclient.Tuple;
import java.util.List;

/** INTERNAL — per-build traversal bridge for framework adapters. */
public abstract class ConditionRenderer {
    /** INTERNAL — the SQL under construction. */
    protected final StringBuilder sql = new StringBuilder();
    /** INTERNAL — parameters in statement order. */
    protected final Tuple params = Tuple.tuple();

    /** INTERNAL — start a fresh rendering. */
    protected ConditionRenderer() {}

    /** INTERNAL — append a placeholder and its value. */
    protected final void bind(Object value) {
        params.addValue(Condition.copyValue(value));
        placeholder(params.size());
    }

    /** INTERNAL — append the vendor placeholder at a one-based position. */
    protected abstract void placeholder(int position);

    /** INTERNAL — render accumulated filters in call order. */
    protected final void render(List<Condition> conditions) {
        for (int i = 0; i < conditions.size(); i++) {
            if (i > 0) {
                sql.append(" AND ");
            }
            conditions.get(i).render(this);
        }
    }

    /** INTERNAL — one build's SQL, values and lexical state. */
    public record Result(String sql, Tuple params, boolean optedIn, boolean hasOuterWhere) {
        @Override
        public String toString() {
            return "ConditionRenderer.Result";
        }
    }
}
