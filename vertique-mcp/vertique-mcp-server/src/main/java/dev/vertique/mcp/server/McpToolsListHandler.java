// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static dev.vertique.mcp.server.McpRequestDispatcher.INTERNAL_ERROR;
import static dev.vertique.mcp.server.McpRequestDispatcher.INTERNAL_ERROR_MESSAGE;
import static dev.vertique.mcp.server.McpRequestDispatcher.JSON_CONTENT_TYPE;
import static dev.vertique.mcp.server.McpRequestDispatcher.idOf;
import static dev.vertique.mcp.server.McpRequestDispatcher.ownedCoordinator;
import static dev.vertique.mcp.server.McpRequestDispatcher.putIdentityFilteredCacheHeaders;
import static dev.vertique.mcp.server.McpRequestDispatcher.write;
import static dev.vertique.mcp.server.McpRequestDispatcher.writeJsonFallback;

import dev.vertique.mcp.lifecycle.McpErrorType;
import dev.vertique.mcp.lifecycle.McpMethod;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.server.McpRequestDispatcher.NoOpCancellationSignal;
import dev.vertique.mcp.server.McpRequestDispatcher.OutputCapExceededException;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityContextSnapshot;
import dev.vertique.security.authz.AuthorizationDecision;
import dev.vertique.security.authz.AuthzReasonCodes;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Handles {@code tools/list}: the method stage {@link McpRequestDispatcher} hands an admitted,
 * negotiated and interceptor-permitted listing request to. It decodes the cursor, runs the bounded,
 * reauthorizing registry scan, and writes the page that {@link McpResponseWriter} builds — or the
 * invalid-cursor, authorization-failure or internal fallback — through the dispatcher's terminal writer.
 * The decision seam and the unknown-or-unauthorized reply are shared with {@code tools/call} and stay on
 * the dispatcher.
 */
final class McpToolsListHandler {

    /**
     * The hard per-page examination cap: a page examines at most this many multiples of
     * {@code mcp.tools.pageSize} candidates, bounding the authorization fan-out an unauthenticated
     * {@code tools/list} scan can trigger.
     */
    private static final int EXAMINATION_BUDGET_MULTIPLIER = 4;

    private final McpRequestDispatcher dispatcher;
    private final McpServerConfig config;
    private final McpToolRegistry toolRegistry;
    private final McpCursorCodec cursorCodec;
    private final McpResponseWriter responseWriter;

    /**
     * Creates the handler.
     *
     * @param dispatcher the dispatcher whose shared decision seam and unknown-or-unauthorized reply
     *     this handler uses
     * @param config the server configuration supplying {@code mcp.tools.pageSize}
     * @param toolRegistry the immutable tool registry the scan pages through
     * @param cursorCodec the cursor codec
     * @param responseWriter the dispatcher's response writer
     */
    McpToolsListHandler(
            McpRequestDispatcher dispatcher,
            McpServerConfig config,
            McpToolRegistry toolRegistry,
            McpCursorCodec cursorCodec,
            McpResponseWriter responseWriter) {
        this.dispatcher = dispatcher;
        this.config = config;
        this.toolRegistry = toolRegistry;
        this.cursorCodec = cursorCodec;
        this.responseWriter = responseWriter;
    }

