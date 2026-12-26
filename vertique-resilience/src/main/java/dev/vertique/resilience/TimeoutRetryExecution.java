// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import dev.vertique.resilience.exception.ResilienceClosedException;
import dev.vertique.resilience.exception.ResiliencePolicyException;
import dev.vertique.resilience.exception.ResilienceTimeoutException;
import dev.vertique.resilience.spi.event.ResilienceConcern;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/** Executes timeout and retry policies on the runtime timer scheduler. */
final class TimeoutRetryExecution<T> implements Resilience.RuntimeExecution {

    private final Resilience resilience;
    private final Context context;
    private final String operationKey;
    private final TimeoutConfig timeoutConfiguration;
    private final RetryConfig retryConfiguration;
    private final Supplier<Future<T>> operation;
    private final ResilienceExecutionObservation observation;
    private final BooleanSupplier contextOpen;
    private final Function<Runnable, Runnable> executionRegistrar;
    private final Promise<T> result = Promise.promise();
    private final AtomicBoolean settled = new AtomicBoolean();
    private final AtomicBoolean closeRequested = new AtomicBoolean();
    private final AtomicBoolean startClaimed = new AtomicBoolean();
    private final AtomicBoolean policyCallbackFailed = new AtomicBoolean();
    private final AtomicInteger lastAttemptOrdinal = new AtomicInteger();
    private final ResilienceCancellation cancellation;
    private Runnable deregistration = () -> {};
    private Runnable cancellationRegistration = () -> {};
    // Confined to the execution context.
    private long attemptTimer = -1L;
    private long retryTimer = -1L;

    private TimeoutRetryExecution(
            Resilience resilience,
            Context context,
            String operationKey,
            TimeoutConfig timeoutConfiguration,
            RetryConfig retryConfiguration,
            Supplier<Future<T>> operation,
            ResilienceExecutionObservation observation,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar) {
        this.resilience = Objects.requireNonNull(resilience, "resilience");
        this.context = Objects.requireNonNull(context, "context");
        this.operationKey = Objects.requireNonNull(operationKey, "operationKey");
        this.timeoutConfiguration = timeoutConfiguration;
        this.retryConfiguration = retryConfiguration;
        this.operation = Objects.requireNonNull(operation, "operation");
        this.observation = observation;
        this.cancellation = observation == null ? null : observation.cancellation();
        this.contextOpen = Objects.requireNonNull(contextOpen, "contextOpen");
        this.executionRegistrar = executionRegistrar == null ? ignored -> () -> {} : executionRegistrar;
    }

    static <T> Future<T> execute(
            Resilience resilience,
            String operationKey,
            TimeoutConfig timeoutConfiguration,
            RetryConfig retryConfiguration,
            Supplier<Future<T>> operation,
            ResilienceExecutionObservation observation,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar) {
        Context context = resilience.executionContext();
        TimeoutRetryExecution<T> execution = new TimeoutRetryExecution<>(
                resilience,
                context,
                operationKey,
                timeoutConfiguration,
                retryConfiguration,
                operation,
                observation,
                contextOpen,
                executionRegistrar);
        if (!resilience.register(execution)) {
            return resilience.failedOnContext(context, operationKey);
        }
        context.runOnContext(ignored -> execution.start());
        return execution.result.future();
    }

    private void start() {
        if (!startClaimed.compareAndSet(false, true)
                || settled.get()
                || closeRequested.get()
                || resilience.isClosed()
                || !contextOpen.getAsBoolean()) {
            settleClosed();
            return;
        }
        deregistration =
                Objects.requireNonNull(executionRegistrar.apply(this::requestClose), "execution deregistration handle");
        if (closeRequested.get() || settled.get() || !contextOpen.getAsBoolean()) {
            settleClosed();
            return;
        }
        if (cancellation != null) {
            Throwable cancelled = cancellation.reason();
            if (cancelled != null) {
                settleFailure(cancelled);
                return;
            }
            cancellationRegistration = cancellation.onCancel(reason -> onExecutionContext(() -> settleFailure(reason)));
        }
        Future<AttemptResult<T>> outcome;
        try {
            outcome = resilience.startIfOpen(this, this::runAttempts);
            if (outcome == null) {
                settleClosed();
                return;
            }
        } catch (Throwable failure) {
            handle(Future.failedFuture(failure));
            return;
        }
        outcome.onComplete(ignored -> onExecutionContext(() -> handle(outcome)));
    }

