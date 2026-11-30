// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.mcp.server.McpResponseCorpusTest.Corpus;
import io.vertx.core.Vertx;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The internal-error fallback replies that a failing or throwing policy decision produces are labelled
 * {@code application/json}, like every other JSON-RPC reply. Each case replays its response-corpus request
 * through the real router.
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

    private static List<String> headerValues(JsonNode headers, String name) {
        return StreamSupport.stream(headers.spliterator(), false)
                .filter(header -> header.get(0).asText().equalsIgnoreCase(name))
                .map(header -> header.get(1).asText())
                .toList();
    }
}
