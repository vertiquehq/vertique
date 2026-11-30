// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.core.correlation.TraceReference;
import dev.vertique.json.ProtocolJsonProfiles;
import dev.vertique.rest.core.config.HttpConfig;
import io.vertx.core.MultiMap;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.Nullable;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

/**
 * Strict, bounded final-2026 JSON-RPC codec for the MCP wire layer.
 *
 * <p>The codec strictly decodes, validates and classifies an incoming JSON-RPC request envelope; it
 * serializes nothing. The dispatcher writes every response, errors included, through its size-capped
 * encoder, and no error carries internal exception text. Protocol failures use
 * the final-spec JSON-RPC codes — {@code -32700} (malformed JSON or a strict-reader rejection such
 * as a duplicate key or trailing token), {@code -32600} (invalid envelope/request), {@code -32601}
 * (unknown method, classified against the bounded supported-method set), and {@code -32603}
 * (internal error). Official per-method {@code params} violations are {@code -32602} (invalid
 * params). Error messages are the standard JSON-RPC strings. The only {@code data} members are the
 * bounded {@link NegotiationReason} every negotiation rejection carries and, for an
 * unsupported-version rejection ({@code -32022}), the supported and requested versions; no other
 * error this codec produces has {@code data}.
 *
 * <p>Envelope validation trusts only the framework-owned {@link McpRequestReader}, which reads the body with
 * the strict rule set and MCP's own limits into a {@link JsonObject} whose nested values are plain {@code
 * Map}, {@code List} and scalar values; the supported
 * request methods are the bounded set {@code server/discover}, {@code tools/list}, and
 * {@code tools/call}. Tool-level authorization ({@code -32602}) belongs to a later HTTP slice and is
 * deliberately absent here. Official per-method {@code params} validation is {@link
 * #validateOfficialParams}; it runs immediately after a successful {@link #decodeEnvelope}. Protocol
 * negotiation — required header/body agreement, supported-version policy, and rejected {@code
 * tools/call} MRTR fields — is {@link #validateNegotiation}; it runs only after official params
 * validation. Neither step depends on interceptors, tool lookup, or authorization.
 */
@Slf4j
final class McpProtocolCodec {

    /** The bounded set of final-2026 request methods this server envelope-validates. */
    private static final Set<String> SUPPORTED_METHODS = Set.of("server/discover", "tools/list", "tools/call");

    static final int PARSE_ERROR = -32700;
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INVALID_PARAMS = -32602;
    static final int INTERNAL_ERROR = -32603;

    /**
     * The implementation-defined JSON-RPC server-error-range code (header/body mismatch is HTTP 400
     * with -32020) this class's {@link #validateNegotiation} settles as. It is
     * reserved for HTTP header/body disagreement and Phase-1 negotiation policy, never official
     * per-method schema violations.
     */
    static final int NEGOTIATION_MISMATCH = -32020;

    /**
     * The code of the schema's {@code UnsupportedProtocolVersionError}, which this class's {@link
     * #validateNegotiation} settles an unsupported protocol version as instead of {@link
     * #NEGOTIATION_MISMATCH}. The response is HTTP 400 and carries the required {@code supported}
     * and {@code requested} members in {@code error.data}.
     */
    static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;

    static final String MSG_PARSE_ERROR = "Parse error";
    static final String MSG_INVALID_REQUEST = "Invalid Request";
    private static final String MSG_METHOD_NOT_FOUND = "Method not found";
    private static final String MSG_INVALID_PARAMS = "Invalid params";

    /**
     * The standard, non-leaking message paired with {@link #NEGOTIATION_MISMATCH}: never echoes the
     * offending header name, header value, or body field, matching {@link
     * McpPolicyEnforcer#UNKNOWN_OR_UNAUTHORIZED_MESSAGE}'s established non-leaking convention for a
     * different stage.
     */
    private static final String MSG_NEGOTIATION_MISMATCH = "Header/body mismatch";

    private static final String MSG_UNSUPPORTED_PROTOCOL_VERSION = "Unsupported protocol version";

