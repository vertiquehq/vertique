// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository;
import dev.vertique.job.CronRepository.ChangeOutcome;
import dev.vertique.job.CronRepository.ManualOutcome;
import dev.vertique.job.JobAttribution;
import dev.vertique.job.JobExecution;
import dev.vertique.job.cron.admin.CronAdministration;
import dev.vertique.job.cron.admin.CronControl;
import dev.vertique.job.cron.admin.ManagedCronJob;
import dev.vertique.job.cron.exception.CronControlConflictException;
import dev.vertique.job.cron.exception.CronControlConflictException.Reason;
import dev.vertique.job.cron.exception.CronControlNotFoundException;
import dev.vertique.job.cron.exception.CronControlUnavailableException;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.annotation.Nullable;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>Implements {@link CronAdministration} for one {@link CronScheduler} and supplies the admission gate its timers
 * and misfire recovery pass through for selected jobs.
 *
 * <p>State belongs to a {@link Session}, one per scheduler start. A session captures the scheduler's own context, and
 * every command hops onto it before it reads, reserves or dispatches, so nothing bound on a caller's context reaches
 * an execution. Closing the session on stop fails its pending repository calls and fences every late callback: a
 * callback of a closed session neither dispatches nor releases a guard or slot, because the scheduler has already
 * reset them.
 */
@Slf4j
final class ManagedCronControl implements CronAdministration {

    /**
     * Total time allowed for one admission, control call or recovery read, including connection and lock waits. A tick
     * or manual admission's budget also includes target resolution.
     */
    static final Duration DEADLINE = Duration.ofSeconds(2);

    /** Time allowed for creating missing control rows at startup. */
    private static final Duration PROVISION_TIMEOUT = Duration.ofSeconds(10);

    private static final String SCOPE_KEY = "default";

    /** Log format for a nominal admission that produced no dispatch; carries identifiers and a fixed outcome only. */
    private static final String TICK_NOT_DISPATCHED = "Scheduled cron admission was not dispatched: job '{}',"
            + " candidate execution {}, node '{}', tick {}, outcome {}, {}ms";

    private final CronScheduler scheduler;
    private final Vertx vertx;

    /** The scheduler's cron repository; {@code null} on an in-memory scheduler, where no selection can open. */
    private final CronRepository repository;

    private final CronManagement settings;
    private final Set<String> selectedIds;

    /** Monotonic clock that admission deadlines are measured on. */
    private final LongSupplier nanoTime;

    private volatile Session session;

    ManagedCronControl(
            CronScheduler scheduler,
            Vertx vertx,
            @Nullable CronRepository repository,
            CronManagement settings,
            LongSupplier nanoTime) {
        this.scheduler = scheduler;
        this.vertx = vertx;
        this.repository = repository;
        this.settings = settings;
        this.nanoTime = nanoTime;
        Set<String> ids = new java.util.HashSet<>();
        settings.selections().forEach(selection -> ids.add(selection.jobId()));
        this.selectedIds = Set.copyOf(ids);
    }

    /** One scheduler start's managed registrations, owning context and in-flight repository calls. */
    static final class Session {
        private final Context owner;
        private final Map<String, Managed> jobs;
        /** Unsettled repository calls, each with the action that settles it when the session closes. */
        private final Map<Promise<?>, Runnable> pending = new ConcurrentHashMap<>();

        private volatile boolean ready;
        private volatile boolean closed;

        private Session(Context owner, Map<String, Managed> jobs) {
            this.owner = owner;
            this.jobs = jobs;
        }

        boolean isClosed() {
            return closed;
        }
    }

    private record Managed(CronJobDefinition job, boolean allowTrigger) {}

    // --- Lifecycle ---

