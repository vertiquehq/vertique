// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.Objects;

/**
 * The listing projection of one recorded cron schedule.
 *
 * @param scopeKey       the scope of the schedule, always {@code default}
 * @param jobId          the logical job ID
 * @param cronExpression the recorded cron expression
 * @param timezone       the recorded time zone
 * @param executionMode  the recorded execution mode
 * @param overlapPolicy  the recorded overlap policy
 * @param enabled        the stored flag, false while a managed schedule is paused
 * @param tracked        the recorded tracked flag
 * @param lastFiredAt    the recorded last fire time, or {@code null}
 * @param nextFireAt     the recorded next fire time, or {@code null}
 */
public record JobScheduleSummary(
        String scopeKey,
        String jobId,
        String cronExpression,
        String timezone,
        String executionMode,
        String overlapPolicy,
        boolean enabled,
        boolean tracked,
        @Nullable Instant lastFiredAt,
        @Nullable Instant nextFireAt) {

    /** Requires the components that are always present. */
    public JobScheduleSummary {
        Objects.requireNonNull(scopeKey, "scopeKey");
        Objects.requireNonNull(jobId, "jobId");
        Objects.requireNonNull(cronExpression, "cronExpression");
        Objects.requireNonNull(timezone, "timezone");
        Objects.requireNonNull(executionMode, "executionMode");
        Objects.requireNonNull(overlapPolicy, "overlapPolicy");
    }
}