    /** The {@code error.data} member carrying a {@link NegotiationReason} constant. */
    private static final String DATA_REASON = "reason";

    // --- Protocol negotiation ---

    private static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";
    private static final String HEADER_METHOD = "Mcp-Method";
    private static final String HEADER_NAME = "Mcp-Name";

    private static final String META_FIELD = "_meta";
    private static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";

    /**
     * The plain, un-prefixed {@code _meta} keys {@link #extractBodyTraceContext}
     * reads (MCP 2026-07-28, {@code _meta} / OpenTelemetry trace context) — deliberately distinct from the
     * {@code io.modelcontextprotocol/}-prefixed negotiation keys above: W3C trace propagation is a
     * Vertique-owned extension of the same {@code _meta} object, not an official MCP protocol field.
     * {@code baggage} is reserved upstream too but has no consumer here and is never read.
     */
    private static final String META_TRACEPARENT = "traceparent";

    private static final String META_TRACESTATE = "tracestate";

    /**
     * The bounded W3C {@code traceparent} wire format {@link #extractBodyTraceContext} accepts:
     * {@code 00-<32 lowercase hex trace id>-<16 lowercase hex span id>-<2 hex flags>}. Any other
     * shape — including an unsupported version field — is malformed syntax and yields no trace
     * context.
     */
    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");

    /**
     * The {@link TraceReference#source()} label stamped on every reference {@link
     * #extractBodyTraceContext} produces — the framework's single trace-reference type.
     */
    private static final String TRACE_REFERENCE_SOURCE = "mcp._meta";

    /**
     * The two {@code tools/call} {@code CallToolRequestParams} fields the official schema permits for
     * multi-round-trip tool execution (MRTR), which this server deliberately does not implement: it
     * rejects {@code inputResponses}/{@code requestState} rather than pretending to support MRTR.
     * Present only on {@code CallToolRequestParams} (and {@code
     * ReadResourceRequestParams}, which this server never exposes) in the vendored schema — never on
     * {@code RequestParams} ({@code server/discover}) or {@code PaginatedRequestParams} ({@code
     * tools/list}) — so this check applies only to {@code tools/call}.
     */
    private static final Set<String> RESERVED_TOOLS_CALL_PARAM_FIELDS = Set.of("inputResponses", "requestState");

    /**
     * The maximum accepted length of a candidate {@code io.modelcontextprotocol/protocolVersion}
     * value, mirroring {@link dev.vertique.mcp.lifecycle.McpRequestTerminalEvent}'s own bound on the
     * same fact so a negotiated value can never reach that record's compact constructor already
     * knowing it would be rejected there.
     */
    private static final int MAX_PROTOCOL_VERSION_CHARS = 64;

    /**
     * The bounded set of {@code io.modelcontextprotocol/protocolVersion} values this server actually
     * supports — the single final-2026 version {@code server/discover} itself advertises ({@link
     * McpCursorCodec#PROTOCOL_VERSION}). {@link #validateNegotiation}
     * compares the header and body values against each other and against this set, so a
     * non-blank, ≤{@value #MAX_PROTOCOL_VERSION_CHARS}-char string that names an unsupported version is
     * rejected rather than negotiating successfully and
     * flowing verbatim into every terminal event and the {@code mcp.protocol.version} span
     * attribute.
     */
    private static final Set<String> SUPPORTED_PROTOCOL_VERSIONS = Set.of(McpCursorCodec.PROTOCOL_VERSION);

    private static final String JSONRPC_VERSION = "2.0";

    private final McpRequestReader requestReader;
    private final McpProtocolSchemaValidator schemaValidator;

