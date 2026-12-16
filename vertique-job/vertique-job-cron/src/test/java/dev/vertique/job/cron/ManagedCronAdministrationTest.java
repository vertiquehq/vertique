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
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobInterceptor;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.control.CronControlState;
import dev.vertique.job.control.CronControlStore;
import dev.vertique.job.cron.admin.CronAdministration;
import dev.vertique.job.cron.admin.CronChange;
import dev.vertique.job.cron.admin.CronControl;
import dev.vertique.job.cron.admin.CronTriggerReceipt;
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
import java.util.concurrent.ConcurrentHashMap;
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
 * Tests cron administration against a real {@link CronScheduler} and an in-memory {@link CronControlStore} whose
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
        when(repository.updateScheduleFireTimes(anyString(), any(), any())).thenReturn(Future.succeededFuture());
        when(repository.tryInsert(any(JobExecution.class))).thenReturn(Future.succeededFuture(Optional.empty()));
        when(repository.findSchedule(anyString())).thenReturn(Future.succeededFuture(Optional.empty()));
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
        @DisplayName("a selection without a bound control store fails start")
        void noStore() {
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), null));
            scheduler.register(definition(JOB));

            assertInstanceOf(CronRegistrationException.class, failureOf(scheduler.start()));
        }

        @Test
        @DisplayName("a store bound to another repository or node fails start before anything is provisioned")
        void mismatchedStore() {
            store.bound = false;

            assertStartFails(definition(JOB), new ManagedCronJob(JOB));
            assertTrue(store.provisioned.isEmpty());
        }

        @Test
        @DisplayName("recovery does not read schedules until the control rows are provisioned")
        void provisioningPrecedesRecovery() throws Exception {
            store.provisionGate = Promise.promise();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(definition(JOB, ExecutionMode.SINGLE_INSTANCE, true, MisfirePolicy.FIRE_NOW));

            Future<Void> started = scheduler.start();
            verify(repository, after(100).never()).findSchedule(anyString());
            assertFalse(started.isComplete());

            store.provisionGate.complete();
            await(started);
            verify(repository, timeout(2000)).findSchedule(JOB);
        }

        @Test
        @DisplayName("every managed registration is initialized from its definition, and only those")
        void provisionsDefinitions() throws Exception {
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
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
            assertTrue(schedule.nextFireAt().isAfter(Instant.now()));
        }

        @Test
        @DisplayName("a pause-only selection does not ask the store for trigger references")
        void pauseOnlyProvisioning() throws Exception {
            start(false, 10);

            assertFalse(store.requireTrigger);
        }

        @Test
        @DisplayName("one trigger-enabled selection makes the store verify trigger references")
        void triggerProvisioning() throws Exception {
            scheduler = build(10);
            scheduler.enableAdministration(
                    new CronManagement(Set.of(new ManagedCronJob(JOB), new ManagedCronJob("second", true)), store));
            scheduler.register(definition(JOB));
            scheduler.register(definition("second"));

            await(scheduler.start());

            assertTrue(store.requireTrigger);
        }

        @Test
        @DisplayName("a repeated start waits for the same initialization")
        void repeatedStart() throws Exception {
            store.provisionGate = Promise.promise();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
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
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(definition(JOB));
            Future<Void> first = scheduler.start();

            await(scheduler.stop());
            failureOf(first);
            Promise<Void> current = Promise.promise();
            store.provisionGate = current;
            scheduler.register(definition(JOB, ExecutionMode.SINGLE_INSTANCE, true, MisfirePolicy.FIRE_NOW));
            Future<Void> second = scheduler.start();

            stale.complete();
            verify(repository, after(150).never()).findSchedule(anyString());
            assertFalse(second.isComplete());
            assertInstanceOf(
                    CronControlUnavailableException.class,
                    failureOf(scheduler.administration().get(JOB)));

            current.complete();
            await(second);
            verify(repository, timeout(2000)).findSchedule(JOB);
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
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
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
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(definition(JOB));
            CronAdministration admin = scheduler.administration();
            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.get(JOB)));

            await(scheduler.start());
            await(scheduler.stop());

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.pause(JOB, 0)));
            assertInstanceOf(
                    CronControlUnavailableException.class, failureOf(admin.trigger(JOB, 0, UUID.randomUUID())));
        }

        @Test
        @DisplayName("a failing control store is unavailable")
        void storeFailure() throws Exception {
            CronAdministration admin = start(true, 10);
            store.findFailure = new IllegalStateException("connection refused");

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.get(JOB)));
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
            assertInstanceOf(ValidationException.class, failureOf(admin.trigger(JOB, 0, null)));
            assertInstanceOf(ValidationException.class, failureOf(admin.trigger(JOB, -1, UUID.randomUUID())));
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
        @DisplayName("a change advances the revision once and a repeat at the new revision changes nothing")
        void changeThenUnchanged() throws Exception {
            CronAdministration admin = start(true, 10);

            CronChange paused = await(admin.pause(JOB, 0));
            assertTrue(paused.changed());
            assertTrue(paused.control().paused());
            assertEquals(1, paused.control().revision());

            CronChange repeated = await(admin.pause(JOB, 1));
            assertFalse(repeated.changed());
            assertEquals(1, repeated.control().revision());
        }

        @Test
        @DisplayName("a stale revision conflicts even when the desired state already holds")
        void stale() throws Exception {
            CronAdministration admin = start(true, 10);
            await(admin.pause(JOB, 0));

            assertReason(Reason.STALE, admin.pause(JOB, 0));
            assertReason(Reason.STALE, admin.resume(JOB, 0));
        }
    }

    @Nested
    @DisplayName("trigger")
    class Trigger {

        @Test
        @DisplayName("admits one tracked execution without a tick and dispatches it once")
        void admitsAndDispatches() throws Exception {
            CronAdministration admin = start(true, 10);
            UUID requestId = UUID.randomUUID();

            CronTriggerReceipt receipt = await(admin.trigger(JOB, 0, requestId));

            assertTrue(receipt.created());
            assertEquals(1, receipt.admittedRevision());
            assertEquals("default", receipt.scopeKey());
            assertEquals(requestId, receipt.requestId());
            JobExecution admitted = store.manual.get(0);
            assertEquals(admitted.id(), receipt.executionId());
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
        @DisplayName("completion is recorded on the execution and leaves the schedule's fire times alone")
        void completionSkipsFireTimes() throws Exception {
            CronAdministration admin = start(true, 10);

            CronTriggerReceipt receipt = await(admin.trigger(JOB, 0, UUID.randomUUID()));

            verify(repository, timeout(2000))
                    .completeExecution(
                            argThat(receipt.executionId()::equals), any(JobState.class), any(), any(), any());
            verify(repository, after(100).never()).updateScheduleFireTimes(anyString(), any(), any());
        }

        @Test
        @DisplayName("repeating the identical request returns the receipt and sends nothing, even after a pause")
        void replay() throws Exception {
            CronAdministration admin = start(true, 10);
            UUID requestId = UUID.randomUUID();
            CronTriggerReceipt first = await(admin.trigger(JOB, 0, requestId));
            eventually(() -> dispatched.size() == 1);
            await(admin.pause(JOB, 1));

            CronTriggerReceipt replay = await(admin.trigger(JOB, 0, requestId));

            assertFalse(replay.created());
            assertEquals(first.executionId(), replay.executionId());
            assertEquals(1, replay.admittedRevision());
            assertEquals(1, store.manual.size());
            assertEquals(1, dispatched.size());
        }

        @Test
        @DisplayName("another request at the consumed revision conflicts")
        void competingRequest() throws Exception {
            CronAdministration admin = start(true, 10);
            await(admin.trigger(JOB, 0, UUID.randomUUID()));

            assertReason(Reason.STALE, admin.trigger(JOB, 0, UUID.randomUUID()));
        }

        @Test
        @DisplayName("a job selected without trigger permission refuses manual runs")
        void disabled() throws Exception {
            CronAdministration admin = start(false, 10);

            assertReason(Reason.DISABLED, admin.trigger(JOB, 0, UUID.randomUUID()));
            assertTrue(store.manual.isEmpty());
        }

        @Test
        @DisplayName("a paused job refuses a fresh manual run")
        void paused() throws Exception {
            CronAdministration admin = start(true, 10);
            await(admin.pause(JOB, 0));

            assertReason(Reason.PAUSED, admin.trigger(JOB, 1, UUID.randomUUID()));
            assertTrue(store.manual.isEmpty());
        }

        @Test
        @DisplayName("a revision that cannot advance is stale")
        void exhaustedRevision() throws Exception {
            CronAdministration admin = start(true, 10);
            store.state = new CronControlState(false, Long.MAX_VALUE, null);

            assertReason(Reason.STALE, admin.trigger(JOB, Long.MAX_VALUE, UUID.randomUUID()));
        }

        @Test
        @DisplayName("a job still in flight on this node is busy, while its own receipt stays replayable")
        void busy() throws Exception {
            reply = false;
            CronAdministration admin = start(true, 10);
            UUID requestId = UUID.randomUUID();
            await(admin.trigger(JOB, 0, requestId));
            eventually(() -> dispatched.size() == 1);

            assertReason(Reason.BUSY, admin.trigger(JOB, 1, UUID.randomUUID()));
            assertFalse(await(admin.trigger(JOB, 0, requestId)).created());
            assertEquals(1, store.manual.size());
        }

        @Test
        @DisplayName("a full node refuses instead of waiting for a slot")
        void noFreeSlot() throws Exception {
            reply = false;
            scheduler = build(1);
            scheduler.enableAdministration(new CronManagement(
                    Set.of(new ManagedCronJob(JOB, true), new ManagedCronJob("second", true)), store));
            scheduler.register(definition(JOB));
            scheduler.register(definition("second"));
            await(scheduler.start());
            CronAdministration admin = scheduler.administration();
            await(admin.trigger(JOB, 0, UUID.randomUUID()));

            // The fake keeps one shared state, so the second job sees revision 1.
            assertReason(Reason.BUSY, admin.trigger("second", 1, UUID.randomUUID()));
        }

        @Test
        @DisplayName("an unresolvable target is unavailable and releases the guard and the slot")
        void unresolvableTarget() throws Exception {
            CronAdministration admin = start(true, 1);
            when(resolver.resolve(anyString())).thenThrow(new IllegalArgumentException("unknown target"));

            assertInstanceOf(
                    CronControlUnavailableException.class, failureOf(admin.trigger(JOB, 0, UUID.randomUUID())));
            assertTrue(store.manual.isEmpty());

            org.mockito.Mockito.reset(resolver);
            when(resolver.resolve(anyString())).thenReturn(resolvedTo(ADDRESS));
            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
        }

        @Test
        @DisplayName("a failed admission is unavailable, sends nothing and releases the guard and the slot")
        void failedAdmission() throws Exception {
            CronAdministration admin = start(true, 1);
            store.manualFailure = new IllegalStateException("commit reply lost");

            assertInstanceOf(
                    CronControlUnavailableException.class, failureOf(admin.trigger(JOB, 0, UUID.randomUUID())));
            assertTrue(dispatched.isEmpty());

            store.manualFailure = null;
            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
        }

        @Test
        @DisplayName("a store that throws synchronously releases the guard and the slot")
        void synchronousStoreThrow() throws Exception {
            CronAdministration admin = start(true, 1);
            store.manualThrow = new IllegalStateException("pool closed");

            assertInstanceOf(
                    CronControlUnavailableException.class, failureOf(admin.trigger(JOB, 0, UUID.randomUUID())));

            store.manualThrow = null;
            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
        }

        @Test
        @DisplayName("an admission that does not settle in time is unavailable and its late commit sends nothing")
        void deadline() throws Exception {
            CronAdministration admin = start(true, 1);
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            UUID requestId = UUID.randomUUID();

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.trigger(JOB, 0, requestId)));

            held.complete(new CronControlStore.ManualOutcome.Admitted(
                    new CronControlState.Receipt(requestId, 0, 1, UUID.randomUUID()), Instant.now()));
            store.heldManual = null;
            Thread.sleep(200);
            assertTrue(dispatched.isEmpty());
            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
        }

        @Test
        @DisplayName("stopping while an admission is pending fails it and fences the late commit")
        void stopDuringAdmission() throws Exception {
            CronAdministration admin = start(true, 10);
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            UUID requestId = UUID.randomUUID();
            Future<CronTriggerReceipt> pending = admin.trigger(JOB, 0, requestId);
            eventually(() -> store.manualCalls == 1);

            await(scheduler.stop());

            assertInstanceOf(CronControlUnavailableException.class, failureOf(pending));
            held.complete(new CronControlStore.ManualOutcome.Admitted(
                    new CronControlState.Receipt(requestId, 0, 1, UUID.randomUUID()), Instant.now()));
            Thread.sleep(200);
            assertTrue(dispatched.isEmpty());
        }

        @Test
        @DisplayName("a replay decided under the row lock releases the reservation and sends nothing")
        void replayUnderLock() throws Exception {
            CronAdministration admin = start(true, 1);
            UUID requestId = UUID.randomUUID();
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            held.complete(new CronControlStore.ManualOutcome.Replayed(
                    new CronControlState.Receipt(requestId, 0, 1, UUID.randomUUID())));
            store.heldManual = held;

            assertFalse(await(admin.trigger(JOB, 0, requestId)).created());
            assertTrue(dispatched.isEmpty());

            store.heldManual = null;
            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
        }

        @Test
        @DisplayName("a pause decided under the row lock refuses the run and releases the reservation")
        void pausedUnderLock() throws Exception {
            CronAdministration admin = start(true, 1);
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            held.complete(new CronControlStore.ManualOutcome.Paused());
            store.heldManual = held;

            assertReason(Reason.PAUSED, admin.trigger(JOB, 0, UUID.randomUUID()));

            store.heldManual = null;
            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
        }

        @Test
        @DisplayName("the run is dispatched on the scheduler's context and the answer returns on the caller's")
        void contextIsolation() throws Exception {
            Context owner = contextFromNewThread();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true)), store));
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
                    .trigger(JOB, 0, UUID.randomUUID())
                    .onComplete(ar -> answeredOn.complete(Vertx.currentContext())));

            assertSame(caller, answeredOn.get(5, TimeUnit.SECONDS));
            assertSame(owner, dispatchThreadContext.get());
        }
    }

    @Nested
    @DisplayName("retained requests")
    class RetainedRequests {

        @Test
        @DisplayName("each request replays its own admission after later runs, a pause and a restart")
        void replayAcrossLaterCommands() throws Exception {
            CronAdministration admin = start(true, 10);
            UUID first = UUID.randomUUID();
            UUID second = UUID.randomUUID();
            CronTriggerReceipt a = await(admin.trigger(JOB, 0, first));
            CronTriggerReceipt b = triggerWhenFree(admin, 1, second);
            eventually(() -> dispatched.size() == 2);
            await(admin.pause(JOB, 2));

            assertEquals(
                    new CronTriggerReceipt(JOB, "default", first, a.executionId(), 1, false),
                    await(admin.trigger(JOB, 0, first)));
            assertEquals(
                    new CronTriggerReceipt(JOB, "default", second, b.executionId(), 2, false),
                    await(admin.trigger(JOB, 1, second)));

            await(scheduler.stop());
            scheduler.register(definition(JOB));
            await(scheduler.start());

            assertEquals(
                    new CronTriggerReceipt(JOB, "default", first, a.executionId(), 1, false),
                    await(admin.trigger(JOB, 0, first)));
            assertEquals(3, store.state.revision());
            assertEquals(2, store.manual.size());
            assertEquals(2, dispatched.size());
        }

        @Test
        @DisplayName("a replay needs neither a reservation nor a resolvable target")
        void replayTakesNothing() throws Exception {
            CronAdministration admin = start(true, 10);
            UUID requestId = UUID.randomUUID();
            CronTriggerReceipt first = await(admin.trigger(JOB, 0, requestId));
            eventually(() -> dispatched.size() == 1);
            org.mockito.Mockito.clearInvocations(resolver);

            assertEquals(
                    first.executionId(), await(admin.trigger(JOB, 0, requestId)).executionId());

            assertNull(store.candidates.get(store.candidates.size() - 1).orElse(null));
            verify(resolver, never()).resolve(anyString());
        }

        @Test
        @DisplayName("a request committed elsewhere after the preflight read wins over an unresolvable target")
        void replayBeatsUnresolvableTarget() throws Exception {
            CronAdministration admin = start(true, 1);
            UUID requestId = UUID.randomUUID();
            UUID executionId = UUID.randomUUID();
            when(resolver.resolve(anyString())).thenThrow(new IllegalArgumentException("unknown target"));
            store.afterFind = () -> store.commitElsewhere(JOB, 0, requestId, executionId);

            assertEquals(
                    new CronTriggerReceipt(JOB, "default", requestId, executionId, 1, false),
                    await(admin.trigger(JOB, 0, requestId)));
            assertTrue(dispatched.isEmpty());
        }

        @Test
        @DisplayName("a request committed elsewhere wins over this node's busy guard")
        void replayBeatsBusyGuard() throws Exception {
            CronAdministration admin = start(true, 10);
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            Future<CronTriggerReceipt> holder = admin.trigger(JOB, 0, UUID.randomUUID());
            eventually(() -> store.manualCalls == 1);
            store.heldManual = null;
            UUID requestId = UUID.randomUUID();
            UUID executionId = UUID.randomUUID();
            store.afterFind = () -> store.commitElsewhere(JOB, 0, requestId, executionId);

            assertEquals(executionId, await(admin.trigger(JOB, 0, requestId)).executionId());

            held.complete(new CronControlStore.ManualOutcome.Stale());
            assertReason(Reason.STALE, holder);
            assertTrue(dispatched.isEmpty());
        }

        @Test
        @DisplayName("an expired admission is stale and is not run again")
        void expired() throws Exception {
            CronAdministration admin = start(true, 10);
            UUID requestId = UUID.randomUUID();
            await(admin.trigger(JOB, 0, requestId));
            eventually(() -> dispatched.size() == 1);
            store.receipts.clear();

            assertReason(Reason.STALE, admin.trigger(JOB, 0, requestId));

            assertTrue(store.receipts.isEmpty());
            assertEquals(1, store.manual.size());
            assertEquals(1, dispatched.size());
        }

        @Test
        @DisplayName("removing the trigger opt-in refuses a replay before the store is consulted")
        void disabledReplay() throws Exception {
            CronAdministration admin = start(true, 10);
            UUID requestId = UUID.randomUUID();
            await(admin.trigger(JOB, 0, requestId));
            await(scheduler.stop());
            start(false, 10);
            int findCalls = store.findCalls;
            int manualCalls = store.manualCalls;

            assertReason(Reason.DISABLED, scheduler.administration().trigger(JOB, 0, requestId));

            assertEquals(findCalls, store.findCalls);
            assertEquals(manualCalls, store.manualCalls);
        }

        private CronTriggerReceipt triggerWhenFree(CronAdministration admin, long revision, UUID requestId)
                throws Exception {
            // The previous run releases its guard asynchronously; a busy refusal changes nothing.
            AtomicReference<CronTriggerReceipt> receipt = new AtomicReference<>();
            eventually(() -> {
                try {
                    receipt.set(await(admin.trigger(JOB, revision, requestId)));
                    return true;
                } catch (Exception e) {
                    return false;
                }
            });
            return receipt.get();
        }
    }

    @Nested
    @DisplayName("preflight")
    class Preflight {

        @Test
        @DisplayName("a revision ahead of the stored one is stale without a locked admission")
        void revisionAhead() throws Exception {
            CronAdministration admin = start(true, 10);

            assertReason(Reason.STALE, admin.trigger(JOB, 1, UUID.randomUUID()));

            assertEquals(0, store.manualCalls);
            verify(resolver, never()).resolve(anyString());
        }

        @Test
        @DisplayName("a revision behind the stored one is decided under the lock without a reservation")
        void revisionBehind() throws Exception {
            CronAdministration admin = start(true, 10);
            store.state = new CronControlState(false, 3, null);

            assertReason(Reason.STALE, admin.trigger(JOB, 2, UUID.randomUUID()));

            assertEquals(List.of(Optional.empty()), store.candidates);
            verify(resolver, never()).resolve(anyString());
        }

        @Test
        @DisplayName("a paused job is decided under the lock without a reservation")
        void paused() throws Exception {
            CronAdministration admin = start(true, 10);
            store.state = new CronControlState(true, 1, null);

            assertReason(Reason.PAUSED, admin.trigger(JOB, 1, UUID.randomUUID()));

            assertEquals(List.of(Optional.empty()), store.candidates);
            verify(resolver, never()).resolve(anyString());
        }

        @Test
        @DisplayName("stale takes precedence over a busy guard")
        void staleBeatsBusy() throws Exception {
            CronAdministration admin = start(true, 10);
            Promise<CronControlStore.ManualOutcome> held = holdAdmission(admin);
            store.afterFind = () -> store.state = new CronControlState(false, 1, null);

            assertReason(Reason.STALE, admin.trigger(JOB, 0, UUID.randomUUID()));

            held.fail("lock timeout");
        }

        @Test
        @DisplayName("a busy guard sends no candidate to the store")
        void busy() throws Exception {
            CronAdministration admin = start(true, 10);
            Promise<CronControlStore.ManualOutcome> held = holdAdmission(admin);

            assertReason(Reason.BUSY, admin.trigger(JOB, 0, UUID.randomUUID()));

            assertEquals(2, store.candidates.size());
            assertTrue(store.candidates.get(1).isEmpty());
            held.fail("lock timeout");
        }

        @Test
        @DisplayName("a store that admits a request without a candidate is unavailable")
        void admittedWithoutCandidate() throws Exception {
            CronAdministration admin = start(true, 10);
            store.state = new CronControlState(false, 1, null);
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            UUID requestId = UUID.randomUUID();
            held.complete(admitted(requestId));
            store.heldManual = held;

            assertInstanceOf(CronControlUnavailableException.class, failureOf(admin.trigger(JOB, 0, requestId)));
            assertTrue(dispatched.isEmpty());
        }

        private Promise<CronControlStore.ManualOutcome> holdAdmission(CronAdministration admin)
                throws InterruptedException {
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            admin.trigger(JOB, 0, UUID.randomUUID());
            eventually(() -> store.manualCalls == 1);
            store.heldManual = null;
            return held;
        }
    }

    @Nested
    @DisplayName("reservation release")
    class ReservationRelease {

        @Test
        @DisplayName("a stale answer under the lock releases exactly once")
        void stale() throws Exception {
            assertReleasedOnce(new CronControlStore.ManualOutcome.Stale());
        }

        @Test
        @DisplayName("a pause under the lock releases exactly once")
        void paused() throws Exception {
            assertReleasedOnce(new CronControlStore.ManualOutcome.Paused());
        }

        @Test
        @DisplayName("a replay under the lock releases exactly once")
        void replayed() throws Exception {
            assertReleasedOnce(new CronControlStore.ManualOutcome.Replayed(
                    new CronControlState.Receipt(UUID.randomUUID(), 0, 1, UUID.randomUUID())));
        }

        @Test
        @DisplayName("a refusal of a supplied candidate releases exactly once")
        void refused() throws Exception {
            assertReleasedOnce(new CronControlStore.ManualOutcome.Refused());
        }

        @Test
        @DisplayName("a failed admission releases exactly once")
        void failed() throws Exception {
            assertReleasedOnce(null);
        }

        private void assertReleasedOnce(CronControlStore.ManualOutcome outcome) throws Exception {
            reply = false;
            scheduler = build(1);
            scheduler.enableAdministration(new CronManagement(
                    Set.of(new ManagedCronJob(JOB, true), new ManagedCronJob("second", true)), store));
            scheduler.register(definition(JOB));
            scheduler.register(definition("second"));
            await(scheduler.start());
            CronAdministration admin = scheduler.administration();
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            if (outcome != null) {
                held.complete(outcome);
            } else {
                held.fail("commit reply lost");
            }
            store.heldManual = held;
            admin.trigger(JOB, 0, UUID.randomUUID())
                    .toCompletionStage()
                    .toCompletableFuture()
                    .handle((receipt, error) -> null)
                    .get(5, TimeUnit.SECONDS);
            assertTrue(store.candidates.get(0).isPresent());
            store.heldManual = null;

            // Released at least once: the single slot and the guard can be taken again.
            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
            // Released at most once: with that run still holding the single slot, another job finds none free.
            // The fake keeps one shared state, so the second job sees revision 1.
            assertReason(Reason.BUSY, admin.trigger("second", 1, UUID.randomUUID()));
        }
    }

    @Nested
    @DisplayName("late saves")
    class LateSaves {

        @Test
        @DisplayName("a restart that re-registers the job as enabled neither resumes it nor recovers its ticks")
        void pauseSurvivesReregistration() throws Exception {
            when(repository.findSchedule(JOB))
                    .thenReturn(Future.succeededFuture(Optional.of(new CronJobSchedule(
                            JOB,
                            "0 0 * * * *",
                            ADDRESS,
                            "eventbus:" + ADDRESS,
                            "SINGLE_INSTANCE",
                            "UTC",
                            true,
                            "SKIP",
                            true,
                            Instant.now().minus(5, ChronoUnit.HOURS),
                            null))));
            CronAdministration admin = start(true, 10);
            await(admin.pause(JOB, 0));
            await(scheduler.stop());
            int findCalls = store.findCalls;

            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            assertTrue(store.provisioned.get(store.provisioned.size() - 1).enabled());
            eventually(() -> store.findCalls > findCalls);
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
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(everySecond(JOB));
            await(scheduler.start());

            eventually(() -> store.ticks.size() >= 3);
            verify(repository, never()).tryInsert(any(JobExecution.class));
            assertTrue(dispatched.isEmpty());
        }

        @Test
        @DisplayName("a won tick is dispatched")
        void wonTick() throws Exception {
            store.tickWins = true;
            scheduler = buildCompressed();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(everySecond(JOB));
            await(scheduler.start());

            eventually(() -> !dispatched.isEmpty());
        }

        @Test
        @DisplayName("an unselected job on the same scheduler keeps the ordinary repository election")
        void unselectedUsesRepository() throws Exception {
            scheduler = buildCompressed();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(everySecond(JOB));
            scheduler.register(everySecond("unselected"));
            await(scheduler.start());

            verify(repository, timeout(2000).atLeastOnce())
                    .tryInsert(argThat(execution -> execution.jobId().equals("unselected")));
            eventually(() -> store.tickJobs.contains(JOB));
            assertEquals(Set.of(JOB), Set.copyOf(store.tickJobs));
            verify(repository, never()).tryInsert(argThat(execution -> JOB.equals(execution.jobId())));
        }

        @Test
        @DisplayName("a local tick is skipped while a manual reservation waits for the store")
        void tickSkippedDuringReservation() throws Exception {
            scheduler = buildCompressed();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true)), store));
            scheduler.register(everySecond(JOB));
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            await(scheduler.start());
            Future<CronTriggerReceipt> pending = scheduler.administration().trigger(JOB, 0, UUID.randomUUID());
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
            store.state = new CronControlState(true, 1, null);
            scheduleFiredHoursAgo();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            eventually(() -> store.findCalls > 0);
            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());
        }

        @Test
        @DisplayName("recovery whose control read fails admits nothing")
        void recoveryWhenReadFails() throws Exception {
            store.findFailure = new IllegalStateException("connection refused");
            scheduleFiredHoursAgo();
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            eventually(() -> store.findCalls > 0);
            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());
        }

        @Test
        @DisplayName("recovery considers only the ticks after the resume boundary, in order, past a failed one")
        void recoveryAfterResume() throws Exception {
            Instant boundary = Instant.now().minus(3, ChronoUnit.HOURS);
            store.state = new CronControlState(false, 2, boundary);
            store.tickFailures = 1;
            when(repository.findSchedule(JOB))
                    .thenReturn(Future.succeededFuture(
                            Optional.of(schedule(Instant.now().minus(Duration.ofDays(30))))));
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());

            eventually(() -> store.ticks.size() >= 3);
            Thread.sleep(200);
            assertTrue(store.ticks.size() <= 4, "only the ticks after the boundary may be considered");
            assertTrue(store.ticks.stream().allMatch(tick -> tick.isAfter(boundary)));
            assertEquals(store.ticks.stream().sorted().toList(), List.copyOf(store.ticks));
        }

        private void scheduleFiredHoursAgo() {
            when(repository.findSchedule(JOB))
                    .thenReturn(Future.succeededFuture(
                            Optional.of(schedule(Instant.now().minus(5, ChronoUnit.HOURS)))));
        }

        private CronJobSchedule schedule(Instant lastFiredAt) {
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
                    null);
        }
    }

    @Nested
    @DisplayName("admission budget")
    class AdmissionBudget {

        private final AtomicLong nanos = new AtomicLong();

        private CronAdministration startWithClock() throws Exception {
            scheduler = build(1);
            scheduler.enableAdministration(
                    new CronManagement(Set.of(new ManagedCronJob(JOB, true)), store), nanos::get);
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

            assertInstanceOf(
                    CronControlUnavailableException.class, failureOf(admin.trigger(JOB, 0, UUID.randomUUID())));
            assertEquals(0, store.manualCalls);
            assertTrue(dispatched.isEmpty());

            resolutionTakes(Duration.ZERO);
            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
        }

        @Test
        @DisplayName("the preflight read and target resolution spend the same budget")
        void preflightSpendsBudget() throws Exception {
            CronAdministration admin = startWithClock();
            store.afterFind = () -> nanos.addAndGet(Duration.ofMillis(900).toNanos());
            resolutionTakes(Duration.ofMillis(600));

            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
            assertEquals(Duration.ofMillis(500), store.manualTimeout);
        }

        @Test
        @DisplayName("a preflight read answered past the deadline ends the request before any reservation")
        void latePreflightAnswer() throws Exception {
            CronAdministration admin = startWithClock();
            store.afterFind = () -> nanos.addAndGet(ManagedCronControl.DEADLINE.toNanos());

            assertInstanceOf(
                    CronControlUnavailableException.class, failureOf(admin.trigger(JOB, 0, UUID.randomUUID())));
            assertEquals(0, store.manualCalls);
            verify(resolver, never()).resolve(anyString());
        }

        @Test
        @DisplayName("the store receives only the time that is left after target resolution")
        void remainingTime() throws Exception {
            CronAdministration admin = startWithClock();
            resolutionTakes(Duration.ofMillis(1500));

            assertTrue(await(admin.trigger(JOB, 0, UUID.randomUUID())).created());
            assertEquals(Duration.ofMillis(500), store.manualTimeout);
        }

        @Test
        @DisplayName("a manual commit answered past the deadline, ahead of the deadline timer, sends nothing")
        void lateManualAnswer() throws Exception {
            CronAdministration admin = startWithClock();
            Promise<CronControlStore.ManualOutcome> held = Promise.promise();
            store.heldManual = held;
            UUID requestId = UUID.randomUUID();
            Future<CronTriggerReceipt> pending = admin.trigger(JOB, 0, requestId);
            eventually(() -> store.manualCalls == 1);

            nanos.addAndGet(Duration.ofSeconds(2).toNanos());
            held.complete(new CronControlStore.ManualOutcome.Admitted(
                    new CronControlState.Receipt(requestId, 0, 1, UUID.randomUUID()), Instant.now()));

            assertInstanceOf(CronControlUnavailableException.class, failureOf(pending));
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("a won tick answered past the deadline, ahead of the deadline timer, sends nothing")
        void lateTickAnswer() throws Exception {
            store.tickWins = true;
            store.beforeTickAnswer = () -> nanos.addAndGet(ManagedCronControl.DEADLINE.toNanos());
            when(repository.findSchedule(JOB))
                    .thenReturn(Future.succeededFuture(Optional.of(new CronJobSchedule(
                            JOB,
                            "0 0 * * * *",
                            ADDRESS,
                            "eventbus:" + ADDRESS,
                            "SINGLE_INSTANCE",
                            "UTC",
                            true,
                            "SKIP",
                            true,
                            Instant.now().minus(5, ChronoUnit.HOURS),
                            null))));
            scheduler = build(1);
            scheduler.enableAdministration(
                    new CronManagement(Set.of(new ManagedCronJob(JOB, true)), store), nanos::get);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());

            eventually(() -> nanos.get() >= ManagedCronControl.DEADLINE.toNanos());
            // Completes only if the refused tick released the job's guard and the single slot.
            store.beforeTickAnswer = null;
            eventually(() -> {
                try {
                    return await(scheduler.administration().trigger(JOB, 0, UUID.randomUUID()))
                            .created();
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
            store.findFailure = new IllegalStateException("password=hunter2");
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
            when(repository.findSchedule(JOB)).thenReturn(held.future());
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB)), store));
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            verify(repository, timeout(2000)).findSchedule(JOB);

            restartWith(definition(JOB));
            int findCalls = store.findCalls;
            held.complete(Optional.of(firedHoursAgo()));
            drainContext();

            assertEquals(findCalls, store.findCalls);
            assertTrue(store.ticks.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("an election won after stop, re-registration and start is not dispatched")
        void delayedElection() throws Exception {
            Promise<Optional<UUID>> held = Promise.promise();
            when(repository.tryInsert(any(JobExecution.class))).thenReturn(held.future());
            when(repository.findSchedule(JOB)).thenReturn(Future.succeededFuture(Optional.of(firedHoursAgo())));
            scheduler = build(10);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            verify(repository, timeout(2000)).tryInsert(any(JobExecution.class));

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
                    Instant.now().minus(5, ChronoUnit.HOURS),
                    null);
        }
    }

    // --- Fixtures ---

    private Context contextFromNewThread() throws Exception {
        CompletableFuture<Context> context = new CompletableFuture<>();
        new Thread(() -> context.complete(vertx.getOrCreateContext())).start();
        return context.get(5, TimeUnit.SECONDS);
    }

    private CronAdministration start(boolean allowTrigger, int maxConcurrentJobs) throws Exception {
        scheduler = build(maxConcurrentJobs);
        scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, allowTrigger)), store));
        scheduler.register(definition(JOB));
        await(scheduler.start());
        return scheduler.administration();
    }

    private void assertStartFails(CronJobDefinition job, ManagedCronJob... selections) {
        scheduler = build(10);
        scheduler.enableAdministration(new CronManagement(Set.of(selections), store));
        scheduler.register(job);

        failureOf(scheduler.start());
        assertInstanceOf(
                CronControlUnavailableException.class,
                failureOf(scheduler.administration().get(JOB)));
    }

    private static void assertReason(Reason expected, Future<?> outcome) {
        CronControlConflictException conflict =
                assertInstanceOf(CronControlConflictException.class, failureOf(outcome));
        assertEquals(expected, conflict.reason());
    }

    private static CronControlStore.ManualOutcome admitted(UUID requestId) {
        return new CronControlStore.ManualOutcome.Admitted(
                new CronControlState.Receipt(requestId, 0, 1, UUID.randomUUID()), Instant.now());
    }

    private CronScheduler build(int maxConcurrentJobs) {
        return new CronScheduler(
                vertx,
                Set.of(recordingInterceptor()),
                repository,
                resolver,
                new EventBusClient(vertx, new EventBusExceptionMapper()),
                maxConcurrentJobs,
                0L,
                0L,
                DispatchEnvelopeBuilder.forTesting(),
                "test-node");
    }

    private CronScheduler buildCompressed() {
        return new CronScheduler(
                vertx,
                Set.of(recordingInterceptor()),
                repository,
                resolver,
                new EventBusClient(vertx, new EventBusExceptionMapper()),
                10,
                0L,
                0L,
                DispatchEnvelopeBuilder.forTesting(),
                new CompressedCronTickPlanner(),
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

    /** In-memory {@link CronControlStore} with one shared state and injectable failures and held answers. */
    private static final class FakeStore implements CronControlStore {
        volatile CronControlState state = new CronControlState(false, 0, null);
        volatile boolean bound = true;
        volatile Promise<Void> provisionGate;
        volatile RuntimeException findFailure;
        volatile RuntimeException manualFailure;
        volatile RuntimeException manualThrow;
        volatile Promise<ManualOutcome> heldManual;
        volatile boolean tickWins;
        volatile int tickFailures;
        volatile int findCalls;
        volatile int manualCalls;
        volatile Duration manualTimeout;
        volatile Runnable beforeTickAnswer;
        /** Runs once, after the next successful read has captured its answer and before that answer is returned. */
        volatile Runnable afterFind;

        volatile boolean requireTrigger;
        final Map<String, CronControlState.Receipt> receipts = new ConcurrentHashMap<>();
        final List<Optional<JobExecution>> candidates = new CopyOnWriteArrayList<>();
        final Instant admittedAt = Instant.parse("2030-01-01T00:00:00Z");
        final List<CronJobSchedule> provisioned = new CopyOnWriteArrayList<>();
        final List<JobExecution> manual = new CopyOnWriteArrayList<>();
        final List<String> tickJobs = new CopyOnWriteArrayList<>();
        final List<Instant> ticks = new CopyOnWriteArrayList<>();

        @Override
        public boolean isBoundTo(JobRepository worker, String nodeId) {
            return bound;
        }

        @Override
        public Future<Void> provision(Collection<CronJobSchedule> schedules, boolean requireTrigger, Duration timeout) {
            provisioned.addAll(schedules);
            this.requireTrigger = requireTrigger;
            return provisionGate != null ? provisionGate.future() : Future.succeededFuture();
        }

        @Override
        public Future<CronControlState> find(String jobId, Duration timeout) {
            findCalls++;
            if (findFailure != null) {
                return Future.failedFuture(findFailure);
            }
            CronControlState answer = state;
            Runnable hook = afterFind;
            afterFind = null;
            if (hook != null) {
                hook.run();
            }
            return Future.succeededFuture(answer);
        }

        /** Records an admission of the request as if another node had committed it. */
        synchronized void commitElsewhere(String jobId, long expectedRevision, UUID requestId, UUID executionId) {
            receipts.put(
                    key(jobId, expectedRevision, requestId),
                    new CronControlState.Receipt(requestId, expectedRevision, expectedRevision + 1, executionId));
            state = new CronControlState(state.paused(), expectedRevision + 1, state.resumedAt());
        }

        private static String key(String jobId, long expectedRevision, UUID requestId) {
            return jobId + "/" + expectedRevision + "/" + requestId;
        }

        @Override
        public synchronized Future<ChangeOutcome> change(
                String jobId, long expectedRevision, boolean paused, Duration timeout) {
            if (state.revision() != expectedRevision) {
                return Future.succeededFuture(new ChangeOutcome.Stale());
            }
            if (state.paused() == paused) {
                return Future.succeededFuture(new ChangeOutcome.Applied(state, false));
            }
            state = new CronControlState(paused, state.revision() + 1, paused ? state.resumedAt() : Instant.now());
            return Future.succeededFuture(new ChangeOutcome.Applied(state, true));
        }

        @Override
        public Future<Optional<UUID>> admitTick(JobExecution execution, Duration timeout) {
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
            return Future.succeededFuture(tickWins ? Optional.of(execution.id()) : Optional.empty());
        }

        @Override
        public synchronized Future<ManualOutcome> admitManual(
                String jobId, JobExecution execution, long expectedRevision, UUID requestId, Duration timeout) {
            manualTimeout = timeout;
            candidates.add(Optional.ofNullable(execution));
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
            CronControlState.Receipt retained = receipts.get(key(jobId, expectedRevision, requestId));
            if (retained != null) {
                return Future.succeededFuture(new ManualOutcome.Replayed(retained));
            }
            if (state.revision() != expectedRevision || state.revision() == Long.MAX_VALUE) {
                return Future.succeededFuture(new ManualOutcome.Stale());
            }
            if (state.paused()) {
                return Future.succeededFuture(new ManualOutcome.Paused());
            }
            if (execution == null) {
                return Future.succeededFuture(new ManualOutcome.Refused());
            }
            manual.add(execution);
            CronControlState.Receipt receipt =
                    new CronControlState.Receipt(requestId, expectedRevision, expectedRevision + 1, execution.id());
            receipts.put(key(jobId, expectedRevision, requestId), receipt);
            state = new CronControlState(state.paused(), expectedRevision + 1, state.resumedAt());
            return Future.succeededFuture(new ManualOutcome.Admitted(receipt, admittedAt));
        }
    }
}
