// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.services.recorder;

import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineWrite;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.OutboxService;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceTargetResolver;
import dev.vertique.services.dispatch.ServiceMethodMeta;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import dev.vertique.workflow.services.reply.ReplyHandle;
import dev.vertique.workflow.sideeffect.Admission;
import dev.vertique.workflow.sideeffect.DeadlineRecorder;
import dev.vertique.workflow.sideeffect.IntentKind;
import dev.vertique.workflow.sideeffect.RecorderResult;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectRecorder;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link WorkflowSideEffectRecorder} for {@link IntentKind#SERVICE} intents.
 *
 * <p>When the workflow engine reaches a {@code ServiceDispatchNode}, it creates a
 * {@link WorkflowSideEffectIntent} with {@code kind=SERVICE} and calls the engine-side recorder
 * router, which delegates here.
 * This recorder:
 * <ol>
 *   <li>Resolves the target via {@link ServiceTargetResolver#resolve(String)}; returns a failed
 *       {@link Future} with {@link IllegalArgumentException} if the target id is unknown.</li>
 *   <li>Validates the target shape: not {@code @OneWay}, returns {@code Future<Void>} unless a reply is expected, has exactly
 *       one payload parameter. Any violation fails the {@link Future}, rolling back the workflow
 *       transaction before any state is mutated.</li>
 *   <li>Writes an {@link OutboxEntry} with {@link DestinationType#SERVICE} inside the caller's
 *       transaction via {@link OutboxService#publish}. The relay delivers the entry after commit,
 *       guaranteeing at-least-once delivery.</li>
 * </ol>
 *
 * <p>The recorder is intentionally side-effect-free beyond the outbox write: it never makes live
 * downstream calls, ensuring the workflow transaction stays bounded and roll-backable.
 *
 * <p>The recorder also implements {@link DeadlineRecorder}, so a call bounded by a deadline is admitted atomically
 * in the same transaction. {@link #recordBefore} writes the same row as {@link #record} but with the reserved
 * {@link DeadlineOutbox#DESTINATION_TYPE destination type}, through a {@link DeadlineOutbox}. It requires a target
 * whose handler takes exactly one {@link DispatchDeadline}, an immediate reply and a writer that can admit by deadline. A
 * request that does not meet them fails, and nothing falls back to an ordinary entry.
 */
@Singleton
public final class OutboxSideEffectRecorder implements DeadlineRecorder<SqlClient> {

    private final OutboxService outboxService;
    private final ServiceTargetResolver targetResolver;

    /**
     * Creates a new recorder.
     *
     * @param outboxService outbox service used to persist the outbox entry within the caller's
     *     transaction
     * @param targetResolver resolver used to translate stable target ids into operation metadata
     */
    @Inject
    public OutboxSideEffectRecorder(OutboxService outboxService, ServiceTargetResolver targetResolver) {
        this.outboxService = outboxService;
        this.targetResolver = targetResolver;
    }

    /**
     * Returns {@link IntentKind#SERVICE}.
     *
     * @return the intent kind handled by this recorder
     */
    @Override
    public IntentKind kind() {
        return IntentKind.SERVICE;
    }

    /**
     * Records a {@link WorkflowSideEffectIntent} as a transactional outbox entry.
     *
     * <p>The method resolves the intent's {@link WorkflowSideEffectIntent#targetId() targetId},
     * validates the resolved operation shape, and writes an {@link OutboxEntry} inside {@code tx}.
     * Any validation failure or unknown target id causes the returned {@link Future} to fail,
     * rolling back the caller's transaction.
     *
     * <p>A {@code null} {@link WorkflowSideEffectIntent#headers() headers} map means no intent
     * headers. A {@code null} header key or value fails the returned {@link Future} with an
     * {@link IllegalArgumentException} that names the key (never the value); nothing is thrown
     * synchronously and nothing is published.
     *
     * <p>An intent a workflow segment writes arrives with the attribution headers {@code x-workflow-actor-kind}
     * ({@code NONE} when the command has no actor) and, for a user or a service, {@code x-workflow-actor-id}, or, for the
     * system, {@code x-workflow-actor-reason}, added by the engine from the actor of the command the segment executes. They are copied to the outbox entry as they are. They are
     * unauthenticated and are not an identity; nothing here reads them.
     *
     * @param intent the side-effect intent to record; must have {@code kind=SERVICE}
     * @param tx     the open database transaction to use for the outbox insert
     * @return a {@link Future} that completes with {@link RecorderResult#empty()} on success, or
     *     fails with an {@link IllegalArgumentException} (unknown target, {@code null} header key
     *     or value) or
     *     {@link IllegalStateException} (invalid target shape)
     */
    @Override
    public Future<RecorderResult> record(WorkflowSideEffectIntent intent, SqlClient tx) {
        ResolvedServiceTarget target;
        try {
            target = targetResolver.resolve(intent.targetId());
        } catch (IllegalArgumentException ex) {
            return Future.failedFuture(ex);
        }

        // --- Target shape validation ---
        ServiceMethodMeta meta = target.meta();
        Throwable shape = ordinaryShapeFailure(intent, meta);
        if (shape != null) {
            return Future.failedFuture(shape);
        }

        Throwable headerFailure = headerFailure(intent, false);
        if (headerFailure != null) {
            return Future.failedFuture(headerFailure);
        }

        OutboxEntry entry = entry(DestinationType.SERVICE, target, intent);
        return outboxService.publish(tx, entry).map(v -> RecorderResult.empty());
    }

    /**
     * Records a {@link WorkflowSideEffectIntent} as a transactional outbox entry that is admitted only while
     * {@code deadline} has not passed.
     *
     * <p>The entry carries the same content as the one {@link #record} writes, with the reserved
     * {@link DeadlineOutbox#DESTINATION_TYPE destination type}. It is written inside {@code tx} by
     * {@link DeadlineOutbox#publishBefore}, and the admission and expiry it returns are reported exactly as the outbox
     * gave them: this recorder reads no clock and calls no service.
     *
     * <p>The call is refused, and nothing is written, when the target is unknown, is {@code @OneWay}, does not have
     * exactly one payload parameter, does not take exactly one {@link DispatchDeadline} on its actual handler, or when
     * the intent has no immediate reply wait. It is refused too when the outbox this recorder writes through cannot
     * admit by deadline; it is never recorded as an ordinary entry. A header rule is the one of {@link #record}.
     *
     * @param intent the side-effect intent to record; must have {@code kind=SERVICE} and an immediate reply
     * @param deadline the instant before which the entry must be admitted
     * @param budget the time after admission to await the reply
     * @param tx the open database transaction to use for the outbox insert
     * @return a {@link Future} that completes with the {@link Admission}, or with an empty {@link Optional} only when
     *     the outbox found the deadline already reached and wrote nothing; it fails with an
     *     {@link IllegalArgumentException} (unknown target, {@code null} header key or value), an
     *     {@link IllegalStateException} (target not ready, no immediate reply, outbox without bounded writes), or the
     *     outbox's own failure, which is never reported as an elapsed deadline
     */
    @Override
    public Future<Optional<Admission>> recordBefore(
            WorkflowSideEffectIntent intent, Instant deadline, Duration budget, SqlClient tx) {
        if (deadline == null || budget == null) {
            return Future.failedFuture(new NullPointerException("A bounded call needs a deadline and a budget"));
        }
        ResolvedServiceTarget target;
        try {
            target = targetResolver.resolve(intent.targetId());
        } catch (IllegalArgumentException ex) {
            return Future.failedFuture(new IllegalArgumentException("Unknown service target for a bounded call"));
        }

        Throwable shape = boundedShapeFailure(intent, target.meta());
        if (shape != null) {
            return Future.failedFuture(shape);
        }
        Throwable headerFailure = headerFailure(intent, true);
        if (headerFailure != null) {
            return Future.failedFuture(headerFailure);
        }
        if (!(outboxService instanceof DeadlineOutbox writer)) {
            return Future.failedFuture(new IllegalStateException("The outbox cannot admit a call by deadline"));
        }

        OutboxEntry entry = entry(DeadlineOutbox.DESTINATION_TYPE, target, intent);
        try {
            return writer.publishBefore(tx, entry, deadline, budget).map(OutboxSideEffectRecorder::admission);
        } catch (RuntimeException ex) {
            return Future.failedFuture(ex);
        }
    }

    // --- Helpers ---

    /**
     * Checks the shape an ordinary call needs.
     *
     * @param intent the intent being recorded
     * @param meta the metadata of its resolved target
     * @return the failure that refuses the call, or {@code null} when the shape is valid
     */
    private static Throwable ordinaryShapeFailure(WorkflowSideEffectIntent intent, ServiceMethodMeta meta) {
        if (meta.oneWay()) {
            return new IllegalStateException("Workflow service-dispatch target '"
                    + intent.targetId()
                    + "' is @OneWay; only request/reply targets that return Future<Void> are supported.");
        }
        if (intent.correlation().reply() == null && !isVoidReturn(meta)) {
            return new IllegalStateException("Workflow service-dispatch target '"
                    + intent.targetId()
                    + "' must return Future<Void>; got "
                    + meta.returnType().getTypeName());
        }
        long payloadParams = payloadCount(meta);
        if (payloadParams != 1) {
            return new IllegalStateException("Workflow service-dispatch target '"
                    + intent.targetId()
                    + "' must have exactly one payload parameter; got "
                    + payloadParams);
        }
        return null;
    }

    /**
     * Checks the shape a bounded call needs: the ordinary one with an immediate reply, and exactly one deadline
     * parameter on the actual handler.
     *
     * @param intent the intent being recorded
     * @param meta the metadata of its resolved target
     * @return the failure that refuses the call, or {@code null} when the shape is valid
     */
    private static Throwable boundedShapeFailure(WorkflowSideEffectIntent intent, ServiceMethodMeta meta) {
        if (meta.oneWay()) {
            return new IllegalStateException("A bounded call requires a request/reply handler");
        }
        WorkflowSideEffectIntent.Correlation.Reply reply = intent.correlation().reply();
        if (reply == null || reply.completesLater()) {
            return new IllegalStateException("A bounded call needs an immediate reply wait");
        }
        if (payloadCount(meta) != 1) {
            return new IllegalStateException("A bounded call requires exactly one payload parameter");
        }
        long deadlineParams = meta.handlerParams().stream()
                .filter(p -> p.source() == ParamSource.DISPATCH_CONTEXT && p.type() == DispatchDeadline.class)
                .count();
        if (deadlineParams != 1) {
            return new IllegalStateException("A bounded call requires exactly one DispatchDeadline on the handler");
        }
        return null;
    }

    private static long payloadCount(ServiceMethodMeta meta) {
        return meta.params().stream()
                .filter(p -> p.source() == ParamSource.PAYLOAD)
                .count();
    }

    private static Map<String, String> headersOf(WorkflowSideEffectIntent intent) {
        return intent.headers() == null ? Map.of() : intent.headers();
    }

    /**
     * Checks the intent headers: a {@code null} map is no headers; a {@code null} key or value is refused.
     *
     * @param intent the intent being recorded
     * @param bounded whether the call has a deadline and its diagnostic must omit the target
     * @return the failure that refuses the call, or {@code null} when the headers are valid
     */
    private static Throwable headerFailure(WorkflowSideEffectIntent intent, boolean bounded) {
        for (Map.Entry<String, String> header : headersOf(intent).entrySet()) {
            if (header.getKey() != null && header.getValue() != null) {
                continue;
            }
            String subject = bounded
                    ? "A bounded call"
                    : "Workflow service-dispatch intent for target '" + intent.targetId() + "'";
            if (header.getKey() == null) {
                return new IllegalArgumentException(subject + " has a null header key");
            }
            return new IllegalArgumentException(subject + " has a null value for header '" + header.getKey() + "'");
        }
        return null;
    }

    /**
     * Builds the outbox entry of a validated intent; only the destination type differs between the two kinds of call.
     *
     * @param type the destination type of the entry
     * @param target the resolved target
     * @param intent the intent, with headers already validated
     * @return the entry to write
     */
    private static OutboxEntry entry(
            DestinationType type, ResolvedServiceTarget target, WorkflowSideEffectIntent intent) {
        Map<String, String> intentHeaders = headersOf(intent);
        return OutboxEntry.builder()
                .destinationType(type)
                .destination(target.targetId())
                .eventType(target.operation())
                .aggregateType("WorkflowInstance")
                .aggregateId(intent.correlation().workflowId().value().toString())
                .payload(intent.payload())
                .headers(mergeHeaders(intentHeaders, intent.correlation()))
                .reply(replyControl(intent.correlation()))
                .scopeKey(intent.correlation().scopeKey())
                .build();
    }

    private static OutboxReplyControl replyControl(WorkflowSideEffectIntent.Correlation correlation) {
        if (correlation.reply() == null) {
            return null;
        }
        return new OutboxReplyControl(
                new ReplyHandle(
                                correlation.workflowId().value(),
                                correlation.reply().waitId())
                        .encode(),
                correlation.reply().completesLater());
    }

    /**
     * Maps the outbox's answer to an admission without reading a clock or rounding a time.
     *
     * @param written the outbox's answer
     * @return the admission, or empty exactly when the outbox wrote nothing
     */
    private static Optional<Admission> admission(Optional<DeadlineWrite> written) {
        Objects.requireNonNull(written, "The outbox answered a bounded write with no result");
        return written.map(write -> new Admission(write.entryId(), write.admittedAt(), write.expiresAt()));
    }

    /**
     * Returns {@code true} if the operation's return type is {@code Void} or {@code void}.
     *
     * @param meta the operation metadata to check
     * @return {@code true} when the return type is {@code Void} or {@code void}
     */
    private static boolean isVoidReturn(ServiceMethodMeta meta) {
        Class<?> rt = meta.returnType();
        return Void.class.equals(rt) || void.class.equals(rt);
    }

    /**
     * Merges the intent's explicit headers with workflow-correlation headers.
     *
     * <p>The correlation headers ({@code x-workflow-id}, {@code x-workflow-step-sequence},
     * {@code x-workflow-definition-id}, {@code x-workflow-definition-scope},
     * {@code x-workflow-scope}) are added on top of the base map from the intent.
     * Correlation headers take precedence if the intent supplies a key with the same name.
     *
     * @param base        headers from the intent (may be empty, must not be {@code null} and must not
     *                    hold a {@code null} key or value — {@code record} checks both first)
     * @param correlation workflow correlation providing the header values
     * @return an unmodifiable copy of the merged header map
     */
    private static Map<String, String> mergeHeaders(
            Map<String, String> base, WorkflowSideEffectIntent.Correlation correlation) {
        Map<String, String> merged = new HashMap<>(base);
        merged.put("x-workflow-id", correlation.workflowId().value().toString());
        merged.put("x-workflow-step-sequence", Long.toString(correlation.sequence()));
        merged.put("x-workflow-definition-id", correlation.definitionId());
        merged.put("x-workflow-definition-scope", correlation.definitionScopeKey());
        merged.put("x-workflow-scope", correlation.scopeKey());
        merged.put("x-workflow-step-id", correlation.stepId());
        // Branch-identity headers when the intent originates from a fan-out branch.
        if (correlation.branchTokenId() != null) {
            merged.put("x-workflow-branch-token-id", correlation.branchTokenId().toString());
        }
        if (correlation.forkStepId() != null) {
            merged.put("x-workflow-fork-step-id", correlation.forkStepId());
        }
        if (correlation.branchId() != null) {
            merged.put("x-workflow-branch-id", correlation.branchId());
        }
        return Map.copyOf(merged);
    }
}
