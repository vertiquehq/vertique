// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import dev.vertique.resilience.adapter.AdapterOperationIdentity;
import dev.vertique.resilience.adapter.CircuitFailureClassifier;
import dev.vertique.resilience.adapter.ResilienceAdapterSupport;
import dev.vertique.resilience.exception.ResilienceClosedException;
import dev.vertique.resilience.spi.ResilienceObserver;
import dev.vertique.resilience.spi.event.ResilienceEvent;
import io.netty.channel.EventLoop;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.ThreadingModel;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.VertxInternal;
import java.lang.invoke.VarHandle;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Application-scoped owner of resilience components, execution contexts, and runtime lifecycle.
 *
 * <p>A runtime is deliberately created per application graph. It does not maintain a process-wide
 * registry, and retains derived operation identities instead of their raw input names.
 */
public final class Resilience {

    private static final Logger LOGGER = LoggerFactory.getLogger(Resilience.class);

    private final Vertx vertx;
    private final Context fallbackContext;
    private final TimerScheduler timerScheduler;
    private final EventLoopContexts runtimeContexts;
    private final DoubleSupplier randomSource;
    private final ResilienceAdapterSupport adapterSupport;
    private final ResiliencePolicyResolver policyResolver;
    private final Set<ResilienceObserver> observers;
    private final AtomicLong nextExecutionId = new AtomicLong();
    private final Object lifecycleMonitor = new Object();
    private final Set<RuntimeExecution> activeExecutions = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    private final AtomicReference<Promise<Void>> closePromise = new AtomicReference<>();

    private Resilience(Vertx vertx) {
        this(vertx, new VertxTimerScheduler(vertx), ThreadLocalRandom.current()::nextDouble, Set.of());
    }

    Resilience(Vertx vertx, TimerScheduler timerScheduler, DoubleSupplier randomSource) {
        this(vertx, timerScheduler, randomSource, Set.of());
    }

