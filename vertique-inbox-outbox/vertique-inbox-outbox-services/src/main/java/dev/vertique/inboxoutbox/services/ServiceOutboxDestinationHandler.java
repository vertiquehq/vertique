// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.services;

import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.context.DurableContextPropagator;
import dev.vertique.core.context.DeferredExecutionOrigin;
import dev.vertique.core.context.DurableCarrierDescriptor;
import dev.vertique.core.context.DurableTarget;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.Result;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxOutcome;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.inboxoutbox.OutboxPermanentFailure;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.inboxoutbox.OutboxRelayControl;
import dev.vertique.inboxoutbox.PayloadCodec;
import dev.vertique.inboxoutbox.TransactionalMessageContext;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceRequestSender;
import dev.vertique.services.ServiceTargetResolver;
import dev.vertique.services.dispatch.ServiceMethodMeta;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link OutboxDestinationHandler} implementation for {@link DestinationType#SERVICE} outbox
 * entries.
 *
 * <p>At relay time this handler resolves the stable target id stored in the outbox row back to a
 * live event bus address via {@link ServiceTargetResolver}, then forwards the payload to the
 * service handler through {@link ServiceRequestSender}.
 *
 * <p>Before constructing the outgoing {@link DispatchEnvelope} the handler decodes the outbox
 * headers into an FQCN-keyed dispatch-context map via
 * {@link DurableContextPropagator#decodeToDispatchContext} with the {@code "outbox-service"}
 * boundary and merges the decoded values directly into the caller-override map. The
 * holder is not written: the relay runs on the verticle's deployment context (not a duplicated
 * Vert.x context), so a holder write would fail the substrate's duplicated-context guard. The
 * decoded values — including any {@code DurablePropagationMetadata} — ride alongside the
 * payload in the outgoing envelope; the receiving {@code ServiceMethodInvoker} installs them
 * into the holder via the standard {@code InboundDispatchScope} path, where the event-bus
 * consumer dispatch is already on a duplicated context.
 *
 * <p><strong>Per-row carrier reproduction.</strong> The decode
 * above threads a {@link DurableCarrierDescriptor} reproduced from the row's first-class
 * {@code carrier_id} column — never from the app-writable {@link OutboxEnvelope#metadata()} —
 * projected onto the envelope as {@link OutboxRelayControl#carrierId()}. A durable identity snapshot
 * decodes verified only when its signed carrier matches this reproduced carrier for the SAME row; a
 * snapshot signed for a different row's carrier fails closed. The target kind
 * {@value #OUTBOX_RELAY_TARGET_KIND} matches the kind {@code DefaultOutboxService} signs on the
 * produce side and the {@link DeferredExecutionOrigin#kind()} bound below.
 *
 * <p>A {@link TransactionalMessageContext} is also added to the caller-override map so service
 * handlers can inspect message metadata (entry id, event type, aggregate identity, headers)
 * without coupling to transport details.
 *
 * <p>Failure classification:
 *
 * <ul>
 *   <li>If the target id cannot be resolved, the result is {@link OutboxPublishResult#unresolvable}
 *       — the entry is held and retried after a long delay.
 *   <li>If the handler throws an {@link OutboxPermanentFailure}, the result is
 *       {@link OutboxPublishResult#permanent} — the entry moves to dead-letter immediately.
 *   <li>If the stored payload cannot be decoded to the target's payload type, or the durable
 *       propagation context cannot be decoded, the result is {@link OutboxPublishResult#retryable}
 *       — during a rolling deploy an older node can claim an entry that only a newer node can
 *       decode, and a retry lets the newer node deliver it. An entry no node can decode is still
 *       bounded by its maximum attempts.
 *   <li>All other handler failures, including transport errors, are classified as
 *       {@link OutboxPublishResult#retryable}.
 * </ul>
 *
 * <p><strong>Expiry.</strong> The relay's delivery gate checks the wait and the claim before this handler runs, so the
 * handler does not read the wait itself. For a row with an expiry, the handler passes
 * {@code DispatchDeadline(expiresAt, carrierId)}, built from the relay control only, to a target whose actual handler
 * declares exactly one such parameter. A row with an expiry and a reply handle whose target lacks the parameter is
 * unresolvable: it is not charged and not sent. A conflicting propagated copy is refused the same way.
 *
 * <p>Instances are registered via the {@code TransactionalMessagingServiceModule} Dagger module.
 */
@Singleton
public class ServiceOutboxDestinationHandler implements OutboxDestinationHandler {

    private static final String DEADLINE_UNDECLARED =
            "A call with an expiry and a reply needs a handler that declares a DispatchDeadline";
    private static final String DEADLINE_CONFLICT = "The propagated deadline contradicts the row's expiry";
    private static final String DEADLINE_UNAVAILABLE = "A call with an expiry has no carrier to bound it";

    private static final String BOUNDARY = dev.vertique.core.context.DispatchBoundary.OUTBOX_SERVICE;

    /**
     * Canonical durable-target kind for the outbox row-carrier — matches the target kind
     * {@code DefaultOutboxService} signs on the produce side and the {@code "outbox-relay"} kind
     * bound into {@link DeferredExecutionOrigin} below, so the produce/consume carrier and the
     * origin kind — and any operator {@code identity.snapshot.carriageRequirements} entry keyed on
     * this string — all agree on one canonical value.
     */
    private static final String OUTBOX_RELAY_TARGET_KIND = "outbox-relay";

    private final ServiceTargetResolver resolver;
    private final ServiceRequestSender sender;
    private final DurableContextPropagator propagator;
    private final DispatchEnvelopeBuilder envelopeBuilder;
    private final Optional<OutboxOutcomeConsumer> consumer;

    /**
     * Creates a new handler.
     *
     * @param resolver        resolver used to translate a stable target id into a runtime service target
     * @param sender          sender used to dispatch the request over the event bus
     * @param propagator      durable context propagator used to decode outbox headers into an
     *                        FQCN-keyed dispatch-context map (no holder write — see class javadoc)
     * @param envelopeBuilder shared envelope builder; the decoded dispatch-context map is merged
     *                        into the envelope's caller-override map
     */
    @Inject
    ServiceOutboxDestinationHandler(
            ServiceTargetResolver resolver,
            ServiceRequestSender sender,
            DurableContextPropagator propagator,
            DispatchEnvelopeBuilder envelopeBuilder,
            Optional<OutboxOutcomeConsumer> consumer) {
        this.resolver = resolver;
        this.sender = sender;
        this.propagator = propagator;
        this.envelopeBuilder = envelopeBuilder;
        this.consumer = consumer;
    }

    @Override
    public DestinationType destinationType() {
        return DestinationType.SERVICE;
    }

    /**
     * Declares that this node may only claim {@code SERVICE} outbox rows whose {@code destination}
     * column value is a service target id locally registered with the injected
     * {@link ServiceTargetResolver}.
     *
     * <p>The supplier delegates to {@link ServiceTargetResolver#supportedTargetIds()}, which is
     * evaluated lazily at each claim cycle so it always reflects the targets registered at the time
     * of the claim. Service targets are node-local — only the node whose resolver knows about a
     * given target id can resolve and dispatch the request — so using {@link ClaimScope#all()} here
     * would cause every relay node to compete for rows it cannot deliver.
     *
     * @return a {@link ClaimScope.Destinations} scope backed by the resolver's supported target ids
     */
    @Override
    public ClaimScope claimScope() {
        return ClaimScope.destinations(resolver::supportedTargetIds);
    }

    /**
     * Delivers the outbox envelope to the resolved service handler.
     *
     * <p>A payload or a durable propagation context that cannot be decoded does not escape as an
     * exception: it completes the returned future with a retryable failure that carries the decode
     * failure as its cause. The failure message names the target and never the payload content.
     *
     * @param outboxEnvelope the outbox entry to deliver
     * @return a {@link Future} that always completes successfully with an {@link OutboxPublishResult}
     */
    @Override
    public Future<OutboxPublishResult> publish(OutboxEnvelope outboxEnvelope) {
        ResolvedServiceTarget target;
        try {
            target = resolver.resolve(outboxEnvelope.destination());
        } catch (IllegalArgumentException e) {
            return Future.succeededFuture(
                    OutboxPublishResult.unresolvable("Unknown service target: " + outboxEnvelope.destination()));
        } catch (RuntimeException e) {
            return Future.succeededFuture(OutboxPublishResult.retryable(e.getMessage(), e));
        }

        String handle = outboxEnvelope
                .metadata()
                .delivery()
                .reply()
                .map(control -> control.handle())
                .orElse(null);
        // The relay's delivery gate has already checked the wait and the claim; a row with an expiry carries the
        // relay's own copy of it, never one read from a header.
        Instant expiresAt = outboxEnvelope
                .metadata()
                .delivery()
                .outbox()
                .map(OutboxRelayControl::expiresAt)
                .orElse(null);
        DispatchDeadline deadline = null;
        if (expiresAt != null) {
            if (takesDeadline(target.meta())) {
                deadline = deadlineOf(outboxEnvelope, expiresAt);
                if (deadline == null) {
                    return Future.succeededFuture(OutboxPublishResult.unresolvable(DEADLINE_UNAVAILABLE));
                }
            } else if (handle != null) {
                return Future.succeededFuture(OutboxPublishResult.unresolvable(DEADLINE_UNDECLARED));
            }
        }
        if (handle != null && consumer.isEmpty()) {
            return Future.succeededFuture(OutboxPublishResult.unresolvable("No outcome consumer"));
        }
        try {
            return deliver(outboxEnvelope, target, handle, deadline);
        } catch (RuntimeException e) {
            return Future.succeededFuture(OutboxPublishResult.retryable(e.getMessage(), e));
        }
    }

    /** The bounds of a row, built from the relay's control only; {@code null} when the control has no carrier. */
    private static DispatchDeadline deadlineOf(OutboxEnvelope row, Instant expiresAt) {
        UUID carrierId = row.metadata()
                .delivery()
                .outbox()
                .map(OutboxRelayControl::carrierId)
                .orElse(null);
        return carrierId == null ? null : new DispatchDeadline(expiresAt, carrierId);
    }

    /** Whether the actual handler of the operation declares exactly one injected {@link DispatchDeadline}. */
    private static boolean takesDeadline(ServiceMethodMeta meta) {
        return meta.handlerParams().stream()
                        .filter(param -> param.source() == ServiceMethodMeta.ParamSource.DISPATCH_CONTEXT
                                && param.type() == DispatchDeadline.class)
                        .count()
                == 1;
    }

    /**
     * What preparation produced: the envelope ready to send, a failure to classify, or a conflict with the row's
     * expiry that nothing may act on.
     *
     * @param context  the dispatch context an outcome carries; never holds the deadline
     * @param envelope the envelope to send, or {@code null}
     * @param failure  the classified preparation failure, or {@code null}
     * @param conflict whether the durable context contradicts the row's expiry
     */
    private record Prepared(
            Map<String, Object> context, DispatchEnvelope<?> envelope, OutboxPublishResult failure, boolean conflict) {

        static Prepared ready(Map<String, Object> context, DispatchEnvelope<?> envelope) {
            return new Prepared(context, envelope, null, false);
        }

        static Prepared failed(OutboxPublishResult failure) {
            return new Prepared(Map.of(), null, failure, false);
        }

        static Prepared conflicting() {
            return new Prepared(Map.of(), null, null, true);
        }
    }

    private Future<OutboxPublishResult> deliver(
            OutboxEnvelope outboxEnvelope, ResolvedServiceTarget target, String handle, DispatchDeadline deadline) {
        Prepared prepared = prepare(outboxEnvelope, target, handle, deadline);
        if (prepared.conflict()) {
            return Future.succeededFuture(OutboxPublishResult.unresolvable(DEADLINE_CONFLICT));
        }
        if (prepared.failure() != null) {
            return forwardFailure(outboxEnvelope, handle, Map.of(), prepared.failure());
        }
        return send(outboxEnvelope, target, handle, prepared);
    }

    /**
     * Prepares one delivery up to the built envelope, without any effect on the service.
     *
     * @param deadline the bounds to install for an entry with an expiry, or {@code null} for an ordinary one; an
     *                 ordinary entry never carries a deadline, so one the durable context decoded to is removed
     */
    private Prepared prepare(
            OutboxEnvelope outboxEnvelope, ResolvedServiceTarget target, String handle, DispatchDeadline deadline) {
        if (target.meta().oneWay()) {
            return Prepared.failed(OutboxPublishResult.permanent(
                    "@OneWay operation cannot be used as outbox destination: " + outboxEnvelope.destination(), null));
        }

        TransactionalMessageContext txCtx = new TransactionalMessageContext(
                outboxEnvelope.entryId(),
                outboxEnvelope.eventType(),
                outboxEnvelope.aggregateType(),
                outboxEnvelope.aggregateId(),
                outboxEnvelope.headers() != null ? outboxEnvelope.headers() : Map.of(),
                outboxEnvelope.scopeKey(),
                handle);

        // A payload this node cannot decode may be decodable by a newer node during a rolling deploy,
        // so the failure is retryable; the entry's maximum attempts bound a payload no node decodes.
        // It is caught here so that the message stored with the entry never carries payload content.
        Class<?> payloadType = target.meta().payloadType();
        Object deserializedPayload;
        try {
            if (outboxEnvelope.payload() instanceof JsonObject stored) {
                deserializedPayload =
                        payloadType != null ? PayloadCodec.decode(stored, payloadType) : PayloadCodec.decode(stored);
            } else {
                deserializedPayload = outboxEnvelope.payload();
            }
        } catch (RuntimeException e) {
            return Prepared.failed(OutboxPublishResult.retryable(
                    "Outbox payload cannot be decoded to "
                            + (payloadType != null ? payloadType.getName() : "its stored form")
                            + " for service target: " + outboxEnvelope.destination(),
                    e));
        }

        // Decode the durable propagation context from the outbox metadata (not from headers) into
        // an FQCN-keyed dispatch-context map without touching the ContextHolder — the relay's
        // processRecord runs on the verticle's deployment context (not a duplicated context), so a
        // holder write would fail the substrate's duplicated-context guard. The decoded values ride
        // along inside the outgoing dispatch envelope; the receiving ServiceMethodInvoker installs
        // them into the holder there, where the event-bus consumer dispatch is already on a
        // duplicated context.
        //
        // Per-row carrier reproduction: the expected carrier is rebuilt from the row's
        // first-class carrier_id column (via OutboxRelayControl, never from the app-writable
        // metadata JSONB) so a durable identity snapshot only verifies when decoded for the SAME
        // row it was signed for.
        //
        // Like the payload, a context this node cannot decode is retried for a newer node.
        Map<String, Object> decodedDurable;
        try {
            decodedDurable = expectedCarrier(outboxEnvelope)
                    .map(carrier -> propagator.decodeToDispatchContext(
                            outboxEnvelope.metadata().context(), BOUNDARY, carrier))
                    .orElseGet(() -> propagator.decodeToDispatchContext(
                            outboxEnvelope.metadata().context(), BOUNDARY));
        } catch (RuntimeException e) {
            return Prepared.failed(OutboxPublishResult.retryable(
                    "Outbox dispatch context cannot be decoded for service target: " + outboxEnvelope.destination(),
                    e));
        }
        Map<String, Object> context = new HashMap<>(decodedDurable.size() + 2);
        context.putAll(decodedDurable);
        // The bounds come only from the relay's control: a propagated value is never installed, is refused when it
        // contradicts the expiry of the row, and is removed from an ordinary one.
        Object propagated = context.remove(DispatchDeadline.class.getName());
        if (deadline != null && propagated != null && !deadline.equals(propagated)) {
            return Prepared.conflicting();
        }
        context.put(TransactionalMessageContext.class.getName(), txCtx);
        // Provenance proving this is deferred (outbox relay) execution so the receive-side identity
        // reconstruction initializer may mint a bounded SYSTEM context. Keyed by FQCN like
        // the TransactionalMessageContext entry; reinstated before InboundContextInitializers run.
        // The .of factory sanitizes (blank -> OUTBOX_RELAY_TARGET_KIND, length, control chars), so
        // the strict ctor cannot throw synchronously out of this async-contract path.
        context.put(
                DeferredExecutionOrigin.class.getName(),
                DeferredExecutionOrigin.of(OUTBOX_RELAY_TARGET_KIND, txCtx.eventType()));

        // The deadline rides only in the envelope the target receives; an outcome and any onward context lack it.
        Map<String, Object> callerOverrides = context;
        if (deadline != null) {
            callerOverrides = new HashMap<>(context);
            callerOverrides.put(DispatchDeadline.class.getName(), deadline);
        }
        return Prepared.ready(context, envelopeBuilder.build(deserializedPayload, callerOverrides, BOUNDARY));
    }

    /** Sends a prepared envelope and classifies what comes back. */
    private Future<OutboxPublishResult> send(
            OutboxEnvelope outboxEnvelope, ResolvedServiceTarget target, String handle, Prepared prepared) {
        Map<String, Object> callerOverrides = prepared.context();
        Future<Result<?>> sent;
        try {
            sent = sender.send(target, prepared.envelope());
        } catch (RuntimeException err) {
            return forwardFailure(
                    outboxEnvelope, handle, callerOverrides, OutboxPublishResult.retryable(err.getMessage(), err));
        }
        return sent.compose(result -> {
                    OutboxPublishResult classified = classifyResult(result);
                    if (handle != null
                            && result.isSuccess()
                            && !outboxEnvelope
                                    .metadata()
                                    .delivery()
                                    .reply()
                                    .orElseThrow()
                                    .completesLater()) {
                        OutboxOutcome outcome = new OutboxOutcome.Success(
                                outboxEnvelope.entryId(),
                                outboxEnvelope.destination(),
                                handle,
                                callerOverrides,
                                outboxEnvelope.attempt() + 1,
                                result.get());
                        try {
                            return consumer.orElseThrow()
                                    .onOutcome(outcome)
                                    .map(classified)
                                    .recover(err -> Future.succeededFuture(
                                            OutboxPublishResult.retryable(err.getMessage(), err)));
                        } catch (RuntimeException err) {
                            return Future.succeededFuture(OutboxPublishResult.retryable(err.getMessage(), err));
                        }
                    }
                    return forwardFailure(outboxEnvelope, handle, callerOverrides, classified);
                })
                .recover(err -> forwardFailure(
                        outboxEnvelope, handle, callerOverrides, OutboxPublishResult.retryable(err.getMessage(), err)));
    }

    private Future<OutboxPublishResult> forwardFailure(
            OutboxEnvelope row, String handle, Map<String, Object> context, OutboxPublishResult result) {
        if (handle == null) return Future.succeededFuture(result);
        OutboxOutcome.Failure.Kind kind;
        if (result instanceof OutboxPublishResult.PermanentFailure) kind = OutboxOutcome.Failure.Kind.PERMANENT;
        else if (result instanceof OutboxPublishResult.RetryableFailure
                && row.metadata()
                        .delivery()
                        .outbox()
                        .map(control -> OutboxRelayControl.lastAttempt(row.attempt(), control.maxAttempts()))
                        .orElse(false)) kind = OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED;
        else return Future.succeededFuture(result);
        try {
            return consumer.orElseThrow()
                    .onOutcome(new OutboxOutcome.Failure(
                            row.entryId(), row.destination(), handle, context, row.attempt() + 1, kind))
                    .map(result)
                    .recover(ignored -> Future.succeededFuture(result));
        } catch (RuntimeException ignored) {
            return Future.succeededFuture(result);
        }
    }

    // --- Helpers ---

    /**
     * Reproduces the expected durable row-carrier for the receiving dispatch from the row's
     * first-class {@code carrier_id} column.
     *
     * <p>The carrier id is read from {@link OutboxRelayControl#carrierId()} — projected by
     * {@code OutboxRelay} from the outbox row's {@code carrier_id} column, never from the
     * app-writable {@link OutboxEnvelope#metadata()} — so the carrier this handler checks against
     * cannot be forged by an attacker who only controls the {@code metadata} JSONB. Both
     * {@link DurableCarrierDescriptor#carrierId()} and the {@link DurableTarget#address()} are set to
     * the same carrier id string, mirroring the produce side ({@code DefaultOutboxService}) exactly so
     * the two carriers compare equal only for the same row.
     *
     * <p>Returns {@link Optional#empty()} only when the envelope carries no {@link OutboxRelayControl}
     * at all — a shape that cannot occur for a real relay-built envelope (the relay always projects
     * one), but which a hand-built test fixture may omit; the caller falls back to the carrier-less
     * decode overload in that case, preserving the fail-closed sentinel behavior rather than
     * throwing.
     *
     * @param outboxEnvelope the outbox entry being delivered
     * @return the reproduced expected carrier, or empty when the envelope carries no relay control
     */
    private static Optional<DurableCarrierDescriptor> expectedCarrier(OutboxEnvelope outboxEnvelope) {
        return outboxEnvelope
                .metadata()
                .delivery()
                .outbox()
                .map(OutboxRelayControl::carrierId)
                .map(ServiceOutboxDestinationHandler::toCarrierDescriptor);
    }

    /**
     * Builds the {@link DurableCarrierDescriptor} for a reproduced carrier id: the carrier id and the
     * target address are both the carrier id string, and the target kind is
     * {@value #OUTBOX_RELAY_TARGET_KIND} — matching {@code DefaultOutboxService}'s produce-side
     * shape exactly.
     *
     * @param carrierId the row's first-class carrier id
     * @return the reconstructed carrier descriptor
     */
    private static DurableCarrierDescriptor toCarrierDescriptor(UUID carrierId) {
        return new DurableCarrierDescriptor(
                carrierId.toString(),
                new DurableTarget(OUTBOX_RELAY_TARGET_KIND, carrierId.toString(), Optional.empty()));
    }

    private OutboxPublishResult classifyResult(Result<?> result) {
        if (result.isSuccess()) {
            return OutboxPublishResult.success();
        }
        Throwable cause = result.cause();
        if (cause instanceof OutboxPermanentFailure) {
            return OutboxPublishResult.permanent(cause.getMessage(), cause);
        }
        return OutboxPublishResult.retryable(cause != null ? cause.getMessage() : "handler returned failure", cause);
    }
}
