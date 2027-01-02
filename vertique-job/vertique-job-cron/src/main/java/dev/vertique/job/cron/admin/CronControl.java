// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.admin;

import jakarta.annotation.Nullable;
import java.time.Instant;

/**
 * Current control state of one managed cron job.
 *
 * @param jobId          the exact job id
 * @param scopeKey       the scope the job's executions run in; always {@code default}
 * @param paused         whether new admissions are stopped
 * @param revision       the control revision; advances when a pause or resume changes the job's state
 * @param triggerEnabled whether the owner permits manual runs and this node runs cluster jobs.
 *                       Caller permissions, pause state and capacity are checked separately
 * @param resumedAt      database time of the latest resume, or {@code null} if the job was never resumed
 */
public record CronControl(
        String jobId,
        String scopeKey,
        boolean paused,
        long revision,
        boolean triggerEnabled,
        @Nullable Instant resumedAt) {}