    /**
     * Serves one bounded, authorized page of the immutable tool registry.
     *
     * <p>Scans the registry in global name order starting from the request's cursor anchor (or the
     * beginning, when absent), reauthorizing every candidate examined through {@link
     * McpPolicyEnforcer#decide} — never {@link McpPolicyEnforcer#isVisible}, so exactly one decision
     * (and at most one {@code AuthorizationDecisionEvent}) is produced per candidate. Examination stops
     * at the first of: the page reaching {@code mcp.tools.pageSize} visible tools, examining {@code
     * 4 * mcp.tools.pageSize} candidates (the fan-out bound), or the registry being
     * exhausted. A present, malformed, or otherwise invalid cursor is rejected with the same
     * {@code -32602} response {@link McpPolicyEnforcer#unknownOrUnauthorizedError()} produces for a
     * denied or unknown tool, never a distinct code or status.
     *
     * <p>A valid cursor anchor is one of two forms (see {@link McpCursorCodec}): a name-form
     * anchor is a lexicographic position hint, not a registry membership proof — a nonmember anchor
     * resumes at the first registry name strictly greater than it; a position-form anchor resumes the
     * scan directly at its digest-pinned registry index. A cursor is emitted only after this scan
     * examined at least one candidate and candidates remain.
     *
     * @param context the request context
     * @param envelope the validated {@code tools/list} request envelope
     * @param security the established security snapshot, recorded on the terminal event
     */
    void writeToolsList(RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security) {
        McpCompletionCoordinator coordinator = ownedCoordinator(context);
        if (coordinator != null && coordinator.cancellation().isCancelled()) {
            return;
        }
        Map<String, Object> params = McpProtocolCodec.paramsOf(envelope);
        Object cursorValue = params.get("cursor");
        // An explicit null cursor is present and not a string, so it is rejected like any other non-string.
        if (params.containsKey("cursor") && !(cursorValue instanceof String)) {
            dispatcher.writeUnknownOrUnauthorized(
                    context, envelope, security, McpMethod.TOOLS_LIST, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME);
            return;
        }
        String anchor = null;
        Integer positionAnchorIndex = null;
        if (cursorValue instanceof String cursor) {
            McpCursorCodec.Decoded decoded = cursorCodec.decode(cursor, toolRegistry.digest());
            if (decoded.isInvalid()) {
                dispatcher.writeUnknownOrUnauthorized(
                        context, envelope, security, McpMethod.TOOLS_LIST, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME);
                return;
            }
            if (decoded.isPositional()) {
                positionAnchorIndex = decoded.positionIndex();
            } else {
                anchor = decoded.anchor();
            }
        }
        List<String> names = List.copyOf(toolRegistry.descriptorsByName().keySet());
        int startIndex = positionAnchorIndex != null
                ? positionAnchorIndex
                : anchor != null ? firstIndexStrictlyAfter(names, anchor) : 0;
        int pageSize = config.toolsPageSize();
        int budget = pageSize * EXAMINATION_BUDGET_MULTIPLIER;
        // establishedSecurityContext() (never null) rather than the raw securityRuntime.current():
        // McpPolicyEnforcer#decide null-checks its caller and would throw for the null the raw runtime
        // value can carry.
        SecurityContext caller = dispatcher.establishedSecurityContext();
        McpCancellationSignal cancellation =
                coordinator != null ? coordinator.cancellation() : NoOpCancellationSignal.INSTANCE;
        scan(names, startIndex, pageSize, budget, 0, new ArrayList<>(pageSize), null, caller, cancellation)
                .onComplete(ar -> {
                    if (cancellation.isCancelled()) {
                        return;
                    }
                    if (ar.failed()) {
                        // McpPolicyEnforcer#decide never fails per its own contract; defended here so a
                        // contract-violating extension cannot escape as an unhandled exception.
                        writeToolsListFallback(context, envelope, security, ar.cause());
                        return;
                    }
                    if (ar.result().outcome() == ScanOutcome.CANCELLED) {
                        return;
                    }
                    if (ar.result().outcome() == ScanOutcome.AUTHORIZATION_FAILURE) {
                        writeToolsListAuthorizationFailure(context, envelope, security);
                        return;
                    }
                    writeToolsListResult(context, envelope, security, ar.result());
                });
    }

    /** Returns the first sorted registry index strictly greater than {@code anchor}. */
    private static int firstIndexStrictlyAfter(List<String> names, String anchor) {
        int search = Collections.binarySearch(names, anchor);
        return search >= 0 ? search + 1 : -search - 1;
    }

