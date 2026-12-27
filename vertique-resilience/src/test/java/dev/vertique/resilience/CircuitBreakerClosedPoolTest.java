// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import static dev.vertique.resilience.ResilienceTestSupport.await;
import static dev.vertique.resilience.ResilienceTestSupport.awaitCondition;
import static dev.vertique.resilience.ResilienceTestSupport.awaitFailure;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.vertique.resilience.exception.CircuitOpenException;
import dev.vertique.resilience.spi.event.CircuitState;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.ThreadingModel;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Proof that a breaker call made by a worker verticle with a named pool settles after that verticle
 * is undeployed and its pool has closed, and that the breaker still counts it: when the operation
 * completes or fails, when it is the half-open probe, when it fails with a fatal error (which still
 * reaches the Vert.x exception handler), and when the call is cancelled.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class CircuitBreakerClosedPoolTest {

    private static final DeploymentOptions NAMED_WORKER_POOL =
            new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER).setWorkerPoolName("breaker-pool");

    private Resilience resilience;

    @AfterEach
    void closeRuntime() throws Exception {
        if (resilience != null) {
            await(resilience.close());
        }
    }

    @Test
    @DisplayName("a call whose named-pool verticle is undeployed still settles when its operation completes")
    void callFromAnUndeployedNamedPoolVerticleSettles(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        CircuitBreaker breaker = breaker("closed-pool-complete");
        Deployment host = Deployment.deploy(vertx);
        Promise<String> operation = Promise.promise();
        AtomicBoolean started = new AtomicBoolean();
        Future<String> call = host.call(() -> breaker.execute(() -> {
            started.set(true);
            return operation.future();
        }));
        awaitCondition(started::get);
        host.undeploy();

        operation.complete("done");

        assertEquals("done", await(call));
        assertEquals("fresh", await(breaker.execute(() -> Future.succeededFuture("fresh"))));
    }

    @Test
    @DisplayName("a failure from a call whose named-pool verticle is undeployed opens the breaker")
    void failureFromAnUndeployedNamedPoolVerticleOpensTheBreaker(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        CircuitBreaker breaker = breaker("closed-pool-failure");
        Deployment host = Deployment.deploy(vertx);
        Promise<String> operation = Promise.promise();
        Future<String> call = startCall(host, () -> breaker.execute(operation::future));
        host.undeploy();
        IllegalStateException failure = new IllegalStateException("down");

        operation.fail(failure);

        assertSame(failure, awaitFailure(call));
        assertInstanceOf(
                CircuitOpenException.class, awaitFailure(breaker.execute(() -> Future.succeededFuture("rejected"))));
    }

    @Test
    @DisplayName("a half-open probe whose named-pool verticle is undeployed still closes the breaker")
    void halfOpenProbeFromAnUndeployedNamedPoolVerticleClosesTheBreaker(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        CircuitBreaker breaker = CircuitBreaker.builder(resilience, "closed-pool-probe")
                .maxFailures(1)
                .resetTimeout(Duration.ofMillis(100))
                .build();
        awaitFailure(breaker.execute(() -> Future.failedFuture(new IllegalStateException("down"))));
        awaitCondition(() -> breaker.currentState() == CircuitState.HALF_OPEN);
        Deployment host = Deployment.deploy(vertx);
        Promise<String> probe = Promise.promise();
        Future<String> call = startCall(host, () -> breaker.execute(probe::future));
        host.undeploy();

        probe.complete("recovered");

        assertEquals("recovered", await(call));
        assertEquals(CircuitState.CLOSED, breaker.currentState());
        assertEquals("fresh", await(breaker.execute(() -> Future.succeededFuture("fresh"))));
    }

    @Test
    @DisplayName("a fatal error from a call whose named-pool verticle is undeployed fails it and is still reported")
    void fatalErrorFromAnUndeployedNamedPoolVerticleFailsTheCall(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        CircuitBreaker breaker = breaker("closed-pool-fatal");
        AtomicReference<Throwable> reported = new AtomicReference<>();
        vertx.exceptionHandler(reported::set);
        Deployment host = Deployment.deploy(vertx);
        Promise<String> operation = Promise.promise();
        AtomicBoolean started = new AtomicBoolean();
        Future<String> call = host.call(() -> breaker.execute(() -> {
            started.set(true);
            return operation.future();
        }));
        awaitCondition(started::get);
        host.undeploy();
        FatalFailure fatal = new FatalFailure();

        operation.fail(fatal);

        assertSame(fatal, awaitFailure(call));
        awaitCondition(() -> reported.get() != null);
        assertSame(fatal, reported.get());
    }

    @Test
    @DisplayName("cancelling a call whose named-pool verticle is undeployed fails it with the reason")
    void cancellingACallFromAnUndeployedNamedPoolVerticle(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx);
        ResiliencePipeline pipeline = resilience
                .pipeline("closed-pool-cancel")
                .circuitBreaker(breaker -> breaker.maxFailures(1).resetTimeout(Duration.ofSeconds(30)))
                .build();
        ResilienceCancellation cancellation = ResilienceCancellation.create();
        Deployment host = Deployment.deploy(vertx);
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

    /** Starts a call on the host's context and returns once its operation has been invoked. */
    private static Future<String> startCall(Deployment host, Supplier<Future<String>> call) throws Exception {
        AtomicBoolean started = new AtomicBoolean();
        Future<String> result = host.call(() -> {
            Future<String> pending = call.get();
            started.set(true);
            return pending;
        });
        awaitCondition(started::get);
        return result;
    }

    private CircuitBreaker breaker(String name) {
        return CircuitBreaker.builder(resilience, name)
                .maxFailures(1)
                .resetTimeout(Duration.ofSeconds(30))
                .build();
    }

    private static final class FatalFailure extends VirtualMachineError {}

    /** One worker verticle with a named pool whose context runs the test's calls. */
    private record Deployment(Vertx vertx, String id, Context context) {

        static Deployment deploy(Vertx vertx) throws Exception {
            AtomicReference<Context> deployed = new AtomicReference<>();
            String id = await(vertx.deployVerticle(
                    new AbstractVerticle() {
                        @Override
                        public void start() {
                            deployed.set(context);
                        }
                    },
                    new DeploymentOptions(NAMED_WORKER_POOL)));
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
