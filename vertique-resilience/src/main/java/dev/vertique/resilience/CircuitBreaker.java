// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import dev.vertique.resilience.adapter.AdapterOperationIdentity;
import dev.vertique.resilience.adapter.CircuitFailureClassifier;
import dev.vertique.resilience.exception.CircuitOpenException;
import dev.vertique.resilience.exception.ResilienceClosedException;
import dev.vertique.resilience.spi.event.CircuitState;
import io.vertx.circuitbreaker.CircuitBreakerOptions;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.VertxInternal;
import io.vertx.core.internal.VertxWrapper;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Independently executable local circuit breaker with explicit instance-owned state. */
public final class CircuitBreaker implements Resilience.RuntimeExecution {

    private final Resilience resilience;
    private final String stateKey;
    private final io.vertx.circuitbreaker.CircuitBreaker engine;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean closeStarted = new AtomicBoolean();
    private final Promise<Void> closePromise = Promise.promise();
    private final AtomicReference<CircuitState> lastObservedState = new AtomicReference<>(CircuitState.CLOSED);
    private final Object stateEventMonitor = new Object();
    private final CircuitFailureClassifier failureClassifier;

    private CircuitBreaker(Resilience resilience, String stateKey, CircuitBreakerConfig configuration) {
        this(resilience, stateKey, configuration, null);
    }

    private CircuitBreaker(
            Resilience resilience,
            String stateKey,
            CircuitBreakerConfig configuration,
            CircuitFailureClassifier failureClassifier) {
        this.failureClassifier = failureClassifier;
        this.resilience = Objects.requireNonNull(resilience, "resilience");
        this.stateKey = Objects.requireNonNull(stateKey, "stateKey");
        CircuitBreakerOptions options = new CircuitBreakerOptions()
                .setMaxFailures(configuration.maxFailures())
                .setTimeout(-1L)
                .setResetTimeout(configuration.resetTimeoutMs())
                .setMaxRetries(0);
        this.engine = io.vertx.circuitbreaker.CircuitBreaker.create(stateKey, new EngineVertx(resilience), options);
        this.engine.openHandler(ignored -> publishState(CircuitState.OPEN));
        this.engine.halfOpenHandler(ignored -> publishState(CircuitState.HALF_OPEN));
        this.engine.closeHandler(ignored -> publishState(CircuitState.CLOSED));
    }

    /**
     * Starts construction of a circuit breaker for an application operation.
     *
     * @param resilience owning runtime
     * @param stateName construction-time state name
     * @return a single-use builder
     */
    public static Builder builder(Resilience resilience, String stateName) {
        Objects.requireNonNull(resilience, "resilience");
        return new Builder(resilience, ResilienceIdentity.applicationOperationKey(stateName));
    }

    static Builder builderForDerivedKey(Resilience resilience, String stateKey) {
        return new Builder(
                Objects.requireNonNull(resilience, "resilience"), Objects.requireNonNull(stateKey, "stateKey"));
    }

    static CircuitBreaker forAdapterIdentity(
            Resilience resilience, AdapterOperationIdentity identity, CircuitBreakerConfig configuration) {
        CircuitBreaker breaker =
                new CircuitBreaker(resilience, ResiliencePipeline.deriveAdapterOperationKey(identity), configuration);
        if (!resilience.register(breaker)) {
            throw new IllegalStateException("Resilience runtime is closed");
        }
        return breaker;
    }

    /**
     * Executes one logical supplier under this breaker.
     *
     * @param operation asynchronous operation supplier
     * @param <T> operation result type
     * @return the settled operation result
     */
    public <T> Future<T> execute(Supplier<Future<T>> operation) {
        return execute(stateKey, null, operation, () -> true, ignored -> () -> {});
    }

    <T> Future<T> execute(
            String operationKey,
            CircuitFailureClassifier classifier,
            Supplier<Future<T>> operation,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar) {
        return execute(operationKey, classifier, operation, contextOpen, executionRegistrar, null);
    }

    <T> Future<T> execute(
            String operationKey,
            CircuitFailureClassifier classifier,
            Supplier<Future<T>> operation,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar,
            ResilienceExecutionObservation observation) {
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(operation, "operation");
        Context context = resilience.executionContext();
        Execution<T> execution = new Execution<>(
                context, operationKey, classifier, operation, contextOpen, executionRegistrar, observation);
        if (!resilience.register(execution)) {
            execution.removeRegistration();
            return resilience.failedOnContext(context, operationKey);
        }
        context.runOnContext(ignored -> execution.start());
        return execution.future();
    }

