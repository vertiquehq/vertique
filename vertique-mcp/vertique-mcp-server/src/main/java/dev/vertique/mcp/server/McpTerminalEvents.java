// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static dev.vertique.mcp.server.McpRequestDispatcher.AUTHORIZATION_KEY;
import static dev.vertique.mcp.server.McpRequestDispatcher.CORRELATION_KEY;
import static dev.vertique.mcp.server.McpRequestDispatcher.INTERNAL_ERROR;
import static dev.vertique.mcp.server.McpRequestDispatcher.METHOD_KEY;
import static dev.vertique.mcp.server.McpRequestDispatcher.PROTOCOL_VERSION_KEY;
import static dev.vertique.mcp.server.McpRequestDispatcher.RESOLVED_TOOL_NAME_KEY;
import static dev.vertique.mcp.server.McpRequestDispatcher.STARTED_AT_KEY;

import dev.vertique.core.correlation.CorrelationContextSnapshot;
import dev.vertique.mcp.lifecycle.McpAuthorizationSummary;
import dev.vertique.mcp.lifecycle.McpErrorType;
import dev.vertique.mcp.lifecycle.McpMethod;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.security.SecurityContextSnapshot;
import dev.vertique.security.origin.RequestOrigin;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Nullable;
import java.time.Instant;

/**
 * Builds every {@link McpRequestTerminalEvent} an MCP request settles with, and reads the request facts
 * those events carry from the routing context.
 *
 * <p>Each construction site in the dispatcher and its method stages names only what is specific to it —
 * the method, the tool name, the error type, the HTTP status, the JSON-RPC code and the security snapshot
 * — and the helpers here add the facts every terminal shares: the request's start instant, the terminal
 * instant, the negotiated protocol version, the authorization summary, the correlation snapshot and the
 * request origin. A site that settles before negotiation completes uses the {@code BeforeNegotiation}
 * forms, which carry neither a protocol version nor an authorization summary.
 */
final class McpTerminalEvents {

    /**
     * The maximum accepted length of a stored negotiated protocol version, mirroring {@link
     * dev.vertique.mcp.lifecycle.McpRequestTerminalEvent}'s own bound on the same fact.
     */
    private static final int MAX_PROTOCOL_VERSION_CHARS = 64;

    private McpTerminalEvents() {}

