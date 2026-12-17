// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.admin;

import dev.vertique.job.cron.exception.CronControlConflictException;
import dev.vertique.job.cron.exception.CronControlNotFoundException;
import dev.vertique.job.cron.exception.CronControlUnavailableException;
import io.vertx.core.Future;
import java.util.UUID;

/**
 * Controls the registered cron jobs an application selected with {@link ManagedCronJob}.
 *
 * <p>Every method takes the exact job id and reports failures through the returned future:
 *
 * <ul>
 *   <li>{@link dev.vertique.core.exception.ValidationException} for a missing or malformed argument;
 *   <li>{@link CronControlNotFoundException} for a job that is not a selected registration;
 *   <li>{@link CronControlConflictException} for a refused command, with its
 *       {@linkplain CronControlConflictException#reason() reason};
 *   <li>{@link CronControlUnavailableException} when the scheduler is not running, the cron repository cannot be
 *       used, the job's target cannot be resolved, or a commit could not be confirmed.
 * </ul>
 *
 * <p>The API performs no authorization. A caller that exposes it to users authorizes each call itself. No caller
 * context (identity, request scope, context values) reaches a triggered execution: commands run on the scheduler's
 * own context.
 */
public interface CronAdministration {

    /**
     * Reads the current control state of a managed job.
     *
     * @param jobId the exact job id
     * @return the control state
     */
    Future<CronControl> get(String jobId);

    /**
     * Stops new admissions of the job on every node. Work admitted before the pause committed may still start.
     *
     * <p>The revision is compared first. A job that is already paused at {@code expectedRevision} is returned
     * unchanged; otherwise the revision advances by one, so a successful result carries {@code expectedRevision}
     * exactly when nothing changed. A stale revision conflicts. After an unavailable outcome, reconcile with
     * {@link #get}.
     *
     * @param jobId            the exact job id
     * @param expectedRevision the revision the caller observed; not negative
     * @return the resulting control state
     */
    Future<CronControl> pause(String jobId, long expectedRevision);

    /**
     * Allows admissions of the job again and raises the resume boundary to the database time of the change, so no
     * tick at or before that time runs, live or through misfire recovery.
     *
     * <p>The revision is compared first. A job that is already active at {@code expectedRevision} is returned
     * unchanged; otherwise the revision advances by one, so a successful result carries {@code expectedRevision}
     * exactly when nothing changed. A stale revision conflicts.
     *
     * @param jobId            the exact job id
     * @param expectedRevision the revision the caller observed; not negative
     * @return the resulting control state
     */
    Future<CronControl> resume(String jobId, long expectedRevision);

    /**
     * Admits and dispatches one tracked manual execution of the job.
     *
     * <p>Every call is a new request: a repeated call can admit another run. A successful result acknowledges a durable
     * admission; it does not certify delivery to the handler. After an unavailable outcome the admission may have
     * committed without being dispatched, so establish what happened before calling again. Manual runs do not change
     * the control revision.
     *
     * @param jobId the exact job id
     * @return the id of the admitted execution; the execution row may since have been purged
     */
    Future<UUID> trigger(String jobId);
}