    /**
     * Closes this breaker and releases its Vert.x engine resources.
     *
     * @return the idempotent close future
     */
    public Future<Void> close() {
        requestClose();
        return closePromise.future();
    }

    String stateKey() {
        return stateKey;
    }

    CircuitState currentState() {
        return switch (engine.state()) {
            case CLOSED -> CircuitState.CLOSED;
            case OPEN -> CircuitState.OPEN;
            case HALF_OPEN -> CircuitState.HALF_OPEN;
        };
    }

    Resilience resilience() {
        return resilience;
    }

    io.vertx.circuitbreaker.CircuitBreaker engine() {
        return engine;
    }

    @Override
    public void requestClose() {
        if (!closeStarted.compareAndSet(false, true)) {
            return;
        }
        closed.set(true);
        engine.close();
        resilience.remove(this);
        closePromise.tryComplete();
    }

    boolean isClosed() {
        return closed.get();
    }

    boolean isOpenForAdmission() {
        return engine.state() == io.vertx.circuitbreaker.CircuitBreakerState.OPEN;
    }

    /** Builder for one immutable breaker component. */
    public static final class Builder {
        private final Resilience resilience;
        private final String stateKey;
        private int maxFailures = 5;
        private Duration resetTimeout = Duration.ofSeconds(10);
        private Predicate<? super Throwable> countsAsFailure;
        private boolean built;

        private Builder(Resilience resilience, String stateKey) {
            this.resilience = resilience;
            this.stateKey = stateKey;
        }

        /**
         * Sets the number of final failures that opens the breaker.
         *
         * @param value positive failure threshold
         * @return this builder
         */
        public Builder maxFailures(int value) {
            ensureMutable();
            maxFailures = value;
            return this;
        }

        /**
         * Sets the delay before an OPEN breaker admits a HALF_OPEN probe.
         *
         * @param value positive reset duration
         * @return this builder
         */
        public Builder resetTimeout(Duration value) {
            ensureMutable();
            resetTimeout = Objects.requireNonNull(value, "resetTimeout");
            return this;
        }

        /**
         * Sets which final failures count against this breaker.
         *
         * <p>A failure the predicate rejects surfaces to the caller unchanged and is recorded as a
         * success, so it neither opens the breaker nor extends a failure streak. A predicate that throws
         * counts the failure. Without a predicate every failure counts. A pipeline built through a
         * framework adapter with its own classifier uses that classifier instead.
         *
         * <p>A failure the predicate rejects on the half-open trial counts as a success and closes the
         * circuit, because the dependency answered. Fatal throwables pass through before the predicate
         * runs. A breaker may be shared by several pipelines and threads, so the predicate must be
         * non-blocking and thread-safe.
         *
         * @param counts returns {@code true} for a failure that counts
         * @return this builder
         */
        public Builder countsAsFailure(Predicate<? super Throwable> counts) {
            ensureMutable();
            countsAsFailure = Objects.requireNonNull(counts, "counts");
            return this;
        }

        /**
         * Builds the immutable breaker.
         *
         * @return the runtime-owned breaker
         */
        public CircuitBreaker build() {
            ensureMutable();
            built = true;
            resilience.ensureOpenForConstruction();
            Predicate<? super Throwable> counts = countsAsFailure;
            CircuitBreaker breaker = new CircuitBreaker(
                    resilience,
                    stateKey,
                    CircuitBreakerConfig.of(maxFailures, resetTimeout),
                    counts == null ? null : counts::test);
            if (!resilience.register(breaker)) {
                throw new IllegalStateException("Resilience runtime is closed");
            }
            return breaker;
        }

        private void ensureMutable() {
            if (built) {
                throw new IllegalStateException("circuit-breaker builder has already been used");
            }
        }
    }

    private final class Execution<T> implements Resilience.RuntimeExecution {
        private final Context context;
        private final String operationKey;
        private final CircuitFailureClassifier classifier;
        private final Supplier<Future<T>> operation;
        private final BooleanSupplier contextOpen;
        private final Function<Runnable, Runnable> executionRegistrar;
        private final Promise<T> result = Promise.promise();
        private final AtomicBoolean settled = new AtomicBoolean();
        private final AtomicBoolean invoked = new AtomicBoolean();
        private final ResilienceExecutionObservation observation;
        private final ResilienceCancellation cancellation;
        private Runnable deregistration = () -> {};
        private volatile Runnable cancellationRegistration = () -> {};

