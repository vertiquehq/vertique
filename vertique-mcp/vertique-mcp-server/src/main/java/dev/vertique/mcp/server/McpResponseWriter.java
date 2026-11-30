// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.json.ProtocolJsonProfiles;
import dev.vertique.mcp.server.McpRequestDispatcher.CappedOutputStream;
import dev.vertique.mcp.server.McpRequestDispatcher.OutputCapExceededException;
import dev.vertique.mcp.tool.McpContent;
import dev.vertique.mcp.tool.McpToolAnnotations;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.mcp.tool.McpToolResult;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.Nullable;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/**
 * Builds every MCP reply shape and encodes it into bytes: the discovery, {@code tools/list} and
 * {@code tools/call} results with their content items, the JSON-RPC errors, the progress
 * notification frame, the protocol codec's error {@code data} and the {@code tools/list} cursor.
 *
 * <p>Every shape is a Vert.x {@link JsonObject} (or {@link JsonArray}) holding plain values, encoded by
 * the fixed output setup ({@link ProtocolJsonProfiles#output()}), so no reply depends on the
 * application's process-wide JSON codec. Every response envelope is encoded into a byte-bounded {@link
 * CappedOutputStream}, so serialization stops at the cap as bytes are produced, at any reply size. Two
 * renderings are character-based, as they were before this class existed: the duplicated structured
 * text and the progress frame, both of which carry supplementary characters as UTF-8 rather than as
 * escaped surrogate pairs.
 *
 * <p>A request id is echoed as the {@code String}, {@code Integer}, {@code Long} or {@code BigInteger}
 * the request reader decoded; structured content is embedded as the normalized {@code Map}, {@code List}
 * or scalar the dispatcher produced; the schemas a {@code tools/list} page embeds come parsed from {@link
 * McpSchemaRegistry}, which parses them once at startup.
 *
 * <p>Field order in every shape is fixed and is part of the wire contract pinned by the response
 * corpus.
 */
final class McpResponseWriter {

    /** The final protocol's mandatory discriminator for every successfully transported result. */
    private static final String COMPLETE_RESULT_TYPE = "complete";

    /** Discovery and listing results are never shared across authorization contexts. */
    private static final String PRIVATE_CACHE_SCOPE = "private";

    private static final String SERVER_INFO_META_KEY = "io.modelcontextprotocol/serverInfo";

    /** The {@code error.data} member carrying a negotiation reason constant. */
    private static final String DATA_REASON = "reason";

    private static final byte[] SSE_PREFIX = "event: message\ndata: ".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SSE_SUFFIX = "\n\n".getBytes(StandardCharsets.UTF_8);

    /** The bytes one SSE {@code event: message} frame adds around its JSON payload. */
    static final int SSE_FRAME_OVERHEAD = SSE_PREFIX.length + SSE_SUFFIX.length;

    /**
     * The byte bound for one encoded cursor document. The cursor grammar keeps a valid cursor far
     * below it; it equals the decoded-byte bound {@link McpCursorCodec} enforces before parsing.
     */
    private static final int MAX_CURSOR_JSON_BYTES = 2_048;

    /**
     * The fixed output setup: compact, insertion-order-preserving, plain decimals and bare non-finite
     * tokens.
     */
    private static final JsonProfileCodec OUTPUT = ProtocolJsonProfiles.output();

    private final McpServerConfig config;

    /**
     * Creates the writer for one dispatcher.
     *
     * @param config the server configuration supplying the server identity, the listing time-to-live and
     *     {@code mcp.output.maxBytes}
     */
    McpResponseWriter(McpServerConfig config) {
        this.config = config;
    }

    // --- Reply shapes ---

