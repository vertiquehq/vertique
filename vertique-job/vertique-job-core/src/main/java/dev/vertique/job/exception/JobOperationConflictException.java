// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.exception;

import dev.vertique.core.exception.ConflictException;
import dev.vertique.job.operations.JobConflictReason;
import java.util.Objects;

/** An operator command on a job execution was refused and had no effect. */
public class JobOperationConflictException extends ConflictException {

    private final JobConflictReason reason;

    /**
     * Creates the exception. The message is fixed per reason.
     *
     * @param reason why the command was refused
     */
    public JobOperationConflictException(JobConflictReason reason) {
        super(message(Objects.requireNonNull(reason, "reason")));
        this.reason = reason;
    }

    /**
     * Returns why the command was refused.
     *
     * @return the reason
     */
    public JobConflictReason reason() {
        return reason;
    }

    private static String message(JobConflictReason reason) {
        return switch (reason) {
            case ATTEMPT_CONFLICT -> "Job execution does not match the expected type, state or attempt";
            case RETRY_UNAVAILABLE -> "Job execution cannot be retried";
            case KEY_IN_USE -> "Another unfinished job execution holds the idempotency key";
        };
    }
}
