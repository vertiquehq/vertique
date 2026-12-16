// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.control;

import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import io.vertx.core.Future;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>Durable control state of managed cron jobs. Every writing operation serializes on the job's control row in one
 * short {@code READ COMMITTED} transaction owned by the implementation. Every operation takes a positive timeout that
 * covers connection acquisition and lock waits; after it, the implementation must not start further work for the
 * call, although a commit already sent may still take effect.
 *
 * <p>All operations must be called on a Vert.x context. A job without a control row fails the returned future: the
 * store never recreates a row outside {@link #provision}.
 */
public interface CronControlStore {

    /**
     * Tells whether this store writes through the same persistence boundary as the given worker: the same execution
     * store, schema placement and node identity.
     *
     * @param worker the repository the scheduler completes and recovers executions through
     * @param nodeId the scheduler's node identity
     * @return {@code true} if managed admissions and the worker's writes land in the same place
     */
    boolean isBoundTo(JobRepository worker, String nodeId);

    /**
     * Initializes the schedule row of every given registration as managed, in an idempotent upsert. A new row starts
     * active at revision 0, an unmanaged row is promoted at revision 0 with its then-current enabled flag, and a row
     * that is already managed keeps its enabled flag, revision and resume boundary.
     *
     * @param schedules      the definitions of the managed registrations
     * @param requireTrigger whether any of the jobs accepts manual runs, in which case the store also verifies that
     *                       it can record and read trigger references
     * @param timeout        time allowed for the call
     * @return a future that completes when every job has a managed row; failed if any could not be initialized
     */
    Future<Void> provision(Collection<CronJobSchedule> schedules, boolean requireTrigger, Duration timeout);

    /**
     * Reads a job's control state without locking it.
     *
     * @param jobId   the job id
     * @param timeout time allowed for the call
     * @return the state; a failed future if the job has no row
     */
    Future<CronControlState> find(String jobId, Duration timeout);

    /**
     * Sets the job's paused flag if the revision is current. Setting the flag it already has changes nothing.
     * Otherwise the revision advances by one and, when resuming, the resume boundary advances to the database's wall
     * time read after the row lock was acquired, never moving backwards. Retained admissions are not touched.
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
    Future<Optional<UUID>> admitTick(JobExecution execution, Duration timeout);

    /**
     * Resolves one manual request under the row lock. In order: a retained admission of the same job id, named
     * revision and request id is returned as a replay, however many admissions followed it; a revision that is not
     * current or cannot advance is stale; a paused job is refused as paused; a call without a candidate is refused.
     * Otherwise the candidate is inserted, its id retained for the request and the revision advanced once, in one
     * commit. No outcome other than {@link ManualOutcome.Admitted} leaves anything written.
     *
     * <p>A failed future carries no information about whether the admission committed. The caller must not dispatch
     * on it.
     *
     * @param jobId            the job id
     * @param execution        the candidate to insert, a run of {@code jobId} without a nominal tick, or
     *                         {@code null} if the caller can only accept a replay or a refusal
     * @param expectedRevision the revision the request names
     * @param requestId        the request id
     * @param timeout          time allowed for the call
     * @return the outcome
     */
    Future<ManualOutcome> admitManual(
            String jobId, @Nullable JobExecution execution, long expectedRevision, UUID requestId, Duration timeout);

    /** Outcome of {@link CronControlStore#change}. */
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

    /** Outcome of {@link CronControlStore#admitManual}. */
    sealed interface ManualOutcome {

        /**
         * The request was admitted by this call and its commit was confirmed.
         *
         * @param receipt    the stored receipt
         * @param admittedAt database time of the admission
         */
        record Admitted(CronControlState.Receipt receipt, Instant admittedAt) implements ManualOutcome {}

        /**
         * The identical request was admitted earlier.
         *
         * @param receipt the stored receipt
         */
        record Replayed(CronControlState.Receipt receipt) implements ManualOutcome {}

        /** The expected revision is not current or cannot advance. */
        record Stale() implements ManualOutcome {}

        /** The job is paused. */
        record Paused() implements ManualOutcome {}

        /** The job is active at the expected revision, but the caller supplied no candidate execution. */
        record Refused() implements ManualOutcome {}
    }
}
