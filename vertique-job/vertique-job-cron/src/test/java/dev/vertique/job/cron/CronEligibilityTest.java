// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.eventbus.EventBusExceptionMapper;
import dev.vertique.core.eventbus.LocalMessageCodec;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository;
import dev.vertique.job.CronRepository.ChangeOutcome;
import dev.vertique.job.JobCoordinator;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.cron.admin.CronAdministration;
import dev.vertique.job.cron.admin.CronControl;
import dev.vertique.job.cron.admin.ManagedCronJob;
import dev.vertique.job.cron.dagger.CronAdministrationModule;
import dev.vertique.job.cron.dagger.CronModule;
import dev.vertique.job.cron.dagger.CronPersistenceModule;
import dev.vertique.job.cron.exception.CronControlConflictException;
import dev.vertique.job.cron.exception.CronControlConflictException.Reason;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceTargetResolver;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

/** Verifies that parsed local cron eligibility gates in-memory timers, managed controls, and recovery. */
@ExtendWith(io.vertx.junit5.VertxExtension.class)
@Timeout(value = 30, unit = TimeUnit.SECONDS)
@DisplayName("Cron local eligibility")
class CronEligibilityTest {

    private static final String ALLOWED_JOB = "cron-eligibility-allowed";
    private static final String OWNER_DENIED_JOB = "cron-eligibility-owner-denied";

    @Test
    @DisplayName("local exclusion denies Java manual admission but preserves managed control operations")
    void deniesLocalManualAdmission(Vertx vertx) throws Exception {
        // Given a parsed Dagger graph with both cron categories disabled and the same managed selections
        ManagedRepository store = new ManagedRepository();
        PersistentGraph graph =
                persistentGraph(vertx, modeConfig(false, false), mock(JobRepository.class), store.repository());
        registerManagedDefinitions(graph.scheduler());
        await(graph.scheduler().start());

        try {
            // When an authorized Java caller reads, pauses, and resumes the selected job
            CronAdministration administration = graph.administration();
            CronControl initial = await(administration.get(ALLOWED_JOB));
            assertFalse(initial.triggerEnabled(), "local exclusion must be visible before trigger admission");
            Throwable triggerFailure = failureOf(administration.trigger(ALLOWED_JOB));
            CronControl paused = await(administration.pause(ALLOWED_JOB, initial.revision()));
            CronControl pausedRead = await(administration.get(ALLOWED_JOB));
            CronControl resumed = await(administration.resume(ALLOWED_JOB, paused.revision()));
            CronControl resumedRead = await(administration.get(ALLOWED_JOB));
            CronControl ownerDenied = await(administration.get(OWNER_DENIED_JOB));

            // Then local exclusion disables manual admission without removing shared control state
            CronControlConflictException refusal = assertInstanceOf(CronControlConflictException.class, triggerFailure);
            assertAll(
                    () -> assertEquals(Reason.DISABLED, refusal.reason()),
                    () -> assertFalse(initial.triggerEnabled()),
                    () -> assertEquals(0, initial.revision()),
                    () -> assertFalse(initial.paused()),
                    () -> assertTrue(paused.paused()),
                    () -> assertFalse(paused.triggerEnabled()),
                    () -> assertEquals(initial.revision() + 1, paused.revision()),
                    () -> assertTrue(pausedRead.paused()),
                    () -> assertFalse(pausedRead.triggerEnabled()),
                    () -> assertFalse(resumed.paused()),
                    () -> assertFalse(resumed.triggerEnabled()),
                    () -> assertEquals(paused.revision() + 1, resumed.revision()),
                    () -> assertFalse(resumedRead.paused()),
                    () -> assertFalse(resumedRead.triggerEnabled()),
                    () -> assertFalse(ownerDenied.triggerEnabled()));
            verify(store.repository(), never()).admitManual(any(JobExecution.class), any(Duration.class));
        } finally {
            await(graph.scheduler().stop());
        }

        // And an eligible cluster owner can still opt into manual work, while owner consent remains an upper bound
        ManagedRepository eligibleStore = new ManagedRepository();
        PersistentGraph eligible =
                persistentGraph(vertx, modeConfig(false, true), mock(JobRepository.class), eligibleStore.repository());
        registerManagedDefinitions(eligible.scheduler());
        await(eligible.scheduler().start());
        try {
            CronControl enabled = await(eligible.administration().get(ALLOWED_JOB));
            CronControl ownerDeniedOnEligibleNode =
                    await(eligible.administration().get(OWNER_DENIED_JOB));
            assertTrue(enabled.triggerEnabled());
            assertFalse(ownerDeniedOnEligibleNode.triggerEnabled());
        } finally {
            await(eligible.scheduler().stop());
        }
    }

