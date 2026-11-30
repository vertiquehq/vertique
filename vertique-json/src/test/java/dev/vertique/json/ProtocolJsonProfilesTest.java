// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.input.InputFieldNameResolver;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileConfigurationException;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.VertiqueJson;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The fixed protocol JSON setups: the strict request reader, the output writer and the result reader apply
 * their rules and limits, never consult a registry or the process codec, and report failures without echoing
 * input.
 */
class ProtocolJsonProfilesTest {

    private static final int DEPTH = 1_000;
    private static final int NUMBER = 1_000;
    private static final int STRING = 20_000_000;
    private static final int NAME = 50_000;
    private static final long DOCUMENT = 10_000_000L;
    private static final long TOKENS = 1_000_000L;
    private static final String SECRET = "s3cr3t-marker";

    record Renamed(
            @JsonProperty("user_name") String name,
            @JsonProperty("years") int age) {}

    @AfterEach
    void resetProcessCodec() {
        VertiqueJson.resetForTests();
    }

    private static JsonReadLimits limits(int depth, int number, int string, int name, long document, long tokens) {
        return new JsonReadLimits(depth, number, string, name, document, tokens);
    }

    private static JsonReadLimits defaults() {
        return limits(DEPTH, NUMBER, STRING, NAME, DOCUMENT, TOKENS);
    }

    private static JsonProfileCodec request() {
        return ProtocolJsonProfiles.request(defaults());
    }

