// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.exception;

import dev.vertique.core.exception.TechnicalException;

/**
 * A persistence or result-decoding failure of a job query or command that is not expected to clear on retry.
 *
 * <p>The message names only the operation and the failure category. The underlying failure is the cause.
 */
public class JobStoreException extends TechnicalException {

    /**
     * Creates the exception.
     *
     * @param message a description naming only the operation and the failure category
     * @param cause   the underlying persistence or decoding failure
     */
    public JobStoreException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Returns whether another attempt of the same operation might succeed.
     *
     * @return always {@code false}
     */
    public boolean retryable() {
        return false;
    }
}