    /**
     * Validates the selections against the scanned registrations and initializes their schedule rows as managed.
     *
     * @param jobs the registered definitions
     * @return a future that completes once managed timers may be armed
     */
    Future<Void> open(List<CronJobDefinition> jobs) {
        Map<String, CronJobDefinition> registered = new HashMap<>();
        jobs.forEach(job -> registered.put(job.id(), job));

        List<String> violations = new ArrayList<>();
        Map<String, Managed> managed = new HashMap<>();
        for (ManagedCronJob selection : settings.selections()) {
            String id = selection.jobId();
            String label = CronScheduler.forLog(id);
            CronJobDefinition job = registered.get(id);
            if (job == null) {
                violations.add("Managed cron job '" + label + "' is not a registered, enabled cron job");
            } else if (job.mode() != ExecutionMode.SINGLE_INSTANCE) {
                violations.add("Managed cron job '" + label + "' must use SINGLE_INSTANCE mode");
            } else if (!job.tracked()) {
                violations.add("Managed cron job '" + label + "' must be tracked");
            } else if (managed.put(id, new Managed(job, selection.allowTrigger() && scheduler.isLocallyEligible(job)))
                    != null) {
                violations.add("Cron job '" + label + "' is selected for administration more than once");
            }
        }
        if (!settings.selections().isEmpty() && repository == null) {
            violations.add("Cron jobs are selected for administration but no cron repository is bound"
                    + " (include CronPersistenceModule and a persistence module that provides CronRepository)");
        }
        if (!violations.isEmpty()) {
            return Future.failedFuture(new CronRegistrationException(violations));
        }

        Session opened = new Session(vertx.getOrCreateContext(), Map.copyOf(managed));
        session = opened;
        if (managed.isEmpty()) {
            opened.ready = true;
            return Future.succeededFuture();
        }
        List<CronJobSchedule> schedules =
                managed.values().stream().map(entry -> toSchedule(entry.job())).toList();
        return bounded(
                        opened,
                        nanoTime.getAsLong(),
                        PROVISION_TIMEOUT,
                        timeout -> repository.provision(schedules, timeout))
                .onSuccess(v -> opened.ready = true)
                .onFailure(err -> close(opened));
    }

    /**
     * Builds the definition a selected registration is initialized with. It is built from the registration rather
     * than read back, because the registrar's own save is best-effort and a directly registered job has none.
     */
    private static CronJobSchedule toSchedule(CronJobDefinition job) {
        Instant nextFire = null;
        try {
            nextFire = job.cronExpression().computeNextFireTime(Instant.now(), job.timezone());
        } catch (RuntimeException e) {
            // The timer loop reports an expression it cannot plan. The row is still needed for the control state.
            log.warn("Failed to compute next fire time for managed cron job '{}'", CronScheduler.forLog(job.id()));
        }
        return new CronJobSchedule(
                job.id(),
                job.cronExpression().expression(),
                job.handlerAddress(),
                job.target() != null ? job.target().toCanonical() : null,
                job.mode().name(),
                job.timezone().getId(),
                true,
                job.overlapPolicy().name(),
                job.tracked(),
                null,
                nextFire,
                null,
                null);
    }

    /** Closes the current session: no new admissions, pending repository calls fail, late callbacks are fenced. */
    void close() {
        Session closing = session;
        if (closing != null) {
            close(closing);
        }
    }

    private static void close(Session closing) {
        closing.closed = true;
        List.copyOf(closing.pending.values()).forEach(Runnable::run);
    }

    // --- Scheduler gate ---

    boolean isSelected(String jobId) {
        return selectedIds.contains(jobId);
    }

    /**
     * Returns the session a fire of a selected job is admitted under.
     *
     * @return the running session, or {@code null} if there is none, in which case the fire must not run
     */
    Session admittingSession() {
        Session current = session;
        return current != null && current.ready && !current.closed ? current : null;
    }

