// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import lombok.Builder;

/**
 * An immutable selection of job executions. Fields combine with AND, and an omitted field does not restrict the
 * selection. Text fields match exactly.
 *
 * <p>Time bounds named {@code From} include the instant, {@code Before} excludes it and {@code Through} includes
 * it. An execution without the bounded timestamp fails any bound on that timestamp.
 *
 * <p>A scope selection is a filter and conveys no authority. {@code null} leaves the scope unrestricted, an empty
 * set matches nothing, and {@code *} has no special meaning.
 *
 * <p>Construction validates the selection and throws {@link ValidationException} for a {@code null} element in a
 * set, an invalid scope key, a bound outside years 1–9999 UTC or more precise than a microsecond, or a reversed or empty interval.
 *
 * @param states           the states to include; empty (the default) includes every state
 * @param jobType          the job type, or {@code null}
 * @param scopeKeys        the exact scope keys to include, or {@code null} for every scope
 * @param jobId            the logical job ID, or {@code null}
 * @param handler          the stored handler address, or {@code null}
 * @param queue            the queue, or {@code null}
 * @param createdFrom      inclusive lower bound of the creation time, or {@code null}
 * @param createdBefore    exclusive upper bound of the creation time, or {@code null}
 * @param completedFrom    inclusive lower bound of the completion time, or {@code null}
 * @param completedBefore  exclusive upper bound of the completion time, or {@code null}
 * @param scheduledThrough inclusive upper bound of the scheduled time, or {@code null}
 */
@Builder(toBuilder = true)
public record JobExecutionFilter(
        Set<JobState> states,
        @Nullable JobType jobType,
        @Nullable Set<String> scopeKeys,
        @Nullable String jobId,
        @Nullable String handler,
        @Nullable String queue,
        @Nullable Instant createdFrom,
        @Nullable Instant createdBefore,
        @Nullable Instant completedFrom,
        @Nullable Instant completedBefore,
        @Nullable Instant scheduledThrough) {

    /** Validates the selection and snapshots its sets. */
    public JobExecutionFilter {
        if (states == null) {
            states = Set.of();
        } else {
            var copy = new HashSet<>(states);
            if (copy.contains(null)) {
                throw new ValidationException("states must not contain null");
            }
            states = Set.copyOf(copy);
        }
        scopeKeys = JobFilters.scopeKeys(scopeKeys);
        JobFilters.microseconds("createdFrom", createdFrom);
        JobFilters.microseconds("createdBefore", createdBefore);
        JobFilters.microseconds("completedFrom", completedFrom);
        JobFilters.microseconds("completedBefore", completedBefore);
        JobFilters.microseconds("scheduledThrough", scheduledThrough);
        JobFilters.interval("created", createdFrom, createdBefore);
        JobFilters.interval("completed", completedFrom, completedBefore);
    }

    /**
     * Returns a copy restricted to one scope key, with every other field unchanged.
     *
     * @param scopeKey the only scope key to include, or {@code null} to clear the scope restriction
     * @return the copy
     * @throws ValidationException if {@code scopeKey} is not a valid scope key
     */
    public JobExecutionFilter withScopeKey(@Nullable String scopeKey) {
        return withScopeKeys(scopeKey == null ? null : Set.of(scopeKey));
    }

    /**
     * Returns a copy with the scope restriction replaced, and every other field unchanged.
     *
     * @param scopeKeys the scope keys to include; empty matches nothing and {@code null} clears the restriction
     * @return the copy
     * @throws ValidationException if a key is {@code null} or not a valid scope key
     */
    public JobExecutionFilter withScopeKeys(@Nullable Set<String> scopeKeys) {
        return toBuilder().scopeKeys(scopeKeys).build();
    }
}
