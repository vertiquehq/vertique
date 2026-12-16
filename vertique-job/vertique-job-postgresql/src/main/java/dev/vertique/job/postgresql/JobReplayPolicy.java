// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.job.operations.JobRetryTarget;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Decides whether a stored execution may be enqueued again by an operator.
 *
 * <p>The execution query service uses the decision for the advertised eligibility and the retry
 * command uses it for admission, so both apply the same rule. State, job type, attempt and an
 * existing successor are the caller's checks; this class looks only at the target and the carrier.
 *
 * <p>The rule fails closed. The handler and queue must be a contributed target, and the stored
 * context must be absent or a document whose only content is the {@code correlation},
 * {@code localization} and {@code scope} namespaces, with {@code scope} naming the row's own scope.
 * A signed identity, an unknown namespace and a malformed document are all refused.
 */
final class JobReplayPolicy {

    /** Largest admitted UTF-8 size of the whole stored carrier text, wrapper and whitespace included. */
    static final int MAX_CARRIER_BYTES = 262_144;

    private static final String SCOPE_NAMESPACE = "scope";
    private static final String SCOPE_KEY_FIELD = "scopeKey";
    private static final Set<String> ALLOWED_NAMESPACES = Set.of("correlation", "localization", SCOPE_NAMESPACE);

    private JobReplayPolicy() {}

    /**
     * Returns whether an execution with the given stored address and context may be replayed.
     *
     * @param targets      the handler and queue pairs the application opted in
     * @param handler      the stored handler address
     * @param queue        the stored queue
     * @param scopeKey     the stored scope of the execution
     * @param metadataJson the stored {@code metadata} column as text; {@code null} for SQL NULL
     * @param oversized    whether the store withheld the text because it exceeds
     *                     {@link #MAX_CARRIER_BYTES}
     * @return {@code true} if both the target and the carrier are admitted
     */
    static boolean eligible(
            Set<JobRetryTarget> targets,
            String handler,
            String queue,
            String scopeKey,
            String metadataJson,
            boolean oversized) {
        if (oversized || !isTarget(targets, handler, queue)) {
            return false;
        }
        return metadataJson == null || admitsCarrier(metadataJson, scopeKey);
    }

    private static boolean isTarget(Set<JobRetryTarget> targets, String handler, String queue) {
        for (JobRetryTarget target : targets) {
            if (target.handler().equals(handler) && target.queue().equals(queue)) {
                return true;
            }
        }
        return false;
    }

    private static boolean admitsCarrier(String text, String scopeKey) {
        if (text.length() > MAX_CARRIER_BYTES || text.getBytes(StandardCharsets.UTF_8).length > MAX_CARRIER_BYTES) {
            return false;
        }
        try {
            JsonObject carrier = new JsonObject(text);
            // fromCarrier reads a missing context as empty and ignores sibling keys, so the wrapper's
            // exact shape is required here first.
            if (carrier.size() != 1 || !(carrier.getValue(DurableMetadata.CONTEXT_KEY) instanceof JsonObject)) {
                return false;
            }
            DurableMetadata context = DurableMetadata.fromCarrier(carrier);
            if (!ALLOWED_NAMESPACES.containsAll(context.namespaces())) {
                return false;
            }
            return context.body(SCOPE_NAMESPACE)
                    .map(body -> isScopeOf(body, scopeKey))
                    .orElse(true);
        } catch (RuntimeException e) {
            // Unparseable text, a non-object document and every durable bound violation.
            return false;
        }
    }

    private static boolean isScopeOf(JsonObject body, String scopeKey) {
        if (body.size() != 1 || !(body.getValue(SCOPE_KEY_FIELD) instanceof String carried)) {
            return false;
        }
        return ScopeKey.requireValid(carried).equals(scopeKey);
    }
}