    /**
     * Admits one nominal tick within what is left of the budget that started at {@code startedNanos}. An admission
     * that yields no dispatch permit is logged here with its candidate execution, including an answer that arrives
     * after the deadline or after stop. The returned future fails as unavailable in those cases.
     *
     * @param admitting    the session the fire was gated under
     * @param startedNanos the monotonic time just before checking the session and reserving the guard
     * @param execution    the candidate execution
     * @return the admission outcome; only {@link CronRepository.TickOutcome#ELECTED} permits a dispatch
     */
    Future<CronRepository.TickOutcome> admitTick(Session admitting, long startedNanos, JobExecution execution) {
        return bounded(
                admitting,
                startedNanos,
                DEADLINE,
                timeout -> repository.admitManagedTick(execution, timeout),
                new Observer<>() {
                    @Override
                    public Future<CronRepository.TickOutcome> notAttempted() {
                        return Future.succeededFuture(CronRepository.TickOutcome.NOT_READY);
                    }

                    @Override
                    public void unavailable(
                            Unavailable reason, long elapsedMs, @Nullable CronRepository.TickOutcome lateAnswer) {
                        if (lateAnswer == CronRepository.TickOutcome.ELECTED) {
                            revoke(execution);
                        }
                        if (reason == Unavailable.NOT_ATTEMPTED) {
                            log.warn(
                                    TICK_NOT_DISPATCHED,
                                    CronScheduler.forLog(execution.jobId()),
                                    execution.id(),
                                    execution.lockedBy(),
                                    execution.scheduledAt(),
                                    "timeout-before-store-call",
                                    elapsedMs);
                        } else if (lateAnswer != null && lateAnswer != CronRepository.TickOutcome.ELECTED) {
                            log.warn(
                                    TICK_NOT_DISPATCHED,
                                    CronScheduler.forLog(execution.jobId()),
                                    execution.id(),
                                    execution.lockedBy(),
                                    execution.scheduledAt(),
                                    "late-answer-not-admitted",
                                    elapsedMs);
                        } else {
                            log.error(
                                    TICK_NOT_DISPATCHED,
                                    CronScheduler.forLog(execution.jobId()),
                                    execution.id(),
                                    execution.lockedBy(),
                                    execution.scheduledAt(),
                                    lateAnswer != null ? "late-answer-admitted" : "unconfirmed-" + reason.category,
                                    elapsedMs);
                        }
                    }

                    @Override
                    public void answeredAfter(CronRepository.TickOutcome answer, long elapsedMs) {
                        if (answer == CronRepository.TickOutcome.ELECTED) {
                            revoke(execution);
                            log.error(
                                    TICK_NOT_DISPATCHED,
                                    CronScheduler.forLog(execution.jobId()),
                                    execution.id(),
                                    execution.lockedBy(),
                                    execution.scheduledAt(),
                                    "late-answer-admitted",
                                    elapsedMs);
                        } else {
                            log.info(
                                    TICK_NOT_DISPATCHED,
                                    CronScheduler.forLog(execution.jobId()),
                                    execution.id(),
                                    execution.lockedBy(),
                                    execution.scheduledAt(),
                                    "late-answer-not-admitted",
                                    elapsedMs);
                        }
                    }
                });
    }

    /**
     * Returns the instant misfire recovery of a selected job computes missed ticks after. The schedule, including its
     * managed state, comes from one bounded read. The answer only selects candidates: each recovered tick is still
     * admitted through {@link #admitTick}, which rechecks pause and resume state under the job's row lock.
     *
     * @param job the selected job being recovered
     * @return the later of the persisted last fire time and the resume boundary; empty when the job has no schedule,
     *         has never fired, is not managed or is paused, when the read fails or times out, or when no
     *         session is admitting
     */
    Future<Optional<Instant>> recoverAfter(CronJobDefinition job) {
        Session admitting = admittingSession();
        if (admitting == null) {
            return Future.succeededFuture(Optional.empty());
        }
        return bounded(
                        admitting,
                        nanoTime.getAsLong(),
                        DEADLINE,
                        timeout -> repository.findSchedule(job.id(), timeout),
                        (reason, elapsedMs, lateAnswer) -> {
                            // A stop abandons recovery on purpose. Every other way out is reported once.
                            if (reason != Unavailable.STOPPED) {
                                log.warn(
                                        "Managed cron misfire recovery was skipped: operation schedule-read, job '{}',"
                                                + " category {}, {}ms",
                                        CronScheduler.forLog(job.id()),
                                        reason.category,
                                        elapsedMs);
                            }
                        })
                .map(found -> found.flatMap(ManagedCronControl::recoveryBound))
                .otherwise(Optional.empty());
    }

