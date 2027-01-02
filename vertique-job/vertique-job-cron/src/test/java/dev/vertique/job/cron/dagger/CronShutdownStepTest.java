// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.dagger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.eventbus.EventBusExceptionMapper;
import dev.vertique.core.eventbus.LocalMessageCodec;
import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.LifecycleOrdered;
import dev.vertique.core.lifecycle.LifecyclePhase;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobCoordinator;
import dev.vertique.job.JobCoordinatorConfig;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.cron.CronExpression;
import dev.vertique.job.cron.CronJobDefinition;
import dev.vertique.job.cron.CronJobRegistrar;
import dev.vertique.job.cron.CronScheduler;
import dev.vertique.job.cron.CronTargetReference;
import dev.vertique.job.cron.ExecutionMode;
import dev.vertique.job.cron.MisfirePolicy;
import dev.vertique.job.cron.OverlapPolicy;
import dev.vertique.services.ServiceDeploymentManager;
import dev.vertique.services.ServiceDeploymentShutdownStep;
import dev.vertique.services.ServiceTargetResolver;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.junit5.VertxExtension;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Planned-shutdown wiring of persistent cron, against real verticle deployments. */
@ExtendWith(VertxExtension.class)
@DisplayName("CronShutdownStep")
class CronShutdownStepTest {

    private final CronShutdownStep step = new CronShutdownStep();
    private final CronJobRegistrar registrar = mock(CronJobRegistrar.class);

    @Test
    @DisplayName("the persistence module contributes the singleton step itself")
    void persistenceModuleContributesStep() {
        assertSame(step, CronPersistenceModule.cronShutdownStep(step));
    }

    @Test
    @DisplayName("teardown runs it before the service undeploy step and before any INFRA step")
    void ordersBeforeServiceUndeployAndInfra() {
        ApplicationShutdownStep services = new ServiceDeploymentShutdownStep(mock(ServiceDeploymentManager.class));
        ApplicationShutdownStep infraLast = new ApplicationShutdownStep() {
            @Override
            public LifecyclePhase phase() {
                return LifecyclePhase.INFRA;
            }

            @Override
            public int priority() {
                return Integer.MAX_VALUE;
            }

            @Override
            public Future<Void> stop() {
                return Future.succeededFuture();
            }
        };

        List<ApplicationShutdownStep> teardown = Stream.of(infraLast, services, step)
                .sorted(LifecycleOrdered.comparator().reversed())
                .toList();

        assertEquals(List.of(step, services, infraLast), teardown);
    }

    @Test
    @DisplayName("does nothing when no cron verticle was deployed")
    void noVerticle() {
        assertTrue(step.stop().succeeded(), "without a deployment shutdown must succeed immediately");
    }

    @Test
    @DisplayName("does not stop again after a failed start has rolled the scheduler back")
    void failedStart(Vertx vertx) throws Exception {
        CronScheduler scheduler = mock(CronScheduler.class);
        when(scheduler.start()).thenReturn(Future.failedFuture(new IllegalStateException("start boom")));
        when(scheduler.stop()).thenReturn(Future.succeededFuture());

        assertThrows(ExecutionException.class, () -> deploy(vertx, scheduler));
        await(step.stop());

        verify(scheduler, times(1)).stop();
    }

    @Test
    @DisplayName("stops the scheduler on the deployment context, and undeploy does not stop it again")
    void stopsOnOwningContextOnce(Vertx vertx) throws Exception {
        CronScheduler scheduler = mock(CronScheduler.class);
        AtomicReference<String> startedOn = new AtomicReference<>();
        AtomicReference<String> stoppedOn = new AtomicReference<>();
        when(scheduler.start()).thenAnswer(inv -> {
            startedOn.set(Vertx.currentContext().deploymentID());
            return Future.succeededFuture();
        });
        when(scheduler.stop()).thenAnswer(inv -> {
            stoppedOn.set(
                    Vertx.currentContext() == null
                            ? null
                            : Vertx.currentContext().deploymentID());
            return Future.succeededFuture();
        });
        String id = deploy(vertx, scheduler);
        verify(scheduler, never()).stop();

        await(step.stop());

        assertTrue(vertx.deploymentIDs().contains(id), "the step must not undeploy the verticle");
        assertNotNull(stoppedOn.get());
        assertEquals(id, startedOn.get());
        assertEquals(id, stoppedOn.get());

        await(step.stop());
        await(vertx.undeploy(id));
        verify(scheduler, times(1)).stop();
    }

    @Test
    @DisplayName("waits for a stop that undeploy already began, without starting another")
    void joinsStopBegunByUndeploy(Vertx vertx) throws Exception {
        CronScheduler scheduler = mock(CronScheduler.class);
        Promise<Void> schedulerStop = Promise.promise();
        when(scheduler.start()).thenReturn(Future.succeededFuture());
        when(scheduler.stop()).thenReturn(schedulerStop.future());
        String id = deploy(vertx, scheduler);

        Future<Void> undeployed = vertx.undeploy(id);
        verify(scheduler, timeout(5000)).stop();
        Future<Void> stepped = step.stop();
        assertFalse(stepped.isComplete());

        schedulerStop.complete();
        await(stepped);
        await(undeployed);
        verify(scheduler, times(1)).stop();
    }

