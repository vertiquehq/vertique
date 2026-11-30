// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static dev.vertique.mcp.server.McpRequestDispatcher.INTERNAL_ERROR;
import static dev.vertique.mcp.server.McpRequestDispatcher.INTERNAL_ERROR_MESSAGE;
import static dev.vertique.mcp.server.McpRequestDispatcher.JSON_CONTENT_TYPE;
import static dev.vertique.mcp.server.McpRequestDispatcher.idOf;
import static dev.vertique.mcp.server.McpRequestDispatcher.putIdentityFilteredCacheHeaders;
import static dev.vertique.mcp.server.McpRequestDispatcher.write;

import dev.vertique.mcp.lifecycle.McpErrorType;
import dev.vertique.mcp.lifecycle.McpMethod;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.server.McpRequestDispatcher.OutputCapExceededException;
import dev.vertique.security.SecurityContextSnapshot;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;

/**
 * Handles {@code server/discover}: the method stage {@link McpRequestDispatcher} hands an admitted,
 * negotiated and interceptor-permitted discovery request to. It writes the discovery result that {@link
 * McpResponseWriter} builds, with the identity-filtered cache headers, and settles the request through
 * the dispatcher's terminal writer.
 */
final class McpDiscoverHandler {

    private final McpResponseWriter responseWriter;

    /**
     * Creates the handler.
     *
     * @param responseWriter the dispatcher's response writer
     */
    McpDiscoverHandler(McpResponseWriter responseWriter) {
        this.responseWriter = responseWriter;
    }

    /**
     * Writes the discovery result, bounding serialization at {@code mcp.output.maxBytes} as bytes are
     * produced. An over-cap response is classified as a bounded internal error and never emitted.
     */
    void writeDiscovery(RoutingContext context, JsonObject envelope, SecurityContextSnapshot security) {
        context.response().putHeader("content-type", JSON_CONTENT_TYPE);
        putIdentityFilteredCacheHeaders(context);
        byte[] payload;
        try {
            payload = responseWriter.encodeCapped(responseWriter.discoveryResponse(idOf(envelope)));
        } catch (OutputCapExceededException overCap) {
            // boundedErrorResponse serializes the id-bearing attempt through the same capped stream
            // and degrades to the minimal id-less internal error — itself encoded the same bounded way,
            // not assumed to fit — only when that attempt also exceeds the cap.
            byte[] fallback =
                    responseWriter.boundedErrorResponse(idOf(envelope), INTERNAL_ERROR, INTERNAL_ERROR_MESSAGE);
            McpRequestTerminalEvent terminal = McpTerminalEvents.failed(
                    context,
                    McpMethod.SERVER_DISCOVER,
                    McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                    McpErrorType.SERIALIZATION,
                    500,
                    INTERNAL_ERROR,
                    security);
            write(context, 500, fallback, terminal);
            return;
        }
        McpRequestTerminalEvent terminal = McpTerminalEvents.success(
                context, McpMethod.SERVER_DISCOVER, McpRequestTerminalEvent.UNKNOWN_TOOL_NAME, 200, security);
        write(context, 200, payload, terminal);
    }
}