    /**
     * Scans candidates {@code names[index..)} for one bounded page, reauthorizing every candidate it
     * examines exactly once, and stopping at the first of: the page reaching {@code pageSize} visible
     * tools, {@code examined} reaching {@code budget}, the candidate list being exhausted, or {@code
     * cancellation} firing.
     *
     * <p>{@code cancellation} is checked before a decision starts and after it resolves because a
     * disconnect can arrive while a decision is in flight. A resolved decision keeps its outcome, but
     * the scan does not chain into another candidate.
     *
     * <p>Deliberately iterative, not recursive. Vert.x documents no trampolining or
     * stack-safety guarantee for {@link Future#compose} on an already-completed future, and a
     * synchronous {@link McpPolicyEnforcer#decide} decision (e.g. {@code PermitAll}) resolves exactly
     * that way — so a per-candidate recursive call chained through {@code compose} would be genuine
     * native recursion up to {@code budget} (2,000) stack frames deep. This loop instead advances
     * in-place on the current stack frame whenever a decision is already resolved ({@link
     * Future#isComplete()}), and only ever calls back into itself — via {@code compose}, resuming on a
     * fresh callback stack frame posted through the event loop — the one time a decision is genuinely
     * still pending. At the maximum budget with every decision completing immediately (the case that
     * would otherwise recurse), this method never grows the call stack past its own single frame.
     *
     * @param cancellation this request's cancellation signal — the same signal a cooperative
     *     tool handler observes, not a second, invented one; {@link McpCancellationSignal#isCancelled()}
     *     is checked synchronously, never {@link McpCancellationSignal#cancelled()}, since this loop
     *     must never itself wait on a future to learn whether it should stop
     */
    private Future<ScanResult> scan(
            List<String> names,
            int index,
            int pageSize,
            int budget,
            int examined,
            ArrayList<McpToolDescriptor> visible,
            @Nullable String lastExaminedName,
            SecurityContext caller,
            McpCancellationSignal cancellation) {
        ArrayList<McpToolDescriptor> currentVisible = visible;
        int currentIndex = index;
        int currentExamined = examined;
        String currentLastExaminedName = lastExaminedName;
        while (true) {
            boolean pageFull = currentVisible.size() >= pageSize;
            boolean budgetExhausted = currentExamined >= budget;
            boolean registryExhausted = currentIndex >= names.size();
            if (pageFull || budgetExhausted || registryExhausted) {
                boolean candidatesRemain = !registryExhausted;
                NextAnchor nextAnchor = null;
                if (candidatesRemain) {
                    // A page that fills (even simultaneously with budget exhaustion) still
                    // anchors on its own last emitted, permitted candidate — that name is already in
                    // the returned page, so naming it discloses nothing new. Only when the budget
                    // exhausts before the page fills does the anchor switch to the opaque position
                    // form, naming the next unexamined index instead of the last examined (possibly
                    // denied) candidate.
                    nextAnchor =
                            pageFull ? NextAnchor.ofName(currentLastExaminedName) : NextAnchor.ofPosition(currentIndex);
                }
                return Future.succeededFuture(
                        new ScanResult(List.copyOf(currentVisible), nextAnchor, ScanOutcome.COMPLETED));
            }
            String name = names.get(currentIndex);
            if (cancellation.isCancelled()) {
                return Future.succeededFuture(ScanResult.cancelled());
            }
            McpToolDescriptor descriptor = toolRegistry.descriptorsByName().get(name);
            var decisionFuture = dispatcher.decideTool(descriptor, caller);
            if (!decisionFuture.isComplete()) {
                // Genuinely asynchronous: resume through compose, on a fresh stack frame, instead of
                // looping here — looping would spin-wait on a future that is not yet resolved.
                ArrayList<McpToolDescriptor> visibleSnapshot = currentVisible;
                int examinedSnapshot = currentExamined;
                int indexSnapshot = currentIndex;
                return decisionFuture.compose(decision -> {
                    // A disconnect can race the in-flight decision. Its result is intentionally
                    // ignored: no further candidate is scheduled and the completed request writes no
                    // response. The shared authorization SPI offers no forced cancellation contract.
                    if (cancellation.isCancelled()) {
                        return Future.succeededFuture(ScanResult.cancelled());
                    }
                    if (isAuthorizationInfrastructureFailure(decision)) {
                        return Future.succeededFuture(ScanResult.authorizationFailure());
                    }
                    if (decision.permitted()) {
                        visibleSnapshot.add(descriptor);
                    }
                    int updatedExamined = examinedSnapshot + 1;
                    return scan(
                            names,
                            indexSnapshot + 1,
                            pageSize,
                            budget,
                            updatedExamined,
                            visibleSnapshot,
                            name,
                            caller,
                            cancellation);
                });
            }
            if (decisionFuture.failed()) {
                return Future.failedFuture(decisionFuture.cause());
            }
            AuthorizationDecision decision = decisionFuture.result();
            if (cancellation.isCancelled()) {
                return Future.succeededFuture(ScanResult.cancelled());
            }
            if (isAuthorizationInfrastructureFailure(decision)) {
                return Future.succeededFuture(ScanResult.authorizationFailure());
            }
            if (decision.permitted()) {
                currentVisible.add(descriptor);
            }
            currentExamined = currentExamined + 1;
            currentLastExaminedName = name;
            currentIndex = currentIndex + 1;
        }
    }

    /**
     * Reports whether {@code decision} represents an authorization-infrastructure failure rather than
     * an ordinary access denial.
     */
    private static boolean isAuthorizationInfrastructureFailure(AuthorizationDecision decision) {
        return !decision.permitted()
                && (AuthzReasonCodes.INTERNAL_AUTHZ_ERROR.equals(decision.reasonCode())
                        || AuthzReasonCodes.AUTHORITY_RESOLUTION_FAILED.equals(decision.reasonCode()));
    }