    private static byte[] utf8(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static String nestedArrays(int levels) {
        return "[".repeat(levels) + "]".repeat(levels);
    }

    private static void assertRefused(JsonProfileCodec codec, String json) {
        JsonCodecException ex = assertThrows(JsonCodecException.class, () -> codec.decode(utf8(json), Object.class));
        assertFalse(String.valueOf(ex.getMessage()).contains(SECRET), "a failure never echoes input");
    }

    private static void assertAccepted(JsonProfileCodec codec, String json) {
        assertDoesNotThrow(() -> codec.decode(utf8(json), Object.class));
    }

    // ---- request: strictness and limits ----------------------------------------------------------------------

    @Test
    @DisplayName("request refuses a repeated key and the failure does not echo the input")
    void request_repeatedKey_refused() {
        assertRefused(request(), "{\"" + SECRET + "\":1,\"" + SECRET + "\":2}");
    }

    @Test
    @DisplayName("request refuses a trailing token")
    void request_trailingToken_refused() {
        assertRefused(request(), "{\"a\":1} " + SECRET);
        assertRefused(request(), "{\"a\":1}{\"b\":2}");
    }

    @Test
    @DisplayName("request refuses a comment")
    void request_comment_refused() {
        assertRefused(request(), "{\"a\":1 /* " + SECRET + " */}");
        assertRefused(request(), "// " + SECRET + "\n{\"a\":1}");
    }

    @Test
    @DisplayName("request refuses a decimal of scale 1,001 and accepts scale 1,000")
    void request_decimalScale_boundary() {
        assertRefused(request(), "{\"d\":1E-1001}");
        assertRefused(request(), "{\"d\":1E+1001}");
        JsonObject accepted = request().decode(utf8("{\"d\":1E-1000}"), Object.class);
        assertEquals(1000, ((BigDecimal) accepted.getMap().get("d")).scale());
    }

    @Test
    @DisplayName("request refuses a number whose exponent overflows int without quoting the number text")
    void request_overflowingExponent_refusedWithoutQuotingIt() {
        for (String token : new String[] {"1e99999999999", "-1.5e-99999999999"}) {
            for (String json : new String[] {token, "{\"d\":" + token + "}", "[" + token + "]"}) {
                JsonCodecException ex =
                        assertThrows(JsonCodecException.class, () -> request().decode(utf8(json), Object.class), json);
                for (Throwable t = ex; t != null; t = t.getCause()) {
                    String message = String.valueOf(t.getMessage());
                    assertFalse(message.contains("99999999999"), () -> "message must not echo the number: " + message);
                }
            }
        }
    }

    @Test
    @DisplayName("request nesting depth: 1,001 levels refused, 1,000 accepted")
    void request_depth_boundary() {
        assertRefused(request(), nestedArrays(DEPTH + 1));
        assertAccepted(request(), nestedArrays(DEPTH));
    }

    @Test
    @DisplayName("request numeric token length: 1,001 characters refused, 1,000 accepted")
    void request_numberLength_boundary() {
        assertRefused(request(), "[" + "1".repeat(NUMBER + 1) + "]");
        JsonArray accepted = request().decode(utf8("[" + "1".repeat(NUMBER) + "]"), Object.class);
        assertEquals(new BigInteger("1".repeat(NUMBER)), accepted.getList().get(0));
    }

    @Test
    @DisplayName("request string length: limit plus one refused, the limit accepted")
    void request_stringLength_boundary() {
        JsonProfileCodec codec = ProtocolJsonProfiles.request(limits(DEPTH, NUMBER, 10, NAME, DOCUMENT, TOKENS));
        assertRefused(codec, "[\"0123456789A\"]");
        JsonArray accepted = codec.decode(utf8("[\"0123456789\"]"), Object.class);
        assertEquals("0123456789", accepted.getList().get(0));
    }

    @Test
    @DisplayName("request name length: limit plus one refused, the limit accepted")
    void request_nameLength_boundary() {
        JsonProfileCodec codec = ProtocolJsonProfiles.request(limits(DEPTH, NUMBER, STRING, 5, DOCUMENT, TOKENS));
        assertRefused(codec, "{\"abcdef\":1}");
        JsonObject accepted = codec.decode(utf8("{\"abcde\":1}"), Object.class);
        assertEquals(1, accepted.getMap().get("abcde"));
    }

    @Test
    @DisplayName("request document length: limit plus one bytes refused, the limit accepted")
    void request_documentLength_boundary() {
        String seven = "[1,2,3]";
        JsonProfileCodec codec = ProtocolJsonProfiles.request(limits(DEPTH, NUMBER, STRING, NAME, 7, TOKENS));
        assertAccepted(codec, seven);
        assertRefused(codec, "[1,2,3] ");
    }

    @Test
    @DisplayName("request token count: limit plus one refused, the limit accepted")
    void request_tokenCount_boundary() {
        // [1,2,3] is five tokens: array start, three numbers, array end.
        JsonProfileCodec five = ProtocolJsonProfiles.request(limits(DEPTH, NUMBER, STRING, NAME, DOCUMENT, 5));
        assertAccepted(five, "[1,2,3]");
        assertRefused(five, "[1,2,3,4]");
    }

    // ---- request: shape --------------------------------------------------------------------------------------

    @Test
    @DisplayName("request decodes a top-level object to JsonObject and an array to JsonArray, from bytes and Buffer")
    void request_topLevelShape() {
        JsonProfileCodec codec = request();

        assertInstanceOf(JsonObject.class, codec.decode(utf8("{\"a\":1}"), Object.class));
        assertInstanceOf(JsonArray.class, codec.decode(utf8("[1]"), Object.class));
        assertInstanceOf(JsonObject.class, codec.decode(Buffer.buffer("{\"a\":1}"), Object.class));
        assertInstanceOf(JsonArray.class, codec.decode(Buffer.buffer("[1]"), Object.class));
    }

    @Test
    @DisplayName("request nests LinkedHashMap and ArrayList and keeps exact scalars")
    void request_nestedShapeAndScalars() {
        String json = "{\"obj\":{\"k\":1},\"arr\":[1,2],\"s\":\"x\",\"t\":true,\"f\":false,\"n\":null,"
                + "\"i\":7,\"l\":9999999999,\"big\":123456789012345678901234567890,"
                + "\"dec\":0.1000,\"exp\":1E+3}";

        JsonObject top = request().decode(utf8(json), Object.class);
        Map<String, Object> map = top.getMap();

        assertInstanceOf(LinkedHashMap.class, map.get("obj"));
        assertInstanceOf(ArrayList.class, map.get("arr"));
        assertEquals("x", map.get("s"));
        assertEquals(Boolean.TRUE, map.get("t"));
        assertEquals(Boolean.FALSE, map.get("f"));
        assertTrue(map.containsKey("n"));
        assertNull(map.get("n"));
        assertEquals(Integer.valueOf(7), map.get("i"));
        assertEquals(Long.valueOf(9_999_999_999L), map.get("l"));
        assertEquals(new BigInteger("123456789012345678901234567890"), map.get("big"));
        BigDecimal dec = assertInstanceOf(BigDecimal.class, map.get("dec"));
        assertEquals(4, dec.scale());
        assertEquals("0.1000", dec.toPlainString());
        BigDecimal exp = assertInstanceOf(BigDecimal.class, map.get("exp"));
        assertEquals(new BigDecimal("1E+3"), exp);
        assertEquals(
                List.of("obj", "arr", "s", "t", "f", "n", "i", "l", "big", "dec", "exp"), List.copyOf(map.keySet()));
    }

    @Test
    @DisplayName("request decodes a top-level scalar to its exact value")
    void request_topLevelScalars() {
        JsonProfileCodec codec = request();

        assertEquals("x", codec.decode(utf8("\"x\""), Object.class));
        assertEquals(Boolean.TRUE, codec.decode(utf8("true"), Object.class));
        assertNull(codec.decode(utf8("null"), Object.class));
        assertEquals(new BigDecimal("0.1000"), codec.decode(utf8("0.1000"), Object.class));
    }

    @Test
    @DisplayName("request decodes a depth-1,000 body on a small-stack thread without StackOverflowError")
    void request_deepBody_smallStack() throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Integer> depth = new AtomicReference<>();
        Runnable work = () -> {
            try {
                String body = "[".repeat(DEPTH - 1) + "{\"k\":1.50}" + "]".repeat(DEPTH - 1);
                JsonArray top = request().decode(utf8(body), Object.class);
                int levels = 1;
                Object current = top.getList().isEmpty() ? null : top.getList().get(0);
                while (current instanceof List<?> list) {
                    levels++;
                    current = list.isEmpty() ? null : list.get(0);
                }
                assertInstanceOf(LinkedHashMap.class, current);
                depth.set(levels + 1);
            } catch (Throwable t) {
                failure.set(t);
            }
        };
        Thread thread = new Thread(null, work, "small-stack", 256 * 1024);
        thread.start();
        thread.join();

        assertNull(failure.get(), () -> "decode failed: " + failure.get());
        assertEquals(DEPTH, depth.get());
    }

