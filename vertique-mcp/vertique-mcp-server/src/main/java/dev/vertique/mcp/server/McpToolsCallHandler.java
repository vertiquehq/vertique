// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static dev.vertique.mcp.server.McpRequestDispatcher.AUTHORIZATION_KEY;
import static dev.vertique.mcp.server.McpRequestDispatcher.EVENT_STREAM_CONTENT_TYPE;
import static dev.vertique.mcp.server.McpRequestDispatcher.INTERNAL_ERROR;
import static dev.vertique.mcp.server.McpRequestDispatcher.INTERNAL_ERROR_MESSAGE;
import static dev.vertique.mcp.server.McpRequestDispatcher.JSON_CONTENT_TYPE;
import static dev.vertique.mcp.server.McpRequestDispatcher.MISSING_REQUIRED_CLIENT_CAPABILITY;
import static dev.vertique.mcp.server.McpRequestDispatcher.RATE_LIMITED;
import static dev.vertique.mcp.server.McpRequestDispatcher.RESOLVED_TOOL_NAME_KEY;
import static dev.vertique.mcp.server.McpRequestDispatcher.SSE_SELECTED_KEY;
import static dev.vertique.mcp.server.McpRequestDispatcher.anchoredOnContext;
import static dev.vertique.mcp.server.McpRequestDispatcher.idOf;
import static dev.vertique.mcp.server.McpRequestDispatcher.isSettled;
import static dev.vertique.mcp.server.McpRequestDispatcher.ownedCoordinator;
import static dev.vertique.mcp.server.McpRequestDispatcher.progressTokenOf;
import static dev.vertique.mcp.server.McpRequestDispatcher.requestOwningContext;
import static dev.vertique.mcp.server.McpRequestDispatcher.write;
import static dev.vertique.mcp.server.McpRequestDispatcher.writeSse;
import static dev.vertique.mcp.server.McpTerminalEvents.correlationOf;

import dev.vertique.core.json.JsonCodecException;
import dev.vertique.mcp.interceptor.McpRequestContext;
import dev.vertique.mcp.interceptor.McpToolInterceptor;
import dev.vertique.mcp.interceptor.McpToolInvocationContext;
import dev.vertique.mcp.lifecycle.McpErrorType;
import dev.vertique.mcp.lifecycle.McpMethod;
import dev.vertique.mcp.lifecycle.McpOutcome;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.server.McpRequestDispatcher.NoOpCancellationSignal;
import dev.vertique.mcp.server.McpRequestDispatcher.OutputCapExceededException;
import dev.vertique.mcp.tool.McpAccessMode;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpInputRejectionException;
import dev.vertique.mcp.tool.McpPreparedToolCall;
import dev.vertique.mcp.tool.McpToolAccess;
import dev.vertique.mcp.tool.McpToolAnnotations;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.mcp.tool.McpToolResult;
import dev.vertique.ratelimit.exception.RateLimitUnavailableException;
import dev.vertique.resilience.exception.ResilienceTimeoutException;
import dev.vertique.resilience.exception.ResilienceUnavailableException;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityContextSnapshot;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.json.schema.Validator;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Handles {@code tools/call}: the method stage {@link McpRequestDispatcher} hands an admitted,
 * negotiated and interceptor-permitted call to. It resolves and reauthorizes the tool, checks its
 * required client capabilities and tool admission, selects SSE, runs the input schema, the tool
 * interceptors and the generated invocation, and writes the result or the bounded fallback that {@link
 * McpResponseWriter} builds through the dispatcher's terminal writer.
 *
 * <p>The decision seam, the unknown-or-unauthorized reply and the tool-result normalization stay on the
 * dispatcher and are reached through it.
 */
final class McpToolsCallHandler {

    /** Upper bound for a {@code Retry-After} value; keeps an extreme application-supplied duration from overflowing. */
    private static final long MAX_RETRY_AFTER_SECONDS = 31_536_000L;

    /** The fixed, non-leaking response for an exhausted configured admission policy. */
    private static final String RATE_LIMIT_EXCEEDED_MESSAGE = "Rate limit exceeded";

    /** The fixed, non-leaking response for an unavailable admission decision. */
    private static final String RATE_LIMIT_UNAVAILABLE_MESSAGE = "Rate limiting unavailable";

    /** The fixed, non-leaking response for a resilience attempt timeout. */
    private static final String RESILIENCE_TIMEOUT_MESSAGE = "Request timed out";

    /** The fixed, non-leaking response for resilience runtime unavailability. */
    private static final String RESILIENCE_UNAVAILABLE_MESSAGE = "Service unavailable";

    /**
     * The bounded, non-leaking text returned as the sole content item of a post-validation
     * {@link McpToolInterceptor} rejection. SSE was already selected before
     * this stage runs (invocation always follows {@link #selectSse}), so — like a stage 1 schema
     * rejection and a stage 2–4 {@link McpInputRejectionException} — this settles as a bounded
     * text-only {@code isError=true} tool result through {@link #writeToolResult}, never a JSON-RPC
     * protocol error. Carries no interceptor class name, reason, or exception text.
     */
    private static final String TOOL_INTERCEPTOR_REJECTED_MESSAGE = "Tool call rejected";

    /**
     * The bounded, non-leaking text returned as the sole content item of a stage-1 (schema) rejection
     * — the bounded invalid-arguments/tool-error outcome. Deliberately generic rather than
     * echoing the failing keyword or property: the compiled validator's {@code OutputUnit} detail is
     * diagnostic-only and never reaches the wire, matching {@link
     * McpPolicyEnforcer#unknownOrUnauthorizedError()}'s established non-leaking-message convention for
     * a different stage.
     */
    private static final String SCHEMA_REJECTION_MESSAGE = "Invalid tool arguments: schema validation failed";

