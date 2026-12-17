// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.job.CronRepository;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Proofs on real deployments that ownership cleanup outlives the service verticle it started on: a failed or
 * unanswered release keeps being retried after the undeploy, and an unanswered activation is still ended. No retry
 * succeeds until the undeploy has completed, so a timer owned by the service cannot succeed early.
 */
@DisplayName("SingleInstanceGuard across a service redeploy")
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class SingleInstanceGuardRedeployTest {

    private static final String JOB = "owned-job";
    private static final long WAIT_SECONDS = 10L;

    private final UUID id = UUID.randomUUID();
    private final Promise<Void> firstRelease = Promise.promise();
    private final Promise<String> firstReleaseOn = Promise.promise();
    private final AtomicBoolean first = new AtomicBoolean(true);
    private final AtomicBoolean serviceUndeployed = new AtomicBoolean();
    private final AtomicReference<String> confirmedOn = new AtomicReference<>();

    private Vertx vertx;
    private CronRepository repository;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        repository = mock(CronRepository.class);
        when(repository.release(JOB, id)).thenAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                firstReleaseOn.complete(Vertx.currentContext().deploymentID());
                return firstRelease.future();
            }
            if (!serviceUndeployed.get()) {
                return Future.failedFuture("unavailable");
            }
            confirmedOn.set(Vertx.currentContext().deploymentID());
            return Future.succeededFuture();
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        await(vertx.close());
    }

    @Test
    @DisplayName("a release that follows completion on the service's context is retried after the undeploy")
    void completionFromService() throws Exception {
        when(repository.activate(JOB, id)).thenReturn(Future.succeededFuture(true));
        assertRetrySurvivesUndeploy();
    }

    @Test
    @DisplayName(
            "a release that follows an unconfirmed activation on the service's context is retried after the undeploy")
    void unconfirmedActivationFromService() throws Exception {
        when(repository.activate(JOB, id)).thenReturn(Future.failedFuture("commit reply lost"));
        assertRetrySurvivesUndeploy();
    }

    @Test
    @DisplayName("a release the store never answers on the service's context is retried after the undeploy")
    void unansweredReleaseFromService() throws Exception {
        when(repository.activate(JOB, id)).thenReturn(Future.succeededFuture(true));
        Deployed scheduler = deploy();
        Deployed service = deploy();
        SingleInstanceGuard guard =
                await(on(scheduler.context(), () -> new SingleInstanceGuard(vertx, repository, JOB, id, true)));

        // Returns after the invoking task has finished, so any deadline it arms is armed before the undeploy begins.
        await(on(service.context(), () -> guard.invoke(() -> Future.succeededFuture("done"))));
        assertEquals(
                service.id(), await(firstReleaseOn.future()), "the first attempt is issued where the invocation ended");

        await(vertx.undeploy(service.id()));
        serviceUndeployed.set(true);

        await(guard.settled());
        assertTrue(guard.settled().succeeded());
        assertEquals(scheduler.id(), confirmedOn.get(), "the deadline and the retry run on the scheduler's context");
        assertFalse(firstRelease.future().isComplete(), "the first attempt was never answered");
    }

    @Test
    @DisplayName("an activation the store never answers is ended and released after the service is undeployed")
    void unansweredActivationFromService() throws Exception {
        Promise<Boolean> activation = Promise.promise();
        when(repository.activate(JOB, id)).thenReturn(activation.future());
        // Not when(...): stubbing that way would run the default answer on this thread, which has no context.
        doReturn(Future.succeededFuture()).when(repository).release(JOB, id);
        AtomicInteger entries = new AtomicInteger();
        Deployed scheduler = deploy();
        Deployed service = deploy();
        SingleInstanceGuard guard =
                await(on(scheduler.context(), () -> new SingleInstanceGuard(vertx, repository, JOB, id, true)));

        await(on(
                service.context(),
                () -> guard.invoke(() -> {
                    entries.incrementAndGet();
                    return Future.succeededFuture("done");
                })));
        await(vertx.undeploy(service.id()));

        await(guard.settled());
        assertTrue(guard.settled().succeeded());
        assertEquals(0, entries.get());
        verify(repository, times(1)).release(JOB, id);

        await(on(scheduler.context(), () -> activation.tryComplete(true)));
        assertEquals(0, entries.get(), "a late grant does not enter");
    }

    private void assertRetrySurvivesUndeploy() throws Exception {
        Deployed scheduler = deploy();
        Deployed service = deploy();
        SingleInstanceGuard guard =
                await(on(scheduler.context(), () -> new SingleInstanceGuard(vertx, repository, JOB, id, true)));

        await(on(service.context(), () -> guard.invoke(() -> Future.succeededFuture("done"))));
        assertEquals(
                service.id(), await(firstReleaseOn.future()), "the first attempt is issued where the invocation ended");

        // Failed on the service's context, so any retry timer the failure arms is armed before the undeploy begins.
        await(on(service.context(), () -> firstRelease.tryFail("unavailable")));
        await(vertx.undeploy(service.id()));
        serviceUndeployed.set(true);

        await(guard.settled());
        assertTrue(guard.settled().succeeded());
        assertEquals(scheduler.id(), confirmedOn.get(), "retries run on the scheduler's context");
    }

    private Deployed deploy() throws Exception {
        AtomicReference<Context> deployedContext = new AtomicReference<>();
        String deploymentId = await(vertx.deployVerticle(new AbstractVerticle() {
            @Override
            public void start() {
                deployedContext.set(Vertx.currentContext());
            }
        }));
        return new Deployed(deploymentId, deployedContext.get());
    }

    private static <T> Future<T> on(Context context, java.util.function.Supplier<T> action) {
        Promise<T> result = Promise.promise();
        context.runOnContext(ignored -> {
            try {
                result.complete(action.get());
            } catch (Throwable t) {
                result.fail(t);
            }
        });
        return result.future();
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private record Deployed(String id, Context context) {}
}
