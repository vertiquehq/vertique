// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import static dev.vertique.resilience.ResilienceTestSupport.await;
import static dev.vertique.resilience.ResilienceTestSupport.awaitCondition;
import static dev.vertique.resilience.ResilienceTestSupport.awaitFailure;
import static dev.vertique.resilience.ResilienceTestSupport.flush;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.resilience.exception.BulkheadQueueTimeoutException;
import dev.vertique.resilience.exception.BulkheadRejectedException;
import dev.vertique.resilience.spi.event.CircuitState;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Proof that runtime timers outlive the verticle whose call scheduled them. */
@ExtendWith(VertxExtension.class)
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class UndeployedCallerTimersTest {

    private static final Duration SHORT = Duration.ofMillis(100);

    private Resilience resilience;

    @AfterEach
    void closeRuntime() throws Exception {
        if (resilience != null) {
            await(resilience.close());
        }
    }

    @ParameterizedTest(name = "undeploy opener: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a breaker opened by a call in a verticle half-opens after the reset timeout")
    void breakerHalfOpensAfterItsOpenerIsUndeployed(boolean undeployOpener, Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        CircuitBreaker breaker = CircuitBreaker.builder(resilience, "shared-breaker")
                .maxFailures(1)
                .resetTimeout(SHORT)
                .build();
        Deployment opener = Deployment.deploy(vertx);

        awaitFailure(opener.call(() -> breaker.execute(() -> Future.failedFuture(new IllegalStateException("down")))));
        assertEquals(CircuitState.OPEN, breaker.currentState());
        if (undeployOpener) {
            opener.undeploy();
        }

        awaitCondition(() -> breaker.currentState() == CircuitState.HALF_OPEN);
        Deployment prober = Deployment.deploy(vertx);
        assertEquals("up", await(prober.call(() -> breaker.execute(() -> Future.succeededFuture("up")))));
        assertEquals(CircuitState.CLOSED, breaker.currentState());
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

    @Test
    @DisplayName("a call queued by an undeployed verticle still leaves the bulkhead queue on its queue timeout")
    void queuedCallOfAnUndeployedVerticleTimesOut(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        Bulkhead bulkhead = Bulkhead.builder(resilience, "shared-bulkhead")
                .maxConcurrentCalls(1)
                .queue(1, SHORT)
                .build();
        Promise<String> occupant = Promise.promise();
        Future<String> active = bulkhead.execute(occupant::future);
        Deployment queuer = Deployment.deploy(vertx);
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

    /** One deployed verticle whose context runs the test's calls. */
    private record Deployment(Vertx vertx, String id, Context context) {

        static Deployment deploy(Vertx vertx) throws Exception {
            AtomicReference<Context> deployed = new AtomicReference<>();
            String id = await(vertx.deployVerticle(new AbstractVerticle() {
                @Override
                public void start() {
                    deployed.set(context);
                }
            }));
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
