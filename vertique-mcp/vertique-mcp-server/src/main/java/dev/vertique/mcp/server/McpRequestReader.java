// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.json.JsonReadLimits;
import io.vertx.core.json.JsonObject;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Reads one MCP request body into a JSON-RPC envelope with the framework's strict rule set and MCP's own read
 * limits.
 *
 * <p>The request setup is fixed: it is built once at startup from {@code ProtocolJsonProfiles.request} with
 * {@link #limits}, is never registered, and no application profile or process codec reaches it. It refuses a
 * repeated object key, a trailing token after the first value, and a decimal whose scale magnitude exceeds 1,000,
 * and applies these limits:
 *
 * <ul>
 *   <li>nesting depth 1,000;
 *   <li>numeric token length 1,000 characters;
 *   <li>string length 20,000,000 characters;
 *   <li>property name length 50,000 characters;
 *   <li>document length {@code http.maxBodySize} bytes, so the reader adds no second byte setting;
 *   <li>token count {@code mcp.ingressMaxTokens}.
 * </ul>
 *
 * <p>Before decoding, the body must be well-formed, shortest-form UTF-8, checked with the JDK's strict decoder:
 * a non-shortest ("overlong") sequence such as {@code C0 AF} would otherwise decode to a character that later
 * name or authorization checks never saw on the wire.
 *
 * <p>The body is decoded once. The envelope is a {@link JsonObject} whose nested objects are {@code LinkedHashMap}
 * and arrays {@code ArrayList}; a decimal is the exact {@code BigDecimal} of its text, and an integer is an
 * {@code Integer}, {@code Long} or {@code BigInteger}. Every decode failure, including any unchecked exception or
 * stack overflow, is a parse error ({@code -32700}) with a {@code null} id; a body that decodes to an array, a
 * scalar or {@code null} is an invalid request ({@code -32600}) with a {@code null} id. Neither carries detail
 * from the body. The remaining envelope rules ({@code jsonrpc}, id, method and params) belong to {@link
 * McpProtocolCodec}.
 */
final class McpRequestReader {

    private static final int MAX_NESTING_DEPTH = 1_000;
    private static final int MAX_NUMBER_LENGTH = 1_000;
    private static final int MAX_STRING_LENGTH = 20_000_000;
    private static final int MAX_NAME_LENGTH = 50_000;

    private static final McpProtocolCodec.CodecError PARSE_ERROR =
            new McpProtocolCodec.CodecError(McpProtocolCodec.PARSE_ERROR, McpProtocolCodec.MSG_PARSE_ERROR, null);
    private static final McpProtocolCodec.CodecError INVALID_REQUEST = new McpProtocolCodec.CodecError(
            McpProtocolCodec.INVALID_REQUEST, McpProtocolCodec.MSG_INVALID_REQUEST, null);

    private final JsonProfileCodec requestProfile;

    /**
     * Creates a reader over a request setup.
     *
     * @param requestProfile the fixed request setup, built from {@code ProtocolJsonProfiles.request} with {@link
     *     #limits}
     */
    McpRequestReader(JsonProfileCodec requestProfile) {
        this.requestProfile = requestProfile;
    }

    /**
     * Returns MCP's request read limits: the four fixed limits and the two configured caps.
     *
     * @param maxBodySize the effective {@code http.maxBodySize}, in bytes
     * @param ingressMaxTokens the effective {@code mcp.ingressMaxTokens}
     * @return the read limits for the request setup
     */
    static JsonReadLimits limits(long maxBodySize, long ingressMaxTokens) {
        return new JsonReadLimits(
                MAX_NESTING_DEPTH,
                MAX_NUMBER_LENGTH,
                MAX_STRING_LENGTH,
                MAX_NAME_LENGTH,
                maxBodySize,
                ingressMaxTokens);
    }

    /**
     * Reads one request body.
     *
     * @param body the raw request bytes
     * @return the envelope object, or a parse error or invalid request with a {@code null} id
     */
    McpProtocolCodec.Decoded read(byte[] body) {
        if (body == null || !isStrictUtf8(body)) {
            return McpProtocolCodec.Decoded.failed(null, PARSE_ERROR);
        }
        Object decoded;
        try {
            decoded = requestProfile.decode(body, Object.class);
        } catch (RuntimeException | StackOverflowError rejected) {
            // Any failure while walking untrusted bytes is the same bounded parse error: a strict-rule
            // rejection, a limit, an exponent overflow surfacing as an unchecked NumberFormatException, or a
            // stack overflow. The cause is never read, so no body text reaches the response.
            return McpProtocolCodec.Decoded.failed(null, PARSE_ERROR);
        }
        if (!(decoded instanceof JsonObject envelope)) {
            return McpProtocolCodec.Decoded.failed(null, INVALID_REQUEST);
        }
        return McpProtocolCodec.Decoded.ok(envelope);
    }

    /**
     * Reports whether {@code body} is well-formed, shortest-form UTF-8, using the JDK decoder with {@link
     * CodingErrorAction#REPORT} for malformed and unmappable input.
     */
    private static boolean isStrictUtf8(byte[] body) {
        try {
            StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(body));
            return true;
        } catch (CharacterCodingException invalid) {
            return false;
        }
    }
}
