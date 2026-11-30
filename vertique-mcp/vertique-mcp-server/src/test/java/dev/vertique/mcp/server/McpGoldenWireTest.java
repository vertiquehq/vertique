// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.vertique.json.ProtocolJsonProfiles;
import dev.vertique.rest.core.config.HttpConfig;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Pins the strict request reader against the final-2026 golden wire fixtures.
 *
 * <p>Every valid frame must round-trip byte-identically through the {@link McpRequestReader}
 * read and a canonical encode, and every invalid frame must yield the exact pinned final-spec
 * JSON-RPC error code and message. A one-byte mutation of a valid frame must flip it into a bounded
 * rejection, proving the fixtures are load-bearing rather than incidental. The codec must preserve
 * every wire byte the protocol pins; a mismatch here is a regression.
 */
class McpGoldenWireTest {

    @Test
    @DisplayName("valid frames round-trip byte-identically and invalid frames yield the pinned errors")
    void shouldMatchPinnedFinal2026WireFixtures() {
        HttpConfig httpConfig = HttpConfig.builder().build();
        McpRequestReader envelopeCodec = new McpRequestReader(ProtocolJsonProfiles.request(McpRequestReader.limits(
                httpConfig.maxBodySize(), McpServerConfig.defaults().ingressMaxTokens())));
        McpProtocolCodec codec =
                new McpProtocolCodec(httpConfig, McpServerConfig.defaults().ingressMaxTokens());
        List<byte[]> validFrames = McpGoldenWireTestFixture.loadValidFrames();
        List<McpGoldenWireTestFixture.InvalidCase> invalidCases = McpGoldenWireTestFixture.loadInvalidCases();

        for (byte[] frame : validFrames) {
            String rendered = new String(frame, StandardCharsets.UTF_8);
            McpProtocolCodec.Decoded parsed = envelopeCodec.read(frame);
            assertThat(isRejected(parsed))
                    .as("valid frame decodes without rejection: %s", rendered)
                    .isFalse();
            byte[] canonical = McpCodecErrorBytes.encode(parsed.envelope());
            assertThat(canonical)
                    .as("valid frame round-trips byte-identically: %s", rendered)
                    .isEqualTo(frame);
        }

        for (McpGoldenWireTestFixture.InvalidCase invalid : invalidCases) {
            McpProtocolCodec.Decoded decoded = codec.decodeEnvelope(invalid.frame());
            assertThat(decoded.isError())
                    .as("invalid frame classified as a bounded error: %s", invalid.name())
                    .isTrue();
            assertThat(decoded.error().code())
                    .as("invalid frame yields the pinned JSON-RPC code: %s", invalid.name())
                    .isEqualTo(invalid.code());
            assertThat(decoded.error().message())
                    .as("invalid frame yields the pinned JSON-RPC message: %s", invalid.name())
                    .isEqualTo(invalid.message());

            byte[] errorResponse = McpCodecErrorBytes.errorResponse(codec, invalid.frame());
            assertThat(errorResponse)
                    .as("invalid frame re-encodes to the pinned canonical error-response bytes: %s", invalid.name())
                    .isEqualTo(invalid.expectedResponse());
            assertThat(new JsonObject(Buffer.buffer(errorResponse)).getValue("id"))
                    .as("invalid frame echoes exactly the pinned request id: %s", invalid.name())
                    .isEqualTo(invalid.expectedId());

            // The error response built from the already-decoded Decoded must be byte-identical to the
            // one built from the raw bytes, without re-decoding.
            byte[] errorResponseFromDecoded = McpCodecErrorBytes.errorResponseFor(decoded);
            assertThat(errorResponseFromDecoded)
                    .as(
                            "errorResponseFor(decoded) must be byte-identical to errorResponse(bytes) without "
                                    + "re-decoding: %s",
                            invalid.name())
                    .isEqualTo(errorResponse);
        }

        McpProtocolCodec.Decoded successfulDecode = codec.decodeEnvelope(validFrames.getFirst());
        assertThatThrownBy(() -> McpCodecErrorBytes.errorResponseFor(successfulDecode))
                .as("errorResponseFor must refuse a non-error Decoded rather than silently succeeding")
                .isInstanceOf(IllegalArgumentException.class);

        byte[] pinnedError = McpGoldenWireTestFixture.firstErrorResponse(codec, invalidCases);
        byte[] mutatedError = McpGoldenWireTestFixture.flipFirstByte(pinnedError);
        assertThat(isRejected(envelopeCodec.read(mutatedError)))
                .as("a one-byte mutation of a pinned canonical error response is no longer a decodable frame")
                .isTrue();

        byte[] valid = validFrames.getFirst();
        byte[] mutant = McpGoldenWireTestFixture.appendTrailingByte(valid);
        assertThat(isRejected(envelopeCodec.read(mutant)))
                .as("one injected trailing byte turns the valid frame into a bounded rejection")
                .isTrue();
        assertThat(isRejected(envelopeCodec.read(valid)))
                .as("removing that byte restores a bounded canonical parse")
                .isFalse();
    }