    /** Runs attempts until one yields a final result; the outcome completes exactly once. */
    private Future<AttemptResult<T>> runAttempts() {
        Promise<AttemptResult<T>> overall = Promise.promise();
        runAttempt(overall);
        return overall.future();
    }

    /**
     * Starts one attempt on the execution context. An attempt starts only while the execution is
     * unsettled and still admitted. Callers run inside a failure boundary: {@link #start()} or a
     * callback passed to {@link #onContext}.
     */
    private void runAttempt(Promise<AttemptResult<T>> overall) {
        if (settled.get()) {
            return;
        }
        if (closeRequested.get() || resilience.isClosed() || !contextOpen.getAsBoolean()) {
            settleClosed();
            return;
        }
        invokeAttempt(overall);
    }

    /** Runs a timer or completion callback on the execution context; a failure inside it ends the execution. */
    private void onContext(Promise<AttemptResult<T>> overall, Runnable callback) {
        Runnable guarded = () -> {
            try {
                callback.run();
            } catch (Throwable failure) {
                overall.tryComplete(AttemptResult.failure(failure));
            }
        };
        if (Vertx.currentContext() == context) {
            guarded.run();
        } else {
            onExecutionContext(guarded);
        }
    }

    /**
     * Runs a task on the execution context. The worker pool of an undeployed worker verticle with a
     * named pool is closed and rejects the task; the task then runs here, so a timeout, a cancellation
     * or a close still settles the execution.
     */
    private void onExecutionContext(Runnable task) {
        try {
            context.runOnContext(ignored -> task.run());
        } catch (RejectedExecutionException closedContext) {
            task.run();
        }
    }

    /** Returns whether the execution settled or close was requested, so no further attempt work may run. */
    private boolean finished() {
        return settled.get() || closeRequested.get();
    }

    private void invokeAttempt(Promise<AttemptResult<T>> overall) {
        if (cancellation != null && cancellation.isCancelled()) {
            overall.tryComplete(AttemptResult.failure(cancellation.reason()));
            return;
        }
        int ordinal = observation == null ? lastAttemptOrdinal.incrementAndGet() : observation.attemptStarted();
        lastAttemptOrdinal.set(ordinal);
        Attempt attempt = new Attempt(ordinal);
        Future<T> supplied;
        try {
            supplied = Objects.requireNonNull(operation.get(), "operation returned null future");
        } catch (Exception failure) {
            attempt.complete(failure);
            retryOrFinish(failure, ordinal, overall);
            return;
        } catch (Error fatal) {
            attempt.complete(fatal);
            overall.tryComplete(AttemptResult.failure(fatal));
            return;
        }
        if (timeoutConfiguration != null && !finished()) {
            attemptTimer = resilience.setTimer(
                    timeoutConfiguration.timeoutMs(),
                    ignored -> onContext(overall, () -> {
                        attemptTimer = -1L;
                        if (!finished() && attempt.timeout()) {
                            retryOrFinish(
                                    new ResilienceTimeoutException(operationKey, timeoutConfiguration.timeoutMs()),
                                    ordinal,
                                    overall);
                        }
                    }));
        }
        // An attempt that ends after the execution settled still reports its end, but nothing follows it
        supplied.onComplete(outcome -> onContext(overall, () -> {
            Throwable failure = outcome.succeeded() ? null : outcome.cause();
            boolean ended =
                    timeoutConfiguration != null && isTimeout(failure) ? attempt.timeout() : attempt.complete(failure);
            if (!ended) {
                return;
            }
            cancelAttemptTimer();
            if (failure == null) {
                overall.tryComplete(AttemptResult.success(outcome.result()));
            } else {
                retryOrFinish(failure, ordinal, overall);
            }
        }));
    }

    private void cancelAttemptTimer() {
        if (attemptTimer != -1L) {
            resilience.cancelTimer(attemptTimer);
            attemptTimer = -1L;
        }
    }

    private void cancelTimers() {
        cancelAttemptTimer();
        if (retryTimer != -1L) {
            resilience.cancelTimer(retryTimer);
            retryTimer = -1L;
        }
    }

