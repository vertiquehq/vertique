// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.dagger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.LifecycleOrdered;
import dev.vertique.core.lifecycle.LifecyclePhase;
import dev.vertique.job.JobCoordinator;
import dev.vertique.job.JobCoordinatorConfig;
import dev.vertique.job.JobRepository;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Planned-shutdown wiring of the job coordinator: where the step sits in reverse-order teardown, and
 * that it and verticle undeployment stop the coordinator exactly once, against real deployments.
 */
@ExtendWith(VertxExtension.class)
@DisplayName("JobCoordinatorShutdownStep")
class JobCoordinatorShutdownStepTest {

    private final JobCoordinatorShutdownStep step = new JobCoordinatorShutdownStep();
    private final JobCoordinator coordinator = mock(JobCoordinator.class);

    @Test
    @DisplayName("the coordinator module contributes the singleton step itself")
    void moduleContributesStep() {
        assertSame(step, JobCoordinatorModule.jobCoordinatorShutdownStep(step));
    }

    @Test
    @DisplayName("teardown runs it after every SERVICES step, including the cron drain, and before the pool closes")
    void orderedBetweenServicesAndPoolClose() {
        ApplicationShutdownStep cronDrain = stepAt(LifecyclePhase.SERVICES, 100);
        ApplicationShutdownStep lastServices = stepAt(LifecyclePhase.SERVICES, Integer.MIN_VALUE);
        ApplicationShutdownStep poolClose = stepAt(LifecyclePhase.INFRA, Integer.MIN_VALUE);

        List<ApplicationShutdownStep> teardown = Stream.of(poolClose, step, lastServices, cronDrain)
                .sorted(LifecycleOrdered.comparator().reversed())
                .toList();

        assertEquals(List.of(cronDrain, lastServices, step, poolClose), teardown);
    }

    @Test
    @DisplayName("does nothing when no coordinator verticle was deployed")
    void noVerticle() throws Exception {
        await(step.stop());

        verifyNoInteractions(coordinator);
    }

    @Test
    @DisplayName("stops the coordinator on the deployment context, and undeploy does not stop it again")
    void stopsOnOwningContextOnce(Vertx vertx) throws Exception {
        AtomicReference<String> startedOn = new AtomicReference<>();
        AtomicReference<String> stoppedOn = new AtomicReference<>();
        when(coordinator.start()).thenAnswer(inv -> {
            startedOn.set(Vertx.currentContext().deploymentID());
            return Future.succeededFuture();
        });
        when(coordinator.stop()).thenAnswer(inv -> {
            stoppedOn.set(
                    Vertx.currentContext() == null
                            ? null
                            : Vertx.currentContext().deploymentID());
            return Future.succeededFuture();
        });
        String id = deploy(vertx);
        verify(coordinator, never()).stop();

        await(step.stop());

        assertTrue(vertx.deploymentIDs().contains(id), "the step must not undeploy the verticle");
        assertEquals(id, startedOn.get());
        assertEquals(id, stoppedOn.get());

        await(step.stop());
        await(vertx.undeploy(id));
        verify(coordinator, times(1)).stop();
    }

    @Test
    @DisplayName("waits for a stop that undeploy already began, without starting another")
    void joinsStopBegunByUndeploy(Vertx vertx) throws Exception {
        Promise<Void> coordinatorStop = Promise.promise();
        when(coordinator.start()).thenReturn(Future.succeededFuture());
        when(coordinator.stop()).thenReturn(coordinatorStop.future());
        String id = deploy(vertx);

        Future<Void> undeployed = vertx.undeploy(id);
        verify(coordinator, timeout(5000)).stop();
        Future<Void> stepped = step.stop();
        assertFalse(stepped.isComplete());

        coordinatorStop.complete();
        await(stepped);
        await(undeployed);
        verify(coordinator, times(1)).stop();
    }

    @Test
    @DisplayName("an undeployed verticle is forgotten, and a redeployed one is stopped in its own right")
    void redeploy(Vertx vertx) throws Exception {
        when(coordinator.start()).thenReturn(Future.succeededFuture());
        when(coordinator.stop()).thenReturn(Future.succeededFuture());

        await(vertx.undeploy(deploy(vertx)));
        await(step.stop());
        verify(coordinator, times(1)).stop();

        String second = deploy(vertx);
        await(step.stop());
        verify(coordinator, times(2)).stop();

        await(vertx.undeploy(second));
        verify(coordinator, times(2)).stop();
    }

    @Test
    @DisplayName("the step completes only after the heartbeat row has been removed, so the pool is still open")
    void completesAfterHeartbeatRemoval(Vertx vertx) throws Exception {
        JobRepository repository = mock(JobRepository.class);
        when(repository.serverHeartbeat("self", Duration.ofMinutes(10))).thenReturn(Future.succeededFuture());
        when(repository.findByLockedBy("self")).thenReturn(Future.succeededFuture(List.of()));
        Promise<Void> removal = Promise.promise();
        when(repository.removeServer("self")).thenReturn(removal.future());
        JobCoordinator real = new JobCoordinator(vertx, repository, config(true), "self");
        String id = await(vertx.deployVerticle(new JobCoordinatorVerticle(real, step)));

        Future<Void> stepped = step.stop();
        verify(repository, timeout(5000)).removeServer("self");
        assertFalse(stepped.isComplete());

        removal.complete();
        await(stepped);
        await(vertx.undeploy(id));
        verify(repository, times(1)).removeServer("self");
    }

    @Test
    @DisplayName("a disabled coordinator touches no repository state at deploy, shutdown or undeploy")
    void disabled(Vertx vertx) throws Exception {
        JobRepository repository = mock(JobRepository.class);
        JobCoordinator real = new JobCoordinator(vertx, repository, config(false), "self");
        String id = await(vertx.deployVerticle(new JobCoordinatorVerticle(real, step)));

        await(step.stop());
        await(vertx.undeploy(id));

        verifyNoInteractions(repository);
    }

    private static JobCoordinatorConfig config(boolean enabled) {
        return JobCoordinatorConfig.builder()
                .enabled(enabled)
                .nodeHeartbeatIntervalMs(120_000)
                .nodeHeartbeatTimeoutMs(600_000)
                .scanIntervalMs(120_000)
                .build();
    }

    private String deploy(Vertx vertx) throws Exception {
        return await(vertx.deployVerticle(new JobCoordinatorVerticle(coordinator, step)));
    }

    private static ApplicationShutdownStep stepAt(LifecyclePhase phase, int priority) {
        return new ApplicationShutdownStep() {
            @Override
            public LifecyclePhase phase() {
                return phase;
            }

            @Override
            public int priority() {
                return priority;
            }

            @Override
            public Future<Void> stop() {
                return Future.succeededFuture();
            }
        };
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