        private Execution(
                Context context,
                String operationKey,
                CircuitFailureClassifier classifier,
                Supplier<Future<T>> operation,
                BooleanSupplier contextOpen,
                Function<Runnable, Runnable> executionRegistrar,
                ResilienceExecutionObservation observation) {
            this.context = context;
            this.operationKey = operationKey;
            this.classifier = classifier != null ? classifier : failureClassifier;
            this.operation = operation;
            this.contextOpen = contextOpen;
            this.executionRegistrar = executionRegistrar == null ? ignored -> () -> {} : executionRegistrar;
            this.observation = observation;
            this.cancellation = observation == null ? null : observation.cancellation();
            this.deregistration = Objects.requireNonNull(
                    this.executionRegistrar.apply(this::requestClose), "execution deregistration handle");
        }

        private Future<T> future() {
            return result.future();
        }

        private void start() {
            if (settled.get() || isClosed() || !contextOpen.getAsBoolean()) {
                settleClosed();
                return;
            }
            if (cancellation != null && cancellation.isCancelled()) {
                settleFailure(cancellation.reason());
                return;
            }
            Future<EngineOutcome<T>> outcome;
            try {
                outcome = engine.execute(() -> {
                    invoked.set(true);
                    return cancellation == null ? invokeOperation() : invokeCancellable();
                });
            } catch (Throwable failure) {
                handle(Future.failedFuture(failure));
                return;
            }
            outcome.onComplete(ignored -> onContext(() -> handle(outcome)));
        }

        private Future<EngineOutcome<T>> invokeOperation() {
            Future<T> supplied;
            try {
                supplied = Objects.requireNonNull(operation.get(), "operation returned null future");
            } catch (Exception failure) {
                return classifiedFailure(failure);
            } catch (Error fatal) {
                if (isFatal(fatal)) {
                    return Future.succeededFuture(new EngineOutcome<>(null, fatal));
                }
                throw fatal;
            }
            return supplied.map(value -> new EngineOutcome<>(value, null)).recover(this::recoverFailure);
        }

        /**
         * Runs the operation behind a gate the cancellation can settle. A cancelled execution is recorded
         * so that it never closes the breaker: as a failure when the breaker is half-open, otherwise as
         * a success that, like any success, resets the consecutive-failure count.
         */
        private Future<EngineOutcome<T>> invokeCancellable() {
            Future<EngineOutcome<T>> attempt = invokeOperation();
            Promise<EngineOutcome<T>> gate = Promise.promise();
            cancellationRegistration = cancellation.onCancel(reason -> onContext(() -> recordCancelled(gate, reason)));
            attempt.onComplete(outcome -> {
                cancellationRegistration.run();
                // A cancel that already happened wins over the operation's own late result, even when the
                // queued cancel task has not run yet on the context.
                Throwable cancelled = cancellation.reason();
                if (cancelled != null) {
                    recordCancelled(gate, cancelled);
                } else if (outcome.succeeded()) {
                    gate.tryComplete(outcome.result());
                } else {
                    gate.tryFail(outcome.cause());
                }
            });
            return gate.future();
        }

        private void recordCancelled(Promise<EngineOutcome<T>> gate, Throwable reason) {
            if (engine.state() == io.vertx.circuitbreaker.CircuitBreakerState.HALF_OPEN) {
                gate.tryFail(reason);
            } else {
                gate.tryComplete(new EngineOutcome<>(null, reason));
            }
        }

        private Future<EngineOutcome<T>> classifiedFailure(Throwable failure) {
            if (classifier == null) {
                return Future.failedFuture(failure);
            }
            try {
                return classifier.countsAsFailure(failure)
                        ? Future.failedFuture(failure)
                        : Future.succeededFuture(new EngineOutcome<>(null, failure));
            } catch (Throwable classifierFailure) {
                return isFatal(classifierFailure)
                        ? Future.succeededFuture(new EngineOutcome<>(null, classifierFailure))
                        : Future.failedFuture(failure);
            }
        }

        private Future<EngineOutcome<T>> recoverFailure(Throwable failure) {
            if (isFatal(failure)) {
                return Future.succeededFuture(new EngineOutcome<>(null, failure));
            }
            if (classifier == null) {
                return Future.failedFuture(failure);
            }
            try {
                return classifier.countsAsFailure(failure)
                        ? Future.failedFuture(failure)
                        : Future.succeededFuture(new EngineOutcome<>(null, failure));
            } catch (Throwable classifierFailure) {
                return isFatal(classifierFailure)
                        ? Future.succeededFuture(new EngineOutcome<>(null, classifierFailure))
                        : Future.failedFuture(failure);
            }
        }

