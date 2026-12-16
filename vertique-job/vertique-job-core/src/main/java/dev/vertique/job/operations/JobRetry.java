// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.operations;

import java.util.Objects;
import java.util.UUID;

/**
 * The outcome of a successful retry command.
 *
 * @param executionId      the ID of the execution that was retried
 * @param retryExecutionId the ID of the successor execution; it can refer to an execution that has since finished
 *                         or been purged
 * @param created          whether this command created the successor; {@code false} when an earlier command did
 */
public record JobRetry(UUID executionId, UUID retryExecutionId, boolean created) {

    /** Requires both IDs. */
    public JobRetry {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(retryExecutionId, "retryExecutionId");
    }
}
