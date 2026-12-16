// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.operations;

import java.util.Objects;

/**
 * A stored handler address and queue whose dead-lettered delayed executions an operator may retry.
 *
 * <p>Both values match exactly, with no wildcard. An application contributes the targets it declares safe to run
 * again; no target is retryable by default. Contribute a target only when its handler can process the original
 * input again, tolerates repeated side effects and uses the persisted job scope.
 *
 * @param handler the handler address as stored on the execution
 * @param queue   the queue as stored on the execution
 */
public record JobRetryTarget(String handler, String queue) {

    /** Requires both components. */
    public JobRetryTarget {
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(queue, "queue");
    }
}