    /**
     * Builds the canonical {@code DiscoverResult} response, echoing the request id and stamping the
     * configured server identity into result {@code _meta}.
     *
     * @param id the request id to echo, or {@code null}
     * @return the JSON-RPC response
     */
    JsonObject discoveryResponse(@Nullable Object id) {
        JsonArray supportedVersions = new JsonArray();
        supportedVersions.add(McpCursorCodec.PROTOCOL_VERSION);
        JsonObject capabilities = new JsonObject();
        // Capability means the operation family is implemented, not that this immutable
        // registry (or a caller's authorized view) currently contains a tool. listChanged stays
        // absent because this server has no dynamic-registry notification mechanism.
        capabilities.put("tools", new JsonObject());
        JsonObject result = new JsonObject();
        // The official DiscoverResult requires resultType, supportedVersions, capabilities, ttlMs,
        // and cacheScope; the configured server identity is stamped into result _meta.
        result.put("resultType", COMPLETE_RESULT_TYPE);
        result.put("supportedVersions", supportedVersions);
        result.put("capabilities", capabilities);
        result.put("ttlMs", config.toolsTtlMs());
        result.put("cacheScope", PRIVATE_CACHE_SCOPE);
        result.put("_meta", serverInfoMeta());
        return resultResponse(result, id);
    }

    /**
     * Builds the canonical {@code ListToolsResult} response: the visible tools in scanned order, the
     * opaque {@code nextCursor} when one is given, and the mandatory {@code ttlMs} and {@code
     * cacheScope=private} cache hints.
     *
     * @param id the request id to echo, or {@code null}
     * @param visible the page's visible tools, in scanned order
     * @param nextCursor the encoded next-page cursor, or {@code null} when no candidates remain
     * @param schemas the registry holding every tool's schemas, parsed once at startup
     * @return the JSON-RPC response
     */
    JsonObject toolsListResponse(
            @Nullable Object id,
            List<McpToolDescriptor> visible,
            @Nullable String nextCursor,
            McpSchemaRegistry schemas) {
        JsonArray tools = new JsonArray();
        for (McpToolDescriptor descriptor : visible) {
            tools.add(toolObject(descriptor, schemas));
        }
        JsonObject result = new JsonObject();
        result.put("resultType", COMPLETE_RESULT_TYPE);
        result.put("tools", tools);
        if (nextCursor != null) {
            result.put("nextCursor", nextCursor);
        }
        result.put("ttlMs", config.toolsTtlMs());
        result.put("cacheScope", PRIVATE_CACHE_SCOPE);
        result.put("_meta", serverInfoMeta());
        return resultResponse(result, id);
    }

    /** Builds one {@code Tool} object from a visible descriptor. */
    private static JsonObject toolObject(McpToolDescriptor descriptor, McpSchemaRegistry schemas) {
        JsonObject tool = new JsonObject();
        tool.put("name", descriptor.name());
        if (descriptor.title() != null) {
            tool.put("title", descriptor.title());
        }
        tool.put("description", descriptor.description());
        tool.put("inputSchema", schemas.inputSchemaDocument(descriptor.name()));
        if (descriptor.outputSchema() != null) {
            tool.put("outputSchema", schemas.outputSchemaDocument(descriptor.name()));
        }
        tool.put("annotations", annotationsObject(descriptor.annotations()));
        return tool;
    }

    /** Builds the {@code ToolAnnotations} object from the descriptor's published behavior hints. */
    private static JsonObject annotationsObject(McpToolAnnotations annotations) {
        JsonObject hints = new JsonObject();
        hints.put("readOnlyHint", annotations.readOnlyHint());
        hints.put("destructiveHint", annotations.destructiveHint());
        hints.put("idempotentHint", annotations.idempotentHint());
        hints.put("openWorldHint", annotations.openWorldHint());
        return hints;
    }

