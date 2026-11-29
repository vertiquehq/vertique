// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.Jackson2JsonProfileCodec;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.JacksonDefaults;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link WebSocketMessageCodec}, verifying JSON encode/decode round-trips
 * and error handling for invalid JSON input.
 *
 * <p>Two tests additionally prove {@link WebSocketMessageCodec#decode} resolves
 * {@code VertiqueJson.codec()} at use time — not the raw, install-blind
 * {@code io.vertx.core.json.jackson.DatabindCodec#mapper()} — by installing a mapper
 * <strong>after</strong> the codec under test is constructed and observing that the install is
 * visible to the very next decode. {@code @AfterEach} restores the raw Vert.x delegate so the
 * process-wide install never leaks across tests (the reset seam is opened by this module's
 * {@code <build>} argLine, {@code -Dvertique.json.codec.allowReset=true}).
 */
@DisplayName("WebSocketMessageCodec")
class WebSocketMessageCodecTest {

    /** Simple test payload used across encode/decode tests. */
    record TestMessage(String text, int count) {}

    /** Fixture: an {@link Optional} component, unsupported by Jackson without {@code Jdk8Module}. */
    record OptionalPayload(Optional<String> value) {}

    /** Fixture enum: {@code UNKNOWN} is the {@code @JsonEnumDefaultValue} fallback constant. */
    enum Status {
        @JsonEnumDefaultValue
        UNKNOWN,
        ACTIVE
    }

    /** Fixture: an enum component that can carry an unrecognized wire value. */
    record StatusPayload(Status status) {}

    /** Fixture: a record whose wire names differ from its component names under a snake-case profile. */
    record Rec(String itemName, int itemCount) {}

    /** Fixture: a value type that Jackson binds from a bare JSON string through a delegating creator. */
    record Id(String v) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        Id {}
    }

    private WebSocketMessageCodec codec;

    @BeforeEach
    void setUp() {
        codec = new WebSocketMessageCodec();
    }

    @AfterEach
    void resetProcessCodec() {
        VertiqueJson.resetForTests();
    }

    // --- decode() resolves the process mapper at use time ---

    /**
     * {@code new WebSocketMessageCodec()} is constructed <strong>before</strong>
     * {@link VertiqueJson#install}. Decoding a payload with an {@link Optional} component
     * <strong>after</strong> the install must succeed — proof that {@link WebSocketMessageCodec#decode}
     * reads {@code VertiqueJson.codec()} live, at decode time, rather than a raw mapper resolved
     * once and cached.
     *
     * <p>Given: the codec constructed before {@code VertiqueJson.install(Jackson2JsonProfiles.of(JsonProfileId.of("test-jdk8"),
     * seedMapper))}, where {@code seedMapper} is the sanctioned seed
     * ({@code JacksonDefaults.applySystem(new ObjectMapper())}: {@code Jdk8Module} and
     * {@code VertxModule} registered).
     * When: the codec decodes a message record with an {@code Optional<String>} component after the
     * install.
     * Then: decoding succeeds and the optional value binds.
     *
     * <p><strong>Sensitivity proof:</strong> keeping {@code DatabindCodec.mapper()} in the codec fails
     * this assertion even after the install — only reading {@code VertiqueJson.codec()} makes it pass.
     */
    @Test
    @DisplayName("decodesWithTheInstalledProcessMapper: decode() resolves VertiqueJson.codec() at use time"
            + " (Optional component binds only through the installed mapper)")
    void decodesWithTheInstalledProcessMapper() {
        WebSocketMessageCodec installedCodec = new WebSocketMessageCodec();

        ObjectMapper seedMapper = JacksonDefaults.applySystem(new ObjectMapper());
        VertiqueJson.install(Jackson2JsonProfiles.of(JsonProfileId.of("test-jdk8"), seedMapper));

        OptionalPayload decoded = installedCodec.decode("{\"value\":\"present\"}", OptionalPayload.class);

        assertEquals(Optional.of("present"), decoded.value());
    }

    // --- unknown enum binds to the default only under the installed lenient mapper ---

    /**
     * Proves {@link WebSocketMessageCodec#decode} is binder-authoritative for enum leniency —
     * an unknown enum string is rejected under the raw delegate but binds to the
     * {@code @JsonEnumDefaultValue} constant once the registry's {@code vertique} mapper (which enables
     * {@code READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE}) is installed as the process codec.
     *
     * <p>Given: a message record with an enum component carrying {@code @JsonEnumDefaultValue}; the raw
     * delegate, then {@code new DefaultJsonProfileRegistry(Set.of()).mapper(JsonProfileId.of("vertique"))}
     * installed under {@code "vertique"}.
     * When: a payload with an unknown enum string is decoded in both states.
     * Then: rejected under the raw delegate; bound to the default under {@code vertique}.
     *
     * <p><strong>Sensitivity proof:</strong> keeping {@code DatabindCodec.mapper()} in the codec leaves
     * the second decode rejected — only reading {@code VertiqueJson.codec()} makes it bind to the
     * default.
     */
    @Test
    @DisplayName("unknownEnumBindsToDefaultOnlyUnderLenientProcessMapper: decode() resolves"
            + " VertiqueJson.codec() at use time (unknown enum binds to @JsonEnumDefaultValue only under"
            + " the installed vertique mapper)")
    void unknownEnumBindsToDefaultOnlyUnderLenientProcessMapper() {
        String payload = "{\"status\":\"BOGUS\"}";

        assertThrows(
                JsonCodecException.class,
                () -> codec.decode(payload, StatusPayload.class),
                "the raw delegate has no READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE leniency");

        DefaultJsonProfileRegistry registry = new DefaultJsonProfileRegistry(Set.of());
        VertiqueJson.install(Jackson2JsonProfiles.of(
                JsonProfileId.of("vertique"),
                Jackson2JsonProfileCodec.objectMapper(registry.profile(JsonProfileId.of("vertique")))));

        StatusPayload decoded = codec.decode(payload, StatusPayload.class);

        assertEquals(Status.UNKNOWN, decoded.status());
    }

    // --- the profile installed after registration governs decode, convert and encode ---

    @Test
    @DisplayName("followsTheProfileInstalledAfterRegistration: a SNAKE_CASE profile installed after the codec was"
            + " built decodes, converts and encodes with snake_case names")
    void followsTheProfileInstalledAfterRegistration() throws Exception {
        // Given a codec built before a snake_case profile is installed as the process profile
        WebSocketMessageCodec early = new WebSocketMessageCodec();
        ObjectMapper snake = JsonMapper.builder()
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .build();
        VertiqueJson.install(Jackson2JsonProfiles.of(JsonProfileId.of("snake"), JacksonDefaults.applySystem(snake)));

        // When a snake_case message is decoded directly and through the two-phase path, and a record is encoded
        String wire = "{\"item_name\":\"a\",\"item_count\":1}";
        Rec direct = early.decode(wire, Rec.class);
        Rec twoPhase = early.convertFromIntermediate(early.decodeToIntermediate(wire), Rec.class);
        String encoded = early.encode(new Rec("b", 2));

        // Then both decodes yield Rec("a", 1) and the encoded text uses snake_case names
        assertEquals(new Rec("a", 1), direct, "direct decode");
        assertEquals(new Rec("a", 1), twoPhase, "two-phase decode");
        assertEquals("{\"item_name\":\"b\",\"item_count\":2}", encoded);
    }

    // --- the intermediate handed to the sanitizer is a Map, a List or a scalar ---

    @Test
    @DisplayName("intermediateIsAMapOrList: an object is a Map, an array a List and a scalar the scalar itself,"
            + " with or without leading whitespace")
    void intermediateIsAMapOrList() throws Exception {
        // Given JSON texts for an object, an array and scalars, plain and led by whitespace
        // When each is decoded to the intermediate
        Object object = codec.decodeToIntermediate("{\"a\":1}");
        Object paddedObject = codec.decodeToIntermediate("  \n\t{\"a\":1}");
        Object array = codec.decodeToIntermediate("[1,2]");
        Object paddedArray = codec.decodeToIntermediate(" \r\n[1,2]");
        Object string = codec.decodeToIntermediate("\"abc\"");
        Object number = codec.decodeToIntermediate(" 42");
        Object bool = codec.decodeToIntermediate("true");

        // Then objects are Maps, arrays are Lists and scalars are themselves
        assertEquals(Map.of("a", 1), assertInstanceOf(Map.class, object), "object");
        assertEquals(Map.of("a", 1), assertInstanceOf(Map.class, paddedObject), "padded object");
        assertEquals(List.of(1, 2), assertInstanceOf(List.class, array), "array");
        assertEquals(List.of(1, 2), assertInstanceOf(List.class, paddedArray), "padded array");
        assertEquals("abc", string, "string scalar");
        assertEquals(42, number, "number scalar");
        assertEquals(Boolean.TRUE, bool, "boolean scalar");
    }

    // --- an Object-typed message is the profile's JsonObject or JsonArray ---

    @Test
    @DisplayName("objectMessageIsAJsonObject: a message declared Object is a JsonObject or JsonArray, directly and"
            + " through the two-phase path")
    void objectMessageIsAJsonObject() throws Exception {
        // Given an object text and an array text
        String objectText = "{\"a\":1}";
        String arrayText = "[1,2]";

        // When each is decoded directly and through decode-to-intermediate then convert
        Object directObject = codec.decode(objectText, Object.class);
        Object directArray = codec.decode(arrayText, Object.class);
        Object twoPhaseObject = codec.convertFromIntermediate(codec.decodeToIntermediate(objectText), Object.class);
        Object twoPhaseArray = codec.convertFromIntermediate(codec.decodeToIntermediate(arrayText), Object.class);

        // Then the object is a JsonObject and the array a JsonArray on both paths
        assertEquals(new JsonObject().put("a", 1), assertInstanceOf(JsonObject.class, directObject), "direct object");
        assertEquals(new JsonArray().add(1).add(2), assertInstanceOf(JsonArray.class, directArray), "direct array");
        assertEquals(
                new JsonObject().put("a", 1), assertInstanceOf(JsonObject.class, twoPhaseObject), "two-phase object");
        assertEquals(
                new JsonArray().add(1).add(2), assertInstanceOf(JsonArray.class, twoPhaseArray), "two-phase array");
    }

    // --- a value type bound from a JSON string still binds ---

    @Test
    @DisplayName("delegatingValueTypeBindsFromAString: a record with a delegating creator binds from a JSON string,"
            + " directly and through the two-phase path")
    void delegatingValueTypeBindsFromAString() throws Exception {
        // Given a value type with a delegating creator and the JSON string "abc"
        String text = "\"abc\"";

        // When it is decoded directly and through decode-to-intermediate then convert
        Id direct = codec.decode(text, Id.class);
        Id twoPhase = codec.convertFromIntermediate(codec.decodeToIntermediate(text), Id.class);

        // Then both paths bind Id("abc")
        assertEquals(new Id("abc"), direct, "direct");
        assertEquals(new Id("abc"), twoPhase, "two-phase");
    }

    @Nested
    @DisplayName("encode")
    class Encode {

        @Test
        @DisplayName("encodes POJO to JSON string")
        void encodesPojoToJson() {
            TestMessage msg = new TestMessage("hello", 42);
            String json = codec.encode(msg);
            assertNotNull(json);
            // Verify the JSON contains the expected fields
            assertEquals("{\"text\":\"hello\",\"count\":42}", json);
        }

        @Test
        @DisplayName("encodes null-containing field to JSON with null value")
        void encodesNullField() {
            TestMessage msg = new TestMessage(null, 0);
            String json = codec.encode(msg);
            assertNotNull(json);
            assertEquals("{\"text\":null,\"count\":0}", json);
        }
    }

    @Nested
    @DisplayName("decode")
    class Decode {

        @Test
        @DisplayName("decodes JSON string to POJO")
        void decodesJsonToPojo() {
            String json = "{\"text\":\"world\",\"count\":7}";
            TestMessage msg = codec.decode(json, TestMessage.class);
            assertNotNull(msg);
            assertEquals("world", msg.text());
            assertEquals(7, msg.count());
        }

        @Test
        @DisplayName("decode of invalid JSON")
        void invalidJsonThrows() {
            assertThrows(JsonCodecException.class, () -> codec.decode("not-valid-json", TestMessage.class));
        }

        @Test
        @DisplayName("decode of empty object produces default-valued record")
        void emptyObjectProducesDefaults() {
            String json = "{}";
            TestMessage msg = codec.decode(json, TestMessage.class);
            assertNotNull(msg);
            assertNull(msg.text());
            assertEquals(0, msg.count());
        }

        /** Convenience null assertion — avoids importing Assertions on every use. */
        private void assertNull(Object o) {
            org.junit.jupiter.api.Assertions.assertNull(o);
        }
    }

    @Nested
    @DisplayName("encode → decode round-trip")
    class RoundTrip {

        @Test
        @DisplayName("round-trip preserves POJO equality")
        void roundTripPreservesEquality() {
            TestMessage original = new TestMessage("round-trip", 99);
            String json = codec.encode(original);
            TestMessage decoded = codec.decode(json, TestMessage.class);
            assertEquals(original, decoded);
        }
    }
}
