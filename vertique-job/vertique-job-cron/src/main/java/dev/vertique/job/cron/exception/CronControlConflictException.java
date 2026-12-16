// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.exception;

import dev.vertique.core.exception.ConflictException;
import java.util.Objects;

/** A cron administration command was refused. The message carries no revision, receipt or caller-supplied text. */
public class CronControlConflictException extends ConflictException {

    /** Why the command was refused. */
    public enum Reason {
        /** The expected revision is not current, can no longer advance, or the request was superseded. */
        STALE,
        /** The job is paused, so no new manual run is admitted. */
        PAUSED,
        /** The application did not allow manual runs of the job. */
        DISABLED,
        /** The job is in flight on this node or no concurrency slot is free right now. */
        BUSY
    }

    private final Reason reason;

    /**
     * Creates the exception.
     *
     * @param reason why the command was refused
     */
    public CronControlConflictException(Reason reason) {
        super("Cron control conflict: " + Objects.requireNonNull(reason, "reason must not be null"));
        this.reason = reason;
    }

    /**
     * Returns why the command was refused.
     *
     * @return the refusal reason
     */
    public Reason reason() {
        return reason;
    }
}
