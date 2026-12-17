// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.eventbus.Result;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobInterceptor;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import dev.vertique.services.dispatch.InvocationGuard;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.eventbus.MessageProducer;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.internal.ContextInternal;
import io.vertx.junit5.VertxExtension;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

/**
 * Proofs for the bounded wait of {@link CronJobDispatcher#shutdown()} on single-instance ownership. Store answers are
 * promises the test settles. Every timer is captured under its own id, and the deadline of a stop is the one armed
 * while {@link CronJobDispatcher#shutdown()} runs, which tells it apart from store deadlines of the same delay.
 */
@DisplayName("CronJobDispatcher shutdown")
class CronJobDispatcherShutdownTest {

    private static final String JOB = "owned-job";
    private static final String ADDRESS = "owned.address";
    private static final long EXECUTION_TIMEOUT_MS = 60_000L;

    private final UUID id = UUID.randomUUID();
    private final AtomicLong timerIds = new AtomicLong();
    private final List<Handler<Long>> timeouts = Collections.synchronizedList(new ArrayList<>());
    private final List<Handler<Long>> deadlines = Collections.synchronizedList(new ArrayList<>());
    private final List<Long> deadlineIds = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean stopping;
    private final Promise<Void> release = Promise.promise();

    private final AtomicInteger completions = new AtomicInteger();

    private Vertx vertx;
    private JobRepository repository;
    private CronRepository cronRepository;
    private MessageProducer<Object> producer;
    private MessageConsumer<Object> replyConsumer;
    private CronJobDispatcher dispatcher;
    private final List<JobInterceptor> interceptors = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        vertx = mock(Vertx.class);
        EventBus eventBus = mock(EventBus.class);
        when(vertx.eventBus()).thenReturn(eventBus);
        replyConsumer = mock(MessageConsumer.class);
        when(eventBus.consumer("job.completions." + id)).thenReturn((MessageConsumer) replyConsumer);
        when(eventBus.consumer(eq("job.cancel." + id), any(Handler.class))).thenReturn(mock(MessageConsumer.class));
        producer = mock(MessageProducer.class);
        when(eventBus.sender(eq(ADDRESS), any(DeliveryOptions.class))).thenReturn((MessageProducer) producer);
        when(producer.write(any())).thenReturn(Future.succeededFuture());
        when(vertx.setTimer(anyLong(), any())).thenAnswer(call -> {
            long delay = call.<Long>getArgument(0);
            long timerId = timerIds.incrementAndGet();
            if (stopping) {
                assertTrue(delay > 0 && delay <= CronJobDispatcher.SHUTDOWN_OWNERSHIP_WAIT_MS);
                deadlines.add(call.getArgument(1));
                deadlineIds.add(timerId);
            } else if (delay == EXECUTION_TIMEOUT_MS) {
                timeouts.add(call.getArgument(1));
            } else {
                assertEquals(SingleInstanceGuard.STORE_DEADLINE_MS, delay);
            }
            return timerId;
        });

        cronRepository = mock(CronRepository.class);
        when(cronRepository.activate(JOB, id)).thenReturn(Future.succeededFuture(true));
        when(cronRepository.release(JOB, id)).thenReturn(release.future());
        when(cronRepository.revoke(JOB, id)).thenReturn(Future.succeededFuture());
        when(cronRepository.updateScheduleFireTimes(anyString(), any(), any())).thenReturn(Future.succeededFuture());
        repository = mock(JobRepository.class);
        when(repository.completeExecution(any(), any(), any(), any(), any()))
                .thenReturn(Future.succeededFuture(Optional.empty()));
        when(repository.saveLogs(any(), any())).thenReturn(Future.succeededFuture());

