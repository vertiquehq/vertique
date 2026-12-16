// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.control.CronControlState;
import dev.vertique.job.control.CronControlStore;
import dev.vertique.job.control.CronControlStore.ChangeOutcome;
import dev.vertique.job.control.CronControlStore.ManualOutcome;
import dev.vertique.job.cron.admin.CronAdministration;
import dev.vertique.job.cron.admin.CronChange;
import dev.vertique.job.cron.admin.CronControl;
import dev.vertique.job.cron.admin.CronTriggerReceipt;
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
 * an execution. Closing the session on stop fails its pending store calls and fences every late callback: a
 * callback of a closed session neither dispatches nor releases a guard or slot, because the scheduler has already
 * reset them.
 */
@Slf4j
final class ManagedCronControl implements CronAdministration {

    /** Total time allowed for one admission or control-store call, including connection and lock waits. */
    static final Duration DEADLINE = Duration.ofSeconds(2);

    /** Time allowed for creating missing control rows at startup. */
    private static final Duration PROVISION_TIMEOUT = Duration.ofSeconds(10);

    private static final String SCOPE_KEY = "default";

    private final CronScheduler scheduler;
    private final Vertx vertx;
    private final CronManagement settings;
    private final Set<String> selectedIds;

    /** Monotonic clock that admission deadlines are measured on. */
    private final LongSupplier nanoTime;

    private volatile Session session;

    ManagedCronControl(CronScheduler scheduler, Vertx vertx, CronManagement settings, LongSupplier nanoTime) {
        this.scheduler = scheduler;
        this.vertx = vertx;
        this.settings = settings;
        this.nanoTime = nanoTime;
        Set<String> ids = new java.util.HashSet<>();
        settings.selections().forEach(selection -> ids.add(selection.jobId()));
        this.selectedIds = Set.copyOf(ids);
    }

