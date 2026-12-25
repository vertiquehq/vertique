// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.resilience.BulkheadConfig;
import dev.vertique.resilience.CircuitBreaker;
import dev.vertique.resilience.CircuitBreakerConfig;
import dev.vertique.resilience.Resilience;
import dev.vertique.resilience.ResiliencePipeline;
import dev.vertique.resilience.ResolvedResiliencePolicy;
import dev.vertique.resilience.RetryConfig;
import dev.vertique.resilience.TimeoutConfig;
import dev.vertique.resilience.exception.BulkheadRejectedException;
import dev.vertique.resilience.exception.CircuitOpenException;
import dev.vertique.resilience.exception.ResilienceClosedException;
import dev.vertique.resilience.exception.ResiliencePolicyException;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Proof for explicit adapter-context and prebuilt-component ownership. */
@ExtendWith(VertxExtension.class)
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class ResilienceAdapterContextTest {

    private Resilience resilience;

    @AfterEach
    void closeRuntime() throws Exception {
        if (resilience != null) {
            await(resilience.close());
        }
    }

    @Test
    @DisplayName("only one explicitly reused breaker shares state and context close fences work")
    void sharesOnlyOneExplicitComponentInstance(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterSupport support = resilience.adapterSupport();
        ResilienceAdapterContext context = support.newContext();
        CircuitBreakerConfig config =
                CircuitBreakerConfig.builder().maxFailures(1).build();
        AdapterOperationIdentity stateIdentity = new AdapterOperationIdentity("rest-client", List.of("shared"));
        CircuitBreaker shared = context.circuitBreaker(stateIdentity, config);
        ResiliencePipeline first = context.pipeline(operation("first"), timeoutPolicy(), shared, failure -> true);
        ResiliencePipeline second = context.pipeline(operation("second"), timeoutPolicy(), shared, failure -> true);

        awaitFailure(first.execute(() -> Future.failedFuture(new IllegalStateException("first"))));
        assertInstanceOf(
                CircuitOpenException.class, awaitFailure(second.execute(() -> Future.succeededFuture("late"))));

        ResilienceAdapterContext isolatedContext = support.newContext();
        CircuitBreaker isolated = isolatedContext.circuitBreaker(stateIdentity, config);
        ResiliencePipeline isolatedPipeline =
                isolatedContext.pipeline(operation("isolated"), timeoutPolicy(), isolated, failure -> true);
        assertTrue(await(isolatedPipeline.execute(() -> Future.succeededFuture("isolated")))
                .equals("isolated"));

        CircuitBreaker activeBreaker =
                context.circuitBreaker(new AdapterOperationIdentity("rest-client", List.of("active")), config);
        ResiliencePipeline activePipeline =
                context.pipeline(operation("active"), longTimeoutPolicy(), activeBreaker, failure -> true);
        Promise<String> pending = Promise.promise();
        Future<String> active = activePipeline.execute(pending::future);
        await(context.close());
        assertInstanceOf(ResilienceClosedException.class, awaitFailure(active));
        assertThrows(IllegalStateException.class, () -> context.circuitBreaker(stateIdentity, config));
        pending.complete("late");
        await(isolatedContext.close());
    }

    @Test
    @DisplayName("classifier and policy overloads enforce breaker presence and fail closed")
    void validatesClassifierAndPolicyBoundaries(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        AdapterOperationIdentity identity = operation("validation");
        CircuitFailureClassifier classifier = failure -> true;

        assertThrows(ResiliencePolicyException.class, () -> context.pipeline(identity, timeoutPolicy(), classifier));
        ResiliencePolicyException unsupported = assertInstanceOf(
                ResiliencePolicyException.class, assertThrows(ResiliencePolicyException.class, () -> resilience
                        .adapterSupport()
                        .pipeline(
                                identity,
                                new ResolvedResiliencePolicy(
                                        Optional.empty(),
                                        Optional.empty(),
                                        Optional.of(
                                                CircuitBreakerConfig.builder().build()),
                                        Optional.empty()))));
        assertTrue(unsupported.getMessage().contains("Invalid resilience policy"));
    }

    @Test
    @DisplayName("supports a circuit-only adapter policy")
    void supportsCircuitOnlyPolicy(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        ResolvedResiliencePolicy circuitOnly = new ResolvedResiliencePolicy(
                Optional.empty(),
                Optional.empty(),
                Optional.of(CircuitBreakerConfig.builder().maxFailures(1).build()),
                Optional.empty());

        ResiliencePipeline pipeline = context.pipeline(operation("circuit-only"), circuitOnly, failure -> true);
        awaitFailure(pipeline.execute(() -> Future.failedFuture(new IllegalStateException("first"))));
        assertInstanceOf(
                CircuitOpenException.class, awaitFailure(pipeline.execute(() -> Future.succeededFuture("closed"))));
        await(context.close());
    }

    @Test
    @DisplayName("context owns and enforces an annotation-shaped reject bulkhead")
    void supportsBulkheadOnlyPolicy(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        ResolvedResiliencePolicy bulkheadOnly = new ResolvedResiliencePolicy(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(BulkheadConfig.reject(1)));
        ResiliencePipeline pipeline = context.pipeline(operation("bulkhead-only"), bulkheadOnly);
        Promise<String> active = Promise.promise();

        Future<String> running = pipeline.execute(active::future);
        Future<String> rejected = pipeline.execute(() -> Future.succeededFuture("must-not-run"));

        assertInstanceOf(BulkheadRejectedException.class, awaitFailure(rejected));
        active.complete("released");
        assertEquals("released", await(running));
        await(context.close());
    }

    @Test
    @DisplayName("context owns and drains a bounded queue bulkhead")
    void supportsQueuedBulkheadOnlyPolicy(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        ResolvedResiliencePolicy bulkheadOnly = new ResolvedResiliencePolicy(
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.of(BulkheadConfig.queue(1, 1, Duration.ofSeconds(1))));
        ResiliencePipeline pipeline = context.pipeline(operation("bulkhead-queue"), bulkheadOnly);
        Promise<String> active = Promise.promise();
        Future<String> running = pipeline.execute(active::future);
        Future<String> queued = pipeline.execute(() -> Future.succeededFuture("queued"));

        assertFalse(queued.isComplete());
        active.complete("released");
        assertEquals("released", await(running));
        assertEquals("queued", await(queued));
        await(context.close());
    }

    @Test
    @DisplayName("a classifier can exclude a final failure from breaker accounting")
    void classifierControlsFinalFailureAccounting(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        CircuitBreaker breaker = context.circuitBreaker(
                new AdapterOperationIdentity("rest-client", List.of("classified")),
                CircuitBreakerConfig.builder().maxFailures(1).build());
        ResiliencePipeline pipeline =
                context.pipeline(operation("classified"), timeoutPolicy(), breaker, failure -> false);

        awaitFailure(pipeline.execute(() -> Future.failedFuture(new IllegalStateException("ignored"))));
        assertEquals("accepted", await(pipeline.execute(() -> Future.succeededFuture("accepted"))));
        await(context.close());
    }

    @Test
    @DisplayName("a classifier failure preserves the original failure and opens conservatively")
    void classifierFailureCountsOriginalFailure(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        CircuitBreaker breaker = context.circuitBreaker(
                new AdapterOperationIdentity("rest-client", List.of("classifier-failure")),
                CircuitBreakerConfig.builder().maxFailures(1).build());
        ResiliencePipeline pipeline =
                context.pipeline(operation("classifier-failure"), timeoutPolicy(), breaker, failure -> {
                    throw new IllegalStateException("classifier failure");
                });
        IllegalArgumentException original = new IllegalArgumentException("original");

        assertInstanceOf(
                IllegalArgumentException.class, awaitFailure(pipeline.execute(() -> Future.failedFuture(original))));
        assertInstanceOf(
                CircuitOpenException.class, awaitFailure(pipeline.execute(() -> Future.succeededFuture("late"))));
    }

    @Test
    @DisplayName("context close fences pipelines that do not use a breaker")
    void contextCloseFencesTimeoutOnlyPipeline(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        ResiliencePipeline pipeline = context.pipeline(operation("timeout-only"), longTimeoutPolicy());
        Promise<String> pending = Promise.promise();
        Future<String> active = pipeline.execute(pending::future);

        await(context.close());
        assertInstanceOf(ResilienceClosedException.class, awaitFailure(active));
        pending.complete("late");
    }

    @ParameterizedTest
    @ValueSource(strings = {"plain", "timeout", "retry", "circuit-breaker", "bulkhead", "circuit-breaker-timeout"})
    @DisplayName("context close from another thread fails an in-flight call on its execution context")
    void contextCloseFailsInFlightCallOnItsContext(String shape, Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        ResolvedResiliencePolicy policy = policy(shape);
        ResiliencePipeline pipeline = policy.circuitBreaker().isPresent()
                ? context.pipeline(operation("in-flight-" + shape), policy, failure -> true)
                : context.pipeline(operation("in-flight-" + shape), policy);
        Context executionContext = vertx.getOrCreateContext();
        Promise<Future<String>> started = Promise.promise();
        Promise<Context> failedOn = Promise.promise();
        executionContext.runOnContext(ignored -> {
            Future<String> active =
                    pipeline.execute(() -> Promise.<String>promise().future());
            active.onComplete(result -> failedOn.complete(Vertx.currentContext()));
            started.complete(active);
        });
        Future<String> active = await(started.future());

        await(context.close());

        assertInstanceOf(ResilienceClosedException.class, awaitFailure(active));
        assertSame(executionContext, await(failedOn.future()));
    }

    @Test
    @DisplayName("execution registration handles remove completed work from the context")
    void registrationHandleRemovesCompletedWork(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        AtomicInteger closeCalls = new AtomicInteger();

        Runnable deregister = context.registerExecution(closeCalls::incrementAndGet);
        deregister.run();

        await(context.close());
        assertEquals(0, closeCalls.get());
    }

    @Test
    @DisplayName("registration after close is fenced synchronously")
    void registrationAfterCloseRunsCloseActionImmediately(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        await(context.close());
        AtomicInteger closeCalls = new AtomicInteger();

        Runnable deregister = context.registerExecution(closeCalls::incrementAndGet);
        assertEquals(1, closeCalls.get());
        deregister.run();
        assertEquals(1, closeCalls.get());
    }

    @Test
    @DisplayName("registration racing with close is fenced while close is in progress")
    void registrationRacingWithCloseCannotEscapeFence(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        AtomicBoolean firstCloseActionStarted = new AtomicBoolean();
        Promise<Void> releaseFirstCloseAction = Promise.promise();
        Runnable firstDeregister = context.registerExecution(() -> {
            firstCloseActionStarted.set(true);
            releaseFirstCloseAction
                    .future()
                    .toCompletionStage()
                    .toCompletableFuture()
                    .join();
        });

        Promise<Void> closing = Promise.promise();
        new Thread(() -> context.close().onComplete(closing)).start();
        awaitCondition(firstCloseActionStarted);

        AtomicBoolean racedCloseAction = new AtomicBoolean();
        context.registerExecution(() -> racedCloseAction.set(true));
        assertTrue(racedCloseAction.get());

        releaseFirstCloseAction.complete();
        firstDeregister.run();
        await(closing.future());
    }

    @Test
    @DisplayName("close runs each live registration's close action exactly once while registrations race it")
    void closeRacingRegistrationsRunsEachLiveCloseActionOnce(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        int threads = 4;
        int perThread = 64;
        for (int round = 0; round < 200; round++) {
            ResilienceAdapterContext context = resilience.adapterSupport().newContext();
            AtomicInteger[] runs = new AtomicInteger[threads * perThread];
            boolean[] removed = new boolean[runs.length];
            CyclicBarrier start = new CyclicBarrier(threads + 1);
            List<Thread> registrars = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int first = t * perThread;
                Thread registrar = new Thread(() -> {
                    await(start);
                    for (int i = first; i < first + perThread; i++) {
                        AtomicInteger count = new AtomicInteger();
                        runs[i] = count;
                        Runnable deregister = context.registerExecution(count::incrementAndGet);
                        if (i % 2 == 0) {
                            removed[i] = true;
                            deregister.run();
                        }
                    }
                });
                registrars.add(registrar);
                registrar.start();
            }
            start.await(5, TimeUnit.SECONDS);
            Future<Void> closing = context.close();
            for (Thread registrar : registrars) {
                registrar.join(5_000);
            }
            await(closing);
            for (int i = 0; i < runs.length; i++) {
                if (removed[i]) {
                    assertTrue(runs[i].get() <= 1, "close action of a removed registration ran twice");
                } else {
                    assertEquals(1, runs[i].get(), "close action of a live registration must run once");
                }
            }
        }
    }

    @Test
    @DisplayName("a registration removed while close is running never runs its close action")
    void registrationRemovedDuringCloseIsNotClosed(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResilienceAdapterContext context = resilience.adapterSupport().newContext();
        AtomicInteger runs = new AtomicInteger();
        Runnable[] deregister = new Runnable[2];
        deregister[0] = context.registerExecution(() -> {
            runs.incrementAndGet();
            deregister[1].run();
        });
        deregister[1] = context.registerExecution(() -> {
            runs.incrementAndGet();
            deregister[0].run();
        });

        await(context.close());

        assertEquals(1, runs.get());
    }

    @Test
    @DisplayName("component creation and ownership registration are fenced against close")
    void componentCreationRacingWithCloseCannotEscapeOwnership(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        AtomicBoolean componentCreationStarted = new AtomicBoolean();
        Promise<Void> releaseComponentCreation = Promise.promise();
        ResilienceAdapterContext context = new ResilienceAdapterContext(
                resilience,
                (identity, config) -> {
                    componentCreationStarted.set(true);
                    releaseComponentCreation
                            .future()
                            .toCompletionStage()
                            .toCompletableFuture()
                            .join();
                    return resilience.adapterCircuitBreaker(identity, config);
                },
                resilience::adapterBulkhead);
        Promise<CircuitBreaker> created = Promise.promise();
        Thread creator = new Thread(() -> {
            try {
                created.complete(context.circuitBreaker(
                        new AdapterOperationIdentity("rest-client", List.of("creation-race")),
                        CircuitBreakerConfig.builder().build()));
            } catch (Throwable failure) {
                created.fail(failure);
            }
        });
        creator.start();
        awaitCondition(componentCreationStarted);
        assertFalse(created.future().isComplete());

        Promise<Void> closing = Promise.promise();
        AtomicBoolean closeAttempted = new AtomicBoolean();
        Thread closer = new Thread(() -> {
            closeAttempted.set(true);
            context.close().onComplete(closing);
        });
        closer.start();
        awaitCondition(closeAttempted);
        assertFalse(closing.future().isComplete());

        releaseComponentCreation.complete();
        CircuitBreaker breaker = await(created.future());
        await(closing.future());
        assertTrue(breaker.close().isComplete());
    }

    @Test
    @DisplayName("adapter factories expose structured identities and no application classifier hook")
    void publicSurfaceHasNoRawAdapterKeysOrApplicationClassifier() {
        assertFalse(hasPublicMethodWithStringParameter(Resilience.class, "adapterPipeline"));
        assertFalse(hasPublicMethodWithStringParameter(Resilience.class, "adapterCircuitBreaker"));
        assertFalse(Arrays.stream(ResiliencePipeline.Builder.class.getMethods())
                .anyMatch(method -> method.getName().equals("recordFailureWhen")));
    }

    @Test
    @DisplayName("shared breaker rejects a breaker owned by another runtime")
    void rejectsForeignSharedBreaker(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Resilience foreignRuntime = Resilience.create(vertx);
        try {
            CircuitBreaker foreign =
                    CircuitBreaker.builder(foreignRuntime, "foreign").build();
            ResilienceAdapterContext context = resilience.adapterSupport().newContext();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> context.pipeline(operation("foreign"), timeoutPolicy(), foreign, failure -> true));
            await(context.close());
        } finally {
            await(foreignRuntime.close());
        }
    }

    private static boolean hasPublicMethodWithStringParameter(Class<?> type, String name) {
        return Arrays.stream(type.getMethods())
                .filter(method -> method.getName().equals(name))
                .map(Method::getParameterTypes)
                .anyMatch(parameters -> Arrays.stream(parameters).anyMatch(String.class::equals));
    }

    private static AdapterOperationIdentity operation(String name) {
        return new AdapterOperationIdentity("rest-client.method", List.of("client", name));
    }

    private static ResolvedResiliencePolicy timeoutPolicy() {
        return new ResolvedResiliencePolicy(
                Optional.of(TimeoutConfig.ofMillis(500)), Optional.empty(), Optional.empty(), Optional.empty());
    }

    private static ResolvedResiliencePolicy policy(String shape) {
        Optional<TimeoutConfig> timeout = shape.endsWith("timeout")
                ? Optional.of(TimeoutConfig.ofMillis(Duration.ofHours(1).toMillis()))
                : Optional.empty();
        Optional<RetryConfig> retry = shape.equals("retry")
                ? Optional.of(RetryConfig.builder().maxRetries(1).build())
                : Optional.empty();
        Optional<CircuitBreakerConfig> breaker = shape.startsWith("circuit-breaker")
                ? Optional.of(CircuitBreakerConfig.builder().maxFailures(1).build())
                : Optional.empty();
        Optional<BulkheadConfig> bulkhead =
                shape.equals("bulkhead") ? Optional.of(BulkheadConfig.reject(1)) : Optional.empty();
        return new ResolvedResiliencePolicy(timeout, retry, breaker, bulkhead);
    }

    private static ResolvedResiliencePolicy longTimeoutPolicy() {
        return new ResolvedResiliencePolicy(
                Optional.of(TimeoutConfig.ofMillis(Duration.ofHours(1).toMillis())),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    private static Throwable awaitFailure(Future<?> future) throws Exception {
        try {
            await(future);
        } catch (Exception failure) {
            return failure.getCause() == null ? failure : failure.getCause();
        }
        throw new AssertionError("expected failure");
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static void awaitCondition(AtomicBoolean condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.get() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertTrue(condition.get(), "condition was not reached");
    }
}
