// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import dev.vertique.core.exception.ValidationException;
import jakarta.annotation.Nullable;
import java.util.Set;
import lombok.Builder;

/**
 * An immutable selection of recorded cron schedules. Fields combine with AND, and an omitted field does not
 * restrict the selection.
 *
 * <p>Every recorded schedule belongs to the scope {@code default}, so a scope selection that does not contain it
 * matches nothing. A scope selection is a filter and conveys no authority.
 *
 * @param scopeKeys the exact scope keys to include, or {@code null} for no restriction; empty matches nothing
 * @param jobId     the logical job ID, matched exactly, or {@code null}
 * @param enabled   the recorded enabled flag, or {@code null}
 * @param tracked   the recorded tracked flag, or {@code null}
 */
@Builder(toBuilder = true)
public record JobScheduleFilter(
        @Nullable Set<String> scopeKeys,
        @Nullable String jobId,
        @Nullable Boolean enabled,
        @Nullable Boolean tracked) {

    /** Validates and snapshots the scope selection. */
    public JobScheduleFilter {
        scopeKeys = JobFilters.scopeKeys(scopeKeys);
    }

    /**
     * Returns a copy restricted to one scope key, with every other field unchanged.
     *
     * @param scopeKey the only scope key to include, or {@code null} to clear the scope restriction
     * @return the copy
     * @throws ValidationException if {@code scopeKey} is not a valid scope key
     */
    public JobScheduleFilter withScopeKey(@Nullable String scopeKey) {
        return withScopeKeys(scopeKey == null ? null : Set.of(scopeKey));
    }

    /**
     * Returns a copy with the scope restriction replaced, and every other field unchanged.
     *
     * @param scopeKeys the scope keys to include; empty matches nothing and {@code null} clears the restriction
     * @return the copy
     * @throws ValidationException if a key is {@code null} or not a valid scope key
     */
    public JobScheduleFilter withScopeKeys(@Nullable Set<String> scopeKeys) {
        return toBuilder().scopeKeys(scopeKeys).build();
    }
}
