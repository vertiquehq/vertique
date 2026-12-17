// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import dev.vertique.core.exception.ConflictException;
import dev.vertique.job.CronRepository;
import dev.vertique.services.dispatch.InvocationGuard;
import dev.vertique.services.dispatch.NonRecoverableDispatchFailure;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.annotation.Nullable;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>The local half of one {@code SINGLE_INSTANCE} execution's cluster-wide ownership. The store holds the job's owner
 * under the execution id: reserved by the admission, running after {@link CronRepository#activate}, gone after
 * {@link CronRepository#release} or {@link CronRepository#revoke}. This guard decides, once, whether work may start
 * under that token and when the token may be given up.
 *
 * <ul>
 *   <li>For a service target {@link #invoke} requests the activation, which the scheduler's context issues and judges.
 *       A grant is then queued to the service's context and the method enters there, only if the guard is still open
 *       by then.
 *   <li>For an event bus target {@link #activateThenSend} activates before the single send. If the consumer is a
 *       service, {@link #invoke} then admits its one method invocation without another activation.
 * </ul>
 *
 * <p>Ownership is released when the underlying work has ended: the method's own future settled or the method threw,
 * or, for a sent message whose consumer never entered through the guard, the consumer replied. A timeout, a scheduler
 * stop and a cancellation only {@link #close()} the guard, which prevents later entry and never releases running work.
 *
 * <p>An activation unanswered after {@link #STORE_DEADLINE_MS} ends the guard: nothing can enter or be sent under the
 * token, the token is released and a later answer is ignored. A release is one retry sequence per token, whose attempts
 * each have the same deadline. The tokens of one job share a {@link ReleaseCapacity}, so at most
 * {@link #RELEASE_MAX_UNANSWERED} release calls of that job are unanswered at a time. A release that stays unconfirmed
 * becomes {@linkplain #releaseDue() due} for the node heartbeat, which does not depend on this guard's calls, timers or
 * contexts.
 *
 * <p>Thread-safe: the scheduler closes the guard from its context while a service enters it from another one. Every
 * state decision is made under the guard's monitor, and no store call or callback runs while holding it.
 */
@Slf4j
final class SingleInstanceGuard implements InvocationGuard {

    /** First delay before a failed release is retried. */
    static final long RELEASE_RETRY_INITIAL_MS = 100L;

    /** Upper bound of the delay between release retries. Retrying itself is unbounded. */
    static final long RELEASE_RETRY_MAX_MS = 5_000L;

    /** How long an activation or one release attempt may stay unanswered. */
    static final long STORE_DEADLINE_MS = 2_000L;

    /** Most release calls of one job the store may hold unanswered. At the limit no further call is made. */
    static final int RELEASE_MAX_UNANSWERED = 3;

    private static final long NO_TIMER = -1L;

    private enum State {
        /** No activation has been attempted, so the token can only be reserved. */
        UNUSED,
        /** The service requested activation, but the scheduler has not started the store call. */
        REQUESTED,
        /** The activation is outstanding; the token may or may not be running. */
        ACTIVATING,
        /** Activation succeeded. The service or raw sender must still claim the grant. */
        GRANTED,
        /** The sender claimed the grant at the bus handoff. No method has entered through the guard. */
        PERMITTED,
        /** The underlying method has entered and has not settled. */
        ENTERED,
        /** No further entry or send. */
        ENDED
    }

    private enum ReleasePhase {
        /** The latest attempt is unanswered and within its deadline. */
        WATCHED,
        /** The next attempt waits for its retry delay. */
        BACKOFF,
        /**
         * Too many of the job's calls are unanswered. No timer runs: a failure of one of this token's own calls resumes
         * the chain, and otherwise the node heartbeat releases the token.
         */
        PARKED
    }

    private final Vertx vertx;
    private final CronRepository repository;
    private final String jobId;
    private final UUID executionId;
    private final boolean activateOnInvoke;
    private final ReleaseCapacity capacity;
    private final LongSupplier nanoTime;

    /** The dispatching scheduler's context; {@code null} only when constructed off a Vert.x context. */
    @Nullable
    private final Context owner;

    private final Promise<Void> settled = Promise.promise();
    private final Promise<Void> workEnded = Promise.promise();

    // Guarded by this.
    private State state = State.UNUSED;
    private boolean closed;
    private boolean lost;
    private Throwable attemptFailure;
    private ReleasePhase releasePhase;
    private int releaseAttempts;
    private boolean releaseBegan;
    private long releaseBeganNanos;
    /** Identifies the only release timer that may still act. */
    private long releaseStep;

    private long releaseTimer = NO_TIMER;
    private long releaseBackoffMs = RELEASE_RETRY_INITIAL_MS;
    private boolean releaseWarned;
    private boolean parkedWarned;
    private boolean released;

    /**
     * @param vertx            the Vert.x instance for activation and release timers
     * @param repository       the store holding the job's ownership
     * @param jobId            the job id
     * @param executionId      the admitted execution id, which is the ownership token
     * @param activateOnInvoke {@code true} for a service target, {@code false} for an event bus target
     */
    SingleInstanceGuard(
            Vertx vertx, CronRepository repository, String jobId, UUID executionId, boolean activateOnInvoke) {
        this(vertx, repository, jobId, executionId, activateOnInvoke, new ReleaseCapacity(), System::nanoTime);
    }

    /**
     * @param vertx            the Vert.x instance for activation and release timers
     * @param repository       the store holding the job's ownership
     * @param jobId            the job id
     * @param executionId      the admitted execution id, which is the ownership token
     * @param activateOnInvoke {@code true} for a service target, {@code false} for an event bus target
     * @param capacity         the release calls in flight, shared by all tokens of this job
     * @param nanoTime         the monotonic clock {@link #releaseDue()} is measured on
     */
    SingleInstanceGuard(
            Vertx vertx,
            CronRepository repository,
            String jobId,
            UUID executionId,
            boolean activateOnInvoke,
            ReleaseCapacity capacity,
            LongSupplier nanoTime) {
        this.capacity = capacity;
        this.nanoTime = nanoTime;
        this.vertx = vertx;
        this.repository = repository;
        this.jobId = jobId;
        this.executionId = executionId;
        this.activateOnInvoke = activateOnInvoke;
        this.owner = Vertx.currentContext();
    }

    /**
     * Invokes {@code work} if this is the first attempt, the guard is open and ownership is, or can be made, running.
     * A later attempt fails with the first attempt's own failure when that is known, otherwise as refused.
     *
     * @param work the underlying method
     * @return the underlying result, or a failed future when the method was not invoked
     */
    @Override
    public Future<Object> invoke(Supplier<Future<Object>> work) {
        Context context = Vertx.currentContext();
        boolean permitted = false;
        Throwable refusal = null;
        synchronized (this) {
            if (closed) {
                refusal = refusal();
            } else if (activateOnInvoke && state == State.UNUSED) {
                state = State.REQUESTED;
            } else if (!activateOnInvoke && state == State.PERMITTED) {
                state = State.ENTERED;
                permitted = true;
            } else {
                refusal = refusal();
            }
        }
        if (refusal != null) {
            return Future.failedFuture(refusal);
        }
        if (permitted) {
            return run(work, context);
        }
        Promise<Object> result = Promise.promise();
        try {
            onContext(owner, () -> activateService(context, work, result));
        } catch (RuntimeException rejected) {
            close();
            result.tryFail(new EntryRefusedException());
        }
        return result.future();
    }

    /** Issue and judge activation on the scheduler, independently of the service worker's queue. */
    private void activateService(@Nullable Context service, Supplier<Future<Object>> work, Promise<Object> result) {
        boolean start;
        synchronized (this) {
            start = state == State.REQUESTED;
            if (start) {
                state = State.ACTIVATING;
            }
        }
        if (!start) {
            deliver(service, work, result, new EntryRefusedException());
            return;
        }
        activate(
                State.GRANTED,
                () -> deliver(service, work, result, null),
                failure -> deliver(service, work, result, failure));
    }

    /** A timeout, reply, stop or confirmed loss can close a grant while it waits for this worker. */
    private void deliver(
            @Nullable Context service,
            Supplier<Future<Object>> work,
            Promise<Object> result,
            @Nullable Exception failure) {
        try {
            onContext(service, () -> {
                boolean enter;
                synchronized (this) {
                    enter = state == State.GRANTED && !closed;
                    if (enter) {
                        state = State.ENTERED;
                    }
                }
                if (enter) {
                    run(work, service).onComplete(result);
                } else {
                    result.tryFail(failure != null ? failure : new EntryRefusedException());
                }
            });
        } catch (RuntimeException rejected) {
            close();
            result.tryFail(new EntryRefusedException());
        }
    }

    /**
     * Activates the token and then runs {@code send} once, on the scheduler's context. Nothing is sent if the guard is
     * closed, the activation is refused, or its outcome is unknown, which includes an activation that is not answered
     * within its deadline.
     *
     * @param send    runs the supplied claim immediately before writing to the bus. A throw means nothing was sent
     * @param notSent called instead of, or after a throw from, {@code send}
     */
    void activateThenSend(Consumer<Runnable> send, Consumer<Exception> notSent) {
        boolean start;
        synchronized (this) {
            start = !closed && state == State.UNUSED;
            if (start) {
                state = State.ACTIVATING;
            }
        }
        if (!start) {
            close();
            notSent.accept(new EntryRefusedException());
            return;
        }
        activate(
                State.GRANTED,
                () -> {
                    try {
                        send.accept(this::claimSend);
                    } catch (RuntimeException e) {
                        replied();
                        notSent.accept(e);
                    }
                },
                notSent);
    }

    /** A stop or confirmed loss during dispatch preparation can still prevent the raw handoff. */
    private synchronized void claimSend() {
        if (state != State.GRANTED || closed) {
            throw new EntryRefusedException();
        }
        state = State.PERMITTED;
    }

    /**
     * Records that the dispatch's reply arrived, however late. A token that never reached activation is revoked, and
     * one activated for a send that no method entered under is released. Entered work keeps its ownership until it
     * settles, because a service can reply from a policy timeout while its method is still running.
     */
    void replied() {
        close(true);
    }

    /** Closes entry and returns an unused grant. Only an actual reply can end a sent message. */
    @Override
    public void close() {
        close(false);
    }

    private void close(boolean reply) {
        boolean revoke;
        boolean release;
        synchronized (this) {
            closed = true;
            revoke = state == State.UNUSED || state == State.REQUESTED;
            release = state == State.GRANTED || (reply && state == State.PERMITTED);
            if (revoke || release) {
                state = State.ENDED;
            }
        }
        if (revoke) {
            revoke(repository, jobId, executionId);
            settled.tryComplete();
        }
        if (release) {
            startRelease(owner);
        }
        if (revoke || release) {
            workEnded.tryComplete();
        }
    }

    /**
     * Returns whether this token's release is overdue, so that the node heartbeat should make it: the release became
     * safe at least {@link #STORE_DEADLINE_MS} ago and no release is confirmed. That holds whether an attempt is
     * unanswered, waiting for a retry, parked, never issued for lack of capacity, or lost its timer with an undeployed
     * verticle. It never holds while the token is being activated, a grant waits for entry, work runs or a sent
     * message is unanswered. Callable from any thread.
     *
     * @return {@code true} when the token may be released on this guard's behalf
     */
    synchronized boolean releaseDue() {
        return releaseBegan
                && !released
                && nanoTime.getAsLong() - releaseBeganNanos >= TimeUnit.MILLISECONDS.toNanos(STORE_DEADLINE_MS);
    }

    /**
     * Records a confirmed observation that the store no longer holds this token. If the guard was already releasing
     * the token, that is the outcome it wanted: the guard settles and stops retrying, and its unanswered calls keep
     * their {@link ReleaseCapacity} until they are answered. Otherwise this is {@link #ownershipLost()}. Callable from
     * any thread.
     *
     * @return {@code true} exactly once, when this call recorded a loss
     */
    boolean ownershipMissing() {
        boolean releasePending;
        synchronized (this) {
            releasePending = releaseBegan;
        }
        if (!releasePending) {
            return ownershipLost();
        }
        releaseConfirmed();
        return false;
    }

    /**
     * Records that the store no longer holds this token. Closes entry, and ends a token that never reached activation.
     * Work that may already run is left to end on its own, and its eventual release matches no successor's token.
     * Nothing is written to the store here.
     *
     * <p>The caller must have observed the token missing in an answer to a request issued while this guard existed. A
     * guard that has ended is not lost: its own release or revoke explains the missing token.
     *
     * @return {@code true} exactly once, when this call recorded the loss
     */
    boolean ownershipLost() {
        boolean unused;
        synchronized (this) {
            if (state == State.ENDED || lost) {
                return false;
            }
            lost = true;
            closed = true;
            unused = state == State.UNUSED || state == State.REQUESTED || state == State.GRANTED;
            if (unused) {
                state = State.ENDED;
            }
        }
        if (unused) {
            settled.tryComplete();
            workEnded.tryComplete();
        }
        return true;
    }

    /**
     * Completes once no work can run under this token any more: it was never entered or sent and no longer can be, the
     * entered method settled, or the sent message's consumer replied. Unlike {@link #settled()} it does not wait for
     * the release, and unlike {@link #close()} it is not reached by a timeout or a stop while work may still run.
     * Never fails, and may complete on any thread.
     *
     * @return the end-of-work signal
     */
    Future<Void> workEnded() {
        return workEnded.future();
    }

    /**
     * Completes once this guard owes the store nothing more: a release was confirmed, the token was found missing
     * after its release had begun, the token never reached activation, or the store definitely refused the
     * activation. Stays pending while an activation, a reply, the
     * underlying work or a release is outstanding, however the guard was closed. Never fails, and may complete on any
     * thread.
     *
     * @return the settlement signal
     */
    Future<Void> settled() {
        return settled.future();
    }

    String jobId() {
        return jobId;
    }

    UUID executionId() {
        return executionId;
    }

    /**
     * Returns whether only the consumer's reply can release this token, so the reply consumer must stay registered.
     *
     * @return {@code true} while activated for a send with no method entered
     */
    synchronized boolean awaitingReply() {
        return state == State.PERMITTED;
    }

    /**
     * Best-effort removal of a reservation that will not be dispatched. A missed revoke costs only the wait until the
     * reservation expires, so failures are not retried.
     *
     * @param repository  the store holding the job's ownership
     * @param jobId       the job id
     * @param executionId the reserved execution id
     */
    static void revoke(CronRepository repository, String jobId, UUID executionId) {
        call(() -> repository.revoke(jobId, executionId))
                .onFailure(err -> log.debug(
                        "Cron reservation was not revoked and will expire: job '{}', execution {}",
                        CronScheduler.forLog(jobId),
                        executionId));
    }

    // --- Helpers ---

    private Future<Object> run(Supplier<Future<Object>> work, @Nullable Context context) {
        Future<Object> raw;
        try {
            raw = work.get();
        } catch (Throwable t) {
            finish(context, t);
            if (t instanceof VirtualMachineError vme) {
                throw vme;
            }
            return Future.failedFuture(t);
        }
        if (raw == null) {
            NullPointerException missing = new NullPointerException("Guarded invocation returned a null Future");
            finish(context, missing);
            return Future.failedFuture(missing);
        }
        Promise<Object> result = Promise.promise();
        raw.onComplete(ar -> {
            // Issued before the result is passed on, so the release is under way when the reply is sent.
            finish(context, ar.cause());
            if (ar.succeeded()) {
                result.complete(ar.result());
            } else {
                result.fail(ar.cause());
            }
        });
        return result.future();
    }

    private void finish(@Nullable Context context, @Nullable Throwable failure) {
        synchronized (this) {
            state = State.ENDED;
            attemptFailure = failure;
        }
        startRelease(context);
        workEnded.tryComplete();
    }

    /** Caller holds the monitor. */
    private Throwable refusal() {
        if (state == State.ENTERED) {
            return new EntryRefusedException("Cron method already invoked, retry refused");
        }
        return attemptFailure != null ? attemptFailure : new EntryRefusedException();
    }

    /**
     * The scheduler watches one store request. Only the first answer or deadline can authorize a handoff or
     * start cleanup. A delayed timer does not extend the budget, even for an answer that reports a refusal.
     */
    private void activate(State grant, Runnable accepted, Consumer<Exception> refused) {
        long started = System.nanoTime();
        // Raw timer: this activation only. It belongs to the scheduler, so a service redeploy cannot cancel it.
        long timer = vertx.setTimer(STORE_DEADLINE_MS, id -> decideActivation(null, grant, accepted, refused));
        call(() -> repository.activate(jobId, executionId))
                .onComplete(answer -> onContext(owner, () -> {
                    cancelTimer(timer);
                    boolean late = System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(STORE_DEADLINE_MS);
                    decideActivation(late ? null : answer, grant, accepted, refused);
                }));
    }

    /** A null answer means that activation expired, including when a late answer beats the timer. */
    private void decideActivation(
            @Nullable AsyncResult<Boolean> answer, State grant, Runnable accepted, Consumer<Exception> refused) {
        boolean authorized;
        synchronized (this) {
            if (state != State.ACTIVATING) {
                return;
            }
            authorized = answer != null && answer.succeeded() && Boolean.TRUE.equals(answer.result()) && !closed;
            state = authorized ? grant : State.ENDED;
        }
        if (authorized) {
            accepted.run();
            return;
        }
        if (answer != null && answer.succeeded() && Boolean.FALSE.equals(answer.result())) {
            settled.tryComplete();
        } else {
            startRelease(owner);
        }
        workEnded.tryComplete();
        refused.accept(
                answer == null
                        ? new EntryRefusedException("Cron ownership activation timed out")
                        : new EntryRefusedException());
    }

    private void cancelTimer(long timer) {
        if (timer != NO_TIMER) {
            vertx.cancelTimer(timer);
        }
    }

    private void startRelease(@Nullable Context context) {
        // Register once before posting, even if the first direct attempt never runs.
        synchronized (this) {
            if (releaseBegan) {
                return;
            }
            releaseBegan = true;
            releaseBeganNanos = nanoTime.getAsLong();
        }
        Context target = context != null ? context : owner;
        // The first attempt stays where the work ended, so it is issued before the result is passed on. Retries
        // belong to the scheduler: a timer on a service's context would be cancelled by that service's undeploy.
        Context retries = owner != null ? owner : target;
        // Avoid posting to a service context that may already have been undeployed.
        Context first = target == Vertx.currentContext() ? target : retries;
        onContext(first, () -> attemptRelease(retries));
    }

    /**
     * Issues one watched release call on the current context, or parks the sequence without a call when the job has no
     * release capacity left. Retries are scheduled on {@code retries}.
     */
    private void attemptRelease(@Nullable Context retries) {
        int attempt = 0;
        long step = 0L;
        boolean parked;
        boolean warnParked = false;
        synchronized (this) {
            if (released) {
                return;
            }
            parked = !capacity.tryAcquire();
            if (parked) {
                warnParked = park();
            } else {
                attempt = ++releaseAttempts;
                releasePhase = ReleasePhase.WATCHED;
                step = ++releaseStep;
            }
        }
        if (parked) {
            if (warnParked) {
                warnReleaseParked();
            }
            return;
        }
        int issued = attempt;
        long watched = step;
        armReleaseTimer(retries, STORE_DEADLINE_MS, watched, () -> releaseDeadlinePassed(retries, watched));
        call(() -> repository.release(jobId, executionId)).onComplete(ar -> {
            // Before anything else, and also for a token that has settled meanwhile: the call is over.
            capacity.free();
            if (ar.succeeded()) {
                releaseConfirmed();
            } else {
                releaseFailed(retries, issued);
            }
        });
    }

    /** Caller holds the monitor. Returns whether the pause has not been logged for this token yet. */
    private boolean park() {
        releasePhase = ReleasePhase.PARKED;
        releaseStep++;
        boolean warn = !parkedWarned;
        parkedWarned = true;
        return warn;
    }

    /** A confirmation from any attempt, however late, ends the sequence. */
    private void releaseConfirmed() {
        long timer;
        synchronized (this) {
            if (released) {
                return;
            }
            released = true;
            releaseStep++;
            timer = releaseTimer;
            releaseTimer = NO_TIMER;
        }
        cancelTimer(timer);
        settled.tryComplete();
    }

    /**
     * Schedules a retry if the failed attempt is the one being watched, or if the sequence was parked. An older
     * attempt's failure otherwise changes nothing here, so it never displaces a newer timer.
     */
    private void releaseFailed(@Nullable Context retries, int attempt) {
        boolean warn;
        long timer = NO_TIMER;
        Backoff backoff = null;
        synchronized (this) {
            if (released) {
                return;
            }
            warn = !releaseWarned;
            releaseWarned = true;
            boolean watched = releasePhase == ReleasePhase.WATCHED && attempt == releaseAttempts;
            if (watched || releasePhase == ReleasePhase.PARKED) {
                timer = releaseTimer;
                releaseTimer = NO_TIMER;
                backoff = nextBackoff();
            }
        }
        if (warn) {
            warnReleaseRetry();
        }
        cancelTimer(timer);
        if (backoff != null) {
            armBackoff(retries, backoff);
        }
    }

    /** Schedules a retry for an unanswered attempt, or parks the sequence at the unanswered limit. */
    private void releaseDeadlinePassed(@Nullable Context retries, long step) {
        boolean warn;
        boolean warnParked = false;
        Backoff backoff = null;
        synchronized (this) {
            if (step != releaseStep) {
                return;
            }
            releaseTimer = NO_TIMER;
            warn = !releaseWarned;
            releaseWarned = true;
            if (capacity.exhausted()) {
                warnParked = park();
            } else {
                backoff = nextBackoff();
            }
        }
        if (warn) {
            warnReleaseRetry();
        }
        if (warnParked) {
            warnReleaseParked();
        }
        if (backoff != null) {
            armBackoff(retries, backoff);
        }
    }

    /** Issues the next attempt, unless an answer has replaced the retry step. */
    private void backoffElapsed(@Nullable Context retries, long step) {
        synchronized (this) {
            if (step != releaseStep) {
                return;
            }
            releaseTimer = NO_TIMER;
            releaseStep++;
        }
        attemptRelease(retries);
    }

    /** Caller holds the monitor. */
    private Backoff nextBackoff() {
        releasePhase = ReleasePhase.BACKOFF;
        Backoff backoff = new Backoff(++releaseStep, releaseBackoffMs);
        releaseBackoffMs = Math.min(releaseBackoffMs * 2, RELEASE_RETRY_MAX_MS);
        return backoff;
    }

    private void armBackoff(@Nullable Context retries, Backoff backoff) {
        armReleaseTimer(retries, backoff.delayMs(), backoff.step(), () -> backoffElapsed(retries, backoff.step()));
    }

    /** Arms {@code action} as the timer of {@code step}, unless an answer or a later step has replaced that step. */
    private void armReleaseTimer(@Nullable Context context, long delayMs, long step, Runnable action) {
        onContext(context, () -> {
            synchronized (this) {
                if (step != releaseStep) {
                    return;
                }
            }
            // Raw timer: attempt deadline or retry backoff of this one execution's idempotent release. The execution
            // timeout and scheduler stop do not cancel it. It is armed on the scheduler's context, so undeploying the
            // scheduler's verticle cancels it and undeploying the target service's verticle does not.
            long timer = vertx.setTimer(delayMs, id -> action.run());
            boolean stale;
            synchronized (this) {
                stale = step != releaseStep;
                if (!stale) {
                    releaseTimer = timer;
                }
            }
            if (stale) {
                cancelTimer(timer);
            }
        });
    }

    private void warnReleaseRetry() {
        log.warn(
                "Cron ownership release failed or is unanswered. It is retried or left to the node heartbeat:"
                        + " job '{}', execution {}",
                CronScheduler.forLog(jobId),
                executionId);
    }

    private void warnReleaseParked() {
        log.warn(
                "Cron ownership release paused for job '{}', execution {}: {} release requests of the job are"
                        + " unanswered. The job may stay blocked until a request answers or a node heartbeat releases"
                        + " the ownership",
                CronScheduler.forLog(jobId),
                executionId,
                RELEASE_MAX_UNANSWERED);
    }

    /** The unanswered release calls of one job, shared by the guards of its successive tokens. Thread-safe. */
    static final class ReleaseCapacity {

        private final AtomicInteger unanswered = new AtomicInteger();

        private boolean tryAcquire() {
            int current;
            do {
                current = unanswered.get();
                if (current >= RELEASE_MAX_UNANSWERED) {
                    return false;
                }
            } while (!unanswered.compareAndSet(current, current + 1));
            return true;
        }

        private void free() {
            unanswered.decrementAndGet();
        }

        private boolean exhausted() {
            return unanswered.get() >= RELEASE_MAX_UNANSWERED;
        }
    }

    /** The timer step and delay of one scheduled retry. */
    private record Backoff(long step, long delayMs) {}

    /** A store call whose synchronous throw or {@code null} return becomes a failed future. */
    private static <T> Future<T> call(Supplier<Future<T>> storeCall) {
        try {
            Future<T> future = storeCall.get();
            return future != null
                    ? future
                    : Future.failedFuture(new NullPointerException("CronRepository must not return a null Future"));
        } catch (RuntimeException e) {
            return Future.failedFuture(e);
        }
    }

    private static void onContext(@Nullable Context context, Runnable action) {
        if (context == null || Vertx.currentContext() == context) {
            action.run();
        } else {
            context.runOnContext(ignored -> action.run());
        }
    }

    /** Entry under this token was refused: it is closed, used, expired, replaced or its activation is unconfirmed. */
    private static final class EntryRefusedException extends ConflictException
            implements NonRecoverableDispatchFailure {
        private EntryRefusedException() {
            this("Cron invocation refused because no unused single-instance permit is available");
        }

        private EntryRefusedException(String message) {
            super(message);
        }
    }
}
