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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.eventbus.EventBusExceptionMapper;
import dev.vertique.core.eventbus.LocalMessageCodec;
import dev.vertique.core.exception.ValidationException;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository;
import dev.vertique.job.CronRepository.TickOutcome;
import dev.vertique.job.JobAttribution;
import dev.vertique.job.JobContext;
import dev.vertique.job.JobCoordinator;
import dev.vertique.job.JobCoordinatorConfig;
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
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.PrincipalKey;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceTargetResolver;
import dev.vertique.services.dispatch.InvocationGuard;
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
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

    private static JobAttribution scheduledAttribution() {
        return new JobAttribution(
                JobAttribution.Kind.SCHEDULED, new PrincipalKey(PrincipalType.SYSTEM, "system:scheduledJob"), null);
    }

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
    /** Whether the handler enters its work through the run's invocation guard, as a service handler does. */
    private volatile boolean autoInvoke;
    /** The unfinished handler work of each dispatched run, index-aligned with {@link #dispatched}. */
    private final List<Promise<Object>> work = new CopyOnWriteArrayList<>();

    private final AtomicInteger handlerEntries = new AtomicInteger();

    @BeforeEach
    void setUp(Vertx injected) {
        vertx = injected;
        try {
            vertx.eventBus().registerCodec(new LocalMessageCodec<>("dispatch.envelope"));
        } catch (IllegalStateException e) {
            // Already registered.
        }
        reply = true;
        autoInvoke = true;
        store = new FakeStore();
        resolver = mock(ServiceTargetResolver.class);
        when(resolver.resolve(anyString())).thenReturn(resolvedTo(ADDRESS));
        repository = mock(JobRepository.class);
        when(repository.saveLogs(any(), any())).thenReturn(Future.succeededFuture());
        when(repository.completeExecution(any(), any(), any(), any(), any()))
                .thenReturn(Future.succeededFuture(Optional.empty()));
        handler = vertx.eventBus().consumer(ADDRESS, message -> {
            DispatchEnvelope<?> body = (DispatchEnvelope<?>) message.body();
            Promise<Object> run = Promise.promise();
            if (reply) {
                run.complete("done");
            }
            work.add(run);
            dispatched.add(body);
            InvocationGuard guard = guardOf(body);
            if (autoInvoke && guard != null) {
                guard.invoke(() -> {
                    handlerEntries.incrementAndGet();
                    return run.future();
                });
            }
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
            // Release work the test deliberately held open. Tests of the shutdown
            // deadline call stop themselves while the handler is still blocked.
            for (int i = 0; i < dispatched.size(); i++) {
                if (work.get(i).tryComplete("done")) {
                    replyFor(i);
                }
            }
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
        void manualAdmissionCapturesTheCallerBeforeSchedulerHandoff() throws Exception {
            Thread requestThread = Thread.currentThread();
            var holder = mock(ContextHolder.class);
            var caller = mock(SecurityContext.class);
            when(caller.identity())
                    .thenReturn(SecurityIdentity.user(new PrincipalRef(PrincipalType.USER, "operator", Map.of())));
            when(holder.current(SecurityContext.class))
                    .thenAnswer(ignored ->
                            Thread.currentThread() == requestThread ? Optional.of(caller) : Optional.empty());
            scheduler = build(10);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true)), holder));
            scheduler.register(definition(JOB));
            await(scheduler.start());

            UUID id = await(scheduler.administration().trigger(JOB));

            var admitted = store.manual.getFirst();
            assertEquals(id, admitted.id());
            assertEquals(
                    new JobAttribution(
                            JobAttribution.Kind.MANUAL, new PrincipalKey(PrincipalType.USER, "operator"), null),
                    admitted.initiatedBy());
        }

        @Test
        @DisplayName("admits one tracked execution without a tick and dispatches it once")
        void admitsAndDispatches() throws Exception {
            CronAdministration admin = start(true, 10);

            UUID executionId = await(admin.trigger(JOB));

            JobExecution admitted = store.manual.get(0);
            assertEquals(admitted.id(), executionId);
            assertEquals(7, admitted.id().version());
            assertNull(admitted.scheduledAt());
            assertEquals(new JobAttribution(JobAttribution.Kind.MANUAL, null, null), admitted.initiatedBy());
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
        @DisplayName("an admission refused because another run owns the job releases exactly once")
        void busy() throws Exception {
            assertReleasedOnce(new CronRepository.ManualOutcome.Busy());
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
            Promise<TickOutcome> held = Promise.promise();
            store.heldElection = held;
            store.row = firedHoursAgo();
            scheduler = build(10);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            eventually(() -> store.elected.contains(JOB));

            restartWith(definition(JOB));
            held.complete(TickOutcome.ELECTED);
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

    @Nested
    @DisplayName("timer admission budget")
    class TimerAdmissionBudget {

        private final AtomicLong nanos = new AtomicLong();
        private final AtomicLong resolutionNanos = new AtomicLong();
        private final AtomicLong resolutions = new AtomicLong();

        private CronAdministration startWithOneTick() throws Exception {
            when(resolver.resolve(anyString())).thenAnswer(invocation -> {
                nanos.addAndGet(resolutionNanos.get());
                resolutions.incrementAndGet();
                return resolvedTo(ADDRESS);
            });
            scheduler = build(1, oneTick(JOB, 20L));
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))), nanos::get);
            scheduler.register(definition(JOB));
            await(scheduler.start());
            eventually(() -> resolutions.get() == 1);
            // Runs after the timer callback that resolved the target has returned.
            drainSchedulerContext();
            return scheduler.administration();
        }

        @Test
        @DisplayName("a budget used up by target resolution abandons the tick before the store and releases the guard")
        void exhaustedBeforeStore() throws Exception {
            resolutionNanos.set(ManagedCronControl.DEADLINE.toNanos());

            CronAdministration admin = startWithOneTick();

            assertTrue(store.tickExecutions.isEmpty());
            assertTrue(dispatched.isEmpty());
            assertTrue(dispatchContexts.isEmpty());

            resolutionNanos.set(0);
            // Refused as busy if the abandoned tick had kept the job's guard.
            assertAdmits(admin);
        }

        @Test
        @DisplayName("the store receives only the time that is left after target resolution")
        void remainingTime() throws Exception {
            resolutionNanos.set(Duration.ofMillis(1500).toNanos());

            startWithOneTick();

            assertEquals(List.of(Duration.ofMillis(500)), List.copyOf(store.tickTimeouts));
            assertTrue(dispatchContexts.isEmpty());
        }
    }

    @Nested
    @DisplayName("recovery read diagnostics")
    class RecoveryReadDiagnostics {

        // Valid for administration (no ISO control characters), but altered by log sanitization.
        private static final String JOB_ID = "managed\u2028job";

        private final AtomicLong nanos = new AtomicLong();
        private final Promise<Optional<CronJobSchedule>> held = Promise.promise();

        private void startWithHeldRead() throws Exception {
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
            store.heldRead = held;
            scheduler = buildForRecovery();
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB_ID))), nanos::get);
            scheduler.register(
                    definition(JOB_ID, "0 0 * * * *", ExecutionMode.SINGLE_INSTANCE, true, MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            eventually(() -> store.managedReads.size() == 1);
        }

        private void assertOneSanitizedWarning(CapturedLogs logs) {
            List<ILoggingEvent> warnings = logs.warnings();
            assertEquals(1, warnings.size(), () -> describe(warnings));
            String message = warnings.get(0).getFormattedMessage();
            assertTrue(message.contains(CronScheduler.forLog(JOB_ID)), message);
            assertTrue(message.contains("category timeout"), message);
            assertTrue(message.toLowerCase(java.util.Locale.ROOT).contains("recover"), message);
            assertFalse(message.contains("\u2028"), message);
            assertFalse(message.contains("hunter2"), message);
            assertNull(warnings.get(0).getThrowableProxy());
        }

        @Test
        @DisplayName(
                "an unanswered read logs one warning naming the operation and the job, and a late result adds none")
        void expiryThenLateResult() throws Exception {
            try (CapturedLogs logs = new CapturedLogs()) {
                startWithHeldRead();

                eventually(() -> !logs.warnings().isEmpty());
                drainSchedulerContext();
                assertOneSanitizedWarning(logs);
                assertTrue(store.ticks.isEmpty());

                nanos.addAndGet(ManagedCronControl.DEADLINE.toNanos());
                held.complete(Optional.of(withControl(store.row, store.state)));
                drainSchedulerContext();

                assertOneSanitizedWarning(logs);
                assertTrue(store.ticks.isEmpty());
            }
        }

        @Test
        @DisplayName("a failure that arrives after the timer expired adds no warning and leaks no detail")
        void failureAfterExpiry() throws Exception {
            try (CapturedLogs logs = new CapturedLogs()) {
                startWithHeldRead();
                eventually(() -> !logs.warnings().isEmpty());

                held.fail(new IllegalStateException("password=hunter2"));
                drainSchedulerContext();

                assertOneSanitizedWarning(logs);
                assertTrue(store.ticks.isEmpty());
            }
        }
    }

    @Nested
    @DisplayName("abandoned tick diagnostics")
    class AbandonedTickDiagnostics {

        private final AtomicLong nanos = new AtomicLong();
        private final Promise<TickOutcome> held = Promise.promise();

        private JobExecution startWithHeldTick() throws Exception {
            store.heldTick = held;
            scheduler = build(1, oneTick(JOB, 20L));
            scheduler.enableAdministration(
                    new CronManagement(Set.of(new ManagedCronJob(JOB), new ManagedCronJob("second", true))),
                    nanos::get);
            scheduler.register(definition(JOB));
            scheduler.register(definition("second"));
            await(scheduler.start());
            eventually(() -> store.tickExecutions.size() == 1);
            drainSchedulerContext();
            JobExecution candidate = store.tickExecutions.get(0);
            assertEquals(JOB, candidate.jobId());
            assertEquals(ONE_TICK_NOMINAL, candidate.scheduledAt());
            assertEquals(scheduledAttribution(), candidate.initiatedBy());
            return candidate;
        }

        private void assertIdentifies(CapturedLogs logs, JobExecution candidate, String outcome) throws Exception {
            String id = candidate.id().toString();
            eventually(() -> logs.warnings().stream()
                    .anyMatch(event -> event.getFormattedMessage().contains(id)
                            && event.getFormattedMessage().contains(outcome)));
            drainSchedulerContext();
            List<ILoggingEvent> naming = logs.warnings().stream()
                    .filter(event -> event.getFormattedMessage().contains(id))
                    .toList();
            // A stop and a later answer may each report the same candidate; every report must identify it fully.
            for (ILoggingEvent event : naming) {
                String message = event.getFormattedMessage();
                assertTrue(message.contains(CronScheduler.forLog(candidate.jobId())), message);
                assertTrue(message.contains("test-node"), message);
                assertTrue(message.contains(ONE_TICK_NOMINAL.toString()), message);
            }
        }

        @Test
        @DisplayName("an unconfirmed admission logs the candidate execution, its node and its nominal instant")
        void unconfirmed() throws Exception {
            try (CapturedLogs logs = new CapturedLogs()) {
                JobExecution candidate = startWithHeldTick();

                held.fail(new IllegalStateException("password=hunter2"));

                assertIdentifies(logs, candidate, "unconfirmed-store-failure");
                for (ILoggingEvent event : logs.warnings()) {
                    assertFalse(event.getFormattedMessage().contains("hunter2"));
                    if (event.getThrowableProxy() != null) {
                        assertFalse(ThrowableProxyUtil.asString(event.getThrowableProxy())
                                .contains("hunter2"));
                    }
                }
                assertTrue(dispatched.isEmpty());
                assertTrue(dispatchContexts.isEmpty());
            }
        }

        @Test
        @DisplayName("shutdown during a pending election logs the candidate and a late win sends nothing")
        void shutdownDuringElection() throws Exception {
            try (CapturedLogs logs = new CapturedLogs()) {
                JobExecution candidate = startWithHeldTick();

                await(scheduler.stop());
                assertIdentifies(logs, candidate, "unconfirmed-stopped");
                held.complete(TickOutcome.ELECTED);
                drainSchedulerContext();

                assertIdentifies(logs, candidate, "late-answer-admitted");
                assertTrue(dispatched.isEmpty());
                assertTrue(dispatchContexts.isEmpty());
            }
        }

        @Test
        @DisplayName("shutdown that drops a committed dispatch waiting for a slot logs it and sends nothing")
        void shutdownWithQueuedDispatch() throws Exception {
            try (CapturedLogs logs = new CapturedLogs()) {
                JobExecution candidate = startWithHeldTick();
                reply = false;
                await(scheduler.administration().trigger("second"));
                eventually(() -> dispatched.size() == 1);

                held.complete(TickOutcome.ELECTED);
                drainSchedulerContext();
                drainSchedulerContext();
                assertTrue(
                        logs.events().stream().anyMatch(event -> event.getFormattedMessage()
                                .contains("waiting for concurrency slot")),
                        "the won tick must be waiting for the occupied slot before stop");
                assertEquals(1, dispatchContexts.size());

                await(scheduler.stop());
                finishRun(0);
                drainSchedulerContext();

                assertIdentifies(logs, candidate, "admitted-discarded-on-stop");
                assertEquals(1, dispatched.size());
                assertEquals(1, dispatchContexts.size());
                assertEquals("second", dispatchContexts.get(0).jobId());
            }
        }
    }

    @Nested
    @DisplayName("startup recovery behind a busy job")
    class StartupRecoveryBehindBusyJob {

        private final AtomicLong nanos = new AtomicLong();
        private final Promise<Optional<CronJobSchedule>> held = Promise.promise();
        private final Instant lastFiredAt =
                Instant.now().truncatedTo(ChronoUnit.HOURS).minus(3, ChronoUnit.HOURS);

        /** Starts with the recovery read pending, then occupies the job's guard with a run that has not replied. */
        private CronAdministration occupyWhileReadIsPending(MisfirePolicy policy) throws Exception {
            store.row = firedAt(lastFiredAt);
            store.heldRead = held;
            scheduler = buildIdle(1);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))), nanos::get);
            scheduler.register(hourly(policy));
            await(scheduler.start());
            eventually(() -> store.managedReads.size() == 1);
            store.heldRead = null;
            reply = false;
            CronAdministration admin = scheduler.administration();
            await(admin.trigger(JOB));
            eventually(() -> dispatched.size() == 1);
            return admin;
        }

        private void answerRead() throws Exception {
            held.complete(Optional.of(withControl(store.row, store.state)));
            drainSchedulerContext();
        }

        private List<ILoggingEvent> jobWarnings(CapturedLogs logs) {
            // The announcement of the missed fires is itself a warning and is not the subject here.
            return logs.warnings().stream()
                    .filter(event -> event.getFormattedMessage().contains(JOB))
                    .filter(event -> !event.getFormattedMessage().contains("executing all"))
                    .filter(event -> !event.getFormattedMessage().contains("executing now"))
                    .toList();
        }

        @Test
        @DisplayName("FIRE_ALL waits for the guard and then admits every missed tick in order")
        void fireAllAfterRelease() throws Exception {
            CronAdministration admin = occupyWhileReadIsPending(MisfirePolicy.FIRE_ALL);
            answerRead();
            Thread.sleep(300);
            assertTrue(store.ticks.isEmpty());

            finishRun(0);

            eventually(() -> store.ticks.size() >= 3);
            drainSchedulerContext();
            List<Instant> admitted = List.copyOf(store.ticks);
            assertEquals(
                    List.of(
                            lastFiredAt.plus(1, ChronoUnit.HOURS),
                            lastFiredAt.plus(2, ChronoUnit.HOURS),
                            lastFiredAt.plus(3, ChronoUnit.HOURS)),
                    admitted.subList(0, 3));
            for (JobExecution tick : List.copyOf(store.tickExecutions).subList(0, 3)) {
                assertEquals(scheduledAttribution(), tick.initiatedBy());
            }
            // One more is possible only if the wall clock crossed an hour during the test.
            assertTrue(admitted.size() <= 4, admitted.toString());
            assertEquals(admitted.stream().sorted().distinct().toList(), admitted);
            assertGuardFree(admin);
        }

        @Test
        @DisplayName("FIRE_NOW waits for the guard and then admits only the latest missed tick")
        void fireNowAfterRelease() throws Exception {
            CronAdministration admin = occupyWhileReadIsPending(MisfirePolicy.FIRE_NOW);
            Instant before = Instant.now().truncatedTo(ChronoUnit.HOURS);
            answerRead();
            Instant after = Instant.now().truncatedTo(ChronoUnit.HOURS);
            Thread.sleep(300);
            assertTrue(store.ticks.isEmpty());

            finishRun(0);

            eventually(() -> !store.ticks.isEmpty());
            drainSchedulerContext();
            assertEquals(1, store.ticks.size());
            assertTrue(List.of(before, after).contains(store.ticks.get(0)), store.ticks.toString());
            assertGuardFree(admin);
        }

        @Test
        @DisplayName("eligibility is checked again after the wait, so a pause taken meanwhile prevents dispatch")
        void pausedWhileWaiting() throws Exception {
            store.tickWins = true;
            CronAdministration admin = occupyWhileReadIsPending(MisfirePolicy.FIRE_NOW);
            answerRead();
            await(admin.pause(JOB, 0));
            assertTrue(store.ticks.isEmpty());

            finishRun(0);

            // Either form of recheck is acceptable: the locked admission, or a fresh bounded read.
            eventually(() -> !store.ticks.isEmpty() || store.managedReads.size() > 1);
            drainSchedulerContext();
            Thread.sleep(200);
            assertEquals(1, dispatched.size());
            assertEquals(1, dispatchContexts.size());
        }

        @Test
        @DisplayName("a release queued ahead of an overdue timer cannot restart catch-up")
        void releaseAfterDeadlineBeforeTimer() throws Exception {
            CronAdministration admin = occupyWhileReadIsPending(MisfirePolicy.FIRE_ALL);
            try (CapturedLogs logs = new CapturedLogs()) {
                answerRead();
                nanos.addAndGet(ManagedCronControl.DEADLINE.toNanos());
                finishRun(0);
                eventually(() -> !jobWarnings(logs).isEmpty() || !store.ticks.isEmpty());
                drainSchedulerContext();
                assertEquals(1, jobWarnings(logs).size());
                assertTrue(store.ticks.isEmpty());
                assertGuardFree(admin);
            }
        }

        @Test
        @DisplayName("a guard held past the wait warns once and abandons the job's remaining backlog")
        void waitTimesOut() throws Exception {
            CronAdministration admin = occupyWhileReadIsPending(MisfirePolicy.FIRE_ALL);
            try (CapturedLogs logs = new CapturedLogs()) {
                answerRead();
                assertTrue(jobWarnings(logs).isEmpty(), () -> describe(jobWarnings(logs)));

                nanos.addAndGet(ManagedCronControl.DEADLINE.toNanos());

                eventually(() -> !jobWarnings(logs).isEmpty());
                drainSchedulerContext();
                assertEquals(1, jobWarnings(logs).size(), () -> describe(jobWarnings(logs)));
                assertTrue(store.ticks.isEmpty());

                finishRun(0);
                verify(repository, timeout(2000)).completeExecution(any(), any(), any(), any(), any());
                Thread.sleep(500);
                drainSchedulerContext();

                assertTrue(store.ticks.isEmpty());
                assertEquals(1, jobWarnings(logs).size(), () -> describe(jobWarnings(logs)));
            }
            assertGuardFree(admin);
        }

        @Test
        @DisplayName("stop and restart invalidate the waiter: it admits nothing, warns nothing and takes no guard")
        void restartInvalidatesWaiter() throws Exception {
            occupyWhileReadIsPending(MisfirePolicy.FIRE_ALL);
            answerRead();
            Thread.sleep(200);
            assertTrue(store.ticks.isEmpty());

            await(scheduler.stop());
            scheduler.register(definition(JOB));
            await(scheduler.start());
            CronAdministration admin = scheduler.administration();

            try (CapturedLogs logs = new CapturedLogs()) {
                // The run from before the stop is still going, so a restart does not make the job free.
                assertReason(Reason.BUSY, admin.trigger(JOB));
                finishRun(0);
                // Stays refused as busy if the old waiter had taken the new lifecycle's guard or its single slot.
                assertGuardFree(admin);
                eventually(() -> dispatched.size() == 2);
                nanos.addAndGet(ManagedCronControl.DEADLINE.toNanos());
                // Held beyond the old wait's limit, on either clock.
                Thread.sleep(2300);
                drainSchedulerContext();
                assertTrue(jobWarnings(logs).isEmpty(), () -> describe(jobWarnings(logs)));

                finishRun(1);
                Thread.sleep(300);
                drainSchedulerContext();
                assertTrue(store.ticks.isEmpty());
            }
            assertGuardFree(admin);
        }

        @Test
        @DisplayName("stop without a restart invalidates the waiter")
        void stopInvalidatesWaiter() throws Exception {
            occupyWhileReadIsPending(MisfirePolicy.FIRE_ALL);
            answerRead();
            Thread.sleep(200);

            await(scheduler.stop());
            finishRun(0);
            Thread.sleep(500);
            drainSchedulerContext();

            assertTrue(store.ticks.isEmpty());
            assertEquals(1, dispatchContexts.size());
        }

        @Test
        @DisplayName("an ordinary timer tick that meets the busy guard is skipped and never admitted later")
        void ordinaryTickStillSkips() throws Exception {
            CountDownLatch fired = new CountDownLatch(1);
            CronTickPlanner once = oneTick(JOB, 800L);
            scheduler = build(1, (job, previous, now) -> {
                if (previous != null) {
                    fired.countDown();
                }
                return once.plan(job, previous, now);
            });
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))), nanos::get);
            scheduler.register(definition(JOB));
            await(scheduler.start());
            reply = false;
            CronAdministration admin = scheduler.administration();
            await(admin.trigger(JOB));
            eventually(() -> dispatched.size() == 1);
            assertEquals(1, fired.getCount(), "the guard must be held before the tick fires");

            assertTrue(fired.await(5, TimeUnit.SECONDS));
            drainSchedulerContext();
            assertTrue(store.ticks.isEmpty());

            finishRun(0);
            Thread.sleep(500);
            drainSchedulerContext();

            assertTrue(store.ticks.isEmpty());
            assertGuardFree(admin);
        }
    }

    @Nested
    @DisplayName("cluster-wide single-instance ownership")
    class Ownership {

        private CronAdministration startWith(CronJobDefinition job, long executionTimeoutMs) throws Exception {
            scheduler = build(1, oneTick(null, 0L), executionTimeoutMs);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))));
            scheduler.register(job);
            await(scheduler.start());
            return scheduler.administration();
        }

        private CronJobDefinition eventBusJob() {
            return new CronJobDefinition(
                    JOB,
                    new CronExpression("0 0 3 1 1 *"),
                    new CronTargetReference.EventBusTarget(ADDRESS),
                    ADDRESS,
                    ExecutionMode.SINGLE_INSTANCE,
                    ZoneId.of("UTC"),
                    null,
                    OverlapPolicy.SKIP,
                    true,
                    Map.of(),
                    MisfirePolicy.SKIP);
        }

        private UUID dispatchUnfinished(CronAdministration admin) throws Exception {
            reply = false;
            UUID executionId = await(admin.trigger(JOB));
            eventually(() -> dispatched.size() == 1);
            return executionId;
        }

        private void assertReleased(UUID executionId) throws Exception {
            eventually(() -> store.released.contains(executionId));
            drainSchedulerContext();
            assertEquals(List.of(executionId), List.copyOf(store.released));
        }

        private void assertNotReleased() throws Exception {
            Thread.sleep(300);
            drainSchedulerContext();
            assertTrue(store.released.isEmpty(), store.released.toString());
        }

        /** After the timeout the local guard is free, but the unfinished run still refuses the job on this node. */
        private void assertUnfinishedRunRefusesAsBusy(CronAdministration admin) throws Exception {
            drainSchedulerContext();
            int before = store.manualCalls;
            assertReason(Reason.BUSY, admin.trigger(JOB));
            assertEquals(before, store.manualCalls);
            assertEquals(1, dispatched.size());
        }

        @Nested
        @DisplayName("event bus target")
        class EventBus {

            @BeforeEach
            void sendOnly() {
                autoInvoke = false;
            }

            @Test
            @DisplayName("nothing is sent until the reservation has been activated")
            void activationPrecedesSend() throws Exception {
                Promise<Boolean> activation = Promise.promise();
                store.heldActivation = activation;
                CronAdministration admin = startWith(eventBusJob(), 0L);
                Future<UUID> pending = admin.trigger(JOB);

                eventually(() -> store.activations.size() == 1);
                Thread.sleep(300);
                assertTrue(dispatched.isEmpty());

                activation.complete(true);
                UUID executionId = await(pending);
                eventually(() -> dispatched.size() == 1);
                assertEquals(List.of(executionId), List.copyOf(store.activations));
            }

            @Test
            @DisplayName("a refused activation sends nothing and frees the local guard and slot")
            void activationRefused() throws Exception {
                store.heldActivation = Promise.promise();
                store.heldActivation.complete(false);
                CronAdministration admin = startWith(eventBusJob(), 0L);
                admin.trigger(JOB);

                eventually(() -> store.activations.size() == 1);
                Thread.sleep(300);
                drainSchedulerContext();
                assertTrue(dispatched.isEmpty());

                store.heldActivation = null;
                assertGuardFree(admin);
                eventually(() -> dispatched.size() == 1);
            }

            @Test
            @DisplayName("an activation that cannot be confirmed sends nothing and frees the local guard and slot")
            void activationFailed() throws Exception {
                store.heldActivation = Promise.promise();
                store.heldActivation.fail("commit reply lost");
                CronAdministration admin = startWith(eventBusJob(), 0L);
                admin.trigger(JOB);

                eventually(() -> store.activations.size() == 1);
                Thread.sleep(300);
                drainSchedulerContext();
                assertTrue(dispatched.isEmpty());

                store.heldActivation = null;
                assertGuardFree(admin);
                eventually(() -> dispatched.size() == 1);
            }

            @Test
            @DisplayName("ownership is kept until the consumer replies")
            void releaseOnReply() throws Exception {
                UUID executionId = dispatchUnfinished(startWith(eventBusJob(), 0L));
                assertNotReleased();

                finishRun(0);

                assertReleased(executionId);
            }

            @Test
            @DisplayName("an execution timeout keeps ownership, and the consumer's late reply releases it")
            void timeoutThenLateReply() throws Exception {
                store.enforceOwnership = true;
                CronAdministration admin = startWith(eventBusJob(), 200L);
                UUID executionId = dispatchUnfinished(admin);

                verify(repository, timeout(3000))
                        .completeExecution(
                                argThat(executionId::equals), argThat(JobState.ABANDONED::equals), any(), any(), any());
                assertUnfinishedRunRefusesAsBusy(admin);
                assertNotReleased();
                assertFalse(store.revoked.contains(executionId));

                finishRun(0);

                assertReleased(executionId);
                assertGuardFree(admin);
            }

            @Test
            @DisplayName("stopping the scheduler does not release a run whose consumer has not replied")
            void stopKeepsOwnership() throws Exception {
                dispatchUnfinished(startWith(eventBusJob(), 0L));

                await(scheduler.stop());

                assertNotReleased();
            }
        }

        @Nested
        @DisplayName("service target")
        class Service {

            private CronAdministration startService(long executionTimeoutMs) throws Exception {
                return startWith(definition(JOB), executionTimeoutMs);
            }

            @Test
            @DisplayName(
                    "the run is sent while still reserved, and the method is entered only once activation succeeds")
            void activationAtEntry() throws Exception {
                Promise<Boolean> activation = Promise.promise();
                store.heldActivation = activation;
                UUID executionId = dispatchUnfinished(startService(0L));

                eventually(() -> List.of(executionId).equals(List.copyOf(store.activations)));
                Thread.sleep(300);
                assertEquals(0, handlerEntries.get());

                activation.complete(true);
                eventually(() -> handlerEntries.get() == 1);
                assertNotReleased();
                work.get(0).complete("done");
                assertReleased(executionId);
            }

            @Test
            @DisplayName("a refused activation never enters the method")
            void activationRefused() throws Exception {
                store.heldActivation = Promise.promise();
                store.heldActivation.complete(false);
                UUID executionId = dispatchUnfinished(startService(0L));

                eventually(() -> List.of(executionId).equals(List.copyOf(store.activations)));
                Thread.sleep(300);
                drainSchedulerContext();
                assertEquals(0, handlerEntries.get());
            }

            @Test
            @DisplayName("work that fails releases ownership")
            void failedWork() throws Exception {
                UUID executionId = dispatchUnfinished(startService(0L));
                eventually(() -> handlerEntries.get() == 1);

                work.get(0).fail("boom");

                assertReleased(executionId);
            }

            @Test
            @DisplayName("a reply that arrives before the underlying work ends does not release ownership")
            void replyDoesNotRelease() throws Exception {
                UUID executionId = dispatchUnfinished(startService(0L));
                eventually(() -> handlerEntries.get() == 1);

                replyFor(0);

                verify(repository, timeout(3000))
                        .completeExecution(argThat(executionId::equals), any(JobState.class), any(), any(), any());
                assertNotReleased();
                work.get(0).complete("done");
                assertReleased(executionId);
            }

            @Test
            @DisplayName("an execution timeout keeps ownership until the underlying work finishes late")
            void timeoutThenLateFinish() throws Exception {
                store.enforceOwnership = true;
                CronAdministration admin = startService(200L);
                UUID executionId = dispatchUnfinished(admin);
                eventually(() -> handlerEntries.get() == 1);

                verify(repository, timeout(3000))
                        .completeExecution(
                                argThat(executionId::equals), argThat(JobState.ABANDONED::equals), any(), any(), any());
                assertUnfinishedRunRefusesAsBusy(admin);
                assertNotReleased();

                work.get(0).complete("late");

                assertReleased(executionId);
                assertGuardFree(admin);
            }

            @Test
            @DisplayName("stopping the scheduler does not release running work, and its later end does")
            void stopThenFinish() throws Exception {
                UUID executionId = dispatchUnfinished(startService(0L));
                eventually(() -> handlerEntries.get() == 1);

                await(scheduler.stop());
                assertNotReleased();

                work.get(0).complete("done");

                assertReleased(executionId);
            }
        }

        @Test
        @DisplayName("a manual run is busy while another run owns the job, and nothing is sent")
        void manualBusy() throws Exception {
            store.enforceOwnership = true;
            UUID other = UUID.randomUUID();
            store.owners.put(JOB, other);
            CronAdministration admin = startWith(definition(JOB), 0L);

            assertReason(Reason.BUSY, admin.trigger(JOB));
            assertEquals(1, store.manualCalls);
            assertTrue(dispatched.isEmpty());

            store.owners.remove(JOB, other);
            assertAdmits(admin);
        }

        @Test
        @DisplayName("an EVERY_INSTANCE run takes no cluster ownership")
        void everyInstance() throws Exception {
            scheduler = build(1, oneTick(JOB, 20L));
            scheduler.register(definition(JOB, ExecutionMode.EVERY_INSTANCE, false, MisfirePolicy.SKIP));
            await(scheduler.start());

            eventually(() -> dispatched.size() == 1);
            assertNull(guardOf(dispatched.get(0)));
            assertTrue(store.activations.isEmpty());
            assertTrue(store.released.isEmpty());
        }
    }

    @Nested
    @DisplayName("nominal ticks while another run owns the job")
    class BusyTicks {

        private final AtomicLong nanos = new AtomicLong();
        private final Instant lastFiredAt =
                Instant.now().truncatedTo(ChronoUnit.HOURS).minus(3, ChronoUnit.HOURS);

        private CronAdministration startManaged(CronJobDefinition job, CronTickPlanner planner) throws Exception {
            scheduler = build(1, planner);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))), nanos::get);
            scheduler.register(job);
            await(scheduler.start());
            return scheduler.administration();
        }

        private CronAdministration startRecovery(MisfirePolicy policy) throws Exception {
            store.row = firedAt(lastFiredAt);
            return startManaged(hourly(policy), oneTick(null, 0L));
        }

        @Test
        @DisplayName("a live managed tick that is refused as busy is skipped, not retried")
        void liveManagedTickSkips() throws Exception {
            store.tickAnswers.add(TickOutcome.BUSY);
            store.tickWins = true;
            CronAdministration admin = startManaged(definition(JOB), oneTick(JOB, 20L));

            eventually(() -> store.ticks.size() == 1);
            Thread.sleep(1500);
            drainSchedulerContext();

            assertEquals(List.of(ONE_TICK_NOMINAL), List.copyOf(store.ticks));
            assertTrue(dispatched.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
            assertGuardFree(admin);
        }

        @Test
        @DisplayName("a live unmanaged tick that is refused as busy is skipped, not retried")
        void liveUnmanagedTickSkips() throws Exception {
            store.tickAnswers.add(TickOutcome.BUSY);
            store.tickAnswer = TickOutcome.ELECTED;
            scheduler = build(1, oneTick(JOB, 20L));
            scheduler.register(definition(JOB));
            await(scheduler.start());

            eventually(() -> store.elected.size() == 1);
            Thread.sleep(1500);
            drainSchedulerContext();

            assertEquals(List.of(JOB), List.copyOf(store.elected));
            assertTrue(dispatched.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("FIRE_ALL retries the oldest missed tick with fresh candidates before admitting later ones")
        void recoveryRetriesOldestFirst() throws Exception {
            store.tickWins = true;
            store.tickAnswers.add(TickOutcome.BUSY);

            startRecovery(MisfirePolicy.FIRE_ALL);

            eventually(() -> store.ticks.size() >= 4);
            Instant oldest = lastFiredAt.plus(1, ChronoUnit.HOURS);
            assertEquals(
                    List.of(
                            oldest,
                            oldest,
                            lastFiredAt.plus(2, ChronoUnit.HOURS),
                            lastFiredAt.plus(3, ChronoUnit.HOURS)),
                    List.copyOf(store.ticks).subList(0, 4));
            List<UUID> candidates = store.tickExecutions.subList(0, 2).stream()
                    .map(JobExecution::id)
                    .toList();
            assertEquals(2, Set.copyOf(candidates).size(), "every attempt must use a fresh token");
            eventually(() -> dispatchContexts.size() >= 3);
            assertEquals(
                    List.of(oldest, lastFiredAt.plus(2, ChronoUnit.HOURS), lastFiredAt.plus(3, ChronoUnit.HOURS)),
                    List.copyOf(dispatchContexts).subList(0, 3).stream()
                            .map(JobDispatchContext::scheduledAt)
                            .toList());
        }

        @Test
        @DisplayName("unmanaged recovery retries a missed tick that was refused as busy")
        void unmanagedRecoveryRetries() throws Exception {
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
            store.tickAnswers.add(TickOutcome.BUSY);
            store.tickAnswer = TickOutcome.ELECTED;
            scheduler = buildIdle(1);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());

            eventually(() -> dispatchContexts.size() == 1);
            List<JobExecution> attempts = List.copyOf(store.electionExecutions);
            assertEquals(2, attempts.size());
            assertEquals(attempts.get(0).scheduledAt(), attempts.get(1).scheduledAt());
            assertFalse(attempts.get(0).id().equals(attempts.get(1).id()));
        }

        @Test
        @DisplayName("a retry observes a pause taken while it was waiting")
        void retryRechecksPause() throws Exception {
            store.tickWins = true;
            store.tickAnswer = TickOutcome.BUSY;
            CronAdministration admin = startRecovery(MisfirePolicy.FIRE_NOW);
            eventually(() -> !store.ticks.isEmpty());

            await(admin.pause(JOB, 0));
            store.tickAnswer = null;
            Thread.sleep(2500);
            drainSchedulerContext();

            assertTrue(dispatched.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("recovery against a job that stays busy eventually stops trying")
        void recoveryRetryIsBounded() throws Exception {
            store.tickAnswer = TickOutcome.BUSY;
            try (CapturedLogs logs = new CapturedLogs()) {
                startRecovery(MisfirePolicy.FIRE_ALL);
                eventually(() -> store.ticks.size() >= 2);
                drainSchedulerContext();
                assertEquals(
                        1,
                        logs.warnings().stream()
                                .filter(event -> event.getFormattedMessage()
                                        .contains("catch-up fire deferred on node test-node because another execution"
                                                + " owns the job"))
                                .count());
                assertFalse(describe(logs.warnings()).contains("tick skipped"), describe(logs.warnings()));
            }

            nanos.addAndGet(Duration.ofMinutes(5).toNanos());

            int settled = -1;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (settled != store.ticks.size()) {
                assertTrue(System.nanoTime() < deadline, "recovery kept retrying a busy tick");
                settled = store.ticks.size();
                Thread.sleep(2500);
            }
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("stop fences a pending retry: nothing more is admitted or dispatched")
        void stopFencesRetry() throws Exception {
            store.tickAnswer = TickOutcome.BUSY;
            startRecovery(MisfirePolicy.FIRE_ALL);
            eventually(() -> store.ticks.size() >= 2);

            await(scheduler.stop());
            drainSchedulerContext();
            int attempts = store.ticks.size();
            store.tickAnswer = TickOutcome.ELECTED;
            Thread.sleep(2500);
            drainSchedulerContext();

            assertEquals(attempts, store.ticks.size());
            assertTrue(dispatched.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
        }
    }

    @Nested
    @DisplayName("ownership recovery")
    class OwnershipRecoveryChecks {

        private final AtomicReference<Runnable> heartbeat = new AtomicReference<>();
        /** The ownership tokens registered with the stand-in coordinator, by execution id. */
        private final Map<UUID, Tracked> tracked = new ConcurrentHashMap<>();

        private CronAdministration startWired(long executionTimeoutMs) throws Exception {
            store.enforceOwnership = true;
            scheduler = buildUnwired(1, oneTick(null, 0L), executionTimeoutMs);
            scheduler.enableOwnershipRecovery(
                    listener -> {
                        heartbeat.set(listener);
                        return () -> heartbeat.compareAndSet(listener, null);
                    },
                    (jobId, executionId, releaseDue, missing) -> {
                        Tracked registration = new Tracked(jobId, releaseDue, missing);
                        tracked.put(executionId, registration);
                        return () -> tracked.remove(executionId, registration);
                    },
                    true,
                    120_000L);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))));
            scheduler.register(definition(JOB));
            await(scheduler.start());
            return scheduler.administration();
        }

        @Test
        void firstConfirmationStartsCatchUpOnceAndExpiredMembershipRefusesNewWork() throws Exception {
            store.tickWins = true;
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
            scheduler = buildUnwired(1, oneTick(null, 0L), 0L);
            JobCoordinator coordinator = mock(JobCoordinator.class);
            when(coordinator.serverId()).thenReturn("test-node");
            when(coordinator.config()).thenReturn(JobCoordinatorConfig.builder().build());
            var fresh = new java.util.concurrent.atomic.AtomicBoolean();
            when(coordinator.hasFreshHeartbeat()).thenAnswer(call -> fresh.get());
            when(coordinator.onHeartbeat(any())).thenAnswer(call -> {
                heartbeat.set(call.getArgument(0));
                return (Runnable) () -> heartbeat.set(null);
            });
            when(coordinator.trackCronOwner(any(), any(), any(), any())).thenReturn(() -> {});
            scheduler.enableOwnershipRecovery(coordinator);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))));
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            assertTrue(store.ticks.isEmpty());
            assertInstanceOf(
                    CronControlUnavailableException.class,
                    failureOf(scheduler.administration().trigger(JOB)));
            fresh.set(true);
            heartbeat.get().run();
            heartbeat.get().run();
            eventually(() -> store.ticks.size() == 1);
            drainSchedulerContext();
            assertEquals(1, store.ticks.size());
            fresh.set(false);
            assertInstanceOf(
                    CronControlUnavailableException.class,
                    failureOf(scheduler.administration().trigger(JOB)));
        }

        @Test
        void heartbeatLapseBetweenMissedFires() throws Exception {
            recoverAcrossLapse(TickOutcome.ELECTED);
        }

        @Test
        void heartbeatLapseWhileWaitingForAnotherOwner() throws Exception {
            recoverAcrossLapse(TickOutcome.BUSY);
        }

        private void recoverAcrossLapse(TickOutcome initial) throws Exception {
            Instant first = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(2, ChronoUnit.HOURS);
            store.row = firedAt(first.minus(1, ChronoUnit.HOURS));
            store.tickWins = true;
            Promise<TickOutcome> held = Promise.promise();
            store.heldTick = held;
            scheduler = buildUnwired(1, oneTick(null, 0L), 0L);
            JobCoordinator coordinator = mock(JobCoordinator.class);
            when(coordinator.serverId()).thenReturn("test-node");
            when(coordinator.config()).thenReturn(JobCoordinatorConfig.builder().build());
            var fresh = new java.util.concurrent.atomic.AtomicBoolean(true);
            var deferred = new AtomicInteger();
            when(coordinator.hasFreshHeartbeat()).thenAnswer(call -> {
                if (fresh.get()) return true;
                deferred.incrementAndGet();
                return false;
            });
            when(coordinator.onHeartbeat(any())).thenReturn(() -> {});
            when(coordinator.trackCronOwner(any(), any(), any(), any())).thenReturn(() -> {});
            scheduler.enableOwnershipRecovery(coordinator);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))));
            scheduler.register(hourly(MisfirePolicy.FIRE_ALL));
            await(scheduler.start());
            eventually(() -> store.ticks.size() == 1);
            fresh.set(false);
            store.heldTick = null;
            held.complete(initial);
            eventually(() -> deferred.get() > 0);
            assertEquals(List.of(first), List.copyOf(store.ticks));
            fresh.set(true);
            eventually(() -> dispatchContexts.size() >= 3);
            assertEquals(
                    List.of(first, first.plus(1, ChronoUnit.HOURS), first.plus(2, ChronoUnit.HOURS)),
                    List.copyOf(dispatchContexts).subList(0, 3).stream()
                            .map(JobDispatchContext::scheduledAt)
                            .toList());
        }

        private UUID runUnfinished(CronAdministration admin) throws Exception {
            reply = false;
            UUID executionId = await(admin.trigger(JOB));
            eventually(() -> handlerEntries.get() == 1);
            return executionId;
        }

        private JobContext contextOf(int index) {
            return (JobContext)
                    dispatched.get(index).metadata().dispatchContext().get(JobContext.class.getName());
        }

        /**
         * One confirmed heartbeat of the stand-in coordinator: releases the tokens that are due, then reports every
         * registered token the store no longer holds.
         */
        private void beat() {
            answer(Map.copyOf(tracked), heartbeatWrite(Map.copyOf(tracked)));
        }

        private Set<UUID> heartbeatWrite(Map<UUID, Tracked> snapshot) {
            snapshot.forEach((executionId, owner) -> {
                if (owner.releaseDue().getAsBoolean()) {
                    store.owners.remove(owner.jobId(), executionId);
                }
            });
            return Set.copyOf(store.owners.values());
        }

        private void answer(Map<UUID, Tracked> snapshot, Set<UUID> remaining) {
            snapshot.forEach((executionId, owner) -> {
                if (!remaining.contains(executionId) && tracked.get(executionId) == owner) {
                    owner.missing().run();
                }
            });
        }

        @Test
        @DisplayName("a run that still owns its job is left alone")
        void stillOwned() throws Exception {
            UUID executionId = runUnfinished(startWired(0L));

            beat();

            assertFalse(contextOf(0).isCancelled());
            assertEquals(executionId, store.owners.get(JOB));
        }

        @Test
        @DisplayName("running work is never due for a heartbeat release")
        void runningIsNotDue() throws Exception {
            UUID executionId = runUnfinished(startWired(0L));

            assertFalse(tracked.get(executionId).releaseDue().getAsBoolean());
        }

        @Test
        @DisplayName("a run whose job was taken over is cancelled, and its late end leaves the successor's ownership")
        void takenOver() throws Exception {
            CronAdministration admin = startWired(0L);
            UUID executionId = runUnfinished(admin);
            UUID successor = UUID.randomUUID();
            store.owners.put(JOB, successor);

            beat();
            assertTrue(contextOf(0).isCancelled());
            assertTrue(store.released.isEmpty());
            verify(repository, org.mockito.Mockito.never())
                    .completeExecution(any(), argThat(JobState.CANCELLED::equals), any(), any(), any());

            int admissions = store.manualCalls;
            assertReason(Reason.BUSY, admin.trigger(JOB));
            assertEquals(admissions, store.manualCalls, "the unfinished run refuses the job before the store is asked");

            finishRun(0);

            eventually(() -> store.released.contains(executionId));
            assertEquals(successor, store.owners.get(JOB));
        }

        @Test
        @DisplayName("a lost job stays refused on this node until the old handler has ended")
        void lostStaysRefused() throws Exception {
            CronAdministration admin = startWired(0L);
            runUnfinished(admin);
            store.owners.remove(JOB);

            beat();
            assertTrue(contextOf(0).isCancelled());
            assertReason(Reason.BUSY, admin.trigger(JOB));
            assertEquals(1, dispatched.size());

            finishRun(0);

            assertGuardFree(admin);
        }

        @Test
        @DisplayName("a run that outlived its execution timeout keeps its ownership and is still cancelled on loss")
        void lossAfterTimeout() throws Exception {
            UUID executionId = runUnfinished(startWired(200L));
            verify(repository, timeout(3000))
                    .completeExecution(
                            argThat(executionId::equals), argThat(JobState.ABANDONED::equals), any(), any(), any());

            assertTrue(contextOf(0).isCancelled(), "the reply deadline signals the running handler");
            // Clear the signal to distinguish a later ownership-loss request from the timeout.
            contextOf(0).setCancelled(false);
            beat();
            assertFalse(contextOf(0).isCancelled());
            assertEquals(executionId, store.owners.get(JOB));

            store.owners.remove(JOB);
            beat();
            assertTrue(contextOf(0).isCancelled());
        }

        @Test
        @DisplayName("a run whose policy replied early is still cancelled on loss")
        void lossAfterEarlyReply() throws Exception {
            UUID executionId = runUnfinished(startWired(0L));
            replyFor(0);
            verify(repository, timeout(3000))
                    .completeExecution(argThat(executionId::equals), any(JobState.class), any(), any(), any());

            store.owners.remove(JOB);
            beat();

            assertTrue(contextOf(0).isCancelled());
        }

        @Test
        @DisplayName(
                "a late answer cancels neither a run that ended during the heartbeat nor one admitted after it began")
        void lateAnswer() throws Exception {
            CronAdministration admin = startWired(0L);
            UUID first = runUnfinished(admin);
            Map<UUID, Tracked> snapshot = Map.copyOf(tracked);

            finishRun(0);
            eventually(() -> store.released.contains(first));
            assertGuardFree(admin);
            eventually(() -> handlerEntries.get() == 2);

            // Delivered even though the first run has unregistered meanwhile: its guard must ignore it too.
            snapshot.get(first).missing().run();

            assertFalse(contextOf(0).isCancelled());
            assertFalse(contextOf(1).isCancelled());
        }

        @Test
        @DisplayName("a run is tracked until its release is confirmed")
        void trackedUntilSettled() throws Exception {
            UUID executionId = runUnfinished(startWired(0L));
            Promise<Void> release = Promise.promise();
            store.heldRelease = release;

            finishRun(0);
            eventually(() -> store.released.contains(executionId));
            assertTrue(tracked.containsKey(executionId));

            release.complete();
            eventually(() -> tracked.isEmpty());
        }

        @Test
        @DisplayName("a token found missing after the run ended settles the run without cancelling it")
        void missingWhileReleasing() throws Exception {
            UUID executionId = runUnfinished(startWired(0L));
            store.heldRelease = Promise.promise();

            finishRun(0);
            eventually(() -> store.released.contains(executionId));

            beat();

            assertFalse(tracked.containsKey(executionId));
            assertFalse(contextOf(0).isCancelled());
        }

        @Test
        @DisplayName("stop unregisters the heartbeat listener and keeps watching an unfinished run's ownership")
        void lossAfterStop() throws Exception {
            UUID executionId = runUnfinished(startWired(0L));

            await(scheduler.stop());
            assertNull(heartbeat.get());
            assertTrue(tracked.containsKey(executionId));

            store.owners.remove(JOB);
            beat();

            assertTrue(contextOf(0).isCancelled());
        }

        @Test
        @DisplayName("a release the store never answered after a stop is made by a heartbeat once it is due")
        void overdueReleaseAfterStop() throws Exception {
            UUID executionId = runUnfinished(startWired(0L));
            store.heldRelease = Promise.promise();
            store.dropReleases = true;

            await(scheduler.stop());
            work.get(0).complete("done");
            eventually(() -> store.released.contains(executionId));
            assertEquals(executionId, store.owners.get(JOB));

            eventually(() -> tracked.get(executionId).releaseDue().getAsBoolean());
            beat();

            assertNull(store.owners.get(JOB));
            assertFalse(tracked.containsKey(executionId));
            assertFalse(contextOf(0).isCancelled());
        }

        @Test
        @DisplayName("a restart still refuses the job of an unfinished run, under the same registration")
        void restart() throws Exception {
            UUID executionId = runUnfinished(startWired(0L));
            Tracked registration = tracked.get(executionId);
            await(scheduler.stop());
            scheduler.register(definition(JOB));
            await(scheduler.start());

            assertEquals(Map.of(executionId, registration), tracked);
            store.owners.remove(JOB);
            assertReason(Reason.BUSY, scheduler.administration().trigger(JOB));

            beat();
            assertTrue(contextOf(0).isCancelled());
        }

        @Test
        @DisplayName("a disabled coordinator fails the start of a scheduler with a SINGLE_INSTANCE job")
        void disabledRejectsSingleInstance() {
            scheduler = buildUnwired(1, oneTick(null, 0L), 0L);
            scheduler.enableOwnershipRecovery(listener -> () -> {}, false, 120_000L);
            scheduler.register(definition(JOB));

            assertInstanceOf(CronRegistrationException.class, failureOf(scheduler.start()));
        }

        @Test
        @DisplayName("a disabled coordinator does not affect EVERY_INSTANCE jobs")
        void disabledStartsEveryInstance() throws Exception {
            scheduler = buildUnwired(1, oneTick(JOB, 20L), 0L);
            scheduler.enableOwnershipRecovery(listener -> () -> {}, false, 120_000L);
            scheduler.register(definition(JOB, ExecutionMode.EVERY_INSTANCE, false, MisfirePolicy.SKIP));
            await(scheduler.start());

            eventually(() -> dispatched.size() == 1);
        }

        @Test
        @DisplayName("without ownership recovery a scheduler with a SINGLE_INSTANCE job does not start")
        void unwiredRejectsSingleInstance() {
            scheduler = buildUnwired(1, oneTick(null, 0L), 0L);
            scheduler.register(definition(JOB));

            Throwable failure = failureOf(scheduler.start());

            assertInstanceOf(CronRegistrationException.class, failure);
            assertTrue(failure.getMessage().contains("enableOwnershipRecovery was not called"), failure.getMessage());
        }

        @Test
        @DisplayName("EVERY_INSTANCE jobs start without ownership recovery")
        void unwiredStartsEveryInstance() throws Exception {
            scheduler = buildUnwired(1, oneTick(JOB, 20L), 0L);
            scheduler.register(definition(JOB, ExecutionMode.EVERY_INSTANCE, false, MisfirePolicy.SKIP));
            await(scheduler.start());

            eventually(() -> dispatched.size() == 1);
        }

        @Test
        @DisplayName("a coordinator heartbeating under another node identity is refused")
        void mismatchedNodeId() {
            scheduler = buildUnwired(1, oneTick(null, 0L), 0L);
            JobCoordinator coordinator = mock(JobCoordinator.class);
            when(coordinator.serverId()).thenReturn("other-node");

            assertThrows(IllegalArgumentException.class, () -> scheduler.enableOwnershipRecovery(coordinator));
        }

        @Test
        @DisplayName("the enabled flag is read from the coordinator's own configuration")
        void disabledCoordinatorConfig() {
            scheduler = buildUnwired(1, oneTick(null, 0L), 0L);
            JobCoordinator coordinator = mock(JobCoordinator.class);
            when(coordinator.serverId()).thenReturn("test-node");
            when(coordinator.config())
                    .thenReturn(JobCoordinatorConfig.builder().enabled(false).build());
            scheduler.enableOwnershipRecovery(coordinator);
            scheduler.register(definition(JOB));

            Throwable failure = failureOf(scheduler.start());

            assertInstanceOf(CronRegistrationException.class, failure);
            assertTrue(failure.getMessage().contains("job.coordinator.enabled is false"), failure.getMessage());
        }

        @Test
        @DisplayName("a shortened coordinator configuration shortens the wait for another owner")
        void shortenedWait() throws Exception {
            store.tickWins = true;
            store.tickAnswer = TickOutcome.BUSY;
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
            scheduler = buildUnwired(1, oneTick(null, 0L), 0L);
            JobCoordinator coordinator = mock(JobCoordinator.class);
            when(coordinator.serverId()).thenReturn("test-node");
            when(coordinator.config())
                    .thenReturn(JobCoordinatorConfig.builder()
                            .nodeHeartbeatTimeoutMs(600)
                            .scanIntervalMs(100)
                            .build());
            when(coordinator.hasFreshHeartbeat()).thenReturn(true);
            when(coordinator.onHeartbeat(any())).thenReturn(() -> {});
            when(coordinator.trackCronOwner(any(), any(), any(), any())).thenReturn(() -> {});
            scheduler.enableOwnershipRecovery(coordinator);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))));
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            try (CapturedLogs logs = new CapturedLogs()) {
                await(scheduler.start());

                eventually(() -> abandonedAfter(logs, 800L));
            }
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("a wait for this node is cut to what is left of the wait for another owner")
        void localWaitBoundedByClusterBudget() throws Exception {
            AtomicLong nanos = new AtomicLong();
            try (CapturedLogs logs = new CapturedLogs()) {
                startRecoveryWith(nanos);
                // Far enough into the backoff that the next attempt is not due while the guard is taken below.
                eventually(() -> store.ticks.size() >= 4);
                eventually(() -> scheduler.tryReserve(definition(JOB)));

                nanos.addAndGet(Duration.ofMillis(119_500).toNanos());

                eventually(() -> abandonedAfter(logs, 500L));
            }
            assertTrue(dispatchContexts.isEmpty());
        }

        private boolean abandonedAfter(CapturedLogs logs, long ms) {
            return logs.warnings().stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .anyMatch(message ->
                            message.contains("misfire catch-up abandoned") && message.contains("after " + ms + "ms"));
        }

        /** Leaves a run whose execution timed out while its handler still runs, then restarts into a missed fire. */
        private void startMissedFireBehindUnfinishedWork() throws Exception {
            UUID executionId = runUnfinished(startWired(200L));
            verify(repository, timeout(3000))
                    .completeExecution(
                            argThat(executionId::equals), argThat(JobState.ABANDONED::equals), any(), any(), any());
            await(scheduler.stop());
            store.tickWins = true;
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            Thread.sleep(400);
            assertEquals(1, dispatched.size());
        }

        @Test
        @DisplayName("a missed fire behind unfinished work runs once that work ends within the local wait")
        void missedFireRunsAfterUnfinishedWork() throws Exception {
            startMissedFireBehindUnfinishedWork();

            finishRun(0);

            eventually(() -> dispatched.size() == 2);
            finishRun(1);
        }

        @Test
        @DisplayName("a missed fire behind work that does not end is abandoned after the local wait")
        void missedFireAbandonedBehindUnfinishedWork() throws Exception {
            try (CapturedLogs logs = new CapturedLogs()) {
                startMissedFireBehindUnfinishedWork();

                eventually(() -> abandonedAfter(logs, 2_000L));
            }
            finishRun(0);
            Thread.sleep(500);
            assertEquals(1, dispatched.size());
        }

        @Test
        @DisplayName("stop cancels a missed fire that is waiting behind unfinished work")
        void stopCancelsUnfinishedWorkWait() throws Exception {
            startMissedFireBehindUnfinishedWork();

            await(scheduler.stop());
            finishRun(0);
            Thread.sleep(500);

            assertEquals(1, dispatched.size());
        }

        @Test
        @DisplayName("the wait for another owner is the heartbeat timeout plus two scans")
        void clusterWaitFromConfig() {
            assertEquals(
                    120_000L,
                    CronScheduler.clusterBusyWaitMs(
                            JobCoordinatorConfig.builder().build()));
            assertEquals(
                    7_000L,
                    CronScheduler.clusterBusyWaitMs(JobCoordinatorConfig.builder()
                            .nodeHeartbeatTimeoutMs(5_000)
                            .scanIntervalMs(1_000)
                            .build()));
            assertEquals(
                    420_000L,
                    CronScheduler.clusterBusyWaitMs(JobCoordinatorConfig.builder()
                            .nodeHeartbeatTimeoutMs(300_000)
                            .scanIntervalMs(60_000)
                            .build()));
        }

        private void startRecoveryWith(AtomicLong nanos) throws Exception {
            store.tickWins = true;
            store.tickAnswer = TickOutcome.BUSY;
            store.row = firedAt(Instant.now().minus(5, ChronoUnit.HOURS));
            scheduler = buildUnwired(1, oneTick(null, 0L), 0L);
            scheduler.enableOwnershipRecovery(listener -> () -> {}, true, 120_000L);
            scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))), nanos::get);
            scheduler.register(hourly(MisfirePolicy.FIRE_NOW));
            await(scheduler.start());
            eventually(() -> !store.ticks.isEmpty());
        }

        @Test
        @DisplayName("a missed fire keeps waiting for another owner beyond the local wait, and runs once it is free")
        void missedFireOutlastsLocalWait() throws Exception {
            AtomicLong nanos = new AtomicLong();
            startRecoveryWith(nanos);
            // Let the first refusal be handled, which is where the wait starts.
            eventually(() -> store.ticks.size() >= 2);

            nanos.addAndGet(Duration.ofSeconds(60).toNanos());
            Thread.sleep(2500);
            assertTrue(dispatchContexts.isEmpty());

            store.tickAnswer = null;
            eventually(() -> dispatchContexts.size() == 1);
        }

        @Test
        @DisplayName("admission attempts against another owner back off")
        void missedFireBacksOff() throws Exception {
            startRecoveryWith(new AtomicLong());

            Thread.sleep(2000);

            assertTrue(store.ticks.size() <= 7, "attempts: " + store.ticks.size());
        }

        @Test
        @DisplayName("a missed fire gives up once the wait for another owner has passed")
        void missedFireGivesUp() throws Exception {
            AtomicLong nanos = new AtomicLong();
            try (CapturedLogs logs = new CapturedLogs()) {
                startRecoveryWith(nanos);
                // Let the first refusal be handled, which is where the wait starts.
                eventually(() -> store.ticks.size() >= 2);

                nanos.addAndGet(Duration.ofSeconds(121).toNanos());

                eventually(() -> logs.warnings().stream()
                        .anyMatch(event -> event.getFormattedMessage().contains("misfire catch-up abandoned")));
            }
            assertTrue(dispatchContexts.isEmpty());
        }
    }

    @Nested
    @DisplayName("admission while local membership is not confirmed")
    class MembershipLapse {

        private final java.util.concurrent.atomic.AtomicBoolean fresh =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        private final AtomicInteger refusedChecks = new AtomicInteger();
        private final AtomicInteger resolutions = new AtomicInteger();
        private final AtomicInteger plans = new AtomicInteger();

        private void startWith(boolean managed, CronJobDefinition job, CronTickPlanner planner, long timeoutMs)
                throws Exception {
            scheduler = buildUnwired(1, planner, timeoutMs);
            JobCoordinator coordinator = mock(JobCoordinator.class);
            when(coordinator.serverId()).thenReturn("test-node");
            when(coordinator.config()).thenReturn(JobCoordinatorConfig.builder().build());
            when(coordinator.hasFreshHeartbeat()).thenAnswer(call -> {
                if (fresh.get()) {
                    return true;
                }
                refusedChecks.incrementAndGet();
                return false;
            });
            when(coordinator.onHeartbeat(any())).thenReturn(() -> {});
            when(coordinator.trackCronOwner(any(), any(), any(), any())).thenReturn(() -> {});
            scheduler.enableOwnershipRecovery(coordinator);
            if (managed) {
                scheduler.enableAdministration(new CronManagement(Set.of(new ManagedCronJob(JOB, true))));
            }
            scheduler.register(job);
            await(scheduler.start());
        }

        private void lapseDuringFirstResolution() {
            when(resolver.resolve(anyString())).thenAnswer(call -> {
                if (resolutions.getAndIncrement() == 0) {
                    fresh.set(false);
                }
                return resolvedTo(ADDRESS);
            });
        }

        /** Ticks continuously; every call after the first one follows a timer that fired. */
        private CronTickPlanner ticking() {
            return (job, previous, now) ->
                    new CronTickPlanner.Tick(ONE_TICK_NOMINAL.plusSeconds(plans.incrementAndGet()), 25L);
        }

        private long count(CapturedLogs logs, String text) {
            return logs.warnings().stream()
                    .filter(event -> event.getFormattedMessage().contains(text))
                    .count();
        }

        @Test
        @DisplayName("a manual run whose membership lapses during resolution never reaches the store")
        void manualLapseInsideResolver() throws Exception {
            startWith(true, definition(JOB), oneTick(null, 0L), 0L);
            lapseDuringFirstResolution();

            assertInstanceOf(
                    CronControlUnavailableException.class,
                    failureOf(scheduler.administration().trigger(JOB)));

            assertEquals(1, resolutions.get());
            assertEquals(0, store.manualCalls);
            assertTrue(store.revoked.isEmpty());
            fresh.set(true);
            assertAdmits(scheduler.administration());
        }

        @Test
        @DisplayName("a manual run the store refuses as not ready is unavailable and releases its guard and slot")
        void manualStoreRefusal() throws Exception {
            startWith(true, definition(JOB), oneTick(null, 0L), 0L);
            Promise<CronRepository.ManualOutcome> refused = Promise.promise();
            refused.complete(new CronRepository.ManualOutcome.NotReady());
            store.heldManual = refused;

            assertInstanceOf(
                    CronControlUnavailableException.class,
                    failureOf(scheduler.administration().trigger(JOB)));

            assertEquals(1, store.manualCalls);
            assertTrue(dispatched.isEmpty());
            assertTrue(store.revoked.isEmpty());
            store.heldManual = null;
            assertAdmits(scheduler.administration());
        }

        @Test
        @DisplayName("a live managed tick whose membership lapses during resolution is skipped before the store")
        void liveManagedLapseInsideResolver() throws Exception {
            lapseDuringFirstResolution();
            store.tickWins = true;
            startWith(true, definition(JOB), oneTick(JOB, 20L), 0L);

            eventually(() -> resolutions.get() == 1 && refusedChecks.get() >= 1);
            drainSchedulerContext();

            assertTrue(store.ticks.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
            fresh.set(true);
            assertAdmits(scheduler.administration());
        }

        @Test
        @DisplayName("a live ordinary tick whose membership lapses during resolution is skipped before the store")
        void liveOrdinaryLapseInsideResolver() throws Exception {
            lapseDuringFirstResolution();
            startWith(false, definition(JOB), oneTick(JOB, 20L), 0L);

            eventually(() -> resolutions.get() == 1 && refusedChecks.get() >= 1);
            drainSchedulerContext();

            assertTrue(store.electionExecutions.isEmpty());
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("a managed missed fire whose membership lapses during resolution runs later at the same tick")
        void managedCatchUpLapseInsideResolver() throws Exception {
            catchUpAcrossResolverLapse(true);
        }

        @Test
        @DisplayName("an ordinary missed fire whose membership lapses during resolution runs later at the same tick")
        void ordinaryCatchUpLapseInsideResolver() throws Exception {
            catchUpAcrossResolverLapse(false);
        }

        private void catchUpAcrossResolverLapse(boolean managed) throws Exception {
            lapseDuringFirstResolution();
            store.tickWins = true;
            if (!managed) {
                store.tickAnswer = TickOutcome.ELECTED;
            }
            Instant missed = Instant.now().truncatedTo(ChronoUnit.HOURS);
            store.row = firedAt(missed.minus(1, ChronoUnit.HOURS));
            startWith(managed, hourly(MisfirePolicy.FIRE_NOW), oneTick(null, 0L), 0L);

            eventually(() -> resolutions.get() == 1 && refusedChecks.get() >= 1);
            drainSchedulerContext();
            List<JobExecution> attempts = managed ? store.tickExecutions : store.electionExecutions;
            assertTrue(attempts.isEmpty());

            fresh.set(true);
            eventually(() -> dispatchContexts.size() == 1);
            assertEquals(
                    List.of(missed),
                    attempts.stream().map(JobExecution::scheduledAt).toList());
            assertEquals(missed, dispatchContexts.get(0).scheduledAt());
        }

        @Test
        @DisplayName("a managed missed fire the store refuses as not ready is retried at the same tick")
        void managedCatchUpStoreRefusal() throws Exception {
            catchUpAcrossStoreRefusal(true);
        }

        @Test
        @DisplayName("an ordinary missed fire the store refuses as not ready is retried at the same tick")
        void ordinaryCatchUpStoreRefusal() throws Exception {
            catchUpAcrossStoreRefusal(false);
        }

        private void catchUpAcrossStoreRefusal(boolean managed) throws Exception {
            store.tickAnswers.add(TickOutcome.NOT_READY);
            store.tickWins = true;
            if (!managed) {
                store.tickAnswer = TickOutcome.ELECTED;
            }
            Instant missed = Instant.now().truncatedTo(ChronoUnit.HOURS);
            store.row = firedAt(missed.minus(1, ChronoUnit.HOURS));
            try (CapturedLogs logs = new CapturedLogs()) {
                startWith(managed, hourly(MisfirePolicy.FIRE_NOW), oneTick(null, 0L), 0L);

                eventually(() -> dispatchContexts.size() == 1);
                List<JobExecution> attempts = List.copyOf(managed ? store.tickExecutions : store.electionExecutions);
                assertEquals(
                        List.of(missed, missed),
                        attempts.stream().map(JobExecution::scheduledAt).toList());
                assertFalse(attempts.get(0).id().equals(attempts.get(1).id()));
                assertFalse(store.revoked.contains(attempts.get(0).id()));
                assertEquals(
                        1,
                        count(logs, "catch-up fire deferred on node test-node because this node's heartbeat is not"),
                        describe(logs.warnings()));
                assertEquals(0, count(logs, "tick skipped"), describe(logs.warnings()));
            }
        }

        @Test
        @DisplayName("a missed fire whose admission call failed is not retried, because it may have committed")
        void ambiguousFailureIsNotRetried() throws Exception {
            store.tickWins = true;
            store.tickFailures = 1;
            store.row = firedAt(Instant.now().truncatedTo(ChronoUnit.HOURS).minus(1, ChronoUnit.HOURS));
            startWith(true, hourly(MisfirePolicy.FIRE_NOW), oneTick(null, 0L), 0L);

            eventually(() -> store.ticks.size() == 1);
            Thread.sleep(800);
            drainSchedulerContext();

            assertEquals(1, store.ticks.size());
            assertTrue(dispatchContexts.isEmpty());
        }

        @Test
        @DisplayName("a live tick the store refuses as not ready is skipped, not retried")
        void liveStoreRefusalSkips() throws Exception {
            store.tickAnswers.add(TickOutcome.NOT_READY);
            store.tickWins = true;
            startWith(true, definition(JOB), oneTick(JOB, 20L), 0L);

            eventually(() -> store.ticks.size() == 1);
            Thread.sleep(800);
            drainSchedulerContext();

            assertEquals(List.of(ONE_TICK_NOMINAL), List.copyOf(store.ticks));
            assertTrue(dispatchContexts.isEmpty());
            assertAdmits(scheduler.administration());
        }

        @Test
        @DisplayName("live ticks skipped without a confirmed heartbeat warn once for the whole lapse")
        void lapsedTicksWarnOnce() throws Exception {
            fresh.set(false);
            try (CapturedLogs logs = new CapturedLogs()) {
                startWith(false, definition(JOB), ticking(), 0L);

                eventually(() -> plans.get() >= 6);
                drainSchedulerContext();

                assertTrue(store.electionExecutions.isEmpty());
                assertEquals(
                        1,
                        count(
                                logs,
                                "tick skipped on node test-node because this node's heartbeat is not confirmed or admission is temporarily unavailable"),
                        describe(logs.warnings()));
                assertEquals(0, count(logs, "catch-up fire deferred"), describe(logs.warnings()));
            }
        }

        @Test
        @DisplayName("a not-ready streak at the store warns once, and again only after another answer ended it")
        void storeRefusalStreakResets() throws Exception {
            store.tickAnswers.addAll(List.of(
                    TickOutcome.NOT_READY,
                    TickOutcome.NOT_READY,
                    TickOutcome.LOST,
                    TickOutcome.NOT_READY,
                    TickOutcome.NOT_READY));
            try (CapturedLogs logs = new CapturedLogs()) {
                startWith(false, definition(JOB), ticking(), 0L);

                eventually(() -> store.electionExecutions.size() >= 7);
                drainSchedulerContext();

                assertEquals(2, count(logs, "heartbeat is not confirmed"), describe(logs.warnings()));
            }
        }

        @Test
        @DisplayName("a lost election ends the busy streak, so the next busy refusal warns again")
        void lostEndsBusyStreak() throws Exception {
            store.tickAnswers.addAll(
                    List.of(TickOutcome.BUSY, TickOutcome.BUSY, TickOutcome.LOST, TickOutcome.BUSY, TickOutcome.BUSY));
            try (CapturedLogs logs = new CapturedLogs()) {
                startWith(false, definition(JOB), ticking(), 0L);

                eventually(() -> store.electionExecutions.size() >= 7);
                drainSchedulerContext();

                assertEquals(
                        2,
                        count(logs, "tick skipped on node test-node because another execution owns the job"),
                        describe(logs.warnings()));
            }
        }

        @Test
        @DisplayName("a won election ends the busy streak")
        void winEndsBusyStreak() throws Exception {
            store.tickAnswers.addAll(
                    List.of(TickOutcome.BUSY, TickOutcome.BUSY, TickOutcome.ELECTED, TickOutcome.BUSY));
            try (CapturedLogs logs = new CapturedLogs()) {
                startWith(false, definition(JOB), ticking(), 0L);

                eventually(() -> store.electionExecutions.size() >= 6);
                drainSchedulerContext();

                assertEquals(2, count(logs, "because another execution owns the job"), describe(logs.warnings()));
            }
        }

        @Test
        @DisplayName("ticks skipped behind a handler that is still running after its timeout warn once")
        void stuckHandlerWarnsOnce() throws Exception {
            reply = false;
            store.tickAnswers.add(TickOutcome.ELECTED);
            try (CapturedLogs logs = new CapturedLogs()) {
                startWith(false, definition(JOB), ticking(), 150L);

                eventually(() -> handlerEntries.get() == 1);
                verify(repository, timeout(5000))
                        .completeExecution(any(), argThat(state -> state == JobState.ABANDONED), any(), any(), any());
                int plansAtTimeout = plans.get();
                eventually(() -> plans.get() >= plansAtTimeout + 6);
                drainSchedulerContext();

                assertEquals(1, store.electionExecutions.size());
                assertEquals(
                        1,
                        count(
                                logs,
                                "tick skipped on node test-node because the job is in flight on this node or an"
                                        + " earlier run has not ended"),
                        describe(logs.warnings()));
            } finally {
                work.forEach(run -> run.tryComplete("done"));
            }
        }
    }

    // --- Fixtures ---

    private static final Instant ONE_TICK_NOMINAL = Instant.parse("2020-01-01T03:04:05Z");

    /** Plans one tick of {@code jobId} after {@code delayMs}; every other tick is an hour away. */
    private static CronTickPlanner oneTick(String jobId, long delayMs) {
        return (job, previous, now) -> previous == null && job.id().equals(jobId)
                ? new CronTickPlanner.Tick(ONE_TICK_NOMINAL, delayMs)
                : new CronTickPlanner.Tick(now.plus(1, ChronoUnit.HOURS), 3_600_000L);
    }

    private CronScheduler buildIdle(int maxConcurrentJobs) {
        return build(maxConcurrentJobs, oneTick(null, 0L));
    }

    /** Waits until the work already queued on the scheduler's context has run. */
    private void drainSchedulerContext() throws Exception {
        CompletableFuture<Void> drained = new CompletableFuture<>();
        vertx.getOrCreateContext().runOnContext(v -> drained.complete(null));
        drained.get(5, TimeUnit.SECONDS);
    }

    /** Ends the handler work of a dispatched run that was left unfinished, then replies for it. */
    private void finishRun(int index) {
        work.get(index).tryComplete("done");
        replyFor(index);
    }

    /** Sends a run's completion reply without ending its handler work. */
    private void replyFor(int index) {
        dispatched.get(index).replyAddress().ifPresent(address -> vertx.eventBus()
                .send(address, DispatchEnvelope.of("done"), new DeliveryOptions().setCodecName("dispatch.envelope")));
    }

    private static InvocationGuard guardOf(DispatchEnvelope<?> body) {
        return (InvocationGuard) body.metadata().dispatchContext().get(InvocationGuard.class.getName());
    }

    /** A manual run is refused as busy until the job's guard and the single slot are both free. */
    private void assertGuardFree(CronAdministration admin) throws InterruptedException {
        eventually(() -> {
            try {
                await(admin.trigger(JOB));
                return true;
            } catch (Exception e) {
                return false;
            }
        });
    }

    private static String describe(List<ILoggingEvent> events) {
        return events.stream().map(ILoggingEvent::getFormattedMessage).toList().toString();
    }

    /** Thread-safe capture of everything this package logs, whichever class logs it. */
    private static final class CapturedLogs implements AutoCloseable {
        private final Logger logger = (Logger) LoggerFactory.getLogger("dev.vertique.job.cron");
        private final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();
        private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                events.add(event);
            }
        };

        CapturedLogs() {
            appender.start();
            logger.addAppender(appender);
        }

        List<ILoggingEvent> events() {
            return List.copyOf(events);
        }

        List<ILoggingEvent> warnings() {
            return events.stream()
                    .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
                    .toList();
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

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
        return build(maxConcurrentJobs, planner, 0L);
    }

    private CronScheduler build(int maxConcurrentJobs, CronTickPlanner planner, long executionTimeoutMs) {
        CronScheduler wired = buildUnwired(maxConcurrentJobs, planner, executionTimeoutMs);
        wired.enableOwnershipRecovery(listener -> () -> {}, true, 120_000L);
        return wired;
    }

    private CronScheduler buildUnwired(int maxConcurrentJobs, CronTickPlanner planner, long executionTimeoutMs) {
        return new CronScheduler(
                vertx,
                Set.of(recordingInterceptor()),
                repository,
                store,
                resolver,
                new EventBusClient(vertx, new EventBusExceptionMapper()),
                maxConcurrentJobs,
                executionTimeoutMs,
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

    /** One registration with a stand-in coordinator. */
    private record Tracked(String jobId, BooleanSupplier releaseDue, Runnable missing) {}

    /** In-memory {@link CronRepository} with one shared state and injectable failures and held answers. */
    private static final class FakeStore implements CronRepository {
        volatile ControlState state = new ControlState(false, 0, null);
        volatile boolean controlAbsent;
        volatile boolean rowAbsent;
        volatile CronJobSchedule row;
        volatile Promise<Optional<CronJobSchedule>> heldRead;
        volatile Promise<Optional<CronJobSchedule>> heldPlainRead;
        volatile RuntimeException readFailure;
        volatile Promise<TickOutcome> heldElection;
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
        volatile Promise<TickOutcome> heldTick;
        final List<JobExecution> tickExecutions = new CopyOnWriteArrayList<>();
        final List<Duration> tickTimeouts = new CopyOnWriteArrayList<>();
        final Instant admittedAt = Instant.parse("2030-01-01T00:00:00Z");
        final List<CronJobSchedule> provisioned = new CopyOnWriteArrayList<>();
        final List<JobExecution> manual = new CopyOnWriteArrayList<>();
        final List<String> tickJobs = new CopyOnWriteArrayList<>();
        final List<Instant> ticks = new CopyOnWriteArrayList<>();
        final List<JobExecution> electionExecutions = new CopyOnWriteArrayList<>();
        /** Scripted answers for nominal elections, managed or not, used first and in order. */
        final Queue<TickOutcome> tickAnswers = new ConcurrentLinkedQueue<>();
        /** Fixed answer for nominal elections once the script is used up; {@code null} for the default. */
        volatile TickOutcome tickAnswer;
        /** When set, admissions reserve the job and refuse as busy until the owning token is released or revoked. */
        volatile boolean enforceOwnership;

        /** When set, release calls are answered by this promise. */
        volatile Promise<Void> heldRelease;
        /** When set, a release call is recorded but removes nothing. */
        volatile boolean dropReleases;

        final Map<String, UUID> owners = new ConcurrentHashMap<>();
        final Set<UUID> running = ConcurrentHashMap.newKeySet();
        volatile Promise<Boolean> heldActivation;
        final List<UUID> activations = new CopyOnWriteArrayList<>();
        final List<UUID> released = new CopyOnWriteArrayList<>();
        final List<UUID> revoked = new CopyOnWriteArrayList<>();

        private synchronized TickOutcome nominal(JobExecution execution, TickOutcome fallback) {
            TickOutcome answer = tickAnswers.poll();
            if (answer == null) {
                answer = tickAnswer != null ? tickAnswer : fallback;
            }
            if (answer == TickOutcome.ELECTED && enforceOwnership) {
                return owners.putIfAbsent(execution.jobId(), execution.id()) == null
                        ? TickOutcome.ELECTED
                        : TickOutcome.BUSY;
            }
            return answer;
        }

        @Override
        public synchronized Future<Boolean> activate(String jobId, UUID executionId) {
            activations.add(executionId);
            if (heldActivation != null) {
                return heldActivation.future();
            }
            if (enforceOwnership) {
                return Future.succeededFuture(executionId.equals(owners.get(jobId)) && running.add(executionId));
            }
            return Future.succeededFuture(true);
        }

        @Override
        public synchronized Future<Void> release(String jobId, UUID executionId) {
            if (!dropReleases) {
                owners.remove(jobId, executionId);
            }
            released.add(executionId);
            return heldRelease != null ? heldRelease.future() : Future.succeededFuture();
        }

        @Override
        public synchronized Future<Void> revoke(String jobId, UUID executionId) {
            if (!running.contains(executionId)) {
                owners.remove(jobId, executionId);
            }
            revoked.add(executionId);
            return Future.succeededFuture();
        }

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
        public Future<TickOutcome> electTick(JobExecution execution) {
            electionExecutions.add(execution);
            elected.add(execution.jobId());
            return heldElection != null
                    ? heldElection.future()
                    : Future.succeededFuture(nominal(execution, TickOutcome.LOST));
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
                return Future.succeededFuture(new ChangeOutcome.Applied(withControl(row, state)));
            }
            state = new ControlState(paused, state.revision() + 1, paused ? state.resumedAt() : Instant.now());
            return Future.succeededFuture(new ChangeOutcome.Applied(withControl(row, state)));
        }

        @Override
        public Future<TickOutcome> admitManagedTick(JobExecution execution, Duration timeout) {
            tickTimeouts.add(timeout);
            tickExecutions.add(execution);
            tickJobs.add(execution.jobId());
            ticks.add(execution.scheduledAt());
            Runnable hook = beforeTickAnswer;
            if (hook != null) {
                hook.run();
            }
            if (heldTick != null) {
                return heldTick.future();
            }
            if (tickFailures > 0) {
                tickFailures--;
                return Future.failedFuture(new IllegalStateException("rolled back"));
            }
            if (state.paused()) {
                return Future.succeededFuture(TickOutcome.REFUSED);
            }
            return Future.succeededFuture(nominal(execution, tickWins ? TickOutcome.ELECTED : TickOutcome.LOST));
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
            if (enforceOwnership && owners.putIfAbsent(execution.jobId(), execution.id()) != null) {
                return Future.succeededFuture(new ManualOutcome.Busy());
            }
            manual.add(execution);
            return Future.succeededFuture(new ManualOutcome.Admitted(execution.id(), admittedAt));
        }
    }
}
