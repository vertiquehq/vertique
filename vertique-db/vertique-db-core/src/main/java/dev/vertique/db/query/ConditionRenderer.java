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

    /** INTERNAL — render a non-null string selection, including an empty one. */
    protected abstract void membership(String column, String[] values);

    /** INTERNAL — emit the prefix only if a predicate survives omission. */
    protected final boolean render(List<Condition> conditions, String prefix, String separator) {
        boolean emitted = false;
        for (Condition condition : conditions) {
            if (condition != Condition.omit()) {
                sql.append(emitted ? separator : prefix);
                condition.render(this);
                emitted = true;
            }
        }
        return emitted;
    }

    /** INTERNAL — one build's SQL, values and lexical state. */
    public record Result(String sql, Tuple params, boolean optedIn, boolean hasOuterWhere) {
        @Override
        public String toString() {
            return "ConditionRenderer.Result";
        }
    }
}
