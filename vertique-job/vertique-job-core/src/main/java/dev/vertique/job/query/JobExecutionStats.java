// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import dev.vertique.job.JobState;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * Counts over the job executions matching one filter, taken at a single database observation time.
 *
 * <p>The counts describe executions, not distinct logical jobs.
 *
 * @param asOf        the database time of the observation
 * @param counts      the number of matching executions in each state; immutable
 * @param due         the matching delayed, enqueued executions scheduled at or before {@code asOf}
 * @param future      the matching delayed, enqueued executions scheduled after {@code asOf}
 * @param oldestDueAt the earliest scheduled time among the due executions, or {@code null} when none is due
 */
public record JobExecutionStats(
        Instant asOf,
        Map<JobState, Long> counts,
        long due,
        long future,
        @Nullable Instant oldestDueAt) {

    /** Requires the observation time and snapshots the counts. */
    public JobExecutionStats {
        Objects.requireNonNull(asOf, "asOf");
        Objects.requireNonNull(counts, "counts");
        var copy = new EnumMap<JobState, Long>(JobState.class);
        counts.forEach((state, count) -> copy.put(state, Objects.requireNonNull(count, "count")));
        counts = Collections.unmodifiableMap(copy);
    }
}