    /**
     * Builds the canonical {@code CallToolResult} response: the mandatory completed-result
     * discriminator, the content items, the optional structured content, the {@code isError} flag, and
     * the mandatory server-identity {@code _meta}.
     *
     * <p>Embeds {@code normalizedStructuredContent} — the single-pass normalized {@code Map}, {@code
     * List} or scalar — rather than {@code result.structuredContent()}: the value is written by the same
     * output setup as the rest of the envelope, so a {@code BigDecimal} keeps its scale and no second
     * serialization pass over the original application object runs.
     *
     * <p>Upstream MCP's {@code CallToolResult} SHOULD carry text content even when structured content
     * is present, for backwards compatibility with clients that only read {@code content}. When the
     * handler contributed no text of its own ({@code result.textContent()} is empty) and structured
     * content exists, this method appends exactly one synthesized text item: the canonical JSON
     * rendering of {@code normalizedStructuredContent}, produced through the same output setup that
     * writes the {@code structuredContent} member, so the duplicated text is byte-for-byte reproducible
     * from the embedded value. A handler-supplied explicit text alongside structured content is left
     * exactly as authored. The value is first encoded through the capped stream at the SSE payload cap, so
     * an over-cap value is refused before the text is rendered; the appended item is then ordinary content of
     * the envelope, bounded by its capped encode like every other byte of the response.
     *
     * @param id the request id to echo, or {@code null}
     * @param result the tool result whose content items and error flag are written
     * @param normalizedStructuredContent the normalized structured value, or {@code null}
     * @return the JSON-RPC response
     * @throws OutputCapExceededException when the structured value alone exceeds the SSE payload cap
     */
    JsonObject toolCallResponse(
            @Nullable Object id, McpToolResult<?> result, @Nullable Object normalizedStructuredContent) {
        JsonArray content = new JsonArray();
        for (McpContent item : result.content()) {
            content.add(contentObject(item));
        }
        if (result.textContent().isEmpty() && normalizedStructuredContent != null) {
            JsonObject item = new JsonObject();
            item.put("type", "text");
            // The envelope embeds the value in full, so a value over the payload cap can never fit: refuse it
            // by counting its bytes against the cap before the unbounded character rendering is allocated.
            requireWithinCap(normalizedStructuredContent, ssePayloadMaxBytes());
            item.put("text", canonicalStructuredText(normalizedStructuredContent));
            content.add(item);
        }
        JsonObject toolResult = new JsonObject();
        toolResult.put("resultType", COMPLETE_RESULT_TYPE);
        toolResult.put("content", content);
        toolResult.put("isError", result.isError());
        if (normalizedStructuredContent != null) {
            toolResult.put("structuredContent", normalizedStructuredContent);
        }
        toolResult.put("_meta", serverInfoMeta());
        return resultResponse(toolResult, id);
    }

    /** Builds one content item. */
    private static JsonObject contentObject(McpContent content) {
        JsonObject item = new JsonObject();
        switch (content) {
            case McpContent.Text text -> {
                item.put("type", "text");
                item.put("text", text.text());
            }
            case McpContent.Image image -> {
                item.put("type", "image");
                item.put("data", image.data());
                item.put("mimeType", image.mimeType());
            }
            case McpContent.Audio audio -> {
                item.put("type", "audio");
                item.put("data", audio.data());
                item.put("mimeType", audio.mimeType());
            }
            case McpContent.ResourceLink link -> {
                item.put("type", "resource_link");
                item.put("uri", link.uri());
                item.put("name", link.name());
                if (link.title() != null) item.put("title", link.title());
                if (link.description() != null) item.put("description", link.description());
                if (link.mimeType() != null) item.put("mimeType", link.mimeType());
            }
            case McpContent.EmbeddedResource embedded -> {
                item.put("type", "resource");
                JsonObject resource = new JsonObject();
                McpContent.Resource value = embedded.resource();
                resource.put("uri", value.uri());
                if (value.mimeType() != null) resource.put("mimeType", value.mimeType());
                switch (value) {
                    case McpContent.TextResource text -> resource.put("text", text.text());
                    case McpContent.BlobResource blob -> resource.put("blob", blob.blob());
                }
                item.put("resource", resource);
            }
        }
        return item;
    }

    /**
     * Renders {@code normalizedStructuredContent} as canonical JSON text for {@link
     * #toolCallResponse}'s duplicated text item, through the same output setup that writes the {@code
     * structuredContent} member, so the two representations of one value never diverge in spelling.
     *
     * <p>The text is rendered as characters, not through the byte stream: the byte generator escapes a
     * supplementary character as a surrogate pair, which embedded in the text would arrive at the client
     * as literal escape sequences. The caller bounds the value first: the character rendering is never
     * longer than the capped byte rendering of the same value.
     */
    private static String canonicalStructuredText(Object normalizedStructuredContent) {
        return OUTPUT.encodeToString(normalizedStructuredContent);
    }