    /**
     * Creates a codec with independent ingress byte and parser-token bounds. The request reader's fixed setup
     * is built here, once, from the strict rule set with MCP's limits.
     *
     * @param httpConfig the shared HTTP configuration whose {@link HttpConfig#maxBodySize()} bounds
     *     the request reader's maximum document length
     * @param ingressMaxTokens the configured parser-token budget for an ingress envelope
     */
    McpProtocolCodec(HttpConfig httpConfig, int ingressMaxTokens) {
        this.requestReader = new McpRequestReader(
                ProtocolJsonProfiles.request(McpRequestReader.limits(httpConfig.maxBodySize(), ingressMaxTokens)));
        this.schemaValidator = new McpProtocolSchemaValidator();
    }

    /**
     * Strictly decodes and validates one JSON-RPC request envelope.
     *
     * @param utf8 the raw UTF-8 request bytes
     * @return a validated envelope on success, or a bounded classified error carrying the original
     *     usable request id (or {@code null}), so a failing caller never needs to re-analyze {@code
     *     utf8} a second time just to recover the id to echo
     */
    Decoded decodeEnvelope(byte[] utf8) {
        Decoded read = requestReader.read(utf8);
        return read.isError() ? read : classify(read.envelope());
    }

    /**
     * Validates the complete pinned official {@code params} schema for an already envelope-validated
     * request.
     *
     * <p>This protocol-boundary check is deliberately independent of HTTP negotiation and runs before
     * headers, request interceptors, tool lookup, authorization, application input validation, SSE
     * selection, or invocation. A violation is JSON-RPC {@code -32602} with the bounded generic
     * {@code Invalid params} message.
     *
     * @param envelope a successfully decoded envelope, as {@link Decoded#envelope()} carries it
     * @return a successful result when {@code params} satisfies the pinned schema, otherwise the
     *     bounded {@code -32602} error
     */
    ParamsValidationResult validateOfficialParams(JsonObject envelope) {
        String method = envelope.getString("method");
        return schemaValidator.isValid(method, new JsonObject(paramsOf(envelope)))
                ? ParamsValidationResult.ok()
                : ParamsValidationResult.failed(invalidParamsError());
    }

