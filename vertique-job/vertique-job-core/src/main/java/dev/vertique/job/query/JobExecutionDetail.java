// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import dev.vertique.job.JobAttribution;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The detail projection of one job execution. It carries no input, diagnostic text or propagation metadata.
 *
 * <p>The eligibility flags describe the stored row when it was read. Neither predicts a race with another writer,
 * proves that a worker is deployed or says anything about the caller's permissions.
 *
 * @param summary          the listing projection of the execution
 * @param updatedAt        the time of the last stored update, including progress
 * @param progress         the stored progress counters
 * @param retryOfExecutionId the execution this one was created from by an operator retry, or {@code null}
 * @param retryExecutionId the execution an operator retry created from this one, or {@code null}; it can refer to
 *                         a purged execution
 * @param cancelEligible   whether the execution is a delayed execution that is processing
 * @param retryEligible    whether the execution is a delayed dead letter without a successor whose handler, queue
 *                         and stored propagation metadata permit a retry
 * @param initiatedBy the initiation of this execution, if recorded
 * @param retriedBy the operator retry that created the successor, if recorded
 * @param cancelledBy the committed operator cancellation, if recorded
 */
public record JobExecutionDetail(
        JobExecutionSummary summary,
        Instant updatedAt,
        JobProgressCounts progress,
        @Nullable UUID retryOfExecutionId,
        @Nullable UUID retryExecutionId,
        boolean cancelEligible,
        boolean retryEligible,
        @Nullable JobAttribution initiatedBy,
        @Nullable JobAttribution retriedBy,
        @Nullable JobAttribution cancelledBy) {
    /** Creates a record without attribution, as returned by older producers. */
    public JobExecutionDetail(
            JobExecutionSummary summary,
            Instant updatedAt,
            JobProgressCounts progress,
            @Nullable UUID retryOfExecutionId,
            @Nullable UUID retryExecutionId,
            boolean cancelEligible,
            boolean retryEligible) {
        this(
                summary,
                updatedAt,
                progress,
                retryOfExecutionId,
                retryExecutionId,
                cancelEligible,
                retryEligible,
                null,
                null,
                null);
    }

    /** Requires the components that are always present. */
    public JobExecutionDetail {
        Objects.requireNonNull(summary, "summary");
        Objects.requireNonNull(updatedAt, "updatedAt");
        Objects.requireNonNull(progress, "progress");
    }

    /**
     * Returns the stored scope of the execution.
     *
     * @return the scope key of {@link #summary()}
     */
    public String scopeKey() {
        return summary.scopeKey();
    }
}
