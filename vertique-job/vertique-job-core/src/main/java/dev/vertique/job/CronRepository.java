// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import io.vertx.core.Future;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * SPI for persisting cron job schedules, electing their ticks and controlling managed cron jobs.
 *
 * <p>Implementations must store executions in the same place as the {@link JobRepository} the scheduler completes and
 * recovers them through. A successful election or admission persists the execution under the supplied
 * {@link JobExecution#id()}. Dispatch and completion use that same execution ID.
 *
 * <p>Every election and admission here is for a {@code SINGLE_INSTANCE} run, and takes the job's cluster-wide
 * ownership in the transaction that inserts the execution. A job has at most one owner, identified by the execution
 * id as its token and by {@link JobExecution#lockedBy()} as the worker, which must not be {@code null}. An owner is
 * <em>reserved</em> for 60 seconds of database time, or <em>running</em> without any expiry:
 *
 * <ul>
 *   <li>A reservation is granted only when the job has no owner or its owner is an expired reservation.
 *   <li>Only a confirmed {@link #activate} moves the unexpired reservation to running, and only then may the handler
 *       be entered or its message sent.
 *   <li>{@link #release} removes the owner with the given token, once its work has actually ended or was never
 *       started. {@link #revoke} removes it only while it is still a reservation.
 *   <li>A running owner is never removed by time alone, by the execution's state or by deleting the execution. If its
 *       worker's heartbeat expires, {@link JobRepository#recoverCronOwners} removes it whether it is reserved or
 *       running; a worker that is silent but alive may then still be executing the job.
 * </ul>
 *
 * <p>Use a fresh execution id for every attempt, including retries. Never reuse a token, even after history
 * is purged. One local guard must exclusively arbitrate activation, entry and cleanup for that token across
 * all deliveries and policy attempts.
 *
 * <p>Ownership operations, {@link #electTick} and the managed operations below must be called on a Vert.x context.
 * Answers can arrive on another context. The scheduler waits up to two seconds for an ordinary election,
 * activation or release attempt. A store operation can outlive that wait. Keep each release future pending
 * until its store request settles so the scheduler can count unanswered attempts. Revocation is best effort.
 * A failed future carries no information about whether the change committed.
 *
 * <p>The managed control operations ({@link #provision}, {@link #change}, {@link #admitManagedTick} and
 * {@link #admitManual}) read or write the job's control state, which lives on its schedule row. Each write serializes
 * on the schedule row in one short {@code READ COMMITTED} transaction owned by the implementation. These
 * operations, and {@link #findSchedule(String, Duration)}, take a positive timeout that covers connection acquisition
 * and lock waits; after it, the implementation must not start further work for the call, although a commit already sent
 * may still take effect. They must be called on a Vert.x context. Only {@link #provision} can make a schedule
 * managed. Changes and managed admissions fail if the schedule is missing or unmanaged.
 */
public interface CronRepository {

    /**
     * Inserts or updates a cron job schedule definition in the {@code job_schedules} table for
     * dashboard visibility.
     *
     * <p>This is an UPSERT: if a row for {@code schedule.jobId()} already exists, it is updated
     * with the latest definition. For managed jobs the store preserves the operator's enabled
     * flag, revision and resume boundary, including when a registration save finishes late. The
     * {@code revision} and {@code resumedAt} of the given schedule are ignored.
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
     * @param nextFireAt  the computed next fire time. When {@code lastFiredAt} is older than the recorded value,
     *                    because an older nominal tick completed late, the later of this value and the stored next
     *                    fire time is kept, so a late completion cannot move the next fire time backwards
     * @return a succeeded future when the update is applied
     */
    Future<Void> updateScheduleFireTimes(String jobId, Instant lastFiredAt, Instant nextFireAt);

    /**
     * Loads a cron job schedule by job ID, including its control state when the job is managed, in one read.
     *
     * @param jobId the job identifier to look up
     * @return a future of the schedule wrapped in {@link Optional}, or {@code Optional.empty()}
     *         if no schedule row has been persisted for this job yet
     */
    Future<Optional<CronJobSchedule>> findSchedule(String jobId);

    /**
     * Loads a cron job schedule as {@link #findSchedule(String)} does, within the given time. Live status and
     * managed recovery require a present schedule whose {@link CronJobSchedule#managed()} returns true.
     *
     * @param jobId   the job identifier to look up
     * @param timeout time allowed for the call
     * @return a future of the schedule wrapped in {@link Optional}, or {@code Optional.empty()}
     *         if no schedule row has been persisted for this job yet
     */
    Future<Optional<CronJobSchedule>> findSchedule(String jobId, Duration timeout);

    /**
     * Elects one nominal tick: inserts its {@link JobExecution} row and reserves the job for it, in one short
     * transaction.
     *
     * <p>This is the entry point for {@code SINGLE_INSTANCE} leader election: all nodes race to insert a row for the
     * same {@code (job_id, scheduled_at)}, and the node that inserted it must then obtain the job's ownership. It does
     * not consult control state; a managed job's ticks go through {@link #admitManagedTick}. Only
     * {@link TickOutcome#ELECTED} leaves anything written. {@link TickOutcome#NOT_READY} means the heartbeat is
     * missing, expired or has no published timeout, or a transient connection failure or timeout prevented
     * admission work from starting. No execution can commit in these cases.
     *
     * @param execution the execution to insert
     * @return a future of {@link TickOutcome#ELECTED}, {@link TickOutcome#LOST}, {@link TickOutcome#BUSY} or
     *         {@link TickOutcome#NOT_READY}
     */
    Future<TickOutcome> electTick(JobExecution execution);

    /**
     * Moves the job's owner from reserved to running, in one atomic step, if it is the given execution's reservation
     * and has not expired. Expiry is judged on the database clock after any wait for the owner row.
     *
     * <p>Only {@code true} authorizes entering the handler or sending to it. After a failed future the owner may
     * already be running. Only the exclusive guard may {@link #release} it after atomically closing entry
     * and establishing that no work started or was sent. A failed duplicate alone proves nothing.
     *
     * @param jobId       the job id
     * @param executionId the reservation's token
     * @return {@code true} when this call made the owner running; {@code false} when the reservation has expired, was
     *         replaced or removed, or was already activated
     */
    Future<Boolean> activate(String jobId, UUID executionId);

    /**
     * Removes the job's owner if its token is the given execution id, whether it is reserved or running. A missing or
     * different owner is left unchanged, so the call can be repeated and a late call cannot clear a successor.
     *
     * <p>Call it only when the execution's work has actually ended or is known never to have started. A timeout, a
     * lost reply or a stopped scheduler does not establish either.
     *
     * @param jobId       the job id
     * @param executionId the owner's token
     * @return a future that completes when no owner with that token remains
     */
    Future<Void> release(String jobId, UUID executionId);

    /**
     * Removes the job's owner only if its token is the given execution id and it is still a reservation, expired or
     * not. A running owner and a different owner are left unchanged.
     *
     * @param jobId       the job id
     * @param executionId the reservation's token
     * @return a future that completes when no reservation with that token remains
     */
    Future<Void> revoke(String jobId, UUID executionId);

    /**
     * Lists the tokens of all owners currently held by the given worker, reserved or running.
     *
     * <p>A worker compares the result with its local work to detect ownership it has lost to dead-node recovery.
     *
     * @param nodeId the worker identity recorded as {@link JobExecution#lockedBy()}
     * @return a future of the execution ids that own a job for that worker, possibly empty
     */
    Future<Set<UUID>> ownedExecutions(String nodeId);

    /**
     * Initializes the schedule row of every given registration as managed, in an idempotent upsert. A new row starts
     * active at revision 0, an unmanaged row is promoted at revision 0 with its then-current enabled flag, and a row
     * that is already managed keeps its enabled flag, revision and resume boundary. The {@code revision} and
     * {@code resumedAt} of the given schedules are ignored.
     *
     * @param schedules the definitions of the managed registrations
     * @param timeout   time allowed for the call
     * @return a future that completes when every job has a managed row; failed if any could not be initialized
     */
    Future<Void> provision(Collection<CronJobSchedule> schedules, Duration timeout);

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
     * Elects one nominal tick under the row lock: {@link TickOutcome#REFUSED} while the job is paused or when the tick
     * is at or before the resume boundary, otherwise the same membership check, insert and reservation as
     * {@link #electTick}, in the same transaction. The revision does not change. Only {@link TickOutcome#ELECTED} leaves
     * anything written.
     *
     * @param execution the execution to insert; its {@code scheduledAt} is the nominal tick and is not {@code null}
     * @param timeout   time allowed for the call
     * @return the outcome
     */
    Future<TickOutcome> admitManagedTick(JobExecution execution, Duration timeout);

    /**
     * Admits one manual run under the row lock of the candidate's job: refused while the job is paused, while
     * another execution owns it or when the worker's heartbeat is missing, expired or has no published timeout.
     * Otherwise the candidate is inserted and reserves the job in the same transaction. The
     * revision does not change. Every call is a new admission.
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

    /** Outcome of {@link CronRepository#electTick} and {@link CronRepository#admitManagedTick}. */
    enum TickOutcome {
        /** The execution was inserted and holds the job's reservation. */
        ELECTED,
        /** An execution for this nominal tick already exists. */
        LOST,
        /** The tick was free, but another execution owns the job. */
        BUSY,
        /** The managed job is paused, or the tick is at or before its resume boundary. */
        REFUSED,
        /**
         * The heartbeat is missing, expired or has no published timeout, or the connection failed
         * before admission work began. Any tentative insert must roll back. An uncertain commit must fail
         * the future instead.
         */
        NOT_READY
    }

    /** Outcome of {@link CronRepository#change}. */
    sealed interface ChangeOutcome {

        /**
         * The command was accepted, whether it changed the paused flag or the job already had it. The revision
         * advances only on a change.
         *
         * @param schedule the stored schedule after the command
         */
        record Applied(CronJobSchedule schedule) implements ChangeOutcome {}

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

        /** Another execution owns the job. */
        record Busy() implements ManualOutcome {}

        /**
         * The heartbeat is missing, expired or lacks a published timeout. Any tentative insert must roll back.
         */
        record NotReady() implements ManualOutcome {}
    }
}
