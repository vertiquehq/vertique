// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.eventbus.Result;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobContext;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.eventbus.MessageProducer;
import io.vertx.core.internal.ContextInternal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

/**
 * Test fixture that runs a real {@link CronJobDispatcher} against a mocked event bus and manually fired timers. No
 * timer elapses by itself: a test fires the timers armed with a given delay, whether they were armed as one-shot or
 * periodic.
 */
final class CronDispatchFixture {

    static final String ADDRESS = "timeout.proof.address";

    private record ArmedTimer(long delay, boolean periodic, Handler<Long> handler) {}

    private final Map<Long, ArmedTimer> timers = new LinkedHashMap<>();
    private final Map<UUID, MessageConsumer<Object>> replyConsumers = new HashMap<>();
    private long nextTimerId;

    final JobRepository repository = mock(JobRepository.class);
    final CronRepository cronRepository = mock(CronRepository.class);
    final EventBusClient client = mock(EventBusClient.class);
    final MessageProducer<Object> producer;
    final CronJobDispatcher dispatcher;

    private final Vertx runtime;
    private final EventBus eventBus;

    /**
     * @param runtime a real Vert.x, used only to deliver replies on a duplicated context
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    CronDispatchFixture(Vertx runtime, long globalTimeoutMs, long progressFlushIntervalMs) {
        this.runtime = runtime;
        Vertx vertx = mock(Vertx.class);
        eventBus = mock(EventBus.class);
        when(vertx.eventBus()).thenReturn(eventBus);
        when(eventBus.consumer(anyString(), any(Handler.class)))
                .thenAnswer(call -> (MessageConsumer) mock(MessageConsumer.class));
        producer = mock(MessageProducer.class);
        when(eventBus.sender(eq(ADDRESS), any(DeliveryOptions.class))).thenReturn((MessageProducer) producer);
        when(producer.write(any())).thenReturn(Future.succeededFuture());
        when(vertx.setTimer(anyLong(), any())).thenAnswer(call -> arm(call.getArgument(0), false, call.getArgument(1)));
        when(vertx.setPeriodic(anyLong(), any()))
                .thenAnswer(call -> arm(call.getArgument(0), true, call.getArgument(1)));
        when(vertx.setPeriodic(anyLong(), anyLong(), any()))
                .thenAnswer(call -> arm(call.getArgument(1), true, call.getArgument(2)));
        when(vertx.cancelTimer(anyLong())).thenAnswer(call -> timers.remove(call.<Long>getArgument(0)) != null);

        when(repository.completeExecution(any(), any(), any(), any(), any()))
                .thenReturn(Future.succeededFuture(Optional.empty()));
        when(repository.saveLogs(any(), any())).thenReturn(Future.succeededFuture());
        when(repository.heartbeat(any(), any())).thenReturn(Future.succeededFuture());
        when(cronRepository.activate(anyString(), any())).thenReturn(Future.succeededFuture(true));
        when(cronRepository.release(anyString(), any())).thenReturn(Future.succeededFuture());
        when(cronRepository.revoke(anyString(), any())).thenReturn(Future.succeededFuture());
        when(cronRepository.updateScheduleFireTimes(anyString(), any(), any())).thenReturn(Future.succeededFuture());

        dispatcher = new CronJobDispatcher(
                vertx,
                client,
                repository,
                cronRepository,
                List.of(),
                globalTimeoutMs,
                progressFlushIntervalMs,
                "test-node",
                DispatchEnvelopeBuilder.forTesting());
    }

    private long arm(long delay, boolean periodic, Handler<Long> handler) {
        long id = ++nextTimerId;
        timers.put(id, new ArmedTimer(delay, periodic, handler));
        return id;
    }

    /** Fires, once each, the timers that are armed with {@code delay} at the time of the call. */
    void fire(long delay) {
        for (Long id : List.copyOf(timers.keySet())) {
            ArmedTimer timer = timers.get(id);
            if (timer == null || timer.delay() != delay) {
                continue;
            }
            if (!timer.periodic()) {
                timers.remove(id);
            }
            timer.handler().handle(id);
        }
    }

    boolean isArmed(long delay) {
        return timers.values().stream().anyMatch(timer -> timer.delay() == delay);
    }

    static CronJobDefinition definition(String jobId, ExecutionMode mode) {
        return new CronJobDefinition(
                jobId,
                new CronExpression("0 0 3 1 1 *"),
                new CronTargetReference.EventBusTarget(ADDRESS),
                ADDRESS,
                mode,
                ZoneId.of("UTC"),
                null,
                OverlapPolicy.SKIP,
                true,
                Map.of(),
                MisfirePolicy.SKIP);
    }

    /** Dispatches one tracked execution of {@code job} and returns it together with the context its handler holds. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    Execution dispatch(CronJobDefinition job) {
        UUID id = UUID.randomUUID();
        MessageConsumer<Object> replyConsumer = mock(MessageConsumer.class);
        replyConsumers.put(id, replyConsumer);
        when(eventBus.consumer("job.completions." + id)).thenReturn((MessageConsumer) replyConsumer);

        Instant now = Instant.now();
        JobExecution record = new JobExecution(
                id,
                job.id(),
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
        dispatcher.dispatch(job, now, record, ADDRESS, completed -> {});

        ArgumentCaptor<Object> body = ArgumentCaptor.captor();
        if (job.mode() == ExecutionMode.SINGLE_INSTANCE) {
            verify(producer, atLeastOnce()).write(body.capture());
        } else {
            verify(client, atLeastOnce()).send(eq(ADDRESS), (DispatchEnvelope<?>) body.capture());
        }
        return new Execution(id, contextOf((DispatchEnvelope<?>) body.getValue()));
    }

    private static JobContext contextOf(DispatchEnvelope<?> envelope) {
        return (JobContext) envelope.metadata().dispatchContext().get(JobContext.class.getName());
    }

    /** Delivers {@code result} as the execution's reply, on a duplicated context as the event bus would. */
    @SuppressWarnings("unchecked")
    void reply(Execution execution, Result<?> result) throws Exception {
        ArgumentCaptor<Handler<Message<Object>>> handler = ArgumentCaptor.forClass(Handler.class);
        verify(replyConsumers.get(execution.id())).handler(handler.capture());
        Message<Object> message = mock(Message.class);
        when(message.body()).thenReturn(DispatchEnvelope.of(result));
        Promise<Void> delivered = Promise.promise();
        ((ContextInternal) runtime.getOrCreateContext()).duplicate().runOnContext(ignored -> {
            try {
                handler.getValue().handle(message);
                delivered.complete();
            } catch (Throwable failure) {
                delivered.fail(failure);
            }
        });
        delivered.future().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    static List<String> warningsDuring(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(CronJobDispatcher.class.getPackageName());
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    record Execution(UUID id, JobContext context) {}
}