    /**
     * The synthetic {@link McpAccessMode#DENY_ALL} descriptor evaluated for an unresolved {@code
     * tools/call} name. A known-but-denied name reaches {@link McpPolicyEnforcer#decide} before its
     * response is written; evaluating this placeholder for every unresolved name routes an unknown
     * name through the same decision point, so the two paths do not differ by a missing evaluation. The
     * placeholder is a static deny that settles synchronously, so a tool whose denial is decided by a
     * remote policy decision point can still take longer than an unknown name: the responses are
     * protocol-equivalent, not timing-equivalent. Never registered, never listed, never actually
     * reachable — its one and only role is to be denied.
     */
    private static final McpToolDescriptor UNKNOWN_TOOL_PLACEHOLDER_DESCRIPTOR = new McpToolDescriptor(
            McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
            null,
            "Synthetic placeholder evaluated for an unresolved tools/call name; never registered.",
            new McpToolAnnotations(true, false, true, false),
            "{}",
            null,
            new McpToolAccess(McpAccessMode.DENY_ALL, List.of(), null));

    private final McpRequestDispatcher dispatcher;
    private final McpToolRegistry toolRegistry;
    private final McpPolicyEnforcer policyEnforcer;
    private final McpToolAdmission toolAdmission;
    private final List<McpToolInterceptor> orderedToolInterceptors;
    private final McpResponseWriter responseWriter;
    private final McpFailureHandling failureHandling;

    /**
     * Creates the handler.
     *
     * @param dispatcher the dispatcher whose shared decision seam, unknown-or-unauthorized reply and
     *     tool-result normalization this handler uses
     * @param toolRegistry the immutable tool registry
     * @param policyEnforcer the policy enforcer that decides the synthetic unknown-tool placeholder
     * @param toolAdmission the tool admission stage
     * @param orderedToolInterceptors the tool interceptors in their validated composition order
     * @param responseWriter the dispatcher's response writer
     * @param failureHandling the translation and classification of a failed invocation
     */
    McpToolsCallHandler(
            McpRequestDispatcher dispatcher,
            McpToolRegistry toolRegistry,
            McpPolicyEnforcer policyEnforcer,
            McpToolAdmission toolAdmission,
            List<McpToolInterceptor> orderedToolInterceptors,
            McpResponseWriter responseWriter,
            McpFailureHandling failureHandling) {
        this.dispatcher = dispatcher;
        this.toolRegistry = toolRegistry;
        this.policyEnforcer = policyEnforcer;
        this.toolAdmission = toolAdmission;
        this.orderedToolInterceptors = orderedToolInterceptors;
        this.responseWriter = responseWriter;
        this.failureHandling = failureHandling;
    }

    /**
     * Resolves, reauthorizes, and dispatches one zero-argument {@code tools/call} request.
     *
     * <p>A structurally missing/blank name, an unresolved name, or a denied decision all settle
     * through {@link McpRequestDispatcher#writeUnknownOrUnauthorized} — the exact same JSON response {@code tools/list}
     * produces for an invalid cursor — before any invocation is attempted. Only a known, authorized
     * call reaches {@link #invokeAndRespond}.
     *
     * <p>An unresolved name is never short-circuited straight to that response: it is first evaluated
     * against {@link #UNKNOWN_TOOL_PLACEHOLDER_DESCRIPTOR} through the same {@link
     * McpPolicyEnforcer#decide} decision point a known-but-denied name reaches, so both paths reach
     * the same decision point. The two responses are protocol-equivalent (same code, message and HTTP
     * status); their timing can still differ when a remote policy decision point is in the path, because
     * the placeholder settles synchronously. The terminal event for
     * an unresolved name carries {@link McpRequestTerminalEvent#UNKNOWN_TOOL_NAME}, never the
     * caller-supplied string: an unresolved name touches no real {@link McpToolDescriptor}, so nothing
     * bounds it except the wire's own 20,000,000-char string limit, and it would otherwise reach every
     * lifecycle observer and listener verbatim.
     *
     * @param context the request context
     * @param envelope the validated {@code tools/call} request envelope
     * @param security the established security snapshot, recorded on the terminal event
     */
    void writeToolsCall(RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security) {
        // The settlement guard, mirroring writeToolsList's own entry check for this sibling
        // stage.
        if (isSettled(context)) {
            return;
        }
        if (!(McpProtocolCodec.paramsOf(envelope).get("name") instanceof String toolName) || toolName.isBlank()) {
            dispatcher.writeUnknownOrUnauthorized(
                    context, envelope, security, McpMethod.TOOLS_CALL, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME);
            return;
        }
        McpToolInvoker invoker = toolRegistry.invokersByName().get(toolName);
        // establishedSecurityContext() (never null) rather than the raw securityRuntime.current():
        // McpPolicyEnforcer#decide null-checks its caller and would throw for the null the raw runtime
        // value can carry.
        SecurityContext caller = dispatcher.establishedSecurityContext();
        if (invoker == null) {
            policyEnforcer.decide(UNKNOWN_TOOL_PLACEHOLDER_DESCRIPTOR, caller).onComplete(ar -> {
                // The settlement guard — a disconnect/reset can settle this request while
                // this synthetic-placeholder decision is still pending.
                if (isSettled(context)) {
                    return;
                }
                // A real policy evaluation occurred — against the synthetic
                // placeholder, exactly like a known-but-denied name — so its summary is recorded
                // like every other actual decision, even though ar.result() here is always a
                // denial. ar.failed() never happens per McpPolicyEnforcer#decide's own contract
                // (defended below for the same reason the sibling branch defends it); recording
                // nothing on that unreachable branch matches "authorization is present only
                // after an actual policy evaluation".
                if (ar.succeeded()) {
                    context.put(AUTHORIZATION_KEY, McpPolicyEnforcer.summarize(ar.result()));
                }
                dispatcher.writeUnknownOrUnauthorized(
                        context, envelope, security, McpMethod.TOOLS_CALL, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME);
            });
            return;
        }
        // Stored only once the requested name resolved to a real, registry-validated
        // descriptor — never the raw caller-supplied toolName — so a later abort terminal for this
        // request (see settlementTerminal/resolvedToolNameOf) can report the real tool name instead of
        // always inventing UNKNOWN_TOOL_NAME.
        // Decided with the registry's retained descriptor, never the invoker's live one, so tools/list
        // and tools/call judge the same pinned descriptor even if an invoker publishes a different one
        // on a later descriptor() call.
        McpToolDescriptor registered = toolRegistry.descriptorsByName().get(toolName);
        context.put(RESOLVED_TOOL_NAME_KEY, registered.name());
        dispatcher.decideTool(registered, caller).onComplete(ar -> {
            // The settlement guard — this is the seam McpToolsCallDisconnectAcrossAuthorizationIT
            // pins: a disconnect/reset can settle this request while the real authorization decision is
            // still pending, and no branch below (deny, permit, or invocation) may run once it has.
            if (isSettled(context)) {
                return;
            }
            if (ar.failed()) {
                // McpPolicyEnforcer#decide never fails per its own contract; defended here so a
                // contract-violating extension cannot escape as an unhandled exception. No invocation
                // was ever attempted, so this stays a JSON (never SSE) response. No decision was ever
                // actually produced, so no summary is recorded (authorization is present only after
                // an actual policy evaluation).
                dispatcher.writeUnknownOrUnauthorized(context, envelope, security, McpMethod.TOOLS_CALL, toolName);
                return;
            }
            // Recorded for every terminal event this request still produces,
            // whether the decision denies (writeUnknownOrUnauthorized below) or permits (every
            // terminal writeToolResult/writeSseFallback eventually reaches inside invokeAndRespond).
            context.put(AUTHORIZATION_KEY, McpPolicyEnforcer.summarize(ar.result()));
            if (!ar.result().permitted()) {
                dispatcher.writeUnknownOrUnauthorized(context, envelope, security, McpMethod.TOOLS_CALL, toolName);
                return;
            }
            Set<String> missingCapabilities = missingRequiredClientCapabilities(envelope, invoker);
            if (!missingCapabilities.isEmpty()) {
                writeMissingRequiredClientCapability(context, envelope, security, toolName, missingCapabilities);
                return;
            }
            invokeAndRespond(context, envelope, security, toolName, invoker);
        });
    }

