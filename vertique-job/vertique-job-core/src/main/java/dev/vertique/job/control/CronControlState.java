// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.control;

import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.UUID;

/**
 * INTERNAL framework seam. The stored control state of one managed cron job.
 *
 * @param paused    whether new admissions are stopped
 * @param revision  the control revision
 * @param resumedAt the resume boundary, or {@code null} if the job was never resumed
 * @param receipt   the latest admitted manual request, or {@code null} if there is none
 */
public record CronControlState(
        boolean paused,
        long revision,
        @Nullable Instant resumedAt,
        @Nullable Receipt receipt) {

    /**
     * The latest admitted manual request of a job.
     *
     * @param requestId        the caller's request id
     * @param expectedRevision the revision the request named
     * @param admittedRevision the revision the admission produced
     * @param executionId      the admitted execution
     */
    public record Receipt(UUID requestId, long expectedRevision, long admittedRevision, UUID executionId) {}

    /**
     * Tells whether this state's receipt belongs to the given logical request.
     *
     * @param expectedRevision the revision the request names
     * @param requestId        the request id
     * @return {@code true} if the latest receipt has both the same request id and the same named revision
     */
    public boolean matches(long expectedRevision, UUID requestId) {
        return receipt != null
                && receipt.expectedRevision() == expectedRevision
                && receipt.requestId().equals(requestId);
    }
}