    private static Optional<Instant> recoveryBound(CronJobSchedule found) {
        Instant lastFiredAt = found.lastFiredAt();
        if (lastFiredAt == null || !found.managed() || !found.enabled()) {
            return Optional.empty();
        }
        Instant boundary = found.resumedAt();
        return Optional.of(boundary != null && boundary.isAfter(lastFiredAt) ? boundary : lastFiredAt);
    }

    // --- CronAdministration ---

    @Override
    public Future<CronControl> get(String jobId) {
        if (!ManagedCronJob.isValidJobId(jobId)) {
            return invalid("jobId is not a valid job id");
        }
        return onOwner(jobId, (current, managed) -> read(current, managed).compose(found -> toControl(managed, found)));
    }

    @Override
    public Future<CronControl> pause(String jobId, long expectedRevision) {
        return change(jobId, expectedRevision, true);
    }

    @Override
    public Future<CronControl> resume(String jobId, long expectedRevision) {
        return change(jobId, expectedRevision, false);
    }

    @Override
    public Future<UUID> trigger(String jobId) {
        if (!ManagedCronJob.isValidJobId(jobId)) {
            return invalid("jobId is not a valid job id");
        }
        // The scheduler owner runs on another context. Capture the caller before handing off.
        var initiator = JobAttribution.capture(JobAttribution.Kind.MANUAL, settings.holder());
        return onOwner(jobId, (current, managed) -> {
            if (!managed.allowTrigger()) {
                return Future.failedFuture(new CronControlConflictException(Reason.DISABLED));
            }
            return admitManual(current, managed, initiator);
        });
    }

    private Future<CronControl> change(String jobId, long expectedRevision, boolean paused) {
        if (!ManagedCronJob.isValidJobId(jobId)) {
            return invalid("jobId is not a valid job id");
        }
        if (expectedRevision < 0) {
            return invalid("expectedRevision must not be negative");
        }
        String operation = paused ? "pause" : "resume";
        return onOwner(jobId, (current, managed) -> {
            long startedNanos = System.nanoTime();
            return bounded(
                            current,
                            nanoTime.getAsLong(),
                            DEADLINE,
                            timeout -> repository.change(jobId, expectedRevision, paused, timeout))
                    .compose(outcome -> {
                        if (outcome instanceof ChangeOutcome.Applied applied) {
                            return toControl(managed, applied.schedule());
                        }
                        return Future.<CronControl>failedFuture(new CronControlConflictException(Reason.STALE));
                    })
                    .onComplete(ar -> logCommand(operation, jobId, ar, startedNanos));
        });
    }

