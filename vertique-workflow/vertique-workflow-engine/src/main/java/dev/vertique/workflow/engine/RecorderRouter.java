// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.engine;

import dev.vertique.workflow.actor.WorkflowActor;
import dev.vertique.workflow.actor.WorkflowActorMaps;
import dev.vertique.workflow.engine.spi.SegmentCommand;
import dev.vertique.workflow.sideeffect.Admission;
import dev.vertique.workflow.sideeffect.DeadlineRecorder;
import dev.vertique.workflow.sideeffect.IntentKind;
import dev.vertique.workflow.sideeffect.RecorderResult;
import dev.vertique.workflow.sideeffect.WorkflowRecorders;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectRecorder;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/**
 * Routes a {@link WorkflowSideEffectIntent} to exactly one registered {@link WorkflowSideEffectRecorder}
 * by intent kind. Built from the {@code @WorkflowRecorders Set<WorkflowSideEffectRecorder<SqlClient>>}
 * Dagger multibinding.
 *
 * <p>Construction throws {@link IllegalStateException} when two recorders claim the same
 * {@link IntentKind}. {@link #route(WorkflowSideEffectIntent, SqlClient)} behaves as follows:
 * <ul>
 *   <li>If a recorder is registered for the intent's kind → delegates to the recorder.</li>
 *   <li>If no recorder is registered but the kind is in the {@code optionalKinds} set → returns
 *       a succeeded future with {@link RecorderResult#empty()} (silent no-op).</li>
 *   <li>If no recorder is registered and the kind is not optional → fails the returned future
 *       with an {@link IllegalStateException} (rolls back the workflow transaction).</li>
 * </ul>
 *
 * <p>A deadline-guarded call takes a separate path, {@link #routeBefore(WorkflowSideEffectIntent, Instant, Duration,
 * SqlClient)}: only a {@link IntentKind#SERVICE} intent whose registered recorder is a {@link DeadlineRecorder} can be
 * admitted, and the optional-kind no-op never applies to it.
 */
@Singleton
final class RecorderRouter {

    private final Map<IntentKind, WorkflowSideEffectRecorder<SqlClient>> byKind;
    private final Set<IntentKind> optionalKinds;

    /** The command each segment transaction executes, while it executes it; keyed by the transaction handle. */
    private final Map<SqlClient, SegmentCommand> executing = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Constructs a {@code RecorderRouter} from the given set of recorders and optional kinds.
     *
     * @param recorders      the set of recorders contributed via the {@code @WorkflowRecorders}
     *                       Dagger multibinding; must not contain two recorders for the same
     *                       {@link IntentKind}
     * @param optionalKinds  the set of intent kinds that are treated as optional — if no recorder
     *                       is registered for an optional kind, routing succeeds silently with an
     *                       empty result
     * @throws IllegalStateException if two recorders declare the same {@link IntentKind}
     */
    @Inject
    RecorderRouter(
            @WorkflowRecorders Set<WorkflowSideEffectRecorder<SqlClient>> recorders,
            @OptionalIntentKinds Set<IntentKind> optionalKinds) {
        Map<IntentKind, WorkflowSideEffectRecorder<SqlClient>> map = new EnumMap<>(IntentKind.class);
        for (WorkflowSideEffectRecorder<SqlClient> recorder : recorders) {
            WorkflowSideEffectRecorder<SqlClient> prior = map.put(recorder.kind(), recorder);
            if (prior != null) {
                throw new IllegalStateException("Duplicate WorkflowSideEffectRecorder for kind "
                        + recorder.kind()
                        + ": "
                        + prior
                        + " and "
                        + recorder);
            }
        }
        this.byKind = Map.copyOf(map);
        this.optionalKinds = Set.copyOf(optionalKinds);
    }

