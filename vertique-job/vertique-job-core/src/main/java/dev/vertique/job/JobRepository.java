// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import io.vertx.core.Future;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * SPI for persisting job execution state.
 *
 * <p>This interface is intentionally left without an implementation in this module — it serves
 * as a stable contract for {@code vertique-job-postgresql} and any custom
 * persistence adapters.
 *
 * <p>The cron module works without a {@code JobRepository}: executions are tracked in-memory
 * only. Bind an implementation in your Dagger component to enable persistent tracking,
 * heartbeat monitoring, and retry coordination. Cron schedules and tick election are persisted
 * through {@link CronRepository}.
 *
 * <p>Future-scheduled jobs use a single {@link JobState#ENQUEUED} state with a future
 * {@code scheduled_at} value. The {@link #claimNextJob(String, int)} implementation must
 * filter by {@code scheduled_at <= NOW()} so that jobs are only claimed when their scheduled
 * time has passed — no separate SCHEDULED state or transition method is needed.
 */
public interface JobRepository {

    /**
     * Persists a new job execution record.
     *
     * <p>An execution whose {@link JobExecution#idempotencyKey()} is not {@code null} is stored only if no
     * unfinished execution of the same handler and scope holds that key. When one does, nothing is stored and the
     * returned ID is the existing execution's. An execution is unfinished in every state except
     * {@link JobState#SUCCEEDED}, {@link JobState#CANCELLED} and {@link JobState#DEAD_LETTER}. An
     * implementation that cannot enforce the key must reject such an execution rather than store it.
     *
     * @param execution the execution to save
     * @return a future of the saved execution ID, or of the existing execution's ID when its idempotency key is
     *         held by an unfinished execution
     */
    Future<UUID> save(JobExecution execution);

    /**
     * Atomically transitions the execution state if the current state matches {@code fromState}.
     *
     * @param executionId the execution to update
     * @param fromState   the expected current state (optimistic concurrency guard)
     * @param toState     the target state
     * @return a succeeded future if the transition was applied, a failed future otherwise
     */
    Future<Void> updateState(UUID executionId, JobState fromState, JobState toState);

    /**
     * Claims the next available jobs from the given queue for processing.
     *
     * <p>Claiming atomically transitions matching executions from {@code ENQUEUED} to
     * {@code PROCESSING} so no two workers process the same execution. Coordinated claims must serialize
     * with removal of this worker's heartbeat marker. If removal wins, leave the batch enqueued
     * until membership is restored, even if a poller is still deployed during shutdown.
     *
     * @param queue     the queue name to poll
     * @param batchSize maximum number of executions to claim
     * @return a future of the claimed executions (may be empty)
     */
    Future<List<JobExecution>> claimNextJob(String queue, int batchSize);

    /**
     * Updates the heartbeat timestamp and progress snapshot for a running execution. Ignore a late
     * heartbeat for a cron execution that has left PROCESSING so its final snapshot survives.
     *
     * @param executionId the execution to heartbeat
     * @param progress    the latest progress snapshot
     * @return a succeeded future when the heartbeat is recorded
     */
    Future<Void> heartbeat(UUID executionId, ProgressSnapshot progress);

    /**
     * Finds executions in {@code PROCESSING} state whose heartbeat has not been updated
     * within the given timeout (candidate for re-enqueue or dead-lettering).
     *
     * @param heartbeatTimeout the maximum age of the last heartbeat before an execution is stale
     * @return a future of stale executions
     */
    Future<List<JobExecution>> findStale(Duration heartbeatTimeout);

    /**
     * Finds an execution by its unique ID.
     *
     * @param executionId the execution ID to look up
     * @return a future of the execution wrapped in {@link Optional}, or {@code Optional.empty()}
     *         if not found
     */
    Future<Optional<JobExecution>> findById(UUID executionId);

    /**
     * Appends log entries to the persistent log for the given execution.
     *
     * @param executionId the execution whose log to append to
     * @param entries     the entries to persist
     * @return a succeeded future when the entries have been saved
     */
    Future<Void> saveLogs(UUID executionId, List<LogEntry> entries);

    /**
     * Atomically completes an execution by transitioning to a terminal or non-terminal state and
     * recording the final error information and progress snapshot.
     *
     * <p>The underlying SQL accepts both {@code PROCESSING} and {@code ABANDONED} as the current
     * state, so a late handler reply can still overwrite a coordinator-injected {@code ABANDONED}
     * mark — see the class-level javadoc on {@link JobCoordinator} for the race-condition
     * explanation.
     *
     * @param executionId  the execution to complete
     * @param newState     the target state ({@code SUCCEEDED}, {@code FAILED}, {@code DEAD_LETTER},
     *                     {@code CANCELLED}, or {@code ABANDONED})
     * @param errorMessage the error message, or {@code null} on success
     * @param errorType    the exception class name, or {@code null} on success
     * @param progress     the final progress snapshot
     * @return the persisted {@link JobExecution}, or {@link Optional#empty()} when no row transitioned
     *         — i.e. the requested {@code (current state → newState)} pair is not a valid transition
     *         (the execution is already terminal, or the transition is disallowed by the state model)
     */
    Future<Optional<JobExecution>> completeExecution(
            UUID executionId, JobState newState, String errorMessage, String errorType, ProgressSnapshot progress);

    /**
     * Schedules a retry by transitioning the execution back to {@code ENQUEUED} with a new
     * scheduled time and incremented attempt counter. Clears {@code lockedBy} and
     * {@code startedAt}.
     *
     * @param executionId     the execution to retry
     * @param nextScheduledAt when the retry should become eligible for claiming
     * @param newAttempt      the new attempt number (incremented from previous)
     * @return a succeeded future when the retry is scheduled
     */
    Future<Void> scheduleRetry(UUID executionId, Instant nextScheduledAt, int newAttempt);

    /**
     * Atomically records a retryable handler failure and re-enqueues the execution in a single
     * durable operation. Within one transaction it transitions the row to {@code FAILED} (recording
     * the error and progress) and then back to {@code ENQUEUED} with the new scheduled time and
     * incremented attempt — so a retryable execution is never left stranded in an intermediate
     * {@code FAILED} state if the process crashes between the two writes (either both apply or
     * neither does).
     *
     * <p>The returned {@link Optional} carries the persisted <strong>{@code FAILED}</strong> snapshot
     * (for audit/notification of the failed attempt), even though the committed row is
     * {@code ENQUEUED}. It is {@link Optional#empty()} when no row transitioned (the execution was
     * already terminal — an idempotent no-op).
     *
     * @param executionId     the execution that failed and should be retried
     * @param errorMessage    the failure message, or {@code null}
     * @param errorType       the exception class name, or {@code null}
     * @param progress        the final progress snapshot for the failed attempt
     * @param nextScheduledAt when the retry should become eligible for claiming
     * @param nextAttempt     the new attempt number (incremented from previous)
     * @return the persisted {@code FAILED} snapshot, or {@link Optional#empty()} on a no-op
     */
    Future<Optional<JobExecution>> failAndScheduleRetry(
            UUID executionId,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress,
            Instant nextScheduledAt,
            int nextAttempt);

    /**
     * Atomically records an interrupted execution (timeout or dead-node recovery) and re-enqueues it
     * for retry in a single durable operation — the {@code ABANDONED} counterpart of
     * {@link #failAndScheduleRetry}. Within one transaction it transitions the row to
     * {@code ABANDONED} (recording the error and progress) and then back to {@code ENQUEUED} with the
     * new scheduled time and incremented attempt, so an interrupted execution is never left stranded in
     * {@code ABANDONED} if the process crashes between the two writes (either both apply or neither).
     *
     * <p>The returned {@link Optional} carries the persisted <strong>{@code ABANDONED}</strong> snapshot
     * (for audit/notification of the interrupted attempt), even though the committed row is
     * {@code ENQUEUED}. It is {@link Optional#empty()} when no row transitioned (already terminal).
     *
     * @param executionId     the interrupted execution to retry
     * @param errorMessage    the interruption message, or {@code null}
     * @param errorType       the interruption type, or {@code null}
     * @param progress        the final progress snapshot for the interrupted attempt
     * @param nextScheduledAt when the retry should become eligible for claiming
     * @param nextAttempt     the new attempt number (incremented from previous)
     * @return the persisted {@code ABANDONED} snapshot, or {@link Optional#empty()} on a no-op
     */
    Future<Optional<JobExecution>> abandonAndScheduleRetry(
            UUID executionId,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress,
            Instant nextScheduledAt,
            int nextAttempt);

    /**
     * Completes an execution on behalf of dead-node recovery, only while the claim recovery read is still
     * the current one. It is {@link #completeExecution} with more predicates: the row must still be
     * {@code PROCESSING}, claimed by {@code lockedBy}, at attempt {@code claimedAttempt}. An execution that
     * another node has claimed again since recovery read it, or that the same node has re-enqueued and
     * claimed again (a new attempt), matches no row, and recovery leaves it alone.
     *
     * <p>An implementation must apply all three predicates in one atomic write. There is no default: a
     * repository that cannot test the claim cannot take part in dead-node recovery, and a decorator must
     * forward this call to its delegate unchanged.
     *
     * @param executionId    the execution to complete
     * @param lockedBy       the node identity recorded as the claim owner when recovery read the execution
     * @param claimedAttempt the attempt number recorded when recovery read the execution
     * @param newState       the target state
     * @param errorMessage   the error message, or {@code null}
     * @param errorType      the exception class name, or {@code null}
     * @param progress       the final progress snapshot
     * @return the persisted {@link JobExecution}, or {@link Optional#empty()} when no row transitioned
     *         because the execution is no longer {@code PROCESSING} under {@code lockedBy} at
     *         {@code claimedAttempt}
     */
    Future<Optional<JobExecution>> completeClaimedExecution(
            UUID executionId,
            String lockedBy,
            int claimedAttempt,
            JobState newState,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress);

    /**
     * Records an interrupted execution and re-enqueues it on behalf of dead-node recovery, only while the
     * claim recovery read is still the current one. It is {@link #abandonAndScheduleRetry} with more
     * predicates on both writes: the row must still be {@code PROCESSING}, claimed by {@code lockedBy}, at
     * attempt {@code claimedAttempt}. An execution that another node has claimed again since recovery read
     * it, or that the same node has re-enqueued and claimed again (a new attempt), matches no row, and
     * recovery leaves it alone.
     *
     * <p>An implementation must apply all three predicates to both writes. There is no default: a
     * repository that cannot test the claim cannot take part in dead-node recovery, and a decorator must
     * forward this call to its delegate unchanged.
     *
     * @param executionId     the interrupted execution to retry
     * @param lockedBy        the node identity recorded as the claim owner when recovery read the execution
     * @param claimedAttempt  the attempt number recorded when recovery read the execution
     * @param errorMessage    the interruption message, or {@code null}
     * @param errorType       the interruption type, or {@code null}
     * @param progress        the final progress snapshot for the interrupted attempt
     * @param nextScheduledAt when the retry should become eligible for claiming
     * @param nextAttempt     the new attempt number (incremented from previous)
     * @return the persisted {@code ABANDONED} snapshot, or {@link Optional#empty()} when no row transitioned
     *         because the execution is no longer {@code PROCESSING} under {@code lockedBy} at
     *         {@code claimedAttempt}
     */
    Future<Optional<JobExecution>> abandonClaimedAndScheduleRetry(
            UUID executionId,
            String lockedBy,
            int claimedAttempt,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress,
            Instant nextScheduledAt,
            int nextAttempt);

    // --- Node heartbeat ---

    /**
     * Registers or updates this server's heartbeat timestamp in {@code job_server_heartbeats}.
     *
     * <p>Uses an UPSERT so that the first call inserts a new row and subsequent periodic calls
     * refresh the {@code last_heartbeat} column. The {@link dev.vertique.job.JobCoordinator} calls
     * this on a fixed interval (default every 10 s) so that other nodes can detect a crash when
     * the heartbeat goes stale.
     *
     * @param serverId the unique identifier for this application instance
     * @return a succeeded future when the heartbeat has been recorded
     */
    Future<Void> serverHeartbeat(String serverId);

    /**
     * Registers or updates this server's heartbeat timestamp together with the timeout after which
     * the server is to be considered dead. This is the write {@link dev.vertique.job.JobCoordinator}
     * uses.
     *
     * <p>An implementation must store {@code heartbeatTimeout} with the heartbeat, in the same atomic
     * write. That writer-supplied duration decides when this server has expired, whatever timeout
     * another node is configured with: in peer scans ({@link #findDeadServers}), in the recheck under
     * the row lock ({@link #recoverCronOwners}) and in dead-server cleanup
     * ({@link #removeServerIfIdle}). The timeout those methods receive applies only to legacy rows
     * that carry no stored duration.
     *
     * <p>There is no default: a decorator must forward this call to its delegate.
     *
     * @param serverId         the unique identifier for this application instance
     * @param heartbeatTimeout the age after which this server's heartbeat has expired; positive
     * @return a succeeded future when the heartbeat and its timeout have been recorded
     */
    Future<Void> serverHeartbeat(String serverId, Duration heartbeatTimeout);

    /**
     * Writes the same heartbeat as {@link #serverHeartbeat(String, Duration)}, then releases cron job
     * ownership this server no longer needs and reports the ownership it still holds.
     * {@link dev.vertique.job.JobCoordinator} uses this instead of the two-argument write while it
     * tracks cron job ownership of its node.
     *
     * <p>An implementation must do the following, in order:
     * <ol>
     *   <li>Commit the heartbeat and its timeout. A failure here fails the returned future, and no
     *       cleanup is attempted.
     *   <li>Attempt to release each ownership named in {@code finished}, only where this server, the
     *       job ID and the execution ID (the ownership token) all match. Ownership held by another
     *       server, for another job or under another token is left alone.
     *   <li>Return the tokens of all cron job ownership this server holds after that attempt, read as
     *       one snapshot.
     * </ol>
     *
     * <p>A failure after the heartbeat has committed does not fail the future: it succeeds with
     * {@link Optional#empty()}, from which the caller draws no conclusion about any token. A present
     * but empty set is a known answer: this server holds no cron job ownership. The caller bounds the
     * wait for the whole call and counts a late answer as a failed heartbeat.
     *
     * <p>There is no default: a decorator must forward this call to its delegate.
     *
     * @param serverId         the unique identifier for this application instance
     * @param heartbeatTimeout the age after which this server's heartbeat has expired; positive
     * @param finished         ownership to release, as execution ID (the ownership token) to job ID;
     *                         may be empty
     * @return the tokens of the ownership this server still holds, or {@link Optional#empty()} when
     *         the heartbeat was recorded but the remaining ownership is unknown; failed when the
     *         heartbeat was not recorded
     */
    Future<Optional<Set<UUID>>> serverHeartbeat(String serverId, Duration heartbeatTimeout, Map<UUID, String> finished);

    /**
     * Finds server IDs whose {@code last_heartbeat} is older than the timeout their own heartbeat
     * recorded.
     *
     * <p>Used by the {@link dev.vertique.job.JobCoordinator} during periodic dead-node scans.
     * A server is considered dead when no heartbeat update has arrived within the timeout it wrote
     * through {@link #serverHeartbeat(String, Duration)}.
     *
     * @param heartbeatTimeout the maximum age before a legacy heartbeat row, one with no stored
     *                         timeout, is considered stale
     * @return a future of server IDs for nodes that are presumed dead
     */
    Future<List<String>> findDeadServers(Duration heartbeatTimeout);

    /**
     * Reclaims the cron job ownership held by a server whose heartbeat has expired.
     *
     * <p>The {@link dev.vertique.job.JobCoordinator} calls this after taking a snapshot of the server's claims
     * or after that snapshot failed. An implementation must do all of the following in one transaction: lock the server's heartbeat
     * row, recheck that the scanner remains qualified and that the heartbeat is older, by the database
     * clock, than the timeout stored with it (or than {@code heartbeatTimeout} for a legacy row with no
     * stored timeout),
     * remove every owner held by the server whether or not its execution history still exists, and mark
     * each matching {@link JobType#CRON} execution that is still {@link JobState#PROCESSING} as
     * {@link JobState#ABANDONED}. The heartbeat row is left in place.
     *
     * <p>There is no default: a decorator must forward this call to its delegate.
     *
     * @param serverId         the identity of the server presumed dead
     * @param heartbeatTimeout the age a legacy heartbeat row with no stored timeout must exceed for the
     *                         server to be recovered
     * @param qualified pass the effective peer timeout to this nonblocking predicate under the lock before reclaiming
     * @return {@link Optional#empty()} when no longer qualified or the marker is missing or fresh, in which case nothing
     *         was changed; otherwise the executions this call marked {@code ABANDONED}, which may be none
     */
    Future<Optional<List<JobExecution>>> recoverCronOwners(
            String serverId, Duration heartbeatTimeout, Predicate<Duration> qualified);

    /**
     * Removes a dead server's heartbeat row if the server is still expired and idle.
     *
     * <p>The {@link dev.vertique.job.JobCoordinator} calls this after every recovery step for the server
     * has succeeded. An implementation must atomically recheck that the heartbeat is older than the
     * timeout stored with it (or than {@code heartbeatTimeout} for a legacy row with no stored timeout)
     * and that the server holds no cron job ownership and no
     * {@link JobState#PROCESSING} execution. When any of these does not hold, the row is kept.
     *
     * <p>There is no default: a decorator must forward this call to its delegate.
     *
     * @param serverId         the identifier of the server whose heartbeat row should be removed
     * @param heartbeatTimeout the age a legacy heartbeat row with no stored timeout must exceed for the
     *                         row to be removed
     * @return a succeeded future when the row has been deleted, did not exist, or was kept
     */
    Future<Void> removeServerIfIdle(String serverId, Duration heartbeatTimeout);

    /**
     * Removes a server's heartbeat row on that server's own clean shutdown, regardless of the
     * heartbeat's age.
     *
     * <p>The row is kept while the server still holds cron job ownership or a
     * {@link JobState#PROCESSING} execution, because dead-node recovery finds the server through it.
     * Recovery of another server uses {@link #removeServerIfIdle} instead.
     *
     * @param serverId the identifier of the server whose heartbeat row should be removed
     * @return a succeeded future when the row has been deleted, did not exist, or was kept
     */
    Future<Void> removeServer(String serverId);

    /**
     * Finds all {@link JobExecution} records that are in {@link JobState#PROCESSING} state and
     * were claimed by the given server.
     *
     * <p>Used during dead-node recovery: after a crash is detected, the coordinator fetches every
     * orphaned execution owned by the dead server and transitions it to
     * {@link JobState#ABANDONED} so it can be retried or dead-lettered.
     *
     * @param serverId the node identity recorded in the {@code locked_by} column
     * @return a future of executions currently held by the given server
     */
    Future<List<JobExecution>> findByLockedBy(String serverId);
}