        private void handle(Future<EngineOutcome<T>> outcome) {
            if (settled.get()) {
                return;
            }
            if (isClosed() || !contextOpen.getAsBoolean()) {
                settleClosed();
                return;
            }
            if (outcome.succeeded()) {
                EngineOutcome<T> engineOutcome = outcome.result();
                if (engineOutcome.failure() == null) {
                    settleSuccess(engineOutcome.value());
                } else if (isFatal(engineOutcome.failure())) {
                    settleFatal((Error) engineOutcome.failure());
                } else {
                    settleFailure(engineOutcome.failure());
                }
                return;
            }
            Throwable failure = outcome.cause();
            if (!invoked.get()) {
                if (observation != null) {
                    observation.circuitRejected(stateKey, currentState());
                }
                settleFailure(new CircuitOpenException(operationKey, stateKey));
                return;
            }
            settleFailure(failure);
        }

        private void settleSuccess(T value) {
            if (settled.compareAndSet(false, true)) {
                try {
                    result.tryComplete(value);
                } finally {
                    resilience.remove(this);
                    deregistration.run();
                    cancellationRegistration.run();
                }
            }
        }

        private void settleFailure(Throwable failure) {
            if (settled.compareAndSet(false, true)) {
                try {
                    result.tryFail(Objects.requireNonNull(failure, "failure"));
                } finally {
                    resilience.remove(this);
                    deregistration.run();
                    cancellationRegistration.run();
                }
            }
        }

        private void settleClosed() {
            settleFailure(new ResilienceClosedException(operationKey));
        }

        private void settleFatal(Error fatal) {
            if (settled.compareAndSet(false, true)) {
                try {
                    result.tryFail(fatal);
                } finally {
                    resilience.remove(this);
                    deregistration.run();
                    onContext(() -> {
                        throw fatal;
                    });
                }
            }
        }

        /**
         * Runs a task on the execution's context. A worker verticle with a named pool that was undeployed
         * while its call ran has a closed pool that rejects the task; the task then runs here, so the call
         * still settles.
         */
        private void onContext(Runnable task) {
            try {
                context.runOnContext(ignored -> task.run());
            } catch (RejectedExecutionException closedContext) {
                task.run();
            }
        }

        private void removeRegistration() {
            deregistration.run();
            deregistration = () -> {};
        }

        @Override
        public void requestClose() {
            settleClosed();
        }

        private boolean isFatal(Throwable failure) {
            return failure instanceof VirtualMachineError || failure instanceof LinkageError;
        }
    }

    private record EngineOutcome<T>(T value, Throwable failure) {}

    /**
     * The engine's view of Vert.x. Its open-to-half-open reset timer runs on the runtime's timers, and
     * the context it binds each call's outcome to is a runtime-owned event-loop context rather than the
     * caller's, so the reset still fires, and a call still reports its outcome to the engine, after the
     * caller's verticle is undeployed and a named worker pool it ran on is closed. The engine invokes the
     * operation on the calling thread; the execution hops back to the caller's context itself.
     */
    private static final class EngineVertx extends VertxWrapper {
        private final Resilience resilience;

        private EngineVertx(Resilience resilience) {
            super((VertxInternal) resilience.vertx());
            this.resilience = resilience;
        }

        @Override
        public long setTimer(long delay, Handler<Long> handler) {
            return resilience.setTimer(delay, handler);
        }

        @Override
        public ContextInternal getOrCreateContext() {
            return resilience.runtimeContext();
        }
    }

    /**
     * Emits a state change the engine reported, unless the engine has already moved on or the breaker
     * is closed. The engine runs its handlers outside its own lock, and the reset and each call's
     * outcome run on runtime contexts that may be on different event loops, so a late half-open report
     * must not follow the close that a probe already caused.
     */
    private void publishState(CircuitState newState) {
        synchronized (stateEventMonitor) {
            if (closed.get() || currentState() != newState) {
                return;
            }
            emitStateChange(newState);
        }
    }

    private void emitStateChange(CircuitState newState) {
        CircuitState oldState = lastObservedState.getAndSet(newState);
        if (oldState != newState) {
            resilience.emit(new dev.vertique.resilience.spi.event.CircuitStateChanged(
                    stateKey,
                    oldState,
                    newState,
                    engine.failureCount(),
                    java.util.Optional.empty(),
                    java.util.OptionalLong.empty()));
        }
    }
}
