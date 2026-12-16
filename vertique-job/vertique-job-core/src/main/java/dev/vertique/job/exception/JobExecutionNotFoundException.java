// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.exception;

import dev.vertique.core.exception.NotFoundException;

/** The requested job execution does not exist, including one that retention has purged. */
public class JobExecutionNotFoundException extends NotFoundException {

    /** Creates the exception with its fixed message. */
    public JobExecutionNotFoundException() {
        super("Job execution not found");
    }
}