    /**
     * Validates protocol negotiation for one already envelope-validated request:
     * the universally required {@code MCP-Protocol-Version} / {@code Mcp-Method}
     * headers and the method-applicable {@code Mcp-Name} header against their body-mirrored values,
     * supported protocol-version policy, and — for {@code tools/call} only — the rejected reserved
     * MRTR fields.
     *
     * <p><strong>Ordering is the caller's obligation, not this method's.</strong> This method reads
     * only {@code envelope} and {@code headers}; it has no dependency on interceptors, the tool
     * registry, or authorization. The caller invokes {@link #validateOfficialParams} first, then this
     * method, and both before application policy.
     *
     * <p><strong>Header comparison.</strong> {@code MCP-Protocol-Version} must equal {@code
     * params._meta["io.modelcontextprotocol/protocolVersion"]} — the vendored schema's own {@code
     * RequestMetaObject} description: "For the HTTP transport, this value MUST match the {@code
     * MCP-Protocol-Version} header; otherwise the server MUST return a 400 Bad Request." {@code
     * Mcp-Method} must equal {@code envelope.method}. {@code Mcp-Name} is required and must equal
     * {@code params.name} only for {@code tools/call}; {@code server/discover} and {@code tools/list}
     * carry no schema-level name-shaped identifier to mirror, so an absent or unsolicited {@code
     * Mcp-Name} is accepted for those methods. Official params validation has already established that
     * {@code tools/call.params.name} is a string before this method runs. Applicable header
     * <em>values</em> are compared case-sensitively; header <em>name</em> lookup is case-insensitive
     * ({@link MultiMap#get(String)}'s own contract). This method does not implement
     * the contract's "Base64 sentinel values are decoded before comparison" clause: no concrete
     * sentinel syntax is specified anywhere, and the three values
     * compared here (the fixed protocol-version literal, the fixed method-string enum, and a tool name
     * already bounded to {@code [A-Za-z0-9_.-]{1,128}} once resolved) never need one. The vendored schema's {@code x-mcp-header}/{@code Mcp-Param-*}
     * argument-mirroring mechanism (this server emits no {@code x-mcp-header}) is the more
     * plausible owner of that clause, and this server does not implement it either.
     *
     * <p><strong>{@code _meta} shape.</strong> {@code params._meta} must be an object; {@code
     * io.modelcontextprotocol/protocolVersion} must be a non-blank string of at most {@value
     * #MAX_PROTOCOL_VERSION_CHARS} characters containing no ISO control character (mirroring {@code
     * McpRequestTerminalEvent}'s own bound and control-character rejection on the same fact, so a
     * negotiated value can never reach that record's compact constructor already knowing it would be
     * rejected there — Netty's non-first-byte header validation admits HTAB (0x09) and 0x80-0x9F, both
     * of which {@link Character#isISOControl} still classifies as control characters, so this check
     * cannot be skipped in favor of trusting the header alone) and must be a member of {@link
     * #SUPPORTED_PROTOCOL_VERSIONS} — the single final-2026 version this server actually advertises;
     * {@code io.modelcontextprotocol/clientCapabilities} must be an object. Both are schema-required on
     * every supported method's {@code RequestMetaObject}. The bounds (length, control characters, and
     * supported-version set) are Phase-1 negotiation policy layered on the official schema.
     *
     * <p><strong>Reserved fields.</strong> A {@code tools/call} {@code params} containing {@code
     * inputResponses} or {@code requestState} — schema-permitted MRTR fields this server does not implement
     * — fails negotiation. The pinned schema itself permits both fields, so the
     * official-schema check above does not catch this either; it is this server's own policy, not a schema
     * violation.
     *
     * <p><strong>Rejection reason.</strong> Every rejection carries a {@link NegotiationReason} as
     * {@code error.data.reason}. The code is {@code -32020} and the message is {@value
     * #MSG_NEGOTIATION_MISMATCH} except for an unsupported version, which is code {@code -32022}
     * with the message {@value #MSG_UNSUPPORTED_PROTOCOL_VERSION}; it is reported only when the
     * {@code MCP-Protocol-Version} header is present, sent once and equal to the unsupported body
     * value, otherwise the header fault ({@code -32020}) is the rejection. The checks run in the
     * order above and the first failing check decides the reason. Each reason is a fixed constant:
     * it never echoes a header, field name, or value from the request. Through the HTTP dispatcher
     * an absent or non-object {@code _meta}, a missing or non-string {@code protocolVersion}, and a
     * missing or non-object {@code clientCapabilities} never reach this method, because {@link
     * #validateOfficialParams} rejects them as {@code -32602} first; those branches are defensive
     * and keep their reason for a caller that negotiates without that step.
     *
     * @param envelope a successfully decoded envelope, as {@link Decoded#envelope()} carries it
     * @param headers the request's HTTP headers
     * @return the negotiated protocol version when every check passes, or a bounded classified error
     *     when any check fails; never both
     */
    NegotiationResult validateNegotiation(JsonObject envelope, MultiMap headers) {
        String method = envelope.getString("method");
        Map<String, Object> params = paramsOf(envelope);
        if (!(params.get(META_FIELD) instanceof Map<?, ?> meta)) {
            return NegotiationResult.failed(negotiationError(NegotiationReason.META_SHAPE));
        }
        if (!(meta.get(META_PROTOCOL_VERSION) instanceof String protocolVersion)
                || protocolVersion.isBlank()
                || protocolVersion.length() > MAX_PROTOCOL_VERSION_CHARS
                || protocolVersion.chars().anyMatch(Character::isISOControl)) {
            return NegotiationResult.failed(negotiationError(NegotiationReason.META_SHAPE));
        }
        if (!SUPPORTED_PROTOCOL_VERSIONS.contains(protocolVersion)) {
            // An MCP-Protocol-Version header that is absent or disagrees with the body is a header fault
            // whatever version the body names; only a header and body that agree on an unsupported version
            // are reported as one. No other header is checked here: Mcp-Method and Mcp-Name are compared
            // only after the checks below.
            NegotiationReason versionHeaderRejection =
                    headerRejection(headers, HEADER_PROTOCOL_VERSION, protocolVersion);
            if (versionHeaderRejection != null) {
                return NegotiationResult.failed(negotiationError(versionHeaderRejection));
            }
            return NegotiationResult.failed(unsupportedProtocolVersionError(protocolVersion));
        }
        if (!(meta.get(META_CLIENT_CAPABILITIES) instanceof Map<?, ?>)) {
            return NegotiationResult.failed(negotiationError(NegotiationReason.META_SHAPE));
        }
        if ("tools/call".equals(method)) {
            for (String reserved : RESERVED_TOOLS_CALL_PARAM_FIELDS) {
                // A reserved member written as an explicit null is present too.
                if (params.containsKey(reserved)) {
                    return NegotiationResult.failed(negotiationError(NegotiationReason.RESERVED_FIELD));
                }
            }
        }
        NegotiationReason headerRejection = headerRejection(headers, HEADER_PROTOCOL_VERSION, protocolVersion);
        if (headerRejection == null) {
            headerRejection = headerRejection(headers, HEADER_METHOD, method);
        }
        if (headerRejection == null && "tools/call".equals(method)) {
            headerRejection = headerRejection(headers, HEADER_NAME, textOf(params.get("name")));
        }
        if (headerRejection != null) {
            return NegotiationResult.failed(negotiationError(headerRejection));
        }
        return NegotiationResult.ok(protocolVersion);
    }

