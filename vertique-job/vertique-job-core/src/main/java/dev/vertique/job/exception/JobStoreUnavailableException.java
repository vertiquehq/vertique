// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.exception;

import dev.vertique.core.exception.UnavailableException;

/**
 * A transient failure of the job store, including a statistics query stopped by its statement timeout.
 *
 * <p>For a command, the outcome of the commit can be unknown: retryability signals that another attempt might
 * succeed, never that a previous write rolled back. The message names only the operation and the failure
 * category. The underlying failure is the cause.
 */
public class JobStoreUnavailableException extends UnavailableException {

    /**
     * Creates the exception.
     *
     * @param message a description naming only the operation and the failure category
     * @param cause   the underlying persistence failure
     */
    public JobStoreUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Returns whether another attempt of the same operation might succeed.
     *
     * @return always {@code true}
     */
    public boolean retryable() {
        return true;
    }
}
