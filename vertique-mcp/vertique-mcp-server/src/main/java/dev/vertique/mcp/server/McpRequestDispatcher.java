// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static dev.vertique.mcp.server.McpTerminalEvents.classifiedMethodOf;
import static dev.vertique.mcp.server.McpTerminalEvents.correlationOf;
import static dev.vertique.mcp.server.McpTerminalEvents.startedAt;
import static dev.vertique.mcp.server.McpTerminalEvents.terminalForResponseBudget;
import static dev.vertique.mcp.server.McpTerminalEvents.toolNameFor;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.correlation.CorrelationContext;
import dev.vertique.core.correlation.TraceReference;
import dev.vertique.core.exception.TechnicalException;
import dev.vertique.core.extension.ExtensionPhase;
import dev.vertique.core.extension.ObserverFailureReporter;
import dev.vertique.core.extension.OrderedExtension;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.correlation.CorrelationContextFactory;
import dev.vertique.json.JsonReadLimits;
import dev.vertique.json.ProtocolJsonProfiles;
import dev.vertique.mcp.interceptor.McpRequestContext;
import dev.vertique.mcp.interceptor.McpRequestInterceptor;
import dev.vertique.mcp.interceptor.McpToolInterceptor;
import dev.vertique.mcp.lifecycle.McpAuthorizationSummary;
import dev.vertique.mcp.lifecycle.McpErrorType;
import dev.vertique.mcp.lifecycle.McpMethod;
import dev.vertique.mcp.lifecycle.McpRequestCompletedListener;
import dev.vertique.mcp.lifecycle.McpRequestLifecycleObserver;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.lifecycle.McpTransportOutcome;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpExceptionMapper;
import dev.vertique.mcp.tool.McpInputRejectionException;
import dev.vertique.mcp.tool.McpStructuredOutputWriter;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.rest.core.config.HttpConfig;
import dev.vertique.rest.core.events.RequestCompletionRecorder;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
import dev.vertique.rest.core.request.AcceptNegotiator;
import dev.vertique.rest.core.request.MediaType;
import dev.vertique.rest.core.security.SecurityRuntime;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityContextSnapshot;
import dev.vertique.security.SecurityContexts;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.AuthorizationDecision;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClosedException;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Dispatches the bounded discovery endpoint over the hardened stateless HTTP contract.
 *
 * <p>The dispatcher wires the framework-owned strict codec onto the live request path, enforces the
 * method/origin/content-type/accept admission checks, registers the disconnect/reset settlement seam,
 * and bounds the response write at {@code mcp.output.maxBytes}. Unless {@code mcp.requestDeadlineMs}
 * is configured, MCP arms no whole-request deadline of its own (see {@link #armRequestDeadline}):
 * transport liveness is meant to come from the shared {@link HttpConfig} idle/read-idle
 * timeouts, so an idle or slow connection is closed by the shared HTTP layer and reaches this
 * dispatcher through the ordinary disconnect/reset settlement path — <strong>but only when at
 * least one of those two qualifying timeouts is actually armed</strong>. {@code
 * http.writeIdleTimeoutSeconds} does not qualify on its own: it fires only while a write is actually
 * in flight, so it cannot reclaim a connection that opens and then never reads or writes again. Both
 * qualifying timeouts default to {@code 0} ("disabled"), so this bound is not automatic: {@link
 * McpServerConfigValidator} refuses to start an enabled mount unless at least one of {@code
 * http.idleTimeoutSeconds} / {@code http.readIdleTimeoutSeconds} is nonzero, and that startup gate —
 * not the default configuration — is what makes this dispatcher's liveness claim true for every mount
 * that actually runs.
 *
 * <p><strong>Stages.</strong> This class is the entry: it owns cheap admission, {@link #begin}, the
 * envelope decode and official-params check through {@link McpProtocolCodec}, negotiation, the
 * request-interceptor stage, the failure and deadline paths, settlement and the single terminal writer.
 * Once the request interceptors permit a request, it hands the request to one package-private handler
 * per method: {@link McpDiscoverHandler}, {@link McpToolsListHandler} or {@link McpToolsCallHandler}.
 * {@link McpResponseWriter} builds and encodes every reply, and {@link McpTerminalEvents} builds every
 * terminal event. The handlers reach back to this class for the shared authorization decision, the
 * unknown-or-unauthorized reply, the terminal writer and the tool-result normalization.
 *
 * <p>{@code tools/call} ({@link McpToolsCallHandler}) resolves the requested name through the immutable {@link
 * McpToolRegistry}, reauthorizes the resolved descriptor through {@link McpPolicyEnforcer#decide}
 * exactly like {@code tools/list}, and maps an unknown name or a denied decision to the same
 * {@code -32602} JSON response {@link #writeUnknownOrUnauthorized} already produces — no tool is ever
 * invoked on that path. Only once a call is known, authorized, carries the client capabilities its
 * tool requires and passes tool admission (a missing capability or an admission rejection is answered
 * as JSON first) does the handler select request-scoped SSE ({@code text/event-stream}, {@code
 * X-Accel-Buffering: no}) — unconditionally, before {@link McpToolInvoker#prepare} runs, so the
 * response is committed to SSE framing regardless of how invocation later resolves and never falls
 * back to JSON afterward — and only then runs stage 1 of the fixed request-time input pipeline: the
 * precompiled input schema validator compiled at composition. A schema rejection settles as the bounded text-only {@code
 * isError=true} tool-error outcome without ever calling {@code prepare()}. Only once schema validation
 * passes does the handler invoke the generated invoker directly (no reflection); {@code prepare()}
 * itself then owns stages 2–4 (input-processing canonicalization/sanitization, materialization, Bean
 * Validation), signalling a rejection there through {@link McpInputRejectionException}. Every complete
 * result is then normalized exactly once, bounded at {@code mcp.output.maxBytes} as bytes
 * are produced, validated against the tool's advertised output schema before exposure, encoded into the
 * same bounded terminal envelope, reported through the completion view's {@code toolOutput} only once that
 * envelope exists, and only then handed to the single terminal writer — a fixed order.
 */
@Singleton
final class McpRequestDispatcher {
    private static final String DISCOVER_METHOD = "server/discover";
    private static final String TOOLS_LIST_METHOD = "tools/list";
    private static final String TOOLS_CALL_METHOD = "tools/call";

    static final String JSON_CONTENT_TYPE = "application/json";
    static final String EVENT_STREAM_CONTENT_TYPE = "text/event-stream";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse(JSON_CONTENT_TYPE);
    private static final MediaType EVENT_STREAM_MEDIA_TYPE = MediaType.parse(EVENT_STREAM_CONTENT_TYPE);
    private static final int MAX_PROGRESS_TOKEN_BYTES = 4_096;

    static final int PARSE_ERROR = -32700;
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INTERNAL_ERROR = -32603;
    static final int MISSING_REQUIRED_CLIENT_CAPABILITY = -32021;
    /** Server-defined rate-limit code; distinct from every code the protocol schema defines. */
    static final int RATE_LIMITED = -32010;

    /**
     * The standard, non-leaking message paired with {@link #INTERNAL_ERROR}. This class redeclares
     * every codec-classified code/message it needs locally (see {@link #NEGOTIATION_MISMATCH} below)
     * because the codec has no serializer: every error response is built and encoded here through the
     * capped stream (see {@link McpResponseWriter#boundedErrorResponse}).
     */
    static final String INTERNAL_ERROR_MESSAGE = "Internal error";

    /**
     * The bounded JSON-RPC server-error-range code {@link McpProtocolCodec#validateNegotiation} settles
     * a protocol-negotiation failure as (header/body mismatch is HTTP 400 with -32020). Mirrors
     * {@link McpProtocolCodec}'s own private constant of the same value —
     * this class already redeclares every other codec-classified code above for the same reason: {@link
     * #httpStatusFor} needs it locally. An unsupported protocol version is the one negotiation failure
     * that is not this code: it is {@link McpProtocolCodec#UNSUPPORTED_PROTOCOL_VERSION} ({@code
     * -32022}).
     */
    static final int NEGOTIATION_MISMATCH = -32020;

    /**
     * The bounded JSON-RPC server-error-range code a pre-dispatch {@link McpRequestInterceptor}
     * rejection settles as (a request-interceptor rejection always returns JSON). Reserved
     * strictly for this stage, distinct from the protocol (-3270x/-3260x) and tool-authorization
     * (-32602) codes above.
     */
    static final int INTERCEPTOR_REJECTED = -32001;

    /**
     * The standard, non-leaking message paired with {@link #INTERCEPTOR_REJECTED}: no interceptor
     * class name, reason, or exception text ever reaches the wire.
     */
    private static final String INTERCEPTOR_REJECTED_MESSAGE = "Request rejected";

    /**
     * The canonical anonymous {@link SecurityContext} — {@code PrincipalType.ANONYMOUS} actor,
     * {@code none} authentication method, empty claims — synthesized by {@link
     * #establishedSecurityContext()} when no context is yet bound, matching {@code
     * McpIdentityEstablisher}'s own anonymous-binding shape for an unconfigured scheme.
     */
    private static final SecurityContext CANONICAL_ANONYMOUS =
            SecurityContexts.unauthenticated(SecurityIdentity.anonymous());

    private static final String KEY_PREFIX = McpRequestDispatcher.class.getName();
    static final String COMPLETION_COORDINATOR_KEY = KEY_PREFIX + ".completionCoordinator";
    private static final String ADMITTED_PASS_KEY = KEY_PREFIX + ".admittedPass";
    static final String TERMINAL_FALLBACK_BODY_KEY = KEY_PREFIX + ".terminalFallbackBody";
    static final String SSE_SELECTED_KEY = KEY_PREFIX + ".sseSelected";
    static final String STARTED_AT_KEY = KEY_PREFIX + ".startedAt";

    /** The HTTP/2 {@code CANCEL} error code: the stream is no longer needed. */
    private static final long STREAM_CANCEL_CODE = 0x8;

    /** The HTTP/2 {@code NO_ERROR} code: the stream is closed without an application error. */
    private static final long STREAM_NO_ERROR_CODE = 0x0;

    private static final String REQUEST_DEADLINE_MESSAGE = "Request deadline exceeded";

    /**
     * Routing-context key for the request-owning Vert.x {@link Context} {@link #begin} materializes
     * for {@link McpCompletionCoordinator} — the same context every
     * application-origin future this dispatcher composes onto (an interceptor's {@code beforeRequest}/
     * {@code beforeInvocation}, or {@code prepared.invoke()}) is re-anchored onto via {@link
     * #anchoredOnContext} before any continuation attaches, so a later stage's own invocation always
     * observes it too, regardless of what thread completed the upstream future.
     */
    private static final String REQUEST_CONTEXT_KEY = KEY_PREFIX + ".requestContext";

    /**
     * Routing-context key for a snapshot of this request's live {@link CorrelationContext},
     * established once in {@link #begin} — via {@link #bindCorrelation}, before optional
     * authentication — and read by
     * every terminal-event construction site and every tool-interceptor context for the remainder of
     * the request through {@link McpTerminalEvents#correlationOf}. Always a snapshot of the same live context bound
     * onto
     * {@code ContextHolder} by {@link #bindCorrelation}, never an independently generated value. {@code
     * null} (the key absent) only before {@link #begin} runs, i.e. for a cheap-admission rejection on a request's first
     * entry in {@link #admitCheap}.
     */
    static final String CORRELATION_KEY = KEY_PREFIX + ".correlation";

    /**
     * Routing-context key for this request's negotiated {@code
     * io.modelcontextprotocol/protocolVersion}, set only once {@link
     * McpProtocolCodec#validateNegotiation} succeeds in {@link #dispatch}, and read by every later
     * terminal-event construction site through {@link McpTerminalEvents#protocolVersionOf}. {@code null} whenever
     * negotiation never ran or did not complete — a request rejected at or before negotiation carries
     * no negotiated version: it is emitted only when negotiation completed.
     */
    static final String PROTOCOL_VERSION_KEY = KEY_PREFIX + ".protocolVersion";

    /**
     * Routing-context key for the {@link McpAuthorizationSummary} of the one real {@link
     * McpPolicyEnforcer#decide} evaluation a {@code tools/call} request's dispatch performs, set in
     * {@link McpToolsCallHandler#writeToolsCall} immediately once that decision resolves and read by every
     * later terminal-event construction site on the same request through {@link McpTerminalEvents#authorizationOf}.
     * {@code null} for every other method, and for a {@code tools/call} request that never reaches an
     * actual policy evaluation (a structurally missing/blank name): authorization is present only
     * after an actual policy evaluation.
     */
    static final String AUTHORIZATION_KEY = KEY_PREFIX + ".authorization";

    /**
     * Routing-context key for this request's classified {@link McpMethod},
     * stored once in {@link #dispatch} immediately after {@link #classifyMethod} runs and read by
     * {@link #settlementTerminal} through {@link McpTerminalEvents#classifiedMethodOf} so a disconnect/reset abort
     * terminal reports the identity the dispatcher had legitimately already established, rather than
     * always inventing {@link McpMethod#OTHER}. {@code null} only before {@link #dispatch} ever ran
     * for this request (e.g. a cheap-admission rejection on a first entry);
     * {@link McpTerminalEvents#classifiedMethodOf} reports {@link
     * McpMethod#OTHER} for that case, matching every other pre-dispatch abort's existing identity.
     */
    static final String METHOD_KEY = KEY_PREFIX + ".method";

    /**
     * Routing-context key for the resolved {@code tools/call} tool name, stored
     * once in {@link McpToolsCallHandler#writeToolsCall} immediately once the requested name resolves to a real,
     * registry-validated {@link McpToolDescriptor} — never the raw, caller-supplied candidate string,
     * which is unbounded except by the wire's own string-length limit — and read by {@link
     * #settlementTerminal} through {@link McpTerminalEvents#resolvedToolNameOf}. {@code null} whenever no tool was ever
     * resolved for this request (every non-{@code tools/call} method, and a {@code tools/call} whose
     * name never matched a registered tool); {@link McpTerminalEvents#resolvedToolNameOf} reports {@link
     * McpRequestTerminalEvent#UNKNOWN_TOOL_NAME} for that case, matching the never-invent rule every
     * other unresolved-name terminal in this class already follows.
     */
    static final String RESOLVED_TOOL_NAME_KEY = KEY_PREFIX + ".resolvedToolName";

    /**
     * The fixed output setup: compact, insertion-order-preserving, plain decimals and bare non-finite
     * tokens. It backs {@link #NEUTRAL_OUTPUT_WRITER}; every response itself is built and encoded by
     * {@link McpResponseWriter} through the same setup.
     */
    private static final JsonProfileCodec OUTPUT = ProtocolJsonProfiles.output();

    /** Compatibility writer for protocol-owned values and hand-written framework fixtures. */
    private static final McpStructuredOutputWriter NEUTRAL_OUTPUT_WRITER =
            (value, destination) -> OUTPUT.encodeTo(value, destination);

    /**
     * The result reader's nesting-depth limit: the parser library's default, as the reader this one
     * replaces applied. Copied as a literal so this class names no parser type.
     */
    private static final int RESULT_MAX_NESTING_DEPTH = 1_000;

    /** The result reader's longest numeric token, in characters: the parser library's default. */
    private static final int RESULT_MAX_NUMBER_LENGTH = 1_000;

    /** The result reader's longest string value, in characters: the parser library's default. */
    private static final int RESULT_MAX_STRING_LENGTH = 20_000_000;

    /** The result reader's longest object field name, in characters: the parser library's default. */
    private static final int RESULT_MAX_NAME_LENGTH = 50_000;

    /**
     * Parses the bytes {@link #encodeCapped} already produced back into the canonical {@code
     * Map}/{@code List}/scalar output shape: {@link ProtocolJsonProfiles#result(JsonReadLimits)}, whose
     * independent document and token limits come from {@code mcp.outputMaxBytes} and {@code
     * mcp.outputMaxTokens}; no fixed node budget remains. Nesting depth and number, string and name
     * lengths stay at the parser library's defaults.
     *
     * <p>The result reader reads decimals as exact {@code BigDecimal}, preserving scale-sensitive and
     * large finite decimals. It never sees the raw application object and therefore does not create a
     * second serialization pass.
     */
    private final JsonProfileCodec normalizationDecoder;

    private final McpServerConfig config;
    private final SecurityRuntime securityRuntime;
    private final Set<McpRequestLifecycleObserver> lifecycleObservers;

    /**
     * The reporter of swallowed lifecycle callback failures, shared by every request's completion
     * coordinator so that a callback failing with a {@link LinkageError} is reported at a limited
     * rate for the life of this dispatcher rather than once per request. Safe on any thread, as
     * requests run on different event loops.
     */
    private final ObserverFailureReporter lifecycleFailureReporter = McpCompletionCoordinator.newFailureReporter();

    private final Set<McpRequestCompletedListener> completedListeners;
    private final List<McpRequestInterceptor> orderedRequestInterceptors;
    private final McpProtocolCodec codec;
    private final McpToolRegistry toolRegistry;
    private final McpPolicyEnforcer policyEnforcer;
    private final McpResponseWriter responseWriter;
    private final McpDiscoverHandler discoverHandler;
    private final McpToolsListHandler toolsListHandler;
    private final McpToolsCallHandler toolsCallHandler;
    private final ContextHolder contextHolder;
    private final CorrelationContextFactory correlationContextFactory;

    @Inject
    McpRequestDispatcher(
            McpServerConfig config,
            SecurityRuntime securityRuntime,
            Set<McpRequestLifecycleObserver> lifecycleObservers,
            Set<McpRequestCompletedListener> completedListeners,
            Set<McpRequestInterceptor> requestInterceptors,
            Set<McpToolInterceptor> toolInterceptors,
            HttpConfig httpConfig,
            McpToolRegistry toolRegistry,
            McpPolicyEnforcer policyEnforcer,
            McpToolAdmission toolAdmission,
            ContextHolder contextHolder,
            CorrelationContextFactory correlationContextFactory,
            McpExceptionMapper exceptionMapper) {
        this.config = config;
        this.securityRuntime = securityRuntime;
        this.lifecycleObservers = Set.copyOf(lifecycleObservers);
        this.completedListeners = Set.copyOf(completedListeners);
        this.orderedRequestInterceptors = sortedAndValidatedRequestInterceptors(requestInterceptors);
        this.codec = new McpProtocolCodec(httpConfig, config.ingressMaxTokens());
        this.toolRegistry = toolRegistry;
        this.policyEnforcer = policyEnforcer;
        this.responseWriter = new McpResponseWriter(config);
        this.discoverHandler = new McpDiscoverHandler(responseWriter);
        this.toolsListHandler =
                new McpToolsListHandler(this, config, toolRegistry, new McpCursorCodec(), responseWriter);
        this.toolsCallHandler = new McpToolsCallHandler(
                this,
                toolRegistry,
                policyEnforcer,
                toolAdmission,
                sortedAndValidatedToolInterceptors(toolInterceptors),
                responseWriter,
                new McpFailureHandling(exceptionMapper));
        this.contextHolder = contextHolder;
        this.correlationContextFactory = correlationContextFactory;
        this.normalizationDecoder = buildNormalizationDecoder(config.outputMaxBytes(), config.outputMaxTokens());
    }

    /** Builds the dispatcher with an empty exception mapper, so no tool failure is translated. */
    McpRequestDispatcher(
            McpServerConfig config,
            SecurityRuntime securityRuntime,
            Set<McpRequestLifecycleObserver> lifecycleObservers,
            Set<McpRequestCompletedListener> completedListeners,
            Set<McpRequestInterceptor> requestInterceptors,
            Set<McpToolInterceptor> toolInterceptors,
            HttpConfig httpConfig,
            McpToolRegistry toolRegistry,
            McpPolicyEnforcer policyEnforcer,
            McpToolAdmission toolAdmission,
            ContextHolder contextHolder,
            CorrelationContextFactory correlationContextFactory) {
        this(
                config,
                securityRuntime,
                lifecycleObservers,
                completedListeners,
                requestInterceptors,
                toolInterceptors,
                httpConfig,
                toolRegistry,
                policyEnforcer,
                toolAdmission,
                contextHolder,
                correlationContextFactory,
                new McpExceptionMapper());
    }

    /** Builds the dispatcher with no admission policy and an empty exception mapper. */
    McpRequestDispatcher(
            McpServerConfig config,
            SecurityRuntime securityRuntime,
            Set<McpRequestLifecycleObserver> lifecycleObservers,
            Set<McpRequestCompletedListener> completedListeners,
            Set<McpRequestInterceptor> requestInterceptors,
            Set<McpToolInterceptor> toolInterceptors,
            HttpConfig httpConfig,
            McpToolRegistry toolRegistry,
            McpPolicyEnforcer policyEnforcer,
            ContextHolder contextHolder,
            CorrelationContextFactory correlationContextFactory) {
        this(
                config,
                securityRuntime,
                lifecycleObservers,
                completedListeners,
                requestInterceptors,
                toolInterceptors,
                httpConfig,
                toolRegistry,
                policyEnforcer,
                McpToolAdmission.noPolicy(),
                contextHolder,
                correlationContextFactory);
    }

    /**
     * Builds the output-normalization reader from the two independent configured resource boundaries.
     *
     * @param outputMaxBytes this instance's configured {@code mcp.output.maxBytes}
     * @param outputMaxTokens this instance's configured {@code mcp.outputMaxTokens}
     * @return a reader bounded independently by bytes and parser tokens
     */
    private static JsonProfileCodec buildNormalizationDecoder(int outputMaxBytes, int outputMaxTokens) {
        return ProtocolJsonProfiles.result(new JsonReadLimits(
                RESULT_MAX_NESTING_DEPTH,
                RESULT_MAX_NUMBER_LENGTH,
                RESULT_MAX_STRING_LENGTH,
                RESULT_MAX_NAME_LENGTH,
                outputMaxBytes,
                outputMaxTokens));
    }

    /**
     * Exposes {@link #normalizationDecoder} for structural regression assertions (test-only seam; no
     * production caller).
     *
     * @return this instance's normalization reader
     */
    JsonProfileCodec normalizationDecoder() {
        return normalizationDecoder;
    }

    /**
     * Package accessor so {@link McpRouterMount} can hand the same runtime to
     * {@link McpIdentityEstablisher} for the no-scheme ambient holder clear.
     *
     * @return this dispatcher's {@link SecurityRuntime}; never {@code null}
     */
    SecurityRuntime securityRuntime() {
        return securityRuntime;
    }

    /**
     * Sorts {@code interceptors} by {@link OrderedExtension#comparator()} — phase, then priority,
     * then {@code orderKey} — and validates that no two share the same {@code (phase, priority,
     * orderKey)} triple. Ordering never falls back to Dagger set iteration: this is
     * the one place that establishes it, at composition time, before any request reaches {@link
     * #runRequestInterceptors}.
     *
     * @param interceptors the contributed request-interceptor set; must not be {@code null}
     * @return an immutable, ordered list of the interceptors
     * @throws IllegalStateException if two interceptors share the same {@code (phase, priority,
     *     orderKey)} triple, naming both conflicting classes
     */
    private static List<McpRequestInterceptor> sortedAndValidatedRequestInterceptors(
            Set<McpRequestInterceptor> interceptors) {
        List<McpRequestInterceptor> sorted = new ArrayList<>(interceptors);
        sorted.sort(OrderedExtension.comparator());
        record OrderKey(ExtensionPhase phase, int priority, String orderKey) {}
        Map<OrderKey, McpRequestInterceptor> byOrderKey = new LinkedHashMap<>();
        for (McpRequestInterceptor interceptor : sorted) {
            OrderKey key = new OrderKey(interceptor.phase(), interceptor.priority(), interceptor.orderKey());
            McpRequestInterceptor existing = byOrderKey.putIfAbsent(key, interceptor);
            if (existing != null) {
                throw new IllegalStateException("Duplicate McpRequestInterceptor (phase="
                        + key.phase()
                        + ", priority="
                        + key.priority()
                        + ", orderKey="
                        + key.orderKey()
                        + ") between "
                        + existing.getClass().getName()
                        + " and "
                        + interceptor.getClass().getName());
            }
        }
        return List.copyOf(sorted);
    }

    /**
     * Sorts {@code interceptors} by {@link OrderedExtension#comparator()} — phase, then priority,
     * then {@code orderKey} — and validates that no two share the same {@code (phase, priority,
     * orderKey)} triple, reusing exactly the same ordering and duplicate-key
     * validation {@link #sortedAndValidatedRequestInterceptors} establishes for the sibling
     * request-interceptor stage. Ordering never falls back to Dagger set iteration: this is the one place that
     * establishes it, at composition time, before any request reaches {@link McpToolsCallHandler#runToolInterceptors}.
     *
     * @param interceptors the contributed tool-interceptor set; must not be {@code null}
     * @return an immutable, ordered list of the interceptors
     * @throws IllegalStateException if two interceptors share the same {@code (phase, priority,
     *     orderKey)} triple, naming both conflicting classes
     */
    private static List<McpToolInterceptor> sortedAndValidatedToolInterceptors(Set<McpToolInterceptor> interceptors) {
        List<McpToolInterceptor> sorted = new ArrayList<>(interceptors);
        sorted.sort(OrderedExtension.comparator());
        record OrderKey(ExtensionPhase phase, int priority, String orderKey) {}
        Map<OrderKey, McpToolInterceptor> byOrderKey = new LinkedHashMap<>();
        for (McpToolInterceptor interceptor : sorted) {
            OrderKey key = new OrderKey(interceptor.phase(), interceptor.priority(), interceptor.orderKey());
            McpToolInterceptor existing = byOrderKey.putIfAbsent(key, interceptor);
            if (existing != null) {
                throw new IllegalStateException("Duplicate McpToolInterceptor (phase="
                        + key.phase()
                        + ", priority="
                        + key.priority()
                        + ", orderKey="
                        + key.orderKey()
                        + ") between "
                        + existing.getClass().getName()
                        + " and "
                        + interceptor.getClass().getName());
            }
        }
        return List.copyOf(sorted);
    }

    /**
     * Applies the cheap HTTP admission checks — method, {@code Origin}, {@code
     * Content-Type}, {@code Accept} — before any request body is read.
     *
     * <p>Mounted by {@link McpRouterMount} strictly <em>before</em> {@code BodyHandler}: every check
     * here inspects only the request line and headers, never {@code context.body()}, so a request that
     * fails admission is rejected without the framework ever aggregating its body — up to {@code
     * mcp.output.maxBytes}/{@code httpConfig.maxBodySize()} of aggregation work a disallowed Origin,
     * method, or media type would otherwise force before its 403/405/415, inverting the cheap-
     * admission-first contract this method restores. {@link #begin}, which constructs the completion
     * coordinator and registers the disconnect/reset settlement hooks, still runs after {@code
     * BodyHandler} for every request this method admits — splitting the two never changes when
     * lifecycle observation opens for an admitted request, only when a doomed one is rejected.
     *
     * <p>Only POST is accepted; GET/DELETE and any other method are HTTP 405. A present {@code Origin}
     * is HTTP 403 unless it is literally contained in {@code mcp.allowedOrigins} — an empty (default)
     * allowlist therefore denies every present {@code Origin} rather than imposing no restriction, so a
     * locally bound, unconfigured MCP server is not reachable from an arbitrary browser page or a
     * DNS-rebound name (the MCP HTTP transport spec requires Origin validation for exactly this reason);
     * an absent {@code Origin} (every non-browser client) is unrestricted. Every admitted method is
     * POST, which this protocol always carries a required JSON body on, so {@code Content-Type} is
     * mandatory — absent or non-{@code application/json} is both HTTP 415 — closing the CORS
     * simple-request path an absent-content-type admission would otherwise reopen ({@code Blob} with an
     * empty type, {@code navigator.sendBeacon}). A present {@code Accept} that admits none of {@code
     * application/json}, {@code text/event-stream}, {@code application/*}, or {@code *&#47;*} is HTTP
     * 406; an absent {@code Accept} imposes no restriction. Only once every check passes does the
     * request continue toward {@code BodyHandler} and, eventually, {@link #begin}.
     */
    void admitCheap(RoutingContext context) {
        Instant startedAt = Instant.now();
        context.put(STARTED_AT_KEY, startedAt);
        // Every admission check runs before the coordinator exists, so a rejection here opens no
        // lifecycle observation — the reject path null-guards the (absent) coordinator and timer.
        if (context.request().method() != HttpMethod.POST) {
            reject(context, McpMethod.OTHER, McpErrorType.HTTP, 405, null);
            return;
        }
        String origin = context.request().getHeader("Origin");
        // Deny-by-default: a present Origin must be literally contained in the allowlist. An empty
        // (unconfigured) allowlist therefore rejects every present Origin instead of admitting it —
        // the previous permissive default left a locally bound anonymous MCP server reachable from any
        // page a user's browser visited.
        if (origin != null && !config.allowedOrigins().contains(origin)) {
            reject(context, McpMethod.OTHER, McpErrorType.HTTP, 403, null);
            return;
        }
        if (!contentTypeAdmitted(context)) {
            reject(context, McpMethod.OTHER, McpErrorType.HTTP, 415, null);
            return;
        }
        if (!acceptAdmitted(context)) {
            reject(context, McpMethod.OTHER, McpErrorType.HTTP, 406, null);
            return;
        }
        context.next();
    }

    /**
     * Constructs the request's completion coordinator, establishes the live request-scoped {@link
     * CorrelationContext}, and registers its disconnect/reset settlement hooks, for a
     * request that already passed {@link #admitCheap}'s cheap admission checks and {@code
     * BodyHandler}'s body aggregation.
     *
     * <p>Opens the request's lifecycle observation: every observer and completed-listener call for this
     * request is scoped to the coordinator constructed here, so — like the cheap-admission rejections
     * above it — nothing before this point (a disallowed method/Origin/Content-Type/Accept, or a
     * body-limit rejection) ever produces a lifecycle observation.
     *
     * <p><strong>No completion claim here.</strong> MCP claims a request from rest-core's completion
     * emitter ({@link RequestCompletionRecorder#claimForOtherTransport}) only where it commits to
     * reporting that request's completion itself: in the terminal writer, the private five-argument
     * {@code write} every MCP response goes through, a {@code reject} after this method included; and
     * in the end handler {@link #registerSettlementHooks} registers, for a disconnect or a reset. This
     * method makes no claim, because admitting a request does not commit MCP to settling it: an
     * application {@code RouteAuthHandler} can reroute the request out of this mount, or answer it
     * itself, and MCP then never settles the request, so a claim made here would leave it with no
     * completion event from either side. A failure raised after this point does not escape MCP when the
     * application composes the main router with {@link McpFailureOwnership}: it reaches {@link
     * #handleAdmittedFailure}, so the writer settles and claims the request. An admission rejection on a request's first entry into the
     * mount makes no claim either: it is written before this method runs, so the writer finds no
     * coordinator of the request, and the request completes as an ordinary rest-core request with one
     * completion event. A request rejected at re-admission after a reroute back into the mount owns the
     * first pass's coordinator instead, so the writer claims it: it gets one MCP completion and no
     * rest-core completion event.
     *
     * <p><strong>Re-entry.</strong> A reroute back to this mount's path re-enters the MCP router at its
     * first route, so this method runs again for the same request, with the same routing-context data.
     * When {@link #ownedCoordinator} returns the coordinator an earlier pass built for this request,
     * this method binds the pass's correlation and then only continues the route: it builds no second
     * coordinator, so no second lifecycle observation opens; it binds no terminal fallback, writes none
     * of the coordinator, terminal-fallback or request-context keys and registers no second settlement
     * hook. The earlier pass's hook stays registered,
     * because a reroute keeps the routing context's end handlers, so the request still gets exactly
     * one completion, whether it then completes normally, disconnects or is reset.
     *
     * <p><strong>Ownership.</strong> Anything else under the coordinator key — nothing, a coordinator
     * that belongs to another request, or a value of another type — is no coordinator for this
     * request. This method then runs as on a first entry: it builds the request's own coordinator,
     * overwrites the request keys and registers the request's own settlement hook. No settlement,
     * observation or write method is called on the value it replaces; {@code belongsTo} only reads its
     * binding.
     */
    void begin(RoutingContext context) {
        Instant startedAt = startedAt(context);
        bindCorrelation(context);
        McpCompletionCoordinator reentered = ownedCoordinator(context);
        if (reentered != null) {
            context.put(ADMITTED_PASS_KEY, reentered);
            context.next();
            return;
        }
        Context owningContext = context.vertx().getOrCreateContext();
        McpCompletionCoordinator coordinator = new McpCompletionCoordinator(
                owningContext,
                lifecycleObservers,
                completedListeners,
                startedAt,
                java.time.InstantSource.system(),
                context,
                config.outputMaxBytes(),
                () -> settlementTerminal(context, startedAt, McpErrorType.TRANSPORT),
                lifecycleFailureReporter);
        byte[] terminalFallback = McpResponseWriter.sseFrame(
                responseWriter.boundedSseErrorResponse(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE));
        coordinator.bindTerminalResponseBytes(terminalFallback.length);
        context.put(COMPLETION_COORDINATOR_KEY, coordinator);
        context.put(ADMITTED_PASS_KEY, coordinator);
        context.put(TERMINAL_FALLBACK_BODY_KEY, terminalFallback);
        context.put(REQUEST_CONTEXT_KEY, owningContext);
        if (coordinator.hasListeners()) {
            // The request as received, taken before any interceptor can alter it, for a completion
            // listener's read-only view. The snapshot is taken only when a listener can read it.
            coordinator.bindRequest(
                    headerListsOf(context.request().headers()),
                    bodyBytes(context),
                    context.request().getHeader("Content-Type"));
        }
        registerSettlementHooks(context, coordinator, startedAt);
        context.next();
    }

    /**
     * Returns the completion coordinator {@link #begin} built for this context's request, or {@code
     * null} when the request has none.
     *
     * <p><strong>Ownership.</strong> The slot under {@link #COMPLETION_COORDINATOR_KEY} is read as an
     * {@code Object}, and its value is returned only when it is a {@link McpCompletionCoordinator}
     * that {@linkplain McpCompletionCoordinator#belongsTo belongs to} {@code context.request()}. The
     * key is a predictable string in the request's shared routing-context data, so other code can copy
     * a value into it: a coordinator of another request, whether that request is still in flight or
     * has already settled, or a value of another type. Each counts as no coordinator here, and no
     * settlement, observation or write method is called on it ({@code belongsTo} only reads its
     * binding), so the other request's observation and completion stay unchanged. A typed read would
     * instead fail with a {@link ClassCastException} on a value of another type.
     *
     * <p>Every read of the slot goes through this method: {@link #begin} to recognize a reroute back
     * into this mount, the terminal writer for an admission rejection or a body-limit rejection that
     * runs before {@link #begin}, and every later stage that binds a fact, arms a result or checks
     * settlement. The slot is a predictable key in shared routing-context data, so no later stage may
     * assume it still holds the request's own coordinator.
     *
     * @param context the request context
     * @return the request's own coordinator, or {@code null} when the slot is empty, holds another
     *     request's coordinator, or holds a value of another type
     */
    @Nullable
    static McpCompletionCoordinator ownedCoordinator(RoutingContext context) {
        Object slot = context.get(COMPLETION_COORDINATOR_KEY);
        return slot instanceof McpCompletionCoordinator existing && existing.belongsTo(context.request())
                ? existing
                : null;
    }

    /**
     * Returns the request-owning Vert.x {@link Context} {@link #begin} materialized for this request,
     * or {@code null} when {@link #begin} never ran for it.
     *
     * <p>Deliberately never falls back to {@code context.vertx().getOrCreateContext()}: that fallback
     * has two failure modes. First, a lightweight test {@link RoutingContext} fixture that bypasses
     * {@link #begin} routinely returns {@code null} from {@link RoutingContext#vertx()} too, which the
     * fallback then dereferences directly, NPE-ing every such fixture dispatch. Second, even when
     * {@code vertx()} is non-null, {@code getOrCreateContext()} called here — at dispatch time, not
     * request-start time — is not guaranteed to return the same {@link Context} the calling thread is
     * already running on, so anchoring onto it would force an unwanted asynchronous redispatch instead
     * of completing inline. Returning {@code null} here and treating it as an identity no-op in {@link
     * #anchoredOnContext} keeps a fixture dispatch that never called {@link #begin} fully synchronous,
     * exactly like it was before anchoring existed. On the real server path {@link #begin} always runs
     * before this method is ever consulted (see {@code McpRouterMount}'s route wiring, which places
     * {@code dispatcher::begin} strictly before {@code dispatcher::dispatch} in the same handler chain),
     * so every admitted, non-fixture request already has {@link #REQUEST_CONTEXT_KEY} populated here.
     */
    @Nullable
    static Context requestOwningContext(RoutingContext context) {
        return context.get(REQUEST_CONTEXT_KEY);
    }

    /**
     * Re-anchors {@code future} onto {@code owningContext} before any continuation ever attaches to
     * it.
     *
     * <p><strong>Invariant restored.</strong> {@link McpCompletionCoordinator}'s settlement latches
     * ({@code beginWrite}/{@code finishWrite}/{@code settle}) are confined to the request-owning
     * context — every field they mutate is documented as touched only from there. An
     * application-supplied future (an interceptor's {@code beforeRequest}/{@code beforeInvocation}, or
     * a tool's {@code invoke()}) carries no such obligation: a plain, context-unaware {@link Promise}
     * completed from a raw thread would otherwise run every continuation this dispatcher composes onto
     * it — including a later interceptor's own invocation — off that context, silently breaking the
     * confinement every later stage relies on.
     *
     * <p>Mirrors {@link McpCompletionCoordinator}'s own {@code settle} inline-or-redispatch idiom:
     * when {@code future} settles while already running on {@code owningContext}, the continuation
     * completes inline, with no forced extra asynchronous hop (some settlement-race proofs depend on
     * that inline ordering); otherwise it is redispatched onto {@code owningContext} via {@link
     * Context#runOnContext}.
     *
     * <p>{@code owningContext == null} is an identity no-op: {@code future}
     * is returned unchanged. This is exactly the case where {@link #requestOwningContext} found no
     * context {@link #begin} stored — a fixture dispatch that bypasses the real router chain — and it
     * preserves that fixture's fully synchronous behavior instead of forcing it through a {@code
     * Promise} indirection it never asked for.
     *
     * <p><strong>{@code future.isComplete()} is not a no-op case.</strong> Per Vert.x's {@code
     * FutureBase#emitResult}, a completed future dispatches
     * every listener attached to it on the future's <em>own</em> context — via {@code
     * context.execute(...)} when the attaching thread is not already running on that context — not on
     * whatever thread happens to be executing the attaching call. A future minted from and completed on
     * some other, foreign Vert.x context (a memoized permit, a cached client response) is therefore
     * still bound to that foreign context even after it has settled, and composing onto it directly
     * would dispatch this dispatcher's continuation — and everything chained after it, including {@link
     * McpCompletionCoordinator}'s context-confined settlement latches — on the foreign event loop
     * instead of the request-owning one. Only a genuinely context-less completed future (e.g. {@code
     * Future.succeededFuture()}) emits its listener inline, on the attaching thread; that case is
     * already handled correctly by the pending branch below, whose handler-time {@link
     * Vertx#currentContext()} check finds the attaching thread already on {@code owningContext} (for a
     * real request) or finds no context at all (for a synchronous fixture) and completes {@code
     * anchored} inline either way. There is accordingly no fast path that can be taken purely from
     * {@code future.isComplete()}: every future — settled or not, context-bound or not — must be routed
     * through the {@code onComplete} handler below.
     *
     * @param future the application-origin future to re-anchor
     * @param owningContext the request's owning Vert.x context, or {@code null} when none was
     *     established for this request
     * @param <T> the future's result type
     * @return a future that settles identically to {@code future}, but always on {@code owningContext}
     *     when non-null; {@code future} itself, unchanged, when {@code owningContext} is {@code null}
     */
    static <T> Future<T> anchoredOnContext(Future<T> future, @Nullable Context owningContext) {
        if (owningContext == null) {
            return future;
        }
        Promise<T> anchored = Promise.promise();
        future.onComplete(ar -> {
            if (Vertx.currentContext() == owningContext) {
                anchored.handle(ar);
            } else {
                owningContext.runOnContext(ignored -> anchored.handle(ar));
            }
        });
        return anchored.future();
    }

    /**
     * <strong>The systematic settlement-guard invariant.</strong> Reports
     * whether {@code context}'s request has already settled — a disconnect, a stream reset, or a
     * failed write, published through {@link #registerSettlementHooks} — so that no further
     * application-visible work may run for it.
     *
     * <p>Every async-stage continuation on the {@code tools/call} (and shared pre-dispatch) path must
     * call this at entry, before any side effect it would otherwise perform — SSE selection, the input
     * pipeline, the tool-input bind, an interceptor or tool invocation, output normalization, or a
     * response write — and return immediately, without writing anything, when it reports {@code true}.
     * A settled request's lifecycle emission is already owned by the disconnect/reset settlement path;
     * a guarded return here is deliberately silent and must never itself construct or write a terminal
     * event. {@link McpToolsListHandler#writeToolsList} already models this exact idiom inline for its own stage.
     *
     * <p>Safe to call from any continuation reached on this request: the context-
     * anchoring guarantee ({@link #anchoredOnContext}) keeps every such continuation running on the
     * request's own owning Vert.x context, the same context {@link McpCompletionCoordinator}'s
     * cancellation signal is confined to, so this synchronous read never races a concurrent mutation.
     *
     * @param context the request context
     * @return {@code true} when this request has already settled and must do no further work
     */
    static boolean isSettled(RoutingContext context) {
        McpCompletionCoordinator coordinator = ownedCoordinator(context);
        return coordinator != null && coordinator.cancellation().isCancelled();
    }

    /**
     * Establishes the one live {@link CorrelationContext} for this request (before optional
     * authentication) and binds it
     * onto the shared {@code ContextHolder} substrate — the same mechanism REST's {@code
     * CorrelationIngressMiddleware} uses for its own ingress boundary. MCP defines no inbound
     * correlation header of its own, so the context is minted, not resolved, via {@link
     * CorrelationContextFactory#seed(String)} exactly as the existing non-REST first-ingress boundaries
     * do (Kafka, the outbox relay, a delayed job) — tagged {@code "seeded:mcp"} — which is also what
     * routes an application-supplied {@link dev.vertique.core.correlation.CorrelationIdGenerator}
     * override into every id this dispatcher mints, instead of bypassing it with a raw {@code
     * UUID.randomUUID()} call.
     *
     * <p>The bind {@link ContextHolder.Scope} is registered with this request's {@link
     * RequestContextLifecycle.Handle}, so it is torn down at request end on every exit path —
     * normal completion, an interceptor or authorization rejection, a thrown failure, a client
     * disconnect, or a stream reset — exactly like every other holder binding on this request, and
     * never leaks onto the next request scheduled on the same event-loop thread.
     *
     * <p><strong>A disconnect or a stream reset closes this scope too.</strong> {@link
     * #registerSettlementHooks} registers through {@link RoutingContext#addEndHandler}, which is
     * multicast and leaves Vert.x Web's own {@code closeHandler}/{@code exceptionHandler} in place, so
     * {@link RequestContextLifecycle.Handle#closeAll()} — and therefore this scope's close — reliably
     * runs on every exit path, including a disconnect and a reset. See {@code
     * McpDisconnectCleanupIT} for the proof.
     *
     * <p>This is the single live context every downstream consumer reads: {@code
     * IdentityResolutionMiddleware} (via {@code ContextHolder.current(CorrelationContext.class)}, for
     * {@code CredentialAcceptedEvent} emission), {@code SecurityPolicyEnforcer} (for every {@code
     * AuthorizationDecisionEvent} this dispatcher's {@link McpPolicyEnforcer#decide} calls trigger), and
     * this class's own {@link McpTerminalEvents#correlationOf} — which snapshots the same live context rather than a
     * second, independently generated source of correlation.
     */
    private void bindCorrelation(RoutingContext context) {
        RequestContextLifecycle.Handle lifecycle = RequestContextLifecycle.fromRoutingContext(context);
        CorrelationContext live = correlationContextFactory.seed("mcp");
        ContextHolder.Scope scope = contextHolder.bind(CorrelationContext.class, live);
        lifecycle.onClose(scope);
        context.put(CORRELATION_KEY, live.snapshot());
    }

    /**
     * Enforces the mandatory {@code Content-Type} admission check: every admitted request is a POST
     * carrying the protocol's required JSON-RPC body, so an absent header is HTTP 415 exactly like a
     * present one whose media type (parameters such as {@code ; charset=utf-8} stripped,
     * case-insensitive) is not {@code application/json}. Admitting an absent {@code Content-Type} would
     * reopen the CORS simple-request path — a cross-origin {@code Blob} with an empty type, or {@code
     * navigator.sendBeacon}, both send no {@code Content-Type} — which is exactly what a browser's CORS
     * preflight exists to gate.
     *
     * @param context the request whose {@code Content-Type} header is inspected
     * @return {@code true} when the request may proceed, {@code false} when it is HTTP 415
     */
    private static boolean contentTypeAdmitted(RoutingContext context) {
        String contentType = context.request().getHeader("Content-Type");
        if (contentType == null) {
            return false;
        }
        return JSON_CONTENT_TYPE.equalsIgnoreCase(mediaTypeOf(contentType));
    }

    /**
     * Enforces the present-only {@code Accept} admission check: an absent header is admitted, and a
     * present one is admitted only when it makes {@code application/json} or {@code text/event-stream}
     * acceptable. Each type is judged by {@link AcceptNegotiator#effectiveQuality(List, MediaType)}
     * over the quote-aware shared header parser: the most specific compatible entry decides, so
     * {@code application/json}, {@code application/*}, {@code text/*} and {@code *&#47;*} can admit,
     * while {@code q=0} and a malformed entry (an unterminated quoted string, an invalid {@code q})
     * never do. If neither type is acceptable, including a blank header, the request is HTTP 406. This
     * implements only the {@code q=0} exclusion, not full q-value preference ranking.
     *
     * @param context the request whose {@code Accept} header is inspected
     * @return {@code true} when the request may proceed, {@code false} when it is HTTP 406
     */
    private static boolean acceptAdmitted(RoutingContext context) {
        String accept = context.request().getHeader("Accept");
        if (accept == null) {
            return true;
        }
        List<MediaType> ranges = AcceptNegotiator.parseAcceptHeader(accept);
        return AcceptNegotiator.effectiveQuality(ranges, JSON_MEDIA_TYPE) > 0.0
                || AcceptNegotiator.effectiveQuality(ranges, EVENT_STREAM_MEDIA_TYPE) > 0.0;
    }

    /**
     * Extracts the bare media type from a header value by dropping any {@code ;}-delimited parameters
     * (charset, q-value) and surrounding whitespace.
     *
     * @param headerValue one media type or range, possibly carrying parameters
     * @return the trimmed media type with parameters removed
     */
    private static String mediaTypeOf(String headerValue) {
        int semicolon = headerValue.indexOf(';');
        String mediaType = semicolon < 0 ? headerValue : headerValue.substring(0, semicolon);
        return mediaType.trim();
    }

    /**
     * Handles one admitted MCP HTTP request.
     *
     * <p>Runs after identity establishment, so every terminal event it creates carries the
     * established {@link SecurityContextSnapshot} — including the canonical anonymous one. The request
     * body is decoded exactly once through the strict codec, the single envelope authority: a
     * validated {@code server/discover} frame is served, and every other outcome — a malformed frame,
     * invalid envelope (including a {@code server/discover} that omits the schema-required
     * {@code params}, which carries the protocol version and client capabilities), or unknown method
     * — is classified to its final-spec JSON-RPC code and bounded HTTP status. Discovery is routed
     * through the same codec decode as every other method, so it requires {@code params} exactly like
     * the rest of the supported set.
     *
     * <p>After envelope decoding, the complete official per-method {@code params} schema validates
     * before negotiation or application policy. A violation is a JSON-RPC {@code -32602} response over
     * HTTP 400. Only then does header/body and Phase-1 negotiation run; those failures are {@code
     * -32020}, except an unsupported version, which is {@code -32022}. A negotiated request enters
     * the ordered, fail-closed pre-dispatch request-interceptor stage before method dispatch, tool
     * lookup, authorization, or application input processing.
     */
    void dispatch(RoutingContext context) {
        SecurityContextSnapshot security = establishedSecurity();
        McpCompletionCoordinator requestCoordinator = ownedCoordinator(context);
        byte[] boundBody = requestCoordinator == null ? null : requestCoordinator.boundRequestBody();
        byte[] body = boundBody != null ? boundBody : bodyBytes(context);
        McpProtocolCodec.Decoded decoded = codec.decodeEnvelope(body);
        if (decoded.isError()) {
            emitProtocolError(context, decoded, security);
            return;
        }
        JsonObject envelope = decoded.envelope();
        McpMethod method = classifyMethod(envelope.getString("method"));
        // Stored immediately after classification so a disconnect/reset abort terminal for
        // this request — however far it later progresses — reports the identity already legitimately
        // known here, rather than always inventing McpMethod.OTHER (see settlementTerminal).
        context.put(METHOD_KEY, method);
        // The client-supplied id, bound for a completion listener's view. The request's headers and
        // body were bound in begin(), so a request rejected before this point carries them too.
        if (requestCoordinator != null) {
            requestCoordinator.bindJsonRpcId(jsonRpcIdOf(envelope));
        }
        McpProtocolCodec.ParamsValidationResult paramsValidation = codec.validateOfficialParams(envelope);
        if (paramsValidation.isError()) {
            writePreDispatchProtocolRejection(context, envelope, method, security, paramsValidation.error());
            return;
        }
        // Header/body negotiation and Phase-1 negotiation policy run only after the official schema
        // boundary, but still before every application policy or dispatch stage.
        McpProtocolCodec.NegotiationResult negotiation =
                codec.validateNegotiation(envelope, context.request().headers());
        if (negotiation.isError()) {
            writePreDispatchProtocolRejection(context, envelope, method, security, negotiation.error());
            return;
        }
        context.put(PROTOCOL_VERSION_KEY, negotiation.protocolVersion());
        // Extracted at most once per request, only after the official params check and negotiation
        // have succeeded — a request rejected at either step is answered without extraction and carries
        // no linked trace — and only when mcp.bodyTracePolicy is LINK. A malformed or absent body
        // trace reference never affects protocol admission. Under the default IGNORE policy,
        // extractBodyTraceContext is never called at all: no parse, no diagnostics, no cost. The
        // result is bound onto the coordinator (when one exists — a fixture dispatch that bypasses
        // begin() has none) so the terminal observation carries it
        // (McpRequestTerminalObservation#linkedTrace()); McpRequestContext does not carry a body
        // trace component.
        TraceReference linkedTrace =
                config.bodyTracePolicy() == McpBodyTracePolicy.LINK ? codec.extractBodyTraceContext(envelope) : null;
        McpCompletionCoordinator coordinator = ownedCoordinator(context);
        if (coordinator != null) {
            coordinator.bindLinkedTrace(linkedTrace);
        }
        McpRequestContext requestContext =
                new McpRequestContext(method, establishedSecurityContext(), correlationOf(context));
        Context owningContext = requestOwningContext(context);
        anchoredOnContext(runRequestInterceptors(0, requestContext, owningContext, context), owningContext)
                .onComplete(ar -> {
                    // The settlement guard — a disconnect/reset can settle this request while the
                    // interceptor chain is still pending, and neither branch below may run once it has.
                    if (isSettled(context)) {
                        return;
                    }
                    if (ar.failed()) {
                        writeInterceptorRejection(context, envelope, method, security);
                        return;
                    }
                    // dispatchByMethod's own write*() methods are the ones that actually schedule work and
                    // settle the request; a RuntimeException or StackOverflowError escaping synchronously from
                    // here — before any of them ever calls beginWrite — would otherwise strand the request with
                    // no response, no terminal, and no completion (see the stage-7 guard in invokeAndRespond for
                    // the same class of risk on the tools/call path).
                    try {
                        dispatchByMethod(context, envelope, method, security);
                    } catch (RuntimeException | StackOverflowError dispatchFailure) {
                        writeDispatchByMethodFailure(context, envelope, method, security, dispatchFailure);
                    }
                });
    }

    /**
     * Converts a Vert.x {@link io.vertx.core.MultiMap} into a faithful, immutable map: lower-cased
     * names, each mapped to its values in wire order.
     *
     * @param multiMap the multi-value map; non-null
     * @return an unmodifiable map; never null; empty when {@code multiMap} is empty
     */
    private static Map<String, List<String>> headerListsOf(io.vertx.core.MultiMap multiMap) {
        if (multiMap.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> result = new LinkedHashMap<>(multiMap.size());
        multiMap.forEach(
                entry -> result.computeIfAbsent(entry.getKey().toLowerCase(Locale.ROOT), name -> new ArrayList<>())
                        .add(entry.getValue()));
        result.replaceAll((name, values) -> List.copyOf(values));
        return Collections.unmodifiableMap(result);
    }

    /**
     * Extracts the decoded envelope's {@code id} in its wire textual form.
     *
     * @param envelope the decoded envelope
     * @return the id's textual form, or {@code null} when absent or explicitly {@code null}
     */
    private static @Nullable String jsonRpcIdOf(JsonObject envelope) {
        Object id = envelope.getValue("id");
        return id == null ? null : id.toString();
    }

    /**
     * Returns the validated envelope's {@code id} as the node a response echoes.
     *
     * @param envelope the decoded envelope
     * @return the id node, or {@code null} when the envelope carries no usable id
     */
    static @Nullable Object idOf(JsonObject envelope) {
        return McpResponseWriter.scalarValue(envelope.getValue("id"));
    }

    /**
     * Resolves the caller {@link SecurityContext} for {@link McpRequestContext}, which the frozen
     * contract requires to always be non-null: a bound identity is used as-is, and the canonical
     * anonymous context ({@code PrincipalType.ANONYMOUS}, authentication method {@code none}, empty
     * claims) is synthesized when none is bound — exactly the same anonymous shape {@code
     * McpIdentityEstablisher} binds for an unconfigured scheme, so an interceptor never distinguishes
     * "no context bound yet" from "genuinely anonymous."
     *
     * @return the caller's established security context, or the canonical anonymous context; never
     *     {@code null}
     */
    SecurityContext establishedSecurityContext() {
        SecurityContext current = securityRuntime.current();
        return current != null ? current : CANONICAL_ANONYMOUS;
    }

    /**
     * Classifies a decoded envelope's {@code method} string into its recognized {@link McpMethod}.
     *
     * <p>{@link McpProtocolCodec#decodeEnvelope} already restricts a non-error decode's {@code method}
     * to the bounded supported set, so every branch below except the defensive default is reachable
     * here; {@link McpMethod#OTHER} exists for {@link #emitProtocolError}'s classification, not this
     * one.
     *
     * @param method the decoded envelope's {@code method} string
     * @return the recognized method class
     */
    private static McpMethod classifyMethod(String method) {
        if (DISCOVER_METHOD.equals(method)) {
            return McpMethod.SERVER_DISCOVER;
        }
        if (TOOLS_LIST_METHOD.equals(method)) {
            return McpMethod.TOOLS_LIST;
        }
        if (TOOLS_CALL_METHOD.equals(method)) {
            return McpMethod.TOOLS_CALL;
        }
        return McpMethod.OTHER;
    }

    /**
     * Dispatches one interceptor-permitted, envelope-validated request to its method-specific handler.
     *
     * @param context the request context
     * @param envelope the validated request envelope
     * @param method the classified method, as {@link #classifyMethod} produced it for this same
     *     envelope
     * @param security the established security snapshot, recorded on the terminal event
     */
    private void dispatchByMethod(
            RoutingContext context, JsonObject envelope, McpMethod method, @Nullable SecurityContextSnapshot security) {
        switch (method) {
            case SERVER_DISCOVER:
                discoverHandler.writeDiscovery(context, envelope, security);
                return;
            case TOOLS_LIST:
                toolsListHandler.writeToolsList(context, envelope, security);
                return;
            case TOOLS_CALL:
                toolsCallHandler.writeToolsCall(context, envelope, security);
                return;
            default:
                // Unreachable in practice (see classifyMethod): decodeEnvelope already restricts a
                // non-error decode's method to the three cases above. Kept as a defensive fallback,
                // through the same bounded internal-error shape every other defensive fallback in this
                // class uses, rather than an uncaught exception.
                writeDispatchFallback(context, envelope, security);
        }
    }

    /**
     * Settles the defensive, practically-unreachable {@link #dispatchByMethod} default branch through
     * the bounded internal-error fallback, exactly like {@link McpToolsListHandler#writeToolsListFallback}. Bounded
     * through
     * {@link McpResponseWriter#boundedErrorResponse}, so the fallback response is always subject to the same
     * {@code mcp.output.maxBytes} cap check as every other terminal writer in this class.
     */
    private void writeDispatchFallback(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security) {
        byte[] fallback = responseWriter.boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpTerminalEvents.failed(
                context,
                McpMethod.OTHER,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERNAL,
                500,
                INTERNAL_ERROR,
                security);
        writeJsonFallback(context, fallback, terminal);
    }

    /**
     * Settles a {@code RuntimeException} or {@code StackOverflowError} that escapes synchronously from
     * {@link #dispatchByMethod} — before any of its {@code write*} methods ever called {@code
     * beginWrite} — through the same bounded, non-leaking internal-error fallback every other defensive
     * fallback in this class uses, so the request settles instead of being permanently stranded.
     *
     * @param context the request context
     * @param envelope the validated request envelope whose id is echoed when it fits the cap
     * @param method the classified method the failure occurred while dispatching, recorded on the
     *     terminal event
     * @param security the established security snapshot, recorded on the terminal event
     * @param cause the failure; never read for its message, only its occurrence matters
     */
    private void writeDispatchByMethodFailure(
            RoutingContext context,
            JsonObject envelope,
            McpMethod method,
            @Nullable SecurityContextSnapshot security,
            Throwable cause) {
        // cause is deliberately never read: only its occurrence matters, routed through
        // boundedErrorResponse like every other terminal writer in this class.
        byte[] fallback = responseWriter.boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpTerminalEvents.failed(
                context,
                method,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERNAL,
                500,
                INTERNAL_ERROR,
                security);
        writeJsonFallback(context, fallback, terminal);
    }

    /**
     * Runs the ordered pre-dispatch request-interceptor chain sequentially from {@code index},
     * short-circuiting at the first rejection: a synchronous
     * {@link McpRequestInterceptor#beforeRequest} throw, a {@code null} returned future, and a future
     * that resolves failed all fail closed the same way — the next interceptor is never invoked and
     * dispatch never runs. An empty ordered chain (the zero-interceptor composition) succeeds
     * immediately.
     *
     * @param index the next interceptor to run, in {@link #orderedRequestInterceptors} order
     * @param requestContext the immutable, payload-free pre-dispatch snapshot every interceptor in the
     *     chain observes
     * @param owningContext the request's owning Vert.x context, threaded through so every
     *     interceptor's returned future is re-anchored onto it before the
     *     next interceptor is ever invoked
     * @param context the request context, threaded through so each per-hop compose can check the
     *     settlement guard before advancing to the next interceptor
     * @return a future that succeeds once every interceptor has permitted, or fails with the first
     *     rejection's cause
     */
    private Future<Void> runRequestInterceptors(
            int index, McpRequestContext requestContext, Context owningContext, RoutingContext context) {
        if (index >= orderedRequestInterceptors.size()) {
            return Future.succeededFuture();
        }
        McpRequestInterceptor interceptor = orderedRequestInterceptors.get(index);
        Future<Void> outcome;
        try {
            outcome = interceptor.beforeRequest(requestContext);
        } catch (RuntimeException | StackOverflowError thrown) {
            // interceptor.beforeRequest is application-supplied
            // lifecycle code, exactly like the stage-7 guard below — a pathologically deep
            // argument or context graph can drive native-recursion StackOverflowError here just as
            // easily as a RuntimeException. Failing the future (rather than letting it escape
            // synchronously through dispatch(), out to the Vert.x router) keeps this on the same
            // bounded, terminal-event-emitting settlement path as every other rejection this chain
            // produces.
            return Future.failedFuture(thrown);
        }
        if (outcome == null) {
            return Future.failedFuture(
                    new NullPointerException(interceptor.getClass().getName() + "#beforeRequest returned null"));
        }
        // Outcome is application-origin and carries no obligation to settle on
        // owningContext, so the next interceptor's own beforeRequest invocation below — composed
        // directly onto it — must not run until it is re-anchored there.
        return anchoredOnContext(outcome, owningContext).compose(ignored -> {
            // The settlement guard, checked between hops — a disconnect/reset can settle this
            // request while one interceptor's future is still pending; the chain must not advance once
            // it has.
            if (isSettled(context)) {
                return Future.succeededFuture();
            }
            return runRequestInterceptors(index + 1, requestContext, owningContext, context);
        });
    }

    /**
     * Writes the bounded, non-leaking JSON-RPC error response for a pre-dispatch interceptor
     * rejection (a request-interceptor rejection always returns JSON). Carries no
     * interceptor class name, reason, or exception text — only the fixed
     * {@link #INTERCEPTOR_REJECTED}/{@link #INTERCEPTOR_REJECTED_MESSAGE} pair, exactly like
     * {@link McpPolicyEnforcer#unknownOrUnauthorizedError()} does for its own stage.
     *
     * <p>This method is reached from {@link #dispatch} only once {@link McpProtocolCodec#validateNegotiation}
     * has already succeeded — negotiation always completes strictly before {@link #runRequestInterceptors}
     * ever runs — so, unlike {@link #writePreDispatchProtocolRejection}, the terminal event here does carry the
     * negotiated {@code protocolVersion} via {@link McpTerminalEvents#protocolVersionOf}, on both the
     * normal-response and
     * the over-cap branch below, so the reported version never depends on whether the response happened
     * to exceed the output cap.
     *
     * @param context the request context
     * @param envelope the validated envelope whose id is echoed
     * @param method the classified method, recorded on the terminal event
     * @param security the established security snapshot, recorded on the terminal event
     */
    private void writeInterceptorRejection(
            RoutingContext context, JsonObject envelope, McpMethod method, @Nullable SecurityContextSnapshot security) {
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        Object id = idOf(envelope);
        int status = httpStatusFor(INTERCEPTOR_REJECTED);
        byte[] responseBytes;
        try {
            // The echoed id is client-controlled (up to the request reader's bounded maxStringLength),
            // so — exactly like every other terminal writer in this class — this response is bounded at
            // mcp.output.maxBytes through encodeCapped rather than the unbounded codec.encode, with the
            // same degrade-to-id-less fallback below when even that cannot fit.
            responseBytes = responseWriter.encodeCapped(
                    McpResponseWriter.errorResponse(id, INTERCEPTOR_REJECTED, INTERCEPTOR_REJECTED_MESSAGE));
        } catch (OutputCapExceededException overCap) {
            // Routed through boundedErrorResponse, which serializes through the same capped stream every
            // other terminal writer in this class uses, rather than fully allocating an id-bearing
            // response before checking whether it fits.
            byte[] fallback = responseWriter.boundedErrorResponse(id, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent overCapTerminal = McpTerminalEvents.failed(
                    context,
                    method,
                    McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    security);
            write(context, 500, fallback, overCapTerminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpTerminalEvents.rejected(
                context,
                method,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERCEPTOR,
                status,
                INTERCEPTOR_REJECTED,
                security);
        write(context, status, responseBytes, terminal);
    }

    /**
     * Writes the bounded, non-leaking JSON-RPC error response for a failed official-params or
     * negotiation check. Official {@code params} validation produces {@code -32602 Invalid params};
     * header/body disagreement and Phase-1 negotiation policy produce {@code -32020 Header/body
     * mismatch}, except an unsupported version, which is {@code -32022 Unsupported protocol version}.
     * Both occur before negotiation completes, so the terminal event carries no {@code
     * protocolVersion}. This is unlike {@link #writeInterceptorRejection}, which runs only after
     * negotiation has succeeded and therefore does carry the negotiated version. Correlation and
     * security are already established and remain recorded.
     *
     * @param context the request context
     * @param envelope the successfully decoded envelope whose id is echoed when it fits the cap
     * @param method the classified method, recorded on the terminal event
     * @param security the established security snapshot, recorded on the terminal event
     * @param error the bounded official-params or negotiation error
     */
    private void writePreDispatchProtocolRejection(
            RoutingContext context,
            JsonObject envelope,
            McpMethod method,
            @Nullable SecurityContextSnapshot security,
            McpProtocolCodec.CodecError error) {
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        int code = error.code();
        int status = httpStatusFor(code);
        byte[] errorBytes;
        try {
            // Serializes once through the same capped stream every other terminal writer in this class
            // uses, so a large client-controlled id can never allocate the entire response before the
            // promised cap applies, degrading to the id-less internal error below only when the cap
            // actually trips while bytes are being produced.
            errorBytes = responseWriter.encodeCapped(
                    McpResponseWriter.errorResponse(idOf(envelope), code, error.message(), error.data()));
        } catch (OutputCapExceededException overCap) {
            byte[] fallback = responseWriter.boundedErrorResponse(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent overCapTerminal = McpTerminalEvents.failedBeforeNegotiation(
                    context,
                    method,
                    McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    security);
            write(context, 500, fallback, overCapTerminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpTerminalEvents.rejectedBeforeNegotiation(
                context,
                method,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.PROTOCOL,
                status,
                code,
                security);
        write(context, status, errorBytes, terminal);
    }

    /**
     * Adds the response headers a per-identity filtered result requires: the body itself already
     * advertises {@code cacheScope: private} with a bounded {@code ttlMs} in its JSON payload, but
     * without an HTTP-level cache directive a shared cache (a CDN, a corporate proxy, a browser's
     * disk cache) has no signal not to store or replay one caller's filtered discovery or tool listing
     * for another. {@code Cache-Control: private, no-store} forbids shared-cache storage outright, and
     * {@code Vary: Authorization} additionally tells any cache that does key on the caller that
     * authorization is part of the cache key.
     *
     * @param context the request whose response headers are set; must not have started writing yet
     */
    static void putIdentityFilteredCacheHeaders(RoutingContext context) {
        context.response().putHeader("Cache-Control", "private, no-store");
        context.response().putHeader("Vary", "Authorization");
    }

    /**
     * Writes the same protocol-equivalent {@code -32602} response {@link
     * McpPolicyEnforcer#unknownOrUnauthorizedError()} defines, so an invalid cursor, a denied tool, and
     * an unknown tool all yield byte-identical bodies and the same HTTP status — the
     * status comes from the shared {@link #httpStatusFor} mapping, never a bespoke one. Always
     * {@code application/json}: an unknown or denied {@code tools/call} never reaches SSE selection
     * (unknown tools and authorization denial return JSON).
     *
     * @param toolName the requested tool name recorded on the internal terminal event for telemetry
     *     only — never serialized to the wire, so it has no bearing on the indistinguishability
     *     guarantee; callers with no tool identity (an invalid {@code tools/list} cursor, or a
     *     structurally invalid {@code tools/call} name) pass {@link
     *     McpRequestTerminalEvent#UNKNOWN_TOOL_NAME}
     */
    void writeUnknownOrUnauthorized(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            McpMethod method,
            String toolName) {
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        McpProtocolCodec.CodecError error = McpPolicyEnforcer.unknownOrUnauthorizedError();
        Object id = idOf(envelope);
        int status = httpStatusFor(error.code());
        byte[] body;
        try {
            // The echoed id is client-controlled (up to the request reader's bounded maxStringLength),
            // so — exactly like every other terminal writer in this class — this response is bounded at
            // mcp.output.maxBytes through encodeCapped rather than the unbounded codec.encode, with the
            // same degrade-to-id-less fallback below when even that cannot fit.
            body = responseWriter.encodeCapped(McpResponseWriter.errorResponse(id, error.code(), error.message()));
        } catch (OutputCapExceededException overCap) {
            // See writeDiscovery's identical note.
            byte[] fallback = responseWriter.boundedErrorResponse(id, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent overCapTerminal = McpTerminalEvents.failed(
                    context,
                    method,
                    method == McpMethod.TOOLS_CALL ? toolName : McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    security);
            write(context, 500, fallback, overCapTerminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpTerminalEvents.rejected(
                context,
                method,
                method == McpMethod.TOOLS_CALL ? toolName : McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.AUTHORIZATION,
                status,
                error.code(),
                security);
        write(context, status, body, terminal);
    }

    /**
     * Decides one registered tool for {@code caller}: against its typed policy's requirements when the
     * registry retained them at registration, otherwise against its descriptor's access record. Both
     * {@code tools/list} and {@code tools/call} decide through this one seam, so a listed tool is
     * always rechecked with the same effective policy at call time.
     */
    Future<AuthorizationDecision> decideTool(McpToolDescriptor descriptor, SecurityContext caller) {
        return toolRegistry
                .policyAnnotations(descriptor.name())
                .map(requirements -> policyEnforcer.decide(descriptor, requirements, caller))
                .orElseGet(() -> policyEnforcer.decide(descriptor, caller));
    }

    /**
     * Returns the already-schema-validated request progress token, when one was supplied: a string or
     * integer whose JSON form, quotes and escapes included, fits the progress-token byte bound.
     */
    @Nullable
    static Object progressTokenOf(JsonObject envelope) {
        Object meta = McpProtocolCodec.paramsOf(envelope).get("_meta");
        if (!(meta instanceof Map<?, ?> metaMap)) {
            return null;
        }
        Object token = McpResponseWriter.scalarValue(metaMap.get("progressToken"));
        return token != null && McpResponseWriter.fitsJsonText(token, MAX_PROGRESS_TOKEN_BYTES) ? token : null;
    }

    /**
     * Runs the output stage's single, bounded normalization pass: converts an application handler's
     * structured result value to the one bounded, JSON-compatible canonical shape ({@code Map}/
     * {@code List}/scalar) reused for output-schema validation, the completion view's {@code toolOutput},
     * and the wire embed — the output cap bounds both the terminal message and the structured-value
     * normalization.
     *
     * <p>Called exactly once per completed invocation, from {@link McpToolsCallHandler#invokeAndRespond}'s {@code
     * result.onComplete} handler, before validation, observation, or encoding ever run. Nothing else in
     * this class converts a handler's raw structured value a second time:
     * {@link McpToolsCallHandler#writeToolResult} and
     * {@link McpResponseWriter#toolCallResponse} accept and reuse the already-normalized value.
     *
     * <p><strong>Bounded as bytes are produced, in one pass over {@code value}.</strong> The output
     * cap has two halves to enforce independently: the normalization of an
     * application structured value, and the complete terminal message. Both now run through the same
     * mechanism: {@code value} is serialized exactly once into a {@link CappedOutputStream} via {@link
     * #encodeCapped}, which aborts with {@link OutputCapExceededException} the moment the running byte
     * count would exceed {@code mcp.output.maxBytes} — before a full byte array, let alone a full tree,
     * is ever materialized. The resulting bounded byte array — never {@code value} itself again — is
     * then parsed back into the canonical {@code Map}/{@code List}/scalar shape through {@link
     * #normalizationDecoder}, never {@link #OUTPUT}: the output setup reads floats as {@code Double},
     * which would lose the exact decimals the tool profile wrote.
     * This still touches
     * {@code value}'s own state (bean getters, {@code toString}, custom serializers) exactly once: the
     * parse step reads the bytes {@link #encodeCapped} already produced, not {@code value}. A
     * probe-then-convert shape that serializes {@code value} twice would regress the "normalized
     * exactly once" guarantee ({@code
     * McpOutputPipelineIT#shouldNormalizeAndValidateAStructuredResultOnce} pins it); reusing {@link
     * #encodeCapped} as the sole serialization step — parsed once, not re-serialized — preserves that
     * guarantee while also bounding this stage independently of the terminal-message encode in {@link
     * #writeToolResult}.
     *
     * @param value the application handler's structured content, or {@code null} for a text-only result
     * @return the normalized JSON-compatible value, or {@code null} when {@code value} is {@code null}
     * @throws OutputCapExceededException when {@code value}'s own canonical JSON representation would
     *     exceed {@code mcp.output.maxBytes}
     */
    @Nullable
    Object normalizeStructuredContent(@Nullable Object value) {
        return normalizeStructuredContent(value, NEUTRAL_OUTPUT_WRITER);
    }

    /** Uses a generated invoker's effective-profile writer, retaining the neutral fixture fallback. */
    Object normalizeStructuredContent(McpToolInvoker invoker, @Nullable Object value) {
        McpStructuredOutputWriter writer = invoker.structuredOutputWriter().orElse(NEUTRAL_OUTPUT_WRITER);
        return normalizeStructuredContent(value, writer);
    }

    /** Serializes once through {@code writer}, then reparses only the bounded bytes it produced. */
    private Object normalizeStructuredContent(@Nullable Object value, McpStructuredOutputWriter writer) {
        if (value == null) {
            return null;
        }
        byte[] bounded = encodeCapped(value, writer);
        // A bound or a non-finite token the reader refuses fails here with the profile's neutral codec
        // exception, which the caller answers as a serialization failure.
        return plainValue(normalizationDecoder.decode(bounded, Object.class));
    }

    /**
     * Unwraps the result reader's top-level {@code JsonObject} or {@code JsonArray} to its plain {@code
     * Map} or {@code List}, so the handed-on output never carries a Vert.x JSON type; nested values are
     * already plain and a scalar passes through unchanged.
     */
    @Nullable
    private static Object plainValue(@Nullable Object decoded) {
        return switch (decoded) {
            case JsonObject object -> object.getMap();
            case JsonArray array -> array.getList();
            case null, default -> decoded;
        };
    }

    /**
     * Writes one complete JSON-RPC message SSE-framed as a single {@code event: message} / {@code
     * data:} block, through the same {@link #write} settlement path every other response uses — so the
     * two-phase logical-settlement-before-byte-write ordering, the coordinator's first-observed-wins
     * guard, and the completion accounting are identical to the JSON write paths. Framing and writing
     * happen in the same call, so no byte of this SSE message reaches the wire before it is complete.
     *
     * @return {@code true} when this call won the coordinator's first-observed-wins settlement race
     *     and the write proceeded, {@code false} when a prior settlement already claimed it and this
     *     write was suppressed ({@link McpToolsCallHandler#writeToolResult} uses this to decide
     *     whether its result is reported)
     */
    static boolean writeSse(RoutingContext context, int status, byte[] jsonPayload, McpRequestTerminalEvent terminal) {
        return write(
                context,
                status,
                McpResponseWriter.sseFrame(jsonPayload),
                terminal,
                context.get(TERMINAL_FALLBACK_BODY_KEY));
    }

    /**
     * A cancellation signal that is never cancelled, used only as the defensive fallback for a null
     * completion coordinator ({@link McpToolsCallHandler#invokeAndRespond} above) — the same null-guard every other
     * coordinator use in this class already applies. Every ordinarily admitted request instead
     * receives {@link McpCompletionCoordinator#cancellation()}, which fires on disconnect,
     * reset, or a failed write. {@link #cancelled()} returns a future backed by a {@link Promise} that
     * is deliberately never completed, matching the interface's "never completed otherwise" contract.
     */
    static final class NoOpCancellationSignal implements McpCancellationSignal {
        static final NoOpCancellationSignal INSTANCE = new NoOpCancellationSignal();

        private final Future<Void> neverCompletes = Promise.<Void>promise().future();

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public Future<Void> cancelled() {
            return neverCompletes;
        }
    }

    static void completeAuthenticationRejection(RoutingContext context) {
        int status = context.statusCode();
        // An authentication rejection terminates before identity establishment, and the event
        // contract forbids it from carrying security facts.
        reject(context, McpMethod.OTHER, McpErrorType.AUTHENTICATION, status >= 400 ? status : 401, null);
    }

    /**
     * Starts a routing pass that matches the MCP mount path: no request is admitted by this pass until
     * {@link #begin} runs in it, so a failure raised in a pass that never reaches the MCP router, such
     * as one a route of another mount answers after a reroute, is not MCP's. Registered on the main
     * router by {@link McpFailureOwnership} so it runs on every pass, ahead of every mount.
     *
     * @param context the main router's routing context
     */
    void startPass(RoutingContext context) {
        context.remove(ADMITTED_PASS_KEY);
        context.next();
    }

    /**
     * Takes a failure raised after {@link #begin} admitted the request in the current routing pass, and
     * leaves every other failure to the next failure handler.
     *
     * <p>Vert.x Web restarts failure-handler lookup from the main router whenever a handler of a mounted
     * router fails the request, so the failure handler of an earlier mount that matches the path, or an
     * application failure handler on the main router, would otherwise answer an admitted request
     * with its own error response and leave MCP's observation unsettled. {@link McpFailureOwnership}
     * registers this method ahead of every mount so MCP answers its own admitted request. The request
     * counts as admitted only while this pass's {@link #begin} holds the coordinator the request owns,
     * which excludes a request that was rerouted out of the mount, that never reached {@code begin}, and
     * one whose coordinator belongs to another request.
     *
     * @param context the main router's failing routing context
     */
    void handleAdmittedFailure(RoutingContext context) {
        McpCompletionCoordinator coordinator = ownedCoordinator(context);
        if (coordinator == null || context.get(ADMITTED_PASS_KEY) != coordinator) {
            context.next();
            return;
        }
        handleFailure(context);
    }

    /** Completes failures from optional authentication and identity establishment without leakage. */
    void handleFailure(RoutingContext context) {
        if (context.response().ended()) {
            // The response was already ended (a handler wrote then failed). Do not attempt a second
            // write — that throws — but still settle the completion coordinator, so an admitted
            // request never leaves its observation open without a terminal and a completion.
            settleEndedFailure(context);
            return;
        }
        int status = context.statusCode();
        if (status < 400) {
            status = 500;
        }
        if (status == 401 || status == 403) {
            reject(context, McpMethod.OTHER, McpErrorType.AUTHENTICATION, status, null);
            return;
        }
        // An internal failure can occur on either side of identity establishment; the snapshot is
        // null exactly when no context was established before the failure.
        reject(context, classifiedMethodOf(context), McpErrorType.INTERNAL, status, establishedSecurity());
    }

    /**
     * Settles an admitted request whose response already ended before {@link #handleFailure} ran.
     *
     * <p>The ordinary {@link #reject} path writes a rejection body through {@link #write}; that is
     * unsafe once {@code response.ended()} is true. This path claims the request, then drives the
     * coordinator's two-phase write settlement ({@link McpCompletionCoordinator#beginWrite} then
     * {@link McpCompletionCoordinator#finishWrite}) with no byte write, so observers still receive
     * exactly one terminal then one completion. When the coordinator already settled, {@code
     * beginWrite} loses and {@code finishWrite} either completes a stalled prior write or is a
     * no-op once completion has already been emitted — first-observed-wins either way. A request
     * with no owned coordinator (admission rejection before {@link #begin}) is left alone.
     */
    private void settleEndedFailure(RoutingContext context) {
        McpCompletionCoordinator coordinator = ownedCoordinator(context);
        if (coordinator == null) {
            return;
        }
        int status = context.statusCode();
        if (status < 400) {
            status = 500;
        }
        McpErrorType errorType;
        @Nullable SecurityContextSnapshot security;
        if (status == 401 || status == 403) {
            errorType = McpErrorType.AUTHENTICATION;
            security = null;
        } else {
            errorType = McpErrorType.INTERNAL;
            security = establishedSecurity();
        }
        // An authentication rejection keeps OTHER, exactly as handleFailure reports it, so it never
        // enters tools/call evidence capture.
        McpMethod method = errorType == McpErrorType.AUTHENTICATION ? McpMethod.OTHER : classifiedMethodOf(context);
        McpRequestTerminalEvent terminal = McpTerminalEvents.rejected(
                context, method, toolNameFor(context, method), errorType, status, null, security);
        RequestCompletionRecorder.claimForOtherTransport(context);
        boolean responseCommitted = context.response().headWritten();
        // WRITTEN requires a committed response; an ended response with no head is WRITE_FAILED.
        McpTransportOutcome transport =
                responseCommitted ? McpTransportOutcome.WRITTEN : McpTransportOutcome.WRITE_FAILED;
        coordinator.beginWrite(terminal);
        coordinator.finishWrite(transport, responseCommitted, Instant.now());
    }

    // --- Request deadline ---

    /**
     * Arms the per-request wall-clock deadline of {@code mcp.requestDeadlineMs} for this request, a
     * no-op when it is {@code 0}.
     *
     * <p>Called from the mount's first route, ahead of cheap admission and {@code BodyHandler}, so the
     * deadline covers every stage a request can hang in. The timer is cancelled by the routing
     * context's end handler on every exit path; a reroute that re-enters the mount arms a second
     * timer that the same end handler cancels. A request that an application handler reroutes out of
     * the mount after {@link #begin} stays under this deadline, so such a composition should leave the
     * deadline disabled.
     *
     * @param context the request's routing context on the mount router
     */
    void armRequestDeadline(RoutingContext context) {
        long deadlineMs = config.requestDeadlineMs();
        if (deadlineMs <= 0) {
            return;
        }
        long timerId = context.vertx().setTimer(deadlineMs, ignored -> expireRequestDeadline(context));
        context.addEndHandler(ignored -> context.vertx().cancelTimer(timerId));
    }

    /**
     * Stops the routing chain for a request whose response was already ended or whose connection is
     * gone, so a stage that is released late (a hung authentication handler or identity resolver
     * completing after the request deadline answered it) cannot run the stages that follow.
     *
     * @param context the request's routing context on the mount router
     */
    void continueWhileOpen(RoutingContext context) {
        HttpServerResponse response = context.response();
        if (response.ended() || response.closed()) {
            return;
        }
        context.next();
    }

    /**
     * Ends a request whose deadline elapsed while its response was still open.
     *
     * <p>Before {@link #begin} no lifecycle observation exists, so the request is answered with the
     * bounded {@code 504} directly and its inbound side is aborted (see {@link #answerBeforeBegin}).
     * After it, the request settles through its completion coordinator as a cancelled {@link
     * McpErrorType#TIMEOUT} terminal that keeps the identity established so far, with a {@code RESET}
     * completion and the cancellation signal fired, which also fences every later stage and a late
     * tool result. The completion vocabulary has no timeout value, so a {@code CANCELLED} outcome
     * with {@link McpErrorType#TIMEOUT} is the discriminator. A response whose head is not committed
     * then receives a bounded {@code 504} JSON-RPC error; a committed (streaming) response is reset
     * with {@code CANCEL}, or the connection is closed on HTTP/1.1, so the client sees an error
     * instead of a silently truncated {@code 200}. A response whose final write was already issued is
     * left to the shared connection write timeout.
     */
    private void expireRequestDeadline(RoutingContext context) {
        HttpServerResponse response = context.response();
        if (response.ended() || response.closed()) {
            return;
        }
        try {
            McpCompletionCoordinator coordinator = ownedCoordinator(context);
            if (coordinator == null) {
                answerBeforeBegin(context);
                return;
            }
            boolean committed = response.headWritten();
            // The terminal records what the client receives: the bounded 504 and its JSON-RPC code, or
            // the status already on the wire for a stream that is about to be reset.
            McpRequestTerminalEvent terminal = settlementTerminal(
                    context,
                    startedAt(context),
                    McpErrorType.TIMEOUT,
                    committed ? response.getStatusCode() : 504,
                    committed ? null : INTERNAL_ERROR);
            RequestCompletionRecorder.claimForOtherTransport(context);
            byte[] deadlineBody = committed
                    ? null
                    : responseWriter.boundedErrorResponse(null, INTERNAL_ERROR, REQUEST_DEADLINE_MESSAGE);
            if (deadlineBody != null) {
                response.setStatusCode(504).putHeader("content-type", JSON_CONTENT_TYPE);
                if (coordinator.hasListeners()) {
                    // Bound before settlement: settleReset publishes the completion, and a listener's
                    // view must report the 504 the client receives, with the headers it carries.
                    coordinator.bindResponse(deadlineBody, headerListsOf(response.headers()));
                }
            }
            // A bounded 504 or a stream reset is emitted either way, so the response counts as committed.
            coordinator.settleReset(terminal, true);
            if (deadlineBody == null) {
                response.reset(STREAM_CANCEL_CODE);
                return;
            }
            response.end(Buffer.buffer(deadlineBody));
        } catch (RuntimeException failure) {
            // Never leave a request open because the expiry itself failed; the failure still reaches
            // the context's exception handler.
            response.reset(STREAM_CANCEL_CODE);
            throw failure;
        }
    }

    /**
     * Answers a request that exceeded its deadline before {@link #begin} created a lifecycle
     * observation (cheap admission or body aggregation), then aborts its inbound side.
     *
     * <p>Answering is not enough on its own: Vert.x ends only the response, so a stalled upload would
     * keep its HTTP/2 stream slot and the buffered body for as long as the client trickles bytes.
     * The stream is therefore reset with {@code NO_ERROR}, which RFC 9113 allows once a complete
     * response was sent, and an HTTP/1.1 connection is closed after the response. The routing context
     * is then failed so a late body completion cannot continue into later stages.
     */
    private void answerBeforeBegin(RoutingContext context) {
        HttpServerRequest request = context.request();
        HttpServerResponse response = context.response();
        boolean multiplexed = request.version() == HttpVersion.HTTP_2;
        if (!multiplexed) {
            response.putHeader("connection", "close");
        }
        response.setStatusCode(504)
                .putHeader("content-type", JSON_CONTENT_TYPE)
                .end(Buffer.buffer(
                        responseWriter.boundedErrorResponse(null, INTERNAL_ERROR, REQUEST_DEADLINE_MESSAGE)));
        if (multiplexed && !request.isEnded()) {
            response.reset(STREAM_NO_ERROR_CODE);
        }
        context.fail(504);
    }

    // --- Settlement seam wiring ---

    /**
     * Registers the disconnect and reset settlement hook for one request.
     *
     * <p>Settlement is driven from {@link RoutingContext#addEndHandler}, which Vert.x Web multicasts to
     * every registered handler and which fires on normal end, on an exception, and on a connection
     * close. A failed outcome is a premature disconnect or a stream reset, classified by cause; a
     * succeeded outcome is a normal end: MCP's two-phase write path has already settled it, or, when
     * another handler answered the request, the observation {@code begin} opened is closed one context turn
     * later with a cancelled, not-settled-by-MCP terminal (see {@link
     * McpCompletionCoordinator#settleNotSettledByMcp}). A failed outcome signalled from inside this request's own terminal {@code end()} call
     * (see {@link McpCompletionCoordinator#endResponse}) was produced by that write rather than by
     * the peer: a response written outside the connection's read loop, such as from a timer task, is
     * reported that way over HTTP/2 although the write succeeds. It is settled one context turn
     * later, by which time the {@code end()} future has normally decided {@code WRITTEN} or {@code
     * WRITE_FAILED}; a write that is still pending then is recovered like any stalled write. Each
     * settlement drives the coordinator's first-observed-wins guard, so a hook that fires after a
     * normal write is suppressed. Unless {@code mcp.requestDeadlineMs} is configured, MCP arms no
     * whole-request timer of its own: transport liveness is shared {@link HttpConfig}
     * idle/read/write timeout behavior, so an idle or slow connection is closed by the shared HTTP
     * layer and reaches this same hook, classified as transport cancellation rather than a distinct
     * timeout. The request deadline ends the response itself and settles through the coordinator
     * directly, so it does not depend on this hook.
     *
     * <p><strong>Why not the response handlers.</strong> {@code context.response().closeHandler(...)}
     * and {@code .exceptionHandler(...)} are single-slot setters: last writer wins. Vert.x Web's {@code
     * RoutingContextImpl} installs its <em>own</em> response {@code endHandler}, {@code exceptionHandler}
     * and {@code closeHandler} the first time anything calls {@code addEndHandler} — which {@link
     * RequestContextLifecycle} does, first, for every request — so registering through those single-slot
     * setters here would silently replace Vert.x Web's, and every routing-context end handler would stop
     * firing on this mount for a disconnect or a reset, including {@link
     * RequestContextLifecycle.Handle#closeAll()}: the correlation binding {@link #bindCorrelation}
     * registers with it, and every other holder binding on the request, would never be torn down when a
     * client vanished. Registering through {@code addEndHandler} instead, which is multicast, keeps both
     * Vert.x Web's own handlers and this settlement hook firing for every exit path.
     * {@code McpDisconnectCleanupIT} pins it against a real Vert.x server.
     *
     * <p><strong>Classification.</strong> The same measurement fixes the transport outcome, which the
     * single {@code AsyncResult} must now carry rather than two separate handlers: Vert.x
     * delivers {@link HttpClosedException} for an orderly close and a plain {@code SocketException}
     * ("Connection reset") for a hard RST, so the class of the cause — not which of two handlers fired —
     * selects {@code DISCONNECTED} or {@code RESET}. This is the same "classify by the end-handler
     * cause's class" technique {@code RestRequestCompletionEmitter} already uses, and it is strictly
     * more accurate than what it replaces: through the response handlers an orderly FIN close reached
     * {@code exceptionHandler} first and was recorded as {@code RESET}.
     *
     * <p><strong>Completion claim.</strong> This hook is one of MCP's two claim points, where MCP claims
     * the request from rest-core's completion emitter ({@link
     * RequestCompletionRecorder#claimForOtherTransport}) so that the emitter reports no completion
     * event for a request MCP reports itself; the other is the terminal writer, the private
     * five-argument {@code write}. The hook claims on every failed outcome, before it settles, and
     * also when the coordinator has already settled: MCP's completion then already exists (from a
     * write that won or from a failed progress write), or this settlement completes the stalled write.
     * It never claims on a succeeded outcome, because
     * MCP settles a normal end only through its own write path, which has already claimed: a request
     * that ended normally without that write, because a reroute took it out of this mount or a handler of
     * the mount answered it, is not MCP's to report, and rest-core reports it instead; MCP only closes
     * the observation it opened, without a claim, as a cancelled completion with error type {@link
     * McpErrorType#HTTP} that the module documents as the marker of such a request. Neither {@link #begin} nor an admission rejection on a request's first entry into the mount
     * claims: {@link #begin} runs before MCP knows it will settle the request, and such an admission
     * rejection is written before any coordinator or hook exists. The claim reaches the emitter in time, because this hook is registered in {@link #begin},
     * after the emitter's own end handler, and Vert.x Web runs end handlers in reverse registration
     * order. A reroute back into this mount registers no second hook (see {@link #begin}), so this one
     * hook, with the coordinator of the request's first pass, claims and settles the request.
     */
    private void registerSettlementHooks(
            RoutingContext context, McpCompletionCoordinator coordinator, Instant startedAt) {
        context.addEndHandler(outcome -> {
            if (outcome.succeeded()) {
                // A normal response end: the two-phase write path owns this settlement when it ran. When
                // it did not, another handler answered the request, so close the observation begin opened
                // without claiming the request, which rest-core reports.
                int status = context.response().getStatusCode();
                coordinator.settleNotSettledByMcp(
                        () -> settlementTerminal(context, startedAt, McpErrorType.HTTP, status, null),
                        context.response().headWritten());
                return;
            }
            RequestCompletionRecorder.claimForOtherTransport(context);
            // A failure signalled from inside this request's own terminal end() call is settled a
            // turn later, after the end() future has had its say (see settleAfterEndCall).
            coordinator.settleAfterEndCall(() -> {
                McpRequestTerminalEvent terminal = settlementTerminal(context, startedAt, McpErrorType.TRANSPORT);
                boolean responseCommitted = context.response().headWritten();
                if (outcome.cause() instanceof HttpClosedException) {
                    coordinator.settleDisconnected(terminal, responseCommitted);
                } else {
                    coordinator.settleReset(terminal, responseCommitted);
                }
            });
        });
    }

    /**
     * Synthesizes the cancelled terminal facts for a disconnect, reset, or timeout settlement from the
     * captured request facts.
     *
     * <p>The reported method and tool name are the identity this dispatcher had
     * legitimately already established at the point of settlement — {@link McpTerminalEvents#classifiedMethodOf} and
     * {@link McpTerminalEvents#resolvedToolNameOf} — never an invented value and never the caller-supplied raw
     * tool-name
     * string. A settlement that lands before {@link #dispatch} ever classified the method, or before
     * {@link McpToolsCallHandler#writeToolsCall} ever resolved a tool, still reports {@link McpMethod#OTHER}/{@link
     * McpRequestTerminalEvent#UNKNOWN_TOOL_NAME}, because
     * those two accessors themselves fall back to them.
     *
     * @param context the request context whose established security snapshot is captured
     * @param startedAt the instant the request began
     * @param errorType the transport or timeout error classification
     * @return the synthesized cancelled terminal event
     */
    private McpRequestTerminalEvent settlementTerminal(
            RoutingContext context, Instant startedAt, McpErrorType errorType) {
        return settlementTerminal(context, startedAt, errorType, 0, null);
    }

    /** As above, for a settlement that also answers the client with {@code httpStatus}. */
    private McpRequestTerminalEvent settlementTerminal(
            RoutingContext context,
            Instant startedAt,
            McpErrorType errorType,
            int httpStatus,
            @Nullable Integer protocolErrorCode) {
        return McpTerminalEvents.cancelled(
                context, startedAt, errorType, httpStatus, protocolErrorCode, establishedSecurity());
    }

    /**
     * Snapshots the security context MCP identity establishment bound for this request.
     *
     * <p>Returns {@code null} when no context is bound — i.e. the request terminated before MCP
     * identity establishment completed. The no-scheme admit path clears any ambient
     * {@link SecurityRuntime} holder binding before identity resolution, so a foreign ROOT-middleware
     * snapshot cannot be mistaken for an MCP-established identity here.
     *
     * @return the established snapshot, or {@code null} when no context is bound
     */
    private @Nullable SecurityContextSnapshot establishedSecurity() {
        SecurityContext current = securityRuntime.current();
        return current == null ? null : SecurityContextSnapshot.from(current);
    }

    /**
     * Emits a bounded protocol-failure response for a non-discovery frame.
     *
     * <p>The codec classifies the frame — malformed to {@code -32700}, invalid envelope to
     * {@code -32600}, unknown method to {@code -32601} — and produces the canonical, non-leaking error
     * bytes. The emitted HTTP status is derived from that same code, so status and body always agree.
     * A structurally valid but not-yet-exposed supported method (tools/list, tools/call) has no
     * classified codec error and settles through the bounded internal-error response.
     *
     * <p>Builds the error node from {@code decoded}'s own already-classified id, code, and message —
     * never by re-analyzing the raw body a second time (that classification is {@link #dispatch}'s one
     * {@code codec.decodeEnvelope} call, reused here, not repeated) — and serializes it exactly once
     * through the capped stream {@link #encodeCapped} every other terminal writer in this class uses,
     * so a large client-controlled id can never allocate the full response before the cap is checked.
     *
     * @param context the request context
     * @param decoded the already-decoded envelope this dispatch produced, reused so the body is
     *     decoded only once on the dispatch path
     * @param security the established security snapshot, or {@code null}
     */
    private void emitProtocolError(
            RoutingContext context, McpProtocolCodec.Decoded decoded, @Nullable SecurityContextSnapshot security) {
        Object id = decoded.isError() ? McpResponseWriter.scalarValue(decoded.id()) : null;
        int code = decoded.isError() ? decoded.error().code() : INTERNAL_ERROR;
        String message = decoded.isError() ? decoded.error().message() : INTERNAL_ERROR_MESSAGE;
        int status = httpStatusFor(code);
        McpErrorType errorType = code == INTERNAL_ERROR ? McpErrorType.INTERNAL : McpErrorType.PROTOCOL;
        byte[] errorBytes;
        try {
            errorBytes = responseWriter.encodeCapped(McpResponseWriter.errorResponse(id, code, message));
        } catch (OutputCapExceededException overCap) {
            // The classified error echoes the request id, whose only unbounded element can push the
            // response past mcp.output.maxBytes (a string id is bounded by the request reader's fixed
            // maxStringLength, 20,000,000 chars, far above the minimum cap). Degrade to a bounded
            // id-less internal error so the hard cap holds — the emitted status, terminal, and body
            // stay consistent as a 500 internal error. boundedErrorResponse(null, ...) is trusted to
            // fit, exactly like every other degrade path in this class.
            errorBytes = responseWriter.boundedErrorResponse(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            code = INTERNAL_ERROR;
            status = httpStatusFor(INTERNAL_ERROR);
            errorType = McpErrorType.INTERNAL;
        }
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        McpRequestTerminalEvent terminal = McpTerminalEvents.rejected(
                context, McpMethod.OTHER, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME, errorType, status, code, security);
        write(context, status, errorBytes, terminal);
    }

    /**
     * The shared JSON-RPC-code-to-HTTP-status mapping. {@code INVALID_PARAMS} ({@code -32602}) maps to
     * {@code 400} here — once, in this one shared factory — so a denied tool, an unknown tool, and an
     * invalid cursor all resolve the same status alongside the same response body;
     * splitting the mapping per call site would reinstate an existence oracle.
     */
    static int httpStatusFor(int protocolCode) {
        return switch (protocolCode) {
            case METHOD_NOT_FOUND -> 404;
            case PARSE_ERROR, INVALID_REQUEST -> 400;
            case McpPolicyEnforcer.UNKNOWN_OR_UNAUTHORIZED_CODE -> 400;
            case NEGOTIATION_MISMATCH -> 400;
            case McpProtocolCodec.UNSUPPORTED_PROTOCOL_VERSION -> 400;
            case MISSING_REQUIRED_CLIENT_CAPABILITY -> 400;
            case INTERCEPTOR_REJECTED -> 403;
            default -> 500;
        };
    }

    private static byte[] bodyBytes(RoutingContext context) {
        Buffer buffer = context.body() == null ? null : context.body().buffer();
        return buffer == null ? new byte[0] : buffer.getBytes();
    }

    private static void reject(
            RoutingContext context,
            McpMethod method,
            McpErrorType errorType,
            int status,
            @Nullable SecurityContextSnapshot security) {
        write(
                context,
                status,
                null,
                McpTerminalEvents.rejected(
                        context, method, toolNameFor(context, method), errorType, status, null, security));
    }

    /**
     * Writes a bounded internal-error fallback as an HTTP {@code 500} labelled {@code application/json}.
     * The label replaces any media type a handler set before it failed; once the response head is on the
     * wire it can no longer change, so it is left as sent.
     *
     * @param context the request context
     * @param body the bounded JSON-RPC error body
     * @param terminal the terminal event the write publishes
     */
    static void writeJsonFallback(RoutingContext context, byte[] body, McpRequestTerminalEvent terminal) {
        if (!context.response().headWritten()) {
            context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        }
        write(context, 500, body, terminal);
    }

    // Package-private (not private) so McpWritePhaseSettlementTest can drive this exact
    // write path directly, stubbing HttpServerResponse#end(...) to return a Promise-backed future the
    // test owns and completes explicitly — no socket, no timing dependency. The write orchestration
    // itself (beginWrite before the byte write, finishWrite after) does not depend on this visibility.
    // The boolean return reports only
    // whether this call won beginWrite's settlement race and the write proceeded — most callers
    // ignore it; only writeSse/writeToolResult
    // observe it, to arm the tool output only for a write that actually won.
    static boolean write(RoutingContext context, int status, @Nullable byte[] body, McpRequestTerminalEvent terminal) {
        @Nullable
        byte[] terminalFallbackBody =
                context.get(SSE_SELECTED_KEY) == Boolean.TRUE ? context.get(TERMINAL_FALLBACK_BODY_KEY) : null;
        return write(context, status, body, terminal, terminalFallbackBody);
    }

    /**
     * MCP's one terminal writer: every MCP response, success, bounded error or rejection, is written
     * and ended here. The two exceptions are the request deadline's own bounded {@code 504} and stream
     * reset ({@link #expireRequestDeadline}), which settle through the coordinator first.
     *
     * <p><strong>Ownership.</strong> The writer reads the request's coordinator through {@link
     * #ownedCoordinator}, so it uses only a coordinator that {@link #begin} built for this request. An
     * empty slot, another request's coordinator, or a value of another type is no coordinator: the
     * writer then makes no claim, publishes no terminal, settles nothing and writes the response
     * directly, as it writes an admission rejection, and the other request's coordinator is never
     * touched.
     *
     * <p><strong>Completion claim.</strong> When the request has its own coordinator, the writer
     * claims the request from rest-core's completion emitter ({@link
     * RequestCompletionRecorder#claimForOtherTransport}) before {@code beginWrite}, and so before the
     * response ends and any end handler runs. This is the start of MCP's terminal write path, one of
     * MCP's two claim points; the other is the end handler {@link #registerSettlementHooks} registers,
     * for a disconnect or a reset. A {@code reject} after {@link #begin}, such as an authentication
     * rejection taken by MCP's own failure handler, writes through here, so it is claimed with no
     * claim call of its own. On a request's first entry into the mount, an admission rejection (a
     * disallowed method, {@code Origin}, {@code Content-Type} or {@code Accept}) and the body-limit
     * rejection are written before {@link #begin} runs, so the writer finds no coordinator and makes no
     * claim: MCP opens no observation for such a request, and rest-core reports it as an ordinary
     * request with one completion event. A request rejected at re-admission after a reroute back into
     * the mount owns the first pass's coordinator, which the writer claims: it gets one MCP completion
     * and no rest-core completion event. {@link #begin} makes no claim, because a request it admits
     * can still leave MCP unsettled.
     */
    private static boolean write(
            RoutingContext context,
            int status,
            @Nullable byte[] body,
            McpRequestTerminalEvent terminal,
            @Nullable byte[] terminalFallbackBody) {
        McpCompletionCoordinator coordinator = ownedCoordinator(context);
        byte[] effectiveBody = body;
        McpRequestTerminalEvent effectiveTerminal = terminal;
        if (coordinator != null
                && body != null
                && terminalFallbackBody != null
                && !coordinator.canReserveResponseBytes(body.length)
                && coordinator.canReserveResponseBytes(terminalFallbackBody.length)) {
            effectiveBody = terminalFallbackBody;
            effectiveTerminal = terminalForResponseBudget(terminal);
        }
        if (coordinator != null) {
            RequestCompletionRecorder.claimForOtherTransport(context);
        }
        // Logical settlement precedes the byte write: beginWrite publishes the terminal and claims
        // the shared first-observed latch. If a settlement (disconnect or reset) already won, the
        // client-visible write is superseded and must be suppressed — otherwise a slow handler's late
        // write would reach a client the shared HttpConfig liveness timeout already abandoned.
        // The admission-rejection path has no coordinator and writes directly with no
        // terminal/observation. A slow client (e.g. a stopped TCP receive window) can leave this
        // end(buffer) future pending indefinitely, so the write phase CAN stall. That is not left
        // unbounded PROVIDED the shared HttpConfig liveness bound is actually armed: the
        // disconnect/exception settlement hooks registered in registerSettlementHooks reach the
        // coordinator on the same request-owning context, and McpCompletionCoordinator's
        // completeOnContext drives finishWrite from there when it finds settlement already claimed by
        // this beginWrite — so a stalled end() cannot strand the request past that bound. The bound
        // itself is not automatic: idleTimeoutSeconds/readIdleTimeoutSeconds both default to
        // 0/disabled, and writeIdleTimeoutSeconds does not qualify on its own — it fires only while a
        // write is actually in flight, so it cannot reclaim a connection that opens and then never
        // reads or writes again. McpServerConfigValidator's startup gate is what guarantees an enabled
        // mount always has at least one of the two qualifying timeouts armed, which is what makes this
        // comment true.
        if (coordinator != null && !coordinator.beginWrite(effectiveTerminal)) {
            return false;
        }
        if (coordinator != null && effectiveBody != null && !coordinator.reserveResponseBytes(effectiveBody.length)) {
            coordinator.finishWrite(
                    McpTransportOutcome.WRITE_FAILED, context.response().headWritten(), Instant.now());
            context.response().end();
            return false;
        }
        if (!context.response().headWritten()) {
            context.response().setStatusCode(status);
        }
        // The response, bound for a completion listener's view at the single shared terminal writer,
        // so every path that produces a response (a result, a bounded error or a rejection) is covered.
        // It is bound after settlement is won and the bytes are reserved, and before end(), so an
        // inline end handler cannot build the view first. A tool result is made visible only when the
        // bytes written are the result's own.
        if (coordinator != null) {
            if (coordinator.hasListeners()) {
                coordinator.bindResponse(
                        effectiveBody, headerListsOf(context.response().headers()));
            }
            coordinator.promoteToolOutput(effectiveBody == body);
        }
        Handler<AsyncResult<Void>> onEnd = result -> {
            if (coordinator != null) {
                coordinator.finishWrite(
                        result.succeeded() ? McpTransportOutcome.WRITTEN : McpTransportOutcome.WRITE_FAILED,
                        // The completion records the response's actual commit state, not the end()
                        // success flag: a write can fail after the head was already committed.
                        context.response().headWritten(),
                        Instant.now());
            }
        };
        // Without a coordinator there is no settlement hook, so there is nothing to mark.
        if (effectiveBody == null) {
            endResponse(coordinator, () -> context.response().end()).onComplete(onEnd);
            return true;
        }
        // SSE may already contain request-scoped progress frames, so the response is explicitly
        // chunked by selectSse and this terminal frame is appended to that same stream.
        Buffer terminalBody = Buffer.buffer(effectiveBody);
        endResponse(coordinator, () -> context.response().end(terminalBody)).onComplete(onEnd);
        return true;
    }

    /**
     * Runs the terminal response {@code end()} through the request's coordinator so a close the
     * transport delivers from inside that call is recognized as caused by the write itself.
     *
     * @param coordinator the request's coordinator, or {@code null} for the admission rejection
     * @param end the call that ends the response
     * @return the future {@code end} returned
     */
    private static Future<Void> endResponse(
            @Nullable McpCompletionCoordinator coordinator, Supplier<Future<Void>> end) {
        return coordinator == null ? end.get() : coordinator.endResponse(end);
    }

    /** Encodes through the selected writer while the dispatcher-owned sink enforces the byte cap. */
    private byte[] encodeCapped(Object value, McpStructuredOutputWriter writer) {
        return encodeCapped(value, writer, config.outputMaxBytes());
    }

    /** Encodes through the selected writer and the supplied byte cap. */
    private byte[] encodeCapped(Object value, McpStructuredOutputWriter writer, int maxBytes) {
        CappedOutputStream out = new CappedOutputStream(maxBytes);
        try {
            writer.write(value, out);
        } catch (OutputCapExceededException overCap) {
            throw overCap;
        } catch (IOException encodeFailure) {
            // Writing a fully in-memory node tree, or a handler's own structured value, to a byte sink
            // cannot fail on I/O; a failure here is a programming error, not a wire condition.
            throw new UncheckedIOException(encodeFailure);
        }
        return out.toByteArray();
    }

    /**
     * A byte sink that accumulates canonical output and aborts serialization the moment the running
     * byte count would exceed the configured cap, so an over-cap response is classified before its
     * full byte array is ever materialized.
     */
    static final class CappedOutputStream extends OutputStream {
        private final int cap;
        private final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();

        CappedOutputStream(int cap) {
            this.cap = cap;
        }

        @Override
        public void write(int b) {
            if (buffer.size() + 1 > cap) {
                throw new OutputCapExceededException();
            }
            buffer.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if ((long) buffer.size() + len > cap) {
                throw new OutputCapExceededException();
            }
            buffer.write(b, off, len);
        }

        byte[] toByteArray() {
            return buffer.toByteArray();
        }
    }

    /**
     * Signals that a response exceeded {@code mcp.output.maxBytes} while being serialized.
     *
     * <p>This sentinel never escapes {@link
     * McpRequestDispatcher} during real request handling — every catch site in this class converts it
     * into a bounded {@code isError} or internal-fallback response before returning, and it is never
     * rethrown past this class. It does not, however, take the exception-class convention's {@code private}
     * inner-sentinel exemption, because it is deliberately referenced from
     * outside this class for direct white-box testing of {@link CappedOutputStream} across three test
     * classes in this package — a {@code private} nested type would be inaccessible to those sibling
     * top-level test classes (nestmate access does not extend across separate top-level classes). It
     * therefore takes {@link TechnicalException} as its semantic root instead, consistent with the 500
     * {@link McpErrorType#SERIALIZATION} classification every catch site already gives it.
     */
    static final class OutputCapExceededException extends TechnicalException {
        OutputCapExceededException() {
            super("MCP response exceeded mcp.outputMaxBytes");
        }
    }
}