    /** One scheduler start's managed registrations, owning context and in-flight store calls. */
    static final class Session {
        private final Context owner;
        private final Map<String, Managed> jobs;
        private final Set<Promise<?>> pending = ConcurrentHashMap.newKeySet();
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
     * @param jobs       the registered definitions
     * @param repository the scheduler's repository, or {@code null}
     * @param nodeId     the scheduler's node identity
     * @return a future that completes once managed timers may be armed
     */
    Future<Void> open(List<CronJobDefinition> jobs, JobRepository repository, String nodeId) {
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
            } else if (managed.put(id, new Managed(job, selection.allowTrigger())) != null) {
                violations.add("Cron job '" + label + "' is selected for administration more than once");
            }
        }
        CronControlStore store = settings.store();
        if (!settings.selections().isEmpty()) {
            if (store == null || repository == null) {
                violations.add("Cron jobs are selected for administration but no shared cron control store is bound"
                        + " (include CronPersistenceModule and a persistence module that provides the store)");
            } else if (!store.isBoundTo(repository, nodeId)) {
                violations.add(
                        "The cron control store does not share the scheduler's job repository and node identity");
            }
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
        boolean requireTrigger = managed.values().stream().anyMatch(Managed::allowTrigger);
        return bounded(
                        opened,
                        nanoTime.getAsLong(),
                        PROVISION_TIMEOUT,
                        timeout -> store.provision(schedules, requireTrigger, timeout))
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
                nextFire);
    }

    /** Closes the current session: no new admissions, pending store calls fail, late callbacks are fenced. */
    void close() {
        Session closing = session;
        if (closing != null) {
            close(closing);
        }
    }

    private static void close(Session closing) {
        closing.closed = true;
        for (Promise<?> call : List.copyOf(closing.pending)) {
            call.tryFail(new CronControlUnavailableException());
        }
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

    Future<Optional<UUID>> admitTick(Session admitting, JobExecution execution) {
        return bounded(admitting, nanoTime.getAsLong(), DEADLINE, timeout -> settings.store()
                .admitTick(execution, timeout));
    }

    /**
     * Returns the instant misfire recovery of a job computes missed ticks after.
     *
     * @param job         the job being recovered
     * @param lastFiredAt the persisted last fire time
     * @return {@code lastFiredAt} for an unselected job; the later of it and the resume boundary for a selected one;
     *         empty when a selected job is paused or its control state cannot be read
     */
    Future<Optional<Instant>> recoverAfter(CronJobDefinition job, Instant lastFiredAt) {
        if (!isSelected(job.id())) {
            return Future.succeededFuture(Optional.of(lastFiredAt));
        }
        Session admitting = admittingSession();
        if (admitting == null) {
            return Future.succeededFuture(Optional.empty());
        }
        return bounded(admitting, nanoTime.getAsLong(), DEADLINE, timeout -> settings.store()
                        .find(job.id(), timeout))
                .map(state -> {
                    if (state.paused()) {
                        return Optional.<Instant>empty();
                    }
                    Instant boundary = state.resumedAt();
                    return Optional.of(boundary != null && boundary.isAfter(lastFiredAt) ? boundary : lastFiredAt);
                })
                .otherwise(Optional.empty());
    }

    // --- CronAdministration ---

    @Override
    public Future<CronControl> get(String jobId) {
        if (!ManagedCronJob.isValidJobId(jobId)) {
            return invalid("jobId is not a valid job id");
        }
        return onOwner(jobId, (current, managed) -> read(current, managed).map(state -> toControl(managed, state)));
    }

    @Override
    public Future<CronChange> pause(String jobId, long expectedRevision) {
        return change(jobId, expectedRevision, true);
    }

    @Override
    public Future<CronChange> resume(String jobId, long expectedRevision) {
        return change(jobId, expectedRevision, false);
    }

    @Override
    public Future<CronTriggerReceipt> trigger(String jobId, long expectedRevision, UUID requestId) {
        if (!ManagedCronJob.isValidJobId(jobId)) {
            return invalid("jobId is not a valid job id");
        }
        if (expectedRevision < 0) {
            return invalid("expectedRevision must not be negative");
        }
        if (requestId == null) {
            return invalid("requestId is required");
        }
        return onOwner(jobId, (current, managed) -> {
            // The owner's opt-in gates replays too, so it is checked before the store is consulted at all.
            if (!managed.allowTrigger()) {
                return Future.failedFuture(new CronControlConflictException(Reason.DISABLED));
            }
            // One budget from the preflight read through the confirmation, target resolution included.
            long startedNanos = nanoTime.getAsLong();
            return bounded(current, startedNanos, DEADLINE, timeout -> settings.store()
                            .find(jobId, timeout))
                    .compose(state -> admitManual(current, managed, state, expectedRevision, requestId, startedNanos));
        });
    }

    private Future<CronChange> change(String jobId, long expectedRevision, boolean paused) {
        if (!ManagedCronJob.isValidJobId(jobId)) {
            return invalid("jobId is not a valid job id");
        }
        if (expectedRevision < 0) {
            return invalid("expectedRevision must not be negative");
        }
        String operation = paused ? "pause" : "resume";
        return onOwner(jobId, (current, managed) -> {
            long startedNanos = System.nanoTime();
            return bounded(current, nanoTime.getAsLong(), DEADLINE, timeout -> settings.store()
                            .change(jobId, expectedRevision, paused, timeout))
                    .compose(outcome -> {
                        if (outcome instanceof ChangeOutcome.Applied applied) {
                            return Future.succeededFuture(
                                    new CronChange(toControl(managed, applied.state()), applied.changed()));
                        }
                        return Future.<CronChange>failedFuture(new CronControlConflictException(Reason.STALE));
                    })
                    .onComplete(ar -> logCommand(operation, jobId, ar, startedNanos));
        });
    }

    /**
     * What the preflight of a trigger obtained locally: a candidate execution holding the job's guard and one slot,
     * or nothing. {@code refusal} is what the caller is told if the store finds the request fresh and admissible but
     * there is no candidate.
     */
    private record Candidate(
            @Nullable JobExecution execution, @Nullable String address, RuntimeException refusal) {

        static Candidate none(RuntimeException refusal) {
            return new Candidate(null, null, refusal);
        }
    }

    private Future<CronTriggerReceipt> admitManual(
            Session current,
            Managed managed,
            CronControlState observed,
            long expectedRevision,
            UUID requestId,
            long startedNanos) {
        if (current.closed) {
            return Future.failedFuture(new CronControlUnavailableException());
        }
        if (expectedRevision > observed.revision()) {
            return Future.failedFuture(new CronControlConflictException(Reason.STALE));
        }
        CronJobDefinition job = managed.job();
        boolean admissible =
                expectedRevision == observed.revision() && !observed.paused() && observed.revision() != Long.MAX_VALUE;
        // A local refusal does not end the request: an earlier admission of it must still win, and only the locked
        // admission can tell.
        Candidate candidate =
                admissible ? reserve(current, job) : Candidate.none(new CronControlUnavailableException());
        JobExecution execution = candidate.execution();

        if (remainingMs(startedNanos, DEADLINE) < 1) {
            if (execution != null) {
                release(current, job);
            }
            log.warn(
                    "Manual cron admission was refused before the store call: the admission deadline passed after {}ms",
                    elapsedMs(startedNanos));
            return Future.failedFuture(new CronControlUnavailableException());
        }

        // The bounded future settles once. A store answer that arrives after the deadline or after stop is dropped,
        // so exactly one of the branches below runs and only the confirmed admission dispatches.
        return bounded(current, startedNanos, DEADLINE, timeout -> settings.store()
                        .admitManual(job.id(), execution, expectedRevision, requestId, timeout))
                .transform(ar -> {
                    if (ar.failed()) {
                        if (execution != null) {
                            release(current, job);
                            log.error(
                                    "Manual cron admission was not confirmed: job '{}', candidate execution {}, node"
                                            + " '{}'. Nothing was dispatched; the admission may have committed."
                                            + " Reconcile by repeating the identical request and checking the"
                                            + " execution before authorizing another run.",
                                    CronScheduler.forLog(job.id()),
                                    execution.id(),
                                    execution.lockedBy());
                        }
                        return Future.failedFuture(new CronControlUnavailableException());
                    }
                    return settle(current, managed, candidate, ar.result(), startedNanos);
                });
    }

    /** Takes the job's guard and an immediate slot and resolves the target, or takes nothing. */
    private Candidate reserve(Session current, CronJobDefinition job) {
        if (!scheduler.tryReserve(job)) {
            return Candidate.none(new CronControlConflictException(Reason.BUSY));
        }
        String address = scheduler.resolveEffectiveAddress(job);
        if (address == null) {
            release(current, job);
            return Candidate.none(new CronControlUnavailableException());
        }
        try {
            return new Candidate(
                    scheduler.buildManualExecution(job, address), address, new CronControlUnavailableException());
        } catch (RuntimeException e) {
            release(current, job);
            return Candidate.none(new CronControlUnavailableException());
        }
    }

    private Future<CronTriggerReceipt> settle(
            Session current, Managed managed, Candidate candidate, ManualOutcome outcome, long startedNanos) {
        CronJobDefinition job = managed.job();
        JobExecution execution = candidate.execution();
        if (execution != null && outcome instanceof ManualOutcome.Admitted admitted) {
            boolean expired = nanoTime.getAsLong() - startedNanos >= DEADLINE.toNanos();
            if (current.closed || expired) {
                release(current, job);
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
                    "Cron administration trigger admitted: job '{}', execution {}, revision {}",
                    CronScheduler.forLog(job.id()),
                    execution.id(),
                    admitted.receipt().admittedRevision());
            // From here the dispatcher's completion latch owns the guard and the slot.
            scheduler.dispatchManual(job, admitted.admittedAt(), execution, candidate.address());
            return Future.succeededFuture(toReceipt(managed, admitted.receipt(), true));
        }
        if (execution != null) {
            release(current, job);
        }
        if (outcome instanceof ManualOutcome.Replayed replayed) {
            return Future.succeededFuture(toReceipt(managed, replayed.receipt(), false));
        }
        if (outcome instanceof ManualOutcome.Stale) {
            return Future.failedFuture(new CronControlConflictException(Reason.STALE));
        }
        if (outcome instanceof ManualOutcome.Paused) {
            return Future.failedFuture(new CronControlConflictException(Reason.PAUSED));
        }
        if (outcome instanceof ManualOutcome.Refused && execution == null) {
            return Future.failedFuture(candidate.refusal());
        }
        // An admission without a candidate, or a refusal of a supplied one, breaks the store contract.
        return Future.failedFuture(new CronControlUnavailableException());
    }

    private void release(Session current, CronJobDefinition job) {
        if (!current.closed) {
            scheduler.releaseReservation(job);
        }
    }

    // --- Helpers ---

    private Future<CronControlState> read(Session current, Managed managed) {
        return bounded(current, nanoTime.getAsLong(), DEADLINE, timeout -> settings.store()
                .find(managed.job().id(), timeout));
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

    /**
     * Bounds one store call by what is left of a budget that started at {@code startedNanos}. The call receives the
     * remaining time as its own timeout and is not made at all once less than a millisecond is left. The returned
     * future settles on the session's context exactly once: with the store's result if it is handled inside the
     * budget, or as unavailable on a store failure, a late answer, a timeout or when the session closes.
     */
    private <T> Future<T> bounded(
            Session current, long startedNanos, Duration budget, Function<Duration, Future<T>> call) {
        long remainingMs = remainingMs(startedNanos, budget);
        if (current.closed || remainingMs < 1) {
            return Future.failedFuture(new CronControlUnavailableException());
        }
        Promise<T> settled = Promise.promise();
        current.pending.add(settled);
        // Raw timer: admission deadline, bound to this one store call and cancelled when it settles.
        long timerId = vertx.setTimer(remainingMs, id -> settled.tryFail(new CronControlUnavailableException()));
        settled.future().onComplete(ar -> {
            vertx.cancelTimer(timerId);
            current.pending.remove(settled);
        });
        Future<T> answer;
        try {
            answer = Objects.requireNonNull(
                    call.apply(Duration.ofMillis(remainingMs)), "CronControlStore must not return a null Future");
        } catch (RuntimeException e) {
            answer = Future.failedFuture(e);
        }
        answer.onComplete(ar -> onContext(current.owner, () -> {
            if (ar.failed()) {
                if (settled.tryFail(new CronControlUnavailableException())) {
                    // Category and duration only: a store failure's message and cause can carry connection details.
                    log.warn(
                            "Cron control store call failed: category {}, {}ms",
                            ar.cause() instanceof TimeoutException ? "timeout" : "store-failure",
                            elapsedMs(startedNanos));
                }
            } else if (nanoTime.getAsLong() - startedNanos >= budget.toNanos()) {
                // The deadline timer may be overdue without having run yet, so the clock decides.
                if (settled.tryFail(new CronControlUnavailableException())) {
                    log.warn("Cron control store call failed: category late-answer, {}ms", elapsedMs(startedNanos));
                }
            } else {
                settled.tryComplete(ar.result());
            }
        }));
        return settled.future();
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

    private static CronControl toControl(Managed managed, CronControlState state) {
        return new CronControl(
                managed.job().id(),
                SCOPE_KEY,
                state.paused(),
                state.revision(),
                managed.allowTrigger(),
                state.resumedAt());
    }

    private static CronTriggerReceipt toReceipt(Managed managed, CronControlState.Receipt receipt, boolean created) {
        return new CronTriggerReceipt(
                managed.job().id(),
                SCOPE_KEY,
                receipt.requestId(),
                receipt.executionId(),
                receipt.admittedRevision(),
                created);
    }
}