    /**
     * Routes {@code intent} to the recorder registered for its {@link IntentKind}.
     *
     * <p>If no recorder is registered for the intent's kind but the kind is declared optional
     * (via the constructor's {@code optionalKinds} set), returns a succeeded future with
     * {@link RecorderResult#empty()} instead of failing.
     *
     * <p>Returns a failed {@link Future} when no recorder is registered for the intent's kind and
     * the kind is not optional; the caller is expected to roll back the enclosing transaction.
     *
     * @param intent the side-effect intent to record
     * @param tx the active SQL transaction; passed through to the recorder
     * @return a {@link Future} that completes with the {@link RecorderResult} when the intent has
     *     been durably recorded, or a failed future if no recorder handles the intent's kind
     */
    Future<RecorderResult> route(WorkflowSideEffectIntent intent, SqlClient tx) {
        return route(intent, executing.get(tx), tx);
    }

    /**
     * Whether a deadline-guarded intent of the kind can be admitted: the kind is {@link IntentKind#SERVICE} and the
     * recorder registered for it is a {@link DeadlineRecorder}. A kind that has no recorder, or whose recorder lacks
     * the capability, is not supported, and a bounded call that needs it must not be started.
     *
     * @param kind the intent kind
     * @return {@code true} when {@link #routeBefore(WorkflowSideEffectIntent, Instant, Duration, SqlClient)} can admit
     *     an intent of the kind
     */
    boolean supportsDeadline(IntentKind kind) {
        return deadlineRecorder(kind) != null;
    }

    private @Nullable DeadlineRecorder<SqlClient> deadlineRecorder(IntentKind kind) {
        return kind == IntentKind.SERVICE && byKind.get(kind) instanceof DeadlineRecorder<SqlClient> recorder
                ? recorder
                : null;
    }

    /**
     * Routes a deadline-guarded intent to the {@link DeadlineRecorder} registered for {@link IntentKind#SERVICE}, which
     * records it only if it can be admitted before {@code deadline}. The intent is attributed to the command the
     * segment on the transaction executes exactly as {@link #route(WorkflowSideEffectIntent, SqlClient)} attributes
     * it. A failure of the recorder fails the returned future unchanged; it is never turned into an elapsed decision.
     *
     * <p>Only a capable service recorder may handle the intent. Declaring a kind optional never turns a missing
     * recorder into an elapsed result.
     *
     * @param intent   the side-effect intent to record
     * @param deadline the instant before which the intent must be admitted
     * @param budget   the time allowed after admission for the intent to be delivered and answered
     * @param tx       the active SQL transaction; passed through to the recorder
     * @return the admission, or an empty result when the deadline had already been reached
     */
    Future<Optional<Admission>> routeBefore(
            WorkflowSideEffectIntent intent, Instant deadline, Duration budget, SqlClient tx) {
        WorkflowSideEffectIntent attributed = attributed(intent, executing.get(tx));
        DeadlineRecorder<SqlClient> recorder = deadlineRecorder(attributed.kind());
        if (recorder != null) {
            return recorder.recordBefore(attributed, deadline, budget, tx);
        }
        return Future.failedFuture(new IllegalStateException("No DeadlineRecorder registered for kind "
                + intent.kind()
                + "; a deadline-guarded call needs a SERVICE recorder that supports deadlines."));
    }

    /**
     * Runs the work of a segment, during which every intent routed on the segment's transaction is attributed to the
     * command the segment executes. Segments overlap on one context, so the command is keyed by the transaction handle
     * and not by the context. A nested call, such as the application of a parked signal inside another command's
     * segment, attributes its intents to its own command and restores the outer command when its work ends.
     *
     * @param command the command the segment executes
     * @param tx      the segment's transaction
     * @param work    the segment's work
     * @param <T>     the type the work yields
     * @return the future of the work
     */
    <T> Future<T> executing(SegmentCommand command, SqlClient tx, Supplier<Future<T>> work) {
        SegmentCommand outer = executing.put(tx, command);
        Future<T> result;
        try {
            result = work.get();
        } catch (RuntimeException e) {
            restore(tx, outer);
            throw e;
        }
        return result.eventually(() -> {
            restore(tx, outer);
            return Future.succeededFuture();
        });
    }

