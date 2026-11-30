// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.ProcessJsonCodec;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.json.Jackson2JsonProfiles;
import io.vertx.core.Vertx;
import io.vertx.core.json.Json;
import io.vertx.core.json.jackson.VertxModule;
import java.util.List;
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
 * Proves MCP's wire does not depend on the process JSON codec or on {@code mcp.jsonProfile}: with a lax process
 * profile installed (non-plain decimals, quoted {@code NaN}, non-ASCII escaping, indentation, floats read as
 * {@code BigDecimal}, comments and repeated keys tolerated) and the same lax profile selected as
 * {@code mcp.jsonProfile}, every response-corpus entry answers its recorded bytes, and a request carrying a
 * comment or a repeated key still answers -32700.
 *
 * <p>The profile is installed before any server is composed, as at application startup. This module's test JVM
 * does not enable {@code VertiqueJson.resetForTests()}, so the test swaps the process codec through its
 * {@link ProcessJsonCodec} contract and restores the previous state afterwards, leaving the shared test JVM as
 * it found it.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class McpProcessCodecIndependenceTest {

    private static final JsonProfileCodec LAX = Jackson2JsonProfiles.of(
            JsonProfileId.of("corpus-lax"),
            JsonMapper.builder()
                    .addModule(new VertxModule())
                    .disable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
                    .enable(JsonWriteFeature.WRITE_NAN_AS_STRINGS)
                    .enable(JsonWriteFeature.ESCAPE_NON_ASCII)
                    .enable(SerializationFeature.INDENT_OUTPUT)
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
                    .disable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build());

    private static Vertx vertx;
    private static ProcessJsonCodec processCodec;
    private static JsonProfileCodec previous;
    private static JsonProfileId previousId;

    @BeforeAll
    static void installLaxProcessProfile() {
        assertThat(VertiqueJson.ownsCodec())
                .as("the framework process codec is selected on this test classpath")
                .isTrue();
        processCodec = (ProcessJsonCodec) Json.CODEC;
        previous = VertiqueJson.profile().isPresent() ? processCodec.current() : null;
        previousId = processCodec.current().id();
        processCodec.swap(processCodec.validate(LAX, null));
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void restoreProcessProfile() throws Exception {
        try {
            if (vertx != null) {
                vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        } finally {
            if (previous == null) {
                processCodec.reset();
            } else {
                processCodec.swap(processCodec.validate(previous, null));
            }
            assertThat(processCodec.current().id())
                    .as("the process codec runs the profile it ran before this test")
                    .isEqualTo(previousId);
        }
    }

    static Stream<McpResponseCorpusTest.Corpus.Entry> responses() {
        return McpResponseCorpusTest.Corpus.load(McpResponseCorpusTest.RESOURCE).stream();
    }

    @Test
    @DisplayName("the lax process profile is in force while the corpus runs")
    void shouldRunUnderTheLaxProcessProfile() {
        // Given: the lax profile installed before the corpus runs.
        // When: the process codec encodes a value.
        String encoded = Json.CODEC.toString(java.util.Map.of("d", new java.math.BigDecimal("1E+3")));

        // Then: it writes the process profile's own shape, so the corpus below is not run under defaults.
        assertThat(processCodec.current().id()).isEqualTo(LAX.id());
        assertThat(encoded).contains("1E+3").contains("\n");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("responses")
    @DisplayName("every response entry keeps its recorded bytes under a lax process profile and mcp.jsonProfile")
    void shouldKeepTheRecordedResponse(McpResponseCorpusTest.Corpus.Entry entry) throws Exception {
        // Given: the lax process profile, and the lax profile selected as mcp.jsonProfile.
        // When: the recorded request is posted.
        ObjectNode observed = McpResponseCorpusTest.Corpus.observeResponse(vertx, entry, LAX);

        // Then: the response is exactly the recorded one.
        McpResponseCorpusTest.Corpus.assertRecorded(entry, observed);
    }

    @Test
    @DisplayName("a comment or a repeated key still answers -32700 under a lax process profile")
    void shouldStillRejectCommentsAndRepeatedKeys() throws Exception {
        // Given: the rejection-corpus entries for comments and repeated keys.
        List<McpResponseCorpusTest.Corpus.Entry> lenientSyntax =
                McpResponseCorpusTest.Corpus.load(McpRequestRejectionCorpusTest.RESOURCE).stream()
                        .filter(entry -> entry.category().equals("comment")
                                || entry.category().equals("repeated-key"))
                        .toList();
        assertThat(lenientSyntax).isNotEmpty();

        for (McpResponseCorpusTest.Corpus.Entry entry : lenientSyntax) {
            // When: each is posted under the lax process profile and mcp.jsonProfile.
            ObjectNode observed = McpResponseCorpusTest.Corpus.observeRejection(vertx, entry, LAX);

            // Then: it is a parse error with 400, as recorded under the defaults.
            assertThat(observed.get("code").intValue()).as(entry.id()).isEqualTo(-32700);
            assertThat(observed.get("status").intValue()).as(entry.id()).isEqualTo(400);
            McpResponseCorpusTest.Corpus.assertRecorded(entry, observed);
        }
    }
}
