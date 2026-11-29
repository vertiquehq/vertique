// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.JsonProfileId;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.json.jackson.DatabindCodec;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The Buffer forms agree with the byte-array and String forms, small and larger than Jackson's read buffer. */
class BufferStreamingTest {

    public record Rec(String firstName, int count) {}

    private static final Type REC_LIST = new TypeReference<List<Rec>>() {}.getType();

    private static Jackson2JsonProfileCodec snakeCodec() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(VertxJsonSupport.module())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        return Jackson2JsonProfiles.of(JsonProfileId.of("streaming-test"), mapper);
    }

    private static Jackson2JsonProfileCodec vertxCodec() {
        return Jackson2JsonProfiles.of(JsonProfileId.of("streaming-vertx"), DatabindCodec.mapper());
    }

    private static List<Rec> largeRecs() {
        List<Rec> recs = new ArrayList<>();
        for (int i = 0; i < 6000; i++) {
            recs.add(new Rec("name-" + i + "-ä€", i));
        }
        return recs;
    }

    /** Either the decoded value or the failure's type, message and cause type, so failures compare in full. */
    private static Object outcome(Supplier<Object> decode) {
        try {
            return decode.get();
        } catch (JsonCodecException e) {
            Throwable cause = e.getCause();
            return "JsonCodecException:" + e.getMessage() + ":"
                    + (cause == null ? "none" : cause.getClass().getName());
        }
    }

    private static Object assertFormsAgree(Jackson2JsonProfileCodec codec, String json, Type type) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        byte[] before = bytes.clone();
        Buffer padded = Buffer.buffer("xx" + json + "yy").slice(2, 2 + bytes.length);

        Object fromBytes = outcome(() -> codec.decode(bytes, type));
        Object fromString = outcome(() -> codec.decode(json, type));
        Object fromBuffer = outcome(() -> codec.decode(Buffer.buffer(bytes), type));
        Object fromSlice = outcome(() -> codec.decode(padded, type));

        assertEquals(fromBytes, fromString, "byte[] and String forms differ");
        assertEquals(fromBytes, fromBuffer, "Buffer form differs from byte[] form");
        assertEquals(fromBytes, fromSlice, "sliced Buffer form differs from byte[] form");
        assertArrayEquals(before, bytes, "decode must not modify the caller's array");
        return fromBytes;
    }

    private static void assertFailureAgrees(Jackson2JsonProfileCodec codec, String json, Type type) {
        Object result = assertFormsAgree(codec, json, type);
        assertTrue(
                result instanceof String text && text.startsWith("JsonCodecException:JSON decoding failed:"),
                "all forms must fail with a decoding failure, got: " + result);
    }

    @Test
    @DisplayName(
            "encode holds exactly the bytes of encodeToBytes, and decode(Buffer) matches decode(byte[]) and String")
    void bufferFormsMatchTheByteAndStringFormsAcrossTheCorpus() {
        Jackson2JsonProfileCodec snake = snakeCodec();
        Jackson2JsonProfileCodec vertx = vertxCodec();

        // Given: encode values, small and well over Jackson's 8 KB read buffer.
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("first_name", "ada");
        map.put("count", 3);
        List<Object> encodeValues =
                List.of(new Rec("ada", 3), List.of(new Rec("a", 1), new Rec("b", 2)), map, "text-ä€", largeRecs());

        // When/Then: the Buffer holds exactly the bytes of the byte[] form.
        for (Object value : encodeValues) {
            assertArrayEquals(snake.encodeToBytes(value), snake.encode(value).getBytes());
        }

        // Given: decode inputs including trailing and malformed content, and a document over 200 KB.
        String large = snake.encodeToString(largeRecs());
        assertTrue(large.length() > 200_000, "the large document must exceed 200 KB: " + large.length());

        // When/Then: every form returns the same value or fails with the same message.
        List<Rec> twoRecs = List.of(new Rec("a", 1), new Rec("b", 2));
        assertEquals(new Rec("ada", 3), assertFormsAgree(snake, "{\"first_name\":\"ada\",\"count\":3}", Rec.class));
        assertEquals(
                twoRecs,
                assertFormsAgree(
                        snake, "[{\"first_name\":\"a\",\"count\":1},{\"first_name\":\"b\",\"count\":2}]", REC_LIST));
        assertEquals(largeRecs(), assertFormsAgree(snake, large, REC_LIST));
        assertEquals(new JsonObject(), assertFormsAgree(vertx, "{}", Object.class));
        assertEquals(new JsonArray(), assertFormsAgree(vertx, "[]", Object.class));
        assertEquals(6000, ((JsonArray) assertFormsAgree(vertx, large, Object.class)).size());
        String longValue = "x".repeat(200_000);
        assertEquals(
                new JsonObject().put("a", longValue),
                assertFormsAgree(vertx, "{\"a\":\"" + longValue + "\"}", Object.class));

        // Failures: every form fails the same way (message and cause type), none succeeds.
        assertFailureAgrees(snake, "{\"first_name\":\"a\",\"count\":1} x", Rec.class);
        assertFailureAgrees(snake, "{\"first_name\":\"hunter2\" oops", Rec.class);
        assertFailureAgrees(snake, "", Rec.class);
        assertFailureAgrees(vertx, "{\"a\":1} x", Object.class);
        assertFailureAgrees(vertx, "{} {}", Object.class);
        assertFailureAgrees(vertx, "{\"a\":\"" + longValue + "\"} x", Object.class);

        // A stream-read constraint breach (nesting deeper than the default 1000) fails identically in every form.
        assertFailureAgrees(vertx, "[".repeat(1001) + "]".repeat(1001), Object.class);
    }
}