    /**
     * Returns the validated request's client-capability object for server-side tool admission.
     *
     * @param envelope a successfully decoded envelope
     * @return the capability members, or an empty map when {@code _meta} or the capability object is absent or
     *     not an object
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> clientCapabilitiesOf(JsonObject envelope) {
        if (paramsOf(envelope).get(META_FIELD) instanceof Map<?, ?> meta
                && meta.get(META_CLIENT_CAPABILITIES) instanceof Map<?, ?> capabilities) {
            return (Map<String, Object>) capabilities;
        }
        return Map.of();
    }

    /**
     * Returns a successfully decoded envelope's {@code params} object, which envelope validation guarantees is
     * an object.
     *
     * @param envelope a successfully decoded envelope
     * @return the {@code params} members
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> paramsOf(JsonObject envelope) {
        return (Map<String, Object>) envelope.getMap().get("params");
    }

    /**
     * Returns the text a header is compared with: a string as written, and any other decoded scalar in its JSON
     * text form. A container compares as empty text, so it never equals a header value.
     */
    private static String textOf(@Nullable Object value) {
        return value instanceof Map<?, ?> || value instanceof List<?> ? "" : String.valueOf(value);
    }

    /**
     * Extracts this request's optional body trace reference from {@code params._meta.traceparent} /
     * {@code params._meta.tracestate}. MCP 2026-07-28 ({@code _meta} / OpenTelemetry trace
     * context) reserves these exact un-prefixed keys for W3C trace-context propagation — see {@link
     * #META_TRACEPARENT}'s own note on why they are never namespaced under {@link
     * #META_PROTOCOL_VERSION}'s {@code io.modelcontextprotocol/} prefix.
     *
     * <p>Returns {@code null} — and never fails the request — for every anomaly, each logged once as
     * a bounded, non-leaking DEBUG diagnostic (never the raw {@code traceparent}/{@code tracestate}
     * value): an absent or non-string {@code traceparent}; syntax that does not match {@link
     * #TRACEPARENT_PATTERN}'s bounded W3C wire format; an all-zero trace or span id (rejected here,
     * since {@link TraceReference} itself is a generic, protocol-agnostic type with no W3C hex-format
     * opinion of its own); or a {@code tracestate} rejected by {@link TraceReference}'s own compact
     * constructor bounds (blank, over its character cap, or carrying a non-printable-ASCII
     * character). A present but non-string {@code tracestate} is silently treated as absent rather
     * than as an anomaly, since {@code tracestate} alone is optional by the W3C spec. DEBUG, not WARN,
     * because every anomaly here is client-triggerable at will by an anonymous, unauthenticated caller
     * — WARN stays reserved for a framework or application contract violation.
     *
     * <p>Returns a core {@link TraceReference} — the framework's
     * single trace-reference type — stamped
     * with source label {@value #TRACE_REFERENCE_SOURCE}. The caller invokes this method at most once
     * per request, from {@link McpRequestDispatcher#dispatch}, and only when {@code
     * McpServerConfig#bodyTracePolicy()} is {@code McpBodyTracePolicy.LINK}: under the default {@code
     * IGNORE} policy this method is never called at all, so no parsing, validation, or diagnostic
     * logging ever runs for the body trace fields. Extraction never affects admission; it runs after
     * negotiation ({@link #validateOfficialParams}/{@link #validateNegotiation}) has already
     * succeeded, so a malformed or absent body trace reference can never itself reject a request.
     *
     * @param envelope a successfully decoded envelope, as {@link Decoded#envelope()} carries it
     * @return the normalized W3C trace reference, or {@code null} when none is present or valid
     */
    @Nullable
    TraceReference extractBodyTraceContext(JsonObject envelope) {
        if (!(envelope.getMap().get("params") instanceof Map<?, ?> params)) {
            return null;
        }
        if (!(params.get(META_FIELD) instanceof Map<?, ?> meta)) {
            return null;
        }
        if (!(meta.get(META_TRACEPARENT) instanceof String traceparent)) {
            return null;
        }
        Matcher matcher = TRACEPARENT_PATTERN.matcher(traceparent);
        if (!matcher.matches()) {
            log.debug("Ignoring malformed body _meta.traceparent syntax");
            return null;
        }
        String traceId = matcher.group(1);
        String spanId = matcher.group(2);
        if (isAllZero(traceId) || isAllZero(spanId)) {
            log.debug("Ignoring body _meta.traceparent with an all-zero trace or span id");
            return null;
        }
        boolean sampled = (Integer.parseInt(matcher.group(3), 16) & 0x1) == 1;
        String traceState = meta.get(META_TRACESTATE) instanceof String text ? text : null;
        try {
            return new TraceReference(traceId, spanId, TRACE_REFERENCE_SOURCE, sampled, traceState);
        } catch (IllegalArgumentException rejected) {
            // Never logs the rejection's own message or the offending value: only its occurrence
            // matters, matching McpCompletionCoordinator's established non-leaking log convention.
            log.debug("Ignoring invalid body _meta trace context");
            return null;
        }
    }

