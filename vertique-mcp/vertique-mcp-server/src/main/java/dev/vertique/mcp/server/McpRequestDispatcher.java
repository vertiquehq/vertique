// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.correlation.CorrelationContext;
import dev.vertique.core.correlation.CorrelationContextSnapshot;
import dev.vertique.core.correlation.TraceReference;
import dev.vertique.core.exception.TechnicalException;
import dev.vertique.core.extension.ExtensionPhase;
import dev.vertique.core.extension.ObserverFailureReporter;
import dev.vertique.core.extension.OrderedExtension;
import dev.vertique.correlation.CorrelationContextFactory;
import dev.vertique.mcp.interceptor.McpRequestContext;
import dev.vertique.mcp.interceptor.McpRequestInterceptor;
import dev.vertique.mcp.interceptor.McpToolInterceptor;
import dev.vertique.mcp.interceptor.McpToolInvocationContext;
import dev.vertique.mcp.lifecycle.McpAuthorizationSummary;
import dev.vertique.mcp.lifecycle.McpErrorType;
import dev.vertique.mcp.lifecycle.McpMethod;
import dev.vertique.mcp.lifecycle.McpOutcome;
import dev.vertique.mcp.lifecycle.McpRequestCompletedListener;
import dev.vertique.mcp.lifecycle.McpRequestLifecycleObserver;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.lifecycle.McpTransportOutcome;
import dev.vertique.mcp.tool.McpAccessMode;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpContent;
import dev.vertique.mcp.tool.McpInputRejectionException;
import dev.vertique.mcp.tool.McpPreparedToolCall;
import dev.vertique.mcp.tool.McpStructuredOutputWriter;
import dev.vertique.mcp.tool.McpToolAccess;
import dev.vertique.mcp.tool.McpToolAnnotations;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.mcp.tool.McpToolResult;
import dev.vertique.ratelimit.exception.RateLimitUnavailableException;
import dev.vertique.resilience.exception.ResilienceTimeoutException;
import dev.vertique.resilience.exception.ResilienceUnavailableException;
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
import dev.vertique.security.authz.AuthzReasonCodes;
import dev.vertique.security.origin.RequestOrigin;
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
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.json.schema.Validator;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * <p>{@code tools/call} resolves the requested name through the immutable {@link
 * McpToolRegistry}, reauthorizes the resolved descriptor through {@link McpPolicyEnforcer#decide}
 * exactly like {@code tools/list}, and maps an unknown name or a denied decision to the same
 * {@code -32602} JSON response {@link #writeUnknownOrUnauthorized} already produces — no tool is ever
 * invoked on that path. Only once a call is known, authorized, carries the client capabilities its
 * tool requires and passes tool admission (a missing capability or an admission rejection is answered
 * as JSON first) does the dispatcher select request-scoped SSE ({@code text/event-stream}, {@code
 * X-Accel-Buffering: no}) — unconditionally, before {@link McpToolInvoker#prepare} runs, so the
 * response is committed to SSE framing regardless of how invocation later resolves and never falls
 * back to JSON afterward — and only then runs stage 1 of the fixed request-time input pipeline: the
 * precompiled input schema validator compiled at composition. A schema rejection settles as the bounded text-only {@code
 * isError=true} tool-error outcome without ever calling {@code prepare()}. Only once schema validation
 * passes does the dispatcher invoke the generated invoker directly (no reflection); {@code prepare()}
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
    private static final String PROTOCOL_VERSION = McpCursorCodec.PROTOCOL_VERSION;

    /** The final protocol's mandatory discriminator for every successfully transported result. */
    private static final String COMPLETE_RESULT_TYPE = "complete";

    /** Discovery and listing results are never shared across authorization contexts. */
    private static final String PRIVATE_CACHE_SCOPE = "private";

    private static final String SERVER_INFO_META_KEY = "io.modelcontextprotocol/serverInfo";
    private static final String JSON_CONTENT_TYPE = "application/json";
    private static final String EVENT_STREAM_CONTENT_TYPE = "text/event-stream";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse(JSON_CONTENT_TYPE);
    private static final MediaType EVENT_STREAM_MEDIA_TYPE = MediaType.parse(EVENT_STREAM_CONTENT_TYPE);
    private static final byte[] SSE_PREFIX = "event: message\ndata: ".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_SUFFIX = "\n\n".getBytes(StandardCharsets.UTF_8);
    private static final int SSE_FRAME_OVERHEAD = SSE_PREFIX.length + SSE_SUFFIX.length;
    private static final int MAX_PROGRESS_TOKEN_BYTES = 4_096;

    static final int PARSE_ERROR = -32700;
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INTERNAL_ERROR = -32603;
    static final int MISSING_REQUIRED_CLIENT_CAPABILITY = -32021;
    /** Server-defined rate-limit code; distinct from every code the protocol schema defines. */
    static final int RATE_LIMITED = -32010;
    /** Upper bound for a {@code Retry-After} value; keeps an extreme application-supplied duration from overflowing. */
    private static final long MAX_RETRY_AFTER_SECONDS = 31_536_000L;

    private static final int MAX_HANDLER_FAILURE_CAUSE_HOPS = 8;

    /**
     * The standard, non-leaking message paired with {@link #INTERNAL_ERROR}. This class redeclares
     * every codec-classified code/message it needs locally (see {@link #NEGOTIATION_MISMATCH} below)
     * because the codec has no serializer: every error response is built and encoded here through the
     * capped stream (see {@link #boundedErrorResponse}).
     */
    private static final String INTERNAL_ERROR_MESSAGE = "Internal error";

    /** The fixed, non-leaking response for an exhausted configured admission policy. */
    private static final String RATE_LIMIT_EXCEEDED_MESSAGE = "Rate limit exceeded";

    /** The fixed, non-leaking response for an unavailable admission decision. */
    private static final String RATE_LIMIT_UNAVAILABLE_MESSAGE = "Rate limiting unavailable";

    /** The fixed, non-leaking response for a resilience attempt timeout. */
    private static final String RESILIENCE_TIMEOUT_MESSAGE = "Request timed out";

    /** The fixed, non-leaking response for resilience runtime unavailability. */
    private static final String RESILIENCE_UNAVAILABLE_MESSAGE = "Service unavailable";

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
     * The bounded, non-leaking text returned as the sole content item of a post-validation
     * {@link McpToolInterceptor} rejection. SSE was already selected before
     * this stage runs (invocation always follows {@link #selectSse}), so — like a stage 1 schema
     * rejection and a stage 2–4 {@link McpInputRejectionException} — this settles as a bounded
     * text-only {@code isError=true} tool result through {@link #writeToolResult}, never a JSON-RPC
     * protocol error. Carries no interceptor class name, reason, or exception text.
     */
    private static final String TOOL_INTERCEPTOR_REJECTED_MESSAGE = "Tool call rejected";

    /**
     * The canonical anonymous {@link SecurityContext} — {@code PrincipalType.ANONYMOUS} actor,
     * {@code none} authentication method, empty claims — synthesized by {@link
     * #establishedSecurityContext()} when no context is yet bound, matching {@code
     * McpIdentityEstablisher}'s own anonymous-binding shape for an unconfigured scheme.
     */
    private static final SecurityContext CANONICAL_ANONYMOUS =
            SecurityContexts.unauthenticated(SecurityIdentity.anonymous());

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
     * The hard per-page examination cap: a page examines at most this many multiples of
     * {@code mcp.tools.pageSize} candidates, bounding the authorization fan-out an unauthenticated
     * {@code tools/list} scan can trigger.
     */
    private static final int EXAMINATION_BUDGET_MULTIPLIER = 4;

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

    private static final String KEY_PREFIX = McpRequestDispatcher.class.getName();
    static final String COMPLETION_COORDINATOR_KEY = KEY_PREFIX + ".completionCoordinator";
    private static final String ADMITTED_PASS_KEY = KEY_PREFIX + ".admittedPass";
    static final String TERMINAL_FALLBACK_BODY_KEY = KEY_PREFIX + ".terminalFallbackBody";
    static final String SSE_SELECTED_KEY = KEY_PREFIX + ".sseSelected";
    private static final String STARTED_AT_KEY = KEY_PREFIX + ".startedAt";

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
     * the request through {@link #correlationOf}. Always a snapshot of the same live context bound onto
     * {@code ContextHolder} by {@link #bindCorrelation}, never an independently generated value. {@code
     * null} (the key absent) only before {@link #begin} runs, i.e. for a cheap-admission rejection on a request's first
     * entry in {@link #admitCheap}.
     */
    private static final String CORRELATION_KEY = KEY_PREFIX + ".correlation";

    /**
     * Routing-context key for this request's negotiated {@code
     * io.modelcontextprotocol/protocolVersion}, set only once {@link
     * McpProtocolCodec#validateNegotiation} succeeds in {@link #dispatch}, and read by every later
     * terminal-event construction site through {@link #protocolVersionOf}. {@code null} whenever
     * negotiation never ran or did not complete — a request rejected at or before negotiation carries
     * no negotiated version: it is emitted only when negotiation completed.
     */
    private static final String PROTOCOL_VERSION_KEY = KEY_PREFIX + ".protocolVersion";

    /**
     * Routing-context key for the {@link McpAuthorizationSummary} of the one real {@link
     * McpPolicyEnforcer#decide} evaluation a {@code tools/call} request's dispatch performs, set in
     * {@link #writeToolsCall} immediately once that decision resolves and read by every
     * later terminal-event construction site on the same request through {@link #authorizationOf}.
     * {@code null} for every other method, and for a {@code tools/call} request that never reaches an
     * actual policy evaluation (a structurally missing/blank name): authorization is present only
     * after an actual policy evaluation.
     */
    private static final String AUTHORIZATION_KEY = KEY_PREFIX + ".authorization";

    /**
     * Routing-context key for this request's classified {@link McpMethod},
     * stored once in {@link #dispatch} immediately after {@link #classifyMethod} runs and read by
     * {@link #settlementTerminal} through {@link #classifiedMethodOf} so a disconnect/reset abort
     * terminal reports the identity the dispatcher had legitimately already established, rather than
     * always inventing {@link McpMethod#OTHER}. {@code null} only before {@link #dispatch} ever ran
     * for this request (e.g. a cheap-admission rejection on a first entry); {@link #classifiedMethodOf} reports {@link
     * McpMethod#OTHER} for that case, matching every other pre-dispatch abort's existing identity.
     */
    private static final String METHOD_KEY = KEY_PREFIX + ".method";

    /**
     * Routing-context key for the resolved {@code tools/call} tool name, stored
     * once in {@link #writeToolsCall} immediately once the requested name resolves to a real,
     * registry-validated {@link McpToolDescriptor} — never the raw, caller-supplied candidate string,
     * which is unbounded except by the wire's own string-length limit — and read by {@link
     * #settlementTerminal} through {@link #resolvedToolNameOf}. {@code null} whenever no tool was ever
     * resolved for this request (every non-{@code tools/call} method, and a {@code tools/call} whose
     * name never matched a registered tool); {@link #resolvedToolNameOf} reports {@link
     * McpRequestTerminalEvent#UNKNOWN_TOOL_NAME} for that case, matching the never-invent rule every
     * other unresolved-name terminal in this class already follows.
     */
    private static final String RESOLVED_TOOL_NAME_KEY = KEY_PREFIX + ".resolvedToolName";

    /**
     * Compact, insertion-order-preserving success encoder, canonicalized identically to the codec's
     * encoder ({@code WRITE_BIGDECIMAL_AS_PLAIN}). The response is streamed through a byte-bounded
     * {@link CappedOutputStream} so serialization stops at {@code mcp.output.maxBytes} as bytes are
     * produced, rather than materializing a full buffer that the cap then rejects.
     */
    private static final ObjectMapper OUTPUT_ENCODER = JsonMapper.builder()
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            // Keep non-finite spellings unquoted so the strict normalization reparse rejects them
            // rather than admitting a JSON string value.
            .disable(JsonWriteFeature.WRITE_NAN_AS_STRINGS)
            .build();

    /** Compatibility writer for protocol-owned values and hand-written framework fixtures. */
    private static final McpStructuredOutputWriter NEUTRAL_OUTPUT_WRITER =
            (value, destination) -> OUTPUT_ENCODER.writeValue(destination, value);

    /**
     * Parses the bytes {@link #encodeCapped} already produced back into the canonical {@code
     * Map}/{@code List}/scalar output shape. Its independent document and token constraints come from
     * {@code mcp.outputMaxBytes} and {@code mcp.outputMaxTokens}; no fixed node budget remains.
     *
     * <p>{@link DeserializationFeature#USE_BIG_DECIMAL_FOR_FLOATS} preserves scale-sensitive and
     * large finite decimals. This reader never sees the raw application object and therefore does not
     * create a second serialization pass.
     */
    private final ObjectMapper normalizationDecoder;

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
    private final List<McpToolInterceptor> orderedToolInterceptors;
    private final McpProtocolCodec codec;
    private final McpToolRegistry toolRegistry;
    private final McpPolicyEnforcer policyEnforcer;
    private final McpToolAdmission toolAdmission;
    private final McpCursorCodec cursorCodec;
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
            CorrelationContextFactory correlationContextFactory) {
        this.config = config;
        this.securityRuntime = securityRuntime;
        this.lifecycleObservers = Set.copyOf(lifecycleObservers);
        this.completedListeners = Set.copyOf(completedListeners);
        this.orderedRequestInterceptors = sortedAndValidatedRequestInterceptors(requestInterceptors);
        this.orderedToolInterceptors = sortedAndValidatedToolInterceptors(toolInterceptors);
        this.codec = new McpProtocolCodec(httpConfig, config.ingressMaxTokens());
        this.toolRegistry = toolRegistry;
        this.policyEnforcer = policyEnforcer;
        this.toolAdmission = toolAdmission;
        this.cursorCodec = new McpCursorCodec();
        this.contextHolder = contextHolder;
        this.correlationContextFactory = correlationContextFactory;
        this.normalizationDecoder = buildNormalizationDecoder(config.outputMaxBytes(), config.outputMaxTokens());
    }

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
    private static ObjectMapper buildNormalizationDecoder(int outputMaxBytes, int outputMaxTokens) {
        StreamReadConstraints constraints = StreamReadConstraints.builder()
                .maxTokenCount(outputMaxTokens)
                .maxDocumentLength(outputMaxBytes)
                .build();
        JsonFactory factory =
                JsonFactory.builder().streamReadConstraints(constraints).build();
        return JsonMapper.builder(factory)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .build();
    }

    /**
     * Exposes {@link #normalizationDecoder}'s constraints for structural regression assertions
     * (test-only seam; no production caller).
     *
     * @return this instance's normalization reader
     */
    ObjectMapper normalizationDecoder() {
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
     * establishes it, at composition time, before any request reaches {@link #runToolInterceptors}.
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
        byte[] terminalFallback = sseFrame(boundedSseErrorResponse(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE));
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
    private static McpCompletionCoordinator ownedCoordinator(RoutingContext context) {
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
    private static Context requestOwningContext(RoutingContext context) {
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
    private static <T> Future<T> anchoredOnContext(Future<T> future, @Nullable Context owningContext) {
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
     * event. {@link #writeToolsList} already models this exact idiom inline for its own stage.
     *
     * <p>Safe to call from any continuation reached on this request: the context-
     * anchoring guarantee ({@link #anchoredOnContext}) keeps every such continuation running on the
     * request's own owning Vert.x context, the same context {@link McpCompletionCoordinator}'s
     * cancellation signal is confined to, so this synchronous read never races a concurrent mutation.
     *
     * @param context the request context
     * @return {@code true} when this request has already settled and must do no further work
     */
    private static boolean isSettled(RoutingContext context) {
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
     * this class's own {@link #correlationOf} — which snapshots the same live context rather than a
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
     * Returns this request's {@link CorrelationContextSnapshot}, or {@code null} when {@link #begin}
     * has not yet run (a cheap-admission rejection on a first entry).
     */
    @Nullable
    private static CorrelationContextSnapshot correlationOf(RoutingContext context) {
        return context.get(CORRELATION_KEY);
    }

    /**
     * The maximum accepted length of a stored negotiated protocol version, mirroring {@link
     * dev.vertique.mcp.lifecycle.McpRequestTerminalEvent}'s own bound on the same fact.
     */
    private static final int MAX_PROTOCOL_VERSION_CHARS = 64;

    /**
     * Returns this request's negotiated {@code io.modelcontextprotocol/protocolVersion}, or {@code
     * null} when negotiation never ran or did not complete (emitted only when negotiation completed).
     *
     * <p>Total by construction — every terminal-event construction
     * site in this class feeds this method's return value straight into a factory that would throw
     * {@link IllegalArgumentException} for a blank, over-length, or control-character-bearing value
     * ({@link McpRequestTerminalEvent}'s own compact constructor). {@link McpProtocolCodec#validateNegotiation}
     * already rejects such a value before it is ever stored under {@link #PROTOCOL_VERSION_KEY}, so this
     * re-check is defense in depth, not the primary gate: it exists so that no construction site can ever
     * throw regardless of how a value happened to reach the routing context, rather than trusting every
     * future caller of {@code context.put(PROTOCOL_VERSION_KEY, ...)} to already have validated it.
     */
    @Nullable
    private static String protocolVersionOf(RoutingContext context) {
        String stored = context.get(PROTOCOL_VERSION_KEY);
        if (stored == null
                || stored.isBlank()
                || stored.length() > MAX_PROTOCOL_VERSION_CHARS
                || stored.chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        return stored;
    }

    /**
     * Returns the {@link McpAuthorizationSummary} of this request's one real policy evaluation, or
     * {@code null} when this request never reached one (authorization is present only after an
     * actual policy evaluation).
     */
    @Nullable
    private static McpAuthorizationSummary authorizationOf(RoutingContext context) {
        return context.get(AUTHORIZATION_KEY);
    }

    /**
     * Returns this request's classified {@link McpMethod}, or {@link
     * McpMethod#OTHER} when {@link #dispatch} never stored one for this request — matching the
     * pre-dispatch identity every other abort terminal in this class already carries.
     */
    private static McpMethod classifiedMethodOf(RoutingContext context) {
        // The key is predictable and the data map is shared, so a value of another type counts as
        // none instead of failing the failure handler with a ClassCastException.
        Object stored = context.get(METHOD_KEY);
        return stored instanceof McpMethod method ? method : McpMethod.OTHER;
    }

    /**
     * Returns this request's resolved {@code tools/call} tool name, or {@link
     * McpRequestTerminalEvent#UNKNOWN_TOOL_NAME} when {@link #writeToolsCall} never resolved one for
     * this request — the never-invent rule: the raw, caller-supplied candidate string is never
     * retained or returned here.
     */
    private static String resolvedToolNameOf(RoutingContext context) {
        // A predictable key in shared data: a value of another type counts as none.
        Object stored = context.get(RESOLVED_TOOL_NAME_KEY);
        return stored instanceof String name ? name : McpRequestTerminalEvent.UNKNOWN_TOOL_NAME;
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
    private static @Nullable JsonNode idOf(JsonObject envelope) {
        return scalarNode(envelope.getValue("id"));
    }

    /**
     * Converts a decoded string or integer, the only shapes a usable request id or progress token takes, to the
     * node a response echoes. Response building still writes Jackson nodes; the decoded request holds plain
     * values.
     *
     * @param value a decoded value
     * @return the matching text or integer node, or {@code null} for {@code null} or any other value
     */
    private static @Nullable JsonNode scalarNode(@Nullable Object value) {
        return switch (value) {
            case String text -> JsonNodeFactory.instance.textNode(text);
            case Integer number -> JsonNodeFactory.instance.numberNode(number);
            case Long number -> JsonNodeFactory.instance.numberNode(number);
            case BigInteger number -> JsonNodeFactory.instance.numberNode(number);
            case null, default -> null;
        };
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
    private SecurityContext establishedSecurityContext() {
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
                writeDiscovery(context, envelope, security);
                return;
            case TOOLS_LIST:
                writeToolsList(context, envelope, security);
                return;
            case TOOLS_CALL:
                writeToolsCall(context, envelope, security);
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
     * the bounded internal-error fallback, exactly like {@link #writeToolsListFallback}. Bounded through
     * {@link #boundedErrorResponse}, so the fallback response is always subject to the same
     * {@code mcp.output.maxBytes} cap check as every other terminal writer in this class.
     */
    private void writeDispatchFallback(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security) {
        byte[] fallback = boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.failed(
                startedAt(context),
                Instant.now(),
                McpMethod.OTHER,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERNAL,
                500,
                INTERNAL_ERROR,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
        write(context, 500, fallback, terminal);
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
        byte[] fallback = boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.failed(
                startedAt(context),
                Instant.now(),
                method,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERNAL,
                500,
                INTERNAL_ERROR,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
        write(context, 500, fallback, terminal);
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
     * Runs the ordered post-validation tool-interceptor chain sequentially from {@code index},
     * short-circuiting at the first rejection: a synchronous
     * {@link McpToolInterceptor#beforeInvocation} throw, a {@code null} returned future, and a future
     * that resolves failed all fail closed the same way — the next interceptor is never invoked and
     * the generated invocation never runs. An empty ordered chain (the zero-interceptor composition)
     * succeeds immediately. Mirrors {@link #runRequestInterceptors} exactly, reusing the same ordering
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
     * Writes the bounded, non-leaking JSON-RPC error response for a pre-dispatch interceptor
     * rejection (a request-interceptor rejection always returns JSON). Carries no
     * interceptor class name, reason, or exception text — only the fixed
     * {@link #INTERCEPTOR_REJECTED}/{@link #INTERCEPTOR_REJECTED_MESSAGE} pair, exactly like
     * {@link McpPolicyEnforcer#unknownOrUnauthorizedError()} does for its own stage.
     *
     * <p>This method is reached from {@link #dispatch} only once {@link McpProtocolCodec#validateNegotiation}
     * has already succeeded — negotiation always completes strictly before {@link #runRequestInterceptors}
     * ever runs — so, unlike {@link #writePreDispatchProtocolRejection}, the terminal event here does carry the
     * negotiated {@code protocolVersion} via {@link #protocolVersionOf}, on both the normal-response and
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
        JsonNode id = idOf(envelope);
        int status = httpStatusFor(INTERCEPTOR_REJECTED);
        byte[] responseBytes;
        try {
            // The echoed id is client-controlled (up to the request reader's bounded maxStringLength),
            // so — exactly like every other terminal writer in this class — this response is bounded at
            // mcp.output.maxBytes through encodeCapped rather than the unbounded codec.encode, with the
            // same degrade-to-id-less fallback below when even that cannot fit.
            responseBytes = encodeCapped(errorNode(id, INTERCEPTOR_REJECTED, INTERCEPTOR_REJECTED_MESSAGE));
        } catch (OutputCapExceededException overCap) {
            // Routed through boundedErrorResponse, which serializes through the same capped stream every
            // other terminal writer in this class uses, rather than fully allocating an id-bearing
            // response before checking whether it fits.
            byte[] fallback = boundedErrorResponse(id, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent overCapTerminal = McpRequestTerminalEvent.failed(
                    startedAt(context),
                    Instant.now(),
                    method,
                    McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    protocolVersionOf(context),
                    authorizationOf(context),
                    security,
                    correlationOf(context),
                    originOf(context));
            write(context, 500, fallback, overCapTerminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.rejected(
                startedAt(context),
                Instant.now(),
                method,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERCEPTOR,
                status,
                INTERCEPTOR_REJECTED,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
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
            errorBytes = encodeCapped(errorNode(idOf(envelope), code, error.message(), error.data()));
        } catch (OutputCapExceededException overCap) {
            byte[] fallback = boundedErrorResponse(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent overCapTerminal = McpRequestTerminalEvent.failed(
                    startedAt(context),
                    Instant.now(),
                    method,
                    McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    null,
                    null,
                    security,
                    correlationOf(context),
                    originOf(context));
            write(context, 500, fallback, overCapTerminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.rejected(
                startedAt(context),
                Instant.now(),
                method,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.PROTOCOL,
                status,
                code,
                null,
                null,
                security,
                correlationOf(context),
                originOf(context));
        write(context, status, errorBytes, terminal);
    }

    /**
     * Writes the discovery result, bounding serialization at {@code mcp.output.maxBytes} as bytes are
     * produced. An over-cap response is classified as a bounded internal error and never emitted.
     */
    private void writeDiscovery(RoutingContext context, JsonObject envelope, SecurityContextSnapshot security) {
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        putIdentityFilteredCacheHeaders(context);
        byte[] payload;
        try {
            payload = encodeCapped(discoveryResponse(envelope));
        } catch (OutputCapExceededException overCap) {
            // boundedErrorResponse serializes the id-bearing attempt through the same capped stream
            // and degrades to the minimal id-less internal error — itself encoded the same bounded way,
            // not assumed to fit — only when that attempt also exceeds the cap.
            byte[] fallback = boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent terminal = McpRequestTerminalEvent.failed(
                    startedAt(context),
                    Instant.now(),
                    McpMethod.SERVER_DISCOVER,
                    McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    protocolVersionOf(context),
                    authorizationOf(context),
                    security,
                    correlationOf(context),
                    originOf(context));
            write(context, 500, fallback, terminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.success(
                startedAt(context),
                Instant.now(),
                McpMethod.SERVER_DISCOVER,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                200,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
        write(context, 200, payload, terminal);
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
    private static void putIdentityFilteredCacheHeaders(RoutingContext context) {
        context.response().putHeader("Cache-Control", "private, no-store");
        context.response().putHeader("Vary", "Authorization");
    }

    /**
     * Builds the canonical {@code DiscoverResult} response node, echoing the request id and stamping
     * the configured server identity into result {@code _meta}.
     *
     * @param envelope the validated request envelope whose id is echoed
     * @return the JSON-RPC response node
     */
    private ObjectNode discoveryResponse(JsonObject envelope) {
        ObjectNode serverInfo = OUTPUT_ENCODER.createObjectNode();
        serverInfo.put("name", config.serverName());
        serverInfo.put("version", config.serverVersion());
        ObjectNode meta = OUTPUT_ENCODER.createObjectNode();
        meta.set(SERVER_INFO_META_KEY, serverInfo);
        ArrayNode supportedVersions = OUTPUT_ENCODER.createArrayNode();
        supportedVersions.add(PROTOCOL_VERSION);
        ObjectNode capabilities = OUTPUT_ENCODER.createObjectNode();
        // Capability means the operation family is implemented, not that this immutable
        // registry (or a caller's authorized view) currently contains a tool. listChanged stays
        // absent because this server has no dynamic-registry notification mechanism.
        capabilities.set("tools", OUTPUT_ENCODER.createObjectNode());
        ObjectNode result = OUTPUT_ENCODER.createObjectNode();
        // The official DiscoverResult requires resultType, supportedVersions, capabilities, ttlMs,
        // and cacheScope; the configured server identity is stamped into result _meta.
        result.put("resultType", COMPLETE_RESULT_TYPE);
        result.set("supportedVersions", supportedVersions);
        result.set("capabilities", capabilities);
        result.put("ttlMs", config.toolsTtlMs());
        result.put("cacheScope", PRIVATE_CACHE_SCOPE);
        result.set("_meta", meta);
        ObjectNode response = OUTPUT_ENCODER.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("result", result);
        JsonNode id = idOf(envelope);
        response.set("id", id != null ? id : NullNode.getInstance());
        return response;
    }

    // --- tools/list ---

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
    private void writeToolsList(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security) {
        McpCompletionCoordinator coordinator = ownedCoordinator(context);
        if (coordinator != null && coordinator.cancellation().isCancelled()) {
            return;
        }
        Map<String, Object> params = McpProtocolCodec.paramsOf(envelope);
        Object cursorValue = params.get("cursor");
        // An explicit null cursor is present and not a string, so it is rejected like any other non-string.
        if (params.containsKey("cursor") && !(cursorValue instanceof String)) {
            writeUnknownOrUnauthorized(
                    context, envelope, security, McpMethod.TOOLS_LIST, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME);
            return;
        }
        String anchor = null;
        Integer positionAnchorIndex = null;
        if (cursorValue instanceof String cursor) {
            McpCursorCodec.Decoded decoded = cursorCodec.decode(cursor, toolRegistry.digest());
            if (decoded.isInvalid()) {
                writeUnknownOrUnauthorized(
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
        SecurityContext caller = establishedSecurityContext();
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
            var decisionFuture = decideTool(descriptor, caller);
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
     * Bounded through {@link #boundedErrorResponse}, so the fallback is always subject to the same
     * {@code mcp.output.maxBytes} cap check.
     */
    private void writeToolsListFallback(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security, Throwable cause) {
        // cause is deliberately never read (see writeDispatchByMethodFailure's identical note).
        byte[] fallback = boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.failed(
                startedAt(context),
                Instant.now(),
                McpMethod.TOOLS_LIST,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERNAL,
                500,
                INTERNAL_ERROR,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
        write(context, 500, fallback, terminal);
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
        byte[] fallback = boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.failed(
                startedAt(context),
                Instant.now(),
                McpMethod.TOOLS_LIST,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.AUTHORIZATION,
                500,
                INTERNAL_ERROR,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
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
            payload = encodeCapped(toolsListResponse(envelope, result));
        } catch (OutputCapExceededException overCap) {
            // boundedErrorResponse serializes through the capped stream rather than materializing the
            // full response before measuring it — see writeDiscovery's identical note.
            byte[] fallback = boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent terminal = McpRequestTerminalEvent.failed(
                    startedAt(context),
                    Instant.now(),
                    McpMethod.TOOLS_LIST,
                    McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    protocolVersionOf(context),
                    authorizationOf(context),
                    security,
                    correlationOf(context),
                    originOf(context));
            write(context, 500, fallback, terminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.success(
                startedAt(context),
                Instant.now(),
                McpMethod.TOOLS_LIST,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                200,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
        write(context, 200, payload, terminal);
    }

    /**
     * Builds the canonical {@code ListToolsResult} response node: the visible tools in scanned order,
     * an opaque {@code nextCursor} only after this page examined a candidate and candidates remain,
     * and the mandatory {@code ttlMs} and {@code cacheScope=private} cache hints.
     */
    private ObjectNode toolsListResponse(JsonObject envelope, ScanResult result) {
        ArrayNode tools = OUTPUT_ENCODER.createArrayNode();
        for (McpToolDescriptor descriptor : result.visible()) {
            tools.add(toolNode(descriptor));
        }
        ObjectNode serverInfo = OUTPUT_ENCODER.createObjectNode();
        serverInfo.put("name", config.serverName());
        serverInfo.put("version", config.serverVersion());
        ObjectNode meta = OUTPUT_ENCODER.createObjectNode();
        meta.set(SERVER_INFO_META_KEY, serverInfo);
        ObjectNode result0 = OUTPUT_ENCODER.createObjectNode();
        result0.put("resultType", COMPLETE_RESULT_TYPE);
        result0.set("tools", tools);
        NextAnchor nextAnchor = result.nextAnchor();
        if (nextAnchor != null) {
            String cursor = nextAnchor.isPositional()
                    ? cursorCodec.encodePosition(nextAnchor.positionIndex(), toolRegistry.digest())
                    : cursorCodec.encode(nextAnchor.name(), toolRegistry.digest());
            result0.put("nextCursor", cursor);
        }
        result0.put("ttlMs", config.toolsTtlMs());
        result0.put("cacheScope", PRIVATE_CACHE_SCOPE);
        result0.set("_meta", meta);
        ObjectNode response = OUTPUT_ENCODER.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("result", result0);
        JsonNode id = idOf(envelope);
        response.set("id", id != null ? id : NullNode.getInstance());
        return response;
    }

    /** Builds one {@code Tool} node from a visible descriptor. */
    private static JsonNode toolNode(McpToolDescriptor descriptor) {
        ObjectNode node = OUTPUT_ENCODER.createObjectNode();
        node.put("name", descriptor.name());
        if (descriptor.title() != null) {
            node.put("title", descriptor.title());
        }
        node.put("description", descriptor.description());
        node.set("inputSchema", parseSchema(descriptor.inputSchema()));
        if (descriptor.outputSchema() != null) {
            node.set("outputSchema", parseSchema(descriptor.outputSchema()));
        }
        node.set("annotations", annotationsNode(descriptor.annotations()));
        return node;
    }

    /** Builds the {@code ToolAnnotations} node from the descriptor's published behavior hints. */
    private static JsonNode annotationsNode(McpToolAnnotations annotations) {
        ObjectNode node = OUTPUT_ENCODER.createObjectNode();
        node.put("readOnlyHint", annotations.readOnlyHint());
        node.put("destructiveHint", annotations.destructiveHint());
        node.put("idempotentHint", annotations.idempotentHint());
        node.put("openWorldHint", annotations.openWorldHint());
        return node;
    }

    /** Parses an already-validated canonical schema JSON string into a node for embedding. */
    private static JsonNode parseSchema(String json) {
        try {
            return OUTPUT_ENCODER.readTree(json);
        } catch (IOException impossible) {
            // The schema strings embedded here were already compiled by McpSchemaRegistry at startup;
            // a failure here is a programming error, not a wire condition.
            throw new UncheckedIOException(impossible);
        }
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
    private void writeUnknownOrUnauthorized(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            McpMethod method,
            String toolName) {
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        McpProtocolCodec.CodecError error = McpPolicyEnforcer.unknownOrUnauthorizedError();
        JsonNode id = idOf(envelope);
        int status = httpStatusFor(error.code());
        byte[] body;
        try {
            // The echoed id is client-controlled (up to the request reader's bounded maxStringLength),
            // so — exactly like every other terminal writer in this class — this response is bounded at
            // mcp.output.maxBytes through encodeCapped rather than the unbounded codec.encode, with the
            // same degrade-to-id-less fallback below when even that cannot fit.
            body = encodeCapped(errorNode(id, error.code(), error.message()));
        } catch (OutputCapExceededException overCap) {
            // See writeDiscovery's identical note.
            byte[] fallback = boundedErrorResponse(id, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent overCapTerminal = McpRequestTerminalEvent.failed(
                    startedAt(context),
                    Instant.now(),
                    method,
                    method == McpMethod.TOOLS_CALL ? toolName : McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    protocolVersionOf(context),
                    authorizationOf(context),
                    security,
                    correlationOf(context),
                    originOf(context));
            write(context, 500, fallback, overCapTerminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.rejected(
                startedAt(context),
                Instant.now(),
                method,
                method == McpMethod.TOOLS_CALL ? toolName : McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.AUTHORIZATION,
                status,
                error.code(),
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
        write(context, status, body, terminal);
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
            body = encodeCapped(errorNode(idOf(envelope), RATE_LIMITED, message));
        } catch (OutputCapExceededException overCap) {
            body = boundedErrorResponse(null, RATE_LIMITED, message);
        }
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        context.response().putHeader("Cache-Control", "no-store");
        McpRequestTerminalEvent terminal = failed
                ? McpRequestTerminalEvent.failed(
                        startedAt(context),
                        Instant.now(),
                        McpMethod.TOOLS_CALL,
                        toolName,
                        McpErrorType.RATE_LIMIT,
                        status,
                        RATE_LIMITED,
                        protocolVersionOf(context),
                        authorizationOf(context),
                        security,
                        correlationOf(context),
                        originOf(context))
                : McpRequestTerminalEvent.rejected(
                        startedAt(context),
                        Instant.now(),
                        McpMethod.TOOLS_CALL,
                        toolName,
                        McpErrorType.RATE_LIMIT,
                        status,
                        RATE_LIMITED,
                        protocolVersionOf(context),
                        authorizationOf(context),
                        security,
                        correlationOf(context),
                        originOf(context));
        write(context, status, body, terminal);
    }

    private static String retryAfterSeconds(Duration retryAfter) {
        long seconds = retryAfter.getSeconds() + (retryAfter.getNano() > 0 ? 1L : 0L);
        return Long.toString(Math.max(1L, Math.min(seconds, MAX_RETRY_AFTER_SECONDS)));
    }

    // --- tools/call ---

    /**
     * Resolves, reauthorizes, and dispatches one zero-argument {@code tools/call} request.
     *
     * <p>A structurally missing/blank name, an unresolved name, or a denied decision all settle
     * through {@link #writeUnknownOrUnauthorized} — the exact same JSON response {@code tools/list}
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
    private void writeToolsCall(
            RoutingContext context, JsonObject envelope, @Nullable SecurityContextSnapshot security) {
        // The settlement guard, mirroring writeToolsList's own entry check for this sibling
        // stage.
        if (isSettled(context)) {
            return;
        }
        if (!(McpProtocolCodec.paramsOf(envelope).get("name") instanceof String toolName) || toolName.isBlank()) {
            writeUnknownOrUnauthorized(
                    context, envelope, security, McpMethod.TOOLS_CALL, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME);
            return;
        }
        McpToolInvoker invoker = toolRegistry.invokersByName().get(toolName);
        // establishedSecurityContext() (never null) rather than the raw securityRuntime.current():
        // McpPolicyEnforcer#decide null-checks its caller and would throw for the null the raw runtime
        // value can carry.
        SecurityContext caller = establishedSecurityContext();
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
                writeUnknownOrUnauthorized(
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
        decideTool(registered, caller).onComplete(ar -> {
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
                writeUnknownOrUnauthorized(context, envelope, security, McpMethod.TOOLS_CALL, toolName);
                return;
            }
            // Recorded for every terminal event this request still produces,
            // whether the decision denies (writeUnknownOrUnauthorized below) or permits (every
            // terminal writeToolResult/writeSseFallback eventually reaches inside invokeAndRespond).
            context.put(AUTHORIZATION_KEY, McpPolicyEnforcer.summarize(ar.result()));
            if (!ar.result().permitted()) {
                writeUnknownOrUnauthorized(context, envelope, security, McpMethod.TOOLS_CALL, toolName);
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

    /**
     * Decides one registered tool for {@code caller}: against its typed policy's requirements when the
     * registry retained them at registration, otherwise against its descriptor's access record. Both
     * {@code tools/list} and {@code tools/call} decide through this one seam, so a listed tool is
     * always rechecked with the same effective policy at call time.
     */
    private Future<AuthorizationDecision> decideTool(McpToolDescriptor descriptor, SecurityContext caller) {
        return toolRegistry
                .policyAnnotations(descriptor.name())
                .map(requirements -> policyEnforcer.decide(descriptor, requirements, caller))
                .orElseGet(() -> policyEnforcer.decide(descriptor, caller));
    }

    /** Writes the standard pre-invocation error for a tool whose client capability is absent. */
    private void writeMissingRequiredClientCapability(
            RoutingContext context,
            JsonObject envelope,
            @Nullable SecurityContextSnapshot security,
            String toolName,
            Set<String> missingCapabilities) {
        ObjectNode response =
                errorNode(idOf(envelope), MISSING_REQUIRED_CLIENT_CAPABILITY, "Missing required client capability");
        ObjectNode requiredCapabilities = OUTPUT_ENCODER.createObjectNode();
        missingCapabilities.forEach(name -> requiredCapabilities.set(name, OUTPUT_ENCODER.createObjectNode()));
        ObjectNode data = OUTPUT_ENCODER.createObjectNode();
        data.set("requiredCapabilities", requiredCapabilities);
        ((ObjectNode) response.get("error")).set("data", data);

        byte[] body;
        int status = 400;
        int code = MISSING_REQUIRED_CLIENT_CAPABILITY;
        try {
            body = encodeCapped(response);
        } catch (OutputCapExceededException overCap) {
            body = boundedErrorResponse(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            status = 500;
            code = INTERNAL_ERROR;
        }
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.rejected(
                startedAt(context),
                Instant.now(),
                McpMethod.TOOLS_CALL,
                toolName,
                code == INTERNAL_ERROR ? McpErrorType.SERIALIZATION : McpErrorType.PROTOCOL,
                status,
                code,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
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
     * stage-1 rejection, while any other {@code RuntimeException} from {@code prepare()}/{@code
     * invoke()} stays the pre-existing internal-error fallback.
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
                new McpRequestContext(McpMethod.TOOLS_CALL, establishedSecurityContext(), correlationOf(context)),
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
                    } catch (RuntimeException | StackOverflowError invokeFailure) {
                        // prepared.invoke() is the generated call directly into the application's own tool
                        // handler — the most direct lifecycle callback on this whole path. Catching
                        // StackOverflowError here, not just RuntimeException, prevents a recursing handler from
                        // stranding the request, exactly like the invocation and terminal-write callbacks below.
                        writeSseFallback(context, envelope, security, toolName, invokeFailure);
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
                        if (ar.failed() || ar.result() == null) {
                            writeSseFallback(
                                    context,
                                    envelope,
                                    security,
                                    toolName,
                                    ar.failed() ? ar.cause() : new NullPointerException("tool result"));
                            return;
                        }
                        // Every complete result is normalized exactly once — bounded by
                        // mcp.output.maxBytes as bytes are produced, exactly like the terminal write below —
                        // validated against the advertised output schema, encoded into the bounded terminal
                        // envelope, reported through the completion view's toolOutput only once that
                        // envelope exists, and only then handed to the single terminal writer. The raw
                        // application value is converted to its bounded, JSON-compatible canonical shape here —
                        // once — and that exact same value is reused below for schema validation and the
                        // wire embed; nothing downstream re-serializes the original application object.
                        // writeToolResult (not this block) arms the output, strictly after its own
                        // encodeCapped call succeeds — see its Javadoc — so a listener can never
                        // see a value the wire cap or the schema check would still reject.
                        McpToolResult<?> toolResult = ar.result();
                        Object normalizedOutput;
                        try {
                            normalizedOutput = normalizeStructuredContent(invoker, toolResult.structuredContent());
                        } catch (RuntimeException | StackOverflowError serializationFailure) {
                            // This boundary owns only the sole raw-value serialization and bounded-byte
                            // reparse. Byte/token exhaustion, cyclic or non-finite output, and recursion are
                            // therefore serialization failures, never generic handler failures.
                            writeSseFallback(
                                    context,
                                    envelope,
                                    security,
                                    toolName,
                                    serializationFailure,
                                    McpErrorType.SERIALIZATION);
                            return;
                        }
                        try {
                            if (!outputSchemaValid(toolName, normalizedOutput)) {
                                // The schema-invalid value never reaches writeToolResult/encodeCapped: it is
                                // rejected here, before any wire byte is produced and before the
                                // output is armed, so an invalid structured result never reaches the wire or a
                                // listener's view.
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
                            // Schema infrastructure, observation, and other callbacks after normalization are
                            // not serialization failures. Keep their existing internal classification.
                            writeSseFallback(context, envelope, security, toolName, downstreamFailure);
                        }
                    });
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

    /** Returns the already-schema-validated request progress token, when one was supplied. */
    @Nullable
    static JsonNode progressTokenOf(JsonObject envelope) {
        Object meta = McpProtocolCodec.paramsOf(envelope).get("_meta");
        return meta instanceof Map<?, ?> metaMap
                ? boundedProgressToken(scalarNode(metaMap.get("progressToken")))
                : null;
    }

    /**
     * Returns the progress token of an envelope held as a Jackson tree, under the same rules as {@link
     * #progressTokenOf(JsonObject)}.
     */
    @Nullable
    static JsonNode progressTokenOf(JsonNode envelope) {
        return boundedProgressToken(envelope.path("params").path("_meta").path("progressToken"));
    }

    /** Returns {@code token} when it is a string or integer whose JSON form fits the progress-token byte bound. */
    @Nullable
    private static JsonNode boundedProgressToken(@Nullable JsonNode token) {
        if (token != null
                && (token.isTextual() || token.isIntegralNumber())
                && token.toString().getBytes(StandardCharsets.UTF_8).length <= MAX_PROGRESS_TOKEN_BYTES) {
            return token.deepCopy();
        }
        return null;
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
     * Runs the output stage's single, bounded normalization pass: converts an application handler's
     * structured result value to the one bounded, JSON-compatible canonical shape ({@code Map}/
     * {@code List}/scalar) reused for output-schema validation, the completion view's {@code toolOutput},
     * and the wire embed — the output cap bounds both the terminal message and the structured-value
     * normalization.
     *
     * <p>Called exactly once per completed invocation, from {@link #invokeAndRespond}'s {@code
     * result.onComplete} handler, before validation, observation, or encoding ever run. Nothing else in
     * this class converts a handler's raw structured value a second time: {@link #writeToolResult} and
     * {@link #toolCallResponse} accept and reuse the already-normalized value.
     *
     * <p><strong>Bounded as bytes are produced, in one pass over {@code value}.</strong> The output
     * cap has two halves to enforce independently: the normalization of an
     * application structured value, and the complete terminal message. Both now run through the same
     * mechanism: {@code value} is serialized exactly once into a {@link CappedOutputStream} via {@link
     * #encodeCapped}, which aborts with {@link OutputCapExceededException} the moment the running byte
     * count would exceed {@code mcp.output.maxBytes} — before a full byte array, let alone a full tree,
     * is ever materialized. The resulting bounded byte array — never {@code value} itself again — is
     * then parsed back into the canonical {@code Map}/{@code List}/scalar shape through {@link
     * #normalizationDecoder}, never {@link #OUTPUT_ENCODER}: a plain {@code readValue} loses precision
     * relative to {@link #encodeCapped}'s own {@code WRITE_BIGDECIMAL_AS_PLAIN} encode (see {@link #normalizationDecoder}'s own javadoc for the two ways that showed up on the wire).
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
    private Object normalizeStructuredContent(McpToolInvoker invoker, @Nullable Object value) {
        McpStructuredOutputWriter writer = invoker.structuredOutputWriter().orElse(NEUTRAL_OUTPUT_WRITER);
        return normalizeStructuredContent(value, writer);
    }

    /** Serializes once through {@code writer}, then reparses only the bounded bytes it produced. */
    private Object normalizeStructuredContent(@Nullable Object value, McpStructuredOutputWriter writer) {
        if (value == null) {
            return null;
        }
        byte[] bounded = encodeCapped(value, writer);
        try {
            return normalizationDecoder.readValue(bounded, Object.class);
        } catch (IOException parseFailure) {
            // Parsing bytes encodeCapped just produced from a well-formed write cannot fail on I/O or
            // malformed content; a failure here is a programming error, not a wire condition — mirrors
            // encodeCapped's own IOException-to-UncheckedIOException conversion.
            throw new UncheckedIOException(parseFailure);
        }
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
     * @param normalizedValue the value {@link #normalizeStructuredContent} already produced, or {@code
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
        byte[] fallback = boundedSseErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.failed(
                startedAt(context),
                Instant.now(),
                McpMethod.TOOLS_CALL,
                toolName,
                McpErrorType.OUTPUT_VALIDATION,
                500,
                INTERNAL_ERROR,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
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
     * exactly like discovery and {@code tools/list}, and always through {@link #writeSse} — SSE was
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
     * {@link #encodeCapped} has successfully produced the bounded terminal envelope, and the terminal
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
            payload = encodeSseCapped(toolCallResponse(envelope, result, normalizedStructuredContent));
        } catch (OutputCapExceededException overCap) {
            writeSseFallback(context, envelope, security, toolName, overCap, McpErrorType.SERIALIZATION);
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
            return McpRequestTerminalEvent.success(
                    startedAt(context),
                    Instant.now(),
                    McpMethod.TOOLS_CALL,
                    toolName,
                    200,
                    protocolVersionOf(context),
                    authorizationOf(context),
                    security,
                    correlationOf(context),
                    originOf(context));
        }
        if (errorType == McpErrorType.INTERCEPTOR) {
            return McpRequestTerminalEvent.rejected(
                    startedAt(context),
                    Instant.now(),
                    McpMethod.TOOLS_CALL,
                    toolName,
                    errorType,
                    200,
                    null,
                    protocolVersionOf(context),
                    authorizationOf(context),
                    security,
                    correlationOf(context),
                    originOf(context));
        }
        return McpRequestTerminalEvent.toolError(
                startedAt(context),
                Instant.now(),
                McpMethod.TOOLS_CALL,
                toolName,
                errorType,
                200,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
    }

    /**
     * Builds the canonical {@code CallToolResult} response node: the mandatory completed-result
     * discriminator, the text content items, the optional structured content, the {@code isError}
     * flag, and the mandatory server-identity {@code _meta}.
     *
     * <p>Embeds {@code normalizedStructuredContent} — the single-pass normalized value — rather
     * than {@code result.structuredContent()}: converting the already-normalized bounded
     * {@code Map}/{@code List}/scalar tree to a {@link JsonNode} is a structural copy, never a second
     * serialization pass over the original application object.
     *
     * <p>{@code structuredContent} is attached via
     * {@link ObjectNode#putPOJO}, not {@link ObjectMapper#valueToTree}: {@code valueToTree} (and {@code
     * convertValue(..., JsonNode.class)}, which shares the same code path) materializes a real {@code
     * BigDecimal}-typed value through Jackson's {@code TokenBuffer}-backed tree construction, which —
     * independently of {@code WRITE_BIGDECIMAL_AS_PLAIN} and independently of {@link #normalizationDecoder}'s own fix — silently strips trailing zeros in the process ({@code
     * BigDecimal("0.1000")} becomes a {@code DecimalNode} whose own value is {@code
     * BigDecimal("0.1")}). {@code putPOJO} instead wraps {@code normalizedStructuredContent} in a
     * {@code POJONode} that defers to this exact object's ordinary bean/collection serializer when the
     * whole envelope is later written by {@link #encodeCapped} — the same code path that already
     * writes a directly-serialized {@code BigDecimal} losslessly (as plain text, {@code
     * WRITE_BIGDECIMAL_AS_PLAIN}) — so no intermediate tree-node materialization ever touches the
     * value's numeric precision.
     *
     * <p>Upstream MCP's {@code CallToolResult} SHOULD carry
     * text content even when structured content is present, for backwards compatibility with clients
     * that only read {@code content}. When the handler contributed no text of its own ({@code
     * result.textContent()} is empty) and structured content exists, this method appends exactly one
     * synthesized text item: the canonical JSON rendering of {@code normalizedStructuredContent},
     * produced through the very same {@link #OUTPUT_ENCODER} instance and configuration {@code
     * putPOJO}'s deferred serialization below uses for the {@code structuredContent} member. Reusing
     * the identical encoder against the identical already-normalized value — never {@code
     * result.structuredContent()}, the raw application object — is what keeps the duplicated text
     * byte-for-byte reproducible from the embedded structured value; it is not a second, independent
     * serialization decision that could drift from it. A handler-supplied explicit text alongside
     * structured content is left exactly as authored: no canonical text is ever appended when {@code
     * result.textContent()} is non-empty. The appended item is ordinary content of the {@code content}
     * array built here, so it is bounded by {@link #encodeCapped}'s cap accounting exactly like every
     * other byte of this response — no separate accounting exists for it.
     */
    private ObjectNode toolCallResponse(
            JsonObject envelope, McpToolResult<?> result, @Nullable Object normalizedStructuredContent) {
        ArrayNode content = OUTPUT_ENCODER.createArrayNode();
        for (McpContent item : result.content()) {
            content.add(contentNode(item));
        }
        if (result.textContent().isEmpty() && normalizedStructuredContent != null) {
            ObjectNode item = OUTPUT_ENCODER.createObjectNode();
            item.put("type", "text");
            item.put("text", canonicalStructuredText(normalizedStructuredContent));
            content.add(item);
        }
        ObjectNode serverInfo = OUTPUT_ENCODER.createObjectNode();
        serverInfo.put("name", config.serverName());
        serverInfo.put("version", config.serverVersion());
        ObjectNode meta = OUTPUT_ENCODER.createObjectNode();
        meta.set(SERVER_INFO_META_KEY, serverInfo);
        ObjectNode toolResult = OUTPUT_ENCODER.createObjectNode();
        toolResult.put("resultType", COMPLETE_RESULT_TYPE);
        toolResult.set("content", content);
        toolResult.put("isError", result.isError());
        if (normalizedStructuredContent != null) {
            toolResult.putPOJO("structuredContent", normalizedStructuredContent);
        }
        toolResult.set("_meta", meta);
        ObjectNode response = OUTPUT_ENCODER.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("result", toolResult);
        JsonNode id = idOf(envelope);
        response.set("id", id != null ? id : NullNode.getInstance());
        return response;
    }

    private static ObjectNode contentNode(McpContent content) {
        ObjectNode node = OUTPUT_ENCODER.createObjectNode();
        switch (content) {
            case McpContent.Text text -> {
                node.put("type", "text");
                node.put("text", text.text());
            }
            case McpContent.Image image -> {
                node.put("type", "image");
                node.put("data", image.data());
                node.put("mimeType", image.mimeType());
            }
            case McpContent.Audio audio -> {
                node.put("type", "audio");
                node.put("data", audio.data());
                node.put("mimeType", audio.mimeType());
            }
            case McpContent.ResourceLink link -> {
                node.put("type", "resource_link");
                node.put("uri", link.uri());
                node.put("name", link.name());
                if (link.title() != null) node.put("title", link.title());
                if (link.description() != null) node.put("description", link.description());
                if (link.mimeType() != null) node.put("mimeType", link.mimeType());
            }
            case McpContent.EmbeddedResource embedded -> {
                node.put("type", "resource");
                ObjectNode resource = OUTPUT_ENCODER.createObjectNode();
                McpContent.Resource value = embedded.resource();
                resource.put("uri", value.uri());
                if (value.mimeType() != null) resource.put("mimeType", value.mimeType());
                switch (value) {
                    case McpContent.TextResource text -> resource.put("text", text.text());
                    case McpContent.BlobResource blob -> resource.put("blob", blob.blob());
                }
                node.set("resource", resource);
            }
        }
        return node;
    }

    /**
     * Renders {@code normalizedStructuredContent} as canonical JSON text for {@link
     * #toolCallResponse}'s duplicated text item, through the exact same {@link #OUTPUT_ENCODER}
     * instance {@code putPOJO}'s deferred {@code structuredContent} serialization uses — so the two
     * representations of the same already-normalized value can never diverge in spelling.
     *
     * @param normalizedStructuredContent the single-pass normalized value; never {@code null}
     * @return the canonical JSON serialization of {@code normalizedStructuredContent}
     */
    private static String canonicalStructuredText(Object normalizedStructuredContent) {
        try {
            return OUTPUT_ENCODER.writeValueAsString(normalizedStructuredContent);
        } catch (IOException encodeFailure) {
            // Re-serializing an already-normalized Map/List/scalar value this exact encoder just wrote
            // once as structuredContent cannot fail on I/O or type coercion; a failure here is a
            // programming error, not a wire condition — mirrors normalizeStructuredContent's own
            // IOException-to-UncheckedIOException conversion.
            throw new UncheckedIOException(encodeFailure);
        }
    }

    /**
     * Settles an invocation-path failure — a synchronous {@code prepare}/{@code invoke} throw, a
     * failed invocation future, or a null direct result — through the bounded pre-encoded
     * internal-error fallback, framed as SSE: SSE was already selected before invocation began, and
     * the response never falls back to JSON after that point.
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
        byte[] fallback = boundedSseErrorResponse(idOf(envelope), mapping.protocolCode(), mapping.message());
        McpRequestTerminalEvent terminal = mapping.rejected()
                ? McpRequestTerminalEvent.rejected(
                        startedAt(context),
                        Instant.now(),
                        McpMethod.TOOLS_CALL,
                        toolName,
                        mapping.errorType(),
                        mapping.httpStatus(),
                        mapping.protocolCode(),
                        protocolVersionOf(context),
                        authorizationOf(context),
                        security,
                        correlationOf(context),
                        originOf(context))
                : McpRequestTerminalEvent.failed(
                        startedAt(context),
                        Instant.now(),
                        McpMethod.TOOLS_CALL,
                        toolName,
                        mapping.errorType(),
                        mapping.httpStatus(),
                        mapping.protocolCode(),
                        protocolVersionOf(context),
                        authorizationOf(context),
                        security,
                        correlationOf(context),
                        originOf(context));
        int writeStatus = responseCommitted ? context.response().getStatusCode() : mapping.httpStatus();
        writeSse(context, writeStatus, fallback, terminal);
    }

    private static HandlerFailureMapping classifyHandlerFailure(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        for (int hop = 0; current != null && hop <= MAX_HANDLER_FAILURE_CAUSE_HOPS; hop++) {
            if (!visited.add(current)) {
                break;
            }
            if (current instanceof dev.vertique.core.exception.TooManyRequestsException rateLimited) {
                return new HandlerFailureMapping(
                        McpErrorType.RATE_LIMIT,
                        429,
                        RATE_LIMITED,
                        RATE_LIMIT_EXCEEDED_MESSAGE,
                        rateLimited.retryAfter(),
                        true,
                        true);
            }
            if (current instanceof RateLimitUnavailableException) {
                return new HandlerFailureMapping(
                        McpErrorType.RATE_LIMIT,
                        503,
                        RATE_LIMITED,
                        RATE_LIMIT_UNAVAILABLE_MESSAGE,
                        Optional.empty(),
                        true,
                        true);
            }
            if (current instanceof ResilienceTimeoutException) {
                return new HandlerFailureMapping(
                        McpErrorType.TIMEOUT,
                        504,
                        INTERNAL_ERROR,
                        RESILIENCE_TIMEOUT_MESSAGE,
                        Optional.empty(),
                        true,
                        false);
            }
            if (current instanceof ResilienceUnavailableException) {
                return new HandlerFailureMapping(
                        McpErrorType.INTERNAL,
                        503,
                        INTERNAL_ERROR,
                        RESILIENCE_UNAVAILABLE_MESSAGE,
                        Optional.empty(),
                        true,
                        false);
            }
            current = current.getCause();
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

    /**
     * Writes one complete JSON-RPC message SSE-framed as a single {@code event: message} / {@code
     * data:} block, through the same {@link #write} settlement path every other response uses — so the
     * two-phase logical-settlement-before-byte-write ordering, the coordinator's first-observed-wins
     * guard, and the completion accounting are identical to the JSON write paths. Framing and writing
     * happen in the same call, so no byte of this SSE message reaches the wire before it is complete.
     *
     * @return {@code true} when this call won the coordinator's first-observed-wins settlement race
     *     and the write proceeded, {@code false} when a prior settlement already claimed it and this
     *     write was suppressed ({@link #writeToolResult} uses this to decide
     *     whether its result is reported)
     */
    private static boolean writeSse(
            RoutingContext context, int status, byte[] jsonPayload, McpRequestTerminalEvent terminal) {
        return write(context, status, sseFrame(jsonPayload), terminal, context.get(TERMINAL_FALLBACK_BODY_KEY));
    }

    /** Frames one complete JSON-RPC message as a single {@code event: message} / {@code data:} SSE block. */
    static byte[] sseFrame(byte[] jsonPayload) {
        byte[] framed = new byte[SSE_FRAME_OVERHEAD + jsonPayload.length];
        System.arraycopy(SSE_PREFIX, 0, framed, 0, SSE_PREFIX.length);
        System.arraycopy(jsonPayload, 0, framed, SSE_PREFIX.length, jsonPayload.length);
        System.arraycopy(SSE_SUFFIX, 0, framed, SSE_PREFIX.length + jsonPayload.length, SSE_SUFFIX.length);
        return framed;
    }

    private static McpRequestTerminalEvent terminalForResponseBudget(McpRequestTerminalEvent terminal) {
        Instant terminalAt = Instant.now();
        if (terminalAt.isBefore(terminal.startedAt())) {
            terminalAt = terminal.startedAt();
        }
        return McpRequestTerminalEvent.failed(
                terminal.startedAt(),
                terminalAt,
                terminal.method(),
                terminal.toolName(),
                McpErrorType.SERIALIZATION,
                500,
                INTERNAL_ERROR,
                terminal.protocolVersion(),
                terminal.authorization(),
                terminal.security(),
                terminal.correlation(),
                terminal.origin());
    }

    /**
     * A cancellation signal that is never cancelled, used only as the defensive fallback for a null
     * completion coordinator ({@link #invokeAndRespond} above) — the same null-guard every other
     * coordinator use in this class already applies. Every ordinarily admitted request instead
     * receives {@link McpCompletionCoordinator#cancellation()}, which fires on disconnect,
     * reset, or a failed write. {@link #cancelled()} returns a future backed by a {@link Promise} that
     * is deliberately never completed, matching the interface's "never completed otherwise" contract.
     */
    private static final class NoOpCancellationSignal implements McpCancellationSignal {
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
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.rejected(
                startedAt(context),
                Instant.now(),
                method,
                toolNameFor(context, method),
                errorType,
                status,
                null,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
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
            byte[] deadlineBody =
                    committed ? null : boundedErrorResponse(null, INTERNAL_ERROR, REQUEST_DEADLINE_MESSAGE);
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
                .end(Buffer.buffer(boundedErrorResponse(null, INTERNAL_ERROR, REQUEST_DEADLINE_MESSAGE)));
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
     * legitimately already established at the point of settlement — {@link #classifiedMethodOf} and
     * {@link #resolvedToolNameOf} — never an invented value and never the caller-supplied raw tool-name
     * string. A settlement that lands before {@link #dispatch} ever classified the method, or before
     * {@link #writeToolsCall} ever resolved a tool, still reports {@link McpMethod#OTHER}/{@link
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
        return McpRequestTerminalEvent.cancelled(
                startedAt,
                Instant.now(),
                classifiedMethodOf(context),
                resolvedToolNameOf(context),
                errorType,
                httpStatus,
                protocolErrorCode,
                protocolVersionOf(context),
                authorizationOf(context),
                establishedSecurity(),
                correlationOf(context),
                originOf(context));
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
        JsonNode id = decoded.isError() ? scalarNode(decoded.id()) : null;
        int code = decoded.isError() ? decoded.error().code() : INTERNAL_ERROR;
        String message = decoded.isError() ? decoded.error().message() : INTERNAL_ERROR_MESSAGE;
        int status = httpStatusFor(code);
        McpErrorType errorType = code == INTERNAL_ERROR ? McpErrorType.INTERNAL : McpErrorType.PROTOCOL;
        byte[] errorBytes;
        try {
            errorBytes = encodeCapped(errorNode(id, code, message));
        } catch (OutputCapExceededException overCap) {
            // The classified error echoes the request id, whose only unbounded element can push the
            // response past mcp.output.maxBytes (a string id is bounded by the request reader's fixed
            // maxStringLength, 20,000,000 chars, far above the minimum cap). Degrade to a bounded
            // id-less internal error so the hard cap holds — the emitted status, terminal, and body
            // stay consistent as a 500 internal error. boundedErrorResponse(null, ...) is trusted to
            // fit, exactly like every other degrade path in this class.
            errorBytes = boundedErrorResponse(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            code = INTERNAL_ERROR;
            status = httpStatusFor(INTERNAL_ERROR);
            errorType = McpErrorType.INTERNAL;
        }
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        McpRequestTerminalEvent terminal = McpRequestTerminalEvent.rejected(
                startedAt(context),
                Instant.now(),
                McpMethod.OTHER,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                errorType,
                status,
                code,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
        write(context, status, errorBytes, terminal);
    }

    /**
     * The shared JSON-RPC-code-to-HTTP-status mapping. {@code INVALID_PARAMS} ({@code -32602}) maps to
     * {@code 400} here — once, in this one shared factory — so a denied tool, an unknown tool, and an
     * invalid cursor all resolve the same status alongside the same response body;
     * splitting the mapping per call site would reinstate an existence oracle.
     */
    private static int httpStatusFor(int protocolCode) {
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

    private static Instant startedAt(RoutingContext context) {
        Instant startedAt = context.get(STARTED_AT_KEY);
        return startedAt == null ? Instant.now() : startedAt;
    }

    /** The origin the mount captured for this request, or {@link RequestOrigin#unknown()} if none was stored. */
    private static RequestOrigin originOf(RoutingContext context) {
        RequestOrigin origin = context.get(RequestOrigin.class.getName());
        return origin != null ? origin : RequestOrigin.unknown();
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
                McpRequestTerminalEvent.rejected(
                        startedAt(context),
                        Instant.now(),
                        method,
                        toolNameFor(context, method),
                        errorType,
                        status,
                        null,
                        protocolVersionOf(context),
                        authorizationOf(context),
                        security,
                        correlationOf(context),
                        originOf(context)));
    }

    /**
     * Returns the tool name a terminal for {@code method} reports: the resolved tool when this request
     * is a {@code tools/call} whose tool was found in the registry, and {@code UNKNOWN} otherwise,
     * including a failure before the tool was known. A non-tool method always reports {@code UNKNOWN},
     * which the terminal event requires.
     *
     * @param context the request context
     * @param method the method the terminal reports
     * @return the resolved tool name or {@link McpRequestTerminalEvent#UNKNOWN_TOOL_NAME}
     */
    private static String toolNameFor(RoutingContext context, McpMethod method) {
        return method == McpMethod.TOOLS_CALL ? resolvedToolNameOf(context) : McpRequestTerminalEvent.UNKNOWN_TOOL_NAME;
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

    /**
     * Builds the {@code {jsonrpc, id, error:{code, message}}} JSON-RPC error node every bounded error
     * writer in this class shares, mirroring {@link McpProtocolCodec}'s own private {@code encodeError}
     * field order exactly ({@code jsonrpc}, {@code id}, {@code error} — {@code code}, {@code message})
     * so a caller that switches from that codec method to this one produces byte-identical output
     * for the same facts.
     *
     * @param id the request id to echo, or {@code null} to build the id-less shape
     * @param code the final-spec or implementation-defined JSON-RPC error code
     * @param message the standard, non-leaking JSON-RPC error message
     * @return the unencoded response node
     */
    private static ObjectNode errorNode(@Nullable JsonNode id, int code, String message) {
        return errorNode(id, code, message, null);
    }

    private static ObjectNode errorNode(@Nullable JsonNode id, int code, String message, @Nullable JsonNode data) {
        ObjectNode response = OUTPUT_ENCODER.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id != null ? id : NullNode.getInstance());
        ObjectNode error = OUTPUT_ENCODER.createObjectNode();
        error.put("code", code);
        error.put("message", message);
        if (data != null) {
            error.set("data", data);
        }
        response.set("error", error);
        return response;
    }

    /**
     * Serializes the bounded {@code id}/{@code code}/{@code message} JSON-RPC error shape exactly once,
     * through the same {@link CappedOutputStream} {@link #encodeCapped} already uses for every success
     * payload, degrading to the always-fitting id-less {@link #INTERNAL_ERROR}/{@link
     * #INTERNAL_ERROR_MESSAGE} shape — itself encoded the same bounded way, never assumed to fit without
     * going through the cap — only when the with-id shape would exceed {@code mcp.output.maxBytes}.
     *
     * <p>Every error-writing path in this class builds and encodes its own error node this way: an
     * unrestricted {@code writeValueAsBytes} would compare the <em>completed</em> array's length against
     * the cap only after fully allocating it, so a large client-controlled id (the only unbounded
     * element in any of these shapes) would force the full allocation before the cap could ever apply.
     * The codec has no serializer, so every terminal writer below builds and encodes its own error node.
     *
     * @param id the request id to echo, or {@code null} to build the id-less shape directly
     * @param code the final-spec or implementation-defined JSON-RPC error code
     * @param message the standard, non-leaking JSON-RPC error message
     * @return the complete, bounded response bytes
     */
    private byte[] boundedErrorResponse(@Nullable JsonNode id, int code, String message) {
        return boundedErrorResponse(id, code, message, config.outputMaxBytes());
    }

    /** Serializes an error payload with space reserved for the complete SSE frame. */
    private byte[] boundedSseErrorResponse(@Nullable JsonNode id, int code, String message) {
        return boundedErrorResponse(id, code, message, ssePayloadMaxBytes());
    }

    private byte[] boundedErrorResponse(@Nullable JsonNode id, int code, String message, int maxBytes) {
        try {
            return encodeCapped(errorNode(id, code, message), maxBytes);
        } catch (OutputCapExceededException overCap) {
            // The id-less shape is trusted to fit without a further length check, exactly as every
            // degrade path in this class already trusted its own id-less fallback: every message this
            // method pairs with it is a short, fixed constant, and the validator-enforced 1,024-byte
            // floor on mcp.output.maxBytes (McpServerConfigValidator) makes a second cap trip here
            // unreachable in practice. Still routed through encodeCapped rather than assumed unencoded,
            // so a pathological misconfiguration fails loudly instead of silently.
            return encodeCapped(errorNode(null, INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE), maxBytes);
        }
    }

    /** Returns the maximum JSON payload that can fit inside one configured SSE response frame. */
    private int ssePayloadMaxBytes() {
        return config.outputMaxBytes() - SSE_FRAME_OVERHEAD;
    }

    /**
     * Encodes a value to canonical UTF-8 bytes, bounding the output at {@code mcp.output.maxBytes} as
     * bytes are produced rather than after the full byte array is materialized. Accepts any
     * Jackson-serializable value — a {@link JsonNode} response envelope (every terminal writer) or a
     * handler's raw structured-content object ({@link #normalizeStructuredContent}) — so the same
     * single mechanism bounds both halves of the output cap: normalization of an application
     * structured value, and the complete terminal message.
     *
     * @param value the value to encode
     * @return the canonical UTF-8 bytes, at most {@code mcp.output.maxBytes} long
     * @throws OutputCapExceededException when serialization would exceed the configured cap
     */
    private byte[] encodeCapped(Object value) {
        return encodeCapped(value, config.outputMaxBytes());
    }

    /** Encodes a terminal SSE payload while reserving bytes for its framing. */
    private byte[] encodeSseCapped(Object value) {
        return encodeCapped(value, ssePayloadMaxBytes());
    }

    private byte[] encodeCapped(Object value, int maxBytes) {
        return encodeCapped(value, NEUTRAL_OUTPUT_WRITER, maxBytes);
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
