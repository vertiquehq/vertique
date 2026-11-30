// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.vertx.core.Vertx;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pins how the MCP router answers malformed and boundary request bodies: the HTTP status, the JSON-RPC error
 * code, and for an accepted body whether the tool result is an error.
 *
 * <p>Each line of {@code mcp/corpus/rejections.jsonl} is one body posted through the real router, in the format
 * {@link McpResponseCorpusTest} documents (macros, {@code bodyBase64} for bytes that are not valid UTF-8, the
 * optional {@code server} settings and the {@code change} field). Each limit is recorded with its accepted
 * neighbour, so a rejection shows which bound fired.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class McpRequestRejectionCorpusTest {

    static final String RESOURCE = "/mcp/corpus/rejections.jsonl";

    private static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    static Stream<McpResponseCorpusTest.Corpus.Entry> entries() {
        return McpResponseCorpusTest.Corpus.load(RESOURCE).stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("entries")
    @DisplayName("every request body answers its recorded status and JSON-RPC code")
    void shouldAnswerTheRecordedCode(McpResponseCorpusTest.Corpus.Entry entry) throws Exception {
        // Given: one recorded request body.
        // When: it is posted through the real router.
        ObjectNode observed = McpResponseCorpusTest.Corpus.observeRejection(vertx, entry, null);

        // Then: the status, the JSON-RPC code and the tool-error flag are as recorded, unless a later step
        // deliberately changes this entry.
        McpResponseCorpusTest.Corpus.assertRecorded(entry, observed);
    }

    @Test
    @DisplayName("every change label names a decided later change")
    void shouldUseOnlyKnownChangeLabels() {
        McpResponseCorpusTest.Corpus.assertKnownChangeLabels(McpResponseCorpusTest.Corpus.load(RESOURCE));
    }
}