        dispatcher = new CronJobDispatcher(
                vertx,
                mock(EventBusClient.class),
                repository,
                cronRepository,
                interceptors,
                EXECUTION_TIMEOUT_MS,
                0L,
                "test-node",
                DispatchEnvelopeBuilder.forTesting());
    }

    private Future<Void> stop() {
        stopping = true;
        try {
            return dispatcher.shutdown();
        } finally {
            stopping = false;
        }
    }

    private void verifyDeadlineCancelled() {
        assertEquals(1, deadlineIds.size());
        verify(vertx).cancelTimer(deadlineIds.get(0));
    }

    private void dispatch(CronTargetReference target) {
        dispatch(target, Instant.now());
    }

    private void dispatch(CronTargetReference target, Instant nominal) {
        startDispatch(target, nominal);
        verify(producer).write(any());
    }

    private void startDispatch(CronTargetReference target, Instant nominal) {
        CronJobDefinition job = new CronJobDefinition(
                JOB,
                new CronExpression("0 0 3 1 1 *"),
                target,
                ADDRESS,
                ExecutionMode.SINGLE_INSTANCE,
                ZoneId.of("UTC"),
                null,
                OverlapPolicy.SKIP,
                true,
                Map.of(),
                MisfirePolicy.SKIP);
        Instant now = Instant.now();
        JobExecution execution = new JobExecution(
                id,
                JOB,
                JobType.CRON,
                ADDRESS,
                "cron",
                JobState.PROCESSING,
                0,
                1,
                null,
                0,
                "test-node",
                nominal,
                null,
                now,
                null,
                null,
                null,
                ProgressSnapshot.EMPTY,
                Map.of(),
                Map.of(),
                null);
        dispatcher.dispatch(
                job, nominal == null ? now : nominal, execution, ADDRESS, completed -> completions.incrementAndGet());
        ArgumentCaptor<DeliveryOptions> delivery = ArgumentCaptor.captor();
        verify(vertx.eventBus()).sender(eq(ADDRESS), delivery.capture());
        assertTrue(delivery.getValue().isLocalOnly());
        assertEquals("dispatch.envelope", delivery.getValue().getCodecName());
    }

    @Test
    @DisplayName("a heartbeat reporting loss during a dispatch interceptor bars the raw send")
    void lossBeforeRawHandoff() {
        List<Runnable> notifications = new ArrayList<>();
        dispatcher.trackOwnersWith((job, token, releaseDue, missing) -> {
            notifications.add(missing);
            return () -> notifications.remove(missing);
        });
        interceptors.add(new JobInterceptor() {
            @Override
            public void onDispatch(JobDispatchContext ctx) {
                notifications.getFirst().run();
            }
        });

        startDispatch(new CronTargetReference.EventBusTarget(ADDRESS), Instant.now());

        verify(producer, never()).write(any());
        verify(producer).close();
        verify(cronRepository, never()).release(JOB, id);
        assertTrue(notifications.isEmpty());
        assertEquals(1, completions.get());
        assertTrue(stop().succeeded());
    }

    /** Ends the execution by its timeout, which leaves ownership outstanding and makes a later reply a late one. */
    private void timeOut() {
        timeouts.get(0).handle(1L);
    }

    private void dispatchToEventBus() {
        dispatch(new CronTargetReference.EventBusTarget(ADDRESS));
    }

    private void reply() {
        reply(Result.success("done"));
    }

    @SuppressWarnings("unchecked")
    private void reply(Result<?> result) {
        ArgumentCaptor<Handler<Message<Object>>> handler = ArgumentCaptor.forClass(Handler.class);
        verify(replyConsumer).handler(handler.capture());
        Message<Object> message = mock(Message.class);
        when(message.body()).thenReturn(DispatchEnvelope.of(result));
        handler.getValue().handle(message);
    }

    private static List<String> logsDuring(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(CronJobDispatcher.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private void verifyNoTerminalWrite() {
        verify(repository, never()).completeExecution(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("with nothing dispatched it completes at once and arms no timer")
    void idle() {
        assertTrue(stop().succeeded());
        assertTrue(deadlines.isEmpty());
    }

    @Test
    @DisplayName("ownership already released before the stop causes no wait")
    void settledBeforeStop() {
        dispatchToEventBus();
        timeOut();
        reply();
        release.complete();

        assertTrue(stop().succeeded());
        assertTrue(deadlines.isEmpty());
    }

    @Test
    @DisplayName("waits for a held raw reply and then for its release")
    void heldReply() {
        dispatchToEventBus();

        Future<Void> stopped = stop();
        assertFalse(stopped.isComplete());
        verify(replyConsumer, never()).unregister();
        verify(cronRepository, never()).release(JOB, id);

        reply();
        verify(cronRepository).release(JOB, id);
        assertFalse(stopped.isComplete());

        release.complete();
        assertTrue(stopped.succeeded());
        verifyDeadlineCancelled();
    }

    @Test
    @DisplayName("waits for a release that is still in flight after the execution has ended")
    void delayedRelease() {
        dispatchToEventBus();
        timeOut();
        reply();
        verify(cronRepository).release(JOB, id);

        Future<Void> stopped = stop();
        assertFalse(stopped.isComplete());

        release.complete();
        assertTrue(stopped.succeeded());
        verifyDeadlineCancelled();
    }

    @Test
    @DisplayName("waits for service work that outlives an early policy reply")
    void earlyPolicyReply() {
        dispatch(new CronTargetReference.ServiceTarget("owned-service.run"));
        ArgumentCaptor<Object> body = ArgumentCaptor.captor();
        verify(producer).write(body.capture());
        InvocationGuard guard = (InvocationGuard) ((DispatchEnvelope<?>) body.getValue())
                .metadata()
                .dispatchContext()
                .get(InvocationGuard.class.getName());
        Promise<Object> work = Promise.promise();
        guard.invoke(work::future);
        timeOut();
        reply();

        Future<Void> stopped = stop();
        assertFalse(stopped.isComplete());
        verify(cronRepository, never()).release(JOB, id);

        work.complete("done");
        verify(cronRepository).release(JOB, id);
        assertFalse(stopped.isComplete());

        release.complete();
        assertTrue(stopped.succeeded());
    }

    @Test
    @DisplayName("a reservation that was never activated is revoked and not waited for")
    void neverActivated() {
        dispatch(new CronTargetReference.ServiceTarget("owned-service.run"));

        assertTrue(stop().succeeded());
        assertTrue(deadlines.isEmpty());
        verify(cronRepository).revoke(JOB, id);
    }

    @Test
    @DisplayName("an ambiguous write stays protected until a late consumer actually replies")
    void ambiguousWrite() {
        when(producer.write(any())).thenReturn(Future.failedFuture("delivery unknown"));
        dispatchToEventBus();
        verify(producer).close();
        timeOut();
        Future<Void> stopped = stop();
        assertFalse(stopped.isComplete());
        verify(cronRepository, never()).release(JOB, id);
        reply();
        verify(cronRepository).release(JOB, id);
        release.complete();
        assertTrue(stopped.succeeded());
    }

    @Test
    @DisplayName("the deadline ends the wait without releasing, and a later stop does not wait again")
    void deadline() {
        dispatchToEventBus();

        Future<Void> stopped = stop();
        assertEquals(1, deadlines.size());
        deadlines.get(0).handle(1L);

        assertTrue(stopped.succeeded());
        verify(cronRepository, never()).release(JOB, id);
        verify(cronRepository, never()).revoke(JOB, id);
        verify(replyConsumer, never()).unregister();

        assertTrue(stop().succeeded());
        assertEquals(1, deadlines.size());

        reply();
        verify(cronRepository, times(1)).release(JOB, id);
        verifyNoTerminalWrite();
        release.complete();
    }

    @Test
    @DisplayName("a nominal reply during shutdown advances recovery and waits for the schedule write")
    void scheduledReplyWithinGrace() {
        Instant nominal = Instant.now().minusSeconds(10);
        Promise<Void> update = Promise.promise();
        when(cronRepository.updateScheduleFireTimes(eq(JOB), eq(nominal), any()))
                .thenReturn(update.future());
        dispatch(new CronTargetReference.EventBusTarget(ADDRESS), nominal);
        Future<Void> stopped = stop();
        reply();
        release.complete();
        assertFalse(stopped.isComplete());
        update.complete();
        assertTrue(stopped.succeeded());
        verify(cronRepository).updateScheduleFireTimes(eq(JOB), eq(nominal), any());
        verify(repository).completeExecution(id, JobState.SUCCEEDED, null, null, ProgressSnapshot.EMPTY);
    }

    @Test
    void overdueDrainDoesNotRecordEvenWhenTheTimerIsStillQueued() throws Exception {
        dispatchToEventBus();
        Future<Void> stopped = stop();
        Thread.sleep(CronJobDispatcher.SHUTDOWN_OWNERSHIP_WAIT_MS + 10);
        reply();
        release.complete();
        assertTrue(stopped.succeeded());
        verifyNoTerminalWrite();
        verify(cronRepository, never()).updateScheduleFireTimes(anyString(), any(), any());
    }

    @Test
    @DisplayName("a manual reply within the grace period records SUCCEEDED without changing fire times")
    void successWithinGrace() {
        dispatch(new CronTargetReference.EventBusTarget(ADDRESS), null);
        Future<Void> stopped = stop();
        verifyNoTerminalWrite();

        reply();
        verify(repository).completeExecution(id, JobState.SUCCEEDED, null, null, ProgressSnapshot.EMPTY);
        release.complete();

        assertTrue(stopped.succeeded());
        assertEquals(0, completions.get());
        verify(cronRepository, never()).updateScheduleFireTimes(anyString(), any(), any());
    }

    @Test
    @DisplayName("a failed reply within the grace period records FAILED with its message and type")
    void failureWithinGrace() {
        dispatchToEventBus();
        Future<Void> stopped = stop();

        reply(Result.failure(new IllegalArgumentException("boom")));
        verify(repository)
                .completeExecution(
                        id, JobState.FAILED, "boom", IllegalArgumentException.class.getName(), ProgressSnapshot.EMPTY);
        release.complete();

        assertTrue(stopped.succeeded());
        assertEquals(0, completions.get());
    }

    @Test
    @DisplayName("a confirmed release does not end the wait while the terminal write is pending")
    void waitsForTerminalWrite() {
        Promise<Optional<JobExecution>> write = Promise.promise();
        when(repository.completeExecution(any(), any(), any(), any(), any())).thenReturn(write.future());
        release.complete();
        dispatchToEventBus();
        Future<Void> stopped = stop();

        reply();
        verify(cronRepository).release(JOB, id);
        assertFalse(stopped.isComplete());

        write.complete(Optional.empty());
        assertTrue(stopped.succeeded());
        verifyDeadlineCancelled();
    }

    @Test
    @DisplayName("a terminal write that never settles is bounded by the shared deadline")
    void terminalWriteBounded() {
        when(repository.completeExecution(any(), any(), any(), any(), any()))
                .thenReturn(Promise.<Optional<JobExecution>>promise().future());
        release.complete();
        dispatchToEventBus();
        Future<Void> stopped = stop();
        reply();
        assertFalse(stopped.isComplete());

        assertEquals(1, deadlines.size());
        List<String> logged = logsDuring(() -> deadlines.get(0).handle(1L));
        assertTrue(stopped.succeeded());
        assertTrue(logged.stream().anyMatch(message -> message.contains("was confirmed")));
        assertFalse(logged.stream().anyMatch(message -> message.contains("may remain blocked")));
    }

    @Test
    @DisplayName("a terminal write that fails ends the wait")
    void terminalWriteFails() {
        when(repository.completeExecution(any(), any(), any(), any(), any()))
                .thenReturn(Future.failedFuture("unavailable"));
        release.complete();
        dispatchToEventBus();
        Future<Void> stopped = stop();

        reply();
        assertTrue(stopped.succeeded());
    }

    @Test
    @DisplayName("a terminal write that throws is contained and ends the wait")
    void terminalWriteThrows() {
        when(repository.completeExecution(any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("pool closed"));
        release.complete();
        dispatchToEventBus();
        Future<Void> stopped = stop();

        reply();
        assertTrue(stopped.succeeded());
        assertEquals(0, completions.get());
    }

    @Test
    @DisplayName("a duplicate reply records and releases once")
    void duplicateReply() {
        dispatchToEventBus();
        Future<Void> stopped = stop();

        reply();
        reply(Result.failure(new IllegalStateException("second")));
        release.complete();

        assertTrue(stopped.succeeded());
        verify(repository, times(1)).completeExecution(any(), any(), any(), any(), any());
        verify(cronRepository, times(1)).release(JOB, id);
        assertEquals(0, completions.get());
    }

    @Test
    @DisplayName("a reply handled before the stop is not recorded again")
    @ExtendWith(VertxExtension.class)
    void replyBeforeStop(Vertx runtime) throws Exception {
        dispatchToEventBus();
        Promise<Void> delivered = Promise.promise();
        ((ContextInternal) runtime.getOrCreateContext()).duplicate().runOnContext(ignored -> {
            try {
                reply();
                delivered.complete();
            } catch (Throwable failure) {
                delivered.fail(failure);
            }
        });
        delivered.future().toCompletionStage().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        release.complete();

        assertTrue(stop().succeeded());
        reply();

        verify(repository, times(1)).completeExecution(any(), any(), any(), any(), any());
        assertEquals(1, completions.get());
    }

    @Test
    @DisplayName("a reply that lost to the execution timeout stays unrecorded, also during a stop")
    void timedOutReplyDuringGrace() {
        dispatchToEventBus();
        timeOut();
        Future<Void> stopped = stop();

        reply();
        release.complete();

        assertTrue(stopped.succeeded());
        verify(repository)
                .completeExecution(
                        eq(id), eq(JobState.ABANDONED), anyString(), anyString(), any(ProgressSnapshot.class));
        verify(repository, times(1)).completeExecution(any(), any(), any(), any(), any());
        assertEquals(1, completions.get());
    }

    @Test
    @DisplayName("a no-handler rejection within the grace period records FAILED")
    void noHandlersWithinGrace() {
        Promise<Void> write = Promise.promise();
        when(producer.write(any())).thenReturn(write.future());
        dispatchToEventBus();
        Future<Void> stopped = stop();

        write.fail(new ReplyException(ReplyFailure.NO_HANDLERS, "no handlers"));
        verify(repository)
                .completeExecution(
                        eq(id),
                        eq(JobState.FAILED),
                        eq("No local cron handler"),
                        eq(IllegalStateException.class.getName()),
                        any(ProgressSnapshot.class));
        release.complete();

        assertTrue(stopped.succeeded());
        assertEquals(0, completions.get());
    }

    @Test
    @DisplayName("without a reply nothing is recorded or released")
    void noReply() {
        dispatchToEventBus();
        Future<Void> stopped = stop();

        List<String> logged = logsDuring(() -> deadlines.get(0).handle(1L));

        assertTrue(logged.stream().anyMatch(message -> message.contains("SINGLE_INSTANCE jobs may remain blocked")));
        assertTrue(stopped.succeeded());
        verifyNoTerminalWrite();
        verify(cronRepository, never()).release(JOB, id);
        assertEquals(0, completions.get());
    }

    @Test
    @DisplayName("a timeout with work outstanding logs that the job may remain blocked")
    void timeoutLogsPossibleBlock() {
        dispatchToEventBus();

        assertTrue(logsDuring(this::timeOut).stream()
                .anyMatch(message -> message.startsWith("SINGLE_INSTANCE cron job '" + JOB + "' may remain blocked")));
        verify(repository).completeExecution(eq(id), eq(JobState.ABANDONED), any(), any(), any());
        verify(repository, never()).completeExecution(eq(id), eq(JobState.SUCCEEDED), isNull(), isNull(), any());
    }
}
