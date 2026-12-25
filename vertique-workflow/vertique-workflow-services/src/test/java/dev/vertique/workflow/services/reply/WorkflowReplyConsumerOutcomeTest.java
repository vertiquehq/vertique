// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.services.reply;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.context.InboundExecutionContextScope;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.inboxoutbox.OutboxOutcome;
import dev.vertique.inboxoutbox.OutboxReplies.Completion;
import dev.vertique.workflow.config.WorkflowRecordingConfig;
import dev.vertique.workflow.exception.WorkflowSignalNoMatchException;
import dev.vertique.workflow.ops.CorrelatedSignalReceipt;
import dev.vertique.workflow.ops.RelayedSignals;
import dev.vertique.workflow.ops.ReplyOutcomeObserver;
import dev.vertique.workflow.ops.ReplyOutcomeObserver.Outcome;
import dev.vertique.workflow.ops.SignalProvenance;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Which outcome the consumer reports for each way a reply or a pre-send check can find a closed wait. */
@SuppressWarnings("unchecked")
class WorkflowReplyConsumerOutcomeTest {
    private final UUID instance = UUID.randomUUID();
    private final UUID waitId = UUID.randomUUID();
    private final String handle = new ReplyHandle(instance, waitId).encode();
    private final List<Outcome> outcomes = new CopyOnWriteArrayList<>();

    private Vertx vertx;
    private RelayedSignals<SqlClient> signals;
    private WorkflowReplyConsumer consumer;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        signals = mock(RelayedSignals.class);
        Pool pool = mock(Pool.class);
        SqlConnection connection = mock(SqlConnection.class);
        when(pool.withTransaction(any(Function.class)))
                .thenAnswer(call -> ((Function<SqlConnection, Future<Object>>) call.getArgument(0)).apply(connection));
        InboundExecutionContextScope scope = mock(InboundExecutionContextScope.class);
        ContextHolder.Scope binding = mock(ContextHolder.Scope.class);
        when(scope.installDispatch(any(), any())).thenReturn(binding);
        ReplyOutcomeObserver observer = outcomes::add;
        consumer = new WorkflowReplyConsumer(
                () -> signals,
                pool,
                vertx,
                scope,
                Set.of(observer),
                mock(ContextHolder.class),
                WorkflowRecordingConfig.defaults());
        when(signals.recordLateReply(any(), any(), anyBoolean(), any(), any())).thenReturn(Future.succeededFuture());
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().await(10, TimeUnit.SECONDS);
    }

    @Test
    void theSendCheckOfAClosedWaitIsStaleAndWritesNothing() throws Exception {
        when(signals.waitOpen(any(), eq(waitId), any())).thenReturn(Future.succeededFuture(false));

        assertThat(consumer.awaits(handle).await(10, TimeUnit.SECONDS)).isFalse();

        assertThat(outcomes).containsExactly(Outcome.STALE);
        verify(signals, never()).recordLateReply(any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void aRelayedReplyWithoutAnOpenWaitIsLateAndNotedWithItsOutcome() throws Exception {
        when(signals.signalWait(any(), any(), any(), any(), any())).thenReturn(noMatch());
        when(signals.failWait(any(), any(), any(), any(), any())).thenReturn(noMatch());

        consumer.onOutcome(new OutboxOutcome.Success(1L, "inventory", handle, Map.of(), 1, "value"))
                .await(10, TimeUnit.SECONDS);
        consumer.onOutcome(new OutboxOutcome.Failure(
                        2L, "inventory", handle, Map.of(), 2, OutboxOutcome.Failure.Kind.PERMANENT))
                .await(10, TimeUnit.SECONDS);

        assertThat(outcomes).containsExactly(Outcome.LATE, Outcome.LATE);
        verify(signals).recordLateReply(eq(new WorkflowInstanceId(instance)), eq(waitId), eq(false), any(), any());
        verify(signals).recordLateReply(eq(new WorkflowInstanceId(instance)), eq(waitId), eq(true), any(), any());
    }

    @Test
    void aCompletionWithoutAnOpenWaitIsLateAndStillAnswersStale() throws Exception {
        when(signals.signalWait(any(), any(), any(), any(), any())).thenReturn(noMatch());
        when(signals.failWait(any(), any(), any(), any(), any())).thenReturn(noMatch());

        assertThat(consumer.complete(handle, "value").await(10, TimeUnit.SECONDS))
                .isEqualTo(Completion.STALE);
        assertThat(consumer.fail(handle).await(10, TimeUnit.SECONDS)).isEqualTo(Completion.STALE);

        assertThat(outcomes).containsExactly(Outcome.LATE, Outcome.LATE);
        verify(signals).recordLateReply(any(), eq(waitId), eq(false), eq(SignalProvenance.completed()), any());
        verify(signals).recordLateReply(any(), eq(waitId), eq(true), eq(SignalProvenance.completed()), any());
    }

    @Test
    void theOppositeOutcomeOfARecordedReplyIsLateAndTheSameOneIsADuplicate() throws Exception {
        when(signals.signalWait(any(), any(), any(), any(), any()))
                .thenReturn(Future.succeededFuture(
                        new CorrelatedSignalReceipt(CorrelatedSignalReceipt.Outcome.DUPLICATE, null)));
        when(signals.failWait(any(), any(), any(), any(), any()))
                .thenReturn(Future.succeededFuture(
                        new CorrelatedSignalReceipt(CorrelatedSignalReceipt.Outcome.DUPLICATE, null)));
        when(signals.recordedOutcomeName(any(), eq(waitId), any()))
                .thenReturn(Future.succeededFuture(
                        Optional.of(dev.vertique.workflow.plan.ReplySignals.failureName("step"))));

        assertThat(consumer.complete(handle, "value").await(10, TimeUnit.SECONDS))
                .isEqualTo(Completion.STALE);
        assertThat(consumer.fail(handle).await(10, TimeUnit.SECONDS)).isEqualTo(Completion.DUPLICATE);

        assertThat(outcomes).containsExactly(Outcome.LATE, Outcome.DUPLICATE);
        verify(signals).recordLateReply(any(), eq(waitId), eq(false), any(), any());
    }

    private static <T> Future<T> noMatch() {
        return Future.failedFuture(new WorkflowSignalNoMatchException("vertique.reply.", "vertique.reply."));
    }
}