    @Test
    @DisplayName("in-memory registration stays present but follows local eligibility and retains singleton validation")
    void inMemoryRegistrationAndSingletonValidation(Vertx vertx) throws Exception {
        // Given an in-memory Dagger graph with both execution categories excluded
        CronTimerProbe timers = new CronTimerProbe(vertx, false);
        MemoryGraph graph = DaggerCronEligibilityTest_MemoryGraph.builder()
                .vertx(timers.forwardingVertx())
                .config(modeConfig(false, false))
                .build();
        CronScheduler scheduler = graph.scheduler();
        scheduler.register(definition(
                "in-memory-every",
                "* * * * * *",
                "local.eligibility.in-memory-every",
                ExecutionMode.EVERY_INSTANCE,
                false,
                MisfirePolicy.SKIP));

        // When an invalid singleton is registered and the otherwise valid graph starts
        IllegalArgumentException singletonFailure = assertThrows(
                IllegalArgumentException.class,
                () -> scheduler.register(definition(
                        "in-memory-single",
                        "* * * * * *",
                        "local.eligibility.in-memory-single",
                        ExecutionMode.SINGLE_INSTANCE,
                        false,
                        MisfirePolicy.SKIP)));
        Future<Void> started = scheduler.start();
        try {
            // Then registration validation still runs and excluded jobs remain registered without arming timers
            assertAll(
                    () -> assertTrue(singletonFailure.getMessage().contains("SINGLE_INSTANCE")),
                    () -> assertTrue(started.succeeded()),
                    () -> assertEquals(1, scheduler.registeredJobCount()),
                    () -> assertEquals(0, timers.registrationCount()));
        } finally {
            await(scheduler.stop());
        }

        // And an enabled in-memory graph retains the eligible per-instance timer
        CronTimerProbe enabledTimers = new CronTimerProbe(vertx, false);
        MemoryGraph enabledGraph = DaggerCronEligibilityTest_MemoryGraph.builder()
                .vertx(enabledTimers.forwardingVertx())
                .config(modeConfig(true, false))
                .build();
        CronScheduler enabledScheduler = enabledGraph.scheduler();
        enabledScheduler.register(definition(
                "in-memory-enabled-every",
                "0 0 3 1 1 *",
                "local.eligibility.in-memory-enabled-every",
                ExecutionMode.EVERY_INSTANCE,
                false,
                MisfirePolicy.SKIP));
        Future<Void> enabledStart = enabledScheduler.start();
        try {
            assertAll(
                    () -> assertTrue(enabledStart.succeeded()),
                    () -> assertEquals(1, enabledScheduler.registeredJobCount()),
                    () -> assertEquals(1, enabledTimers.registrationCount()));
        } finally {
            await(enabledScheduler.stop());
        }
    }

    @Test
    @DisplayName("a synchronous catch-up repository throw warns, starts, and leaves only the eligible live timer")
    void synchronousRecoveryFailureKeepsEligibleLiveTimer(Vertx vertx) throws Exception {
        verifyRecoveryFailureKeepsEligibleLiveTimer(vertx, true);
    }

    @Test
    @DisplayName("a failed catch-up future warns, starts, and leaves only the eligible live timer")
    void asynchronousRecoveryFailureKeepsEligibleLiveTimer(Vertx vertx) throws Exception {
        verifyRecoveryFailureKeepsEligibleLiveTimer(vertx, false);
    }

