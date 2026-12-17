// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.eventbus.EventBusExceptionMapper;
import dev.vertique.core.eventbus.LocalMessageCodec;
import dev.vertique.core.exception.ValidationException;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobInterceptor;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.cron.admin.CronAdministration;
import dev.vertique.job.cron.admin.CronControl;
import dev.vertique.job.cron.admin.ManagedCronJob;
import dev.vertique.job.cron.exception.CronControlConflictException;
import dev.vertique.job.cron.exception.CronControlConflictException.Reason;
import dev.vertique.job.cron.exception.CronControlNotFoundException;
import dev.vertique.job.cron.exception.CronControlUnavailableException;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceTargetResolver;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

/**
 * Tests cron administration against a real {@link CronScheduler} and an in-memory {@link CronRepository} whose
 * answers can be held or failed: startup validation, command outcomes, reservation cleanup, deadline and shutdown
 * fencing, context isolation, and the admission gate for timers and misfire recovery.
 */
@DisplayName("Cron administration")
@ExtendWith(VertxExtension.class)
class ManagedCronAdministrationTest {

    private static final String JOB = "managed-job";
    private static final String ADDRESS = "test.managed";

    private Vertx vertx;
    private JobRepository repository;
    private FakeStore store;
    private ServiceTargetResolver resolver;
    private CronScheduler scheduler;
    private MessageConsumer<?> handler;
    private final List<DispatchEnvelope<?>> dispatched = new CopyOnWriteArrayList<>();
    private final List<JobDispatchContext> dispatchContexts = new CopyOnWriteArrayList<>();
    private final AtomicReference<Context> dispatchThreadContext = new AtomicReference<>();
    private volatile boolean reply;

    @BeforeEach
    void setUp(Vertx injected) {
        vertx = injected;
        try {
            vertx.eventBus().registerCodec(new LocalMessageCodec<>("dispatch.envelope"));
        } catch (IllegalStateException e) {
            // Already registered.
        }
        reply = true;
        store = new FakeStore();
        resolver = mock(ServiceTargetResolver.class);
        when(resolver.resolve(anyString())).thenReturn(resolvedTo(ADDRESS));
        repository = mock(JobRepository.class);
        when(repository.saveLogs(any(), any())).thenReturn(Future.succeededFuture());
        when(repository.completeExecution(any(), any(), any(), any(), any()))
                .thenReturn(Future.succeededFuture(Optional.empty()));
        handler = vertx.eventBus().consumer(ADDRESS, message -> {
            DispatchEnvelope<?> body = (DispatchEnvelope<?>) message.body();
            dispatched.add(body);
            if (reply) {
                body.replyAddress().ifPresent(address -> vertx.eventBus()
                        .send(
                                address,
                                DispatchEnvelope.of("done"),
                                new DeliveryOptions().setCodecName("dispatch.envelope")));
            }
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        if (scheduler != null) {
            await(scheduler.stop());
        }
        if (handler != null) {
            await(handler.unregister());
        }
    }

    @Nested
    @DisplayName("startup")
    class Startup {

        @Test
        @DisplayName("a selection naming no registered job fails start")
        void unknownJob() {
            assertStartFails(definition(JOB), new ManagedCronJob("other"));
        }

        @Test
        @DisplayName("a selected EVERY_INSTANCE job fails start")
        void everyInstance() {
            assertStartFails(
                    definition(JOB, ExecutionMode.EVERY_INSTANCE, true, MisfirePolicy.SKIP), new ManagedCronJob(JOB));
        }

        @Test
        @DisplayName("a selected untracked job fails start")
        void untracked() {
            assertStartFails(
                    definition(JOB, ExecutionMode.SINGLE_INSTANCE, false, MisfirePolicy.SKIP), new ManagedCronJob(JOB));
        }

        @Test
        @DisplayName("two selections of one job fail start, even when they are equal in every field")
        void duplicateSelection() {
            assertStartFails(definition(JOB), new ManagedCronJob(JOB), new ManagedCronJob(JOB));
        }

        @Test
        @DisplayName("a selection on an in-memory scheduler fails start")
        void inMemory() {
            scheduler = new CronScheduler(
                    vertx,
                    Set.of(),
                    null,
                    null,
                    resolver,
                    new EventBusClient(vertx, new EventBusExceptionMapper()),
                    10,
                    0L,
                    0L,
                    DispatchEnvelopeBuilder.forTesting(),
                    "test-node");
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));

            Throwable failure = failureOf(scheduler.start());
            assertInstanceOf(CronRegistrationException.class, failure);
            assertTrue(failure.getMessage().contains("no cron repository is bound"), failure.getMessage());
        }

        @Test
        @DisplayName("recovery does not read schedules until the control rows are provisioned")
        void provisioningPrecedesRecovery() throws Exception {
            store.provisionGate = Promise.promise();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(definition(JOB, ExecutionMode.SINGLE_INSTANCE, true, MisfirePolicy.FIRE_NOW));

            Future<Void> started = scheduler.start();
            Thread.sleep(100);
            assertTrue(store.managedReads.isEmpty());
            assertFalse(started.isComplete());

            store.provisionGate.complete();
            await(started);
            eventually(() -> !store.managedReads.isEmpty());
        }

        @Test
        @DisplayName("every managed registration is initialized from its definition, and only those")
        void provisionsDefinitions() throws Exception {
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(definition(JOB));
            scheduler.register(definition("unselected"));

            await(scheduler.start());

            assertEquals(1, store.provisioned.size());
            CronJobSchedule schedule = store.provisioned.get(0);
            assertEquals(JOB, schedule.jobId());
            assertEquals("0 0 3 1 1 *", schedule.cronExpression());
            assertEquals("service:test.target", schedule.target());
            assertEquals("SINGLE_INSTANCE", schedule.executionMode());
            assertEquals("UTC", schedule.timezone());
            assertEquals("SKIP", schedule.overlapPolicy());
            assertTrue(schedule.enabled());
            assertTrue(schedule.tracked());
            assertNull(schedule.lastFiredAt());
            assertNull(schedule.revision());
            assertNull(schedule.resumedAt());
            assertTrue(schedule.nextFireAt().isAfter(Instant.now()));
        }

        @Test
        @DisplayName("a repeated start waits for the same initialization")
        void repeatedStart() throws Exception {
            store.provisionGate = Promise.promise();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(definition(JOB));

            Future<Void> first = scheduler.start();
            Future<Void> second = scheduler.start();
            assertFalse(second.isComplete());

            store.provisionGate.complete();
            await(first);
            await(second);
        }

        @Test
        @DisplayName("an initialization that answers after stop and restart does not open the new start")
        void lateInitialization() throws Exception {
            Promise<Void> stale = Promise.promise();
            store.provisionGate = stale;
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(definition(JOB));
            Future<Void> first = scheduler.start();

            await(scheduler.stop());
            failureOf(first);
            Promise<Void> current = Promise.promise();
            store.provisionGate = current;
            scheduler.register(definition(JOB, ExecutionMode.SINGLE_INSTANCE, true, MisfirePolicy.FIRE_NOW));
            Future<Void> second = scheduler.start();

            stale.complete();
            Thread.sleep(150);
            assertTrue(store.managedReads.isEmpty());
            assertFalse(second.isComplete());
            assertInstanceOf(
                    CronControlUnavailableException.class,
                    failureOf(scheduler.administration().get(JOB)));

            current.complete();
            await(second);
            eventually(() -> !store.managedReads.isEmpty());
        }

        @Test
        @DisplayName("a provisioning failure fails start")
        void provisioningFailure() {
            store.provisionGate = Promise.promise();
            store.provisionGate.fail("database down");

            assertStartFails(definition(JOB), new ManagedCronJob(JOB));
        }
    }

