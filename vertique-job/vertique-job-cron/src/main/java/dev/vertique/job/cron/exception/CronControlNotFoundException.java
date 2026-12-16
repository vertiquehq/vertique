// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.exception;

import dev.vertique.core.exception.NotFoundException;

/** The requested job is not a selected, registered cron job. */
public class CronControlNotFoundException extends NotFoundException {

    /** Creates the exception. The message carries no caller-supplied text. */
    public CronControlNotFoundException() {
        super("Cron control not found");
    }
}