    /**
     * Schedules the next attempt when the failed one is retryable, otherwise completes the outcome.
     * Once the execution settled or is closing, a failed attempt leads to no retry decision.
     */
    private void retryOrFinish(Throwable failure, int ordinal, Promise<AttemptResult<T>> overall) {
        if (finished()) {
            return;
        }
        long delay = retryDelay(failure, ordinal, overall);
        if (delay < 0L || finished()) {
            return;
        }
        if (delay == 0L) {
            runAttempt(overall);
            return;
        }
        retryTimer = resilience.setTimer(
                delay,
                ignored -> onContext(overall, () -> {
                    retryTimer = -1L;
                    runAttempt(overall);
                }));
    }

    /**
     * Returns the delay before the next attempt, or -1 after completing the outcome with the final
     * failure. A fatal error from a retry callback propagates to the caller's failure boundary.
     */
    private long retryDelay(Throwable failure, int ordinal, Promise<AttemptResult<T>> overall) {
        if (cancellation != null && cancellation.isCancelled()) {
            overall.tryComplete(AttemptResult.failure(failure));
            return -1L;
        }
        Throwable normalized = normalizeTimeout(failure);
        if (isFatal(normalized) || retryConfiguration == null || ordinal > retryConfiguration.maxRetries()) {
            overall.tryComplete(AttemptResult.failure(normalized));
            return -1L;
        }
        try {
            if (retryConfiguration.abortOn().stream().anyMatch(type -> type.isInstance(normalized))
                    || (!retryConfiguration.retryOn().isEmpty()
                            && retryConfiguration.retryOn().stream().noneMatch(type -> type.isInstance(normalized)))
                    || (retryConfiguration.retryOn().isEmpty()
                            && !retryConfiguration.fallbackPolicy().shouldRetry(normalized, ordinal - 1))) {
                overall.tryComplete(AttemptResult.failure(normalized));
                return -1L;
            }
            long delay = delay(retryConfiguration.backoff(), ordinal - 1);
            if (delay < 0L) {
                overall.tryComplete(AttemptResult.failure(normalized));
                return -1L;
            }
            if (retryConfiguration.retryAfterMaxMs() > 0L) {
                long hintMs = retryDelayHintMs(normalized);
                if (hintMs > retryConfiguration.retryAfterMaxMs()) {
                    overall.tryComplete(AttemptResult.failure(normalized));
                    return -1L;
                }
                delay = Math.max(delay, hintMs);
            }
            if (observation != null) {
                observation.retryScheduled(ordinal, ordinal + 1, delay, normalized);
            }
            return delay;
        } catch (Throwable callbackFailure) {
            if (isFatal(callbackFailure)) {
                throw (Error) callbackFailure;
            }
            policyCallbackFailed.set(true);
            PolicyCallbackKind callbackKind = callbackFailure instanceof BackoffFailure
                    ? PolicyCallbackKind.BACKOFF
                    : PolicyCallbackKind.RETRY_ELIGIBILITY;
            Throwable metadataFailure =
                    callbackFailure instanceof BackoffFailure backoffFailure ? backoffFailure.cause() : callbackFailure;
            if (observation != null) {
                observation.policyEvaluationFailed(ResilienceConcern.RETRY, callbackKind, metadataFailure);
            }
            overall.tryComplete(AttemptResult.failure(new ResiliencePolicyException(
                    operationKey, callbackKind, metadataFailure.getClass(), Optional.of(normalized.getClass()))));
            return -1L;
        }
    }

    /** Returns the first usable hint in the cause chain in milliseconds, or -1 when there is none. */
    private static long retryDelayHintMs(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current instanceof RetryDelayHint hint) {
                return usableHintMs(hint);
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        return -1L;
    }

    private static long usableHintMs(RetryDelayHint hint) {
        try {
            // A hint implementation that returns null is treated as having no hint
            Optional<Duration> value = Optional.ofNullable(hint.retryAfter()).orElse(Optional.empty());
            if (value.isEmpty() || value.orElseThrow().isNegative()) {
                return -1L;
            }
            Duration duration = value.orElseThrow();
            long millis = duration.toMillis();
            return duration.getNano() % 1_000_000 == 0 ? millis : Math.addExact(millis, 1L);
        } catch (Exception unusable) {
            return -1L;
        }
    }