    /**
     * Builds a successful terminal.
     *
     * @param context the request context the shared facts are read from
     * @param method the request's method
     * @param toolName the reported tool name
     * @param httpStatus the HTTP status written
     * @param security the established security snapshot, or {@code null}
     * @return the terminal event
     */
    static McpRequestTerminalEvent success(
            RoutingContext context,
            McpMethod method,
            String toolName,
            int httpStatus,
            @Nullable SecurityContextSnapshot security) {
        return McpRequestTerminalEvent.success(
                startedAt(context),
                Instant.now(),
                method,
                toolName,
                httpStatus,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
    }

    /**
     * Builds a failed terminal.
     *
     * @param context the request context the shared facts are read from
     * @param method the request's method
     * @param toolName the reported tool name
     * @param errorType the error classification
     * @param httpStatus the HTTP status written
     * @param protocolErrorCode the JSON-RPC error code written, or {@code null}
     * @param security the established security snapshot, or {@code null}
     * @return the terminal event
     */
    static McpRequestTerminalEvent failed(
            RoutingContext context,
            McpMethod method,
            String toolName,
            McpErrorType errorType,
            int httpStatus,
            @Nullable Integer protocolErrorCode,
            @Nullable SecurityContextSnapshot security) {
        return McpRequestTerminalEvent.failed(
                startedAt(context),
                Instant.now(),
                method,
                toolName,
                errorType,
                httpStatus,
                protocolErrorCode,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
    }

    /**
     * Builds a rejected terminal.
     *
     * @param context the request context the shared facts are read from
     * @param method the request's method
     * @param toolName the reported tool name
     * @param errorType the error classification
     * @param httpStatus the HTTP status written
     * @param protocolErrorCode the JSON-RPC error code written, or {@code null}
     * @param security the established security snapshot, or {@code null}
     * @return the terminal event
     */
    static McpRequestTerminalEvent rejected(
            RoutingContext context,
            McpMethod method,
            String toolName,
            McpErrorType errorType,
            int httpStatus,
            @Nullable Integer protocolErrorCode,
            @Nullable SecurityContextSnapshot security) {
        return McpRequestTerminalEvent.rejected(
                startedAt(context),
                Instant.now(),
                method,
                toolName,
                errorType,
                httpStatus,
                protocolErrorCode,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
    }

    /**
     * Builds a completed tool-error terminal.
     *
     * @param context the request context the shared facts are read from
     * @param method the request's method
     * @param toolName the reported tool name
     * @param errorType the error classification
     * @param httpStatus the HTTP status written
     * @param security the established security snapshot, or {@code null}
     * @return the terminal event
     */
    static McpRequestTerminalEvent toolError(
            RoutingContext context,
            McpMethod method,
            String toolName,
            McpErrorType errorType,
            int httpStatus,
            @Nullable SecurityContextSnapshot security) {
        return McpRequestTerminalEvent.toolError(
                startedAt(context),
                Instant.now(),
                method,
                toolName,
                errorType,
                httpStatus,
                protocolVersionOf(context),
                authorizationOf(context),
                security,
                correlationOf(context),
                originOf(context));
    }

    /**
     * Builds a failed terminal for a request settled before negotiation completed: it carries no
     * protocol version and no authorization summary.
     *
     * @param context the request context the shared facts are read from
     * @param method the request's method
     * @param toolName the reported tool name
     * @param errorType the error classification
     * @param httpStatus the HTTP status written
     * @param protocolErrorCode the JSON-RPC error code written, or {@code null}
     * @param security the established security snapshot, or {@code null}
     * @return the terminal event
     */
    static McpRequestTerminalEvent failedBeforeNegotiation(
            RoutingContext context,
            McpMethod method,
            String toolName,
            McpErrorType errorType,
            int httpStatus,
            @Nullable Integer protocolErrorCode,
            @Nullable SecurityContextSnapshot security) {
        return McpRequestTerminalEvent.failed(
                startedAt(context),
                Instant.now(),
                method,
                toolName,
                errorType,
                httpStatus,
                protocolErrorCode,
                null,
                null,
                security,
                correlationOf(context),
                originOf(context));
    }

    /**
     * Builds a rejected terminal for a request settled before negotiation completed: it carries no
     * protocol version and no authorization summary.
     *
     * @param context the request context the shared facts are read from
     * @param method the request's method
     * @param toolName the reported tool name
     * @param errorType the error classification
     * @param httpStatus the HTTP status written
     * @param protocolErrorCode the JSON-RPC error code written, or {@code null}
     * @param security the established security snapshot, or {@code null}
     * @return the terminal event
     */
    static McpRequestTerminalEvent rejectedBeforeNegotiation(
            RoutingContext context,
            McpMethod method,
            String toolName,
            McpErrorType errorType,
            int httpStatus,
            @Nullable Integer protocolErrorCode,
            @Nullable SecurityContextSnapshot security) {
        return McpRequestTerminalEvent.rejected(
                startedAt(context),
                Instant.now(),
                method,
                toolName,
                errorType,
                httpStatus,
                protocolErrorCode,
                null,
                null,
                security,
                correlationOf(context),
                originOf(context));
    }

    /**
     * Builds the cancelled terminal of a disconnect, reset or timeout settlement, reporting the method
     * and tool name the request had established so far.
     *
     * @param context the request context the shared facts are read from
     * @param startedAt the instant the request began
     * @param errorType the transport or timeout error classification
     * @param httpStatus the HTTP status answered, or {@code 0} when none was
     * @param protocolErrorCode the JSON-RPC error code answered, or {@code null}
     * @param security the established security snapshot, or {@code null}
     * @return the terminal event
     */
    static McpRequestTerminalEvent cancelled(
            RoutingContext context,
            Instant startedAt,
            McpErrorType errorType,
            int httpStatus,
            @Nullable Integer protocolErrorCode,
            @Nullable SecurityContextSnapshot security) {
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
                security,
                correlationOf(context),
                originOf(context));
    }

    /**
     * Returns this request's {@link CorrelationContextSnapshot}, or {@code null} when
     * {@link McpRequestDispatcher#begin}
     * has not yet run (a cheap-admission rejection on a first entry).
     */
    @Nullable
    static CorrelationContextSnapshot correlationOf(RoutingContext context) {
        return context.get(CORRELATION_KEY);
    }

    /**
     * Returns this request's negotiated {@code io.modelcontextprotocol/protocolVersion}, or {@code
     * null} when negotiation never ran or did not complete (emitted only when negotiation completed).
     *
     * <p>Total by construction — every terminal-event construction
     * site in this class feeds this method's return value straight into a factory that would throw
     * {@link IllegalArgumentException} for a blank, over-length, or control-character-bearing value
     * ({@link McpRequestTerminalEvent}'s own compact constructor). {@link McpProtocolCodec#validateNegotiation}
     * already rejects such a value before it is ever stored under {@link McpRequestDispatcher#PROTOCOL_VERSION_KEY},
     * so this
     * re-check is defense in depth, not the primary gate: it exists so that no construction site can ever
     * throw regardless of how a value happened to reach the routing context, rather than trusting every
     * future caller of {@code context.put(PROTOCOL_VERSION_KEY, ...)} to already have validated it.
     */
    @Nullable
    static String protocolVersionOf(RoutingContext context) {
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
    static McpAuthorizationSummary authorizationOf(RoutingContext context) {
        return context.get(AUTHORIZATION_KEY);
    }

    /**
     * Returns this request's classified {@link McpMethod}, or {@link
     * McpMethod#OTHER} when {@link McpRequestDispatcher#dispatch} never stored one for this request — matching the
     * pre-dispatch identity every other abort terminal in this class already carries.
     */
    static McpMethod classifiedMethodOf(RoutingContext context) {
        // The key is predictable and the data map is shared, so a value of another type counts as
        // none instead of failing the failure handler with a ClassCastException.
        Object stored = context.get(METHOD_KEY);
        return stored instanceof McpMethod method ? method : McpMethod.OTHER;
    }

    /**
     * Returns this request's resolved {@code tools/call} tool name, or {@link
     * McpRequestTerminalEvent#UNKNOWN_TOOL_NAME} when {@link McpToolsCallHandler#writeToolsCall} never resolved one for
     * this request — the never-invent rule: the raw, caller-supplied candidate string is never
     * retained or returned here.
     */
    static String resolvedToolNameOf(RoutingContext context) {
        // A predictable key in shared data: a value of another type counts as none.
        Object stored = context.get(RESOLVED_TOOL_NAME_KEY);
        return stored instanceof String name ? name : McpRequestTerminalEvent.UNKNOWN_TOOL_NAME;
    }

    /** The instant {@link McpRequestDispatcher#admitCheap} recorded for this request, or now if none was stored. */
    static Instant startedAt(RoutingContext context) {
        Instant startedAt = context.get(STARTED_AT_KEY);
        return startedAt == null ? Instant.now() : startedAt;
    }

    /** The origin the mount captured for this request, or {@link RequestOrigin#unknown()} if none was stored. */
    static RequestOrigin originOf(RoutingContext context) {
        RequestOrigin origin = context.get(RequestOrigin.class.getName());
        return origin != null ? origin : RequestOrigin.unknown();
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
    static String toolNameFor(RoutingContext context, McpMethod method) {
        return method == McpMethod.TOOLS_CALL ? resolvedToolNameOf(context) : McpRequestTerminalEvent.UNKNOWN_TOOL_NAME;
    }

    /**
     * Rebuilds {@code terminal} as the failed {@link McpErrorType#SERIALIZATION} terminal of a response
     * replaced by the bounded terminal fallback because it no longer fit the response byte budget.
     */
    static McpRequestTerminalEvent terminalForResponseBudget(McpRequestTerminalEvent terminal) {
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
}
