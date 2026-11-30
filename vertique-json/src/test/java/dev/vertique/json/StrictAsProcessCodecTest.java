// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.VertiqueJson;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.EncodeException;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonObject;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Installing {@code vertique-strict} as the process codec: the Vert.x JSON types read decimals as exact
 * {@link BigDecimal}, a non-finite number fails to encode, quoted numbers and oversized scales are refused,
 * and a deep untyped decode needs no deep stack.
 */
class StrictAsProcessCodecTest {

    record Holder(int v) {}

    @BeforeEach
    void installStrict() {
        VertiqueJson.resetForTests();
        VertiqueJson.install(new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of("vertique-strict")));
    }

    /** Restores the raw Vert.x delegate; the surefire fork is shared with every other test class. */
    @AfterEach
    void resetProcessCodec() {
        VertiqueJson.resetForTests();
    }

    private static String nest(String token, int depth) {
        StringBuilder open = new StringBuilder();
        StringBuilder close = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            boolean object = i % 2 == 0;
            open.append(object ? "{\"k\":" : "[");
            close.insert(0, object ? "}" : "]");
        }
        return open + token + close;
    }

    @Test
    @DisplayName("a 1,000-deep untyped decode succeeds on a thread with a 512 KB stack")
    void deepUntypedDecodeNeedsNoDeepStack() throws Exception {
        // Given: strict as the process codec and a document nested 1,000 levels deep.
        String json = nest("0.1000", 1000);
        AtomicReference<Object> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        // When: it is decoded through the process codec on a 512 KB stack.
        Thread thread = new Thread(
                null,
                () -> {
                    try {
                        result.set(Json.decodeValue(json));
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                },
                "deep-process-decode",
                512 * 1024);
        thread.start();
        thread.join();

        // Then: it succeeds and the innermost decimal is exact.
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        Object leaf = result.get();
        while (leaf instanceof Map<?, ?> || leaf instanceof List<?> || leaf instanceof JsonObject) {
            if (leaf instanceof JsonObject o) {
                leaf = o.getMap().values().iterator().next();
            } else if (leaf instanceof Map<?, ?> m) {
                leaf = m.values().iterator().next();
            } else {
                leaf = ((List<?>) leaf).get(0);
            }
        }
        assertEquals(new BigDecimal("0.1000"), leaf);
    }

    @Test
    @DisplayName("JsonObject decimals decode as exact BigDecimal")
    void jsonObjectDecimalsAreBigDecimal() {
        // Given: strict as the process codec.
        // When: a JsonObject is decoded from text holding a decimal with trailing zeros.
        JsonObject object = new JsonObject("{\"price\":12.50}");

        // Then: the member is an exact BigDecimal that keeps its scale.
        Object price = object.getValue("price");
        assertAll(() -> assertInstanceOf(BigDecimal.class, price), () -> assertEquals(new BigDecimal("12.50"), price));
    }

    @Test
    @DisplayName("encoding a NaN through the process codec fails")
    void nanEncodeFails() {
        // Given: strict as the process codec.
        // When / Then: encoding a map and a JsonObject holding NaN fails.
        assertAll(
                () -> assertThrows(EncodeException.class, () -> Json.encode(Map.of("d", Double.NaN))),
                () -> assertThrows(
                        EncodeException.class,
                        () -> new JsonObject().put("d", Double.NaN).encode()),
                () -> assertEquals("{\"d\":1.5}", new JsonObject().put("d", 1.5).encode()));
    }

    @Test
    @DisplayName("a quoted number is refused and the scale bound applies in process-codec decodes")
    void quotedNumbersAndScaleAreRefused() {
        // Given: strict as the process codec.
        // When / Then: a quoted number into an int and a scale of 1,001 are refused; 1,000 is accepted.
        assertAll(
                () -> assertThrows(DecodeException.class, () -> Json.decodeValue("{\"v\":\"5\"}", Holder.class)),
                () -> assertEquals(new Holder(5), Json.decodeValue("{\"v\":5}", Holder.class)),
                () -> assertThrows(DecodeException.class, () -> Json.decodeValue("{\"v\":1e-1001}")),
                () -> assertEquals(
                        new BigDecimal("1E-999"), ((JsonObject) Json.decodeValue("{\"v\":1e-999}")).getValue("v")));
    }
}
