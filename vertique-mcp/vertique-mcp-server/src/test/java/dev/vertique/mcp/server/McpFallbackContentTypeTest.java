// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.mcp.lifecycle.McpErrorType;
import dev.vertique.mcp.lifecycle.McpMethod;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.server.McpResponseCorpusTest.Corpus;
import dev.vertique.security.origin.RequestOrigin;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The internal-error fallback replies that a failing or throwing policy decision produces are labelled
 * {@code application/json}, like every other JSON-RPC reply. Each case replays its response-corpus request
 * through the real router.
 *
 * <p>A fallback written after the response head is already on the wire cannot change the head, so it leaves the
 * header alone and still ends the response.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class McpFallbackContentTypeTest {

    private static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "fallback-tools-list-policy-failure",
                "fallback-dispatch-failure-tools-call",
                "fallback-dispatch-failure-tools-list"
            })
    @DisplayName("an internal-error fallback reply carries Content-Type: application/json")
    void shouldLabelFallbackReplyAsJson(String id) throws Exception {
        // Given: the corpus request whose policy decision fails or throws.
        Corpus.Entry entry = Corpus.load(McpResponseCorpusTest.RESOURCE).stream()
                .filter(candidate -> candidate.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no corpus entry " + id));

        // When: it is posted through the real router.
        ObjectNode observed = Corpus.observeResponse(vertx, entry, null);

        // Then: the bounded 500 reply names its JSON body's media type.
        assertThat(observed.get("status").intValue()).isEqualTo(500);
        assertThat(headerValues(observed.get("headers"), "content-type")).containsExactly("application/json");
    }

    @Test
    @DisplayName("a fallback written after the head is on the wire leaves the head alone and ends the response")
    void shouldLeaveHeadAloneOnceWritten() {
        // Given: a response whose head is already written, with no completion coordinator.
        RoutingContext context = mock(RoutingContext.class);
        HttpServerResponse response = mock(HttpServerResponse.class);
        when(context.response()).thenReturn(response);
        when(context.get(anyString())).thenReturn(null);
        when(response.headWritten()).thenReturn(true);
        when(response.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(response.end(any(Buffer.class))).thenReturn(Future.succeededFuture());
        byte[] body = "{}".getBytes(UTF_8);

        // When: the fallback is written.
        McpRequestDispatcher.writeJsonFallback(context, body, internalErrorTerminal());

        // Then: the head is not touched, and the body still ends the response.
        verify(response, never()).putHeader(anyString(), anyString());
        verify(response, never()).setStatusCode(500);
        verify(response).end(Buffer.buffer(body));
    }

    private static McpRequestTerminalEvent internalErrorTerminal() {
        Instant startedAt = Instant.parse("2026-08-22T00:00:00Z");
        return McpRequestTerminalEvent.failed(
                startedAt,
                startedAt.plusMillis(10),
                McpMethod.TOOLS_LIST,
                McpRequestTerminalEvent.UNKNOWN_TOOL_NAME,
                McpErrorType.INTERNAL,
                500,
                -32603,
                null,
                null,
                null,
                null,
                RequestOrigin.unknown());
    }

    private static List<String> headerValues(JsonNode headers, String name) {
        return StreamSupport.stream(headers.spliterator(), false)
                .filter(header -> header.get(0).asText().equalsIgnoreCase(name))
                .map(header -> header.get(1).asText())
                .toList();
    }
}
