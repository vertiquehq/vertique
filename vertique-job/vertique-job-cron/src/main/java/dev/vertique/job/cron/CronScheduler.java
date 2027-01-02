// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import dev.vertique.core.context.DeferredExecutionOrigin;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.extension.OrderedExtension;
import dev.vertique.core.util.UUIDV7;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobAttribution;
import dev.vertique.job.JobCoordinator;
import dev.vertique.job.JobCoordinatorConfig;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobInterceptor;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import dev.vertique.job.cron.admin.CronAdministration;
import dev.vertique.services.ServiceTargetResolver;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Manages timer-based scheduling for locally eligible {@link CronJobDefinition}s.
 *
 * <p>Each eligible job gets its own Vert.x timer that fires once at the computed next fire time. After
 * firing, the next timer is scheduled immediately, creating a self-rescheduling loop.
 *
 * <p>Concurrency is controlled at two levels:
 *
 * <ul>
 *   <li><b>Per-job overlap:</b> Controlled by each job's {@link OverlapPolicy}. With
 *       {@link OverlapPolicy#SKIP} (default), a job will not fire again if its previous execution
 *       is still in progress. With {@link OverlapPolicy#QUEUE_ONE}, one missed fire is queued and
 *       runs immediately after the current execution completes.
 *   <li><b>Global concurrency:</b> A configurable {@link #maxConcurrentJobs} limits the total
 *       number of concurrently executing jobs across all definitions. When the limit is reached,
 *       dispatches are queued and run as slots become available.
 * </ul>
 *
 * <p>{@link ExecutionMode#EVERY_INSTANCE} jobs fire independently on each eligible instance.
 * {@link ExecutionMode#SINGLE_INSTANCE} jobs use INSERT ON CONFLICT leader election via a
 * {@link CronRepository} — only one node per cluster executes the job per fire time. Jobs selected
 * for administration are elected through {@link CronRepository#admitManagedTick} instead. The same
 * admission reserves the job's cluster-wide ownership, which {@link SingleInstanceGuard} holds until
 * the execution's work has ended; while it is held, no other fire of the job is admitted on any node.
 *
 * <p>Persistence takes two repositories, provided together or not at all: a {@link JobRepository}
 * for execution records and a {@link CronRepository} for schedules, election and cron control.
 * In-memory-only operation (neither) is supported for EVERY_INSTANCE jobs with
 * {@code tracked=false}.
 *
 * <p>MDC context is populated in the dispatched {@link dev.vertique.core.eventbus.DispatchEnvelope} (restored
 * by {@link dev.vertique.services.dispatch.ServiceMethodInvoker} on the handler side) and also set
 * on the scheduler side around log-producing blocks for correlated logging.
 *
 * <p>Registered {@link JobInterceptor}s are invoked in ascending {@link JobInterceptor#priority()}
 * order around each dispatch: {@link JobInterceptor#onDispatch} before the event bus send and
 * {@link JobInterceptor#onComplete} after the reply is received.
 *
 * <p><b>Consumer timeout:</b> When {@code executionTimeoutMs} is positive, a local Vert.x timer
 * is set per execution. If the handler does not reply before the timeout fires, the execution is
 * marked {@link JobState#ABANDONED} and the concurrency slot is released. No DB heartbeats are
 * written — the timeout is purely local. Set to {@code 0} to disable.
 *
 * <p><b>Cooperative cancellation:</b> Each dispatched execution registers a consumer on the
 * event-bus address {@code job.cancel.<executionId>}. When a cancel message arrives (e.g. from
 * {@link dev.vertique.job.JobCoordinator#cancelExecution}), the
 * {@link dev.vertique.job.DefaultJobContext#isCancelled()} flag is set. Handlers should
 * periodically check this flag and exit gracefully.
 *
 * <p><b>Progress flush:</b> When {@code progressFlushIntervalMs} is positive and a repository is
 * available, a periodic timer writes {@link ProgressSnapshot} updates to the repository. Only
 * changed snapshots are flushed (change detection avoids redundant DB writes).
 *
 * <p><b>Job log flush:</b> Buffered {@link dev.vertique.job.JobLogger} entries are drained to the
 * repository through a per-execution {@link dev.vertique.job.JobLogFlusher} — on the same periodic
 * tick (there unconditionally, since log entries change independently of the progress snapshot)
 * and on every path that ends the execution: completion, timeout, and {@link #stop()}. The ending
 * sites use {@link dev.vertique.job.JobLogFlusher#drain()}, which awaits an outstanding write and
 * re-flushes while entries remain, because they have just cancelled the tick that would otherwise
 * have retried. Untracked fires never flush: they have no {@code job_executions} row for
 * {@code job_logs.execution_id} to reference.
 *
 * <p><b>Threading model:</b> This class must be used on a single Vert.x event loop context.
 * All timer callbacks, event bus handlers, and slot management operations assume single-threaded
 * execution. Concurrent data structures are used defensively but do not guarantee correctness
 * under multi-threaded access.
 */
@Slf4j
public class CronScheduler {

    /** Default maximum concurrent jobs across all definitions. */
    public static final int DEFAULT_MAX_CONCURRENT_JOBS = 10;

    /**
     * Maximum number of missed fires executed during misfire recovery with
     * {@link MisfirePolicy#FIRE_ALL}. Caps recovery to avoid overwhelming the system after a
     * prolonged outage. With {@link MisfirePolicy#FIRE_NOW}, only the last missed fire is executed
     * regardless of this limit.
     */
    public static final int MAX_MISFIRE_FIRES = 100;

    /** How long one missed fire waits for its job's in-flight guard on this node before the catch-up is abandoned. */
    private static final long RECOVERY_GUARD_WAIT_MS = 2_000L;

    /**
     * First delay between admission attempts of a missed fire whose job is owned by another execution in the cluster;
     * it doubles up to {@link #RECOVERY_BUSY_RETRY_MAX_MS}.
     */
    private static final long RECOVERY_BUSY_RETRY_MS = 100L;

    /** Upper bound of the delay between admission attempts of a missed fire against another owner. */
    private static final long RECOVERY_BUSY_RETRY_MAX_MS = 5_000L;

    /** Delay between checks of whether the work of an earlier run of a missed fire's job has ended on this node. */
    private static final long RECOVERY_UNSETTLED_POLL_MS = 100L;

    /** How long the election of a tick of a job outside administration may go unanswered. */
    private static final long ELECTION_DEADLINE_MS = 2_000L;

    private final Vertx vertx;
    private final int maxConcurrentJobs;

    /**
     * Optional repository for persistent execution tracking. {@code null} for in-memory-only
     * operation.
     */
    private final JobRepository repository;

    /**
     * Optional repository for schedules, SINGLE_INSTANCE leader election and cron control.
     * {@code null} exactly when {@link #repository} is.
     */
    private final CronRepository cronRepository;

    private final String nodeId;
    private final Set<ExecutionMode> enabledModes;
    private final ServiceTargetResolver serviceTargetResolver;
    private final List<CronJobDefinition> jobs = new ArrayList<>();
    private final Map<String, Long> activeTimers = new ConcurrentHashMap<>();

    /** Missed fires waiting for their job's in-flight guard; cancelled by {@link #stop()}. */
    private final Set<GuardWait> guardWaits = ConcurrentHashMap.newKeySet();

    /** Why a fire of a single-instance job was not admitted, for the reasons reported once per streak. */
    private enum Blocked {
        CLUSTER_OWNER("another execution owns the job"),
        MEMBERSHIP("this node's heartbeat is not confirmed or admission is temporarily unavailable"),
        LOCAL_WORK("the job is in flight on this node or an earlier run has not ended");

        private final String description;

        Blocked(String description) {
            this.description = description;
        }
    }

    /** One job's run of refusals for one reason. A dropped timer tick and a deferred missed fire are tracked apart. */
    private record Streak(String jobId, boolean catchUp, Blocked reason) {}

    /** Streaks that have already logged their {@code WARN}; an entry is removed by what ends its streak. */
    private final Set<Streak> reportedStreaks = ConcurrentHashMap.newKeySet();

    private LongSupplier nanoTime = System::nanoTime;

    /**
     * Won nominal ticks that have not started dispatching yet, by execution id. If {@link #stop()} discards them their
     * reservations are revoked, and those of selected jobs are reported.
     */
    private final Map<UUID, JobExecution> undispatchedWinners = new ConcurrentHashMap<>();

    /**
     * Job ids that have already logged a target-resolution failure at {@code ERROR}; cleared on the
     * job's next successful resolution.
     *
     * <p>Exists to bound log volume. A resolution failure is usually <em>permanent</em>, not
     * transient — the built-in resolver snapshots its index at construction, so a target id that
     * misses at startup misses for the process lifetime — and the scheduler deliberately retries
     * every tick. Without this, one mistyped target on a one-second cron writes an ERROR plus a
     * stack trace every second, indefinitely, on every node: enough to fill a log volume and to
     * bury genuine security events in the same stream. First failure per job logs at {@code ERROR}
     * with the cause; subsequent ones drop to {@code DEBUG} until the target resolves again.
     */
    private final Set<String> resolutionFailureLogged = ConcurrentHashMap.newKeySet();

    // --- Helpers ---

    private final CronConcurrencyManager concurrency;
    private final CronJobDispatcher dispatcher;

    /**
     * Computes each tick's nominal fire instant and real timer delay. Always
     * {@link SystemCronTickPlanner} in production; the package-private constructor lets tests inject
     * a compressed planner so the real timer loop runs without the whole-second alignment floor.
     */
    private final CronTickPlanner tickPlanner;

    /** Misfire recovery helper; {@code null} when no repository is available. */
    private final CronMisfireRecovery misfireRecovery;

    private volatile boolean running;

    /** Outcome of the current start; a repeated {@link #start()} shares it while the scheduler is running. */
    private Future<Void> startup = Future.succeededFuture();

    /**
     * Identifies the current start-to-stop lifecycle; advanced by every effective {@link #start()} and every
     * {@link #stop()}. Timers, misfire recovery and repository continuations capture it and do nothing
     * once it has moved on: their definitions are stale and {@link #stop()} has already reset their guards.
     */
    private final AtomicLong generation = new AtomicLong();

    /**
     * The context of the current lifecycle, captured by {@link #start()}. Ordinary election and recovery answers can
     * arrive on any context and are handled on this one.
     */
    private Context owner;

    /** Administration of selected jobs; {@code null} unless enabled before {@link #start()}. */
    private ManagedCronControl management;

    /** Coordinator wiring for ownership recovery; {@code null} unless enabled before {@link #start()}. */
    private OwnershipRecovery ownershipRecovery;

    /** Unregisters the current start's heartbeat listener; {@code null} while none is registered. */
    private Runnable heartbeatRegistration;

    private record OwnershipRecovery(
            Function<Runnable, Runnable> heartbeats,
            boolean coordinatorEnabled,
            long clusterBusyWaitMs,
            BooleanSupplier ready) {}

    /**
     * Creates a cron scheduler that stamps the given node identity as {@code locked_by} on the executions
     * this scheduler persists.
     *
     * <p>Pass the value the node's {@link dev.vertique.job.JobCoordinator} heartbeats under (the
     * {@link dev.vertique.job.JobNodeId} binding), so that a surviving node's coordinator finds this
     * node's tracked cron executions when this node dies; {@code CronModule} and
     * {@code CronPersistenceModule} do.
     *
     * @param vertx                   the Vert.x instance for timer management and event bus dispatch
     * @param interceptors            the set of job interceptors to invoke around each dispatch
     * @param repository              job repository for persistent execution tracking; {@code null}
     *                                together with {@code cronRepository} for in-memory mode
     * @param cronRepository          cron repository for schedules, SINGLE_INSTANCE leader election
     *                                and cron control; {@code null} together with {@code repository}
     *                                for in-memory mode
     * @param serviceTargetResolver   resolver for translating stable service target ids to runtime
     *                                event bus addresses, once per admitted fire
     * @param eventBusClient          the event bus client for dispatch protocol sends
     * @param maxConcurrentJobs       the maximum number of jobs that can execute concurrently;
     *                                must be positive
     * @param executionTimeoutMs      per-execution timeout in milliseconds; {@code 0} disables
     * @param progressFlushIntervalMs interval in milliseconds for flushing progress snapshots;
     *                                {@code 0} disables
     * @param envelopeBuilder         envelope builder used to construct outgoing job-dispatch
     * envelopes through the context substrate
     * @param nodeId                  this node's identity; must not be {@code null} or blank
     * @throws IllegalArgumentException if {@code nodeId} is {@code null} or blank, or if only one of
     *     {@code repository} and {@code cronRepository} is given
     */
    public CronScheduler(
            Vertx vertx,
            Set<JobInterceptor> interceptors,
            JobRepository repository,
            CronRepository cronRepository,
            ServiceTargetResolver serviceTargetResolver,
            EventBusClient eventBusClient,
            int maxConcurrentJobs,
            long executionTimeoutMs,
            long progressFlushIntervalMs,
            dev.vertique.context.DispatchEnvelopeBuilder envelopeBuilder,
            String nodeId) {
        this(
                vertx,
                interceptors,
                repository,
                cronRepository,
                serviceTargetResolver,
                eventBusClient,
                maxConcurrentJobs,
                executionTimeoutMs,
                progressFlushIntervalMs,
                envelopeBuilder,
                new SystemCronTickPlanner(),
                nodeId);
    }

    /**
     * INTERNAL framework seam for the cron modules to select local execution modes.
     * Registration, validation and shared management still cover every definition.
     */
    public CronScheduler(
            Vertx vertx,
            Set<JobInterceptor> interceptors,
            JobRepository repository,
            CronRepository cronRepository,
            ServiceTargetResolver serviceTargetResolver,
            EventBusClient eventBusClient,
            int maxConcurrentJobs,
            long executionTimeoutMs,
            long progressFlushIntervalMs,
            dev.vertique.context.DispatchEnvelopeBuilder envelopeBuilder,
            String nodeId,
            Set<ExecutionMode> enabledModes) {
        this(
                vertx,
                interceptors,
                repository,
                cronRepository,
                serviceTargetResolver,
                eventBusClient,
                maxConcurrentJobs,
                executionTimeoutMs,
                progressFlushIntervalMs,
                envelopeBuilder,
                new SystemCronTickPlanner(),
                nodeId,
                enabledModes);
    }

    /**
     * Test seam constructor: the public full constructor's parameter list with the
     * {@link CronTickPlanner} inserted before the node identity.
     *
     * <p>Package-private on purpose — the planner is an internal collaborator, not configuration.
     * Production always uses {@link SystemCronTickPlanner}, wired by the public constructor; tests
     * inject a compressed planner so the scheduler's real timer loop runs without the whole-second
     * alignment floor of the underlying {@link CronExpression}.
     *
     * @param vertx                   the Vert.x instance for timer management and event bus dispatch
     * @param interceptors            the set of job interceptors to invoke around each dispatch
     * @param repository              job repository for persistent execution tracking; {@code null}
     *                                together with {@code cronRepository} for in-memory mode
     * @param cronRepository          cron repository for schedules, SINGLE_INSTANCE leader election
     *                                and cron control; {@code null} together with {@code repository}
     *                                for in-memory mode
     * @param serviceTargetResolver   resolver for translating stable service target ids to runtime
     *                                event bus addresses, once per admitted fire
     * @param eventBusClient          the event bus client for dispatch protocol sends
     * @param maxConcurrentJobs       the maximum number of jobs that can execute concurrently;
     *                                must be positive
     * @param executionTimeoutMs      per-execution timeout in milliseconds; {@code 0} disables
     * @param progressFlushIntervalMs interval in milliseconds for flushing progress snapshots;
     *                                {@code 0} disables
     * @param envelopeBuilder         envelope builder used to construct outgoing job-dispatch
     * envelopes through the context substrate
     * @param tickPlanner             planner computing each tick's nominal fire instant and real
     *                                timer delay; must not be {@code null}
     * @param nodeId                  this node's identity; must not be {@code null} or blank
     */
    CronScheduler(
            Vertx vertx,
            Set<JobInterceptor> interceptors,
            JobRepository repository,
            CronRepository cronRepository,
            ServiceTargetResolver serviceTargetResolver,
            EventBusClient eventBusClient,
            int maxConcurrentJobs,
            long executionTimeoutMs,
            long progressFlushIntervalMs,
            dev.vertique.context.DispatchEnvelopeBuilder envelopeBuilder,
            CronTickPlanner tickPlanner,
            String nodeId) {
        this(
                vertx,
                interceptors,
                repository,
                cronRepository,
                serviceTargetResolver,
                eventBusClient,
                maxConcurrentJobs,
                executionTimeoutMs,
                progressFlushIntervalMs,
                envelopeBuilder,
                tickPlanner,
                nodeId,
                EnumSet.allOf(ExecutionMode.class));
    }

    private CronScheduler(
            Vertx vertx,
            Set<JobInterceptor> interceptors,
            JobRepository repository,
            CronRepository cronRepository,
            ServiceTargetResolver serviceTargetResolver,
            EventBusClient eventBusClient,
            int maxConcurrentJobs,
            long executionTimeoutMs,
            long progressFlushIntervalMs,
            dev.vertique.context.DispatchEnvelopeBuilder envelopeBuilder,
            CronTickPlanner tickPlanner,
            String nodeId,
            Set<ExecutionMode> enabledModes) {
        if (maxConcurrentJobs <= 0) {
            throw new IllegalArgumentException("maxConcurrentJobs must be positive, got: " + maxConcurrentJobs);
        }
        java.util.Objects.requireNonNull(envelopeBuilder, "envelopeBuilder must not be null");
        this.tickPlanner = java.util.Objects.requireNonNull(tickPlanner, "tickPlanner must not be null");
        this.vertx = vertx;
        this.maxConcurrentJobs = maxConcurrentJobs;
        if ((repository == null) != (cronRepository == null)) {
            throw new IllegalArgumentException(
                    "JobRepository and CronRepository must be provided together, or neither for in-memory scheduling");
        }
        this.repository = repository;
        this.cronRepository = cronRepository;
        this.serviceTargetResolver = serviceTargetResolver;
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be null or blank");
        }
        this.nodeId = nodeId;
        this.enabledModes = Set.copyOf(enabledModes);
        List<JobInterceptor> sortedInterceptors =
                interceptors.stream().sorted(OrderedExtension.comparator()).toList();
        this.concurrency = new CronConcurrencyManager(maxConcurrentJobs);
        this.dispatcher = new CronJobDispatcher(
                vertx,
                eventBusClient,
                repository,
                cronRepository,
                sortedInterceptors,
                executionTimeoutMs,
                progressFlushIntervalMs,
                nodeId,
                envelopeBuilder);
        this.misfireRecovery = (cronRepository != null) ? new CronMisfireRecovery(cronRepository) : null;
    }

    /**
     * INTERNAL framework seam — enables administration of the selected jobs on this scheduler. The Dagger cron
     * modules call it when {@code CronAdministrationModule} is included.
     *
     * <p>From the next {@link #start()} on, every timer and misfire admission of a selected job passes through the
     * job's control state in the {@link CronRepository}, and {@link #start()} fails without arming any timer if a selection cannot be honored.
     *
     * @param settings the selections
     * @throws IllegalStateException if the scheduler is running or administration is already enabled
     */
    public void enableAdministration(CronManagement settings) {
        enableAdministration(settings, System::nanoTime);
    }

    /** Test seam: {@link #enableAdministration(CronManagement)} with the clock admission deadlines are measured on. */
    void enableAdministration(CronManagement settings, LongSupplier nanoTime) {
        if (running || management != null) {
            throw new IllegalStateException("Cron administration must be enabled once, before the scheduler starts");
        }
        management = new ManagedCronControl(this, vertx, cronRepository, settings, nanoTime);
        this.nanoTime = nanoTime;
    }

    /**
     * INTERNAL framework seam — connects this scheduler's {@link ExecutionMode#SINGLE_INSTANCE} jobs to the node's
     * {@link JobCoordinator}, whose dead-node recovery frees the jobs a dead node owned. {@code CronPersistenceModule}
     * calls it; an application that constructs the scheduler itself calls it once, before {@link #start()}.
     *
     * <p>This is required for {@code SINGLE_INSTANCE} jobs: {@link #start()} fails without arming any timer if one is
     * registered and recovery was not enabled or the coordinator is disabled, because nothing would free the job of a
     * dead node. {@code EVERY_INSTANCE} jobs do not need it.
     *
     * <p>Once enabled:
     * <ul>
     *   <li>The ownership of every admitted run is tracked by the coordinator until the run owes the store nothing
     *       more, also while this scheduler is stopped. A node heartbeat that finds a run no longer owns its job marks
     *       the run's {@link dev.vertique.job.JobContext} cancelled, and the run can no longer enter its handler. A
     *       heartbeat also releases the ownership of a run that has ended and whose own release is overdue.</li>
     *   <li>A missed fire whose job is owned by another execution is retried long enough for a dead owner to be
     *       detected: the configured heartbeat timeout plus two scan intervals (two minutes with the default
     *       configuration).</li>
     * </ul>
     *
     * @param coordinator the node's coordinator, heartbeating under this scheduler's node identity; its own
     *                    configuration supplies the enabled flag and the recovery timings
     * @throws IllegalArgumentException if the coordinator heartbeats under another node identity
     * @throws IllegalStateException if the scheduler is running or ownership recovery is already enabled
     */
    public void enableOwnershipRecovery(JobCoordinator coordinator) {
        java.util.Objects.requireNonNull(coordinator, "coordinator must not be null");
        if (!nodeId.equals(coordinator.serverId())) {
            throw new IllegalArgumentException(
                    "The job coordinator heartbeats as node '" + forLog(coordinator.serverId())
                            + "' but this cron scheduler runs as node '" + forLog(nodeId)
                            + "'; dead-node recovery needs both to use the same node identity");
        }
        JobCoordinatorConfig config = coordinator.config();
        enableOwnershipRecovery(
                coordinator::onHeartbeat,
                coordinator::trackCronOwner,
                config.enabled(),
                clusterBusyWaitMs(config),
                coordinator::hasFreshHeartbeat);
    }

    /**
     * Test seam: {@link #enableOwnershipRecovery(JobCoordinator)} with the heartbeat source and
     * the cluster-wide wait given directly. {@code heartbeats} registers a listener and returns its unregistration.
     */
    void enableOwnershipRecovery(
            Function<Runnable, Runnable> heartbeats, boolean coordinatorEnabled, long clusterBusyWaitMs) {
        enableOwnershipRecovery(
                heartbeats,
                (jobId, executionId, releaseDue, missing) -> () -> {},
                coordinatorEnabled,
                clusterBusyWaitMs);
    }

    /** Test seam: as above, with the registration of ownership tokens given directly. */
    void enableOwnershipRecovery(
            Function<Runnable, Runnable> heartbeats,
            CronJobDispatcher.OwnerTracking tracking,
            boolean coordinatorEnabled,
            long clusterBusyWaitMs) {
        enableOwnershipRecovery(heartbeats, tracking, coordinatorEnabled, clusterBusyWaitMs, () -> true);
    }

    private void enableOwnershipRecovery(
            Function<Runnable, Runnable> heartbeats,
            CronJobDispatcher.OwnerTracking tracking,
            boolean coordinatorEnabled,
            long clusterBusyWaitMs,
            BooleanSupplier ready) {
        if (running || ownershipRecovery != null) {
            throw new IllegalStateException(
                    "Cron ownership recovery must be enabled once, before the scheduler starts");
        }
        ownershipRecovery = new OwnershipRecovery(heartbeats, coordinatorEnabled, clusterBusyWaitMs, ready);
        dispatcher.trackOwnersWith(tracking);
    }

    static long clusterBusyWaitMs(JobCoordinatorConfig config) {
        return config.nodeHeartbeatTimeoutMs() + 2 * config.scanIntervalMs();
    }

    /**
     * Returns the administration API for the jobs selected on this scheduler. It answers while the scheduler is
     * running and reports unavailable otherwise.
     *
     * @return the administration API
     * @throws IllegalStateException if administration was not enabled
     */
    public CronAdministration administration() {
        if (management == null) {
            throw new IllegalStateException("Cron administration is not enabled on this scheduler");
        }
        return management;
    }

    /**
     * Registers a cron job definition. Must be called before {@link #start()}.
     *
     * <p>Validates that:
     * <ul>
     *   <li>{@link ExecutionMode#SINGLE_INSTANCE} jobs require the repositories</li>
     *   <li>{@link ExecutionMode#SINGLE_INSTANCE} jobs require {@link OverlapPolicy#SKIP}</li>
     *   <li>A per-job {@link CronJobDefinition#executionTimeoutMs() execution timeout} requires the
     *       repositories</li>
     *   <li>Tracked jobs without a repository log a warning (tracking is best-effort)</li>
     * </ul>
     *
     * <p>Idempotent by {@link CronJobDefinition#id() id}: a second call with an already-registered
     * id is dropped with a {@code WARN}. This protects against the lifecycle verticle calling
     * {@link CronJobRegistrar#scan()} on every deploy and against any legacy app code that still
     * calls {@code scan()}/{@code start()} manually after the auto-deployment landed — without
     * idempotency every job would fire 2× per tick on those upgrade paths.
     *
     * @param job the cron job definition to register
     * @throws IllegalArgumentException if the definition violates scheduling constraints
     */
    public void register(CronJobDefinition job) {
        if (job.mode() == ExecutionMode.SINGLE_INSTANCE && repository == null) {
            throw new IllegalArgumentException(
                    "SINGLE_INSTANCE requires JobRepository and CronRepository for cron job '" + job.id() + "'");
        }
        if (job.mode() == ExecutionMode.SINGLE_INSTANCE && job.overlapPolicy() != OverlapPolicy.SKIP) {
            throw new IllegalArgumentException(
                    "SINGLE_INSTANCE requires SKIP overlap policy for cron job '" + job.id() + "'");
        }
        if (job.executionTimeoutMs() != null && repository == null) {
            throw new IllegalArgumentException("cron.jobs." + job.id()
                    + ".executionTimeoutMs requires JobRepository and CronRepository; in-memory cron does not"
                    + " support a per-job execution timeout");
        }
        if (job.tracked() && repository == null) {
            log.warn(
                    "Cron job '{}' has tracked=true but no JobRepository is bound — "
                            + "executions will not be persisted",
                    job.id());
        }
        for (CronJobDefinition existing : jobs) {
            if (existing.id().equals(job.id())) {
                log.warn(
                        "Cron job '{}' is already registered — second register() call dropped"
                                + " (likely a duplicate scan() invocation; the auto-deployed lifecycle"
                                + " verticle already calls scan() on every deploy)",
                        job.id());
                return;
            }
        }
        jobs.add(job);
        log.debug(
                "Registered cron job '{}' with expression '{}' mode={} overlapPolicy={} tracked={}",
                job.id(),
                job.cronExpression().expression(),
                job.mode(),
                job.overlapPolicy(),
                job.tracked());
    }

    /**
     * Starts the scheduler by setting up the initial timer for each locally eligible job and running
     * misfire recovery for eligible jobs.
     *
     * <p>Misfire recovery is fire-and-forget: it loads {@code last_fired_at} (for a selected job,
     * together with its control state) from the {@link CronRepository} for each {@link ExecutionMode#SINGLE_INSTANCE} job whose {@link MisfirePolicy} is not
     * {@link MisfirePolicy#SKIP}, then fires any missed ticks according to the policy. Failures
     * in misfire recovery are logged as warnings but do not prevent the scheduler from starting —
     * this includes synchronous throws from a misbehaving {@link CronRepository} (e.g. NPE,
     * {@code IllegalStateException} from a closed pool), which would otherwise escape {@code start()}
     * unwrapped and bypass the lifecycle verticle's failed-future rollback. A missed fire whose job is
     * already running on this node waits briefly for that run to end, or the job's catch-up is abandoned.
     *
     * <p>Idempotent: a second {@code start()} with no intervening {@link #stop()} is dropped with
     * a {@code WARN}. Without this guard, the second iteration of {@code jobs} would arm a fresh
     * timer per job and overwrite the previous {@code activeTimers} entry, orphaning the prior
     * timer and doubling every job's fires per tick.
     *
     * <p>With administration enabled, the selections are validated and their schedule rows initialized as managed
     * before any timer is armed or recovery runs; a failure fails the returned future and leaves the scheduler
     * stopped. A repeated {@code start()} during that initialization returns the same pending future.
     *
     * @return a future that succeeds once timers are set; immediately unless administration is enabled
     */
    public Future<Void> start() {
        if (running) {
            log.warn("CronScheduler.start() called while already running — dropped (no-op)");
            return startup;
        }
        if (ownershipRecovery == null || !ownershipRecovery.coordinatorEnabled()) {
            String cause = ownershipRecovery == null
                    ? "enableOwnershipRecovery was not called on this scheduler"
                    : "job.coordinator.enabled is false";
            List<String> violations = jobs.stream()
                    .filter(job -> job.mode() == ExecutionMode.SINGLE_INSTANCE)
                    .map(job -> "Cron job '" + forLog(job.id()) + "' uses SINGLE_INSTANCE mode, which requires the job"
                            + " coordinator (" + cause + ")")
                    .toList();
            if (!violations.isEmpty()) {
                return Future.failedFuture(new CronRegistrationException(violations));
            }
        }
        running = true;
        long started = generation.incrementAndGet();
        owner = vertx.getOrCreateContext();
        if (management == null) {
            startup = Future.succeededFuture();
            armAndRecover();
            return startup;
        }
        // Published before it can settle, so a repeated start() never observes the previous outcome.
        Promise<Void> outcome = Promise.promise();
        startup = outcome.future();
        management
                .open(List.copyOf(jobs))
                .compose(v -> {
                    if (!isCurrent(started)) {
                        return Future.<Void>failedFuture(
                                new IllegalStateException("CronScheduler was stopped while it was starting"));
                    }
                    armAndRecover();
                    return Future.<Void>succeededFuture();
                })
                .onFailure(err -> {
                    if (generation.get() == started) {
                        running = false;
                    }
                })
                .onComplete(outcome);
        return outcome.future();
    }

    private boolean isCurrent(long lifecycle) {
        return running && generation.get() == lifecycle;
    }

    /** A retained database marker alone is insufficient to start new work after a pause. */
    boolean canAdmit() {
        return ownershipRecovery != null && ownershipRecovery.ready().getAsBoolean();
    }

    boolean isLocallyEligible(CronJobDefinition job) {
        return enabledModes.contains(job.mode());
    }

    private void armAndRecover() {
        List<CronJobDefinition> eligible =
                jobs.stream().filter(this::isLocallyEligible).toList();
        long lifecycle = generation.get();
        // Register before testing readiness so a racing first confirmation cannot be missed.
        var catchUpStarted = new AtomicBoolean();
        Runnable catchUp = () -> {
            if (!eligible.isEmpty() && canAdmit() && catchUpStarted.compareAndSet(false, true)) {
                recoverMissed(lifecycle, eligible);
            }
        };
        if (!eligible.isEmpty() && ownershipRecovery != null && ownershipRecovery.coordinatorEnabled()) {
            // Heartbeats arrive on the coordinator's context; scheduler state is only touched on this one.
            Context context = owner;
            heartbeatRegistration = ownershipRecovery
                    .heartbeats()
                    .apply(() -> context.runOnContext(ignored -> {
                        if (isCurrent(lifecycle)) {
                            catchUp.run();
                        }
                    }));
        }
        for (CronJobDefinition job : eligible) {
            scheduleNext(lifecycle, job, null);
        }
        catchUp.run();
        log.info(
                "CronScheduler started on node {} with {} job(s), maxConcurrent={}",
                forLog(nodeId),
                jobs.size(),
                maxConcurrentJobs);
    }

    private void recoverMissed(long lifecycle, List<CronJobDefinition> eligible) {
        if (misfireRecovery != null) {
            try {
                misfireRecovery.recover(
                        eligible,
                        (job, scheduledAt) -> fireMissed(lifecycle, job, scheduledAt),
                        this::recoverAfter,
                        () -> isCurrent(lifecycle));
            } catch (Exception e) {
                // Documented contract: misfire recovery failures must not block startup. Async
                // failures already bottom out in onFailure handlers; catch sync throws here so
                // they don't escape start() and bypass the lifecycle verticle's rollback path.
                log.warn("Misfire recovery failed synchronously — skipping (jobs are still scheduled)", e);
            }
        }
    }

    private Future<Optional<Instant>> recoverAfter(CronJobDefinition job) {
        if (management != null && management.isSelected(job.id())) {
            return management.recoverAfter(job);
        }
        // Handed over before recovery looks at the answer, so its lifecycle check and its fires run on the owner.
        Context context = owner;
        Promise<Optional<Instant>> handled = Promise.promise();
        misfireRecovery.lastFiredAt(job).onComplete(ar -> onContext(context, () -> settle(handled, ar)));
        return handled.future();
    }

    private static void onContext(Context context, Runnable action) {
        if (Vertx.currentContext() == context) {
            action.run();
        } else {
            context.runOnContext(ignored -> action.run());
        }
    }

    private static <T> void settle(Promise<T> promise, AsyncResult<T> result) {
        if (result.succeeded()) {
            promise.complete(result.result());
        } else {
            promise.fail(result.cause());
        }
    }

    /**
     * Fires one missed tick of misfire recovery. While the job's in-flight guard is free this is exactly
     * {@link #fire}. Otherwise the tick waits for the guard to be released, for at most
     * {@link #RECOVERY_GUARD_WAIT_MS}, instead of being skipped like a timer tick.
     */
    private Future<Void> fireMissed(long lifecycle, CronJobDefinition job, Instant scheduledAt) {
        if (!isCurrent(lifecycle)) {
            return Future.succeededFuture();
        }
        Optional<Future<Void>> attempt = tryFireSingleInstance(lifecycle, job, scheduledAt, true);
        if (attempt.isEmpty()) {
            return new GuardWait(lifecycle, job, scheduledAt).start();
        }
        return attempt.get().recover(err -> {
            if (err instanceof AdmissionDeferredException deferred) {
                reportDeferred(lifecycle, job, deferred);
                return new GuardWait(lifecycle, job, scheduledAt).startAfterClusterBusy();
            }
            return Future.failedFuture(err);
        });
    }

    private void reportDeferred(long lifecycle, CronJobDefinition job, AdmissionDeferredException deferred) {
        if (isCurrent(lifecycle) && reportedStreaks.add(new Streak(job.id(), true, deferred.reason))) {
            log.warn(
                    "SINGLE_INSTANCE cron '{}' catch-up fire deferred on node {} because {}",
                    forLog(job.id()),
                    forLog(nodeId),
                    deferred.reason.description);
        }
    }

    private void reportSkippedTick(long lifecycle, CronJobDefinition job, Blocked reason) {
        if (isCurrent(lifecycle) && reportedStreaks.add(new Streak(job.id(), false, reason))) {
            log.warn(
                    "SINGLE_INSTANCE cron '{}' tick skipped on node {} because {}",
                    forLog(job.id()),
                    forLog(nodeId),
                    reason.description);
        }
    }

    private void endStreak(CronJobDefinition job, boolean catchUp, Blocked reason) {
        reportedStreaks.remove(new Streak(job.id(), catchUp, reason));
    }

    /**
     * Cluster contention and unconfirmed local membership both leave nothing written for the fire. They defer a missed
     * fire; a live tick is skipped.
     */
    private static final class AdmissionDeferredException extends RuntimeException {
        private final Blocked reason;

        private AdmissionDeferredException(Blocked reason) {
            super("Cron admission is temporarily unavailable", null, false, false);
            this.reason = reason;
        }
    }

    /**
     * One missed tick waiting until it can be admitted: for its job's in-flight guard on this node, woken by the
     * guard's release, for the work of an earlier run to end, by polling, or for the job's cluster-wide ownership, by
     * retrying the admission. A wait for another owner lasts up to the cluster-wide wait, measured from the first
     * refusal. Each wait for this node keeps the short deadline, cut to what is left of the cluster-wide wait once
     * another owner was seen. Every retry goes through a fresh admission. On expiry, or when the scheduler stops, the returned
     * future ends the job's remaining catch-up. The deadline does not apply to an execution that was admitted.
     */
    private final class GuardWait {
        private final long lifecycle;
        private final CronJobDefinition job;
        private final Instant scheduledAt;
        private long startedNanos = nanoTime.getAsLong();
        private long limitMs = RECOVERY_GUARD_WAIT_MS;
        private long retryDelayMs = RECOVERY_BUSY_RETRY_MS;
        private boolean clusterBusy;
        private long clusterStartedNanos;
        private boolean waitingLocally;
        private final Context context = vertx.getOrCreateContext();
        private final Promise<Void> outcome = Promise.promise();
        private long timerId;
        private long retryTimerId = -1L;
        private boolean attempting;
        private boolean ended;

        private GuardWait(long lifecycle, CronJobDefinition job, Instant scheduledAt) {
            this.lifecycle = lifecycle;
            this.job = job;
            this.scheduledAt = scheduledAt;
        }

        private Future<Void> start() {
            arm();
            awaitRelease();
            return outcome.future();
        }

        private Future<Void> startAfterClusterBusy() {
            arm();
            if (isCurrent(lifecycle)) {
                clusterBusy();
                retryLater();
            } else {
                cancel();
            }
            return outcome.future();
        }

        private void arm() {
            guardWaits.add(this);
            // Raw timer: deadline bound to this one missed fire's wait, cancelled when the wait ends and on stop().
            timerId = vertx.setTimer(limitMs, id -> expire());
        }

        /** Replaces the deadline with {@code ms} counted from {@code fromNanos}. */
        private void limit(long fromNanos, long ms) {
            startedNanos = fromNanos;
            limitMs = ms;
            vertx.cancelTimer(timerId);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - fromNanos);
            timerId = vertx.setTimer(Math.max(1L, ms - elapsedMs), id -> expire());
        }

        private void clusterBusy() {
            if (!clusterBusy) {
                clusterBusy = true;
                clusterStartedNanos = nanoTime.getAsLong();
            }
            waitingLocally = false;
            limit(clusterStartedNanos, ownershipRecovery.clusterBusyWaitMs());
        }

        private void awaitRelease() {
            if (clusterBusy && !waitingLocally) {
                waitingLocally = true;
                long now = nanoTime.getAsLong();
                long remainingMs = ownershipRecovery.clusterBusyWaitMs()
                        - TimeUnit.NANOSECONDS.toMillis(now - clusterStartedNanos);
                limit(now, Math.min(RECOVERY_GUARD_WAIT_MS, Math.max(0L, remainingMs)));
            }
            if (dispatcher.unsettledWork(job.id()) != null) {
                // Polled: the work may never end, and a completion listener on it could not be detached when this
                // wait expires or the scheduler stops. Polling neither moves the deadline nor advances the backoff.
                retryAfter(RECOVERY_UNSETTLED_POLL_MS);
            } else {
                // The listener runs inside the releasing call, which still has its slot to release, so hop off the
                // stack.
                concurrency.onRelease(job.id(), () -> context.runOnContext(ignored -> retry()));
            }
        }

        private void retryLater() {
            long delayMs = retryDelayMs;
            retryDelayMs = Math.min(delayMs * 2, RECOVERY_BUSY_RETRY_MAX_MS);
            retryAfter(delayMs);
        }

        private void retryAfter(long delayMs) {
            if (retryTimerId != -1L) {
                vertx.cancelTimer(retryTimerId);
            }
            // Raw timer: next attempt of this one missed fire's admission, cancelled when the wait ends and on stop().
            retryTimerId = vertx.setTimer(delayMs, id -> {
                retryTimerId = -1L;
                retry();
            });
        }

        private boolean deadlinePassed() {
            return nanoTime.getAsLong() - startedNanos >= TimeUnit.MILLISECONDS.toNanos(limitMs);
        }

        private void retry() {
            if (ended || attempting) {
                return;
            }
            if (!isCurrent(lifecycle)) {
                cancel();
                return;
            }
            if (deadlinePassed()) {
                expire();
                return;
            }
            try {
                var attempt = tryFireSingleInstance(lifecycle, job, scheduledAt, true);
                if (attempt.isEmpty()) {
                    awaitRelease();
                    return;
                }
                attempting = true;
                attempt.get().onComplete(this::attemptEnded);
            } catch (RuntimeException e) {
                end();
                outcome.tryFail(e);
            }
        }

        private void attemptEnded(AsyncResult<Void> result) {
            attempting = false;
            if (ended) {
                return;
            }
            if (result.failed() && result.cause() instanceof AdmissionDeferredException deferred) {
                if (!isCurrent(lifecycle)) {
                    cancel();
                    return;
                }
                reportDeferred(lifecycle, job, deferred);
                clusterBusy();
                if (deadlinePassed()) {
                    expire();
                } else {
                    retryLater();
                }
                return;
            }
            end();
            if (result.succeeded()) {
                outcome.tryComplete();
            } else {
                outcome.tryFail(result.cause());
            }
        }

        private void expire() {
            // An attempt in flight decides for itself: it either was admitted or comes back busy past the deadline.
            if (ended || attempting) {
                return;
            }
            end();
            if (isCurrent(lifecycle)) {
                log.warn(
                        "Cron job '{}' misfire catch-up abandoned — the job was still busy locally or in the"
                                + " cluster, or membership was unavailable after {}ms (missed fire {}); its remaining missed fires are not recovered",
                        forLog(job.id()),
                        limitMs,
                        scheduledAt);
            }
            outcome.tryFail(new CronMisfireRecovery.CatchUpAbandonedException());
        }

        private void cancel() {
            if (ended) {
                return;
            }
            end();
            outcome.tryFail(new CronMisfireRecovery.CatchUpAbandonedException());
        }

        private void end() {
            ended = true;
            vertx.cancelTimer(timerId);
            if (retryTimerId != -1L) {
                vertx.cancelTimer(retryTimerId);
            }
            guardWaits.remove(this);
            concurrency.cancelOnRelease(job.id());
        }
    }

    /**
     * Stops the scheduler by cancelling all active timers, clearing the registered job set,
     * cleaning up per-execution resources, and taking a final cutoff snapshot of each in-flight
     * execution's job logs.
     *
     * <p>Cancels all job schedule timers, discards queued dispatches, keeps only completion consumers
     * needed for ownership release, and cancels any per-execution timeout timers, progress-flush timers,
     * and cancel consumers. Cancels missed fires that wait for their job's in-flight guard, and logs the won
     * ticks of selected jobs that are discarded before dispatch. Also clears {@code jobs} so a subsequent re-registration cycle
     * (e.g. after the lifecycle verticle is undeployed and redeployed) starts from a clean
     * slate rather than colliding with the previous registrations.
     *
     * <p><b>The shutdown log flush is a cutoff snapshot, not a final flush.</b> In-flight
     * executions are not interrupted, so a handler may keep logging after its buffer is drained;
     * those later entries are lost. The snapshot bounds what a graceful shutdown loses — it does
     * not eliminate loss.
     *
     * <p>Alongside the log drain, wait up to two seconds in total for outstanding single-instance
     * replies and releases. An unsettled owner remains protected after this wait.
     *
     * @return a future that succeeds when both bounded drains have finished
     */
    public Future<Void> stop() {
        running = false;
        generation.incrementAndGet();
        Runnable registration = heartbeatRegistration;
        heartbeatRegistration = null;
        if (registration != null) {
            registration.run();
        }
        // First, so no admission or late repository answer can dispatch or release a guard while the rest is torn down.
        if (management != null) {
            management.close();
        }
        activeTimers.forEach((id, timerId) -> {
            vertx.cancelTimer(timerId);
            log.debug("Cancelled timer for cron job '{}'", id);
        });
        activeTimers.clear();
        List.copyOf(guardWaits).forEach(GuardWait::cancel);
        concurrency.drainQueue();
        undispatchedWinners.values().forEach(winner -> {
            SingleInstanceGuard.revoke(cronRepository, winner.jobId(), winner.id());
            if (management != null && management.isSelected(winner.jobId())) {
                logNotDispatched(winner, "admitted-discarded-on-stop");
            }
        });
        undispatchedWinners.clear();
        reportedStreaks.clear();
        Future<Void> cutoffFlushes = dispatcher.shutdown();
        concurrency.reset();
        jobs.clear();
        // Clear alongside `jobs` for the same reason: a redeploy of the lifecycle verticle
        // re-registers from scratch, and a retained entry would demote the first resolution failure
        // of the new cycle to DEBUG, losing the ERROR an operator needs to see.
        resolutionFailureLogged.clear();
        return cutoffFlushes.onComplete(ar -> log.info("CronScheduler stopped"));
    }

    /**
     * Returns the number of registered cron job definitions.
     *
     * @return the registered job count
     */
    public int registeredJobCount() {
        return jobs.size();
    }

    // --- Internal scheduling ---

    /**
     * Schedules the next timer for the given job based on its cron expression.
     *
     * <p>A planning failure is caught, logged, and the job is <em>not</em> rescheduled — the same
     * contract this method has always had for a throwing {@link CronExpression}.
     *
     * @param lifecycle           the lifecycle generation the timer belongs to
     * @param job                 the cron job to schedule
     * @param previousScheduledAt the nominal fire instant of the tick this call re-arms after, or
     *                            {@code null} when called from {@link #start()}
     */
    private void scheduleNext(long lifecycle, CronJobDefinition job, @Nullable Instant previousScheduledAt) {
        if (!isCurrent(lifecycle)) {
            return;
        }
        Instant now = Instant.now();
        CronTickPlanner.Tick tick;
        try {
            tick = tickPlanner.plan(job, previousScheduledAt, now);
        } catch (Exception e) {
            log.error("Failed to compute next fire time for cron job '{}' — job will not be rescheduled", job.id(), e);
            return;
        }

        log.debug("Scheduling cron job '{}' to fire in {}ms (at {})", job.id(), tick.delayMs(), tick.scheduledAt());

        long timerId = vertx.setTimer(tick.delayMs(), id -> {
            if (isCurrent(lifecycle)) {
                scheduleNext(lifecycle, job, tick.scheduledAt());
                try {
                    fire(lifecycle, job, tick.scheduledAt());
                } catch (Exception e) {
                    log.error("Cron job '{}' fire() threw unexpected exception", job.id(), e);
                }
            }
        });
        activeTimers.put(job.id(), timerId);
    }

    /**
     * Dispatches the job according to its execution mode.
     *
     * <p>Returns a future that completes when this fire is finished enough for another fire of the
     * same job to be admitted on this node (in-flight guard released, or the fire was skipped /
     * abandoned without holding the guard). Timer ticks ignore the future; {@link
     * MisfirePolicy#FIRE_ALL} recovery chains it so catch-up fires run sequentially.
     *
     * @param lifecycle   the lifecycle generation the fire originates from; a stale one does nothing
     * @param job         the cron job to fire
     * @param scheduledAt the time this execution was scheduled for
     * @return a future that completes when this fire no longer blocks the next admission
     */
    private Future<Void> fire(long lifecycle, CronJobDefinition job, Instant scheduledAt) {
        if (!isCurrent(lifecycle)) {
            return Future.succeededFuture();
        }
        if (job.mode() == ExecutionMode.SINGLE_INSTANCE) {
            return fireSingleInstance(lifecycle, job, scheduledAt);
        }
        fireEveryInstance(lifecycle, job, scheduledAt);
        // EVERY_INSTANCE is never used by misfire recovery; timer ticks ignore this future.
        return Future.succeededFuture();
    }

    // --- SINGLE_INSTANCE: leader election via INSERT ON CONFLICT ---

    /**
     * Handles firing for {@link ExecutionMode#SINGLE_INSTANCE} jobs. Uses INSERT ON CONFLICT
     * leader election so that only one node per cluster executes the job per fire time.
     *
     * <p>The winner (the node whose INSERT succeeds) adds the job to the in-flight set, acquires
     * a concurrency slot, and dispatches. Losers (INSERT conflicted) log a debug message and
     * return without dispatching.
     *
     * <p>The effective event bus address is resolved <em>after</em> the in-flight guard is taken
     * and <em>before</em> any row is written, so an unresolvable target never persists an
     * execution record. See {@link #resolveEffectiveAddress(CronJobDefinition)}.
     *
     * <p>A <em>synchronous</em> failure of the leader-election insert — a {@link CronRepository}
     * implementation that throws or returns {@code null} instead of a failed future — releases the
     * in-flight guard and abandons this fire; the next tick retries. Only the in-flight guard is
     * released, because no concurrency slot has been acquired yet.
     *
     * <p>The returned future completes when the in-flight guard for this fire is released (or when
     * the fire was skipped / abandoned without holding it), so callers such as {@link
     * MisfirePolicy#FIRE_ALL} recovery can admit the next catch-up fire only after this one.
     *
     * <p>Local membership is checked before the guard is taken and again after resolution, before the store is called.
     * A failed check and a {@link CronRepository.TickOutcome#NOT_READY} answer write nothing: they skip a live tick
     * and defer a missed fire. A failed admission call is never deferred, because it may have committed. For a job
     * outside administration that includes an election left unanswered; see {@link #electWithinDeadline}.
     *
     * <p>A guard that is already held skips the fire here; a missed fire of misfire recovery waits for it before
     * calling in (see {@link #fireMissed}). For a selected job the admission deadline starts at the session gate,
     * before target resolution.
     *
     * @param lifecycle   the lifecycle generation the fire originates from
     * @param job         the cron job to fire
     * @param scheduledAt the time this execution was scheduled for
     * @return a future that completes when this fire no longer blocks the next admission
     */
    private Future<Void> fireSingleInstance(long lifecycle, CronJobDefinition job, Instant scheduledAt) {
        return tryFireSingleInstance(lifecycle, job, scheduledAt, false)
                .map(attempt -> attempt.recover(err -> {
                    if (err instanceof AdmissionDeferredException deferred) {
                        reportSkippedTick(lifecycle, job, deferred.reason);
                        return Future.<Void>succeededFuture();
                    }
                    return Future.failedFuture(err);
                }))
                .orElseGet(() -> {
                    reportSkippedTick(lifecycle, job, Blocked.LOCAL_WORK);
                    return Future.succeededFuture();
                });
    }

    /** Empty means busy. Only startup recovery waits and retries, with a fresh session and admission budget. */
    private Optional<Future<Void>> tryFireSingleInstance(
            long lifecycle, CronJobDefinition job, Instant scheduledAt, boolean catchUp) {
        if (!canAdmit()) {
            return Optional.of(Future.failedFuture(new AdmissionDeferredException(Blocked.MEMBERSHIP)));
        }
        ManagedCronControl.Session admission = null;
        long startedNanos = 0;
        if (management != null && management.isSelected(job.id())) {
            startedNanos = nanoTime.getAsLong();
            admission = management.admittingSession();
            if (admission == null) {
                return Optional.of(Future.succeededFuture());
            }
        }
        // A run that timed out or lost its ownership has given up the in-flight guard while its handler still runs.
        if (dispatcher.unsettledWork(job.id()) != null || !concurrency.tryAcquireInFlight(job.id())) {
            return Optional.empty();
        }
        if (!catchUp) {
            endStreak(job, false, Blocked.LOCAL_WORK);
        }
        return Optional.of(fireSingleInstanceWithGuard(lifecycle, job, scheduledAt, catchUp, admission, startedNanos));
    }

    private Future<Void> fireSingleInstanceWithGuard(
            long lifecycle,
            CronJobDefinition job,
            Instant scheduledAt,
            boolean catchUp,
            @Nullable ManagedCronControl.Session admission,
            long admissionStartedNanos) {
        String effectiveAddress = resolveEffectiveAddress(job);
        if (effectiveAddress == null) {
            // Release what we took; no slot was acquired and no row has been written yet.
            concurrency.removeInFlight(job.id());
            return Future.succeededFuture();
        }
        // CronRepository is an application-implemented SPI: electTick may throw synchronously or
        // return null instead of a failed future, and the onFailure handler below catches neither.
        // Only the in-flight guard is held here — no slot has been acquired and no row is written —
        // so the failure path releases exactly that. Scoped to just these statements: the handlers
        // are registered after the try, because an already-completed future runs them inline and a
        // wider try would also catch a dispatch throw that acquireSlotAndRun has already released,
        // producing a double release.
        final JobExecution execution;
        final Future<CronRepository.TickOutcome> insert;
        try {
            execution = buildExecution(job, scheduledAt, effectiveAddress);
            // Rechecked here: resolution and preparation take time, and membership can lapse during them.
            if (!canAdmit()) {
                insert = Future.succeededFuture(CronRepository.TickOutcome.NOT_READY);
            } else if (admission != null) {
                insert = management.admitTick(admission, admissionStartedNanos, execution);
            } else {
                insert = electWithinDeadline(execution);
            }
            java.util.Objects.requireNonNull(insert, "CronRepository.electTick must not return a null Future");
        } catch (Exception e) {
            concurrency.removeInFlight(job.id());
            log.error(
                    "SINGLE_INSTANCE leader election for cron job '{}' failed synchronously"
                            + " — this fire is abandoned, the next tick retries",
                    forLog(job.id()),
                    e);
            return Future.failedFuture(e);
        }
        Promise<Void> done = Promise.promise();
        insert.onSuccess(outcome -> {
                    boolean elected = outcome == CronRepository.TickOutcome.ELECTED;
                    if (!isCurrent(lifecycle)) {
                        // Stopped while the admission was pending: the guards are already reset, and any guard
                        // held now belongs to a later start.
                        if (elected) {
                            SingleInstanceGuard.revoke(cronRepository, job.id(), execution.id());
                            if (admission != null) {
                                logNotDispatched(execution, "admitted-after-stop");
                            }
                        }
                        done.tryComplete();
                        return;
                    }
                    if (outcome != CronRepository.TickOutcome.NOT_READY) {
                        endStreak(job, catchUp, Blocked.MEMBERSHIP);
                    }
                    if (elected || outcome == CronRepository.TickOutcome.LOST) {
                        endStreak(job, catchUp, Blocked.CLUSTER_OWNER);
                    }
                    if (elected) {
                        log.debug("SINGLE_INSTANCE cron '{}' won at {}", job.id(), scheduledAt);
                        undispatchedWinners.put(execution.id(), execution);
                        Context context = owner;
                        concurrency.acquireSlotAndRun(
                                job.id(),
                                () -> onContext(context, () -> {
                                    if (!isCurrent(lifecycle) || undispatchedWinners.remove(execution.id()) == null) {
                                        // stop() revoked this win and reset the guards.
                                        done.tryComplete();
                                        return;
                                    }
                                    try {
                                        dispatcher.dispatch(
                                                job, scheduledAt, execution, effectiveAddress, completedJob -> {
                                                    // SINGLE_INSTANCE requires SKIP, so markCompleted always
                                                    // releases the in-flight guard (QUEUE_ONE never arms).
                                                    // Complete only after that release so FIRE_ALL can admit
                                                    // the next catch-up fire.
                                                    markCompleted(completedJob);
                                                    done.tryComplete();
                                                });
                                    } catch (RuntimeException e) {
                                        // A slot handed over from another context can outlive runContained's stack.
                                        // Release here once in either case, then let FIRE_ALL advance.
                                        concurrency.dispatchFailed(job.id(), e);
                                        done.tryFail(e);
                                    }
                                }));
                    } else if (outcome == CronRepository.TickOutcome.BUSY
                            || outcome == CronRepository.TickOutcome.NOT_READY) {
                        concurrency.removeInFlight(job.id());
                        done.tryFail(new AdmissionDeferredException(
                                outcome == CronRepository.TickOutcome.BUSY
                                        ? Blocked.CLUSTER_OWNER
                                        : Blocked.MEMBERSHIP));
                    } else {
                        log.debug("SINGLE_INSTANCE cron '{}' skipped — tick lost or refused ({})", job.id(), outcome);
                        concurrency.removeInFlight(job.id());
                        done.tryComplete();
                    }
                })
                .onFailure(err -> {
                    // The admission may have committed without its answer. Nothing will be dispatched under it.
                    SingleInstanceGuard.revoke(cronRepository, job.id(), execution.id());
                    if (!isCurrent(lifecycle)) {
                        // A selected job's unconfirmed admission is reported where its deadline is enforced.
                        done.tryComplete();
                        return;
                    }
                    concurrency.removeInFlight(job.id());
                    // A selected job's failed admission was already reported without its cause. For an ordinary
                    // election, log the throwable, not just its message: the repository wraps the driver
                    // failure, so the message alone names the statement but not the constraint or
                    // SQL state that actually rejected it — which is the only thing that tells an
                    // operator whether the leader election is failing on data or on the schema.
                    if (err instanceof ElectionUnansweredException) {
                        logNotDispatched(execution, "unconfirmed-timeout");
                    } else if (admission == null) {
                        log.warn("SINGLE_INSTANCE insert failed for '{}'", forLog(job.id()), err);
                    }
                    done.tryFail(err);
                });
        return done.future();
    }

    /**
     * Elects a tick of a job outside administration, waiting at most {@link #ELECTION_DEADLINE_MS} for the answer. The
     * answer and the deadline compete once, when the answer arrives. The outcome is delivered on the lifecycle's
     * context, inline when the answer is already there. It may belong to a lifecycle that has ended by then.
     *
     * <p>If the deadline wins, the future fails with {@link ElectionUnansweredException} and the answer is not passed
     * on. A late win or a late failure is revoked here, because the revoke made on expiry may have preceded its commit.
     *
     * @param execution the candidate execution
     * @return the election's outcome
     */
    private Future<CronRepository.TickOutcome> electWithinDeadline(JobExecution execution) {
        Context context = owner;
        long startedNanos = nanoTime.getAsLong();
        Future<CronRepository.TickOutcome> answer = java.util.Objects.requireNonNull(
                cronRepository.electTick(execution), "CronRepository.electTick must not return a null Future");
        Promise<CronRepository.TickOutcome> outcome = Promise.promise();
        AtomicBoolean decided = new AtomicBoolean();
        Runnable expire = () -> onContext(context, () -> outcome.fail(new ElectionUnansweredException()));
        // Raw timer: deadline bound to this one election, cancelled when its answer arrives.
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - startedNanos);
        long timerId = vertx.setTimer(Math.max(1L, ELECTION_DEADLINE_MS - elapsedMs), id -> {
            if (decided.compareAndSet(false, true)) {
                expire.run();
            }
        });
        answer.onComplete(ar -> {
            long arrived = nanoTime.getAsLong();
            if (decided.compareAndSet(false, true)) {
                vertx.cancelTimer(timerId);
                // The deadline timer may be overdue without having run yet, so the clock decides.
                if (arrived - startedNanos < TimeUnit.MILLISECONDS.toNanos(ELECTION_DEADLINE_MS)) {
                    onContext(context, () -> settle(outcome, ar));
                    return;
                }
                expire.run();
            }
            if (ar.failed() || ar.result() == CronRepository.TickOutcome.ELECTED) {
                onContext(context, () -> {
                    SingleInstanceGuard.revoke(cronRepository, execution.jobId(), execution.id());
                    logNotDispatched(execution, ar.failed() ? "late-answer-failed" : "late-answer-admitted");
                });
            }
        });
        return outcome.future();
    }

    /** An election that was not answered in time. It may or may not have committed. */
    private static final class ElectionUnansweredException extends RuntimeException {
        private ElectionUnansweredException() {
            super("Cron election was not answered in time", null, false, false);
        }
    }

    /** Reports a nominal admission that will not be dispatched by this lifecycle. Log only: no guard is touched. */
    private static void logNotDispatched(JobExecution execution, String outcome) {
        log.error(
                "Scheduled cron admission was not dispatched: job '{}', candidate execution {}, node '{}', tick {},"
                        + " outcome {}",
                forLog(execution.jobId()),
                execution.id(),
                execution.lockedBy(),
                execution.scheduledAt(),
                outcome);
    }

    // --- Manual runs of managed jobs ---

    /**
     * Reserves the job's in-flight guard and one immediately available concurrency slot, or neither. Refused while an
     * earlier run of the job may still be running on this node.
     *
     * @param job the managed job
     * @return {@code true} if both were reserved
     */
    boolean tryReserve(CronJobDefinition job) {
        if (dispatcher.unsettledWork(job.id()) != null || !concurrency.tryAcquireInFlight(job.id())) {
            return false;
        }
        if (!concurrency.tryAcquireSlot()) {
            concurrency.removeInFlight(job.id());
            return false;
        }
        return true;
    }

    /**
     * Releases what {@link #tryReserve} took, for a reservation that was never handed to the dispatcher.
     *
     * @param job the managed job
     */
    void releaseReservation(CronJobDefinition job) {
        concurrency.removeInFlight(job.id());
        concurrency.releaseSlot();
    }

    /**
     * Dispatches a committed manual admission. The reservation passes to the dispatcher's completion latch.
     *
     * @param job              the managed job
     * @param admittedAt       the admission instant, used as the dispatch context's time
     * @param execution        the committed execution
     * @param effectiveAddress the resolved event bus address
     */
    void dispatchManual(CronJobDefinition job, Instant admittedAt, JobExecution execution, String effectiveAddress) {
        dispatcher.dispatch(job, admittedAt, execution, effectiveAddress, this::markCompleted);
    }

    /**
     * Builds the record of a manual run: a tracked cron execution without a nominal tick.
     *
     * @param job              the managed job
     * @param effectiveAddress the resolved event bus address
     * @return the execution to admit
     */
    JobExecution buildManualExecution(CronJobDefinition job, String effectiveAddress) {
        return buildExecution(UUIDV7.randomUUID(), job, null, effectiveAddress);
    }

    // --- EVERY_INSTANCE: local in-flight guard + overlap policy ---

    /**
     * Handles firing for {@link ExecutionMode#EVERY_INSTANCE} jobs. Checks the local in-flight
     * set; if the job is already running, delegates to the configured {@link OverlapPolicy}.
     * If {@code tracked=true} and a repository is available, persists the execution before
     * dispatching. On persistence failure, dispatches anyway (tracking is best-effort).
     *
     * <p>The best-effort fallback covers a <em>failed future</em> only. A {@link JobRepository} that
     * throws synchronously or returns {@code null} has violated its contract in a way this fire
     * cannot reason about, so the in-flight guard is released and the fire is abandoned rather than
     * dispatched untracked; the next tick retries. No concurrency slot is held at that point.
     *
     * <p>Overlap admission is decided <em>first</em>: the effective event bus address is resolved
     * only after {@code tryAcquireInFlight} succeeds, so a resolver failure at <em>admission</em>
     * cannot convert an {@link OverlapPolicy#QUEUE_ONE} overlap into a silently dropped tick — the
     * overlapping tick is queued without the resolver being consulted at all. It is <em>not</em> an
     * unqualified guarantee: if resolution later fails when the queued fire is taken in
     * {@link #markCompleted(CronJobDefinition)}, {@code pendingFires} has already been drained and
     * that one queued tick is discarded. See {@link #resolveEffectiveAddress(CronJobDefinition)}.
     *
     * @param lifecycle   the lifecycle generation the fire originates from
     * @param job         the cron job to fire
     * @param scheduledAt the time this execution was scheduled for
     */
    private void fireEveryInstance(long lifecycle, CronJobDefinition job, Instant scheduledAt) {
        if (!concurrency.tryAcquireInFlight(job.id())) {
            concurrency.handleOverlap(job, scheduledAt);
            return;
        }
        String effectiveAddress = resolveEffectiveAddress(job);
        if (effectiveAddress == null) {
            // Release what we took; no slot was acquired and no row has been written yet.
            concurrency.removeInFlight(job.id());
            return;
        }
        // Dispatch with no execution record — used both when tracking is off and when persisting
        // the record failed (tracking is best-effort; a dispatch still happens).
        Runnable dispatchUntracked =
                () -> dispatcher.dispatch(job, scheduledAt, null, effectiveAddress, this::markCompleted);
        if (job.tracked() && repository != null) {
            // Same SPI hazard as fireSingleInstance: save may throw synchronously or return null,
            // and only the in-flight guard is held here. Handlers are registered after the try so an
            // inline-running handler's dispatch throw is contained by acquireSlotAndRun instead of
            // being released twice.
            final JobExecution execution;
            final Future<UUID> saved;
            try {
                execution = buildExecution(job, scheduledAt, effectiveAddress);
                saved = repository.save(execution);
                java.util.Objects.requireNonNull(saved, "JobRepository.save must not return a null Future");
            } catch (Exception e) {
                concurrency.removeInFlight(job.id());
                log.error(
                        "Failed to persist execution for cron job '{}' — repository threw synchronously,"
                                + " this fire is abandoned and the next tick retries",
                        forLog(job.id()),
                        e);
                return;
            }
            saved.onSuccess(id -> {
                        if (!isCurrent(lifecycle)) {
                            return;
                        }
                        concurrency.acquireSlotAndRun(
                                job.id(),
                                () -> dispatcher.dispatch(
                                        job, scheduledAt, execution, effectiveAddress, this::markCompleted));
                    })
                    .onFailure(err -> {
                        if (!isCurrent(lifecycle)) {
                            return;
                        }
                        log.warn("Failed to persist execution for '{}' — dispatching in-memory", forLog(job.id()), err);
                        concurrency.acquireSlotAndRun(job.id(), dispatchUntracked);
                    });
        } else {
            concurrency.acquireSlotAndRun(job.id(), dispatchUntracked);
        }
    }

    // --- Completion handling ---

    /**
     * Marks a job execution as completed: checks for a pending QUEUE_ONE fire and re-dispatches
     * it (reusing the concurrency slot) or releases the slot and drains the waiting queue.
     *
     * <p>For tracked QUEUE_ONE re-dispatches, a fresh execution record is saved before dispatching
     * the queued fire.
     *
     * <p>A queued fire is a <em>new</em> fire, so it resolves its own effective event bus address
     * — this path bypasses {@link #fire(long, CronJobDefinition, Instant)} entirely and therefore needs
     * the resolution gate independently. When resolution fails, <b>both</b> guards are released:
     * {@link CronConcurrencyManager#markCompleted(String)} deliberately retains the in-flight
     * entry when a pending fire exists, and the concurrency slot is still held for reuse. A
     * synchronous {@link JobRepository} failure while persisting the queued execution releases both
     * guards for the same reason.
     *
     * <p>The re-dispatch itself needs no containment here: {@link CronJobDispatcher#dispatch} never
     * throws (a synchronous failure inside it is contained there and released through this very
     * callback), so adding a catch around it would risk releasing guards it had already released.
     *
     * @param job the cron job that completed
     */
    private void markCompleted(CronJobDefinition job) {
        // Check for a pending QUEUE_ONE fire BEFORE releasing the slot or removing from
        // inFlightJobs — this avoids a decrement→drain→increment race and prevents a brief
        // window where the job appears not in-flight (which could allow a concurrent fire).
        Instant pending = concurrency.markCompleted(job.id());
        if (pending != null && running) {
            // Slot is reused — dispatch directly rather than going through fireEveryInstance()
            // which would double-count the slot.
            log.debug("Cron job '{}' running queued fire (scheduled={})", job.id(), pending);
            String effectiveAddress = resolveEffectiveAddress(job);
            if (effectiveAddress == null) {
                concurrency.removeInFlight(job.id());
                concurrency.releaseSlot();
                return;
            }
            if (job.tracked() && repository != null) {
                // Both guards are held on this path — CronConcurrencyManager.markCompleted retains
                // the in-flight entry when a pending fire exists, and the slot is kept for that fire
                // to reuse — so a synchronous save failure must release both. Handlers are
                // registered after the try: dispatcher.dispatch() contains its own synchronous
                // failures and releases through this same callback, so catching an inline handler's
                // throw here would double-release.
                final long lifecycle = generation.get();
                final JobExecution queuedExecution;
                final Future<UUID> saved;
                try {
                    queuedExecution = buildExecution(job, pending, effectiveAddress);
                    saved = repository.save(queuedExecution);
                    java.util.Objects.requireNonNull(saved, "JobRepository.save must not return a null Future");
                } catch (Exception e) {
                    concurrency.removeInFlight(job.id());
                    concurrency.releaseSlot();
                    log.error(
                            "Failed to persist queued execution for cron job '{}' — repository threw"
                                    + " synchronously, this queued fire is abandoned",
                            forLog(job.id()),
                            e);
                    return;
                }
                saved.onSuccess(id -> {
                            if (isCurrent(lifecycle)) {
                                dispatcher.dispatch(
                                        job, pending, queuedExecution, effectiveAddress, this::markCompleted);
                            }
                        })
                        .onFailure(err -> {
                            if (!isCurrent(lifecycle)) {
                                return;
                            }
                            log.warn(
                                    "Failed to persist queued execution for '{}' — dispatching in-memory: {}",
                                    job.id(),
                                    err.getMessage());
                            dispatcher.dispatch(job, pending, null, effectiveAddress, this::markCompleted);
                        });
            } else {
                dispatcher.dispatch(job, pending, null, effectiveAddress, this::markCompleted);
            }
        } else {
            concurrency.releaseSlot();
        }
    }

    // --- Helper methods ---

    /**
     * Resolves the effective event bus address for one fire of {@code job}.
     *
     * <p>Both variants read the address from the {@link CronTargetReference} itself — the stable
     * target id through {@link ServiceTargetResolver} for a
     * {@link CronTargetReference.ServiceTarget}, and
     * {@link CronTargetReference.EventBusTarget#address()} for the other — rather than from
     * {@link CronJobDefinition#handlerAddress()}, which is only a copy the registrar derives from
     * the target and leaves {@code null} for service targets. The derived copy is not trusted;
     * the target is the authority. Both variants are then
     * subject to the same non-blank check, so no caller can produce an execution record with a
     * {@code null} or blank {@link JobExecution#handler()} — including a caller that builds a
     * definition directly rather than going through {@link CronJobRegistrar}.
     *
     * <p>Returns {@code null} — after logging the job id and the target's canonical form — when the
     * resolver throws or the effective address is null/blank, so the caller can abandon the fire and
     * release whatever guard it already holds. No {@link Exception} is rethrown: a resolution
     * failure skips that fire only, and the next tick retries. The first failure per job logs at
     * {@code ERROR} with the cause and subsequent ones at {@code DEBUG} (see
     * {@link #resolutionFailureLogged}), because the failure is typically permanent while the retry
     * is per-tick.
     *
     * <p>An {@link Error} is deliberately <em>not</em> caught, consistent with this module's rule
     * that an {@code Error} leaves the JVM in an undefined state and must propagate rather than be
     * swallowed (see {@code CronLifecycleVerticle#start}). The cost of that choice is explicit: an
     * {@code Error} raised by a custom {@link ServiceTargetResolver} escapes with the caller's
     * in-flight guard still held, silently stalling that one job on this node. That is an accepted
     * trade — a JVM in an undefined state is the larger problem — but it is the reason the guard is
     * released on the {@code null} return rather than in a {@code finally}.
     *
     * <p>Both interpolated identifiers are config-supplied, so they are sanitized before they reach
     * a log record; see {@link #forLog(String)}.
     *
     * <p>Resolving per fire rather than immediately before the event-bus send is sound only
     * because the built-in {@code DefaultServiceTargetResolver} snapshots its indexes with
     * {@code Map.copyOf} at construction. "Per fire" therefore means <em>fixed at fire
     * admission</em>. A mutable or reloadable {@link ServiceTargetResolver} implementation would
     * invalidate that assumption.
     *
     * @param job the cron job whose target is being resolved
     * @return the non-blank effective event bus address, or {@code null} when the target cannot be
     *         resolved to one
     */
    String resolveEffectiveAddress(CronJobDefinition job) {
        // Never dereference job.target() unguarded, including in the log statements below. This
        // method's contract is "return null, never throw": a throw would escape into
        // fireSingleInstance/fireEveryInstance *after* they acquired the in-flight guard, leaking
        // it permanently — the exact failure mode this gate exists to prevent. CronJobDefinition
        // does not validate that target is non-null, so the guard cannot assume it.
        CronTargetReference target = job.target();
        String targetDescription = target != null ? forLog(target.toCanonical()) : "<none>";
        String address;
        if (target instanceof CronTargetReference.ServiceTarget serviceTarget) {
            try {
                address = serviceTargetResolver
                        .resolve(serviceTarget.stableTargetId())
                        .address();
            } catch (Exception e) {
                logResolutionFailure(job, targetDescription, "could not be resolved", e);
                return null;
            }
        } else if (target instanceof CronTargetReference.EventBusTarget eventBusTarget) {
            address = eventBusTarget.address();
        } else {
            // CronTargetReference is sealed with exactly two variants, so this is reachable only
            // for a malformed definition whose target is null. Fall back to the derived copy so a
            // definition built that way behaves exactly as it did before, then fail the non-blank
            // check below.
            address = job.handlerAddress();
        }
        if (address == null || address.isBlank()) {
            logResolutionFailure(job, targetDescription, "resolved to a null or blank event bus address", null);
            return null;
        }
        resolutionFailureLogged.remove(job.id());
        return address;
    }

    /**
     * Logs a target-resolution failure once per job at {@code ERROR}, then at {@code DEBUG} until
     * that job resolves again. See {@link #resolutionFailureLogged} for why the volume is bounded.
     *
     * @param job               the job whose target failed to resolve
     * @param targetDescription the already-sanitized target description
     * @param reason            what went wrong, phrased to follow the target in the message
     * @param cause             the resolver failure to attach on the first report, or {@code null}
     */
    private void logResolutionFailure(CronJobDefinition job, String targetDescription, String reason, Exception cause) {
        String jobId = forLog(job.id());
        if (resolutionFailureLogged.add(job.id())) {
            log.error(
                    "Cron job '{}' target '{}' {} — skipping this fire; further failures for this"
                            + " job log at DEBUG until it resolves",
                    jobId,
                    targetDescription,
                    reason,
                    cause);
        } else {
            log.debug("Cron job '{}' target '{}' {} — skipping this fire", jobId, targetDescription, reason);
        }
    }

    /**
     * Sanitizes a config-supplied identifier for safe interpolation into a log record.
     *
     * <p>Cron job ids and {@code eventbus:} target addresses are accepted from configuration with
     * only a non-blank check, and configuration can be supplied by environment variables and remote
     * config stores. Written verbatim into a log record under the shipped pattern layouts — which
     * end in {@code %msg%n} with no escaping conversion — an embedded newline would terminate the
     * record and emit the remainder as an independent, fully caller-shaped line: log forging
     * (CWE-117). Length is unbounded too, which multiplies the cost of any repeated report.
     *
     * <p>Delegates to {@link DeferredExecutionOrigin#of(String, String)}, whose documented job is to
     * sanitize a "raw, possibly attacker-influenced boundary identifier" — stripping control and
     * separator code points and bounding length without splitting a surrogate pair. Reused rather
     * than reimplemented so cron cannot drift from the sanitizing rule the rest of the
     * deferred-execution boundary already applies to these same strings.
     *
     * <p>Package-private rather than private so {@link CronJobDispatcher} and
     * {@link CronConcurrencyManager} sanitize the same identifiers through the same helper on their
     * failure paths, instead of each growing its own copy of the rule.
     *
     * @param raw the raw config-supplied identifier, possibly {@code null}
     * @return the sanitized, length-bounded form, safe to interpolate into a log record, or
     *         {@code "<none>"} when {@code raw} is absent or sanitizes away entirely
     */
    static String forLog(String raw) {
        if (raw == null || raw.isBlank()) {
            return "<none>";
        }
        // of(kind, reference) substitutes the sanitized kind when the reference sanitizes to blank,
        // which would silently log a control-character-only id as the literal "cron". Detect that
        // substitution and report absence explicitly instead of a plausible-looking value.
        String sanitized = DeferredExecutionOrigin.of("cron", raw).reference();
        return "cron".equals(sanitized) && !"cron".equals(raw) ? "<none>" : sanitized;
    }

    /**
     * Builds a {@link JobExecution} record for a cron fire. The execution ID is freshly
     * generated; the record captures the current instant as {@code startedAt} and uses the job
     * definition's parameters. The initial state is always {@link JobState#PROCESSING} — a cron
     * fire is dispatched immediately, never enqueued.
     *
     * @param job              the cron job being executed
     * @param scheduledAt      the scheduled fire time
     * @param effectiveAddress the non-blank event bus address this fire dispatches to, as returned
     *                         by {@link #resolveEffectiveAddress(CronJobDefinition)}; recorded as
     *                         the execution's {@code handler} so the persisted address always
     *                         equals the dispatched one
     * @return the constructed execution record
     */
    private JobExecution buildExecution(CronJobDefinition job, Instant scheduledAt, String effectiveAddress) {
        return buildExecution(UUID.randomUUID(), job, scheduledAt, effectiveAddress)
                .withInitiatedBy(JobAttribution.capture(JobAttribution.Kind.SCHEDULED, null));
    }

    private JobExecution buildExecution(
            UUID executionId, CronJobDefinition job, @Nullable Instant scheduledAt, String effectiveAddress) {
        return new JobExecution(
                executionId,
                job.id(),
                JobType.CRON,
                effectiveAddress,
                "cron",
                JobState.PROCESSING,
                0,
                CronJobDefinition.SINGLE_ATTEMPT,
                null,
                0,
                nodeId,
                scheduledAt,
                null,
                Instant.now(),
                null,
                null,
                null,
                ProgressSnapshot.EMPTY,
                job.parameters(),
                Map.of(),
                dev.vertique.core.context.DurableMetadata
                        .empty()); // cron executions carry no durable propagation metadata (out of scope)
    }
}
