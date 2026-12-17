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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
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
 *   <li>For a service target the guard activates inside {@link #invoke}, immediately before the service method.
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
 * each have the same deadline, with at most {@link #RELEASE_MAX_UNANSWERED} store calls unanswered at a time.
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

    /** Most release calls the store may hold unanswered. At the limit no attempt is made until one is answered. */
    static final int RELEASE_MAX_UNANSWERED = 3;

    private static final long NO_TIMER = -1L;

    private enum State {
        /** No activation has been attempted, so the token can only be reserved. */
        UNUSED,
        /** The activation is outstanding; the token may or may not be running. */
        ACTIVATING,
        /** Activated for a send; no method has entered through the guard. */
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
        /** Too many attempts are unanswered. No timer runs, and only an answer moves the release on. */
        PARKED
    }

    private final Vertx vertx;
    private final CronRepository repository;
    private final String jobId;
    private final UUID executionId;
    private final boolean activateOnInvoke;

    /** The dispatching scheduler's context; {@code null} only when constructed off a Vert.x context. */
    @Nullable
    private final Context owner;

    private final AtomicBoolean releasing = new AtomicBoolean();
    private final Promise<Void> settled = Promise.promise();
    private final Promise<Void> workEnded = Promise.promise();

    // Guarded by this.
    private State state = State.UNUSED;
    private boolean closed;
    private boolean lost;
    private Throwable attemptFailure;
    private long activationTimer = NO_TIMER;
    private ReleasePhase releasePhase;
    private int releaseAttempts;
    private int releaseUnanswered;
    /** Identifies the only release timer that may still act. */
    private long releaseStep;

    private long releaseTimer = NO_TIMER;
    private long releaseBackoffMs = RELEASE_RETRY_INITIAL_MS;
    private boolean releaseWarned;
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
                state = State.ACTIVATING;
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
        long started = watchActivation(() -> onContext(context, () -> result.fail(new EntryRefusedException())));
        activate()
                .onComplete(ar -> onContext(context, () -> {
                    State decided = decideActivation(ar, State.ENTERED, started);
                    if (decided == null) {
                        return;
                    }
                    if (decided == State.ENTERED) {
                        run(work, context).onComplete(result);
                        return;
                    }
                    releaseIfPossiblyRunning(ar.succeeded(), ar.result(), context);
                    workEnded.tryComplete();
                    result.fail(new EntryRefusedException());
                }));
        return result.future();
    }

    /**
     * Activates the token and then runs {@code send} once, on the scheduler's context. Nothing is sent if the guard is
     * closed, the activation is refused, or its outcome is unknown, which includes an activation that is not answered
     * within its deadline.
     *
     * @param send    performs the single send; a throw means nothing was sent
     * @param notSent called instead of, or after a throw from, {@code send}
     */
    void activateThenSend(Runnable send, Consumer<Exception> notSent) {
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
        long started = watchActivation(() -> notSent.accept(new EntryRefusedException()));
        activate()
                .onComplete(ar -> onContext(owner, () -> {
                    State decided = decideActivation(ar, State.PERMITTED, started);
                    if (decided == null) {
                        return;
                    }
                    if (decided == State.ENDED) {
                        releaseIfPossiblyRunning(ar.succeeded(), ar.result(), owner);
                        workEnded.tryComplete();
                        notSent.accept(new EntryRefusedException());
                        return;
                    }
                    try {
                        send.run();
                    } catch (RuntimeException e) {
                        boolean unused;
                        synchronized (this) {
                            unused = state == State.PERMITTED;
                            if (unused) {
                                state = State.ENDED;
                            }
                        }
                        if (unused) {
                            startRelease(owner);
                            workEnded.tryComplete();
                        }
                        notSent.accept(e);
                    }
                }));
    }

    /**
     * Records that the dispatch's reply arrived, however late. A token that never reached activation is revoked, and
     * one activated for a send that no method entered under is released. Entered work keeps its ownership until it
     * settles, because a service can reply from a policy timeout while its method is still running.
     */
    void replied() {
        boolean revoke;
        boolean release;
        synchronized (this) {
            closed = true;
            revoke = state == State.UNUSED;
            release = state == State.PERMITTED;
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
     * Prevents any later entry or send, for a timeout, a scheduler stop or a failed dispatch. Revokes a token that
     * never reached activation and leaves every other token alone.
     */
    @Override
    public void close() {
        boolean revoke;
        synchronized (this) {
            closed = true;
            revoke = state == State.UNUSED;
            if (revoke) {
                state = State.ENDED;
            }
        }
        if (revoke) {
            revoke(repository, jobId, executionId);
            settled.tryComplete();
            workEnded.tryComplete();
        }
    }

    /**
     * Records that the store no longer holds this token. Closes entry, and ends a token that never reached activation.
     * Work that may already run is left to end on its own, and its eventual release matches no successor's token.
     * Nothing is written to the store here.
     *
     * <p>The caller must have observed the token missing in a read that started while this guard existed. A guard
     * that has ended is not lost: its own release or revoke explains the missing token.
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
            unused = state == State.UNUSED;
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
     * Completes once this guard owes the store nothing more: a release was confirmed, the token never reached
     * activation, or the store definitely refused the activation. Stays pending while an activation, a reply, the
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

    private Future<Boolean> activate() {
        return call(() -> repository.activate(jobId, executionId));
    }

    /**
     * Arms the deadline of the pending activation on the scheduler's context, so undeploying the target service's
     * verticle does not cancel it.
     *
     * @param refuse reports that nothing was entered or sent, if the deadline decides the activation
     * @return the start of the activation budget on the monotonic clock
     */
    private long watchActivation(Runnable refuse) {
        boolean handoff = owner != null && owner != Vertx.currentContext();
        long started = System.nanoTime();
        onContext(owner, () -> {
            synchronized (this) {
                if (state != State.ACTIVATING) {
                    return;
                }
            }
            // Raw timer: deadline of this one execution's activation call, cancelled when the call answers.
            long elapsedMs = handoff ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) : 0L;
            long timer = vertx.setTimer(Math.max(1L, STORE_DEADLINE_MS - elapsedMs), id -> activationTimedOut(refuse));
            boolean answered;
            synchronized (this) {
                answered = state != State.ACTIVATING;
                if (!answered) {
                    activationTimer = timer;
                }
            }
            if (answered) {
                cancelTimer(timer);
            }
        });
        return started;
    }

    /** Ends a still-pending activation: nothing can enter or be sent, and the possibly running token is released. */
    private void activationTimedOut(Runnable refuse) {
        synchronized (this) {
            if (state != State.ACTIVATING) {
                return;
            }
            state = State.ENDED;
            activationTimer = NO_TIMER;
        }
        startRelease(owner);
        workEnded.tryComplete();
        refuse.run();
    }

    /**
     * Decides the pending activation from the store's answer, unless its deadline decided first.
     *
     * @param answer  the store's answer
     * @param granted the state a confirmed activation of an open guard leads to
     * @param started the start of the activation budget on the monotonic clock
     * @return {@code granted} or {@link State#ENDED}, or {@code null} when the answer is late and must be ignored
     */
    @Nullable
    private State decideActivation(AsyncResult<Boolean> answer, State granted, long started) {
        State decided;
        long timer;
        synchronized (this) {
            if (state != State.ACTIVATING) {
                return null;
            }
            // A stalled event loop can deliver the grant before its overdue timer.
            boolean timely = System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(STORE_DEADLINE_MS);
            decided = timely && answer.succeeded() && Boolean.TRUE.equals(answer.result()) && !closed
                    ? granted
                    : State.ENDED;
            state = decided;
            timer = activationTimer;
            activationTimer = NO_TIMER;
        }
        cancelTimer(timer);
        return decided;
    }

    private void cancelTimer(long timer) {
        if (timer != NO_TIMER) {
            vertx.cancelTimer(timer);
        }
    }

    /**
     * After an activation that did not lead to entry or a send. A failed call may still have committed a running token,
     * and a confirmed one certainly did; only a definite refusal leaves nothing to release.
     */
    private void releaseIfPossiblyRunning(boolean answered, @Nullable Boolean activated, @Nullable Context context) {
        if (!answered || !Boolean.FALSE.equals(activated)) {
            startRelease(context);
        } else {
            settled.tryComplete();
        }
    }

    private void startRelease(@Nullable Context context) {
        if (!releasing.compareAndSet(false, true)) {
            return;
        }
        Context target = context != null ? context : owner;
        // The first attempt stays where the work ended, so it is issued before the result is passed on. Retries
        // belong to the scheduler: a timer on a service's context would be cancelled by that service's undeploy.
        Context retries = owner != null ? owner : target;
        // Avoid posting to a service context that may already have been undeployed.
        Context first = target == Vertx.currentContext() ? target : retries;
        onContext(first, () -> attemptRelease(retries));
    }

    /** Issues one watched release call on the current context. Retries are scheduled on {@code retries}. */
    private void attemptRelease(@Nullable Context retries) {
        int attempt;
        long step;
        synchronized (this) {
            if (released) {
                return;
            }
            attempt = ++releaseAttempts;
            releaseUnanswered++;
            releasePhase = ReleasePhase.WATCHED;
            step = ++releaseStep;
        }
        armReleaseTimer(retries, STORE_DEADLINE_MS, step, () -> releaseDeadlinePassed(retries, step));
        call(() -> repository.release(jobId, executionId)).onComplete(ar -> {
            if (ar.succeeded()) {
                releaseConfirmed();
            } else {
                releaseFailed(retries, attempt);
            }
        });
    }

    /** A confirmation from any attempt, however late, ends the sequence. */
    private void releaseConfirmed() {
        long timer;
        synchronized (this) {
            releaseUnanswered--;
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
     * Schedules a retry if the failed attempt is the one being watched, or if the sequence was parked waiting for any
     * answer. An older attempt's failure otherwise only frees its slot, so it never displaces a newer timer.
     */
    private void releaseFailed(@Nullable Context retries, int attempt) {
        boolean warn;
        long timer = NO_TIMER;
        Backoff backoff = null;
        synchronized (this) {
            releaseUnanswered--;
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
        Backoff backoff = null;
        synchronized (this) {
            if (step != releaseStep) {
                return;
            }
            releaseTimer = NO_TIMER;
            warn = !releaseWarned;
            releaseWarned = true;
            if (releaseUnanswered >= RELEASE_MAX_UNANSWERED) {
                releasePhase = ReleasePhase.PARKED;
                releaseStep++;
            } else {
                backoff = nextBackoff();
            }
        }
        if (warn) {
            warnReleaseRetry();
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
                "Cron ownership release failed or is unanswered and will be retried: job '{}', execution {}",
                CronScheduler.forLog(jobId),
                executionId);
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