    // ---- independence ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("the three ids carry the reserved prefix, are distinct and are in no registry")
    void ids_reservedPrefix_distinct_unregistered() {
        List<JsonProfileId> ids = List.of(
                request().id(),
                ProtocolJsonProfiles.output().id(),
                ProtocolJsonProfiles.result(defaults()).id());

        for (JsonProfileId id : ids) {
            assertTrue(id.value().startsWith("vertique-protocol-"), id.value());
        }
        assertEquals(3, Set.copyOf(ids).size());
        DefaultJsonProfileRegistry registry = new DefaultJsonProfileRegistry(Set.of());
        for (JsonProfileId id : ids) {
            assertThrows(JsonProfileConfigurationException.class, () -> registry.profile(id));
        }
    }

    @Test
    @DisplayName("installing a lax process codec changes no request, output or result outcome")
    void processCodec_doesNotReachProtocolSetups() {
        ObjectMapper lax = new ObjectMapper()
                .registerModule(VertxJsonSupport.module())
                .disable(com.fasterxml.jackson.core.JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
                .enable(JsonWriteFeature.WRITE_NAN_AS_STRINGS.mappedFeature())
                .disable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature());
        VertiqueJson.resetForTests();
        VertiqueJson.install(Jackson2JsonProfiles.of(JsonProfileId.of("lax-process"), lax));

        JsonProfileCodec request = request();
        assertRefused(request, "{\"a\":1,\"a\":2}");
        assertRefused(request, "{\"a\":1} 2");
        assertRefused(request, "{\"d\":1E-1001}");
        JsonObject decimal = request.decode(utf8("{\"d\":0.1000}"), Object.class);
        assertEquals(new BigDecimal("0.1000"), decimal.getMap().get("d"));

        JsonProfileCodec output = ProtocolJsonProfiles.output();
        assertEquals("1000", output.encodeToString(new BigDecimal("1E+3")));
        assertEquals("NaN", output.encodeToString(Double.NaN));

        JsonProfileCodec result = ProtocolJsonProfiles.result(defaults());
        JsonArray read = result.decode(utf8("[0.1000]"), Object.class);
        assertEquals(4, ((BigDecimal) read.getList().get(0)).scale());
    }

    // ---- output ----------------------------------------------------------------------------------------------

    @Test
    @DisplayName("output writes decimals plain and a non-finite number as a bare token")
    void output_plainDecimals_bareNaN() {
        JsonProfileCodec output = ProtocolJsonProfiles.output();

        assertEquals("0.1000", output.encodeToString(new BigDecimal("0.1000")));
        assertEquals("1000", output.encodeToString(new BigDecimal("1E+3")));
        assertEquals("NaN", output.encodeToString(Double.NaN));
        assertEquals("Infinity", output.encodeToString(Double.POSITIVE_INFINITY));
    }