    private static void verifyRecoveryFailureKeepsEligibleLiveTimer(Vertx injectedVertx, boolean synchronous)
            throws Exception {
        // Given a real Dagger scheduler graph that excludes EVERY_INSTANCE pulse and a store that fails catch-up reads
        CronTimerProbe timers = new CronTimerProbe(injectedVertx, true);
        Vertx vertx = timers.forwardingVertx();
        registerDispatchCodec(vertx);
        JobRepository jobRepository = liveJobRepository();
        CronRepository cronRepository = mock(CronRepository.class);
        RuntimeException failure = new IllegalStateException("test catch-up failure");
        if (synchronous) {
            Mockito.when(cronRepository.findSchedule(anyString())).thenThrow(failure);
        } else {
            Mockito.when(cronRepository.findSchedule(anyString())).thenReturn(Future.failedFuture(failure));
        }
        stubLiveCronAdmission(cronRepository);
        SchedulerGraph graph = schedulerGraph(vertx, modeConfig(false, true), jobRepository, cronRepository);
        CronScheduler scheduler = graph.scheduler();
        JobCoordinator coordinator = graph.coordinator();
        AtomicInteger pulseCount = new AtomicInteger();
        AtomicInteger catchUpCount = new AtomicInteger();
        CountDownLatch catchUpSeen = new CountDownLatch(1);
        String pulseAddress = "local.eligibility.pulse." + UUID.randomUUID();
        String catchUpAddress = "local.eligibility.catch-up." + UUID.randomUUID();
        MessageConsumer<?> pulseConsumer = vertx.eventBus().consumer(pulseAddress, message -> {
            pulseCount.incrementAndGet();
            reply(vertx, message);
        });
        MessageConsumer<?> catchUpConsumer = vertx.eventBus().consumer(catchUpAddress, message -> {
            catchUpCount.incrementAndGet();
            catchUpSeen.countDown();
            reply(vertx, message);
        });
        String expectedWarning = synchronous
                ? "Misfire recovery failed synchronously — skipping (jobs are still scheduled)"
                : "Misfire check failed for cron job 'catch-up': test catch-up failure";
        Class<?> warningLogger = synchronous ? CronScheduler.class : CronMisfireRecovery.class;
        WarningProbe warning = captureWarning(warningLogger, expectedWarning);

        try {
            // When the real coordinator confirms membership and startup recovery fails
            await(coordinator.start());
            scheduler.register(definition(
                    "pulse", "* * * * * *", pulseAddress, ExecutionMode.EVERY_INSTANCE, false, MisfirePolicy.SKIP));
            scheduler.register(definition(
                    "catch-up",
                    "* * * * * *",
                    catchUpAddress,
                    ExecutionMode.SINGLE_INSTANCE,
                    true,
                    MisfirePolicy.FIRE_NOW));
            Future<Void> started = scheduler.start();
            int startupCronTimers = timers.registrationCount();
            assertTrue(started.succeeded(), "a recovery-read failure must not fail scheduler startup");
            assertEquals(2, scheduler.registeredJobCount(), "excluded pulse remains registered");
            assertTrue(
                    warning.await(Duration.ofSeconds(3)),
                    "the exact recovery WARN must arrive before a live timer is released");

            // Then only the eligible singleton timer remains live and dispatches on its next healthy nominal tick
            assertTrue(timers.awaitHeldCallbacks(startupCronTimers, Duration.ofSeconds(3)));
            timers.releaseHeldCallbacks();
            assertTrue(catchUpSeen.await(5, TimeUnit.SECONDS), "the eligible catch-up job's live timer must fire");
            assertAll(
                    () -> assertEquals(1, startupCronTimers, "only the SINGLE_INSTANCE job should arm a timer"),
                    () -> assertEquals(1, catchUpCount.get(), "the eligible live tick should dispatch once"),
                    () -> assertEquals(0, pulseCount.get(), "the excluded pulse must not dispatch"));
        } finally {
            try {
                try {
                    await(scheduler.stop());
                    await(coordinator.stop());
                    await(pulseConsumer.unregister());
                    await(catchUpConsumer.unregister());
                } finally {
                    timers.releaseHeldCallbacks();
                }
            } finally {
                warning.close();
            }
        }
    }

    private static SchedulerGraph schedulerGraph(
            Vertx vertx, JsonObject config, JobRepository jobRepository, CronRepository cronRepository) {
        return DaggerCronEligibilityTest_SchedulerGraph.builder()
                .vertx(vertx)
                .config(config)
                .jobRepository(jobRepository)
                .cronRepository(cronRepository)
                .build();
    }