    private Future<UUID> admitManual(Session current, Managed managed, JobAttribution initiator) {
        CronJobDefinition job = managed.job();
        if (!scheduler.canAdmit()) {
            return Future.failedFuture(new CronControlUnavailableException());
        }
        // Reservation, target resolution and confirmation share one admission budget.
        long startedNanos = nanoTime.getAsLong();
        if (!scheduler.tryReserve(job)) {
            return Future.failedFuture(new CronControlConflictException(Reason.BUSY));
        }

        String address = scheduler.resolveEffectiveAddress(job);
        if (address == null) {
            release(current, job);
            return Future.failedFuture(new CronControlUnavailableException());
        }
        JobExecution execution;
        try {
            execution = scheduler.buildManualExecution(job, address).withInitiatedBy(initiator);
        } catch (RuntimeException e) {
            release(current, job);
            return Future.failedFuture(new CronControlUnavailableException());
        }

        if (remainingMs(startedNanos, DEADLINE) < 1) {
            release(current, job);
            log.warn(
                    "Manual cron admission was refused before the repository call: the admission deadline passed after {}ms",
                    elapsedMs(startedNanos));
            return Future.failedFuture(new CronControlUnavailableException());
        }

        // Rechecked here: resolution and preparation take time, and membership can lapse during them.
        if (!scheduler.canAdmit()) {
            release(current, job);
            return Future.failedFuture(new CronControlUnavailableException());
        }

        // The bounded future settles once. A repository answer that arrives after the deadline or after stop is
        // dropped,
        // so exactly one of the branches below runs and only the confirmed admission dispatches.
        return bounded(
                        current,
                        startedNanos,
                        DEADLINE,
                        timeout -> repository.admitManual(execution, timeout),
                        new Observer<ManualOutcome>() {
                            @Override
                            public void unavailable(
                                    Unavailable reason, long elapsedMs, @Nullable ManualOutcome lateAnswer) {
                                logUnavailable(reason, elapsedMs);
                                if (lateAnswer instanceof ManualOutcome.Admitted) {
                                    revoke(execution);
                                }
                            }

                            @Override
                            public void answeredAfter(ManualOutcome answer, long elapsedMs) {
                                if (answer instanceof ManualOutcome.Admitted) {
                                    revoke(execution);
                                }
                            }
                        })
                .transform(ar -> {
                    if (ar.failed()) {
                        release(current, job);
                        // The admission may have committed without its answer. Nothing will be dispatched under it.
                        revoke(execution);
                        log.error(
                                "Manual cron admission was not confirmed: job '{}', candidate execution {}, node '{}'."
                                        + " Nothing was dispatched; the admission may have committed. Check the"
                                        + " execution before authorizing another run.",
                                CronScheduler.forLog(job.id()),
                                execution.id(),
                                execution.lockedBy());
                        return Future.failedFuture(new CronControlUnavailableException());
                    }
                    return settle(current, job, execution, address, ar.result(), startedNanos);
                });
    }

    private Future<UUID> settle(
            Session current,
            CronJobDefinition job,
            JobExecution execution,
            String address,
            ManualOutcome outcome,
            long startedNanos) {
        if (outcome instanceof ManualOutcome.Admitted admitted) {
            boolean expired = nanoTime.getAsLong() - startedNanos >= DEADLINE.toNanos();
            if (current.closed || expired) {
                release(current, job);
                revoke(execution);
                log.error(
                        "Manual cron admission of job '{}' committed as execution {} on node '{}' but {} before"
                                + " dispatch. Nothing was dispatched and the execution stays PROCESSING.",
                        CronScheduler.forLog(job.id()),
                        execution.id(),
                        execution.lockedBy(),
                        current.closed ? "the scheduler stopped" : "the admission deadline passed");
                return Future.failedFuture(new CronControlUnavailableException());
            }
            log.info(
                    "Cron administration trigger admitted: job '{}', execution {}",
                    CronScheduler.forLog(job.id()),
                    admitted.executionId());
            // From here the dispatcher's completion latch owns the guard and the slot.
            scheduler.dispatchManual(job, admitted.admittedAt(), execution, address);
            return Future.succeededFuture(admitted.executionId());
        }
        release(current, job);
        if (outcome instanceof ManualOutcome.NotReady) {
            return Future.failedFuture(new CronControlUnavailableException());
        }
        return Future.failedFuture(
                new CronControlConflictException(outcome instanceof ManualOutcome.Busy ? Reason.BUSY : Reason.PAUSED));
    }

    /** Gives up the reservation of an admission that will not be dispatched. */
    private void revoke(JobExecution execution) {
        SingleInstanceGuard.revoke(repository, execution.jobId(), execution.id());
    }

    private void release(Session current, CronJobDefinition job) {
        if (!current.closed) {
            scheduler.releaseReservation(job);
        }
    }

    // --- Helpers ---

    private Future<CronJobSchedule> read(Session current, Managed managed) {
        return bounded(
                        current,
                        nanoTime.getAsLong(),
                        DEADLINE,
                        timeout -> repository.findSchedule(managed.job().id(), timeout))
                .compose(found -> found.map(Future::succeededFuture)
                        .orElseGet(() -> Future.failedFuture(new CronControlUnavailableException())));
    }

