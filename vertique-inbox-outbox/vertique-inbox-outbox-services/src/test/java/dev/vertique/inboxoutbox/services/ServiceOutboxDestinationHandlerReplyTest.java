// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.inboxoutbox.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.context.DurableContextPropagator;
import dev.vertique.core.eventbus.Result;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxDeliveryMetadata;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.OutboxOutcome;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.inboxoutbox.OutboxPermanentFailure;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.inboxoutbox.OutboxRelayControl;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.TransactionalMessageContext;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceRequestSender;
import dev.vertique.services.ServiceTargetResolver;
import dev.vertique.services.dispatch.ServiceMethodMeta;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamMeta;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ServiceOutboxDestinationHandlerReplyTest {
    static class PermanentProblem extends RuntimeException implements OutboxPermanentFailure {}

    ServiceTargetResolver resolver = mock(ServiceTargetResolver.class);
    ServiceRequestSender sender = mock(ServiceRequestSender.class);
    DurableContextPropagator propagator = mock(DurableContextPropagator.class);
    DispatchEnvelopeBuilder builder = mock(DispatchEnvelopeBuilder.class);
    ServiceMethodMeta meta = mock(ServiceMethodMeta.class);
    ResolvedServiceTarget target =
            new ResolvedServiceTarget("test.target", null, "test", "target", "op", meta, "test/target/op");
    OutboxOutcomeConsumer consumer = mock(OutboxOutcomeConsumer.class);

    ServiceOutboxDestinationHandler handler(Optional<OutboxOutcomeConsumer> c) {
        when(resolver.resolve("test.target")).thenReturn(target);
        return new ServiceOutboxDestinationHandler(resolver, sender, propagator, builder, c);
    }

    OutboxEnvelope row(int attempt, boolean handle, boolean later) {
        return row(attempt, handle, later, new OutboxRelayControl(42, UUID.randomUUID(), "event", "Order", "id", 3));
    }

    OutboxEnvelope row(int attempt, boolean handle, boolean later, OutboxRelayControl control) {
        Map<String, String> headers = new HashMap<>();

        var metadata = new OutboxMetadata(
                dev.vertique.core.context.DurableMetadata.empty(),
                new OutboxDeliveryMetadata(
                        Optional.of(control),
                        Optional.empty(),
                        handle ? Optional.of(new OutboxReplyControl("handle", later)) : Optional.empty()));
        return new OutboxEnvelope(
                42,
                "Order",
                "id",
                "event",
                "test.target",
                new JsonObject().put("key", "value"),
                headers,
                metadata,
                null,
                attempt,
                Instant.now());
    }

    void ready() {
        when(propagator.decodeToDispatchContext(any(), any(), any())).thenReturn(Map.of("context", "value"));
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.success("reply")));
    }

    @Test
    void replyHandleReachesTargetOnlyViaContext() {
        ready();
        when(consumer.onOutcome(any())).thenReturn(Future.succeededFuture());
        handler(Optional.of(consumer)).publish(row(0, true, false));
        var capture = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(builder).build(any(), capture.capture(), any());
        var context = (TransactionalMessageContext) capture.getValue().get(TransactionalMessageContext.class.getName());
        assertEquals("handle", context.replyHandle());
        assertFalse(context.headers().containsValue("handle"));
    }

    @Test
    void successReturnsOnlyAfterTheConsumerRecordedIt() {
        ready();
        Promise<Void> recorded = Promise.promise();
        when(consumer.onOutcome(any())).thenReturn(recorded.future());
        var h = handler(Optional.of(consumer));
        var result = h.publish(row(1, true, false));
        assertFalse(result.isComplete());
        var capture = org.mockito.ArgumentCaptor.forClass(OutboxOutcome.class);
        verify(consumer).onOutcome(capture.capture());
        var outcome = assertInstanceOf(OutboxOutcome.Success.class, capture.getValue());
        assertEquals(42, outcome.entryId());
        assertEquals("test.target", outcome.destination());
        assertEquals("handle", outcome.handle());
        assertEquals(2, outcome.attempts());
        assertEquals("reply", outcome.value());
        assertEquals("value", outcome.dispatchContext().get("context"));
        recorded.complete();
        assertInstanceOf(OutboxPublishResult.Success.class, result.result());
        when(consumer.onOutcome(any())).thenReturn(Future.failedFuture("record failed"));
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(0, true, false)).result());
        reset(consumer);
        assertInstanceOf(
                OutboxPublishResult.Success.class, h.publish(row(0, true, true)).result());
        verify(consumer, never()).onOutcome(any());
    }

    @Test
    void finalFailureIsForwardedAndItsResultStands() {
        when(consumer.onOutcome(any())).thenReturn(Future.succeededFuture(), Future.failedFuture("failed"));
        when(propagator.decodeToDispatchContext(any(), any(), any())).thenReturn(Map.of());
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.failure(new RuntimeException("bad"))));
        var h = handler(Optional.of(consumer));
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(1, true, false)).result());
        verify(consumer, never()).onOutcome(any());
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(2, true, false)).result());
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(2, true, true)).result());
        var capture = org.mockito.ArgumentCaptor.forClass(OutboxOutcome.class);
        verify(consumer, times(2)).onOutcome(capture.capture());
        for (var forwarded : capture.getAllValues()) {
            var failure = assertInstanceOf(OutboxOutcome.Failure.class, forwarded);
            assertEquals(OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED, failure.kind());
            assertEquals(3, failure.attempts());
        }
        reset(consumer);
        when(consumer.onOutcome(any())).thenReturn(Future.succeededFuture());
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.failure(new PermanentProblem())));
        assertInstanceOf(
                OutboxPublishResult.PermanentFailure.class,
                h.publish(row(0, true, false)).result());
        verify(consumer).onOutcome(capture.capture());
        assertEquals(OutboxOutcome.Failure.Kind.PERMANENT, ((OutboxOutcome.Failure) capture.getValue()).kind());
        assertEquals(1, capture.getValue().attempts());
        reset(consumer);
        when(consumer.onOutcome(any())).thenReturn(Future.succeededFuture());
        when(meta.payloadType()).thenAnswer(ignored -> UUID.class);
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(2, true, false)).result());
        verify(consumer).onOutcome(capture.capture());
        assertEquals(Map.of(), capture.getValue().dispatchContext());
        assertEquals(OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED, ((OutboxOutcome.Failure) capture.getValue()).kind());
        assertEquals(3, capture.getValue().attempts());
        reset(consumer);
        when(consumer.onOutcome(any())).thenReturn(Future.succeededFuture());
        when(meta.payloadType()).thenReturn(null);
        when(propagator.decodeToDispatchContext(any(), any(), any()))
                .thenThrow(new IllegalStateException("bad context"));
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(2, true, false)).result());
        verify(consumer).onOutcome(capture.capture());
        assertEquals(Map.of(), capture.getValue().dispatchContext());
        assertEquals(OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED, ((OutboxOutcome.Failure) capture.getValue()).kind());
        assertEquals(3, capture.getValue().attempts());
        reset(consumer);
        when(consumer.onOutcome(any())).thenReturn(Future.succeededFuture());
        when(meta.oneWay()).thenReturn(true);
        assertInstanceOf(
                OutboxPublishResult.PermanentFailure.class,
                h.publish(row(0, true, false)).result());
        verify(consumer).onOutcome(capture.capture());
        assertEquals(OutboxOutcome.Failure.Kind.PERMANENT, ((OutboxOutcome.Failure) capture.getValue()).kind());
        assertEquals(1, capture.getValue().attempts());
    }

    @Test
    void failedConsumerCannotChangeAServiceFailureDisposition() {
        ready();
        when(consumer.onOutcome(any())).thenReturn(Future.failedFuture("unavailable"));
        var h = handler(Optional.of(consumer));
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.failure(new PermanentProblem())));
        assertInstanceOf(
                OutboxPublishResult.PermanentFailure.class,
                h.publish(row(0, true, false)).result());
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.failure(new RuntimeException("bad"))));
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(2, true, false)).result());
        var capture = org.mockito.ArgumentCaptor.forClass(OutboxOutcome.class);
        verify(consumer, times(2)).onOutcome(capture.capture());
        var permanent = assertInstanceOf(
                OutboxOutcome.Failure.class, capture.getAllValues().get(0));
        assertEquals(OutboxOutcome.Failure.Kind.PERMANENT, permanent.kind());
        assertEquals(1, permanent.attempts());
        var retryable = assertInstanceOf(
                OutboxOutcome.Failure.class, capture.getAllValues().get(1));
        assertEquals(OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED, retryable.kind());
        assertEquals(3, retryable.attempts());
    }

    @Test
    void failedSendFutureOnLastAttemptIsForwarded() {
        ready();
        when(consumer.onOutcome(any())).thenReturn(Future.succeededFuture());
        when(sender.send(any(), any())).thenReturn(Future.failedFuture("unavailable"));
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                handler(Optional.of(consumer)).publish(row(2, true, false)).result());
        var capture = org.mockito.ArgumentCaptor.forClass(OutboxOutcome.class);
        verify(consumer).onOutcome(capture.capture());
        var failure = assertInstanceOf(OutboxOutcome.Failure.class, capture.getValue());
        assertEquals(OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED, failure.kind());
        assertEquals(3, failure.attempts());
    }

    @Test
    void decodeFailureBeforeLastAttemptDoesNotForward() {
        when(meta.payloadType()).thenAnswer(ignored -> UUID.class);
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                handler(Optional.of(consumer)).publish(row(1, true, false)).result());
        verify(consumer, never()).onOutcome(any());
        verifyNoInteractions(sender);
    }

    @Test
    void handlerNeverReadsTheWait() {
        when(propagator.decodeToDispatchContext(any(), any(), any())).thenReturn(Map.of());
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.success(null)));
        when(consumer.onOutcome(any())).thenReturn(Future.succeededFuture());
        assertInstanceOf(
                OutboxPublishResult.Success.class,
                handler(Optional.of(consumer)).publish(row(0, true, false)).result());
        verify(sender).send(any(), any());
        verify(consumer, never()).awaits(any());
    }

    @Test
    void replyFailuresKeepTheirOriginalMessage() {
        String detail = "service-failure-detail-77";
        ready();
        var h = handler(Optional.of(consumer));

        when(sender.send(any(), any()))
                .thenReturn(Future.succeededFuture(Result.failure(new IllegalStateException(detail))));
        var serviceFailure = assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(0, true, false)).result());
        assertEquals(detail, serviceFailure.message());
        assertEquals(detail, serviceFailure.cause().getMessage());

        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.success("reply")));
        when(consumer.onOutcome(any())).thenReturn(Future.failedFuture(new IllegalStateException(detail)));
        var recordingFailure = assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(0, true, false)).result());
        assertEquals(detail, recordingFailure.message());
        assertEquals(detail, recordingFailure.cause().getMessage());
    }

    @Test
    void synchronousErrorsPropagateForReplyRowsAsForOrdinaryRows() {
        var h = handler(Optional.of(consumer));
        var resolverError = new AssertionError("resolver-error");
        when(resolver.resolve("test.target")).thenThrow(resolverError);
        assertSame(resolverError, assertThrows(AssertionError.class, () -> h.publish(row(0, true, false))));
        assertSame(resolverError, assertThrows(AssertionError.class, () -> h.publish(row(0, false, false))));
    }

    @Test
    void handleWithNoConsumerDefersWithNoCall() {
        assertInstanceOf(
                OutboxPublishResult.Unresolvable.class,
                handler(Optional.empty()).publish(row(0, true, false)).result());
        verifyNoInteractions(sender);
    }

    @Test
    void rowWithNoHandleNeverReachesTheConsumer() {
        when(propagator.decodeToDispatchContext(any(), any(), any())).thenReturn(Map.of());
        when(sender.send(any(), any()))
                .thenReturn(
                        Future.succeededFuture(Result.success(null)),
                        Future.succeededFuture(Result.failure(new RuntimeException("bad"))));
        var h = handler(Optional.of(consumer));
        assertInstanceOf(
                OutboxPublishResult.Success.class,
                h.publish(row(0, false, false)).result());
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(2, false, false)).result());
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.failure(new PermanentProblem())));
        assertInstanceOf(
                OutboxPublishResult.PermanentFailure.class,
                h.publish(row(0, false, false)).result());
        when(meta.oneWay()).thenReturn(true);
        assertInstanceOf(
                OutboxPublishResult.PermanentFailure.class,
                h.publish(row(0, false, false)).result());
        when(meta.oneWay()).thenReturn(false);
        when(meta.payloadType()).thenAnswer(ignored -> UUID.class);
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(2, false, false)).result());
        when(meta.payloadType()).thenReturn(null);
        when(propagator.decodeToDispatchContext(any(), any(), any()))
                .thenThrow(new IllegalStateException("bad context"));
        assertInstanceOf(
                OutboxPublishResult.RetryableFailure.class,
                h.publish(row(2, false, false)).result());
        when(resolver.resolve("test.target")).thenThrow(new IllegalArgumentException("missing"));
        assertInstanceOf(
                OutboxPublishResult.Unresolvable.class,
                h.publish(row(0, false, false)).result());
        verifyNoInteractions(consumer);
    }

    static final Instant EXPIRY = Instant.parse("2030-01-01T00:00:00Z");

    OutboxRelayControl expiring(UUID carrierId) {
        return new OutboxRelayControl(42, carrierId, "event", "Order", "id", 3, EXPIRY);
    }

    void declaresDeadline() {
        when(meta.handlerParams())
                .thenReturn(List.of(new ParamMeta(
                        "deadline",
                        ParamSource.DISPATCH_CONTEXT,
                        DispatchDeadline.class,
                        DispatchDeadline.class.getName())));
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> sentContext() {
        var capture = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(builder).build(any(), capture.capture(), any());
        return capture.getValue();
    }

    @Test
    void expiringReplyRowWhoseTargetDoesNotDeclareTheDeadlineIsUnresolvable() {
        var h = handler(Optional.of(consumer));
        var result = h.publish(row(0, true, false, expiring(UUID.randomUUID())));
        assertInstanceOf(OutboxPublishResult.Unresolvable.class, result.result());
        verifyNoInteractions(sender);
    }

    @Test
    void conflictingPropagatedDeadlineIsUnresolvableAndNeverSent() {
        declaresDeadline();
        UUID carrier = UUID.randomUUID();
        when(propagator.decodeToDispatchContext(any(), any(), any()))
                .thenReturn(
                        Map.of(DispatchDeadline.class.getName(), new DispatchDeadline(EXPIRY.plusSeconds(1), carrier)));
        var result = handler(Optional.of(consumer)).publish(row(0, false, false, expiring(carrier)));
        assertInstanceOf(OutboxPublishResult.Unresolvable.class, result.result());
        verifyNoInteractions(sender);
    }

    @Test
    void expiringRowWithoutACarrierIsUnresolvable() {
        declaresDeadline();
        var control = new OutboxRelayControl(42, null, "event", "Order", "id", 3, EXPIRY);
        var result = handler(Optional.of(consumer)).publish(row(0, false, false, control));
        assertInstanceOf(OutboxPublishResult.Unresolvable.class, result.result());
        verifyNoInteractions(sender);
    }

    @Test
    void propagatedDeadlineOnARowWithoutExpiryIsRemoved() {
        declaresDeadline();
        UUID carrier = UUID.randomUUID();
        when(propagator.decodeToDispatchContext(any(), any(), any()))
                .thenReturn(Map.of(DispatchDeadline.class.getName(), new DispatchDeadline(EXPIRY, carrier)));
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.success(null)));
        var result = handler(Optional.of(consumer)).publish(row(0, false, false));
        assertInstanceOf(OutboxPublishResult.Success.class, result.result());
        assertFalse(sentContext().containsKey(DispatchDeadline.class.getName()));
    }

    @Test
    void declaringTargetReceivesTheDeadlineOfTheRelayControl() {
        declaresDeadline();
        UUID carrier = UUID.randomUUID();
        when(propagator.decodeToDispatchContext(any(), any(), any())).thenReturn(Map.of());
        when(sender.send(any(), any())).thenReturn(Future.succeededFuture(Result.success(null)));
        var result = handler(Optional.of(consumer)).publish(row(0, false, false, expiring(carrier)));
        assertInstanceOf(OutboxPublishResult.Success.class, result.result());
        assertEquals(new DispatchDeadline(EXPIRY, carrier), sentContext().get(DispatchDeadline.class.getName()));
    }
}
