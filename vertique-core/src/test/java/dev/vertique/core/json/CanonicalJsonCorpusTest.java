// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.json;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pins the canonical bytes of a stored corpus: the edge documents of numbers, key order, escapes and
 * nulls, and every fragment text the fragment tests use. The expected bytes were captured from the
 * canonical writer before it was consolidated and must never be re-baselined; a difference is a
 * defect in the writer.
 */
class CanonicalJsonCorpusTest {

    private static final String CORPUS = "canonical-json-corpus.json";

    static Stream<Arguments> corpus() throws IOException {
        List<Arguments> entries = new ArrayList<>();
        try (InputStream in = CanonicalJsonCorpusTest.class.getResourceAsStream(CORPUS)) {
            JsonArray array = new JsonArray(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            for (Object element : array) {
                JsonObject entry = (JsonObject) element;
                entries.add(
                        Arguments.of(entry.getString("name"), entry.getString("input"), entry.getString("expected")));
            }
        }
        return entries.stream();
    }

    /**
     * The single switch point for the writer under proof: today the fragment's writer; the implementer
     * of the one core writer switches this to {@code CanonicalJson.write(CanonicalJson.read(input))}.
     */
    private static String canonical(String input) {
        return CanonicalJson.write(CanonicalJson.read(input));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("corpus")
    @DisplayName("every corpus document is written as its stored canonical bytes")
    void writesStoredCanonicalBytes(String name, String input, String expected) {
        // Given: a corpus document and the canonical bytes stored for it
        // When: it is read and written through the canonical writer
        String actual = canonical(input);

        // Then: the bytes are identical to the stored bytes
        assertEquals(expected, actual, name);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("corpus")
    @DisplayName("writing the stored canonical bytes again leaves them unchanged")
    void canonicalBytesAreAFixedPoint(String name, String input, String expected) {
        // Given: the stored canonical bytes of a corpus document
        // When: they are read and written again
        String again = canonical(expected);

        // Then: the bytes do not change
        assertEquals(expected, again, name);
    }
}
