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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobExecution;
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
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Proofs for the bounded wait of {@link CronJobDispatcher#shutdown()} on single-instance ownership. Store answers are
 * promises the test settles and the deadline timer is captured, so nothing waits on a clock.
 */
@DisplayName("CronJobDispatcher shutdown")
class CronJobDispatcherShutdownTest {

    private static final String JOB = "owned-job";
    private static final String ADDRESS = "owned.address";
    private static final long EXECUTION_TIMEOUT_MS = 60_000L;
    private static final long DEADLINE_TIMER = 99L;

    private final UUID id = UUID.randomUUID();
    private final List<Handler<Long>> timeouts = new ArrayList<>();
    private final List<Handler<Long>> deadlines = new ArrayList<>();
    private final Promise<Void> release = Promise.promise();

    private Vertx vertx;
    private CronRepository cronRepository;
    private MessageProducer<Object> producer;
    private MessageConsumer<Object> replyConsumer;
    private CronJobDispatcher dispatcher;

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
            if (delay == EXECUTION_TIMEOUT_MS) {
                timeouts.add(call.getArgument(1));
                return 1L;
            }
            assertEquals(CronJobDispatcher.SHUTDOWN_OWNERSHIP_WAIT_MS, delay);
            deadlines.add(call.getArgument(1));
            return DEADLINE_TIMER;
        });

        cronRepository = mock(CronRepository.class);
        when(cronRepository.activate(JOB, id)).thenReturn(Future.succeededFuture(true));
        when(cronRepository.release(JOB, id)).thenReturn(release.future());
        when(cronRepository.revoke(JOB, id)).thenReturn(Future.succeededFuture());
        when(cronRepository.updateScheduleFireTimes(anyString(), any(), any())).thenReturn(Future.succeededFuture());
        JobRepository repository = mock(JobRepository.class);
        when(repository.completeExecution(any(), any(), any(), any(), any()))
                .thenReturn(Future.succeededFuture(Optional.empty()));
        when(repository.saveLogs(any(), any())).thenReturn(Future.succeededFuture());

        dispatcher = new CronJobDispatcher(
                vertx,
                mock(EventBusClient.class),
                repository,
                cronRepository,
                List.of(),
                EXECUTION_TIMEOUT_MS,
                0L,
                "test-node",
                DispatchEnvelopeBuilder.forTesting());
    }

    private void dispatch(CronTargetReference target) {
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
                now,
                null,
                now,
                null,
                null,
                null,
                ProgressSnapshot.EMPTY,
                Map.of(),
                Map.of(),
                null);
        dispatcher.dispatch(job, now, execution, ADDRESS, completed -> {});
        ArgumentCaptor<DeliveryOptions> delivery = ArgumentCaptor.captor();
        verify(vertx.eventBus()).sender(eq(ADDRESS), delivery.capture());
        assertTrue(delivery.getValue().isLocalOnly());
        assertEquals("dispatch.envelope", delivery.getValue().getCodecName());
        verify(producer).write(any());
    }

    /** Ends the execution by its timeout, which leaves ownership outstanding and makes a later reply a late one. */
    private void timeOut() {
        timeouts.get(0).handle(1L);
    }

    private void dispatchToEventBus() {
        dispatch(new CronTargetReference.EventBusTarget(ADDRESS));
    }

    @SuppressWarnings("unchecked")
    private void reply() {
        ArgumentCaptor<Handler<Message<Object>>> handler = ArgumentCaptor.forClass(Handler.class);
        verify(replyConsumer).handler(handler.capture());
        Message<Object> message = mock(Message.class);
        when(message.body()).thenReturn(DispatchEnvelope.of("done"));
        handler.getValue().handle(message);
    }

    @Test
    @DisplayName("with nothing dispatched it completes at once and arms no timer")
    void idle() {
        assertTrue(dispatcher.shutdown().succeeded());
        assertTrue(deadlines.isEmpty());
    }

    @Test
    @DisplayName("ownership already released before the stop causes no wait")
    void settledBeforeStop() {
        dispatchToEventBus();
        timeOut();
        reply();
        release.complete();

        assertTrue(dispatcher.shutdown().succeeded());
        assertTrue(deadlines.isEmpty());
    }

    @Test
    @DisplayName("waits for a held raw reply and then for its release")
    void heldReply() {
        dispatchToEventBus();

        Future<Void> stopped = dispatcher.shutdown();
        assertFalse(stopped.isComplete());
        verify(replyConsumer, never()).unregister();
        verify(cronRepository, never()).release(JOB, id);

        reply();
        verify(cronRepository).release(JOB, id);
        assertFalse(stopped.isComplete());

        release.complete();
        assertTrue(stopped.succeeded());
        verify(vertx).cancelTimer(DEADLINE_TIMER);
    }

    @Test
    @DisplayName("waits for a release that is still in flight after the execution has ended")
    void delayedRelease() {
        dispatchToEventBus();
        timeOut();
        reply();
        verify(cronRepository).release(JOB, id);

        Future<Void> stopped = dispatcher.shutdown();
        assertFalse(stopped.isComplete());

        release.complete();
        assertTrue(stopped.succeeded());
        verify(vertx).cancelTimer(DEADLINE_TIMER);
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

        Future<Void> stopped = dispatcher.shutdown();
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

        assertTrue(dispatcher.shutdown().succeeded());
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
        Future<Void> stopped = dispatcher.shutdown();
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

        Future<Void> stopped = dispatcher.shutdown();
        assertEquals(1, deadlines.size());
        deadlines.get(0).handle(1L);

        assertTrue(stopped.succeeded());
        verify(cronRepository, never()).release(JOB, id);
        verify(cronRepository, never()).revoke(JOB, id);
        verify(replyConsumer, never()).unregister();

        assertTrue(dispatcher.shutdown().succeeded());
        assertEquals(1, deadlines.size());

        reply();
        verify(cronRepository, times(1)).release(JOB, id);
        release.complete();
    }
}
