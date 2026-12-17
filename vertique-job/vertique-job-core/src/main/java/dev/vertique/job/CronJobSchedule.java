// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import jakarta.annotation.Nullable;
import java.time.Instant;

/**
 * Immutable record representing a cron job schedule definition persisted in the
 * {@code job_schedules} table for dashboard visibility.
 *
 * <p>Schedule definitions are written by {@link dev.vertique.job.CronRepository#saveSchedule} at
 * application startup. Registration refreshes the definition but preserves the enabled flag
 * of a managed schedule so a restart cannot undo an operator pause.
 *
 * @param jobId          unique job identifier
 * @param cronExpression cron expression string (e.g. {@code "0 0 8 * * *"})
 * @param handler        event bus address of the handler service method; kept for backward
 *                       compatibility with rows written before the {@code target} field was added;
 *                       may be {@code null} for {@code service:} targets
 * @param target         canonical target reference string (e.g. {@code "service:my.op"} or
 *                       {@code "eventbus:some/address"}); {@code null} for legacy rows written
 *                       before this field was introduced (callers should derive the target as
 *                       {@code "eventbus:" + handler} in that case)
 * @param executionMode  execution mode name: {@code "EVERY_INSTANCE"} or {@code "SINGLE_INSTANCE"}
 * @param timezone       timezone ID used to evaluate the cron expression (e.g. {@code "UTC"})
 * @param enabled        whether the schedule is currently active
 * @param overlapPolicy  overlap policy name: {@code "SKIP"} or {@code "QUEUE_ONE"}
 * @param tracked        whether individual executions are persisted to {@code job_executions}
 * @param lastFiredAt    the instant this job last fired, or {@code null} if it has never fired
 * @param nextFireAt     the computed next fire instant, or {@code null} if not yet computed
 * @param revision       the control revision of a managed schedule, or {@code null} if the schedule is not managed;
 *                       the {@code enabled} flag of a managed schedule is the inverse of its paused state
 * @param resumedAt      the resume boundary of a managed schedule, or {@code null} if it was never resumed or is not
 *                       managed
 */
public record CronJobSchedule(
        String jobId,
        String cronExpression,
        String handler,
        String target,
        String executionMode,
        String timezone,
        boolean enabled,
        String overlapPolicy,
        boolean tracked,
        Instant lastFiredAt,
        Instant nextFireAt,
        @Nullable Long revision,
        @Nullable Instant resumedAt) {

    /**
     * Returns whether the schedule is managed, that is, whether it carries a control revision.
     *
     * @return {@code true} if {@code revision} is not {@code null}
     */
    public boolean managed() {
        return revision != null;
    }
}