    private static PersistentGraph persistentGraph(
            Vertx vertx, JsonObject config, JobRepository jobRepository, CronRepository cronRepository) {
        return DaggerCronEligibilityTest_PersistentGraph.builder()
                .vertx(vertx)
                .config(config)
                .jobRepository(jobRepository)
                .cronRepository(cronRepository)
                .build();
    }

    private static void registerManagedDefinitions(CronScheduler scheduler) {
        scheduler.register(definition(
                ALLOWED_JOB,
                "0 0 3 1 1 *",
                "local.eligibility.allowed",
                ExecutionMode.SINGLE_INSTANCE,
                true,
                MisfirePolicy.SKIP));
        scheduler.register(definition(
                OWNER_DENIED_JOB,
                "0 0 3 1 1 *",
                "local.eligibility.owner-denied",
                ExecutionMode.SINGLE_INSTANCE,
                true,
                MisfirePolicy.SKIP));
    }

    private static CronJobDefinition definition(
            String id,
            String expression,
            String address,
            ExecutionMode mode,
            boolean tracked,
            MisfirePolicy misfirePolicy) {
        return new CronJobDefinition(
                id,
                new CronExpression(expression),
                new CronTargetReference.EventBusTarget(address),
                address,
                mode,
                ZoneId.of("UTC"),
                null,
                OverlapPolicy.SKIP,
                tracked,
                Map.of(),
                misfirePolicy);
    }

    private static JsonObject modeConfig(boolean perInstance, boolean cluster) {
        return new JsonObject()
                .put(
                        "cron",
                        new JsonObject()
                                .put("perInstanceJobs", new JsonObject().put("enabled", perInstance))
                                .put("clusterJobs", new JsonObject().put("enabled", cluster)));
    }

    private static void registerDispatchCodec(Vertx vertx) {
        try {
            vertx.eventBus().registerCodec(new LocalMessageCodec<>("dispatch.envelope"));
        } catch (IllegalStateException alreadyRegistered) {
            // VertxExtension may have already registered the test codec.
        }
    }

    private static void reply(Vertx vertx, Message<?> message) {
        Object body = message.body();
        if (body instanceof DispatchEnvelope<?> envelope) {
            envelope.replyAddress().ifPresent(address -> vertx.eventBus()
                    .send(
                            address,
                            DispatchEnvelope.of("done"),
                            new DeliveryOptions().setCodecName("dispatch.envelope")));
        }
    }

    private static JobRepository liveJobRepository() {
        JobRepository repository = mock(JobRepository.class);
        when(repository.save(any(JobExecution.class)))
                .thenAnswer(invocation -> Future.succeededFuture(UUID.randomUUID()));
        when(repository.completeExecution(any(UUID.class), any(JobState.class), any(), any(), any()))
                .thenReturn(Future.succeededFuture(Optional.empty()));
        when(repository.saveLogs(any(), any())).thenReturn(Future.succeededFuture());
        when(repository.serverHeartbeat(anyString(), any(Duration.class))).thenReturn(Future.succeededFuture());
        when(repository.serverHeartbeat(anyString(), any(Duration.class), any()))
                .thenReturn(Future.succeededFuture(Optional.<Set<UUID>>of(Set.of())));
        when(repository.findByLockedBy(anyString())).thenReturn(Future.succeededFuture(List.of()));
        when(repository.removeServer(anyString())).thenReturn(Future.succeededFuture());
        return repository;
    }

    private static void stubLiveCronAdmission(CronRepository repository) {
        when(repository.electTick(any(JobExecution.class)))
                .thenReturn(Future.succeededFuture(CronRepository.TickOutcome.ELECTED));
        when(repository.activate(anyString(), any(UUID.class))).thenReturn(Future.succeededFuture(true));
        when(repository.updateScheduleFireTimes(anyString(), any(Instant.class), any(Instant.class)))
                .thenReturn(Future.succeededFuture());
        when(repository.release(anyString(), any(UUID.class))).thenReturn(Future.succeededFuture());
        when(repository.revoke(anyString(), any(UUID.class))).thenReturn(Future.succeededFuture());
    }

    private static WarningProbe captureWarning(Class<?> loggerType, String expectedMessage) {
        return new WarningProbe((Logger) LoggerFactory.getLogger(loggerType), expectedMessage);
    }