    /** Writes the standard pre-invocation error for a tool whose client capability is absent. */
    private void writeMissingRequiredClientCapability(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            Set<String> missingCapabilities) {
        JsonObject response = McpResponseWriter.missingCapabilityResponse(
                idOf(envelope),
                MISSING_REQUIRED_CLIENT_CAPABILITY,
                "Missing required client capability",
                missingCapabilities);

        byte[] body;
        int status = 400;
        int code = MISSING_REQUIRED_CLIENT_CAPABILITY;
        try {
            body = responseWriter.encodeCapped(response);
        } catch (OutputCapExceededException overCap) {
            body = responseWriter.boundedErrorResponse(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            status = 500;
            code = INTERNAL_ERROR;
        }
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        McpRequestTerminalEvent terminal = McpTerminalEvents.rejected(
                context,
                McpMethod.TOOLS_CALL,
                toolName,
                code == INTERNAL_ERROR ? McpErrorType.SERIALIZATION : McpErrorType.PROTOCOL,
                status,
                code,
                security);
        write(context, status, body, terminal);
    }

    private static Set<String> missingRequiredClientCapabilities(JsonObject envelope, McpToolInvoker invoker) {
        Map<String, Object> clientCapabilities = McpProtocolCodec.clientCapabilitiesOf(envelope);
        Set<String> missing = new java.util.LinkedHashSet<>();
        for (String required : invoker.requiredClientCapabilities()) {
            if (!clientCapabilities.containsKey(required)) {
                missing.add(required);
            }
        }
        return Collections.unmodifiableSet(missing);
    }

    /**
     * Selects request-scoped SSE, runs stage 1 of the fixed request-time input pipeline, then
     * invokes the resolved tool directly.
     *
     * <p>The tool-admission stage runs first and answers a rate-limit rejection as JSON. Once it
     * admits the call, {@link #selectSse} runs unconditionally as the first statement of {@link
     * #invokeAfterAdmission} — strictly before {@link McpToolInvoker#prepare} is ever called — so the
     * response is committed to SSE framing before invocation begins and independently of how
     * invocation later resolves: a synchronous {@code prepare}/{@code invoke} throw and a failed
     * invocation future both settle through {@link #writeSseFallback}, never a JSON response. The
     * official schema has already admitted only an absent or object-valued {@code arguments}
     * member; explicit {@code null} and every other non-object value are rejected as {@code -32602}
     * before SSE selection.
     *
     * <p>Stage 1 — the precompiled schema validator compiled at composition — runs next, on
     * exactly this {@code arguments} tree, before {@code prepare()} is ever called: a schema rejection
     * settles through {@link #writeToolResult} as the bounded text-only {@code isError=true} outcome
     * and never invokes {@code prepare()}. Stages 2–4 (input-processing canonicalization/sanitization at
     * {@code InputLocation.PAYLOAD}, materialization through the effective mapper, and Bean Validation)
     * are the generated fixed input boundary's own responsibility inside {@code prepare()}; a stage
     * 2–4 rejection is signalled by {@link McpInputRejectionException} and settles exactly like a
     * stage-1 rejection, while any other {@code RuntimeException} from {@code prepare()} stays the
     * pre-existing internal-error fallback. A failure of {@code invoke()} is first translated through
     * the application's mapper (see {@link #answerInvocationFailure}).
     */
    private void invokeAndRespond(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            McpToolInvoker invoker) {
        // The settlement guard, entered before SSE selection and any input work — this is the
        // second of the two seams McpToolsCallDisconnectAcrossAuthorizationIT's mutation proof targets.
        if (isSettled(context)) {
            return;
        }
        Context owningContext = requestOwningContext(context);
        anchoredOnContext(toolAdmission.admit(toolName), owningContext).onComplete(admission -> {
            if (isSettled(context)) {
                return;
            }
            if (admission.failed() || admission.result() == null) {
                writeRateLimitUnavailable(context, envelope, security, toolName);
                return;
            }
            switch (admission.result().outcome()) {
                case CONTINUE -> invokeAfterAdmission(context, envelope, security, toolName, invoker);
                case QUOTA_EXCEEDED ->
                    writeRateLimitExceeded(
                            context,
                            envelope,
                            security,
                            toolName,
                            admission.result().retryAfter());
                case REJECTED ->
                    writeRateLimitResponse(
                            context, envelope, security, toolName, 503, RATE_LIMIT_UNAVAILABLE_MESSAGE, false);
                case FAILED -> writeRateLimitUnavailable(context, envelope, security, toolName);
            }
        });
    }

    private void invokeAfterAdmission(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            McpToolInvoker invoker) {
        selectSse(context);
        McpCompletionCoordinator progressCoordinator = ownedCoordinator(context);
        if (progressCoordinator != null) {
            progressCoordinator.bindProgressToken(progressTokenOf(envelope));
        }
        Map<String, Object> arguments = argumentsOf(envelope);
        if (!schemaValid(toolName, arguments)) {
            // Same rationale as above: rejected before invocation, no output reported.
            writeToolResult(
                    context,
                    envelope,
                    security,
                    toolName,
                    McpToolResult.error(SCHEMA_REJECTION_MESSAGE),
                    null,
                    McpErrorType.INPUT_VALIDATION,
                    null);
            return;
        }
        McpCompletionCoordinator coordinator = ownedCoordinator(context);
        // The coordinator owns the request's cancellation signal, fired exactly once when the
        // request settles as a disconnect, a stream reset, or a failed write. Every admitted request
        // has a coordinator by the time invocation is reached (begin() always constructs one before
        // dispatch); the fallback exists only as the same defensive null-guard the write path below
        // already uses.
        McpCancellationSignal cancellation =
                coordinator != null ? coordinator.cancellation() : NoOpCancellationSignal.INSTANCE;
        // The same request-owning context every interceptor outcome and the invocation
        // result below are re-anchored onto (see anchoredOnContext).
        Context owningContext = requestOwningContext(context);
        McpPreparedToolCall prepared;
        try {
            prepared = invoker.prepare(arguments, cancellation);
        } catch (McpInputRejectionException rejected) {
            // Stages 2-4 (generated fixed input boundary) rejected before any application handler ran;
            // this is the same bounded tool-error outcome stage 1 produces above, never the internal
            // fallback a genuine bug in prepare()/invoke() produces.
            // The generated fixed input boundary rejected before any handler ran: no output reported.
            writeToolResult(
                    context,
                    envelope,
                    security,
                    toolName,
                    McpToolResult.error(rejected.getMessage()),
                    null,
                    McpErrorType.INPUT_PROCESSING,
                    null);
            return;
        } catch (RuntimeException | StackOverflowError | LinkageError prepareFailure) {
            // invoker.prepare() (stages 2-4, the generated fixed input boundary) walks the
            // envelope-permitted 1,000-level-deep argument tree — the same depth the invocation comment
            // above already calls out as StackOverflowError-capable — and may itself invoke
            // application-supplied Bean Validation constraint code. A RuntimeException-only catch here
            // would let a native-recursion StackOverflowError escape before beginWrite is ever called:
            // no response, no terminal, no completion.
            //
            // Stage 4's default-provider fallback (McpBeanValidation's lazy
            // holder) is only reached when no application Validator is bound; on a deployment where the
            // Bean Validation provider is a runtime-scoped dependency the application never pulled in
            // (present at compile time, absent on the runtime classpath), resolving that provider throws
            // a LinkageError (e.g. NoClassDefFoundError), not a RuntimeException. Excluding it here would
            // let exactly that classpath gap strand the request with no response, no terminal, and no
            // completion, instead of yielding the same bounded SSE fallback every other stage-2-4 failure
            // already gets.
            writeSseFallback(context, envelope, security, toolName, prepareFailure);
            return;
        }
        // The ordered, fail-closed post-validation tool-interceptor stage runs here — strictly
        // after Bean Validation (prepare() above already ran it) and strictly before the generated
        // invocation (prepared.invoke() below). The context it exposes projects only the pre-dispatch
        // McpRequestContext and the resolved descriptor: no raw or normalized argument ever reaches an
        // interceptor. A rejection settles through the same bounded, SSE-framed writeToolResult path
        // stage 1 and stages 2-4 already use, and prepared.invoke() is never called.
        //
        // correlationOf(context): the same live-context snapshot every other
        // terminal-event and interceptor site on this request reads, never a hardcoded null — a tool
        // interceptor observes the same correlation the terminal event for this request will carry.
        McpToolInvocationContext toolContext = new McpToolInvocationContext(
                new McpRequestContext(
                        McpMethod.TOOLS_CALL, dispatcher.establishedSecurityContext(), correlationOf(context)),
                invoker.descriptor());
        // The prepared call's invocation context and normalized arguments are bound for a completion
        // listener's view here, after Bean Validation (prepare() above already ran it) and strictly
        // before the tool-interceptor stage. The tree is the deeply immutable one prepare() produced,
        // so nothing is copied on behalf of a listener.
        if (coordinator != null) {
            coordinator.bindToolInput(toolContext, prepared.normalizedArguments());
        }
        anchoredOnContext(runToolInterceptors(0, toolContext, owningContext, context), owningContext)
                .onComplete(interceptorResult -> {
                    if (interceptorResult.failed()) {
                        // The settlement guard, on the rejection branch — a disconnect/reset can
                        // settle this request while the tool-interceptor chain is still pending, and the
                        // rejection response below must never be written once it has.
                        if (isSettled(context)) {
                            return;
                        }
                        // The interceptor stage rejected before the handler ever ran: no output to observe.
                        writeToolResult(
                                context,
                                envelope,
                                security,
                                toolName,
                                McpToolResult.error(TOOL_INTERCEPTOR_REJECTED_MESSAGE),
                                null,
                                McpErrorType.INTERCEPTOR,
                                null);
                        return;
                    }
                    // A disconnect can race the pending tool-interceptor gate: cancellation already fired
                    // means the disconnect settlement path already published this request's terminal and
                    // completion, so invoking the tool now would run application code for a request no client
                    // will ever observe, and no response may be written.
                    if (cancellation.isCancelled()) {
                        return;
                    }
                    Future<McpToolResult<?>> result;
                    try {
                        result = prepared.invoke();
                    } catch (Throwable invokeFailure) {
                        // prepared.invoke() is the generated call directly into the application's own tool
                        // handler — the most direct lifecycle callback on this whole path. Every throwable is
                        // settled exactly like a failed future (an Error, a sneaky checked exception, a
                        // recursing handler's StackOverflowError); the failure handling itself leaves a
                        // VirtualMachineError untranslated, so it answers the internal fallback. Nothing may
                        // strand the request without a response.
                        answerInvocationFailure(
                                context, envelope, security, toolName, invoker, coordinator, invokeFailure);
                        return;
                    }
                    if (result == null) {
                        // Mirrors runRequestInterceptors/runToolInterceptors' own null-returned-future guard
                        // (~1038, ~1081): a well-behaved McpPreparedToolCall#invoke never returns null, but a
                        // non-compliant one must not be allowed to NPE uncaught out of anchoredOnContext below
                        // and strand the request with no response, no terminal, and no completion.
                        writeSseFallback(
                                context,
                                envelope,
                                security,
                                toolName,
                                new NullPointerException(prepared.getClass().getName() + "#invoke returned null"));
                        return;
                    }
                    anchoredOnContext(result, owningContext).onComplete(ar -> {
                        // The settlement guard, before any normalization/output work — a
                        // disconnect/reset can settle this request while the invocation future is still
                        // pending, and no branch below (failure fallback, normalization, schema validation,
                        // or the terminal write) may run once it has.
                        if (isSettled(context)) {
                            return;
                        }
                        if (ar.failed()) {
                            answerInvocationFailure(
                                    context, envelope, security, toolName, invoker, coordinator, ar.cause());
                            return;
                        }
                        if (ar.result() == null) {
                            writeSseFallback(
                                    context, envelope, security, toolName, new NullPointerException("tool result"));
                            return;
                        }
                        settleHandlerResult(context, envelope, security, toolName, invoker, ar.result(), coordinator);
                    });
                });
    }

    /**
     * Answers a failed invocation: the generated call throwing, or its future failing. The failure is translated
     * through the application's mapper; a translation to (or a failure carrying, within the bounded cause walk) an
     * {@code McpToolErrorException} answers with its error result on the handler-result path, exactly as if the
     * handler had returned it. Every other failure keeps the internal fallback's classification. Settling that
     * result never translates again: what it throws takes the handler-result path's own fallbacks.
     */
    private void answerInvocationFailure(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            McpToolInvoker invoker,
            @Nullable McpCompletionCoordinator coordinator,
            Throwable failure) {
        McpFailureHandling.Resolution resolution = failureHandling.resolve(failure, toolName);
        if (resolution.toolErrorResult() != null) {
            settleHandlerResult(
                    context, envelope, security, toolName, invoker, resolution.toolErrorResult(), coordinator);
            return;
        }
        writeSseFallback(context, envelope, security, toolName, resolution.failure());
    }

    /**
     * Settles a complete tool result on the handler-result path: the result the handler returned, or the error
     * result of a translated failure.
     *
     * <p>Every complete result is normalized exactly once — bounded by mcp.output.maxBytes as bytes are produced,
     * exactly like the terminal write — validated against the advertised output schema, encoded into the bounded
     * terminal envelope, reported through the completion view's toolOutput only once that envelope exists, and only
     * then handed to the single terminal writer. The raw application value is converted to its bounded,
     * JSON-compatible canonical shape here — once — and that exact same value is reused for schema validation and
     * the wire embed; nothing downstream re-serializes the original application object. {@link #writeToolResult}
     * arms the output, strictly after its own encodeCapped call succeeds, so a listener can never see a value the
     * wire cap or the schema check would still reject.
     */
    private void settleHandlerResult(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            McpToolInvoker invoker,
            McpToolResult<?> toolResult,
            @Nullable McpCompletionCoordinator coordinator) {
        Object normalizedOutput;
        try {
            normalizedOutput = dispatcher.normalizeStructuredContent(invoker, toolResult.structuredContent());
        } catch (RuntimeException | StackOverflowError serializationFailure) {
            // This boundary owns only the sole raw-value serialization and bounded-byte reparse.
            // Byte/token exhaustion, cyclic or non-finite output, and recursion are therefore
            // serialization failures, never generic handler failures.
            writeSseFallback(context, envelope, security, toolName, serializationFailure, McpErrorType.SERIALIZATION);
            return;
        }
        try {
            if (!outputSchemaValid(toolName, normalizedOutput)) {
                // The schema-invalid value never reaches writeToolResult/encodeCapped: it is rejected
                // here, before any wire byte is produced and before the output is armed, so an invalid
                // structured result never reaches the wire or a listener's view.
                writeOutputValidationFailure(context, envelope, security, toolName);
                return;
            }
            writeToolResult(
                    context,
                    envelope,
                    security,
                    toolName,
                    toolResult,
                    normalizedOutput,
                    McpErrorType.HANDLER,
                    coordinator);
        } catch (RuntimeException | StackOverflowError downstreamFailure) {
            // Schema infrastructure, observation, and other callbacks after normalization are not
            // serialization failures. Keep their existing internal classification.
            writeSseFallback(context, envelope, security, toolName, downstreamFailure);
        }
    }

    private void writeRateLimitExceeded(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            Optional<Duration> retryAfter) {
        retryAfter.ifPresent(duration -> context.response().putHeader("Retry-After", retryAfterSeconds(duration)));
        writeRateLimitResponse(context, envelope, security, toolName, 429, RATE_LIMIT_EXCEEDED_MESSAGE, false);
    }

    private void writeRateLimitUnavailable(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security, String toolName) {
        writeRateLimitResponse(context, envelope, security, toolName, 503, RATE_LIMIT_UNAVAILABLE_MESSAGE, true);
    }

    private void writeRateLimitResponse(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            int status,
            String message,
            boolean failed) {
        byte[] body;
        try {
            body = responseWriter.encodeCapped(McpResponseWriter.errorResponse(idOf(envelope), RATE_LIMITED, message));
        } catch (OutputCapExceededException overCap) {
            body = responseWriter.boundedErrorResponse(null, RATE_LIMITED, message);
        }
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        context.response().putHeader("Cache-Control", "no-store");
        McpRequestTerminalEvent terminal = failed
                ? McpTerminalEvents.failed(
                        context,
                        McpMethod.TOOLS_CALL,
                        toolName,
                        McpErrorType.RATE_LIMIT,
                        status,
                        RATE_LIMITED,
                        security)
                : McpTerminalEvents.rejected(
                        context,
                        McpMethod.TOOLS_CALL,
                        toolName,
                        McpErrorType.RATE_LIMIT,
                        status,
                        RATE_LIMITED,
                        security);
        write(context, status, body, terminal);
    }

    private static String retryAfterSeconds(Duration retryAfter) {
        long seconds = retryAfter.getSeconds() + (retryAfter.getNano() > 0 ? 1L : 0L);
        return Long.toString(Math.max(1L, Math.min(seconds, MAX_RETRY_AFTER_SECONDS)));
    }

    /**
     * Runs the ordered post-validation tool-interceptor chain sequentially from {@code index},
     * short-circuiting at the first rejection: a synchronous
     * {@link McpToolInterceptor#beforeInvocation} throw, a {@code null} returned future, and a future
     * that resolves failed all fail closed the same way — the next interceptor is never invoked and
     * the generated invocation never runs. An empty ordered chain (the zero-interceptor composition)
     * succeeds immediately. Mirrors {@link McpRequestDispatcher#runRequestInterceptors} exactly, reusing the same
     * ordering
     * and fail-closed semantics for this second, later stage.
     *
     * @param index the next interceptor to run, in {@link #orderedToolInterceptors} order
     * @param toolContext the immutable, argument-free descriptor snapshot every interceptor in the
     *     chain observes
     * @param owningContext the request's owning Vert.x context, threaded through so every
     *     interceptor's returned future is re-anchored onto it before the
     *     next interceptor is ever invoked
     * @param context the request context, threaded through so each per-hop compose can check the
     *     settlement guard before advancing to the next interceptor
     * @return a future that succeeds once every interceptor has permitted, or fails with the first
     *     rejection's cause
     */
    private Future<Void> runToolInterceptors(
            int index, McpToolInvocationContext toolContext, Context owningContext, RoutingContext context) {
        if (index >= orderedToolInterceptors.size()) {
            return Future.succeededFuture();
        }
        McpToolInterceptor interceptor = orderedToolInterceptors.get(index);
        Future<Void> outcome;
        try {
            outcome = interceptor.beforeInvocation(toolContext);
        } catch (RuntimeException | StackOverflowError thrown) {
            // Mirrors runRequestInterceptors above — interceptor.beforeInvocation is the same
            // class of application-supplied lifecycle callback, and a StackOverflowError from it is no
            // less able to strand this request than one from the invocation or terminal-write callbacks.
            return Future.failedFuture(thrown);
        }
        if (outcome == null) {
            return Future.failedFuture(
                    new NullPointerException(interceptor.getClass().getName() + "#beforeInvocation returned null"));
        }
        // Mirrors runRequestInterceptors above — outcome is application-origin and must
        // be re-anchored before the next interceptor's own beforeInvocation is invoked from it.
        return anchoredOnContext(outcome, owningContext).compose(ignored -> {
            // Mirrors runRequestInterceptors above — the settlement guard, checked between
            // hops, so a disconnect/reset that settles this request while one tool interceptor's
            // future is still pending stops the chain from advancing to the next.
            if (isSettled(context)) {
                return Future.succeededFuture();
            }
            return runToolInterceptors(index + 1, toolContext, owningContext, context);
        });
    }

    /**
     * Selects request-scoped SSE for this response: mutates the buffered response headers only — no
     * byte reaches the wire from this call, since Vert.x defers sending headers until the first
     * {@code write}/{@code end}. Standard progress notifications may then be written before the
     * terminal result when the client supplied a progress token.
     */
    private static void selectSse(RoutingContext context) {
        context.response().putHeader("content-type", EVENT_STREAM_CONTENT_TYPE);
        context.response().putHeader("X-Accel-Buffering", "no");
        context.response().setChunked(true);
        context.put(SSE_SELECTED_KEY, Boolean.TRUE);
    }

    /**
     * Runs stage 1 of the fixed request-time input pipeline: validates {@code
     * arguments} against {@code toolName}'s precompiled input schema.
     *
     * <p>Never compiles a schema or a validator here — {@link McpSchemaRegistry} compiled every
     * validator exactly once, at composition, from {@link McpToolRegistry}'s descriptor set;
     * this call only invokes the already-compiled instance. {@code toolName} is guaranteed present in
     * {@link McpToolRegistry#schemaRegistry()} because {@link #writeToolsCall} only reaches this method
     * once a {@link McpToolInvoker} for {@code toolName} was already resolved from the same registry
     * the schema registry was compiled from.
     *
     * @param toolName the resolved tool's name
     * @param arguments the {@code tools/call} argument tree, as {@link #argumentsOf} normalizes it
     * @return {@code true} when {@code arguments} satisfies the tool's input schema
     */
    private boolean schemaValid(String toolName, Map<String, Object> arguments) {
        Validator inputValidator = toolRegistry.schemaRegistry().inputValidator(toolName);
        return inputValidator.validate(new JsonObject(arguments)).getValid();
    }

    /**
     * Runs the output stage's schema-validation gate: validates an already-normalized structured
     * value against {@code toolName}'s precompiled output validator, when the tool publishes a
     * structured output schema.
     *
     * <p>Never compiles a schema or a validator here — {@link McpSchemaRegistry} compiled every output
     * validator exactly once, at composition, alongside the input validators; this call only
     * invokes the already-compiled instance. A tool with no declared output schema, or a {@code null}
     * normalized value (a text-only or structured-content-free result), is trivially valid: there is
     * nothing to validate.
     *
     * @param toolName the resolved tool's name
     * @param normalizedValue the value {@link McpRequestDispatcher#normalizeStructuredContent} already produced, or
     * {@code
     *     null}
     * @return {@code true} when {@code normalizedValue} is {@code null}, the tool declares no output
     *     schema, or {@code normalizedValue} satisfies the declared output schema
     */
    private boolean outputSchemaValid(String toolName, @Nullable Object normalizedValue) {
        if (normalizedValue == null) {
            return true;
        }
        return toolRegistry
                .schemaRegistry()
                .outputValidator(toolName)
                .map(validator -> validator.validate(normalizedValue).getValid())
                .orElse(true);
    }

    /**
     * Settles a schema-invalid structured result through the bounded, non-leaking internal-error
     * fallback: the invalid value is never embedded in a response, so it never reaches the wire,
     * and — because {@link #invokeAndRespond} calls this before arming the output — it
     * never reaches a listener's view either. Mirrors {@link #writeSseFallback}'s degrade-to-id-less
     * shape, framed as SSE since SSE was already selected before invocation began.
     *
     * @param context the request context
     * @param envelope the validated request envelope whose id is echoed when it fits the cap
     * @param security the established security snapshot, recorded on the terminal event
     * @param toolName the resolved tool's name, recorded on the terminal event
     */
    private void writeOutputValidationFailure(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security, String toolName) {
        // boundedErrorResponse serializes the id-bearing attempt through the capped stream and
        // degrades to the id-less internal error, itself encoded the same bounded way, only when that
        // attempt also exceeds the cap.
        byte[] fallback =
                responseWriter.boundedSseErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpTerminalEvents.failed(
                context, McpMethod.TOOLS_CALL, toolName, McpErrorType.OUTPUT_VALIDATION, 500, INTERNAL_ERROR, security);
        writeSse(context, 500, fallback, terminal);
    }

    /**
     * Normalizes the {@code tools/call} {@code arguments} member to a bounded, non-null map. An absent
     * member normalizes to the immutable empty map ({@code {}}); the official per-method schema already
     * guaranteed that any present member is an object. The defensive explicit-{@code null} branch is
     * unreachable on the dispatch path because {@code null} is rejected as {@code -32602} before SSE
     * selection. A present object is the decoded {@code Map<String, Object>} itself: nested objects are
     * {@code Map}, arrays {@code List}, and every number keeps the exact value the request reader decoded.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> argumentsOf(JsonObject envelope) {
        Object arguments = McpProtocolCodec.paramsOf(envelope).get("arguments");
        if (arguments == null) {
            return Map.of();
        }
        return (Map<String, Object>) arguments;
    }

    /**
     * Writes a completed {@code CallToolResult}, bounding serialization at {@code mcp.output.maxBytes}
     * exactly like discovery and {@code tools/list}, and always through {@link McpRequestDispatcher#writeSse} — SSE was
     * already selected in {@link #invokeAndRespond} before this method is ever reached.
     *
     * <p>{@code normalizedStructuredContent} is the already-normalized, already-schema-validated value
     * {@link #invokeAndRespond} computed exactly once; this method never re-derives it from
     * {@code result.structuredContent()} and never re-serializes the original application value. Every
     * call site that never carries structured content (a schema, input-processing, or interceptor
     * rejection) passes {@code null}, matching {@code result}'s own {@code null} structured content.
     *
     * <p>{@code errorType} classifies the terminal event recorded when {@code result.isError()} is
     * {@code true}, so a caller-side rejection is never misclassified as a genuine handler fault (the
     * frozen lifecycle algebra distinguishes {@link McpErrorType#INPUT_VALIDATION} (stage 1 schema
     * rejection), {@link McpErrorType#INPUT_PROCESSING} (stages 2-4 {@link McpInputRejectionException}),
     * and {@link McpErrorType#HANDLER} (the tool actually ran and returned an error)). {@link
     * McpErrorType#INTERCEPTOR} is a distinct case: because the tool-interceptor stage runs before any
     * handler invocation, a rejection there settles as {@link McpOutcome#REJECTED}/{@code
     * resultType=NONE} on the terminal event even though the wire body is the same bounded, SSE-framed,
     * text-only {@code isError=true} tool result every other rejection at this method produces — the
     * response bytes never distinguish the stages, only the internal lifecycle classification does.
     * Ignored when {@code result.isError()} is {@code false}, since a successful result is always
     * classified {@link McpOutcome#SUCCESS}/{@link McpErrorType#NONE} regardless of which stage called
     * this method.
     *
     * <p>{@code coordinator} is non-{@code null} only for the one call site that reaches this method
     * after an actual invocation completed (the caller in {@link #invokeAndRespond}'s {@code
     * result.onComplete} handler); every earlier-stage rejection (malformed arguments, input-schema,
     * input-processing, tool-interceptor) passes {@code null}, since no handler ever ran and there is
     * no output value to report. When given, the normalized result is armed here, strictly after
     * {@link McpResponseWriter#encodeSseCapped} has successfully produced the bounded terminal envelope, and the
     * terminal
     * writer makes it visible to completion listeners only once this write has won the coordinator's
     * first-observed-wins settlement race and carries the result itself. A listener only ever sees a
     * value the client's connection is still receiving, never one the cap, the output-schema check
     * (already run by the caller before this method), or a settlement that beat this write to the
     * coordinator would suppress.
     *
     * @param coordinator the request's completion coordinator, or {@code null} when this call site
     *     never reports an output value
     */
    private void writeToolResult(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            McpToolResult<?> result,
            @Nullable Object normalizedStructuredContent,
            McpErrorType errorType,
            @Nullable McpCompletionCoordinator coordinator) {
        byte[] payload;
        try {
            payload = responseWriter.encodeSseCapped(
                    responseWriter.toolCallResponse(idOf(envelope), result, normalizedStructuredContent));
        } catch (OutputCapExceededException overCap) {
            writeSseFallback(context, envelope, security, toolName, overCap, McpErrorType.SERIALIZATION);
            return;
        } catch (JsonCodecException refused) {
            // A value the canonical writer refuses (a decimal beyond the plain-form scale) is a
            // serialization failure, exactly like an over-cap value.
            writeSseFallback(context, envelope, security, toolName, refused, McpErrorType.SERIALIZATION);
            return;
        }
        McpRequestTerminalEvent terminal = toolResultTerminal(context, security, toolName, result, errorType);
        // Armed before the write and made visible by the writer only once this write has won
        // beginWrite's settlement race and carries the result itself (not a bounded error that
        // replaced it): a prior disconnect or reset settlement means the client never received this
        // value, so no listener may see it either.
        if (coordinator != null) {
            coordinator.armToolOutput(normalizedStructuredContent);
        }
        try {
            writeSse(context, 200, payload, terminal);
        } finally {
            // Whatever the write did, an armed result must not be promoted by a later write.
            if (coordinator != null) {
                coordinator.disarmToolOutput();
            }
        }
    }

    /**
     * Builds the terminal event for {@link #writeToolResult}, applying the frozen lifecycle algebra:
     * a successful result is always {@link McpOutcome#SUCCESS}, an {@link McpErrorType#INTERCEPTOR}
     * rejection is {@link McpOutcome#REJECTED} with {@code resultType=NONE} (no handler ever ran), and
     * every other error classification ({@link McpErrorType#INPUT_VALIDATION}, {@link
     * McpErrorType#INPUT_PROCESSING}, {@link McpErrorType#HANDLER}) is a completed {@link
     * McpOutcome#TOOL_ERROR}.
     */
    private static McpRequestTerminalEvent toolResultTerminal(
            RoutingContext context,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            McpToolResult<?> result,
            McpErrorType errorType) {
        if (!result.isError()) {
            return McpTerminalEvents.success(context, McpMethod.TOOLS_CALL, toolName, 200, security);
        }
        if (errorType == McpErrorType.INTERCEPTOR) {
            return McpTerminalEvents.rejected(context, McpMethod.TOOLS_CALL, toolName, errorType, 200, null, security);
        }
        return McpTerminalEvents.toolError(context, McpMethod.TOOLS_CALL, toolName, errorType, 200, security);
    }

    /**
     * Settles an invocation-path failure — a synchronous {@code prepare} throw, an untranslated
     * {@code invoke} failure, a null direct result, or a failure while settling a result — through
     * the bounded pre-encoded internal-error fallback, framed as SSE: SSE was already selected before
     * invocation began, and the response never falls back to JSON after that point.
     */
    private void writeSseFallback(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            Throwable cause) {
        writeSseFallback(context, envelope, security, toolName, cause, McpErrorType.INTERNAL);
    }

    /** Settles one invocation-path failure with its operation-owned lifecycle classification. */
    private void writeSseFallback(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            Throwable cause,
            McpErrorType errorType) {
        HandlerFailureMapping mapping = errorType == McpErrorType.INTERNAL
                ? classifyHandlerFailure(cause)
                : HandlerFailureMapping.internal(errorType);
        boolean responseCommitted = context.response().headWritten();
        if (!responseCommitted) {
            mapping.retryAfter()
                    .ifPresent(duration -> context.response().putHeader("Retry-After", retryAfterSeconds(duration)));
            if (mapping.noStore()) {
                context.response().putHeader("Cache-Control", "no-store");
            }
        }
        // boundedSseErrorResponse serializes through the capped stream rather than materializing the
        // full response before measuring it. The selected mapping is still recorded on the terminal
        // event after SSE has committed, while the write status is kept at the transport's already
        // committed status in that case.
        byte[] fallback =
                responseWriter.boundedSseErrorResponse(idOf(envelope), mapping.protocolCode(), mapping.message());
        McpRequestTerminalEvent terminal = mapping.rejected()
                ? McpTerminalEvents.rejected(
                        context,
                        McpMethod.TOOLS_CALL,
                        toolName,
                        mapping.errorType(),
                        mapping.httpStatus(),
                        mapping.protocolCode(),
                        security)
                : McpTerminalEvents.failed(
                        context,
                        McpMethod.TOOLS_CALL,
                        toolName,
                        mapping.errorType(),
                        mapping.httpStatus(),
                        mapping.protocolCode(),
                        security);
        int writeStatus = responseCommitted ? context.response().getStatusCode() : mapping.httpStatus();
        writeSse(context, writeStatus, fallback, terminal);
    }

    /**
     * Classifies a failure by the nearest rate-limit or resilience exception within the bounded cause walk; an
     * {@code McpToolErrorException} is not recognized here, so outside an invocation failure it is internal.
     */
    private static HandlerFailureMapping classifyHandlerFailure(Throwable failure) {
        Throwable recognized = McpFailureHandling.nearestRecognized(failure, false);
        if (recognized instanceof dev.vertique.core.exception.TooManyRequestsException rateLimited) {
            return new HandlerFailureMapping(
                    McpErrorType.RATE_LIMIT,
                    429,
                    RATE_LIMITED,
                    RATE_LIMIT_EXCEEDED_MESSAGE,
                    rateLimited.retryAfter(),
                    true,
                    true);
        }
        if (recognized instanceof RateLimitUnavailableException) {
            return new HandlerFailureMapping(
                    McpErrorType.RATE_LIMIT,
                    503,
                    RATE_LIMITED,
                    RATE_LIMIT_UNAVAILABLE_MESSAGE,
                    Optional.empty(),
                    true,
                    true);
        }
        if (recognized instanceof ResilienceTimeoutException) {
            return new HandlerFailureMapping(
                    McpErrorType.TIMEOUT,
                    504,
                    INTERNAL_ERROR,
                    RESILIENCE_TIMEOUT_MESSAGE,
                    Optional.empty(),
                    true,
                    false);
        }
        if (recognized instanceof ResilienceUnavailableException) {
            return new HandlerFailureMapping(
                    McpErrorType.INTERNAL,
                    503,
                    INTERNAL_ERROR,
                    RESILIENCE_UNAVAILABLE_MESSAGE,
                    Optional.empty(),
                    true,
                    false);
        }
        return HandlerFailureMapping.internal(McpErrorType.INTERNAL);
    }

    private record HandlerFailureMapping(
            McpErrorType errorType,
            int httpStatus,
            int protocolCode,
            String message,
            Optional<Duration> retryAfter,
            boolean noStore,
            boolean rejected) {

        private HandlerFailureMapping {
            Objects.requireNonNull(errorType, "errorType");
            Objects.requireNonNull(message, "message");
            Objects.requireNonNull(retryAfter, "retryAfter");
        }

        private static HandlerFailureMapping internal(McpErrorType errorType) {
            return new HandlerFailureMapping(
                    errorType, 500, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE, Optional.empty(), false, false);
        }
    }
}
