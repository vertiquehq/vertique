// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import static dev.vertique.resilience.ResilienceTestSupport.await;
import static dev.vertique.resilience.ResilienceTestSupport.awaitCondition;
import static dev.vertique.resilience.ResilienceTestSupport.awaitFailure;
import static dev.vertique.resilience.ResilienceTestSupport.flush;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.resilience.exception.BulkheadRejectedException;
import dev.vertique.resilience.exception.ResilienceClosedException;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.ThreadingModel;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Proof that a bulkhead permit given up by one call reaches the next queued call: when a single
 * active call is closed through its registration, and when the next queued call belongs to a
 * verticle whose context no longer accepts tasks. Closing the runtime hands the permit to no one.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BulkheadPermitHandoffTest {

    /** Long enough that no queued call in these tests leaves the queue on its timeout. */
    private static final Duration QUEUE_TIMEOUT = Duration.ofSeconds(60);

    private static final int MAX_QUEUE_SIZE = 1024;

    /**
     * Runtime close takes its executions in no fixed order, and the race needs the active call first
     * (one order in three), so enough rounds make missing it on a broken build all but impossible.
     */
    private static final int CLOSE_ROUNDS = 40;

    /** How long the closing thread waits for a wrongly admitted queued call to start. */
    private static final long HANDOFF_WINDOW_MS = 100;

    /** Upper bound for an event-loop task that waits for close to begin; close begins at once. */
    private static final long CLOSE_BEGIN_TIMEOUT_MS = 1_000;

    private Resilience resilience;

    @AfterEach
    void closeRuntime() throws Exception {
        if (resilience != null) {
            await(resilience.close());
        }
    }

    /** How the verticle that queues a call is deployed. */
    enum Caller {
        EVENT_LOOP(new DeploymentOptions()),
        WORKER(new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER)),
        NAMED_WORKER_POOL(
                new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER).setWorkerPoolName("waiter-pool"));

        private final DeploymentOptions options;

        Caller(DeploymentOptions options) {
            this.options = options;
        }
    }

    @ParameterizedTest(name = "waiter: {0}")
    @EnumSource(Caller.class)
    @DisplayName("closing one active call through its registration starts the next queued call")
    void closingOneActiveCallStartsTheNextQueuedCall(Caller waiterCaller, Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "close-one-active")
                .maxConcurrentCalls(1)
                .queue(1, QUEUE_TIMEOUT)
                .build();
        AtomicReference<Runnable> closeActive = new AtomicReference<>();
        Future<String> active = occupy(bulkhead, capturing(closeActive));
        Deployment waiterHost = Deployment.deploy(vertx, waiterCaller.options);
        Future<String> queued = queue(waiterHost, bulkhead, "queued");
        assertQueueFull(bulkhead);

        closeActive.get().run();

        assertInstanceOf(ResilienceClosedException.class, awaitFailure(active));
        assertEquals("queued", await(queued));
        assertEquals("fresh", await(bulkhead.execute(() -> Future.succeededFuture("fresh"))));
        await(bulkhead.close());
    }

    @ParameterizedTest(name = "waiter: {0}")
    @EnumSource(Caller.class)
    @DisplayName("a released permit reaches the next live caller after the queued caller's verticle is undeployed")
    void releasedPermitSkipsAQueuedCallWhoseVerticleIsUndeployed(Caller waiterCaller, Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "undeployed-waiter")
                .maxConcurrentCalls(1)
                .queue(2, QUEUE_TIMEOUT)
                .build();
        Promise<String> occupant = Promise.promise();
        AtomicBoolean occupantStarted = new AtomicBoolean();
        Future<String> active = bulkhead.execute(() -> {
            occupantStarted.set(true);
            return occupant.future();
        });
        awaitCondition(occupantStarted::get);
        Deployment waiterHost = Deployment.deploy(vertx, waiterCaller.options);
        AtomicInteger waiterStarts = new AtomicInteger();
        Future<String> orphaned = queue(waiterHost, bulkhead, () -> {
            waiterStarts.incrementAndGet();
            return Future.succeededFuture("orphaned");
        });
        Future<String> next = queue(Deployment.deploy(vertx), bulkhead, "next");
        assertQueueFull(bulkhead);

        waiterHost.undeploy();
        occupant.complete("done");

        assertEquals("done", await(active));
        if (waiterCaller == Caller.NAMED_WORKER_POOL) {
            assertInstanceOf(ResilienceClosedException.class, awaitFailure(orphaned));
            assertEquals(0, waiterStarts.get());
        } else {
            assertEquals("orphaned", await(orphaned));
        }
        assertEquals("next", await(next));
        assertEquals("fresh", await(bulkhead.execute(() -> Future.succeededFuture("fresh"))));
        await(bulkhead.close());
    }

    @Test
    @DisplayName("a released permit passes a full queue of calls from an undeployed named-pool verticle")
    void releasedPermitPassesAFullQueueOfUndeployedCalls(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "undeployed-queue")
                .maxConcurrentCalls(1)
                .queue(MAX_QUEUE_SIZE, QUEUE_TIMEOUT)
                .build();
        Promise<String> occupant = Promise.promise();
        AtomicBoolean occupantStarted = new AtomicBoolean();
        Future<String> active = bulkhead.execute(() -> {
            occupantStarted.set(true);
            return occupant.future();
        });
        awaitCondition(occupantStarted::get);
        Deployment waiterHost = Deployment.deploy(vertx, Caller.NAMED_WORKER_POOL.options);
        AtomicInteger waiterStarts = new AtomicInteger();
        List<Future<String>> orphaned = await(waiterHost.call(() -> {
            List<Future<String>> calls = new ArrayList<>();
            for (int i = 0; i < MAX_QUEUE_SIZE - 1; i++) {
                calls.add(bulkhead.execute(() -> {
                    waiterStarts.incrementAndGet();
                    return Future.succeededFuture("orphaned");
                }));
            }
            return Future.succeededFuture(calls);
        }));
        flush(waiterHost.context());
        Future<String> next = queue(Deployment.deploy(vertx), bulkhead, "next");
        assertQueueFull(bulkhead);

        waiterHost.undeploy();
        occupant.complete("done");

        assertEquals("done", await(active));
        for (Future<String> call : orphaned) {
            assertInstanceOf(ResilienceClosedException.class, awaitFailure(call));
        }
        assertEquals(0, waiterStarts.get());
        assertEquals("next", await(next));
        await(bulkhead.close());
    }

    @Test
    @DisplayName("closing one active call skips a queued call whose named-pool verticle is undeployed")
    void closingOneActiveCallSkipsAnUndeployedQueuedCall(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "close-one-active-undeployed")
                .maxConcurrentCalls(1)
                .queue(2, QUEUE_TIMEOUT)
                .build();
        AtomicReference<Runnable> closeActive = new AtomicReference<>();
        Future<String> active = occupy(bulkhead, capturing(closeActive));
        Deployment waiterHost = Deployment.deploy(vertx, Caller.NAMED_WORKER_POOL.options);
        Future<String> orphaned = queue(waiterHost, bulkhead, "orphaned");
        Future<String> next = queue(Deployment.deploy(vertx), bulkhead, "next");
        assertQueueFull(bulkhead);
        waiterHost.undeploy();

        assertDoesNotThrow(() -> closeActive.get().run());

        assertInstanceOf(ResilienceClosedException.class, awaitFailure(active));
        assertInstanceOf(ResilienceClosedException.class, awaitFailure(orphaned));
        assertEquals("next", await(next));
        await(bulkhead.close());
    }

    @Test
    @DisplayName("closing the runtime does not start a call that was still queued")
    void runtimeCloseDoesNotStartAQueuedCall(Vertx vertx) throws Exception {
        for (int round = 0; round < CLOSE_ROUNDS; round++) {
            resilience = Resilience.create(vertx);
            Bulkhead bulkhead = Bulkhead.builder(resilience, "runtime-close")
                    .maxConcurrentCalls(1)
                    .queue(1, QUEUE_TIMEOUT)
                    .build();
            CountDownLatch queuedStarted = new CountDownLatch(1);
            // When the active call closes first, its deregistration holds the closing thread while a
            // wrongly admitted queued call would start on its own event loop.
            Future<String> active = occupy(bulkhead, action -> () -> awaitQuietly(queuedStarted));
            Deployment waiterHost = Deployment.deploy(vertx);
            Future<String> queued = queue(waiterHost, bulkhead, () -> {
                queuedStarted.countDown();
                return Future.succeededFuture("queued");
            });

            await(resilience.close());

            assertEquals(1, queuedStarted.getCount(), "round " + round + ": a queued call started after close");
            assertInstanceOf(ResilienceClosedException.class, awaitFailure(active));
            assertInstanceOf(ResilienceClosedException.class, awaitFailure(queued));
            waiterHost.undeploy();
        }
    }

    @Test
    @DisplayName("closing the runtime does not start a call whose admission was still pending")
    void runtimeCloseDoesNotStartACallAwaitingAdmission(Vertx vertx) throws Exception {
        for (int round = 0; round < CLOSE_ROUNDS; round++) {
            resilience = Resilience.create(vertx);
            Bulkhead bulkhead = Bulkhead.builder(resilience, "runtime-close-pending")
                    .maxConcurrentCalls(1)
                    .queue(1, QUEUE_TIMEOUT)
                    .build();
            CountDownLatch closeBegan = new CountDownLatch(1);
            CountDownLatch pendingStarted = new CountDownLatch(1);
            // The active call's deregistration runs inside close: it lets the caller's event loop run
            // the pending admission, then holds the closing thread while that call would start.
            Future<String> active = occupy(bulkhead, action -> () -> {
                closeBegan.countDown();
                awaitQuietly(pendingStarted);
            });
            Deployment caller = Deployment.deploy(vertx);
            AtomicReference<Future<String>> pending = new AtomicReference<>();
            CountDownLatch executed = new CountDownLatch(1);
            caller.context().runOnContext(ignored -> {
                pending.set(bulkhead.execute(() -> {
                    pendingStarted.countDown();
                    return Future.succeededFuture("pending");
                }));
                executed.countDown();
                // Keep the admission hop queued behind this task until close has begun.
                awaitQuietly(closeBegan, CLOSE_BEGIN_TIMEOUT_MS);
            });
            assertTrue(executed.await(CLOSE_BEGIN_TIMEOUT_MS, TimeUnit.MILLISECONDS), "the call was not made");

            await(resilience.close());

            assertEquals(1, pendingStarted.getCount(), "round " + round + ": a pending call started after close");
            assertInstanceOf(ResilienceClosedException.class, awaitFailure(active));
            assertInstanceOf(ResilienceClosedException.class, awaitFailure(pending.get()));
            caller.undeploy();
        }
    }

    @Test
    @DisplayName("a call whose adapter context closed before admission takes no permit and does not start")
    void callFromAClosedContextIsNotAdmitted(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "closed-context")
                .maxConcurrentCalls(1)
                .queue(1, QUEUE_TIMEOUT)
                .build();
        AtomicInteger starts = new AtomicInteger();

        Future<String> call = bulkhead.execute(
                bulkhead.stateKey(),
                () -> {
                    starts.incrementAndGet();
                    return Future.succeededFuture("started");
                },
                () -> false,
                action -> () -> {});

        assertInstanceOf(ResilienceClosedException.class, awaitFailure(call));
        assertEquals(0, starts.get());
        assertEquals("fresh", await(bulkhead.execute(() -> Future.succeededFuture("fresh"))));
        await(bulkhead.close());
    }

    @Test
    @DisplayName("an active call whose named-pool verticle is undeployed still completes and frees its permit")
    void activeCallFromAnUndeployedNamedPoolVerticleCompletes(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "closed-pool-active")
                .maxConcurrentCalls(1)
                .reject()
                .build();
        Deployment host = Deployment.deploy(vertx, Caller.NAMED_WORKER_POOL.options);
        Promise<String> operation = Promise.promise();
        AtomicBoolean started = new AtomicBoolean();
        Future<String> call = host.call(() -> bulkhead.execute(() -> {
            started.set(true);
            return operation.future();
        }));
        awaitCondition(started::get);
        host.undeploy();

        operation.complete("done");

        assertEquals("done", await(call));
        assertEquals("fresh", await(bulkhead.execute(() -> Future.succeededFuture("fresh"))));
        await(bulkhead.close());
    }

    @Test
    @DisplayName("cancelling an active call whose named-pool verticle is undeployed fails it and frees its permit")
    void cancellingAnActiveCallFromAnUndeployedNamedPoolVerticle(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResiliencePipeline pipeline = resilience
                .pipeline("closed-pool-cancel")
                .bulkhead(bulkhead -> bulkhead.maxConcurrentCalls(1).reject())
                .build();
        ResilienceCancellation cancellation = ResilienceCancellation.create();
        Deployment host = Deployment.deploy(vertx, Caller.NAMED_WORKER_POOL.options);
        AtomicBoolean started = new AtomicBoolean();
        Future<String> call = host.call(() -> pipeline.execute(
                () -> {
                    started.set(true);
                    return Promise.<String>promise().future();
                },
                cancellation));
        awaitCondition(started::get);
        host.undeploy();
        IllegalStateException reason = new IllegalStateException("stop");

        assertDoesNotThrow(() -> cancellation.cancel(reason));

        assertSame(reason, awaitFailure(call));
        assertEquals("fresh", await(pipeline.execute(() -> Future.succeededFuture("fresh"))));
    }

    @Test
    @DisplayName("a call closed by its registration before the bulkhead accepts it leaves nothing behind")
    void callClosedBeforeAcceptanceLeavesNothingBehind(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "closed-before-acceptance")
                .maxConcurrentCalls(1)
                .queue(1, QUEUE_TIMEOUT)
                .build();
        AtomicInteger starts = new AtomicInteger();

        // An adapter context that closed after the pipeline's open check closes the call as it registers.
        Future<String> call = bulkhead.execute(
                bulkhead.stateKey(),
                () -> {
                    starts.incrementAndGet();
                    return Future.succeededFuture("started");
                },
                () -> true,
                closeAction -> {
                    closeAction.run();
                    return () -> {};
                });

        assertInstanceOf(ResilienceClosedException.class, awaitFailure(call));
        assertEquals(0, starts.get());
        assertEquals("fresh", await(bulkhead.execute(() -> Future.succeededFuture("fresh"))));
        await(bulkhead.close());
        await(resilience.close());
    }

    /** Starts a call that holds the bulkhead's only permit until it is closed. */
    private static Future<String> occupy(Bulkhead bulkhead, Function<Runnable, Runnable> registrar)
            throws InterruptedException {
        AtomicBoolean started = new AtomicBoolean();
        Future<String> active = bulkhead.execute(
                bulkhead.stateKey(),
                () -> {
                    started.set(true);
                    return Promise.<String>promise().future();
                },
                () -> true,
                registrar);
        awaitCondition(started::get);
        return active;
    }

    /** A registrar that keeps the call's close action, as an adapter context does. */
    private static Function<Runnable, Runnable> capturing(AtomicReference<Runnable> closeAction) {
        return action -> {
            closeAction.set(action);
            return () -> {};
        };
    }

    private static void awaitQuietly(CountDownLatch latch) {
        awaitQuietly(latch, HANDOFF_WINDOW_MS);
    }

    private static void awaitQuietly(CountDownLatch latch, long timeoutMs) {
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static Future<String> queue(Deployment caller, Bulkhead bulkhead, String value) throws Exception {
        return queue(caller, bulkhead, () -> Future.succeededFuture(value));
    }

    /** Executes on the caller's context and returns once the call has reached the queue. */
    private static Future<String> queue(Deployment caller, Bulkhead bulkhead, Supplier<Future<String>> operation)
            throws Exception {
        Future<String> call = caller.call(() -> bulkhead.execute(operation));
        // The call runs on the caller's context and queues its admission there; let both run.
        flush(caller.context());
        flush(caller.context());
        return call;
    }

    private static void assertQueueFull(Bulkhead bulkhead) throws Exception {
        assertInstanceOf(
                BulkheadRejectedException.class,
                awaitFailure(bulkhead.execute(() -> Future.succeededFuture("queue is full"))));
    }

    /** One deployed verticle whose context runs the test's calls. */
    private record Deployment(Vertx vertx, String id, Context context) {

        static Deployment deploy(Vertx vertx) throws Exception {
            return deploy(vertx, new DeploymentOptions());
        }

        static Deployment deploy(Vertx vertx, DeploymentOptions options) throws Exception {
            AtomicReference<Context> deployed = new AtomicReference<>();
            String id = await(vertx.deployVerticle(
                    new AbstractVerticle() {
                        @Override
                        public void start() {
                            deployed.set(context);
                        }
                    },
                    new DeploymentOptions(options)));
            return new Deployment(vertx, id, deployed.get());
        }

        <T> Future<T> call(Supplier<Future<T>> call) {
            Promise<T> result = Promise.promise();
            context.runOnContext(ignored -> call.get().onComplete(result));
            return result.future();
        }

        void undeploy() throws Exception {
            await(vertx.undeploy(id));
        }
    }
}
