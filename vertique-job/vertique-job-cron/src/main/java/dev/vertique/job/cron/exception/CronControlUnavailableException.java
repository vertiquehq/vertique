// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.exception;

import dev.vertique.core.exception.UnavailableException;

/**
 * Cron administration cannot answer right now: the scheduler is not running, the cron repository failed or timed out,
 * the job's target cannot be resolved, or a commit could not be confirmed. A command that fails this way may or may
 * not have committed.
 */
public class CronControlUnavailableException extends UnavailableException {

    /** Creates the exception. The message carries no detail of the underlying failure. */
    public CronControlUnavailableException() {
        super("Cron control unavailable");
    }
}
