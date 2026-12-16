// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The listing projection of one job execution. It carries no input, progress text or propagation metadata.
 *
 * @param executionId   the execution ID
 * @param scopeKey      the stored scope of the execution
 * @param jobId         the logical job ID
 * @param jobType       the scheduling mechanism that created the execution
 * @param handler       the stored handler address
 * @param queue         the queue
 * @param state         the current state
 * @param attemptNumber the zero-based number of the current attempt
 * @param maxAttempts   the attempt limit of the execution
 * @param priority      the claim priority
 * @param createdAt     when the row was created; an automatic requeue does not change it
 * @param scheduledAt   when the execution is or was due, or {@code null}
 * @param startedAt     when the current attempt started, or {@code null}; can be absent on a tracked cron execution
 * @param completedAt   when the execution completed, or {@code null}
 * @param errorType     the recorded error type, or {@code null}
 */
public record JobExecutionSummary(
        UUID executionId,
        String scopeKey,
        String jobId,
        JobType jobType,
        String handler,
        String queue,
        JobState state,
        int attemptNumber,
        int maxAttempts,
        int priority,
        Instant createdAt,
        @Nullable Instant scheduledAt,
        @Nullable Instant startedAt,
        @Nullable Instant completedAt,
        @Nullable String errorType) {

    /** Requires the components that are always present. */
    public JobExecutionSummary {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(scopeKey, "scopeKey");
        Objects.requireNonNull(jobId, "jobId");
        Objects.requireNonNull(jobType, "jobType");
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(queue, "queue");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
