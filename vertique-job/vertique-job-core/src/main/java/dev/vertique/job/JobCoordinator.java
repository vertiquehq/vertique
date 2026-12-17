// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import dev.vertique.core.exception.ConfigurationException;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Coordinates job lifecycle across nodes: node heartbeat emission, dead-node detection, orphaned
 * execution recovery, and cooperative cancellation.
 *
 * <h2>Design</h2>
 * <p>Three detection layers are combined:
 * <ol>
 *   <li><b>Node heartbeat</b> — this node writes to {@code job_server_heartbeats} every
 *       {@link JobCoordinatorConfig#nodeHeartbeatIntervalMs()} milliseconds. The first write
 *       is issued immediately in {@link #start()} and carries this node's heartbeat timeout, which is
 *       the timeout other nodes judge this node by. At most one heartbeat write is awaited; a write not
 *       answered within two heartbeat intervals of its send, on a monotonic clock, counts as failed
 *       even if a success is delivered later. A timed-out write is not cancelled: further heartbeats
 *       are written while it is outstanding, up to a small fixed number of unanswered writes.
 *   <li><b>Dead-node scan</b> — every {@link JobCoordinatorConfig#scanIntervalMs()} milliseconds
 *       the coordinator queries for other servers whose {@code last_heartbeat} is older than the
 *       timeout each of them wrote with it ({@link JobCoordinatorConfig#nodeHeartbeatTimeoutMs()} of
 *       this node applies only to legacy rows without one) and recovers them. At most one scan is in flight, a scan is given up after one heartbeat timeout, and a
 *       coordinator never recovers its own server id.
 *   <li><b>Cooperative cancellation</b> — publishing on the event-bus address
 *       {@code job.cancel.<executionId>} signals in-process handlers to stop. The coordinator
 *       also marks the execution as {@link JobState#CANCELLED} in the repository.
 * </ol>
 *
 * <h2>Scan eligibility</h2>
 * <p>After a shared outage every heartbeat row can look expired while its owner is alive. A
 * coordinator therefore scans only after its own heartbeats have succeeded without interruption for
 * one full heartbeat timeout, measured on a monotonic clock. A failed heartbeat, a gap of more than
 * two heartbeat intervals between confirmed heartbeats, and a restart each begin that period again.
 * Under the peer lock the continuous period must cover the peer's timeout too. Each timeout
 * must span at least three of the longest heartbeat intervals on the shared schema.
 * A recovery already under way stops before its next step when eligibility is lost.
 *
 * <h2>Recovery behaviour</h2>
 * <p>For each dead server the coordinator first reads the server's {@code PROCESSING} claims, then
 * calls {@link JobRepository#recoverCronOwners}, which rechecks the heartbeat, reclaims the server's
 * cron job ownership and abandons its cron executions in one transaction. If the heartbeat turned out
 * missing or fresh, nothing else is done for that server. Otherwise, for each non-cron execution in
 * the claims read before the reclaim (a returning server may have claimed more since) the
 * coordinator:
 * <ol>
 *   <li>For a {@link JobType#DELAYED} job with retries remaining, calls
 *       {@link JobRepository#abandonClaimedAndScheduleRetry} — one transaction that records the
 *       {@link JobState#ABANDONED} interruption and re-enqueues the execution, so a crash cannot
 *       strand it in {@code ABANDONED}.
 *   <li>A delayed job that has exhausted its attempts is dead-lettered via
 *       {@link JobRepository#completeClaimedExecution} with {@link JobState#DEAD_LETTER}.
 *   <li>After all of them have been recovered, removes the dead server's heartbeat row via
 *       {@link JobRepository#removeServerIfIdle}.
 * </ol>
 * <p>Cron jobs are marked {@link JobState#ABANDONED} by {@link JobRepository#recoverCronOwners} —
 * the next scheduled fire creates a fresh execution at the next cron tick. The coordinator does
 * <em>not</em> attempt to replay cron executions.
 *
 * <h2>Late handler completions (race condition)</h2>
 * <p>A handler may reply <em>after</em> the coordinator has already marked the execution
 * {@code ABANDONED}. The SQL_COMPLETE query in {@link JobRepository#completeExecution} accepts
 * both {@code PROCESSING} and {@code ABANDONED} as the current state, and the
 * {@link JobState#ABANDONED} transition table allows {@code SUCCEEDED} and {@code FAILED} as
 * targets. This means late completions overwrite the coordinator's mark — correct behaviour.
 */
@Slf4j
public class JobCoordinator {

    // --- Fields ---

    /**
     * How many heartbeat intervals may separate one heartbeat confirmation from the
     * confirmation of the next before continuity is considered broken. Stays below the timeout,
     * which is at least three intervals.
     */
    private static final int MAX_GAP_INTERVALS = 2;

    /**
     * How many heartbeat writes may be unanswered by the repository at once, including the awaited
     * one. A write that never answers holds its slot, so the limit leaves room to keep heartbeating
     * past two such writes while bounding what a hanging database can accumulate. When every slot is
     * held, ticks write nothing until the repository answers one of them.
     */
    static final int MAX_OUTSTANDING_HEARTBEATS = 3;

    private final Vertx vertx;
    private final JobRepository repository;
    private final JobCoordinatorConfig config;
    private final LongSupplier nanoClock;

    /**
     * This node's identity: the heartbeat {@code server_id}, which must equal the {@code locked_by}
     * value the node's repository stamps on its claims for dead-node recovery to find them.
     */
    private final String serverId;

    private final List<HeartbeatListener> heartbeatListeners = new CopyOnWriteArrayList<>();

    /** Cron job ownership this node tracks. Outlives stop and restart. */
    private final List<CronOwner> cronOwners = new CopyOnWriteArrayList<>();

    /** Guards the mutable fields below. Never held while calling the repository or a callback. */
    private final Object lock = new Object();

    private long heartbeatTimerId = -1;
    private long scanTimerId = -1;

    /** Whether {@link #start()} armed the timers and {@link #stop()} has not yet run. */
    private boolean started;

    /** Incremented by every start and stop; a callback from an earlier value is stale. */
    private long epoch;

    /** Set from {@link #start()} until the initial heartbeat is issued; timer ticks wait for it. */
    private boolean initialHeartbeatPending;

    /** Only the current deployment can settle this attempt. Older writes still count against the cap. */
    private boolean heartbeatInFlight;

    private long heartbeatSentNanos;

    /**
     * How many heartbeat writes the repository has not answered, including timed-out ones that may
     * still write. Outlives stop and restart; only the repository's answer reduces it.
     */
    private int outstandingHeartbeats;

    /** Completes when {@link #outstandingHeartbeats} next reaches zero; {@code null} while it is zero. */
    private Promise<Void> heartbeatsDrained;

    /**
     * Changes whenever a removal of this node's row answers after its stop gave up waiting for it. A
     * heartbeat sent under an earlier value may have been deleted and confirms nothing.
     */
    private long markerGeneration;

    /** Completes when the latest {@link #stop()} has finished with the heartbeat row. Never fails. */
    private Future<Void> stopping = Future.succeededFuture();

    /** The dead-node scan in flight, including all recoveries it started, or {@code null}. */
    private Scan activeScan;

    /** Whether the fields below describe an unbroken run of confirmed heartbeats. */
    private boolean continuous;

    /** Identifies the current run of confirmed heartbeats; a scan from an earlier run is stale. */
    private long continuityRun;

    /** Clock reading at which the first heartbeat of the current run was confirmed. */
    private long healthySinceNanos;

    /** Clock reading at which the latest confirmed heartbeat was sent. */
    private long lastConfirmedSendNanos;

    /** Completion time measures continuity. The send time independently bounds the age of the database marker. */
    private long lastConfirmationNanos;

    // --- Constructor ---

    /**
     * Creates a new {@code JobCoordinator} that heartbeats under the given node identity.
     *
     * <p>Pass the same value the node's repository stamps as {@code locked_by} on the executions it
     * claims (the {@link JobNodeId} binding), so that a surviving node's coordinator finds this node's
     * executions by its heartbeat row when this node dies.
     *
     * @param vertx      the Vert.x instance used for timer scheduling and event-bus access
     * @param repository the job repository for heartbeat writes and execution recovery
     * @param config     coordinator configuration (intervals, timeouts, enabled flag)
     * @param serverId   this node's identity; must not be {@code null} or blank
     * @throws IllegalArgumentException if {@code serverId} is {@code null} or blank
     * @throws ConfigurationException if the coordinator is enabled and a heartbeat or scan duration
     *         is not positive, or the heartbeat timeout is shorter than three heartbeat intervals
     */
    public JobCoordinator(Vertx vertx, JobRepository repository, JobCoordinatorConfig config, String serverId) {
        this(vertx, repository, config, serverId, System::nanoTime);
    }

    /**
     * Creates a coordinator that measures heartbeat continuity with the given clock.
     *
     * @param vertx      the Vert.x instance used for timer scheduling and event-bus access
     * @param repository the job repository for heartbeat writes and execution recovery
     * @param config     coordinator configuration
     * @param serverId   this node's identity
     * @param nanoClock  a monotonic clock in nanoseconds
     */
    JobCoordinator(
            Vertx vertx,
            JobRepository repository,
            JobCoordinatorConfig config,
            String serverId,
            LongSupplier nanoClock) {
        if (serverId == null || serverId.isBlank()) {
            throw new IllegalArgumentException("serverId must not be null or blank");
        }
        if (config.enabled()) {
            validate(config);
        }
        this.vertx = vertx;
        this.repository = repository;
        this.config = config;
        this.serverId = serverId;
        this.nanoClock = nanoClock;
    }

    private static void validate(JobCoordinatorConfig config) {
        requirePositive("nodeHeartbeatIntervalMs", config.nodeHeartbeatIntervalMs());
        requirePositive("nodeHeartbeatTimeoutMs", config.nodeHeartbeatTimeoutMs());
        requirePositive("scanIntervalMs", config.scanIntervalMs());
        if (config.nodeHeartbeatIntervalMs() > config.nodeHeartbeatTimeoutMs() / 3) {
            throw new ConfigurationException(
                    "job.coordinator.nodeHeartbeatTimeoutMs (" + config.nodeHeartbeatTimeoutMs()
                            + ") must be at least three times job.coordinator.nodeHeartbeatIntervalMs ("
                            + config.nodeHeartbeatIntervalMs() + ")");
        }
    }

    private static void requirePositive(String field, long value) {
        if (value <= 0) {
            throw new ConfigurationException("job.coordinator." + field + " must be positive, was " + value);
        }
    }

    // --- Lifecycle ---

    /**
     * Starts the coordinator: issues an immediate heartbeat and schedules the periodic heartbeat
     * and dead-node scan timers.
     *
     * <p>{@code JobCoordinatorModule} contributes a verticle deployment that calls this method and
     * {@link #stop()}, so an application that installs a scheduling module does not call them itself.
     * If {@link JobCoordinatorConfig#enabled()} is {@code false}, this method is a no-op and returns
     * immediately. Calling it again while started is also a no-op. After a {@link #stop()}, the
     * initial heartbeat waits for the bounded shutdown procedure. Unanswered writes from a
     * previous deployment still count toward the outstanding write limit.
     *
     * @return a future that succeeds after the initial attempt, including failure, timeout or
     *         saturation. Single-instance admission requires a confirmed write. Periodic heartbeats
     *         continue trying to establish membership.
     */
    public Future<Void> start() {
        if (!config.enabled()) {
            log.debug("JobCoordinator is disabled — no timers started");
            return Future.succeededFuture();
        }
        long current;
        Future<Void> previousStop;
        synchronized (lock) {
            if (started) {
                return Future.succeededFuture();
            }
            started = true;
            current = ++epoch;
            continuous = false;
            initialHeartbeatPending = true;
            previousStop = stopping;
            // Framework scheduler implementation: both timers are cancelled by stop()
            heartbeatTimerId = vertx.setPeriodic(config.nodeHeartbeatIntervalMs(), id -> heartbeatTick());
            scanTimerId = vertx.setPeriodic(config.scanIntervalMs(), id -> scanTick());
        }

        log.info("Starting JobCoordinator for server '{}'", serverId);

        // Do not wait for the first timer tick to try to establish membership.
        return previousStop.transform(settled -> {
            synchronized (lock) {
                if (epoch == current) {
                    initialHeartbeatPending = false;
                }
            }
            return heartbeat(current);
        });
    }

    /**
     * Stops the coordinator: cancels all timers and, when this node holds no {@code PROCESSING}
     * claims, removes its heartbeat row so other nodes know the shutdown was clean.
     *
     * <p>When executions claimed by this node are still {@code PROCESSING} — handlers still running
     * as the node shuts down — the heartbeat row is kept. It then expires, and a surviving node's
     * coordinator recovers whatever is still {@code PROCESSING} under this node's identity, which a
     * deleted row would never let it find. {@link JobRepository#removeServer} also keeps the row while
     * this node holds cron job ownership. A no-op when the coordinator was never started.
     *
     * <p>Every heartbeat write still unanswered, including ones that already timed out, is waited for,
     * up to one heartbeat interval in total, so none can recreate the row after its removal. If any
     * remains, the row is left to expire. The claim check and the removal together are waited for up
     * to one further heartbeat interval. A claim check answered after that removes nothing. A removal
     * already sent is not cancelled and may still delete the row, including after a restart; when it
     * answers, this node treats its heartbeats as unconfirmed until a later one succeeds.
     *
     * @return a future completed when the claim check and any heartbeat removal have settled or been
     *         given up; the future succeeds even if either fails (the row then expires and is handled
     *         by recovery)
     */
    public Future<Void> stop() {
        Promise<Void> stopped = Promise.promise();
        Future<Void> drained;
        Future<Void> previousStop;
        synchronized (lock) {
            if (!started) {
                return Future.succeededFuture();
            }
            started = false;
            epoch++;
            continuous = false;
            initialHeartbeatPending = false;
            // Undeploy may cancel watchdogs on this context. A new deployment must not wait on them.
            heartbeatInFlight = false;
            activeScan = null;
            drained = heartbeatsDrained == null ? null : heartbeatsDrained.future();
            previousStop = stopping;
            stopping = stopped.future();
            if (heartbeatTimerId != -1) {
                vertx.cancelTimer(heartbeatTimerId);
                heartbeatTimerId = -1;
            }
            if (scanTimerId != -1) {
                vertx.cancelTimer(scanTimerId);
                scanTimerId = -1;
            }
        }
        log.info("Stopping JobCoordinator for server '{}'", serverId);

        awaitHeartbeats(drained)
                .compose(settled -> {
                    if (!settled) {
                        log.info(
                                "Keeping heartbeat of server '{}' on shutdown: a heartbeat write is still in flight",
                                serverId);
                        return Future.<Void>succeededFuture();
                    }
                    return removeOwnServer();
                })
                .onFailure(err -> log.warn("Failed to remove server heartbeat on shutdown: {}", err.getMessage()))
                // An earlier stop may still be working on the row; a restart waits for both
                .onComplete(done -> previousStop.onComplete(previous -> stopped.complete()));
        return stopped.future();
    }

    /**
     * Waits up to one heartbeat interval for every unanswered heartbeat write.
     *
     * @param drained completes when no write is unanswered, or {@code null} if none is
     * @return a future of {@code true} once no write remains, or {@code false} if the wait timed out
     */
    private Future<Boolean> awaitHeartbeats(Future<Void> drained) {
        if (drained == null || drained.isComplete()) {
            return Future.succeededFuture(true);
        }
        long start = nanoClock.getAsLong();
        Promise<Boolean> result = Promise.promise();
        // Shutdown drain: bounds the wait for heartbeat writes that may never answer
        long timer = vertx.setTimer(config.nodeHeartbeatIntervalMs(), id -> result.tryComplete(false));
        drained.onComplete(done -> {
            vertx.cancelTimer(timer);
            result.tryComplete(
                    nanoClock.getAsLong() - start < TimeUnit.MILLISECONDS.toNanos(config.nodeHeartbeatIntervalMs()));
        });
        return result.future();
    }

    /**
     * Removes this node's heartbeat row unless it still holds {@code PROCESSING} claims. The claim
     * check and the removal share one heartbeat interval; no removal is sent after it has passed.
     */
    private Future<Void> removeOwnServer() {
        long startNanos = nanoClock.getAsLong();
        AtomicBoolean givenUp = new AtomicBoolean();
        Future<Void> work = call(() -> repository.findByLockedBy(serverId)).compose(claims -> {
            if (!claims.isEmpty()) {
                log.info(
                        "Keeping heartbeat of server '{}' on shutdown: {} execution(s) still PROCESSING;"
                                + " a surviving node recovers them once it expires",
                        serverId,
                        claims.size());
                return Future.<Void>succeededFuture();
            }
            if (givenUp.get() || expired(startNanos, config.nodeHeartbeatIntervalMs())) {
                return Future.<Void>failedFuture(timeout("Claim check on shutdown", config.nodeHeartbeatIntervalMs()));
            }
            Future<Void> removal = call(() -> repository.removeServer(serverId));
            removal.onComplete(done -> {
                if (givenUp.get()) {
                    invalidateMarker();
                }
            });
            return removal;
        });
        return bounded(work, startNanos, config.nodeHeartbeatIntervalMs(), "Heartbeat removal on shutdown")
                .onFailure(err -> {
                    if (err instanceof TimeoutException) {
                        givenUp.set(true);
                    }
                });
    }

    /** Forgets confirmed heartbeats, and any still in flight, after a late removal of the row. */
    private void invalidateMarker() {
        synchronized (lock) {
            markerGeneration++;
            continuous = false;
        }
    }

    // --- Heartbeat ---

    /**
     * INTERNAL framework seam — not an application contract and outside the maturity promise.
     *
     * <p>Registers a listener that runs after every confirmed heartbeat of this node while the
     * coordinator is started, including the initial one and the first one after an outage. A
     * scheduler uses it to begin startup catch-up after the first confirmation.
     *
     * <p>The listener runs on the thread that completes the heartbeat write. It must not block, and
     * a listener that owns context-bound state must dispatch to its own context. An exception from a
     * listener is logged and does not affect other listeners or the heartbeat. A listener stays
     * registered across stop and restart until it is unregistered, and never runs while the
     * coordinator is disabled.
     *
     * @param listener the listener to run; must not be {@code null}
     * @return a handle that unregisters this registration; running it more than once has no effect
     */
    public Runnable onHeartbeat(Runnable listener) {
        HeartbeatListener registration = new HeartbeatListener(Objects.requireNonNull(listener, "listener"));
        heartbeatListeners.add(registration);
        return () -> heartbeatListeners.remove(registration);
    }

    /** One registration. Compared by identity, so the same listener can be registered twice. */
    private static final class HeartbeatListener {

        private final Runnable listener;

        HeartbeatListener(Runnable listener) {
            this.listener = listener;
        }
    }

    /**
     * INTERNAL framework seam — not an application contract and outside the maturity promise.
     *
     * <p>Tracks one cron job ownership of this node until the returned handle is run. While anything
     * is tracked, each heartbeat write is {@link JobRepository#serverHeartbeat(String, Duration, Map)}:
     * {@code releaseDue} is asked before the write whether the write should also release this
     * ownership. When the write is confirmed in time and its answer no longer lists
     * {@code executionId}, {@code missing} runs, once for that answer and again for each later such
     * answer until the handle is run. An answer that does not report the remaining ownership runs
     * nothing, and neither does an answer to a write issued before this registration.
     *
     * <p>Register only after the ownership has been committed; otherwise an answer can truthfully
     * omit it. Both callbacks run without any coordinator lock held, on the thread that issues or
     * completes the heartbeat write. They must be thread-safe and must not block. An exception from
     * either is logged and isolated; a {@code releaseDue} that throws counts as not due. The
     * registration survives stop and restart.
     *
     * @param jobId       the job whose ownership is tracked
     * @param executionId the execution holding the ownership, which is its token
     * @param releaseDue  whether the next heartbeat write should release the ownership
     * @param missing     runs when a confirmed heartbeat shows the ownership is no longer held
     * @return a handle that unregisters this registration; running it more than once has no effect
     */
    public Runnable trackCronOwner(String jobId, UUID executionId, BooleanSupplier releaseDue, Runnable missing) {
        CronOwner registration = new CronOwner(
                Objects.requireNonNull(jobId, "jobId"),
                Objects.requireNonNull(executionId, "executionId"),
                Objects.requireNonNull(releaseDue, "releaseDue"),
                Objects.requireNonNull(missing, "missing"));
        cronOwners.add(registration);
        return () -> cronOwners.remove(registration);
    }

    /** One tracked ownership. Compared by identity. */
    private static final class CronOwner {

        private final String jobId;
        private final UUID executionId;
        private final BooleanSupplier releaseDue;
        private final Runnable missing;

        CronOwner(String jobId, UUID executionId, BooleanSupplier releaseDue, Runnable missing) {
            this.jobId = jobId;
            this.executionId = executionId;
            this.releaseDue = releaseDue;
            this.missing = missing;
        }

        boolean isReleaseDue() {
            try {
                return releaseDue.getAsBoolean();
            } catch (RuntimeException e) {
                log.warn("Cron ownership release check for job '{}' failed", jobId, e);
                return false;
            }
        }
    }

    /**
     * Periodic heartbeat timer body.
     *
     * @return a future that succeeds once the heartbeat this tick issued, if any, has settled
     */
    Future<Void> heartbeatTick() {
        long current;
        synchronized (lock) {
            if (!started || initialHeartbeatPending || !stopping.isComplete()) {
                return Future.succeededFuture();
            }
            current = epoch;
        }
        return heartbeat(current);
    }

    /**
     * Writes one heartbeat unless one is already awaited, {@link #MAX_OUTSTANDING_HEARTBEATS} writes
     * are unanswered or {@code expectedEpoch} is stale.
     *
     * @param expectedEpoch the epoch the heartbeat belongs to
     * @return a future that succeeds once the write has settled, whether it succeeded or failed
     */
    private Future<Void> heartbeat(long expectedEpoch) {
        Promise<Void> settled = Promise.promise();
        long sentNanos = 0;
        long generation = 0;
        boolean saturated = false;
        synchronized (lock) {
            if (!started || epoch != expectedEpoch || heartbeatInFlight) {
                return Future.succeededFuture();
            }
            if (outstandingHeartbeats >= MAX_OUTSTANDING_HEARTBEATS) {
                continuous = false;
                saturated = true;
            } else {
                if (outstandingHeartbeats++ == 0) {
                    heartbeatsDrained = Promise.promise();
                }
                heartbeatInFlight = true;
                generation = markerGeneration;
                sentNanos = nanoClock.getAsLong();
                heartbeatSentNanos = sentNanos;
            }
        }
        if (saturated) {
            log.warn(
                    "Node heartbeat not written: {} earlier heartbeat writes are still unanswered",
                    MAX_OUTSTANDING_HEARTBEATS);
            return Future.succeededFuture();
        }
        long sentGeneration = generation;
        long sent = sentNanos;
        // Taken before the write is issued: its answer says nothing about later registrations
        List<CronOwner> tracked = List.copyOf(cronOwners);
        Future<Optional<Set<UUID>>> write = call(() -> writeHeartbeat(tracked));
        // Registered first, so an answered write has released its slot before anything reacts to it
        write.onComplete(done -> heartbeatAnswered());
        Future<Optional<Set<UUID>>> outcome =
                bounded(write, sent, config.nodeHeartbeatIntervalMs() * MAX_GAP_INTERVALS, "Node heartbeat");
        outcome.onComplete(result -> {
            boolean confirmed = false;
            synchronized (lock) {
                if (epoch == expectedEpoch) {
                    heartbeatInFlight = false;
                    if (result.succeeded() && markerGeneration == sentGeneration) {
                        confirmHeartbeat(sent);
                        confirmed = true;
                    } else {
                        continuous = false;
                    }
                }
            }
            if (result.failed()) {
                log.warn("Node heartbeat failed: {}", result.cause().getMessage());
            }
            if (confirmed) {
                notifyHeartbeatListeners(expectedEpoch);
                // A provider that completes without a value has not confirmed any ownership loss.
                Optional<Set<UUID>> remaining = Objects.requireNonNullElse(result.result(), Optional.empty());
                remaining.ifPresent(tokens -> notifyMissingCronOwners(tracked, tokens, expectedEpoch, sentGeneration));
            }
            settled.complete();
        });
        return settled.future();
    }

    /**
     * Issues one heartbeat write. With nothing tracked it is the plain write; otherwise it also carries
     * the tracked ownership that is due for release, which may be none.
     */
    private Future<Optional<Set<UUID>>> writeHeartbeat(List<CronOwner> tracked) {
        if (tracked.isEmpty()) {
            return repository.serverHeartbeat(serverId, heartbeatTimeout()).map(written -> Optional.empty());
        }
        Map<UUID, String> finished = new HashMap<>();
        for (CronOwner owner : tracked) {
            if (owner.isReleaseDue()) {
                finished.put(owner.executionId, owner.jobId);
            }
        }
        return repository.serverHeartbeat(serverId, heartbeatTimeout(), Map.copyOf(finished));
    }

    private void notifyMissingCronOwners(
            List<CronOwner> tracked, Set<UUID> remaining, long expectedEpoch, long sentGeneration) {
        for (CronOwner owner : tracked) {
            if (remaining.contains(owner.executionId) || !cronOwners.contains(owner)) {
                continue;
            }
            synchronized (lock) {
                if (epoch != expectedEpoch || markerGeneration != sentGeneration) {
                    return;
                }
            }
            try {
                owner.missing.run();
            } catch (RuntimeException e) {
                log.warn("Missing cron ownership callback for job '{}' failed", owner.jobId, e);
            }
        }
    }

    /** Releases the slot of one answered heartbeat write and signals the drain with the last one. */
    private void heartbeatAnswered() {
        Promise<Void> drained = null;
        synchronized (lock) {
            if (--outstandingHeartbeats == 0) {
                drained = heartbeatsDrained;
                heartbeatsDrained = null;
            }
        }
        if (drained != null) {
            drained.complete();
        }
    }

    /** Extends or restarts the run of confirmed heartbeats. Called with {@link #lock} held. */
    private void confirmHeartbeat(long sentNanos) {
        long now = nanoClock.getAsLong();
        if (!continuous || now - lastConfirmationNanos > maxGapNanos()) {
            continuous = true;
            continuityRun++;
            healthySinceNanos = now;
        }
        lastConfirmedSendNanos = sentNanos;
        lastConfirmationNanos = now;
    }

    private long maxGapNanos() {
        return Duration.ofMillis(config.nodeHeartbeatIntervalMs())
                .multipliedBy(MAX_GAP_INTERVALS)
                .toNanos();
    }

    private void notifyHeartbeatListeners(long expectedEpoch) {
        for (HeartbeatListener registration : heartbeatListeners) {
            synchronized (lock) {
                if (epoch != expectedEpoch) {
                    return;
                }
            }
            try {
                registration.listener.run();
            } catch (RuntimeException e) {
                log.warn("Heartbeat listener failed", e);
            }
        }
    }

    /**
     * Calls the repository so that a synchronous throw becomes a failed future and cannot leave an
     * in-flight guard set.
     */
    private static <T> Future<T> call(Supplier<Future<T>> operation) {
        try {
            return operation.get();
        } catch (RuntimeException e) {
            return Future.failedFuture(e);
        }
    }

    /**
     * Bounds the wait for a repository call by a deadline on the monotonic clock. The call itself is
     * not cancelled; an answer after the deadline is dropped. A success is rejected once the deadline
     * has passed, including when the call returned already complete and when its callback runs
     * before the overdue timer.
     *
     * @param operation   the repository call
     * @param startNanos  clock reading taken before the call was made
     * @param timeoutMs   time allowed from {@code startNanos}
     * @param description names the call in the timeout failure
     * @return the call's outcome, or a {@link TimeoutException} failure
     */
    private <T> Future<T> bounded(Future<T> operation, long startNanos, long timeoutMs, String description) {
        if (operation.isComplete()) {
            return operation.succeeded() && expired(startNanos, timeoutMs)
                    ? Future.failedFuture(timeout(description, timeoutMs))
                    : operation;
        }
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs) - (nanoClock.getAsLong() - startNanos);
        if (remainingNanos <= 0) {
            return Future.failedFuture(timeout(description, timeoutMs));
        }
        Promise<T> result = Promise.promise();
        // Framework scheduler implementation: deadline of one repository call, cancelled by its answer
        long timer = vertx.setTimer(
                Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)),
                id -> result.tryFail(timeout(description, timeoutMs)));
        operation.onComplete(done -> {
            vertx.cancelTimer(timer);
            if (done.failed()) {
                result.tryFail(done.cause());
            } else if (expired(startNanos, timeoutMs)) {
                result.tryFail(timeout(description, timeoutMs));
            } else {
                result.tryComplete(done.result());
            }
        });
        return result.future();
    }

    private boolean expired(long startNanos, long timeoutMs) {
        return nanoClock.getAsLong() - startNanos >= TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }

    private static TimeoutException timeout(String description, long timeoutMs) {
        return new TimeoutException(description + " did not answer within " + timeoutMs + " ms");
    }

    // --- Cancellation ---

    /**
     * Cooperatively cancels a running execution.
     *
     * <p>Publishes a cancel signal on the event-bus address {@code job.cancel.<executionId>}
     * so that handlers listening via {@code DefaultJobContext} can observe the cancellation flag.
     * Also marks the execution as {@link JobState#CANCELLED} in the repository so the state is
     * durable even if the handler ignores the signal.
     *
     * @param executionId the ID of the execution to cancel
     * @return a future completed when the repository state has been updated
     */
    public Future<Void> cancelExecution(UUID executionId) {
        log.info("Cancelling execution '{}'", executionId);
        vertx.eventBus().publish("job.cancel." + executionId, "cancel");
        return repository
                .completeExecution(
                        executionId, JobState.CANCELLED, "Cancelled via coordinator", null, ProgressSnapshot.EMPTY)
                .mapEmpty();
    }

    // --- Dead-node scan ---

    /**
     * Periodic scan timer body: scans for other servers with an expired heartbeat and recovers each
     * one, unless a scan is already in flight or this node is not eligible to scan. Failures are
     * logged but do not propagate — a later scan retries.
     *
     * @return a future that succeeds once the scan and every recovery it started have settled, or
     *         the scan has been given up after one heartbeat timeout
     */
    Future<Void> scanTick() {
        Scan scan;
        synchronized (lock) {
            long now = nanoClock.getAsLong();
            if (activeScan != null || !started || !eligibleToScan(now)) {
                return Future.succeededFuture();
            }
            scan = new Scan(epoch, continuityRun, now);
            activeScan = scan;
        }
        log.debug("Scanning for dead nodes (timeout={}ms)", config.nodeHeartbeatTimeoutMs());
        Promise<Void> done = Promise.promise();
        // Bounds a scan whose repository calls may never answer; late continuations fail mayRecover
        long timer = vertx.setTimer(config.nodeHeartbeatTimeoutMs(), id -> {
            if (finishScan(scan)) {
                log.warn("Dead-node scan did not finish within {} ms; giving it up", config.nodeHeartbeatTimeoutMs());
            }
            done.tryComplete();
        });
        call(() -> repository.findDeadServers(heartbeatTimeout()))
                .compose(deadServers -> {
                    List<String> peers = deadServers.stream()
                            .filter(candidate -> !serverId.equals(candidate))
                            .toList();
                    if (!peers.isEmpty()) {
                        log.info("Dead-node scan found {} dead server(s): {}", peers.size(), peers);
                    }
                    List<Future<Void>> recoveries = peers.stream()
                            .map(peer -> recoverDeadServer(peer, scan))
                            .toList();
                    return Future.join(new ArrayList<>(recoveries)).<Void>mapEmpty();
                })
                .onComplete(result -> {
                    vertx.cancelTimer(timer);
                    if (finishScan(scan) && result.failed()) {
                        log.warn(
                                "Dead-node scan failed or left a recovery incomplete: {}",
                                result.cause().getMessage());
                    }
                    done.tryComplete();
                });
        return done.future();
    }

    /** Releases the scan guard if the given scan still holds it. */
    private boolean finishScan(Scan scan) {
        synchronized (lock) {
            if (activeScan != scan) {
                return false;
            }
            activeScan = null;
            return true;
        }
    }

    /** One dead-node scan. Compared by identity. */
    private static final class Scan {

        private final long epoch;
        private final long run;
        private final long startNanos;

        Scan(long epoch, long run, long startNanos) {
            this.epoch = epoch;
            this.run = run;
            this.startNanos = startNanos;
        }
    }

    /** Whether this node's heartbeats have been confirmed for a full timeout. Called with {@link #lock} held. */
    private boolean eligibleToScan(long now) {
        return continuous
                && now - lastConfirmationNanos <= maxGapNanos()
                && now - lastConfirmedSendNanos < heartbeatTimeout().toNanos()
                && now - healthySinceNanos >= heartbeatTimeout().toNanos();
    }

    /** Whether a recovery begun by the given scan may take its next step. */
    private boolean mayRecover(Scan scan) {
        return mayRecover(scan, heartbeatTimeout());
    }

    private boolean mayRecover(Scan scan, Duration peerTimeout) {
        synchronized (lock) {
            // The scan and heartbeat can expire just as the peer's longer qualification starts.
            // Every condition must hold at the same instant.
            long now = nanoClock.getAsLong();
            return activeScan == scan
                    && now - scan.startNanos < heartbeatTimeout().toNanos()
                    && started
                    && epoch == scan.epoch
                    && continuityRun == scan.run
                    && eligibleToScan(now)
                    // After a shared outage a slower peer must also have had time to renew.
                    && Duration.ofNanos(now - healthySinceNanos).compareTo(peerTimeout) >= 0;
        }
    }

    private Duration heartbeatTimeout() {
        return Duration.ofMillis(config.nodeHeartbeatTimeoutMs());
    }

    /**
     * Recovers one dead server: its cron job ownership and executions first, then its other
     * {@code PROCESSING} executions, then its heartbeat row.
     *
     * <p>The claims to recover are read <strong>before</strong> {@link JobRepository#recoverCronOwners}
     * rechecks the heartbeat under its lock, and never again: a server that returns after the recheck
     * may already have claimed new work. When the row is missing or fresh, nothing else is done. A
     * failed or unanswered read does not prevent the reclaim, but keeps the heartbeat row so a later
     * scan retries. Otherwise, per non-cron orphan, {@link #recoverExecution} either atomically
     * abandons-and-re-enqueues a retryable delayed job or dead-letters an exhausted one; cron
     * executions were already abandoned by the reclaim. The heartbeat row is removed
     * <strong>only after every per-execution recovery write has committed</strong>, so a failed
     * recovery leaves the server discoverable for the next scan — {@link JobRepository#findDeadServers}
     * reads the heartbeat table, and a deleted row is never re-surfaced. Scan eligibility is checked
     * again before each step.
     *
     * @param deadServerId the server ID of the crashed node whose executions need recovery
     * @param scan         the scan that found the server
     * @return a future that completes when recovery finished or was skipped; failed (and heartbeat
     *         removal skipped) when any recovery step failed
     */
    private Future<Void> recoverDeadServer(String deadServerId, Scan scan) {
        if (!mayRecover(scan)) {
            return Future.succeededFuture();
        }
        long readStartNanos = nanoClock.getAsLong();
        return bounded(
                        call(() -> repository.findByLockedBy(deadServerId)),
                        readStartNanos,
                        config.nodeHeartbeatIntervalMs(),
                        "Claim read for server '" + deadServerId + "'")
                .transform(snapshot -> {
                    if (!mayRecover(scan)) {
                        return Future.<Void>succeededFuture();
                    }
                    return call(() -> repository.recoverCronOwners(
                                    deadServerId, heartbeatTimeout(), peerTimeout -> mayRecover(scan, peerTimeout)))
                            .compose(reclaimed -> {
                                if (reclaimed.isEmpty() || !mayRecover(scan)) {
                                    return Future.<Void>succeededFuture();
                                }
                                log.info(
                                        "Recovering dead server '{}': {} cron execution(s) marked ABANDONED",
                                        deadServerId,
                                        reclaimed.get().size());
                                if (snapshot.failed()) {
                                    return Future.<Void>failedFuture(snapshot.cause());
                                }
                                List<JobExecution> orphanedJobs = snapshot.result().stream()
                                        .filter(job -> job.jobType() != JobType.CRON)
                                        .toList();
                                log.info(
                                        "Found {} orphaned execution(s) for server '{}'",
                                        orphanedJobs.size(),
                                        deadServerId);
                                List<Future<Void>> recoveries = orphanedJobs.stream()
                                        .map(job -> call(() -> recoverExecution(job, deadServerId)))
                                        .toList();
                                return Future.join(new ArrayList<>(recoveries))
                                        .compose(composite -> mayRecover(scan)
                                                ? repository.removeServerIfIdle(deadServerId, heartbeatTimeout())
                                                : Future.<Void>succeededFuture());
                            });
                })
                .onFailure(err -> log.warn(
                        "Recovery for dead server '{}' incomplete; leaving heartbeat for the next scan to retry: {}",
                        deadServerId,
                        err.getMessage()));
    }

    /**
     * Recovers a single orphaned execution from a dead server.
     *
     * <p>For a {@link JobType#DELAYED} job with retries remaining, atomically records the
     * {@link JobState#ABANDONED} interruption and re-enqueues it via
     * {@link JobRepository#abandonClaimedAndScheduleRetry} — one transaction, so a crash cannot strand
     * the row in {@code ABANDONED}. A delayed job that has exhausted its attempts is dead-lettered. Any
     * other non-cron type is marked {@code ABANDONED}.
     *
     * <p>Every write is fenced by the claim the scan read ({@code locked_by = deadServerId} at the attempt
     * number read): an execution that another node has claimed again, or that the same node re-claimed after
     * a re-enqueue, since the scan read it matches no row. That result is skipped
     * and logged at {@code DEBUG}; it neither fails the recovery nor triggers a later write.
     *
     * @param job          the orphaned execution to recover
     * @param deadServerId the server ID of the crashed node (used in the error message)
     * @return a future completed when the recovery write commits; failed (so the caller skips heartbeat
     *         removal and retries on the next scan) when the write fails
     */
    private Future<Void> recoverExecution(JobExecution job, String deadServerId) {
        log.info("Recovering execution '{}' (job={}, type={})", job.id(), job.jobId(), job.jobType());
        String errorMessage = "Node " + deadServerId + " crashed";
        String errorType = "NodeCrashException";
        if (job.jobType() == JobType.DELAYED && job.attemptNumber() + 1 < job.maxAttempts()) {
            return repository
                    .abandonClaimedAndScheduleRetry(
                            job.id(),
                            deadServerId,
                            job.attemptNumber(),
                            errorMessage,
                            errorType,
                            job.progress(),
                            Instant.now(),
                            job.attemptNumber() + 1)
                    .onSuccess(result -> logIfClaimMoved(result, job))
                    .onFailure(err ->
                            log.warn("Failed to abandon and re-enqueue execution '{}': {}", job.id(), err.getMessage()))
                    .mapEmpty();
        } else if (job.jobType() == JobType.DELAYED) {
            return repository
                    .completeClaimedExecution(
                            job.id(),
                            deadServerId,
                            job.attemptNumber(),
                            JobState.DEAD_LETTER,
                            errorMessage,
                            errorType,
                            job.progress())
                    .onSuccess(result -> logIfClaimMoved(result, job))
                    .onFailure(err ->
                            log.warn("Failed to dead-letter exhausted execution '{}': {}", job.id(), err.getMessage()))
                    .mapEmpty();
        } else {
            return repository
                    .completeClaimedExecution(
                            job.id(),
                            deadServerId,
                            job.attemptNumber(),
                            JobState.ABANDONED,
                            errorMessage,
                            errorType,
                            job.progress())
                    .onSuccess(result -> logIfClaimMoved(result, job))
                    .onFailure(
                            err -> log.warn("Failed to mark execution '{}' ABANDONED: {}", job.id(), err.getMessage()))
                    .mapEmpty();
        }
    }

    /**
     * Logs a skipped recovery. A recovery write is fenced by the dead server's claim, so an empty result
     * means the execution is no longer {@code PROCESSING} under that claim — it was recovered or claimed
     * again since this scan read it. That is a normal outcome, not an error: the execution is left alone.
     */
    private void logIfClaimMoved(Optional<JobExecution> result, JobExecution job) {
        if (result.isEmpty()) {
            log.debug("Skipped recovery of execution '{}': it is no longer under the claim the scan read", job.id());
        }
    }

    // --- Internal helpers ---

    /**
     * INTERNAL framework seam — not an application contract and outside the maturity promise.
     *
     * <p>Whether this worker can begin new single-instance admissions. A confirmed heartbeat
     * is enough to start work locally. Scanning peers requires a longer healthy period.
     *
     * @return false before the first confirmation, after failure or expiry, and while stopped
     */
    public boolean hasFreshHeartbeat() {
        synchronized (lock) {
            long now = nanoClock.getAsLong();
            return started
                    && continuous
                    && (!heartbeatInFlight || now - heartbeatSentNanos < maxGapNanos())
                    && now - lastConfirmedSendNanos < heartbeatTimeout().toNanos();
        }
    }

    /**
     * Returns this coordinator's server identifier.
     *
     * @return the server ID used for heartbeat writes
     */
    public String serverId() {
        return serverId;
    }

    /**
     * INTERNAL framework seam — not an application contract and outside the maturity promise.
     *
     * <p>Returns the configuration this coordinator runs with, for a scheduler that must use the same
     * timings.
     *
     * @return the coordinator configuration
     */
    public JobCoordinatorConfig config() {
        return config;
    }
}