    /**
     * Builds the {@code {jsonrpc, id, error:{code, message}}} JSON-RPC error shape every bounded error
     * reply shares, in the protocol codec's field order ({@code jsonrpc}, {@code id}, {@code error} —
     * {@code code}, {@code message}).
     *
     * @param id the request id to echo, or {@code null} to build the id-less shape
     * @param code the final-spec or implementation-defined JSON-RPC error code
     * @param message the standard, non-leaking JSON-RPC error message
     * @return the unencoded response
     */
    static JsonObject errorResponse(@Nullable Object id, int code, String message) {
        return errorResponse(id, code, message, null);
    }

    /**
     * Builds the JSON-RPC error shape with an optional {@code error.data} member after {@code message}.
     *
     * @param id the request id to echo, or {@code null} to build the id-less shape
     * @param code the JSON-RPC error code
     * @param message the standard, non-leaking JSON-RPC error message
     * @param data the bounded, non-leaking error data, or {@code null} for none
     * @return the unencoded response
     */
    static JsonObject errorResponse(@Nullable Object id, int code, String message, @Nullable JsonObject data) {
        JsonObject response = new JsonObject();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        JsonObject error = new JsonObject();
        error.put("code", code);
        error.put("message", message);
        if (data != null) {
            error.put("data", data);
        }
        response.put("error", error);
        return response;
    }

    /**
     * Builds the missing-required-client-capability error: the JSON-RPC error shape whose {@code
     * error.data.requiredCapabilities} names each absent capability with an empty object.
     *
     * @param id the request id to echo, or {@code null}
     * @param code the JSON-RPC error code
     * @param message the standard error message
     * @param missingCapabilities the absent capability names, in the order they are written
     * @return the unencoded response
     */
    static JsonObject missingCapabilityResponse(
            @Nullable Object id, int code, String message, Set<String> missingCapabilities) {
        JsonObject requiredCapabilities = new JsonObject();
        missingCapabilities.forEach(name -> requiredCapabilities.put(name, new JsonObject()));
        JsonObject data = new JsonObject();
        data.put("requiredCapabilities", requiredCapabilities);
        return errorResponse(id, code, message, data);
    }

    /**
     * Builds the protocol codec's {@code error.data} for a header/body negotiation mismatch.
     *
     * @param reason the negotiation reason constant's wire name
     * @return the error data
     */
    static JsonObject negotiationErrorData(String reason) {
        JsonObject data = new JsonObject();
        data.put(DATA_REASON, reason);
        return data;
    }

    /**
     * Builds the protocol codec's {@code error.data} for an unsupported protocol version: the
     * supported versions, the requested one, and the reason constant, in that order.
     *
     * @param supported the one supported protocol version
     * @param requested the version the client requested
     * @param reason the negotiation reason constant's wire name
     * @return the error data
     */
    static JsonObject unsupportedVersionErrorData(String supported, String requested, String reason) {
        JsonObject data = new JsonObject();
        data.put("supported", new JsonArray().add(supported));
        data.put("requested", requested);
        data.put(DATA_REASON, reason);
        return data;
    }

    /** Builds the result {@code _meta} stamping the configured server identity. */
    private JsonObject serverInfoMeta() {
        JsonObject serverInfo = new JsonObject();
        serverInfo.put("name", config.serverName());
        serverInfo.put("version", config.serverVersion());
        JsonObject meta = new JsonObject();
        meta.put(SERVER_INFO_META_KEY, serverInfo);
        return meta;
    }

    /** Wraps a result in the {@code {jsonrpc, result, id}} JSON-RPC response shape. */
    private static JsonObject resultResponse(JsonObject result, @Nullable Object id) {
        JsonObject response = new JsonObject();
        response.put("jsonrpc", "2.0");
        response.put("result", result);
        response.put("id", id);
        return response;
    }

    // --- Ids and progress tokens ---

    /**
     * Returns a decoded string or integer, the only shapes a usable request id or progress token takes,
     * as the value a reply echoes.
     *
     * @param value a decoded value
     * @return {@code value} when it is a {@code String}, {@code Integer}, {@code Long} or {@code
     *     BigInteger}; {@code null} for {@code null} or any other value
     */
    @Nullable
    static Object scalarValue(@Nullable Object value) {
        return switch (value) {
            case String text -> text;
            case Integer number -> number;
            case Long number -> number;
            case BigInteger number -> number;
            case null, default -> null;
        };
    }