    @FunctionalInterface
    private interface Command<T> {
        Future<T> run(Session current, Managed managed);
    }

    /**
     * Runs a command on the scheduler's own context and completes the returned future on the caller's context.
     */
    private <T> Future<T> onOwner(String jobId, Command<T> command) {
        Session current = admittingSession();
        if (current == null) {
            return Future.failedFuture(new CronControlUnavailableException());
        }
        Context caller = Vertx.currentContext();
        Promise<T> answer = Promise.promise();
        current.owner.runOnContext(ignored -> {
            Future<T> result;
            Managed managed = current.jobs.get(jobId);
            if (current.closed) {
                result = Future.failedFuture(new CronControlUnavailableException());
            } else if (managed == null) {
                result = Future.failedFuture(new CronControlNotFoundException());
            } else {
                try {
                    result = command.run(current, managed);
                } catch (RuntimeException e) {
                    result = Future.failedFuture(e);
                }
            }
            result.onComplete(ar -> {
                if (caller == null) {
                    complete(answer, ar);
                } else {
                    caller.runOnContext(v -> complete(answer, ar));
                }
            });
        });
        return answer.future();
    }

    private static <T> void complete(Promise<T> promise, AsyncResult<T> result) {
        if (result.succeeded()) {
            promise.complete(result.result());
        } else {
            promise.fail(result.cause());
        }
    }

    /** Why a bounded repository call settled as unavailable, with the category it is logged under. */
    private enum Unavailable {
        /** The budget was used up before the call, so the repository was not called. */
        NOT_ATTEMPTED("timeout"),
        /** The deadline timer fired before an answer was handled. */
        DEADLINE_TIMER("timeout"),
        /** The repository failed with its own timeout. */
        STORE_TIMEOUT("timeout"),
        /** The repository failed for any other reason. */
        STORE_FAILURE("store-failure"),
        /** A successful answer was handled only after the deadline, ahead of the deadline timer. */
        LATE_ANSWER("late-answer"),
        /** The session closed. */
        STOPPED("stopped");

        private final String category;

        Unavailable(String category) {
            this.category = category;
        }
    }

    /** Hears how a bounded repository call ended without a usable answer. */
    @FunctionalInterface
    private interface Observer<T> {
        /**
         * Called at most once, by whichever path settled the call as unavailable.
         *
         * @param reason     why the call is unavailable
         * @param elapsedMs  time since the budget started
         * @param lateAnswer the repository's answer for {@link Unavailable#LATE_ANSWER}, otherwise {@code null}
         */
        void unavailable(Unavailable reason, long elapsedMs, @Nullable T lateAnswer);

        /**
         * Called when the repository answers successfully after the deadline timer or a close already settled the call.
         *
         * @param answer    the dropped answer
         * @param elapsedMs time since the budget started
         */
        default void answeredAfter(T answer, long elapsedMs) {}

        /** The budget expired before invoking the repository. No commit was possible. */
        default Future<T> notAttempted() {
            return Future.failedFuture(new CronControlUnavailableException());
        }
    }

    private <T> Future<T> bounded(
            Session current, long startedNanos, Duration budget, Function<Duration, Future<T>> call) {
        return bounded(
                current,
                startedNanos,
                budget,
                call,
                (reason, elapsedMs, lateAnswer) -> logUnavailable(reason, elapsedMs));
    }

    private static void logUnavailable(Unavailable reason, long elapsedMs) {
        // Category and duration only: a repository failure's message and cause can carry connection details.
        switch (reason) {
            case STORE_TIMEOUT, STORE_FAILURE, LATE_ANSWER ->
                log.warn("Cron control store call failed: category {}, {}ms", reason.category, elapsedMs);
            default -> {}
        }
    }

