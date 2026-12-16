// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.operations;

import dev.vertique.job.JobState;
import java.util.Objects;
import java.util.UUID;

/**
 * The outcome of a successful cancellation command.
 *
 * @param executionId   the execution ID
 * @param state         the state of the execution after the command
 * @param attemptNumber the zero-based attempt number of the execution
 * @param changed       whether this command cancelled the execution; {@code false} when that attempt was already
 *                      cancelled
 */
public record JobCancellation(UUID executionId, JobState state, int attemptNumber, boolean changed) {

    /** Requires every reference component. */
    public JobCancellation {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(state, "state");
    }
}