    /** Reports whether the reader refused the bytes as malformed: a parse error, never a decoded value. */
    private static boolean isRejected(McpProtocolCodec.Decoded decoded) {
        return decoded.isError() && decoded.error().code() == McpProtocolCodec.PARSE_ERROR;
    }

    /** Framework wiring for the golden proof: fixture loading and one-byte mutation, nothing decisive. */
    private static final class McpGoldenWireTestFixture {
        private static final String VALID_RESOURCE = "/mcp/wire/final-2026-valid.jsonl";
        private static final String INVALID_RESOURCE = "/mcp/wire/final-2026-invalid.jsonl";

        private McpGoldenWireTestFixture() {}

        static List<byte[]> loadValidFrames() {
            List<byte[]> frames = new ArrayList<>();
            for (String line : readLines(VALID_RESOURCE)) {
                frames.add(line.getBytes(StandardCharsets.UTF_8));
            }
            return List.copyOf(frames);
        }

        static List<InvalidCase> loadInvalidCases() {
            List<InvalidCase> cases = new ArrayList<>();
            for (String line : readLines(INVALID_RESOURCE)) {
                JsonObject descriptor = new JsonObject(line);
                cases.add(new InvalidCase(
                        descriptor.getString("name"),
                        descriptor.getString("frame").getBytes(StandardCharsets.UTF_8),
                        descriptor.getInteger("code"),
                        descriptor.getString("message"),
                        descriptor.getValue("id"),
                        descriptor.getString("expectedResponse").getBytes(StandardCharsets.UTF_8)));
            }
            return List.copyOf(cases);
        }

        static byte[] appendTrailingByte(byte[] frame) {
            byte[] mutant = new byte[frame.length + 1];
            System.arraycopy(frame, 0, mutant, 0, frame.length);
            mutant[frame.length] = (byte) '}';
            return mutant;
        }

        static byte[] firstErrorResponse(McpProtocolCodec codec, List<InvalidCase> invalidCases) {
            return McpCodecErrorBytes.errorResponse(
                    codec, invalidCases.getFirst().frame());
        }

        static byte[] flipFirstByte(byte[] response) {
            byte[] mutant = response.clone();
            mutant[0] = (byte) (mutant[0] ^ 0x01);
            return mutant;
        }

        private static List<String> readLines(String resource) {
            try (InputStream stream = McpGoldenWireTest.class.getResourceAsStream(resource)) {
                assertThat(stream).as("golden fixture resource %s", resource).isNotNull();
                String content = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                return content.lines().filter(line -> !line.isBlank()).toList();
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }

        /**
         * One pinned invalid-frame case.
         *
         * @param name the case name
         * @param frame the raw UTF-8 request bytes
         * @param code the pinned final-spec JSON-RPC error code
         * @param message the pinned safe error message
         * @param expectedId the pinned echoed request id (an {@link Integer}, a {@link String}, or
         *     {@code null} when no trustworthy id is echoed)
         * @param expectedResponse the pinned canonical error-response bytes the codec must re-encode
         */
        record InvalidCase(
                String name, byte[] frame, int code, String message, Object expectedId, byte[] expectedResponse) {}
    }
}