    @Test
    @DisplayName("output writes JsonObject, JsonArray and maps natively, compact and in insertion order")
    void output_nativeVertxTypes_compactInsertionOrder() {
        JsonProfileCodec output = ProtocolJsonProfiles.output();
        JsonObject object = new JsonObject()
                .put("b", 1)
                .put("a", new JsonArray().add("x").add(true))
                .put("c", (String) null);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("z", 1);
        map.put("y", new JsonObject().put("q", 2));

        assertEquals("{\"b\":1,\"a\":[\"x\",true],\"c\":null}", output.encodeToString(object));
        assertEquals(
                "[1,\"two\",{\"k\":null}]",
                output.encodeToString(new JsonArray().add(1).add("two").add(new JsonObject().put("k", (String) null))));
        assertEquals("{\"z\":1,\"y\":{\"q\":2}}", output.encodeToString(map));
        assertEquals(
                "{\"b\":1,\"a\":[\"x\",true],\"c\":null}",
                new String(output.encodeToBytes(object), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("output reads a float as Double")
    void output_readsFloatAsDouble() {
        JsonProfileCodec output = ProtocolJsonProfiles.output();

        assertEquals(Double.valueOf(1.5), output.decode("1.5", Object.class));
        JsonArray array = output.decode("[0.1000]", Object.class);
        assertEquals(Double.valueOf(0.1), array.getList().get(0));
    }

    // ---- result ----------------------------------------------------------------------------------------------

    @Test
    @DisplayName("result reads a decimal as an exact BigDecimal and a top-level value as JsonObject or JsonArray")
    void result_exactDecimal_topLevelTypes() {
        JsonProfileCodec result = ProtocolJsonProfiles.result(defaults());

        BigDecimal scalar = result.decode("0.1000", Object.class);
        assertEquals(4, scalar.scale());
        JsonObject object = result.decode("{\"d\":0.1000,\"n\":{\"x\":[0.50]}}", Object.class);
        assertEquals(4, ((BigDecimal) object.getMap().get("d")).scale());
        JsonArray array = result.decode("[0.1000]", Object.class);
        assertEquals(new BigDecimal("0.1000"), array.getList().get(0));
        // Recorded shape: the codec adapts a top-level map/list to JsonObject/JsonArray; nested values stay Map/List.
        System.out.println("result top-level object -> " + object.getClass().getName() + ", nested object -> "
                + object.getMap().get("n").getClass().getName());
        assertInstanceOf(Map.class, object.getMap().get("n"));
    }

    @Test
    @DisplayName("result enforces its document length: limit plus one bytes refused, the limit accepted")
    void result_documentLength_boundary() {
        JsonProfileCodec result = ProtocolJsonProfiles.result(limits(DEPTH, NUMBER, STRING, NAME, 7, TOKENS));

        assertAccepted(result, "[1,2,3]");
        assertRefused(result, "[1,2,3] ");
    }

    @Test
    @DisplayName("result enforces its token count: limit plus one refused, the limit accepted")
    void result_tokenCount_boundary() {
        JsonProfileCodec result = ProtocolJsonProfiles.result(limits(DEPTH, NUMBER, STRING, NAME, DOCUMENT, 5));

        assertAccepted(result, "[1,2,3]");
        assertRefused(result, "[1,2,3,4]");
    }

    // ---- field-name projection -------------------------------------------------------------------------------

    @Test
    @DisplayName("forProfile projects the same wire names as forMapper on the profile's mapper")
    void forProfile_equalsForMapper() {
        for (JsonProfileCodec profile :
                List.of(request(), ProtocolJsonProfiles.output(), ProtocolJsonProfiles.result(defaults()))) {
            InputFieldNameResolver viaProfile = JacksonFieldNameResolver.forProfile(profile);
            InputFieldNameResolver viaMapper =
                    JacksonFieldNameResolver.forMapper(Jackson2JsonProfileCodec.objectMapper(profile));

            assertEquals("name", viaProfile.logicalName(Renamed.class, "user_name"));
            assertEquals("age", viaProfile.logicalName(Renamed.class, "years"));
            assertEquals(
                    viaMapper.logicalName(Renamed.class, "user_name"),
                    viaProfile.logicalName(Renamed.class, "user_name"));
            assertEquals(viaMapper.logicalName(Renamed.class, "years"), viaProfile.logicalName(Renamed.class, "years"));
            assertEquals(viaMapper.boundJavaNames(Renamed.class), viaProfile.boundJavaNames(Renamed.class));
            assertEquals(viaMapper.promotedFields(Renamed.class), viaProfile.promotedFields(Renamed.class));
            assertEquals(viaMapper.unroutableWireNames(Renamed.class), viaProfile.unroutableWireNames(Renamed.class));
        }
    }
}
