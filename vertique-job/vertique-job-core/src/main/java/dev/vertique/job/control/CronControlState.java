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
 */
public record CronControlState(
        boolean paused, long revision, @Nullable Instant resumedAt) {

    /**
     * One retained admission of a manual request. A job can have any number of them; they are not part of the
     * job's current state.
     *
     * @param requestId        the caller's request id
     * @param expectedRevision the revision the request named
     * @param admittedRevision the revision the admission produced
     * @param executionId      the admitted execution
     */
    public record Receipt(UUID requestId, long expectedRevision, long admittedRevision, UUID executionId) {}
}