    /** One bounded page's outcome: the visible tools, next-page anchor, and settlement state. */
    private record ScanResult(
            List<McpToolDescriptor> visible, @Nullable NextAnchor nextAnchor, ScanOutcome outcome) {

        /** Creates the response-suppressed outcome for a client-disconnected request. */
        private static ScanResult cancelled() {
            return new ScanResult(List.of(), null, ScanOutcome.CANCELLED);
        }

        /** Creates the fail-whole-list outcome for authorization infrastructure failure. */
        private static ScanResult authorizationFailure() {
            return new ScanResult(List.of(), null, ScanOutcome.AUTHORIZATION_FAILURE);
        }
    }

    /**
     * The next-page cursor anchor a completed scan produced: either the last emitted,
     * permitted candidate's own name (page-full or registry-exhausted), or an opaque scan-position
     * index (budget-exhaustion) that never discloses an examined-but-denied candidate's name. Exactly
     * one of {@code name} and {@code positionIndex} is non-null. Mirrors {@link McpCursorCodec}'s
     * two-form anchor grammar.
     */
    private record NextAnchor(
            @Nullable String name, @Nullable Integer positionIndex) {

        /** Creates the page-full/registry-exhausted form naming the last emitted permitted candidate. */
        private static NextAnchor ofName(String name) {
            return new NextAnchor(name, null);
        }

        /** Creates the budget-exhaustion form carrying the next unexamined candidate's index. */
        private static NextAnchor ofPosition(int index) {
            return new NextAnchor(null, index);
        }

        private boolean isPositional() {
            return positionIndex != null;
        }
    }

    /** The terminal state reached by one bounded authorization scan. */
    private enum ScanOutcome {
        /** The scan completed normally and may serialize a list result. */
        COMPLETED,
        /** A disconnect or reset won; no response may be emitted. */
        CANCELLED,
        /** Authorization infrastructure failed; the whole list maps to a generic internal error. */
        AUTHORIZATION_FAILURE
    }

    /**
     * Settles a {@link McpPolicyEnforcer#decide} contract violation through the internal fallback.
     * Bounded through {@link McpResponseWriter#boundedErrorResponse}, so the fallback is always subject to the same
     * {@code mcp.output.maxBytes} cap check.
     */
    private void writeToolsListFallback(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security, Throwable cause) {
        // cause is deliberately never read (see writeDispatchByMethodFailure's identical note).
        byte[] fallback = responseWriter.boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpTerminalEvents.failed(
                context,
                McpMethod.TOOLS_LIST,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERNAL,
                500,
                INTERNAL_ERROR,
                security);
        writeJsonFallback(context, fallback, terminal);
    }

    /**
     * Fails the entire list when the authorization layer cannot establish candidate visibility.
     *
     * <p>No cache headers or partial result are created before this writer runs, so this bounded
     * generic response cannot present an incomplete authorization computation as a cacheable page.
     */
    private void writeToolsListAuthorizationFailure(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security) {
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        byte[] fallback = responseWriter.boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpTerminalEvents.failed(
                context,
                McpMethod.TOOLS_LIST,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.AUTHORIZATION,
                500,
                INTERNAL_ERROR,
                security);
        write(context, 500, fallback, terminal);
    }

    /**
     * Writes the bounded {@code tools/list} result, bounding serialization at {@code
     * mcp.output.maxBytes} exactly like discovery.
     */
    private void writeToolsListResult(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            ScanResult result) {
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        putIdentityFilteredCacheHeaders(context);
        byte[] payload;
        try {
            payload = responseWriter.encodeCapped(responseWriter.toolsListResponse(
                    idOf(envelope), result.visible(), nextCursorOf(result), toolRegistry.schemaRegistry()));
        } catch (OutputCapExceededException overCap) {
            // boundedErrorResponse serializes through the capped stream rather than materializing the
            // full response before measuring it — see writeDiscovery's identical note.
            byte[] fallback =
                    responseWriter.boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent terminal = McpTerminalEvents.failed(
                    context,
                    McpMethod.TOOLS_LIST,
                    McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    security);
            write(context, 500, fallback, terminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpTerminalEvents.success(
                context, McpMethod.TOOLS_LIST, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME, 200, security);
        write(context, 200, payload, terminal);
    }

    /**
     * Encodes the opaque {@code nextCursor} for a completed page: emitted only after this page examined
     * a candidate and candidates remain.
     *
     * @param result the completed scan
     * @return the encoded cursor, or {@code null} when the scan produced no next-page anchor
     */
    @Nullable
    private String nextCursorOf(ScanResult result) {
        NextAnchor nextAnchor = result.nextAnchor();
        if (nextAnchor == null) {
            return null;
        }
        return nextAnchor.isPositional()
                ? cursorCodec.encodePosition(nextAnchor.positionIndex(), toolRegistry.digest())
                : cursorCodec.encode(nextAnchor.name(), toolRegistry.digest());
    }
}
