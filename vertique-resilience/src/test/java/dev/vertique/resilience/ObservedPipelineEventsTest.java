// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import static dev.vertique.resilience.ResilienceTestSupport.await;
import static dev.vertique.resilience.ResilienceTestSupport.awaitFailure;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import dev.vertique.resilience.exception.BulkheadQueueTimeoutException;
import dev.vertique.resilience.exception.BulkheadRejectedException;
import dev.vertique.resilience.exception.ResiliencePolicyException;
import dev.vertique.resilience.spi.ResilienceObserver;
import dev.vertique.resilience.spi.event.BulkheadAdmitted;
import dev.vertique.resilience.spi.event.BulkheadMode;
import dev.vertique.resilience.spi.event.BulkheadQueueTimedOut;
import dev.vertique.resilience.spi.event.BulkheadQueued;
import dev.vertique.resilience.spi.event.BulkheadRejected;
import dev.vertique.resilience.spi.event.PolicyEvaluationFailed;
import dev.vertique.resilience.spi.event.ResilienceConcern;
import dev.vertique.resilience.spi.event.ResilienceEvent;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Proof that a registered observer receives the bulkhead and policy-failure events of a pipeline. */
@ExtendWith(VertxExtension.class)
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class ObservedPipelineEventsTest {

    private final List<ResilienceEvent> events = new CopyOnWriteArrayList<>();
    private final ResilienceObserver recorder = events::add;
    private Resilience resilience;

    @AfterEach
    void closeRuntime() throws Exception {
        if (resilience != null) {
            await(resilience.close());
        }
    }

    @Test
    @DisplayName("a reject-mode bulkhead reports the rejected call")
    void reportsBulkheadRejection(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("observed-reject")
                .bulkhead(builder -> builder.maxConcurrentCalls(1).reject())
                .build();
        Promise<String> gate = Promise.promise();
        Promise<Void> started = Promise.promise();

        Future<String> active = pipeline.execute(() -> {
            started.complete();
            return gate.future();
        });
        await(started.future());
        assertInstanceOf(
                BulkheadRejectedException.class,
                awaitFailure(pipeline.execute(() -> Future.succeededFuture("must-not-run"))));
        gate.complete("done");
        await(active);

        assertEquals(List.of(BulkheadRejected.class), bulkheadEventKinds());
        BulkheadRejected rejected = only(BulkheadRejected.class);
        assertEquals(BulkheadMode.REJECT, rejected.mode());
        assertEquals(1, rejected.activeCount());
    }

    @Test
    @DisplayName("a queue-mode bulkhead reports the admitted call, the queued call and its queue timeout")
    void reportsBulkheadQueueTimeout(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("observed-queue")
                .bulkhead(builder -> builder.maxConcurrentCalls(1).queue(1, Duration.ofMillis(25)))
                .build();
        Promise<String> gate = Promise.promise();
        Promise<Void> started = Promise.promise();

        Future<String> active = pipeline.execute(() -> {
            started.complete();
            return gate.future();
        });
        await(started.future());
        assertInstanceOf(
                BulkheadQueueTimeoutException.class,
                awaitFailure(pipeline.execute(() -> Future.succeededFuture("must-not-run"))));
        gate.complete("done");
        await(active);

        assertEquals(
                List.of(BulkheadAdmitted.class, BulkheadQueued.class, BulkheadQueueTimedOut.class),
                bulkheadEventKinds());
        assertEquals(1, only(BulkheadAdmitted.class).activeCount());
        assertEquals(1, only(BulkheadQueued.class).queueDepth());
        assertEquals(25L, only(BulkheadQueueTimedOut.class).configuredQueueTimeoutMs());
    }

    @Test
    @DisplayName("a failing retry backoff is reported as a policy evaluation failure")
    void reportsPolicyEvaluationFailure(Vertx vertx) throws Exception {
        resilience = Resilience.create(vertx, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("observed-policy-failure")
                .retry(builder -> builder.maxRetries(1).backoff(RetryBackoff.custom(retryCount -> {
                    throw new IllegalArgumentException("backoff failed");
                })))
                .build();

        assertInstanceOf(
                ResiliencePolicyException.class,
                awaitFailure(pipeline.execute(() -> Future.failedFuture(new IllegalStateException("attempt failed")))));

        PolicyEvaluationFailed failed = only(PolicyEvaluationFailed.class);
        assertEquals(ResilienceConcern.RETRY, failed.concern());
        assertEquals(PolicyCallbackKind.BACKOFF, failed.callbackKind());
    }

    private List<Class<? extends ResilienceEvent>> bulkheadEventKinds() {
        return events.stream()
                .filter(event -> event.getClass().getSimpleName().startsWith("Bulkhead"))
                .<Class<? extends ResilienceEvent>>map(ResilienceEvent::getClass)
                .toList();
    }

    private <E extends ResilienceEvent> E only(Class<E> kind) {
        List<E> matching =
                events.stream().filter(kind::isInstance).map(kind::cast).toList();
        assertEquals(1, matching.size(), kind.getSimpleName());
        return matching.get(0);
    }
}
