// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One persisted log entry of a job execution.
 *
 * @param executionId      the ID of the execution that logged the entry
 * @param scopeKey         the stored scope of that execution
 * @param logId            the persisted ID of the entry
 * @param loggedAt         when the entry was logged
 * @param level            the stored level text
 * @param message          the stored message, cut at 8,192 Unicode code points
 * @param messageTruncated whether the stored message is longer than the returned one
 */
public record JobLogItem(
        UUID executionId,
        String scopeKey,
        long logId,
        Instant loggedAt,
        String level,
        String message,
        boolean messageTruncated) {

    /** Requires every reference component. */
    public JobLogItem {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(scopeKey, "scopeKey");
        Objects.requireNonNull(loggedAt, "loggedAt");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(message, "message");
    }
}
