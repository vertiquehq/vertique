// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import static dev.vertique.resilience.ResilienceTestSupport.await;
import static dev.vertique.resilience.ResilienceTestSupport.awaitCondition;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.resilience.exception.ResilienceClosedException;
import dev.vertique.resilience.spi.ResilienceObserver;
import dev.vertique.resilience.spi.event.ExecutionStarted;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Proof for the runtime lifecycle under concurrent use: closing the runtime does not wait for an
 * operation that is running, a registration that close overtakes is refused, and, as a smoke test,
 * executions on several event loops that race close all settle while close itself completes.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class ResilienceLifecycleConcurrencyTest {

    private static final int LOOPS = 4;
    private static final int ROUNDS = 25;
    private static final int CALLS_PER_LOOP = 200;

    private Resilience resilience;

    @AfterEach
    void closeRuntime() throws Exception {
        if (resilience != null) {
            await(resilience.close());
        }
    }

    @Test
    @DisplayName("close returns while an operation is still running on its context")
    void closeDoesNotWaitForARunningOperation(Vertx vertx) throws Exception {
        // Given an operation that is running on its context and has not returned yet
        resilience = Resilience.create(vertx);
        ResiliencePipeline pipeline = resilience
                .pipeline("running-operation")
                .timeout(timeout -> timeout.duration(Duration.ofSeconds(30)))
                .build();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        vertx.getOrCreateContext()
                .runOnContext(ignored -> pipeline.execute(() -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return Future.succeededFuture("done");
                }));
        assertTrue(entered.await(10, TimeUnit.SECONDS));

        try {
            // When another thread closes the runtime
            CompletableFuture<Future<Void>> closing = CompletableFuture.supplyAsync(resilience::close);

            // Then close returns without waiting for the operation to return
            Future<Void> close = closing.get(5, TimeUnit.SECONDS);
            release.countDown();
            await(close);
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("a registration that close overtakes between its add and its check is refused")
    void registrationOvertakenByCloseIsRefused(Vertx vertx) throws Exception {
        // Given an execution that close must wait for, and a second execution whose registration
        // closes the runtime while the second execution is being added
        resilience = Resilience.create(vertx);
        Resilience.RuntimeExecution pending = () -> {};
        assertTrue(resilience.register(pending));
        AtomicReference<Future<Void>> close = new AtomicReference<>();
        Resilience.RuntimeExecution racing = new Resilience.RuntimeExecution() {
            private boolean hashed;

            @Override
            public void requestClose() {}

            @Override
            public int hashCode() {
                if (!hashed) {
                    hashed = true;
                    close.set(resilience.close());
                }
                return 1;
            }
        };

        // When it registers
        boolean registered = resilience.register(racing);

        // Then the registration is refused, and close completes once the pending execution settles
        assertFalse(registered, "a registration that close overtook must be refused");
        assertFalse(close.get().isComplete(), "close must wait for the pending execution");
        resilience.remove(pending);
        await(close.get());
    }

    @Test
    @DisplayName("a registration after close is refused")
    void registrationAfterCloseIsRefused(Vertx vertx) throws Exception {
        // Given a closed runtime
        resilience = Resilience.create(vertx);
        await(resilience.close());

        // When an execution registers
        boolean registered = resilience.register(() -> {});

        // Then the registration is refused
        assertFalse(registered, "a closed runtime must refuse a registration");
    }

    @Test
    @DisplayName("an execution registered before close does not start after close")
    void registeredExecutionDoesNotStartAfterClose(Vertx vertx) throws Exception {
        // Given an execution that registered before the runtime closed
        resilience = Resilience.create(vertx);
        Resilience.RuntimeExecution execution = () -> {};
        assertTrue(resilience.register(execution));
        Future<Void> close = resilience.close();
        AtomicInteger starts = new AtomicInteger();

        // When it tries to start
        Object started = resilience.startIfOpen(execution, () -> starts.incrementAndGet());

        // Then it does not start, and close completes once it settles
        assertNull(started);
        assertEquals(0, starts.get(), "an execution must not start after close");
        resilience.remove(execution);
        await(close);
    }

    @Test
    @DisplayName("an execution that already settled does not start")
    void settledExecutionDoesNotStart(Vertx vertx) {
        // Given an execution that registered and then settled while the runtime stays open
        resilience = Resilience.create(vertx);
        Resilience.RuntimeExecution execution = () -> {};
        assertTrue(resilience.register(execution));
        resilience.remove(execution);
        AtomicInteger starts = new AtomicInteger();

        // When it tries to start
        Object started = resilience.startIfOpen(execution, () -> starts.incrementAndGet());

        // Then it does not start
        assertNull(started);
        assertEquals(0, starts.get(), "a settled execution must not start");
    }

    @Test
    @DisplayName("executions on several event loops that race close all settle, and close completes")
    void executionsRacingCloseAllSettle(Vertx vertx) throws Exception {
        List<Context> contexts = eventLoopContexts(vertx);
        for (int round = 0; round < ROUNDS; round++) {
            raceClose(vertx, contexts);
        }
    }

    private void raceClose(Vertx vertx, List<Context> contexts) throws Exception {
        // Given timeout-and-retry, breaker and bulkhead pipelines shared by several event loops
        List<Long> executionIds = new CopyOnWriteArrayList<>();
        ResilienceObserver ids = event -> {
            if (event instanceof ExecutionStarted started) {
                executionIds.add(started.executionId());
            }
        };
        resilience = Resilience.create(vertx, Set.of(ids));
        List<ResiliencePipeline> pipelines = List.of(
                resilience
                        .pipeline("race-timeout-retry")
                        .timeout(timeout -> timeout.duration(Duration.ofSeconds(30)))
                        .retry(retry -> retry.maxRetries(1).backoff(RetryBackoff.fixed(1L)))
                        .build(),
                resilience
                        .pipeline("race-breaker")
                        .circuitBreaker(breaker -> breaker.maxFailures(1_000).resetTimeout(Duration.ofSeconds(30)))
                        .build(),
                resilience
                        .pipeline("race-bulkhead")
                        .bulkhead(
                                bulkhead -> bulkhead.maxConcurrentCalls(10_000).reject())
                        .build());
        List<Future<String>> results = new CopyOnWriteArrayList<>();
        AtomicInteger submitted = new AtomicInteger();

        // When every loop keeps executing while the test thread closes the runtime
        for (Context context : contexts) {
            context.runOnContext(ignored -> {
                for (int call = 0; call < CALLS_PER_LOOP; call++) {
                    ResiliencePipeline pipeline = pipelines.get(call % pipelines.size());
                    boolean later = call % 2 == 0;
                    results.add(pipeline.execute(() -> later ? completeLater(vertx) : Future.succeededFuture("now")));
                    submitted.incrementAndGet();
                }
            });
        }
        awaitCondition(() -> submitted.get() >= CALLS_PER_LOOP);
        Future<Void> close = resilience.close();

        // Then close completes, every execution settles successfully or closed, and ids are unique
        await(close);
        awaitCondition(() -> submitted.get() == LOOPS * CALLS_PER_LOOP);
        for (Future<String> result : results) {
            awaitCondition(result::isComplete);
            if (result.failed()) {
                assertInstanceOf(ResilienceClosedException.class, result.cause());
            }
        }
        assertEquals(executionIds.size(), new HashSet<>(executionIds).size(), "execution ids must be unique");
        assertTrue(executionIds.stream().allMatch(id -> id > 0L));
        resilience = null;
    }

    private static Future<String> completeLater(Vertx vertx) {
        Promise<String> outcome = Promise.promise();
        vertx.setTimer(1L, ignored -> outcome.complete("later"));
        return outcome.future();
    }

    /** Returns contexts on distinct event loops by deploying one verticle instance per loop. */
    private static List<Context> eventLoopContexts(Vertx vertx) throws Exception {
        List<Context> contexts = new CopyOnWriteArrayList<>();
        await(vertx.deployVerticle(
                () -> new AbstractVerticle() {
                    @Override
                    public void start() {
                        contexts.add(context);
                    }
                },
                new DeploymentOptions().setInstances(LOOPS)));
        return contexts;
    }
}