    /** Reports whether {@code hex} is composed entirely of the character {@code '0'}. */
    private static boolean isAllZero(String hex) {
        return hex.chars().allMatch(character -> character == '0');
    }

    /**
     * Classifies how {@code headers} fails to carry {@code headerName} exactly once with a value equal
     * (case-sensitively) to {@code expected}, or returns {@code null} when it does. The header name
     * lookup is case-insensitive per {@link MultiMap#get(String)}'s own contract. An absent header is
     * {@link NegotiationReason#MISSING_HEADER}; a differing value, or a header sent with more than one
     * value, is {@link NegotiationReason#HEADER_MISMATCH}. Duplicates are rejected even when every
     * occurrence is identical to {@code expected}: that prevents intermediary/backend header-desync,
     * where a proxy or gateway forwards a different one of the duplicated values than the one this
     * codec observed.
     */
    @Nullable
    private static NegotiationReason headerRejection(MultiMap headers, String headerName, String expected) {
        List<String> values = headers.getAll(headerName);
        if (values.isEmpty()) {
            return NegotiationReason.MISSING_HEADER;
        }
        return values.size() == 1 && values.get(0).equals(expected) ? null : NegotiationReason.HEADER_MISMATCH;
    }

    /**
     * Builds the {@code -32020} rejection for {@code reason} and records the one bounded DEBUG line
     * every rejection leaves. The line names only the constant reason — never a header, field name,
     * or value — and DEBUG, not WARN, because every rejection here is client-triggerable at will by an
     * anonymous caller.
     */
    private static CodecError negotiationError(NegotiationReason reason) {
        logRejection(reason);
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put(DATA_REASON, reason.name());
        return new CodecError(NEGOTIATION_MISMATCH, MSG_NEGOTIATION_MISMATCH, data);
    }

