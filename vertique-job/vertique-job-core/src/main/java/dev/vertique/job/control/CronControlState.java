// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.control;

import jakarta.annotation.Nullable;
import java.time.Instant;

/**
 * INTERNAL framework seam. The stored control state of one managed cron job.
 *
 * @param paused    whether new admissions are stopped
 * @param revision  the control revision
 * @param resumedAt the resume boundary, or {@code null} if the job was never resumed
 */
public record CronControlState(
        boolean paused, long revision, @Nullable Instant resumedAt) {}
