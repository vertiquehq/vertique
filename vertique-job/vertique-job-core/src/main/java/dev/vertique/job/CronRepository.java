// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import dev.vertique.job.control.CronControlState;
import io.vertx.core.Future;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * SPI for persisting cron job schedules, electing their ticks and controlling managed cron jobs.
 *
 * <p>Implementations must store executions in the same place as the {@link JobRepository} the scheduler completes and
 * recovers them through. A successful election or admission must persist and return the supplied
 * {@link JobExecution#id()}. Dispatch and completion use that same execution ID.
 *
 * <p>The managed control operations ({@link #provision}, {@link #findControl}, {@link #change},
 * {@link #admitManagedTick} and {@link #admitManual}) read or write the job's control state, which lives on its
 * schedule row. Each write serializes on the schedule row in one short {@code READ COMMITTED} transaction
 * owned by the implementation. These operations, and {@link #findSchedule(String, Duration)}, take a positive timeout
 * that covers connection acquisition and lock waits; after it, the implementation must not start further work for the
 * call, although a commit already sent may still take effect. They must be called on a Vert.x context. A job without a
 * control row fails a managed operation other than {@link #provision}: the repository never recreates a row outside
 * {@link #provision}.
 */
public interface CronRepository {

    /**
     * Inserts or updates a cron job schedule definition in the {@code job_schedules} table for
     * dashboard visibility.
     *
     * <p>This is an UPSERT: if a row for {@code schedule.jobId()} already exists, it is updated
     * with the latest definition. For managed jobs the store preserves the operator's enabled
     * flag, revision and resume boundary, including when a registration save finishes late.
     *
     * @param schedule the schedule definition to persist
     * @return a succeeded future when the upsert is applied
     */
    Future<Void> saveSchedule(CronJobSchedule schedule);

    /**
     * Updates the {@code last_fired_at} and {@code next_fire_at} timestamps for the given
     * schedule entry. Only scheduled fires advance the schedule clock. Manual runs leave both times unchanged.
     *
     * @param jobId       the job identifier whose schedule to update
     * @param lastFiredAt the nominal tick time, retained only when later than the previous value
     * @param nextFireAt  the computed next fire time
     * @return a succeeded future when the update is applied
     */
    Future<Void> updateScheduleFireTimes(String jobId, Instant lastFiredAt, Instant nextFireAt);

    /**
     * Loads a cron job schedule by job ID, together with its control state when the job is managed, in one read.
     *
     * @param jobId the job identifier to look up
     * @return a future of the schedule wrapped in {@link Optional}, or {@code Optional.empty()}
     *         if no schedule row has been persisted for this job yet
     */
    Future<Optional<Schedule>> findSchedule(String jobId);

    /**
     * Loads a cron job schedule as {@link #findSchedule(String)} does, within the given time. Used by the recovery of
     * managed jobs.
     *
     * @param jobId   the job identifier to look up
     * @param timeout time allowed for the call
     * @return a future of the schedule wrapped in {@link Optional}, or {@code Optional.empty()}
     *         if no schedule row has been persisted for this job yet
     */
    Future<Optional<Schedule>> findSchedule(String jobId, Duration timeout);

    /**
     * Attempts to insert a {@link JobExecution} row for one nominal tick, returning the supplied ID on success or
     * {@link Optional#empty()} when a conflict prevents the insert (e.g., the {@code ON CONFLICT DO NOTHING} clause
     * matched an existing row).
     *
     * <p>This is the entry point for {@code SINGLE_INSTANCE} leader election: all nodes race to insert a row for the
     * same {@code (job_id, scheduled_at)}; only one wins and proceeds with dispatch. It does not consult control
     * state; a managed job's ticks go through {@link #admitManagedTick}.
     *
     * @param execution the execution to insert
     * @return a future of {@link Optional} containing the ID of the inserted row, or
     *         {@link Optional#empty()} if the insert was suppressed by a conflict
     */
    Future<Optional<UUID>> electTick(JobExecution execution);

    /**
     * Initializes the schedule row of every given registration as managed, in an idempotent upsert. A new row starts
     * active at revision 0, an unmanaged row is promoted at revision 0 with its then-current enabled flag, and a row
     * that is already managed keeps its enabled flag, revision and resume boundary.
     *
     * @param schedules the definitions of the managed registrations
     * @param timeout   time allowed for the call
     * @return a future that completes when every job has a managed row; failed if any could not be initialized
     */
    Future<Void> provision(Collection<CronJobSchedule> schedules, Duration timeout);

    /**
     * Reads a job's control state without locking it.
     *
     * @param jobId   the job id
     * @param timeout time allowed for the call
     * @return the state; a failed future if the job has no row
     */
    Future<CronControlState> findControl(String jobId, Duration timeout);

    /**
     * Sets the job's paused flag if the revision is current. Setting the flag it already has changes nothing.
     * Otherwise the revision advances by one and, when resuming, the resume boundary advances to the database's wall
     * time read after the row lock was acquired, never moving backwards.
     *
     * @param jobId            the job id
     * @param expectedRevision the revision the caller observed
     * @param paused           the desired flag
     * @param timeout          time allowed for the call
     * @return the outcome
     */
    Future<ChangeOutcome> change(String jobId, long expectedRevision, boolean paused, Duration timeout);

    /**
     * Elects one nominal tick under the row lock: refused while the job is paused or when the tick is at or before
     * the resume boundary, otherwise the ordinary nominal conflict insert, in the same transaction. The revision does
     * not change.
     *
     * @param execution the execution to insert; its {@code scheduledAt} is the nominal tick and is not {@code null}
     * @param timeout   time allowed for the call
     * @return the inserted execution id, or empty when the tick was refused or another node won it
     */
    Future<Optional<UUID>> admitManagedTick(JobExecution execution, Duration timeout);

    /**
     * Admits one manual run under the row lock of the candidate's job: refused while the job is paused, otherwise the
     * candidate is inserted in the same transaction. The revision does not change. Every call is a new admission.
     * No outcome other than {@link ManualOutcome.Admitted} leaves anything written.
     *
     * <p>A failed future carries no information about whether the admission committed. The caller must not dispatch
     * on it.
     *
     * @param execution the candidate to insert, a run without a nominal tick
     * @param timeout   time allowed for the call
     * @return the outcome
     */
    Future<ManualOutcome> admitManual(JobExecution execution, Duration timeout);

    /**
     * A stored schedule row.
     *
     * @param schedule the schedule definition and fire times
     * @param control  the control state read with it, or empty when the job is not managed
     */
    record Schedule(CronJobSchedule schedule, Optional<CronControlState> control) {}

    /** Outcome of {@link CronRepository#change}. */
    sealed interface ChangeOutcome {

        /**
         * The command was accepted.
         *
         * @param state   the state after the command
         * @param changed {@code false} if the job already had the desired flag
         */
        record Applied(CronControlState state, boolean changed) implements ChangeOutcome {}

        /** The expected revision is not current or cannot advance. */
        record Stale() implements ChangeOutcome {}
    }

    /** Outcome of {@link CronRepository#admitManual}. */
    sealed interface ManualOutcome {

        /**
         * The run was admitted and its commit was confirmed.
         *
         * @param executionId id of the admitted execution
         * @param admittedAt  database time of the admission
         */
        record Admitted(UUID executionId, Instant admittedAt) implements ManualOutcome {}

        /** The job is paused. */
        record Paused() implements ManualOutcome {}
    }
}