    @Test
    @DisplayName("an undeployed verticle is forgotten, and a redeployed one is stopped in its own right")
    void redeploy(Vertx vertx) throws Exception {
        CronScheduler scheduler = mock(CronScheduler.class);
        when(scheduler.start()).thenReturn(Future.succeededFuture());
        when(scheduler.stop()).thenReturn(Future.succeededFuture());

        await(vertx.undeploy(deploy(vertx, scheduler)));
        await(step.stop());
        verify(scheduler, times(1)).stop();

        deploy(vertx, scheduler);
        await(step.stop());
        verify(scheduler, times(2)).stop();
    }

    @Test
    @DisplayName("a held raw reply that arrives during planned shutdown releases ownership before undeploy")
    void heldReplyReleasesDuringPlannedShutdown(Vertx vertx) throws Exception {
        try {
            vertx.eventBus().registerCodec(new LocalMessageCodec<>("dispatch.envelope"));
        } catch (IllegalStateException e) {
            // Already registered
        }
        String address = "test.cron.shutdown.held";
        CompletableFuture<String> replyAddress = new CompletableFuture<>();
        await(vertx.eventBus()
                .consumer(
                        address,
                        msg -> replyAddress.complete(((DispatchEnvelope<?>) msg.body())
                                .replyAddress()
                                .orElseThrow()))
                .completion());

        JobRepository repository = mock(JobRepository.class);
        when(repository.completeExecution(any(UUID.class), any(JobState.class), any(), any(), any()))
                .thenReturn(Future.succeededFuture(Optional.empty()));
        when(repository.saveLogs(any(), any())).thenReturn(Future.succeededFuture());
        CronRepository cronRepository = mock(CronRepository.class);
        when(cronRepository.electTick(any(JobExecution.class)))
                .thenReturn(Future.succeededFuture(CronRepository.TickOutcome.ELECTED));
        when(cronRepository.activate(anyString(), any(UUID.class))).thenReturn(Future.succeededFuture(true));
        when(cronRepository.release(anyString(), any(UUID.class))).thenReturn(Future.succeededFuture());
        when(cronRepository.revoke(anyString(), any(UUID.class))).thenReturn(Future.succeededFuture());

        JobCoordinator coordinator = mock(JobCoordinator.class);
        when(coordinator.serverId()).thenReturn("test-node");
        when(coordinator.config()).thenReturn(JobCoordinatorConfig.builder().build());
        when(coordinator.hasFreshHeartbeat()).thenReturn(true);
        when(coordinator.onHeartbeat(any())).thenReturn(() -> {});
        when(coordinator.trackCronOwner(any(), any(), any(), any())).thenReturn(() -> {});

        CronScheduler scheduler = spy(CronPersistenceModule.cronScheduler(
                vertx,
                Set.of(),
                repository,
                cronRepository,
                mock(ServiceTargetResolver.class),
                new EventBusClient(vertx, new EventBusExceptionMapper()),
                JobCoordinatorConfig.builder().build(),
                coordinator,
                DispatchEnvelopeBuilder.forTesting(),
                "test-node",
                Optional.empty(),
                new CronBaseModule.LocalExecution(
                        Set.of(ExecutionMode.EVERY_INSTANCE, ExecutionMode.SINGLE_INSTANCE))));
        CompletableFuture<Void> stopBegun = new CompletableFuture<>();
        doAnswer(inv -> {
                    Object outcome = inv.callRealMethod();
                    stopBegun.complete(null);
                    return outcome;
                })
                .when(scheduler)
                .stop();
        doAnswer(inv -> {
                    scheduler.register(new CronJobDefinition(
                            "held-reply-job",
                            new CronExpression("* * * * * *"),
                            new CronTargetReference.EventBusTarget(address),
                            address,
                            ExecutionMode.SINGLE_INSTANCE,
                            ZoneId.of("UTC"),
                            null,
                            OverlapPolicy.SKIP,
                            true,
                            Map.of(),
                            MisfirePolicy.SKIP));
                    return null;
                })
                .when(registrar)
                .scan();

        String id = deploy(vertx, scheduler);
        String reply = replyAddress.get(5, TimeUnit.SECONDS);
        verify(cronRepository, never()).release(anyString(), any(UUID.class));

        Future<Void> stepped = step.stop();
        stopBegun.get(5, TimeUnit.SECONDS);
        vertx.eventBus()
                .send(reply, DispatchEnvelope.of("done"), new DeliveryOptions().setCodecName("dispatch.envelope"));

        verify(cronRepository, timeout(5000)).release(anyString(), any(UUID.class));
        await(stepped);
        assertTrue(vertx.deploymentIDs().contains(id), "release must not depend on the generic undeploy");

        await(vertx.undeploy(id));
        verify(scheduler, times(1)).stop();
    }

    private String deploy(Vertx vertx, CronScheduler scheduler) throws Exception {
        return await(vertx.deployVerticle(new CronLifecycleVerticle(registrar, scheduler, step)));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