    private static final class WarningProbe extends AppenderBase<ILoggingEvent> implements AutoCloseable {
        private final Logger logger;
        private final String expectedMessage;
        private final CountDownLatch observed = new CountDownLatch(1);

        private WarningProbe(Logger logger, String expectedMessage) {
            this.logger = logger;
            this.expectedMessage = expectedMessage;
            start();
            logger.addAppender(this);
        }

        @Override
        protected void append(ILoggingEvent event) {
            if (event.getLevel() == Level.WARN && expectedMessage.equals(event.getFormattedMessage())) {
                observed.countDown();
            }
        }

        private boolean await(Duration timeout) throws InterruptedException {
            return observed.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() {
            logger.detachAppender(this);
            stop();
        }
    }

    private static Throwable failureOf(Future<?> future) throws Exception {
        try {
            future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            throw new AssertionError("Expected the cron operation to fail");
        } catch (java.util.concurrent.ExecutionException failure) {
            return failure.getCause();
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static final class ManagedRepository {
        private final Map<String, CronJobSchedule> schedules = new java.util.concurrent.ConcurrentHashMap<>();
        private final CronRepository repository = mock(CronRepository.class);

        private ManagedRepository() {
            when(repository.provision(anyCollection(), any(Duration.class))).thenAnswer(invocation -> {
                Collection<CronJobSchedule> definitions = invocation.getArgument(0);
                for (CronJobSchedule definition : definitions) {
                    schedules.put(definition.jobId(), managed(definition, true, 0, null));
                }
                return Future.<Void>succeededFuture();
            });
            when(repository.findSchedule(anyString(), any(Duration.class)))
                    .thenAnswer(invocation ->
                            Future.succeededFuture(Optional.ofNullable(schedules.get(invocation.getArgument(0)))));
            when(repository.change(anyString(), anyLong(), anyBoolean(), any(Duration.class)))
                    .thenAnswer(invocation -> {
                        String jobId = invocation.getArgument(0);
                        long expectedRevision = invocation.getArgument(1);
                        boolean paused = invocation.getArgument(2);
                        CronJobSchedule current = schedules.get(jobId);
                        if (current == null || !current.managed() || current.revision() != expectedRevision) {
                            return Future.succeededFuture(new ChangeOutcome.Stale());
                        }
                        boolean changed = current.enabled() != !paused;
                        long revision = expectedRevision + (changed ? 1 : 0);
                        Instant resumedAt = changed && !paused ? Instant.now() : current.resumedAt();
                        CronJobSchedule updated = managed(current, !paused, revision, resumedAt);
                        schedules.put(jobId, updated);
                        return Future.succeededFuture(new ChangeOutcome.Applied(updated));
                    });
        }

        private static CronJobSchedule managed(
                CronJobSchedule schedule, boolean enabled, long revision, Instant resumedAt) {
            return new CronJobSchedule(
                    schedule.jobId(),
                    schedule.cronExpression(),
                    schedule.handler(),
                    schedule.target(),
                    schedule.executionMode(),
                    schedule.timezone(),
                    enabled,
                    schedule.overlapPolicy(),
                    schedule.tracked(),
                    schedule.lastFiredAt(),
                    schedule.nextFireAt(),
                    revision,
                    resumedAt);
        }

        private CronRepository repository() {
            return repository;
        }
    }

    private static final class CronTimerProbe {
        private final Vertx delegate;
        private final boolean holdCallbacks;
        private final AtomicInteger registrations = new AtomicInteger();
        private final List<HeldTimer> held = new ArrayList<>();
        private final Vertx forwardingVertx;

        private CronTimerProbe(Vertx delegate, boolean holdCallbacks) {
            this.delegate = delegate;
            this.holdCallbacks = holdCallbacks;
            this.forwardingVertx = Mockito.spy(delegate);
            Mockito.doAnswer(invocation -> {
                        if (!isCronTickRegistration()) {
                            return invocation.callRealMethod();
                        }
                        registrations.incrementAndGet();
                        long delayMs = invocation.getArgument(0);
                        @SuppressWarnings("unchecked")
                        Handler<Long> callback = invocation.getArgument(1);
                        long timerId = delegate.setTimer(delayMs, id -> {
                            if (holdCallbacks) {
                                Context owner = Vertx.currentContext();
                                assertNotNull(owner, "the cron timer must hold its actual owner context");
                                synchronized (held) {
                                    held.add(new HeldTimer(id, callback, owner));
                                }
                            } else {
                                callback.handle(id);
                            }
                        });
                        return timerId;
                    })
                    .when(forwardingVertx)
                    .setTimer(Mockito.anyLong(), Mockito.any());
        }

        private Vertx forwardingVertx() {
            return forwardingVertx;
        }

        private int registrationCount() {
            return registrations.get();
        }

        private boolean awaitHeldCallbacks(int expected, Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                synchronized (held) {
                    if (held.size() >= expected) {
                        return true;
                    }
                }
                Thread.sleep(25);
            }
            synchronized (held) {
                return held.size() >= expected;
            }
        }

        private void releaseHeldCallbacks() {
            List<HeldTimer> releasing;
            synchronized (held) {
                releasing = List.copyOf(held);
                held.clear();
            }
            releasing.forEach(timer ->
                    timer.owner().runOnContext(ignored -> timer.callback().handle(timer.id())));
        }

        private static boolean isCronTickRegistration() {
            return StackWalker.getInstance()
                    .walk(frames ->
                            frames.anyMatch(frame -> frame.getClassName().equals(CronScheduler.class.getName())
                                    && frame.getMethodName().equals("scheduleNext")));
        }

        private record HeldTimer(Long id, Handler<Long> callback, Context owner) {}
    }

    @Module
    abstract static class TestBindings {
        @Provides
        static EventBusClient eventBusClient(Vertx vertx) {
            return new EventBusClient(vertx, new EventBusExceptionMapper());
        }

        @Provides
        static DispatchEnvelopeBuilder dispatchEnvelopeBuilder() {
            return DispatchEnvelopeBuilder.forTesting();
        }

        @Provides
        static ServiceTargetResolver serviceTargetResolver() {
            ServiceTargetResolver resolver = mock(ServiceTargetResolver.class);
            when(resolver.resolve(anyString())).thenAnswer(invocation -> {
                String targetId = invocation.getArgument(0);
                return new ResolvedServiceTarget(targetId, null, "", targetId, targetId, null, targetId);
            });
            return resolver;
        }
    }

    @Module
    abstract static class ManagedSelections {
        @Provides
        @IntoSet
        static ManagedCronJob triggerAllowed() {
            return new ManagedCronJob(ALLOWED_JOB, true);
        }

        @Provides
        @IntoSet
        static ManagedCronJob ownerDoesNotAllowTrigger() {
            return new ManagedCronJob(OWNER_DENIED_JOB, false);
        }
    }

    @Singleton
    @Component(
            modules = {
                ConfigParsingModule.class,
                CronPersistenceModule.class,
                CronAdministrationModule.class,
                ManagedSelections.class,
                TestBindings.class
            })
    interface PersistentGraph {
        CronScheduler scheduler();

        CronAdministration administration();

        JobCoordinator coordinator();

        @Component.Builder
        interface Builder {
            @BindsInstance
            Builder vertx(Vertx vertx);

            @BindsInstance
            Builder config(@VertxConfig JsonObject config);

            @BindsInstance
            Builder jobRepository(JobRepository repository);

            @BindsInstance
            Builder cronRepository(CronRepository repository);

            PersistentGraph build();
        }
    }

    @Singleton
    @Component(modules = {ConfigParsingModule.class, CronPersistenceModule.class, TestBindings.class})
    interface SchedulerGraph {
        CronScheduler scheduler();

        JobCoordinator coordinator();

        @Component.Builder
        interface Builder {
            @BindsInstance
            Builder vertx(Vertx vertx);

            @BindsInstance
            Builder config(@VertxConfig JsonObject config);

            @BindsInstance
            Builder jobRepository(JobRepository repository);

            @BindsInstance
            Builder cronRepository(CronRepository repository);

            SchedulerGraph build();
        }
    }

    @Singleton
    @Component(modules = {ConfigParsingModule.class, CronModule.class, TestBindings.class})
    interface MemoryGraph {
        CronScheduler scheduler();

        @Component.Builder
        interface Builder {
            @BindsInstance
            Builder vertx(Vertx vertx);

            @BindsInstance
            Builder config(@VertxConfig JsonObject config);

            MemoryGraph build();
        }
    }
}
