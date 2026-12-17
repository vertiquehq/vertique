// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.exception;

import dev.vertique.core.exception.ConflictException;

/** The stored input of a job execution exceeds the size a query returns. No part of the input is returned. */
public class JobPayloadTooLargeException extends ConflictException {

    /** Creates the exception with its fixed message. */
    public JobPayloadTooLargeException() {
        super("Job execution input is too large to return");
    }
}
