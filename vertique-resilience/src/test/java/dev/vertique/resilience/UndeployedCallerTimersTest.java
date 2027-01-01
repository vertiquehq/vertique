// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import static dev.vertique.resilience.ResilienceTestSupport.flush;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.resilience.exception.BulkheadQueueTimeoutException;
import dev.vertique.resilience.exception.BulkheadRejectedException;
import dev.vertique.resilience.exception.ResilienceTimeoutException;
import dev.vertique.resilience.spi.event.CircuitState;
import dev.vertique.resilience.spi.event.CircuitStateChanged;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.ThreadingModel;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Proof that runtime timers outlive the verticle whose call scheduled them. */
@ExtendWith(VertxExtension.class)
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class UndeployedCallerTimersTest {

    private static final Duration SHORT = Duration.ofMillis(100);

    /** Several times {@link #SHORT}; kept well below the shared deadline so a broken timer fails fast. */
    private static final Duration DEADLINE = Duration.ofSeconds(3);

    private Resilience resilience;

    @AfterEach
    void closeRuntime() throws Exception {
        if (resilience != null) {
            await(resilience.close());
        }
    }

    /** How the calling verticle is deployed, and whether it is undeployed. */
    enum Caller {
        KEPT(new DeploymentOptions(), false),
        EVENT_LOOP(new DeploymentOptions(), true),
        WORKER(new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER), true),
        NAMED_WORKER_POOL(
                new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER).setWorkerPoolName("opener-pool"),
                true);

        private final DeploymentOptions options;
        private final boolean undeployed;

        Caller(DeploymentOptions options, boolean undeployed) {
            this.options = options;
            this.undeployed = undeployed;
        }
    }

    @ParameterizedTest(name = "opener: {0}")
    @EnumSource(Caller.class)
    @DisplayName("a breaker opened by a call in a verticle half-opens after the reset timeout")
    void breakerHalfOpensAfterItsOpenerIsUndeployed(Caller opener, Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        CircuitBreaker breaker = CircuitBreaker.builder(resilience, "shared-breaker")
                .maxFailures(1)
                .resetTimeout(SHORT)
                .build();
        Deployment opening = Deployment.deploy(vertx, opener.options);

        awaitFailure(opening.call(() -> breaker.execute(() -> Future.failedFuture(new IllegalStateException("down")))));
        assertEquals(CircuitState.OPEN, breaker.currentState());
        if (opener.undeployed) {
            opening.undeploy();
        }

        awaitCondition(() -> breaker.currentState() == CircuitState.HALF_OPEN);
        Deployment prober = Deployment.deploy(vertx);
        assertEquals("up", await(prober.call(() -> breaker.execute(() -> Future.succeededFuture("up")))));
        assertEquals(CircuitState.CLOSED, breaker.currentState());
    }

    @ParameterizedTest(name = "caller: {0}")
    @EnumSource(
            value = Caller.class,
            names = {"EVENT_LOOP", "WORKER", "NAMED_WORKER_POOL"})
    @DisplayName("an attempt started by an undeployed verticle still times out")
    void attemptOfAnUndeployedVerticleTimesOut(Caller callerDeployment, Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        dev.vertique.resilience.Timeout timeout = dev.vertique.resilience.Timeout.builder(resilience, "shared-timeout")
                .duration(SHORT)
                .build();
        Deployment caller = Deployment.deploy(vertx, callerDeployment.options);
        Future<String> attempt = caller.call(
                () -> timeout.execute(() -> Promise.<String>promise().future()));
        flush(caller.context());

        caller.undeploy();

        assertInstanceOf(ResilienceTimeoutException.class, awaitFailure(attempt));
    }

    @Test
    @DisplayName("a breaker re-opened by a failed probe in a verticle half-opens again after it is undeployed")
    void breakerHalfOpensAgainAfterTheFailedProberIsUndeployed(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        CircuitBreaker breaker = CircuitBreaker.builder(resilience, "reopened-breaker")
                .maxFailures(1)
                .resetTimeout(SHORT)
                .build();
        Deployment opener = Deployment.deploy(vertx);
        awaitFailure(opener.call(() -> breaker.execute(() -> Future.failedFuture(new IllegalStateException("down")))));
        opener.undeploy();
        awaitCondition(() -> breaker.currentState() == CircuitState.HALF_OPEN);

        Deployment failedProber = Deployment.deploy(vertx);
        awaitFailure(failedProber.call(
                () -> breaker.execute(() -> Future.failedFuture(new IllegalStateException("still down")))));
        assertEquals(CircuitState.OPEN, breaker.currentState());
        failedProber.undeploy();

        awaitCondition(() -> breaker.currentState() == CircuitState.HALF_OPEN);
        Deployment prober = Deployment.deploy(vertx);
        assertEquals("up", await(prober.call(() -> breaker.execute(() -> Future.succeededFuture("up")))));
    }

    @ParameterizedTest(name = "queuer: {0}")
    @EnumSource(
            value = Caller.class,
            names = {"EVENT_LOOP", "WORKER", "NAMED_WORKER_POOL"})
    @DisplayName("a call queued by an undeployed verticle still leaves the bulkhead queue on its queue timeout")
    void queuedCallOfAnUndeployedVerticleTimesOut(Caller queuerDeployment, Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "shared-bulkhead")
                .maxConcurrentCalls(1)
                .queue(1, SHORT)
                .build();
        Promise<String> occupant = Promise.promise();
        Future<String> active = bulkhead.execute(occupant::future);
        Deployment queuer = Deployment.deploy(vertx, queuerDeployment.options);
        queuer.call(() -> bulkhead.execute(() -> Future.succeededFuture("queued")));
        // The call runs on the queuer's context and queues its admission there; let both run.
        flush(queuer.context());
        flush(queuer.context());
        assertInstanceOf(
                BulkheadRejectedException.class,
                awaitFailure(bulkhead.execute(() -> Future.succeededFuture("queue is full"))));

        queuer.undeploy();

        Deployment caller = Deployment.deploy(vertx);
        AtomicReference<Throwable> lastFailure = new AtomicReference<>();
        awaitCondition(() -> {
            try {
                lastFailure.set(awaitFailure(caller.call(() -> bulkhead.execute(() -> Future.succeededFuture("x")))));
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
            return !(lastFailure.get() instanceof BulkheadRejectedException);
        });
        assertInstanceOf(BulkheadQueueTimeoutException.class, lastFailure.get());
        occupant.complete("done");
        assertEquals("done", await(active));
    }

    @Test
    @DisplayName("runtime timers set in a verticle can still be cancelled by their ids after it is undeployed")
    void runtimeTimersOfAnUndeployedVerticleAreCancelledByTheirIds(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Deployment owner = Deployment.deploy(vertx);
        long[] timerIds = await(owner.call(() -> Future.succeededFuture(
                new long[] {resilience.setTimer(60_000L, ignored -> {}), resilience.setTimer(60_000L, ignored -> {})
                })));

        owner.undeploy();

        assertTrue(resilience.cancelTimer(timerIds[0]));
        assertTrue(resilience.cancelTimer(timerIds[1]));
    }

    @Test
    @DisplayName("a closed breaker reports no state change when its pending reset fires")
    void closedBreakerReportsNoResetEvent(Vertx vertx) throws Exception {
        List<CircuitStateChanged> changes = new CopyOnWriteArrayList<>();
        resilience = Resilience.create(vertx, Set.of(event -> {
            if (event instanceof CircuitStateChanged change) {
                changes.add(change);
            }
        }));
        CircuitBreaker breaker = CircuitBreaker.builder(resilience, "closed-breaker")
                .maxFailures(1)
                .resetTimeout(SHORT)
                .build();
        awaitFailure(breaker.execute(() -> Future.failedFuture(new IllegalStateException("down"))));
        assertEquals(
                List.of(CircuitState.OPEN),
                changes.stream().map(CircuitStateChanged::newState).toList());

        await(breaker.close());

        awaitCondition(() -> breaker.currentState() == CircuitState.HALF_OPEN);
        assertEquals(
                List.of(CircuitState.OPEN),
                changes.stream().map(CircuitStateChanged::newState).toList());
    }

    @Test
    @DisplayName("a runtime timer set outside any Vert.x context fires")
    void runtimeTimerSetOutsideAContextFires(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        CountDownLatch fired = new CountDownLatch(1);

        resilience.setTimer(1L, ignored -> fired.countDown());

        assertTrue(fired.await(DEADLINE.toMillis(), TimeUnit.MILLISECONDS));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static Throwable awaitFailure(Future<?> future) throws Exception {
        try {
            await(future);
        } catch (ExecutionException failure) {
            return failure.getCause();
        }
        throw new AssertionError("expected failure");
    }

    private static void awaitCondition(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + DEADLINE.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not reached within " + DEADLINE);
            }
            Thread.sleep(2L);
        }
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
            context.runOnContext(ignored -> {
                try {
                    call.get().onComplete(result);
                } catch (RuntimeException | AssertionError failure) {
                    result.fail(failure);
                }
            });
            return result.future();
        }

        void undeploy() throws Exception {
            await(vertx.undeploy(id));
        }
    }
}
