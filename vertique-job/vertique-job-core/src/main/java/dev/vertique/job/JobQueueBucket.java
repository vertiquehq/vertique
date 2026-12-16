// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import jakarta.annotation.Nullable;

/**
 * The due delayed work of one queue bucket at the time of a {@link JobQueueSample}.
 *
 * @param due         the number of due entries; never negative
 * @param oldestDueAt the earliest scheduled time among the due entries; {@code null} exactly when {@code due} is zero
 */
public record JobQueueBucket(long due, @Nullable java.time.Instant oldestDueAt) {

    /**
     * Validates the bucket.
     *
     * @throws IllegalArgumentException if {@code due} is negative, or if {@code oldestDueAt} is present for an empty
     *                                  bucket or absent for a nonempty one
     */
    public JobQueueBucket {
        if (due < 0) {
            throw new IllegalArgumentException("due must not be negative");
        }
        if ((due == 0) != (oldestDueAt == null)) {
            throw new IllegalArgumentException("oldestDueAt must be present exactly when due is positive");
        }
    }
}