    private static void logRejection(NegotiationReason reason) {
        log.debug("Rejected MCP negotiation: reason={}", reason);
    }

    private static CodecError unsupportedProtocolVersionError(String requested) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.putArray("supported").add(McpCursorCodec.PROTOCOL_VERSION);
        data.put("requested", requested);
        data.put(DATA_REASON, NegotiationReason.UNSUPPORTED_VERSION.name());
        logRejection(NegotiationReason.UNSUPPORTED_VERSION);
        return new CodecError(UNSUPPORTED_PROTOCOL_VERSION, MSG_UNSUPPORTED_PROTOCOL_VERSION, data);
    }

    private static CodecError invalidParamsError() {
        return new CodecError(INVALID_PARAMS, MSG_INVALID_PARAMS, null);
    }

    /**
     * The outcome of {@link #validateOfficialParams}: either success or a bounded invalid-params error.
     *
     * @param error the bounded {@code -32602} error, or {@code null} when validation succeeded
     */
    record ParamsValidationResult(@Nullable CodecError error) {

        /**
         * Reports whether official parameter validation failed.
         *
         * @return {@code true} when an invalid-params error was produced
         */
        boolean isError() {
            return error != null;
        }

        static ParamsValidationResult ok() {
            return new ParamsValidationResult(null);
        }

        static ParamsValidationResult failed(CodecError error) {
            return new ParamsValidationResult(error);
        }
    }

    /**
     * The closed vocabulary of {@code error.data.reason} values a negotiation rejection ({@code
     * -32020}, or {@code -32022} for an unsupported version) reports. The constant's {@link #name()}
     * is the wire value, so renaming or adding a constant is a client-visible change. Each constant
     * is fixed text: a reason is never derived from the request.
     */
    enum NegotiationReason {

        /**
         * A required routing header ({@code MCP-Protocol-Version}, {@code Mcp-Method}, or {@code
         * Mcp-Name} on {@code tools/call}) is absent.
         */
        MISSING_HEADER,

        /**
         * A required routing header is present but does not equal its body mirror, or is sent more
         * than once.
         */
        HEADER_MISMATCH,

        /**
         * The {@code io.modelcontextprotocol/protocolVersion} string is blank, over the length
         * bound, or contains a control character. The same reason also covers an absent or
         * non-object {@code params._meta}, a missing or non-string {@code protocolVersion}, and a
         * missing or non-object {@code io.modelcontextprotocol/clientCapabilities}, which the HTTP
         * dispatcher never reports as {@code -32020} because the official params schema rejects them
         * first as {@code -32602}.
         */
        META_SHAPE,

        /** A {@code tools/call} carries {@code inputResponses} or {@code requestState}. */
        RESERVED_FIELD,

        /** The request names a well-formed protocol version this server does not support. */
        UNSUPPORTED_VERSION
    }

    /**
     * The outcome of {@link #validateNegotiation}: either the negotiated protocol version or a bounded
     * classified error, never both.
     *
     * @param protocolVersion the negotiated {@code io.modelcontextprotocol/protocolVersion} value, or
     *     {@code null} on failure
     * @param error the bounded classified error, or {@code null} on success
     */
    record NegotiationResult(
            @Nullable String protocolVersion, @Nullable CodecError error) {

        /** Reports whether negotiation failed. */
        boolean isError() {
            return error != null;
        }

        static NegotiationResult ok(String protocolVersion) {
            return new NegotiationResult(protocolVersion, null);
        }

        static NegotiationResult failed(CodecError error) {
            return new NegotiationResult(null, error);
        }
    }

    // --- Envelope analysis ---

    /**
     * Classifies one decoded request object against the final-2026 envelope rules.
     *
     * @param request the request object the reader decoded
     * @return the validated envelope, or a bounded classified error carrying the usable request id
     */
    private static Decoded classify(JsonObject request) {
        Map<String, Object> members = request.getMap();
        Object rawId = members.get("id");
        Object id = usableId(rawId);
        if (!JSONRPC_VERSION.equals(members.get("jsonrpc"))) {
            return Decoded.failed(id, new CodecError(INVALID_REQUEST, MSG_INVALID_REQUEST, null));
        }
        // The final-2026 request schema requires a string or integer id on every supported method —
        // all three are requests, none a notification — so an absent, null, fractional, or structured
        // id is an invalid request. The usable id is null because no trustworthy value can be echoed.
        if (id == null) {
            return Decoded.failed(null, new CodecError(INVALID_REQUEST, MSG_INVALID_REQUEST, null));
        }
        if (!(members.get("method") instanceof String method)) {
            return Decoded.failed(id, new CodecError(INVALID_REQUEST, MSG_INVALID_REQUEST, null));
        }
        if (!SUPPORTED_METHODS.contains(method)) {
            return Decoded.failed(id, new CodecError(METHOD_NOT_FOUND, MSG_METHOD_NOT_FOUND, null));
        }
        // Every supported final-2026 request method (CallToolRequest, DiscoverRequest, ListToolsRequest)
        // lists params in its schema-required set: the mandatory request _meta — protocol version and
        // client capabilities — lives inside params, so an absent or non-object params is a structurally
        // invalid request. Only structural presence and shape are validated here; params content stays a
        // later slice's concern. This check runs after the supported-method check so an unknown method
        // with an absent params still classifies as -32601, not -32600.
        if (!(members.get("params") instanceof Map<?, ?>)) {
            return Decoded.failed(id, new CodecError(INVALID_REQUEST, MSG_INVALID_REQUEST, null));
        }
        return Decoded.ok(request);
    }

    /**
     * Returns the id when it is a trustworthy echo (a string or an integer), else {@code null}.
     *
     * @param id the raw decoded id, or {@code null} when absent
     * @return the usable id, or {@code null}
     */
    @Nullable
    private static Object usableId(@Nullable Object id) {
        return id instanceof String || id instanceof Integer || id instanceof Long || id instanceof BigInteger
                ? id
                : null;
    }

    /**
     * The outcome of an envelope decode: either a validated {@code envelope} or a bounded
     * {@code error} carrying the original usable request id, never both.
     *
     * @param envelope the validated JSON-RPC envelope, or {@code null} on failure
     * @param id the original usable request id an error response should echo — a {@code String},
     *     {@code Integer}, {@code Long} or {@code BigInteger} — or {@code null} when none is trustworthy;
     *     always {@code null} on a successful decode (the envelope itself carries the id there)
     * @param error the bounded classified error, or {@code null} on success
     */
    record Decoded(
            @Nullable JsonObject envelope,
            @Nullable Object id,
            @Nullable CodecError error) {

        /**
         * Reports whether the decode failed.
         *
         * @return {@code true} when a bounded error was produced
         */
        boolean isError() {
            return error != null;
        }

        /**
         * Wraps a validated envelope.
         *
         * @param envelope the validated JSON-RPC envelope
         * @return a successful decode
         */
        static Decoded ok(JsonObject envelope) {
            return new Decoded(envelope, null, null);
        }

        /**
         * Wraps a bounded classified error together with the original usable request id it should
         * echo.
         *
         * @param id the original usable request id, or {@code null} when none is trustworthy
         * @param error the bounded error
         * @return a failed decode carrying no envelope
         */
        static Decoded failed(@Nullable Object id, CodecError error) {
            return new Decoded(null, id, error);
        }
    }

    /**
     * A bounded JSON-RPC error: the final-spec {@code code}, a safe {@code message}, and optional
     * non-leaking {@code data}.
     *
     * @param code the final-spec JSON-RPC error code
     * @param message a short, non-leaking description
     * @param data optional bounded, non-leaking error data, or {@code null}
     */
    record CodecError(int code, String message, @Nullable JsonNode data) {}
}