    /**
     * Reports whether {@code value}'s JSON text, quotes and escapes included, fits {@code maxBytes} in
     * UTF-8. The text is the character rendering a progress frame carries, in which a supplementary
     * character takes four bytes.
     *
     * @param value a string or integer value
     * @param maxBytes the byte bound
     * @return {@code true} when the value's UTF-8 JSON text is at most {@code maxBytes} long
     */
    static boolean fitsJsonText(Object value, int maxBytes) {
        return OUTPUT.encodeToString(value).getBytes(StandardCharsets.UTF_8).length <= maxBytes;
    }

    /**
     * Builds one standard {@code notifications/progress} message, SSE-framed, for a request whose client
     * supplied {@code progressToken}.
     *
     * <p>The message is rendered as characters and then as UTF-8, so a supplementary character in the
     * token or message is written as its four UTF-8 bytes rather than the escaped surrogate pair the
     * byte stream would write. Its size is bounded by the token's byte bound and the message's length
     * bound, and the caller reserves the frame against the response budget before writing it.
     *
     * @param progressToken the client's progress token, echoed as given
     * @param progress the finite, non-negative progress value
     * @param total the optional finite, non-negative total
     * @param message the optional bounded message
     * @return the framed bytes
     */
    static byte[] progressFrame(
            Object progressToken, double progress, @Nullable Double total, @Nullable String message) {
        JsonObject notification = new JsonObject();
        notification.put("jsonrpc", "2.0");
        notification.put("method", "notifications/progress");
        JsonObject params = new JsonObject();
        params.put("progressToken", progressToken);
        params.put("progress", progress);
        if (total != null) params.put("total", total);
        if (message != null) params.put("message", message);
        notification.put("params", params);
        return sseFrame(OUTPUT.encodeToString(notification).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Encodes the canonical cursor document: exactly {@code protocolVersion}, {@code registryDigest} and
     * {@code lastScannedToolName}, in that order.
     *
     * @param protocolVersion the protocol version the cursor carries
     * @param registryDigest the registry digest the cursor carries
     * @param lastScannedToolName the cursor's anchor
     * @return the compact UTF-8 JSON bytes
     */
    static byte[] cursorDocument(String protocolVersion, String registryDigest, String lastScannedToolName) {
        JsonObject cursor = new JsonObject();
        cursor.put("protocolVersion", protocolVersion);
        cursor.put("registryDigest", registryDigest);
        cursor.put("lastScannedToolName", lastScannedToolName);
        return encode(cursor, MAX_CURSOR_JSON_BYTES);
    }

    // --- Encoding ---

    /**
     * Encodes a reply to canonical UTF-8 bytes, bounded at {@code mcp.output.maxBytes} as bytes are
     * produced.
     *
     * @param response the reply to encode
     * @return the bytes, at most {@code mcp.output.maxBytes} long
     * @throws OutputCapExceededException when serialization would exceed the configured cap
     */
    byte[] encodeCapped(JsonObject response) {
        return encode(response, config.outputMaxBytes());
    }

    /**
     * Encodes a terminal SSE payload while reserving bytes for its framing.
     *
     * @param response the reply to encode
     * @return the bytes, small enough that the framed message fits {@code mcp.output.maxBytes}
     * @throws OutputCapExceededException when serialization would exceed the SSE payload cap
     */
    byte[] encodeSseCapped(JsonObject response) {
        return encode(response, ssePayloadMaxBytes());
    }

    /**
     * Serializes the bounded {@code id}/{@code code}/{@code message} JSON-RPC error shape exactly once
     * through the capped stream, degrading to the always-fitting id-less internal error — itself
     * encoded the same bounded way, never assumed to fit without going through the cap — only when the
     * with-id shape would exceed {@code mcp.output.maxBytes}.
     *
     * <p>An unrestricted encode would compare the <em>completed</em> array's length against the cap only
     * after fully allocating it, so a large client-controlled id (the only unbounded element in any of
     * these shapes) would force the full allocation before the cap could ever apply.
     *
     * @param id the request id to echo, or {@code null} to build the id-less shape directly
     * @param code the final-spec or implementation-defined JSON-RPC error code
     * @param message the standard, non-leaking JSON-RPC error message
     * @return the complete, bounded response bytes
     */
    byte[] boundedErrorResponse(@Nullable Object id, int code, String message) {
        return boundedErrorResponse(id, code, message, config.outputMaxBytes());
    }

    /**
     * Serializes an error payload with space reserved for the complete SSE frame.
     *
     * @param id the request id to echo, or {@code null}
     * @param code the JSON-RPC error code
     * @param message the standard error message
     * @return the complete, bounded payload bytes
     */
    byte[] boundedSseErrorResponse(@Nullable Object id, int code, String message) {
        return boundedErrorResponse(id, code, message, ssePayloadMaxBytes());
    }

    private static byte[] boundedErrorResponse(@Nullable Object id, int code, String message, int maxBytes) {
        try {
            return encode(errorResponse(id, code, message), maxBytes);
        } catch (OutputCapExceededException overCap) {
            // The id-less shape is trusted to fit without a further length check, exactly as every
            // degrade path already trusts its own id-less fallback: every message this method pairs
            // with it is a short, fixed constant, and the validator-enforced 1,024-byte floor on
            // mcp.output.maxBytes (McpServerConfigValidator) makes a second cap trip here unreachable in
            // practice. Still routed through the capped encode rather than assumed unencoded, so a
            // pathological misconfiguration fails loudly instead of silently.
            return encode(
                    errorResponse(
                            null, McpRequestDispatcher.INTERNAL_ERROR, McpRequestDispatcher.INTERNAL_ERROR_MESSAGE),
                    maxBytes);
        }
    }

    /**
     * Returns the maximum JSON payload that can fit inside one configured SSE response frame.
     *
     * @return {@code mcp.output.maxBytes} less the SSE framing overhead
     */
    int ssePayloadMaxBytes() {
        return config.outputMaxBytes() - SSE_FRAME_OVERHEAD;
    }

    /**
     * Frames one complete JSON-RPC message as a single {@code event: message} / {@code data:} SSE block.
     *
     * @param jsonPayload the encoded JSON-RPC message
     * @return the framed bytes
     */
    static byte[] sseFrame(byte[] jsonPayload) {
        byte[] framed = new byte[SSE_FRAME_OVERHEAD + jsonPayload.length];
        System.arraycopy(SSE_PREFIX, 0, framed, 0, SSE_PREFIX.length);
        System.arraycopy(jsonPayload, 0, framed, SSE_PREFIX.length, jsonPayload.length);
        System.arraycopy(SSE_SUFFIX, 0, framed, SSE_PREFIX.length + jsonPayload.length, SSE_SUFFIX.length);
        return framed;
    }

    /** Refuses {@code value} when its output-setup bytes would exceed {@code maxBytes}. */
    private static void requireWithinCap(Object value, int maxBytes) {
        // Counts without keeping the bytes; a cap trip surfaces as the bare OutputCapExceededException.
        OUTPUT.encodeTo(value, new CountingCapStream(maxBytes));
    }

    /** Counts written bytes and aborts the moment the count would exceed the cap; stores nothing. */
    private static final class CountingCapStream extends OutputStream {
        private final int cap;
        private long count;

        CountingCapStream(int cap) {
            this.cap = cap;
        }

        @Override
        public void write(int b) {
            add(1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            add(len);
        }

        private void add(int len) {
            if (count + len > cap) {
                throw new OutputCapExceededException();
            }
            count += len;
        }
    }

    /**
     * Encodes {@code value} through the output setup into a stream that aborts the moment the running
     * byte count would exceed {@code maxBytes}.
     */
    private static byte[] encode(Object value, int maxBytes) {
        CappedOutputStream out = new CappedOutputStream(maxBytes);
        // A cap trip surfaces here as the bare OutputCapExceededException at any output size; any other
        // failure is a JsonCodecException for a genuine serialization problem.
        OUTPUT.encodeTo(value, out);
        return out.toByteArray();
    }
}