    /**
     * The id of the command the segment on the transaction is executing, when there is one. A workflow event names it
     * as its cause.
     *
     * @param tx the transaction handle
     * @return the command's row id, or {@code null} when no command is executing on the transaction
     */
    @Nullable
    Long executingCommandId(SqlClient tx) {
        SegmentCommand command = executing.get(tx);
        return command == null ? null : command.commandId();
    }

    /** Puts back the command that was executing on the transaction before a nested one, or none. */
    private void restore(SqlClient tx, SegmentCommand outer) {
        if (outer == null) {
            executing.remove(tx);
        } else {
            executing.put(tx, outer);
        }
    }

    /**
     * Routes an intent a segment writes for the command it executes: every application-set header whose name starts
     * with {@code x-workflow-}, in any letter case, is removed, and the command's actor is added as headers. Every
     * intent gets {@code x-workflow-actor-kind} ({@code NONE} when the command has no actor). A
     * {@link IntentKind#SERVICE} dispatch, which stays inside the deployment's own services, also gets
     * {@code x-workflow-actor-id} for a user or a service and {@code x-workflow-actor-reason} for the system, in
     * percent-encoding; an anonymous caller and a command with no actor add none. Any other intent, such as a workflow
     * event that reaches brokers and webhooks, gets only the actor kind, so no actor identifier leaves the
     * deployment. The headers are data for audit and logs only: they are unauthenticated, and nothing reads them as an
     * identity. Without a command, the application-set workflow headers are removed and none are added.
     *
     * @param intent  the side-effect intent to record
     * @param command the command the segment executes, or {@code null}
     * @param tx      the active SQL transaction; passed through to the recorder
     * @return the result of the recorder
     */
    Future<RecorderResult> route(WorkflowSideEffectIntent intent, @Nullable SegmentCommand command, SqlClient tx) {
        WorkflowSideEffectIntent attributed = attributed(intent, command);
        WorkflowSideEffectRecorder<SqlClient> recorder = byKind.get(attributed.kind());
        if (recorder != null) {
            return recorder.record(attributed, tx);
        }
        if (optionalKinds.contains(intent.kind())) {
            return Future.succeededFuture(RecorderResult.empty());
        }
        return Future.failedFuture(new IllegalStateException("No WorkflowSideEffectRecorder registered for kind "
                + intent.kind()
                + "; check application Dagger composition."));
    }

    /** The prefix of the header names the framework owns. */
    private static final String PREFIX = "x-workflow-";

    private static WorkflowSideEffectIntent attributed(
            WorkflowSideEffectIntent intent, @Nullable SegmentCommand command) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (Map.Entry<String, String> header : intent.headers().entrySet()) {
            if (!header.getKey().toLowerCase(Locale.ROOT).startsWith(PREFIX)) {
                headers.put(header.getKey(), header.getValue());
            }
        }
        if (command != null) {
            WorkflowActor actor = command.actor();
            headers.put(
                    PREFIX + "actor-kind",
                    actor == null ? "NONE" : WorkflowActorMaps.toMap(actor).get("kind"));
            if (intent.kind() == IntentKind.SERVICE) {
                switch (actor) {
                    case WorkflowActor.User user -> putEncoded(headers, "actor-id", user.userId());
                    case WorkflowActor.Service service -> putEncoded(headers, "actor-id", service.serviceId());
                    case WorkflowActor.System system -> putEncoded(headers, "actor-reason", system.reason());
                    case WorkflowActor.Anonymous anonymous -> {
                        // an anonymous caller has no identifier to pass on
                    }
                    case null -> {
                        // no actor, no identifier
                    }
                }
            }
        }
        return headers.equals(intent.headers())
                ? intent
                : new WorkflowSideEffectIntent(
                        intent.kind(), intent.targetId(), intent.payload(), headers, intent.correlation());
    }

    private static void putEncoded(Map<String, String> headers, String name, String value) {
        headers.put(
                PREFIX + name, URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"));
    }
}