    /**
     * Bounds one repository call by what is left of a budget that started at {@code startedNanos}. The call receives the
     * remaining time as its own timeout and is not made at all once less than a millisecond is left. The returned
     * future settles on the session's context exactly once: with the repository's result if it is handled inside the
     * budget, or as unavailable on a repository failure, a late answer, a timeout or when the session closes. The
     * observer hears about the unavailable outcomes.
     */
    private <T> Future<T> bounded(
            Session current,
            long startedNanos,
            Duration budget,
            Function<Duration, Future<T>> call,
            Observer<T> observer) {
        long remainingMs = remainingMs(startedNanos, budget);
        if (current.closed || remainingMs < 1) {
            observer.unavailable(
                    current.closed ? Unavailable.STOPPED : Unavailable.NOT_ATTEMPTED, elapsedMs(startedNanos), null);
            return current.closed
                    ? Future.failedFuture(new CronControlUnavailableException())
                    : observer.notAttempted();
        }
        Promise<T> settled = Promise.promise();
        current.pending.put(settled, () -> fail(settled, observer, Unavailable.STOPPED, startedNanos, null));
        // Raw timer: admission deadline, bound to this one repository call and cancelled when it settles.
        long timerId = vertx.setTimer(
                remainingMs, id -> fail(settled, observer, Unavailable.DEADLINE_TIMER, startedNanos, null));
        settled.future().onComplete(ar -> {
            vertx.cancelTimer(timerId);
            current.pending.remove(settled);
        });
        Future<T> answer;
        try {
            answer = Objects.requireNonNull(
                    call.apply(Duration.ofMillis(remainingMs)), "CronRepository must not return a null Future");
        } catch (RuntimeException e) {
            answer = Future.failedFuture(e);
        }
        answer.onComplete(ar -> onContext(current.owner, () -> {
            if (settled.future().isComplete()) {
                if (ar.succeeded()) {
                    observer.answeredAfter(ar.result(), elapsedMs(startedNanos));
                }
            } else if (ar.failed()) {
                Unavailable reason =
                        ar.cause() instanceof TimeoutException ? Unavailable.STORE_TIMEOUT : Unavailable.STORE_FAILURE;
                fail(settled, observer, reason, startedNanos, null);
            } else if (nanoTime.getAsLong() - startedNanos >= budget.toNanos()) {
                // The deadline timer may be overdue without having run yet, so the clock decides.
                fail(settled, observer, Unavailable.LATE_ANSWER, startedNanos, ar.result());
            } else {
                settled.tryComplete(ar.result());
            }
        }));
        return settled.future();
    }

    private <T> void fail(
            Promise<T> settled, Observer<T> observer, Unavailable reason, long startedNanos, @Nullable T lateAnswer) {
        if (settled.tryFail(new CronControlUnavailableException())) {
            observer.unavailable(reason, elapsedMs(startedNanos), lateAnswer);
        }
    }

    private long remainingMs(long startedNanos, Duration budget) {
        return TimeUnit.NANOSECONDS.toMillis(budget.toNanos() - (nanoTime.getAsLong() - startedNanos));
    }

    private long elapsedMs(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - startedNanos);
    }

    private static void onContext(Context context, Runnable action) {
        if (Vertx.currentContext() == context) {
            action.run();
        } else {
            context.runOnContext(ignored -> action.run());
        }
    }

    private static void logCommand(String operation, String jobId, AsyncResult<?> result, long startedNanos) {
        log.info(
                "Cron administration {}: job '{}', outcome {}, {}ms",
                operation,
                CronScheduler.forLog(jobId),
                result.succeeded() ? "applied" : result.cause().getClass().getSimpleName(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
    }

    private static <T> Future<T> invalid(String message) {
        return Future.failedFuture(new ValidationException(message));
    }

    /** Maps a stored schedule to the job's control; a schedule that is not managed has none and is unavailable. */
    private static Future<CronControl> toControl(Managed managed, CronJobSchedule schedule) {
        Long revision = schedule.revision();
        if (revision == null) {
            return Future.failedFuture(new CronControlUnavailableException());
        }
        return Future.succeededFuture(new CronControl(
                managed.job().id(),
                SCOPE_KEY,
                !schedule.enabled(),
                revision,
                managed.allowTrigger(),
                schedule.resumedAt()));
    }
}