    Resilience(
            Vertx vertx,
            TimerScheduler timerScheduler,
            DoubleSupplier randomSource,
            Set<ResilienceObserver> observers) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.timerScheduler = Objects.requireNonNull(timerScheduler, "timerScheduler");
        this.runtimeContexts = timerScheduler instanceof VertxTimerScheduler scheduler
                ? scheduler.timerContexts
                : new EventLoopContexts(vertx);
        this.randomSource = Objects.requireNonNull(randomSource, "randomSource");
        this.observers = Set.copyOf(Objects.requireNonNull(observers, "observers"));
        this.fallbackContext = vertx.getOrCreateContext();
        this.adapterSupport = ResilienceAdapterSupport.create(this);
        this.policyResolver = new ResiliencePolicyResolver();
    }

    /**
     * Creates a standalone application-scoped resilience runtime.
     *
     * @param vertx the Vert.x instance that owns runtime contexts and timers
     * @return a new resilience runtime
     * @throws NullPointerException if {@code vertx} is {@code null}
     */
    public static Resilience create(Vertx vertx) {
        return new Resilience(vertx);
    }

    /**
     * Creates a standalone runtime with explicitly contributed synchronous observers.
     *
     * @param vertx the Vert.x instance that owns runtime contexts and timers
     * @param observers resilience-only observers
     * @return a new resilience runtime
     */
    public static Resilience create(Vertx vertx, Set<ResilienceObserver> observers) {
        return new Resilience(
                Objects.requireNonNull(vertx, "vertx"),
                new VertxTimerScheduler(vertx),
                ThreadLocalRandom.current()::nextDouble,
                observers);
    }

    /**
     * Returns the framework-adapter facade owned by this runtime.
     *
     * @return the runtime-owned adapter support facade
     */
    public ResilienceAdapterSupport adapterSupport() {
        return adapterSupport;
    }

    /**
     * Returns the pure resolver owned by this runtime's policy construction surface.
     *
     * @return policy resolver
     */
    public ResiliencePolicyResolver policyResolver() {
        return policyResolver;
    }

    /**
     * Bridges the runtime-owned adapter facade to structured pipeline construction.
     *
     * @param identity structured adapter operation identity
     * @param policy complete resolved policy
     * @return executable timeout/retry pipeline
     */
    public ResiliencePipeline adapterPipeline(AdapterOperationIdentity identity, ResolvedResiliencePolicy policy) {
        return ResiliencePipeline.fromAdapterPolicy(this, identity, policy);
    }

    /**
     * Framework-only bridge for creating an adapter-owned bulkhead from a structured identity.
     *
     * @param identity structured adapter identity
     * @param configuration bulkhead configuration
     * @return runtime-owned bulkhead
     */
    public Bulkhead adapterBulkhead(AdapterOperationIdentity identity, BulkheadConfig configuration) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(configuration, "configuration");
        ensureOpenForConstruction();
        return Bulkhead.forAdapterIdentity(this, identity, configuration);
    }

    /**
     * Framework-only bridge for an explicitly owned adapter circuit-breaker context.
     *
     * @param identity structured adapter identity
     * @param policy policy without the breaker concern
     * @param circuitBreaker same-owner breaker instance
     * @param classifier adapter final-failure classifier
     * @param contextOpen context lifecycle predicate
     * @param executionRegistrar active execution registrar returning a removal handle
     * @return executable adapter pipeline
     */
    public ResiliencePipeline adapterPipeline(
            AdapterOperationIdentity identity,
            ResolvedResiliencePolicy policy,
            CircuitBreaker circuitBreaker,
            CircuitFailureClassifier classifier,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar) {
        return ResiliencePipeline.fromAdapterPolicy(
                this, identity, policy, circuitBreaker, classifier, contextOpen, executionRegistrar);
    }

    /** Framework-only bridge for an adapter context with an explicit bulkhead. */
    public ResiliencePipeline adapterPipeline(
            AdapterOperationIdentity identity,
            ResolvedResiliencePolicy policy,
            CircuitBreaker circuitBreaker,
            Bulkhead bulkhead,
            CircuitFailureClassifier classifier,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar) {
        return ResiliencePipeline.fromAdapterPolicy(
                this, identity, policy, circuitBreaker, bulkhead, classifier, contextOpen, executionRegistrar);
    }

    /**
     * Framework-only bridge for an adapter context without a circuit-breaker concern.
     *
     * @param identity structured adapter identity
     * @param policy resolved timeout/retry policy
     * @param contextOpen context lifecycle predicate
     * @param executionRegistrar active execution registrar returning a removal handle
     * @return executable adapter pipeline
     */
    public ResiliencePipeline adapterPipeline(
            AdapterOperationIdentity identity,
            ResolvedResiliencePolicy policy,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar) {
        return ResiliencePipeline.fromAdapterPolicy(
                this, identity, policy, null, null, contextOpen, executionRegistrar);
    }

    /** Framework-only bridge for an adapter context with a bulkhead but no breaker. */
    public ResiliencePipeline adapterPipeline(
            AdapterOperationIdentity identity,
            ResolvedResiliencePolicy policy,
            Bulkhead bulkhead,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar) {
        return ResiliencePipeline.fromAdapterPolicy(
                this, identity, policy, null, bulkhead, null, contextOpen, executionRegistrar);
    }

    /**
     * Framework-only bridge for creating an adapter-owned breaker from structured identity.
     *
     * @param identity structured adapter state identity
     * @param configuration breaker configuration
     * @return runtime-owned breaker
     */
    public CircuitBreaker adapterCircuitBreaker(AdapterOperationIdentity identity, CircuitBreakerConfig configuration) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(configuration, "configuration");
        ensureOpenForConstruction();
        return CircuitBreaker.forAdapterIdentity(this, identity, configuration);
    }

    /**
     * Starts construction of a pipeline for an application operation identity.
     *
     * @param operationName raw construction-time operation identity
     * @return a pipeline builder
     * @throws NullPointerException if {@code operationName} is {@code null}
     * @throws IllegalArgumentException if the identity is empty, malformed, or too large
     * @throws IllegalStateException if this runtime has already been closed
     */
    public ResiliencePipeline.Builder pipeline(String operationName) {
        String operationKey = ResilienceIdentity.applicationOperationKey(operationName);
        synchronized (lifecycleMonitor) {
            if (closed) {
                throw new IllegalStateException("Resilience runtime is closed");
            }
        }
        return new ResiliencePipeline.Builder(this, operationKey);
    }

    /**
     * Closes this runtime and fences all public executions that are still active.
     *
     * <p>The operation is idempotent. Every caller receives the exact same terminal future, and
     * shutdown never waits for an uncancelable supplier future.
     *
     * @return the shared shutdown future
     */
    public Future<Void> close() {
        Promise<Void> existing = closePromise.get();
        if (existing != null) {
            return existing.future();
        }

        Promise<Void> shutdown = Promise.promise();
        Set<RuntimeExecution> executions;
        synchronized (lifecycleMonitor) {
            existing = closePromise.get();
            if (existing != null) {
                return existing.future();
            }
            closed = true;
            closePromise.set(shutdown);
            // Pairs with the fence in register: a racing registration is either refused or in this snapshot
            VarHandle.fullFence();
            executions = Set.copyOf(activeExecutions);
        }

        if (executions.isEmpty()) {
            shutdown.tryComplete();
        } else {
            executions.forEach(RuntimeExecution::requestClose);
        }
        return shutdown.future();
    }

    <T> Future<T> executeTimeout(String operationKey, TimeoutConfig configuration, Supplier<Future<T>> operation) {
        return executeTimeout(operationKey, configuration, operation, null);
    }

    <T> Future<T> executeTimeout(
            String operationKey,
            TimeoutConfig configuration,
            Supplier<Future<T>> operation,
            ResilienceExecutionObservation observation) {
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(operation, "operation");

        return executeTimeoutRetry(operationKey, configuration, null, operation, observation, () -> true, null);
    }

    <T> Future<T> executeRetry(
            String operationKey,
            RetryConfig retryConfiguration,
            TimeoutConfig timeoutConfiguration,
            Supplier<Future<T>> operation) {
        return executeRetry(operationKey, retryConfiguration, timeoutConfiguration, operation, null);
    }

    <T> Future<T> executeRetry(
            String operationKey,
            RetryConfig retryConfiguration,
            TimeoutConfig timeoutConfiguration,
            Supplier<Future<T>> operation,
            ResilienceExecutionObservation observation) {
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(retryConfiguration, "retryConfiguration");
        Objects.requireNonNull(operation, "operation");

        return executeTimeoutRetry(
                operationKey, timeoutConfiguration, retryConfiguration, operation, observation, () -> true, null);
    }

    <T> Future<T> executeTimeoutRetry(
            String operationKey,
            TimeoutConfig timeoutConfiguration,
            RetryConfig retryConfiguration,
            Supplier<Future<T>> operation,
            ResilienceExecutionObservation observation,
            BooleanSupplier contextOpen,
            Function<Runnable, Runnable> executionRegistrar) {
        Objects.requireNonNull(operationKey, "operationKey");
        if (timeoutConfiguration == null && retryConfiguration == null) {
            throw new IllegalArgumentException("timeout or retry configuration is required");
        }
        return TimeoutRetryExecution.execute(
                this,
                operationKey,
                timeoutConfiguration,
                retryConfiguration,
                operation,
                observation,
                contextOpen,
                executionRegistrar);
    }

    Vertx vertx() {
        return vertx;
    }

    void ensureOpenForConstruction() {
        synchronized (lifecycleMonitor) {
            if (closed) {
                throw new IllegalStateException("Resilience runtime is closed");
            }
        }
    }

    boolean isClosed() {
        return closed;
    }

    void remove(RuntimeExecution execution) {
        activeExecutions.remove(execution);
        completeCloseIfIdle();
    }

    /**
     * Registers an execution unless the runtime is closed. Lock-free: the execution is added first and
     * the closed flag read after a full fence, while close sets the flag before a full fence and then
     * snapshots, so close either sees the execution or the execution sees close. A refused execution
     * is removed again through {@link #remove}, so a close waiting for it still completes.
     */
    boolean register(RuntimeExecution execution) {
        Objects.requireNonNull(execution, "execution");
        if (closed) {
            return false;
        }
        activeExecutions.add(execution);
        VarHandle.fullFence();
        if (closed) {
            remove(execution);
            return false;
        }
        return true;
    }

    /**
     * Starts a registered execution unless the runtime closed or the execution settled. The start runs
     * without a lock: the only caller, a timeout or retry execution, is removed only by its own
     * settlement on its context, and a close that lands after this check reaches it through its close
     * request, which fences the outcome.
     */
    <T> T startIfOpen(RuntimeExecution execution, Supplier<T> start) {
        Objects.requireNonNull(execution, "execution");
        Objects.requireNonNull(start, "start");
        if (closed || !activeExecutions.contains(execution)) {
            return null;
        }
        return start.get();
    }

    /** Returns whether a breaker belongs to this runtime owner. */
    public boolean owns(CircuitBreaker circuitBreaker) {
        return circuitBreaker != null && circuitBreaker.resilience() == this;
    }

    long setTimer(long delayMs, Handler<Long> handler) {
        return timerScheduler.setTimer(delayMs, handler);
    }

    boolean cancelTimer(long timerId) {
        return timerScheduler.cancelTimer(timerId);
    }

    /** Returns the runtime-owned event-loop context for the caller's event loop. */
    ContextInternal runtimeContext() {
        return runtimeContexts.current();
    }

    double randomDouble() {
        double value = randomSource.getAsDouble();
        if (!Double.isFinite(value) || value < 0.0d || value >= 1.0d) {
            throw new IllegalStateException("random source must return a value in [0, 1)");
        }
        return value;
    }

    long nextExecutionId() {
        return nextExecutionId.incrementAndGet();
    }

    /** Returns whether any observer receives this runtime's events; callers skip building events otherwise. */
    boolean observed() {
        return !observers.isEmpty();
    }

    void emit(ResilienceEvent event) {
        Objects.requireNonNull(event, "event");
        for (ResilienceObserver observer : observers) {
            try {
                observer.onEvent(event);
            } catch (Throwable failure) {
                if (isFatal(failure)) {
                    throw (Error) failure;
                }
                LOGGER.warn(
                        "Resilience observer failed observerClass={} eventKind={} exceptionClass={}",
                        observer.getClass().getName(),
                        event.getClass().getSimpleName(),
                        failure.getClass().getName());
            }
        }
    }

    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError || failure instanceof LinkageError;
    }

    private void completeCloseIfIdle() {
        Promise<Void> shutdown = closePromise.get();
        if (shutdown == null || !closed || !activeExecutions.isEmpty()) {
            return;
        }
        shutdown.tryComplete();
    }

    Context executionContext() {
        Context currentContext = Vertx.currentContext();
        return currentContext == null ? fallbackContext : currentContext;
    }

    <T> Future<T> failedOnContext(Context context, String operationKey) {
        return failedOnContext(context, new ResilienceClosedException(operationKey));
    }

    <T> Future<T> failedOnContext(Context context, Throwable failure) {
        Promise<T> result = Promise.promise();
        context.runOnContext(ignored -> result.tryFail(Objects.requireNonNull(failure, "failure")));
        return result.future();
    }

    interface RuntimeExecution {
        void requestClose();
    }

    interface TimerScheduler {
        long setTimer(long delayMs, Handler<Long> handler);

        boolean cancelTimer(long timerId);
    }

    /**
     * Schedules runtime timers on event-loop contexts the runtime owns, one per Netty event loop, so a
     * timer stays on the caller's event loop without belonging to the caller's context. A timer on the
     * caller's context would be cancelled when the calling verticle is undeployed, and would fire into
     * a closed worker pool after a worker verticle with a named pool is undeployed, stranding the
     * execution or shared breaker and bulkhead state that waits for it. Timer callbacks hop to the
     * context of the execution they belong to.
     */
    private static final class VertxTimerScheduler implements TimerScheduler {

        private final Vertx vertx;
        private final EventLoopContexts timerContexts;

        private VertxTimerScheduler(Vertx vertx) {
            this.vertx = Objects.requireNonNull(vertx, "vertx");
            this.timerContexts = new EventLoopContexts(vertx);
        }

        @Override
        public long setTimer(long delayMs, Handler<Long> handler) {
            return timerContexts.current().setTimer(delayMs, handler);
        }

        @Override
        public boolean cancelTimer(long timerId) {
            return vertx.cancelTimer(timerId);
        }
    }

    /**
     * Event-loop contexts the runtime owns, one per Netty event loop and built on first use. The
     * current one is on the caller's event loop, or on any loop for a caller outside Vert.x; it belongs
     * to no deployment, so undeploying the caller neither closes it nor cancels its timers.
     */
    private static final class EventLoopContexts {

        private final VertxInternal vertx;
        private final Map<EventLoop, ContextInternal> contexts = new ConcurrentHashMap<>();

        private EventLoopContexts(Vertx vertx) {
            this.vertx = (VertxInternal) vertx;
        }

        private ContextInternal current() {
            ContextInternal caller = ContextInternal.current();
            EventLoop eventLoop = caller == null ? vertx.nettyEventLoopGroup().next() : caller.nettyEventLoop();
            return contexts.computeIfAbsent(eventLoop, this::create);
        }

        private ContextInternal create(EventLoop eventLoop) {
            return vertx.contextBuilder()
                    .withThreadingModel(ThreadingModel.EVENT_LOOP)
                    .withEventLoop(eventLoop)
                    .build();
        }
    }
}