    @Nested
    @DisplayName("lookup")
    class Lookup {

        @Test
        @DisplayName("status reports the stored state and the configured trigger flag")
        void status() throws Exception {
            CronAdministration admin = start(true, 10);

            assertEquals(new CronControl(JOB, "default", false, 0, true, null), await(admin.get(JOB)));
        }

        @Test
        @DisplayName("a registered but unselected job is missing")
        void unselected() throws Exception {
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(definition(JOB));
            scheduler.register(definition("unselected"));
            await(scheduler.start());

            assertInstanceOf(
                    CronControlNotFoundException.class,
                    failureOf(scheduler.administration().get("unselected")));
        }

        @Test
        @DisplayName("a scheduler that was never started, or was stopped, is unavailable")
        void notRunning() throws Exception {
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(definition(JOB));
            CronAdministration admin = scheduler.administration();
            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.get(JOB)));

            await(scheduler.start());
            await(scheduler.stop());

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.pause(JOB, 0)));
            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.trigger(JOB)));
        }

        @Test
        @DisplayName("a failing control store is unavailable")
        void storeFailure() throws Exception {
            CronAdministration admin = start(true, 10);
            store.readFailure = new IllegalStateException("connection refused");

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.get(JOB)));
        }

        @Test
        @DisplayName("status of a selected job whose schedule is absent is unavailable")
        void absentSchedule() throws Exception {
            CronAdministration admin = start(true, 10);
            store.rowAbsent = true;

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.get(JOB)));
        }

        @Test
        @DisplayName("status of a selected job whose schedule is not managed is unavailable")
        void unmanagedSchedule() throws Exception {
            CronAdministration admin = start(true, 10);
            store.controlAbsent = true;

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.get(JOB)));
        }

        @Test
        @DisplayName("status is one read within the admission deadline")
        void boundedStatus() throws Exception {
            AtomicLong nanos = new AtomicLong();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))), nanos::get);
            scheduler.register(definition(JOB));
            await(scheduler.start());

            await(scheduler.administration().get(JOB));

            assertEquals(List.of(ManagedCronControl.DEADLINE), List.copyOf(store.managedReads));
            assertTrue(store.plainReads.isEmpty());
        }

        @Test
        @DisplayName("malformed arguments fail the future with a validation error")
        void invalidArguments() throws Exception {
            CronAdministration admin = start(true, 10);

            assertInstanceOf(ValidationException.class, failureOf(admin.get(null)));
            assertInstanceOf(ValidationException.class, failureOf(admin.get(" ")));
            assertInstanceOf(ValidationException.class, failureOf(admin.get("a\nb")));
            assertInstanceOf(ValidationException.class, failureOf(admin.pause(JOB, -1)));
            assertInstanceOf(ValidationException.class, failureOf(admin.resume("x".repeat(256), 0)));
            assertInstanceOf(ValidationException.class, failureOf(admin.trigger(null)));
            assertInstanceOf(ValidationException.class, failureOf(admin.trigger(" ")));
        }

        @Test
        @DisplayName("administration cannot be requested from a scheduler it was not enabled on")
        void notEnabled() {
            scheduler = build(10);

            assertThrows(IllegalStateException.class, scheduler::administration);
        }
    }

    @Nested
    @DisplayName("pause and resume")
    class PauseAndResume {

        @Test
        @DisplayName("a pause advances the revision once and a repeat at the new revision returns it unchanged")
        void changeThenUnchanged() throws Exception {
            CronAdministration admin = start(true, 10);

            CronControl paused = await(admin.pause(JOB, 0));
            assertEquals(new CronControl(JOB, "default", true, 1, true, null), paused);
            assertEquals(paused, await(admin.get(JOB)));

            CronControl repeated = await(admin.pause(JOB, 1));
            assertEquals(paused, repeated);
            assertEquals(paused, await(admin.get(JOB)));
        }

        @Test
        @DisplayName("a resume advances the revision once with its boundary, and a repeat returns it unchanged")
        void resumeThenUnchanged() throws Exception {
            CronAdministration admin = start(true, 10);
            await(admin.pause(JOB, 0));

            CronControl resumed = await(admin.resume(JOB, 1));
            assertFalse(resumed.paused());
            assertEquals(2, resumed.revision());
            assertEquals(store.state.resumedAt(), resumed.resumedAt());
            assertEquals(resumed, await(admin.get(JOB)));

            CronControl repeated = await(admin.resume(JOB, 2));
            assertEquals(resumed, repeated);
            assertEquals(resumed, await(admin.get(JOB)));
        }

        @Test
        @DisplayName("an active job resumed at its current revision is returned unchanged")
        void resumeNeverPaused() throws Exception {
            CronAdministration admin = start(true, 10);

            assertEquals(new CronControl(JOB, "default", false, 0, true, null), await(admin.resume(JOB, 0)));
        }

        @Test
        @DisplayName("a stale revision conflicts even when the desired state already holds, and changes nothing")
        void stale() throws Exception {
            CronAdministration admin = start(true, 10);
            CronControl paused = await(admin.pause(JOB, 0));

            assertReason(Reason.STALE, admin.pause(JOB, 0));
            assertReason(Reason.STALE, admin.resume(JOB, 0));
            assertEquals(paused, await(admin.get(JOB)));

            CronControl resumed = await(admin.resume(JOB, 1));

            assertReason(Reason.STALE, admin.resume(JOB, 1));
            assertReason(Reason.STALE, admin.pause(JOB, 1));
            assertEquals(resumed, await(admin.get(JOB)));
        }
    }

    @Nested
    @DisplayName("trigger")
    class Trigger {

        @Test
        @DisplayName("admits one tracked execution without a tick and dispatches it once")
        void admitsAndDispatches() throws Exception {
            CronAdministration admin = start(true, 10);

            UUID executionId = await(admin.trigger(JOB));

            JobExecution admitted = store.manual.get(0);
            assertEquals(admitted.id(), executionId);
            assertEquals(7, admitted.id().version());
            assertNull(admitted.scheduledAt());
            assertEquals(JobType.CRON, admitted.jobType());
            assertEquals(JobState.PROCESSING, admitted.state());
            assertEquals("cron", admitted.queue());
            assertEquals("test-node", admitted.lockedBy());
            assertEquals(ADDRESS, admitted.handler());
            assertEquals(0, admitted.attemptNumber());
            assertEquals(1, admitted.maxAttempts());
            assertEquals("default", admitted.scopeKey());
            eventually(() -> dispatched.size() == 1);
            assertEquals(store.admittedAt, dispatchContexts.get(0).scheduledAt());
        }

        @Test
        @DisplayName("a manual run leaves the control revision unchanged")
        void revisionUnchanged() throws Exception {
            CronAdministration admin = start(true, 10);

            await(admin.trigger(JOB));

            assertEquals(new CronControl(JOB, "default", false, 0, true, null), await(admin.get(JOB)));
        }

        @Test
        @DisplayName("completion is recorded on the execution and leaves the schedule's fire times alone")
        void completionSkipsFireTimes() throws Exception {
            CronAdministration admin = start(true, 10);

            UUID executionId = await(admin.trigger(JOB));

            verify(repository, timeout(2000))
                    .completeExecution(argThat(executionId::equals), any(JobState.class), any(), any(), any());
            Thread.sleep(100);
            assertTrue(store.fireTimeUpdates.isEmpty());
        }

        @Test
        @DisplayName("a job selected without trigger permission refuses manual runs before the store is called")
        void disabled() throws Exception {
            CronAdministration admin = start(false, 10);

            assertReason(Reason.DISABLED, admin.trigger(JOB));
            assertEquals(0, store.manualCalls);
        }

        @Test
        @DisplayName("a paused job refuses a manual run")
        void paused() throws Exception {
            CronAdministration admin = start(true, 10);
            await(admin.pause(JOB, 0));

            assertReason(Reason.PAUSED, admin.trigger(JOB));
            assertTrue(store.manual.isEmpty());
        }

        @Test
        @DisplayName("a job still in flight on this node is busy without a store call")
        void busy() throws Exception {
            reply = false;
            CronAdministration admin = start(true, 10);
            await(admin.trigger(JOB));
            eventually(() -> dispatched.size() == 1);

            assertReason(Reason.BUSY, admin.trigger(JOB));
            assertEquals(1, store.manualCalls);
        }

        @Test
        @DisplayName("a full node refuses instead of waiting for a slot")
        void noFreeSlot() throws Exception {
            reply = false;
            scheduler = build(1);
            scheduler.enableAdministration(
                    new CronManagement(Set.of(new ManagedCronJob(JOB, true), new ManagedCronJob("second", true))));
            scheduler.register(definition(JOB));
            scheduler.register(definition("second"));
            await(scheduler.start());
            CronAdministration admin = scheduler.administration();
            await(admin.trigger(JOB));

            assertReason(Reason.BUSY, admin.trigger("second"));
            assertEquals(1, store.manualCalls);
        }

        @Test
        @DisplayName("an unresolvable target is unavailable and releases the guard and the slot")
        void unresolvableTarget() throws Exception {
            CronAdministration admin = start(true, 1);
            when(resolver.resolve(anyString())).thenThrow(new IllegalArgumentException("unknown target"));

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.trigger(JOB)));
            assertTrue(store.manual.isEmpty());

            org.mockito.Mockito.reset(resolver);
            when(resolver.resolve(anyString())).thenReturn(resolvedTo(ADDRESS));
            assertAdmits(admin);
        }

        @Test
        @DisplayName("a failed admission is unavailable, sends nothing and releases the guard and the slot")
        void failedAdmission() throws Exception {
            CronAdministration admin = start(true, 1);
            store.manualFailure = new IllegalStateException("commit reply lost");

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.trigger(JOB)));
            assertTrue(dispatched.isEmpty());

            store.manualFailure = null;
            assertAdmits(admin);
        }

        @Test
        @DisplayName("a store that throws synchronously releases the guard and the slot")
        void synchronousStoreThrow() throws Exception {
            CronAdministration admin = start(true, 1);
            store.manualThrow = new IllegalStateException("pool closed");

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.trigger(JOB)));

            store.manualThrow = null;
            assertAdmits(admin);
        }

        @Test
        @DisplayName("an admission that does not settle in time is unavailable and its late commit sends nothing")
        void deadline() throws Exception {
            CronAdministration admin = start(true, 1);
            Promise<CronRepository.ManualOutcome> held = Promise.promise();
            store.heldManual = held;

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.trigger(JOB)));

            held.complete(new CronRepository.ManualOutcome.Admitted(UUID.randomUUID(), Instant.now()));
            store.heldManual = null;
            Thread.sleep(200);
            assertTrue(dispatched.isEmpty());
            assertAdmits(admin);
        }

        @Test
        @DisplayName("stopping while an admission is pending fails it and fences the late commit")
        void stopDuringAdmission() throws Exception {
            CronAdministration admin = start(true, 10);
            Promise<CronRepository.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            Future<UUID> pending = admin.trigger(JOB);
            eventually(() -> store.manualCalls == 1);

            await(scheduler.stop());

            assertInstanceOf(CronControlUnavailableException.class, failureOf(pending));
            held.complete(new CronRepository.ManualOutcome.Admitted(UUID.randomUUID(), Instant.now()));
            Thread.sleep(200);
            assertTrue(dispatched.isEmpty());
        }

        @Test
        @DisplayName("the run is dispatched on the scheduler's context and the answer returns on the caller's")
        void contextIsolation() throws Exception {
            Context owner = contextFromNewThread();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))));
            scheduler.register(definition(JOB));
            CompletableFuture<Future<Void>> started = new CompletableFuture<>();
            owner.runOnContext(v -> started.complete(scheduler.start()));
            await(started.get(5, TimeUnit.SECONDS));

            // A non-Vert.x thread keeps the context it first obtained, so each side needs its own thread.
            Context caller = contextFromNewThread();
            assertNotSame(owner, caller);
            CompletableFuture<Context> answeredOn = new CompletableFuture<>();
            caller.runOnContext(v -> scheduler
                    .administration()
                    .trigger(JOB)
                    .onComplete(ar -> answeredOn.complete(Vertx.currentContext())));

            assertSame(caller, answeredOn.get(5, TimeUnit.SECONDS));
            assertSame(owner, dispatchThreadContext.get());
        }
    }

    @Nested
    @DisplayName("reservation release")
    class ReservationRelease {

        @Test
        @DisplayName("a pause under the lock releases exactly once")
        void paused() throws Exception {
            assertReleasedOnce(new CronRepository.ManualOutcome.Paused());
        }

        @Test
        @DisplayName("a failed admission releases exactly once")
        void failed() throws Exception {
            assertReleasedOnce(null);
        }

        private void assertReleasedOnce(CronRepository.ManualOutcome outcome) throws Exception {
            reply = false;
            scheduler = build(1);
            scheduler.enableAdministration(
                    new CronManagement(Set.of(new ManagedCronJob(JOB, true), new ManagedCronJob("second", true))));
            scheduler.register(definition(JOB));
            scheduler.register(definition("second"));
            await(scheduler.start());
            CronAdministration admin = scheduler.administration();
            Promise<CronRepository.ManualOutcome> held = Promise.promise();
            if (outcome != null) {
                held.complete(outcome);
            } else {
                held.fail("commit reply lost");
            }
            store.heldManual = held;
            admin.trigger(JOB)
                    .toCompletionStage()
                    .toCompletableFuture()
                    .handle((receipt, error) -> null)
                    .get(5, TimeUnit.SECONDS);
            assertEquals(1, store.manualCalls);
            store.heldManual = null;

            // Released at least once: the single slot and the guard can be taken again.
            assertAdmits(admin);
            // Released at most once: with that run still holding the single slot, another job finds none free.
            assertReason(Reason.BUSY, admin.trigger("second"));
        }
    }

    @Nested
    @DisplayName("late saves")
    class LateSaves {

        @Test
        @DisplayName("a restart that re-registers the job as enabled neither resumes it nor recovers its ticks")
        void pauseSurvivesReregistration() throws Exception {
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
            CronAdministration admin = start(true, 10);
            await(admin.pause(JOB, 0));
            await(scheduler.stop());
            int reads = store.managedReads.size();

            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            assertTrue(store.provisioned.get(store.provisioned.size() - 1).enabled());
            eventually(() -> store.managedReads.size() > reads);
            assertEquals(new CronControl(JOB, "default", true, 1, true, null), await(admin.get(JOB)));
            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
        }
    }

    @Nested
    @DisplayName("timer and recovery admission")
    class Gate {

        @Test
        @DisplayName("a selected job's ticks are elected through the store and keep coming after a store failure")
        void ticksUseStore() throws Exception {
            store.tickFailures = 1;
            scheduler = buildCompressed();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(everySecond(JOB));
            await(scheduler.start());

            eventually(() -> store.ticks.size() >= 3);
            assertTrue(store.elected.isEmpty());
            assertTrue(dispatched.isEmpty());
        }

        @Test
        @DisplayName("a won tick is dispatched")
        void wonTick() throws Exception {
            store.tickWins = true;
            scheduler = buildCompressed();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(everySecond(JOB));
            await(scheduler.start());

            eventually(() -> !dispatched.isEmpty());
        }

        @Test
        @DisplayName("an unselected job on the same scheduler keeps the ordinary repository election")
        void unselectedUsesRepository() throws Exception {
            scheduler = buildCompressed();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(everySecond(JOB));
            scheduler.register(everySecond("unselected"));
            await(scheduler.start());

            eventually(() -> store.elected.contains("unselected"));
            eventually(() -> store.tickJobs.contains(JOB));
            assertEquals(Set.of(JOB), Set.copyOf(store.tickJobs));
            assertEquals(Set.of("unselected"), Set.copyOf(store.elected));
        }

        @Test
        @DisplayName("a local tick is skipped while a manual reservation waits for the store")
        void tickSkippedDuringReservation() throws Exception {
            scheduler = buildCompressed();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))));
            scheduler.register(everySecond(JOB));
            Promise<CronRepository.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            await(scheduler.start());
            Future<UUID> pending = scheduler.administration().trigger(JOB);
            eventually(() -> store.manualCalls == 1);

            int ticksDuringReservation = store.ticks.size();
            Thread.sleep(500);
            assertEquals(ticksDuringReservation, store.ticks.size());

            held.fail("lock timeout");
            assertInstanceOf(CronControlUnavailableException.class, failureOf(pending));
            eventually(() -> store.ticks.size() > ticksDuringReservation);
            assertTrue(dispatched.isEmpty());
        }

        @Test
        @DisplayName("recovery of a paused job admits nothing")
        void recoveryWhilePaused() throws Exception {
            store.state = new ControlState(true, 1, null);
            scheduleFiredHoursAgo();
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            eventually(() -> !store.managedReads.isEmpty());
            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());
        }

        @Test
        @DisplayName("recovery whose control read fails admits nothing")
        void recoveryWhenReadFails() throws Exception {
            store.readFailure = new IllegalStateException("connection refused");
            scheduleFiredHoursAgo();
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            eventually(() -> !store.managedReads.isEmpty());
            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());
        }

        @Test
        @DisplayName("recovery considers only the ticks after the resume boundary, in order, past a failed one")
        void recoveryAfterResume() throws Exception {
            Instant boundary = Instant.now().minus(3, ChronoUnit.HOURS);
            store.state = new ControlState(false, 2, boundary);
            store.tickFailures = 1;
            store.row = firedAt(Instant.now().minus(Duration.ofDays(30)));
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            eventually(() -> store.ticks.size() >= 3);
            Thread.sleep(200);
            assertTrue(store.ticks.size() <= 4, "only the ticks after the boundary may be considered");
            assertTrue(store.ticks.stream().allMatch(tick -> tick.isAfter(boundary)));
            assertEquals(store.ticks.stream().sorted().toList(), List.copyOf(store.ticks));
        }

        @Test
        @DisplayName("recovery reads the schedule and its control state once, within the admission deadline")
        void recoveryUsesOneCombinedRead() throws Exception {
            AtomicLong nanos = new AtomicLong();
            scheduleFiredHoursAgo();
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))), nanos::get);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());

            eventually(() -> !store.ticks.isEmpty());
            assertEquals(List.of(Duration.ofSeconds(2)), List.copyOf(store.managedReads));
            assertTrue(store.plainReads.isEmpty());
        }

        @Test
        @DisplayName("recovery of a selected job whose schedule has no control state admits nothing")
        void recoveryWithoutControl() throws Exception {
            scheduleFiredHoursAgo();
            store.controlAbsent = true;
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            eventually(() -> !store.managedReads.isEmpty());
            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());
            assertTrue(store.elected.isEmpty());
        }

        @Test
        @DisplayName("recovery of a selected job whose schedule is absent admits nothing")
        void recoveryWithoutSchedule() throws Exception {
            store.rowAbsent = true;
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            eventually(() -> !store.managedReads.isEmpty());
            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());
            assertTrue(store.elected.isEmpty());
        }

        @Test
        @DisplayName("a recovery read answered past the deadline admits nothing")
        void recoveryReadPastDeadline() throws Exception {
            AtomicLong nanos = new AtomicLong();
            scheduleFiredHoursAgo();
            Promise<Optional<CronJobSchedule>> held = Promise.promise();
            store.heldRead = held;
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))), nanos::get);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            eventually(() -> store.managedReads.size() == 1);

            nanos.addAndGet(ManagedCronControl.DEADLINE.toNanos());
            held.complete(Optional.of(withControl(store.row, store.state)));

            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());
        }

        @Test
        @DisplayName("a pause after the recovery read still refuses the recovered tick at admission")
        void recoveredTickIsRecheckedAtAdmission() throws Exception {
            store.tickWins = true;
            scheduleFiredHoursAgo();
            Promise<Optional<CronJobSchedule>> held = Promise.promise();
            store.heldRead = held;
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            eventually(() -> store.managedReads.size() == 1);

            ControlState read = store.state;
            store.state = new ControlState(true, 1, null);
            held.complete(Optional.of(withControl(store.row, read)));

            eventually(() -> store.ticks.size() == 1);
            Thread.sleep(200);
            assertTrue(dispatchContexts.isEmpty());
            assertTrue(store.elected.isEmpty());
        }

        @Test
        @DisplayName("an unselected job recovers through the ordinary read, whatever the control state says")
        void unselectedRecoveryIgnoresControl() throws Exception {
            store.state = new ControlState(true, 1, null);
            scheduleFiredHoursAgo();
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(definition(JOB));
            scheduler.register(definition(
                    "unselected", "0 0 * * * *", ExecutionMode.SINGLE_INSTANCE, true, MisfirePolicy.FIRE_NOW));
            await(scheduler.start());

            eventually(() -> store.elected.contains("unselected"));
            assertEquals(List.of("unselected"), List.copyOf(store.plainReads));
            assertTrue(store.managedReads.isEmpty());
            assertTrue(store.ticks.isEmpty());
        }

        private void scheduleFiredHoursAgo() {
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
        }
    }

    @Nested
    @DisplayName("admission budget")
    class AdmissionBudget {

        private final AtomicLong nanos = new AtomicLong();

        private CronAdministration startWithClock() throws Exception {
            scheduler = build(1);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))), nanos::get);
            scheduler.register(definition(JOB));
            await(scheduler.start());
            return scheduler.administration();
        }

        private void resolutionTakes(Duration duration) {
            when(resolver.resolve(anyString())).thenAnswer(invocation -> {
                nanos.addAndGet(duration.toNanos());
                return resolvedTo(ADDRESS);
            });
        }

        @Test
        @DisplayName("a budget used up by target resolution refuses before the store and releases the reservation")
        void exhaustedBeforeStore() throws Exception {
            CronAdministration admin = startWithClock();
            resolutionTakes(Duration.ofSeconds(2));

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.trigger(JOB)));
            assertEquals(0, store.manualCalls);
            assertTrue(dispatched.isEmpty());

            resolutionTakes(Duration.ZERO);
            assertAdmits(admin);
        }

        @Test
        @DisplayName("the store receives only the time that is left after target resolution")
        void remainingTime() throws Exception {
            CronAdministration admin = startWithClock();
            resolutionTakes(Duration.ofMillis(1500));

            assertAdmits(admin);
            assertEquals(Duration.ofMillis(500), store.manualTimeout);
        }

        @Test
        @DisplayName("a manual commit answered past the deadline, ahead of the deadline timer, sends nothing")
        void lateManualAnswer() throws Exception {
            CronAdministration admin = startWithClock();
            Promise<CronRepository.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            Future<UUID> pending = admin.trigger(JOB);
            eventually(() -> store.manualCalls == 1);

            nanos.addAndGet(Duration.ofSeconds(2).toNanos());
            held.complete(new CronRepository.ManualOutcome.Admitted(UUID.randomUUID(), Instant.now()));

            assertInstanceOf(CronControlUnavailableException.class, failureOf(pending));
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("a won tick answered past the deadline, ahead of the deadline timer, sends nothing")
        void lateTickAnswer() throws Exception {
            store.tickWins = true;
            store.beforeTickAnswer = () -> nanos.addAndGet(ManagedCronControl.DEADLINE.toNanos());
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
            scheduler = build(1);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))), nanos::get);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());

            eventually(() -> nanos.get() >= ManagedCronControl.DEADLINE.toNanos());
            // Completes only if the refused tick released the job's guard and the single slot.
            store.beforeTickAnswer = null;
            eventually(() -> {
                try {
                    await(scheduler.administration().trigger(JOB));
                    return true;
                } catch (Exception e) {
                    return false;
                }
            });
            eventually(() -> !dispatchContexts.isEmpty());
            assertEquals(1, dispatchContexts.size());
            assertEquals(store.admittedAt, dispatchContexts.get(0).scheduledAt());
        }

        @Test
        @DisplayName("a store failure is logged without its message or cause")
        void storeFailureLog() throws Exception {
            CronAdministration admin = startWithClock();
            store.readFailure = new IllegalStateException("password=hunter2");
            Logger logger = (Logger) LoggerFactory.getLogger(ManagedCronControl.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            try {
                failureOf(admin.get(JOB));

                List<ILoggingEvent> failures = List.copyOf(appender.list).stream()
                        .filter(event -> event.getFormattedMessage().contains("store call failed"))
                        .toList();
                assertEquals(1, failures.size());
                assertEquals(
                        "Cron control store call failed: category store-failure, 0ms",
                        failures.get(0).getFormattedMessage());
                assertNull(failures.get(0).getThrowableProxy());
            } finally {
                logger.detachAppender(appender);
            }
        }
    }

    @Nested
    @DisplayName("restart fencing")
    class RestartFencing {

        @Test
        @DisplayName("a schedule read resolved after stop, re-registration and start admits nothing")
        void delayedScheduleRead() throws Exception {
            store.tickWins = true;
            Promise<Optional<CronJobSchedule>> held = Promise.promise();
            store.heldRead = held;
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB))));
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            eventually(() -> store.managedReads.size() == 1);

            restartWith(definition(JOB));
            held.complete(Optional.of(withControl(firedHoursAgo(), store.state)));
            drainContext();

            assertTrue(store.ticks.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("an ordinary schedule read resolved after stop, re-registration and start elects nothing")
        void delayedOrdinaryScheduleRead() throws Exception {
            Promise<Optional<CronJobSchedule>> held = Promise.promise();
            store.heldPlainRead = held;
            scheduler = build(10);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            eventually(() -> store.plainReads.size() == 1);

            restartWith(definition(JOB));
            held.complete(Optional.of(firedHoursAgo()));
            drainContext();

            assertTrue(store.elected.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("an election won after stop, re-registration and start is not dispatched")
        void delayedElection() throws Exception {
            Promise<Optional<UUID>> held = Promise.promise();
            store.heldElection = held;
            store.row = firedHoursAgo();
            scheduler = build(10);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            eventually(() -> store.elected.contains(JOB));

            restartWith(definition(JOB));
            held.complete(Optional.of(UUID.randomUUID()));
            drainContext();

            assertTrue(dispatchContexts.isEmpty());
        }

        private void restartWith(CronJobDefinition replacement) throws Exception {
            await(scheduler.stop());
            scheduler.register(replacement);
            await(scheduler.start());
        }

        private void drainContext() throws Exception {
            CompletableFuture<Void> drained = new CompletableFuture<>();
            vertx.getOrCreateContext().runOnContext(v -> drained.complete(null));
            drained.get(5, TimeUnit.SECONDS);
        }

        private CronJobSchedule firedHoursAgo() {
            return firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
        }
    }

    // --- Fixtures ---

    private static CronJobSchedule firedAt(Instant lastFiredAt) {
        return new CronJobSchedule(
                JOB,
                "0 0 * * * *",
                ADDRESS,
                "eventbus:" + ADDRESS,
                "SINGLE_INSTANCE",
                "UTC",
                true,
                "SKIP",
                true,
                lastFiredAt,
                null,
                null,
                null);
    }

    /** Control state the fake store keeps beside its schedule definition and fire times. */
    private record ControlState(boolean paused, long revision, Instant resumedAt) {}

    private static CronJobSchedule withControl(CronJobSchedule row, ControlState state) {
        return new CronJobSchedule(
                row.jobId(),
                row.cronExpression(),
                row.handler(),
                row.target(),
                row.executionMode(),
                row.timezone(),
                !state.paused(),
                row.overlapPolicy(),
                row.tracked(),
                row.lastFiredAt(),
                row.nextFireAt(),
                state.revision(),
                state.resumedAt());
    }

    private Context contextFromNewThread() throws Exception {
        CompletableFuture<Context> context = new CompletableFuture<>();
        new Thread(() -> context.complete(vertx.getOrCreateContext())).start();
        return context.get(5, TimeUnit.SECONDS);
    }

    private CronAdministration start(boolean allowTrigger, int maxConcurrentJobs) throws Exception {
        scheduler = build(maxConcurrentJobs);
        scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, allowTrigger))));
        scheduler.register(definition(JOB));
        await(scheduler.start());
        return scheduler.administration();
    }

    private void assertStartFails(CronJobDefinition job, ManagedCronJob... selections) {
        scheduler = build(10);
        scheduler.enableAdministration(new CronManagement(Set.of(selections)));
        scheduler.register(job);

        failureOf(scheduler.start());
        assertInstanceOf(
                CronControlUnavailableException.class,
                failureOf(scheduler.administration().get(JOB)));
    }

    private void assertAdmits(CronAdministration admin) throws Exception {
        UUID executionId = await(admin.trigger(JOB));
        assertEquals(store.manual.get(store.manual.size() - 1).id(), executionId);
    }

    private static void assertReason(Reason expected, Future<?> outcome) {
        CronControlConflictException conflict =
                assertInstanceOf(CronControlConflictException.class, failureOf(outcome));
        assertEquals(expected, conflict.reason());
    }

    private CronScheduler build(int maxConcurrentJobs) {
        return build(maxConcurrentJobs, new SystemCronTickPlanner());
    }

    private CronScheduler buildForRecovery() {
        // Keep live timers out of recovery assertions even if the test crosses the hour.
        return build(
                10,
                (job, previous, now) -> new CronTickPlanner.Tick(
                        now.truncatedTo(ChronoUnit.SECONDS).plusSeconds(3600), 3_600_000L));
    }

    private CronScheduler buildCompressed() {
        return build(10, new CompressedCronTickPlanner());
    }

    private CronScheduler build(int maxConcurrentJobs, CronTickPlanner planner) {
        return new CronScheduler(
                vertx,
                Set.of(recordingInterceptor()),
                repository,
                store,
                resolver,
                new EventBusClient(vertx, new EventBusExceptionMapper()),
                maxConcurrentJobs,
                0L,
                0L,
                DispatchEnvelopeBuilder.forTesting(),
                planner,
                "test-node");
    }

    private JobInterceptor recordingInterceptor() {
        return new JobInterceptor() {
            @Override
            public void onDispatch(JobDispatchContext context) {
                dispatchThreadContext.set(Vertx.currentContext());
                dispatchContexts.add(context);
            }
        };
    }

    private static ResolvedServiceTarget resolvedTo(String address) {
        return new ResolvedServiceTarget("test.target", null, "", "test", "target", null, address);
    }

    /** A job whose own next tick is months away, so only commands and recovery act on it. */
    private static CronJobDefinition definition(String id) {
        return definition(id, ExecutionMode.SINGLE_INSTANCE, true, MisfirePolicy.SKIP);
    }

    private static CronJobDefinition definition(String id, ExecutionMode mode, boolean tracked, MisfirePolicy policy) {
        return definition(id, "0 0 3 1 1 *", mode, tracked, policy);
    }

    private static CronJobDefinition everySecond(String id) {
        return definition(id, "* * * * * *", ExecutionMode.SINGLE_INSTANCE, true, MisfirePolicy.SKIP);
    }

    private static CronJobDefinition hourly(MisfirePolicy policy) {
        return definition(JOB, "0 0 * * * *", ExecutionMode.SINGLE_INSTANCE, true, policy);
    }

    private static CronJobDefinition definition(
            String id, String expression, ExecutionMode mode, boolean tracked, MisfirePolicy policy) {
        return new CronJobDefinition(
                id,
                new CronExpression(expression),
                new CronTargetReference.ServiceTarget("test.target"),
                null,
                mode,
                ZoneId.of("UTC"),
                null,
                OverlapPolicy.SKIP,
                tracked,
                Map.of(),
                policy);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static Throwable failureOf(Future<?> future) {
        ExecutionException failure = assertThrows(
                ExecutionException.class,
                () -> future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
        return failure.getCause();
    }

    private static void eventually(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "condition was not reached in time");
            Thread.sleep(10);
        }
    }

    /** In-memory {@link CronRepository} with one shared state and injectable failures and held answers. */
    private static final class FakeStore implements CronRepository {
        volatile ControlState state = new ControlState(false, 0, null);
        volatile boolean controlAbsent;
        volatile boolean rowAbsent;
        volatile CronJobSchedule row;
        volatile Promise<Optional<CronJobSchedule>> heldRead;
        volatile Promise<Optional<CronJobSchedule>> heldPlainRead;
        volatile RuntimeException readFailure;
        volatile Promise<Optional<UUID>> heldElection;
        final List<String> plainReads = new CopyOnWriteArrayList<>();
        final List<Duration> managedReads = new CopyOnWriteArrayList<>();
        final List<String> elected = new CopyOnWriteArrayList<>();
        final List<String> fireTimeUpdates = new CopyOnWriteArrayList<>();
        volatile Promise<Void> provisionGate;
        volatile RuntimeException manualFailure;
        volatile RuntimeException manualThrow;
        volatile Promise<ManualOutcome> heldManual;
        volatile boolean tickWins;
        volatile int tickFailures;
        volatile int manualCalls;
        volatile Duration manualTimeout;
        volatile Runnable beforeTickAnswer;
        final Instant admittedAt = Instant.parse("2030-01-01T00:00:00Z");
        final List<CronJobSchedule> provisioned = new CopyOnWriteArrayList<>();
        final List<JobExecution> manual = new CopyOnWriteArrayList<>();
        final List<String> tickJobs = new CopyOnWriteArrayList<>();
        final List<Instant> ticks = new CopyOnWriteArrayList<>();

        @Override
        public Future<Void> saveSchedule(CronJobSchedule schedule) {
            return Future.succeededFuture();
        }

        @Override
        public Future<Void> updateScheduleFireTimes(String jobId, Instant lastFiredAt, Instant nextFireAt) {
            fireTimeUpdates.add(jobId);
            return Future.succeededFuture();
        }

        @Override
        public Future<Optional<UUID>> electTick(JobExecution execution) {
            elected.add(execution.jobId());
            return heldElection != null ? heldElection.future() : Future.succeededFuture(Optional.empty());
        }

        @Override
        public Future<Optional<CronJobSchedule>> findSchedule(String jobId) {
            plainReads.add(jobId);
            return heldPlainRead != null ? heldPlainRead.future() : Future.succeededFuture(current());
        }

        @Override
        public Future<Optional<CronJobSchedule>> findSchedule(String jobId, Duration timeout) {
            managedReads.add(timeout);
            if (readFailure != null) {
                return Future.failedFuture(readFailure);
            }
            return heldRead != null ? heldRead.future() : Future.succeededFuture(current());
        }

        private Optional<CronJobSchedule> current() {
            if (rowAbsent) {
                return Optional.empty();
            }
            return Optional.ofNullable(row).map(found -> controlAbsent ? found : withControl(found, state));
        }

        @Override
        public Future<Void> provision(Collection<CronJobSchedule> schedules, Duration timeout) {
            provisioned.addAll(schedules);
            if (row == null) {
                row = firedAt(null);
            }
            return provisionGate != null ? provisionGate.future() : Future.succeededFuture();
        }

        @Override
        public synchronized Future<ChangeOutcome> change(
                String jobId, long expectedRevision, boolean paused, Duration timeout) {
            if (state.revision() != expectedRevision) {
                return Future.succeededFuture(new ChangeOutcome.Stale());
            }
            if (state.paused() == paused) {
                return Future.succeededFuture(new ChangeOutcome.Applied(withControl(row, state), false));
            }
            state = new ControlState(paused, state.revision() + 1, paused ? state.resumedAt() : Instant.now());
            return Future.succeededFuture(new ChangeOutcome.Applied(withControl(row, state), true));
        }

        @Override
        public Future<Optional<UUID>> admitManagedTick(JobExecution execution, Duration timeout) {
            tickJobs.add(execution.jobId());
            ticks.add(execution.scheduledAt());
            Runnable hook = beforeTickAnswer;
            if (hook != null) {
                hook.run();
            }
            if (tickFailures > 0) {
                tickFailures--;
                return Future.failedFuture(new IllegalStateException("rolled back"));
            }
            return Future.succeededFuture(tickWins && !state.paused() ? Optional.of(execution.id()) : Optional.empty());
        }

        @Override
        public synchronized Future<ManualOutcome> admitManual(JobExecution execution, Duration timeout) {
            manualTimeout = timeout;
            manualCalls++;
            if (manualThrow != null) {
                throw manualThrow;
            }
            if (heldManual != null) {
                return heldManual.future();
            }
            if (manualFailure != null) {
                return Future.failedFuture(manualFailure);
            }
            if (state.paused()) {
                return Future.succeededFuture(new ManualOutcome.Paused());
            }
            manual.add(execution);
            return Future.succeededFuture(new ManualOutcome.Admitted(execution.id(), admittedAt));
        }
    }
}