    private long delay(RetryBackoff backoff, int retryCount) {
        try {
            return backoff.delayMs(retryCount, resilience::randomDouble);
        } catch (Throwable failure) {
            throw new BackoffFailure(failure);
        }
    }

    private void handle(Future<AttemptResult<T>> outcome) {
        if (settled.get()) {
            return;
        }
        if (closeRequested.get() || !contextOpen.getAsBoolean()) {
            settleClosed();
            return;
        }
        if (outcome.succeeded()) {
            AttemptResult<T> value = outcome.result();
            if (value.failure() == null) {
                settleSuccess(value.value());
            } else {
                if (isFatal(value.failure())) {
                    settleFailure(value.failure());
                    rethrowFatal((Error) value.failure());
                    return;
                }
                if (retryConfiguration != null && !policyCallbackFailed.get() && observation != null) {
                    observation.retryExhausted(lastAttemptOrdinal.get(), value.failure());
                }
                settleFailure(value.failure());
            }
            return;
        }
        Throwable failure = outcome.cause();
        settleFailure(failure);
        if (isFatal(failure)) {
            rethrowFatal((Error) failure);
        }
    }

    private Throwable normalizeTimeout(Throwable failure) {
        if (isTimeout(failure) && timeoutConfiguration != null) {
            return new ResilienceTimeoutException(operationKey, timeoutConfiguration.timeoutMs());
        }
        return failure;
    }

    private static boolean isTimeout(Throwable failure) {
        return failure instanceof io.vertx.circuitbreaker.TimeoutException || failure instanceof TimeoutException;
    }

    private void settleSuccess(T value) {
        if (settled.compareAndSet(false, true)) {
            cancellationRegistration.run();
            result.tryComplete(value);
            resilience.remove(this);
            deregistration.run();
        }
    }

    private void settleFailure(Throwable failure) {
        if (settled.compareAndSet(false, true)) {
            cancellationRegistration.run();
            cancelTimers();
            result.tryFail(Objects.requireNonNull(failure, "failure"));
            resilience.remove(this);
            deregistration.run();
        }
    }

    private void settleClosed() {
        settleFailure(new ResilienceClosedException(operationKey));
    }

    private void rethrowFatal(Error fatal) {
        context.runOnContext(ignored -> {
            throw fatal;
        });
    }

    @Override
    public void requestClose() {
        if (closeRequested.compareAndSet(false, true)) {
            startClaimed.compareAndSet(false, true);
            onExecutionContext(this::settleClosed);
        }
    }

    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError || failure instanceof LinkageError;
    }

    private record AttemptResult<T>(T value, Throwable failure) {
        private static <T> AttemptResult<T> success(T value) {
            return new AttemptResult<>(value, null);
        }

        private static <T> AttemptResult<T> failure(Throwable failure) {
            return new AttemptResult<>(null, Objects.requireNonNull(failure, "failure"));
        }
    }

    private static final class BackoffFailure extends RuntimeException {
        private BackoffFailure(Throwable cause) {
            super(cause);
        }

        private Throwable cause() {
            return getCause();
        }
    }

    /** One attempt; it ends once, by completion or by its timeout. Confined to the execution context. */
    private final class Attempt {
        private final int ordinal;
        private boolean ended;

        private Attempt(int ordinal) {
            this.ordinal = ordinal;
        }

        /** Ends the attempt with the operation's outcome; returns false when it had already ended. */
        private boolean complete(Throwable failure) {
            if (ended) {
                return false;
            }
            ended = true;
            if (observation != null) {
                observation.attemptEnded(ordinal, failure);
            }
            return true;
        }

        /** Ends the attempt by its timeout; returns false when it had already ended. */
        private boolean timeout() {
            if (ended) {
                return false;
            }
            ended = true;
            if (observation != null) {
                long timeoutMs = timeoutConfiguration.timeoutMs();
                ResilienceTimeoutException failure = new ResilienceTimeoutException(operationKey, timeoutMs);
                observation.timeoutTriggered(ordinal, timeoutMs);
                observation.attemptCompleted(ordinal, failure);
            }
            return true;
        }
    }
}
