// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.mcp.server.McpResponseCorpusTest.Corpus;
import io.vertx.core.Vertx;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Proves an over-cap response degrades to its documented fallback however large it is.
 *
 * <p>The capped stream throws while the response is being serialized once more than {@code
 * mcp.outputMaxBytes} bytes arrive. A response smaller than the JSON generator's write buffer (about 8 KB) hits
 * the cap only when the generator flushes at the end; a larger one hits it mid-write. Both must degrade the same
 * way: a tool result over the cap answers the serialization fallback, and an error response whose echoed request
 * id pushes it over the cap answers the minimal error with a null id.
 *
 * <p>Each case posts one request through the real router and HTTP server of the response corpus harness and
 * compares status, ordered headers, body bytes (by length and SHA-256) and the terminal outcome with the documented
 * fallback. The over-8 KB cases are paired with a response over the cap by one byte or below 8 KB, which
 * already degrades correctly.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class McpOutputCapLargeResponseTest {

    /** The serialization fallback of a tool result: an event stream of 98 bytes, status 500. */
    private static final String RESULT_FALLBACK = """
            {"status":500,"headers":[["content-type","text/event-stream"],["X-Accel-Buffering","no"],\
            ["transfer-encoding","chunked"]],"bodyBytes":98,\
            "bodySha256":"b39325ff0d25f95a3bea668ad05aae9408a85d35bee6927c8ba983fe0c639632",\
            "terminal":{"outcome":"FAILED","errorType":"SERIALIZATION","status":500,"code":-32603,\
            "transport":"WRITTEN"}}""";

    /** The minimal error of a failing tool whose echoed id is over the cap: id-less, 101 bytes, status 500. */
    private static final String ID_LESS_ERROR_FALLBACK = """
            {"status":500,"headers":[["content-type","text/event-stream"],["X-Accel-Buffering","no"],\
            ["transfer-encoding","chunked"]],"bodyBytes":101,\
            "bodySha256":"6fede5fcce23895b620e3242e9a9babf3d359b7577a5ad4b596602f4cd980515",\
            "terminal":{"outcome":"FAILED","errorType":"INTERNAL","status":500,"code":-32603,\
            "transport":"WRITTEN"}}""";

    private static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("a text-only result of 20,000 characters over a 4,096-byte cap answers the serialization fallback")
    void shouldAnswerSerializationFallbackForLargeTextResult() throws Exception {
        // Given: a tool returning 20,000 characters of text, well over the cap and over the 8 KB write buffer
        // When: it is called
        // Then: the documented serialization fallback is answered and the terminal event is SERIALIZATION
        assertDegrades(toolCall("text-size", 20000, 4096), RESULT_FALLBACK);
    }

    @Test
    @DisplayName("a text-only result over the cap by one byte answers the serialization fallback")
    void shouldAnswerSerializationFallbackForSmallOverCapTextResult() throws Exception {
        // Given: a tool returning 1,500 characters of text and a cap one byte below the envelope size
        // When / Then: the same fallback, as it does today below the write buffer
        assertDegrades(toolCall("text-size", 1500, 1725), RESULT_FALLBACK);
    }

    @Test
    @DisplayName("a structured result whose envelope exceeds the cap answers the serialization fallback")
    void shouldAnswerSerializationFallbackForLargeStructuredEnvelope() throws Exception {
        // Given: a structured value of 60,000 characters that fits the 100,000-byte cap on its own, while the
        // envelope carrying it twice (structured content and its text copy) does not
        // When: it is called
        // Then: the documented serialization fallback is answered and the terminal event is SERIALIZATION
        assertDegrades(toolCall("structured-size", 60000, 100000), RESULT_FALLBACK);
    }

    @Test
    @DisplayName("a small structured envelope over the cap answers the serialization fallback")
    void shouldAnswerSerializationFallbackForSmallStructuredEnvelope() throws Exception {
        // Given: a structured value of 1,500 characters that fits a 2,000-byte cap while its envelope does not
        // When / Then: the same fallback, as it does today below the write buffer
        assertDegrades(toolCall("structured-size", 1500, 2000), RESULT_FALLBACK);
    }

    @Test
    @DisplayName("a failing tool with a 20,000-character id answers the minimal error with a null id")
    void shouldAnswerIdLessErrorForLargeEchoedId() throws Exception {
        // Given: a request whose string id of 20,000 characters is echoed by the error response of a failing
        // tool, pushing it over the 4,096-byte cap and over the 8 KB write buffer
        // When: it is sent
        // Then: the minimal error with a null id is answered, with the recorded bytes and status
        assertDegrades(failingToolCall(20000, 4096), ID_LESS_ERROR_FALLBACK);
    }

    @Test
    @DisplayName("a failing tool with an echoed id over the cap by one byte answers the minimal error")
    void shouldAnswerIdLessErrorForSmallEchoedIdOverCap() throws Exception {
        // Given: an id of 1,500 characters and a cap one byte below the error size
        // When / Then: the same minimal error, as it does today below the write buffer
        assertDegrades(failingToolCall(1500, 1598), ID_LESS_ERROR_FALLBACK);
    }

    private static void assertDegrades(Case scenario, String expectedJson) throws Exception {
        JsonNode expected = Corpus.parse(expectedJson.getBytes(StandardCharsets.UTF_8));
        Corpus.Entry entry = scenario.entry(expected);
        assertThat(Corpus.observeResponse(vertx, entry, null))
                .as("%s: status, headers, body and terminal outcome", entry.id())
                .isEqualTo(expected);
    }

    private static Case toolCall(String shape, int size, int outputMaxBytes) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{${meta},"
                + "\"name\":\"corpus.reply\",\"arguments\":{\"shape\":\"" + shape + "\",\"size\":" + size + "}}}";
        return new Case(shape + "-" + size + "-cap-" + outputMaxBytes, outputMaxBytes, body);
    }

    private static Case failingToolCall(int idLength, int outputMaxBytes) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"${repeat:" + idLength + ":x}\",\"method\":\"tools/call\","
                + "\"params\":{${meta},\"name\":\"corpus.reply\",\"arguments\":{\"shape\":\"fail\"}}}";
        return new Case("fail-id-" + idLength + "-cap-" + outputMaxBytes, outputMaxBytes, body);
    }

    /** One request of the corpus harness: a {@code tools/call} of {@code corpus.reply} under an output cap. */
    private record Case(String id, int outputMaxBytes, String body) {

        Corpus.Entry entry(JsonNode expected) {
            ObjectNode request = JsonNodeFactory.instance.objectNode();
            request.put("method", "tools/call");
            request.put("name", "corpus.reply");
            request.put("body", body);
            return new Corpus.Entry(
                    id,
                    "cap-site",
                    null,
                    new Corpus.ServerOptions(outputMaxBytes, null, null, null, null, null, null),
                    Corpus.Request.from(request),
                    expected);
        }
    }
}
