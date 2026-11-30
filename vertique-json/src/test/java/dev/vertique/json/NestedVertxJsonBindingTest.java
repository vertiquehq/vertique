// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.JsonProfileCodec;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A Vert.x {@link JsonObject} or {@link JsonArray} held as a member of a bound type must bind under
 * every built-in profile, even though those profiles reject trailing tokens after the document.
 *
 * <p>Vert.x's own deserializers read the nested value as a fresh top-level document, which a mapper
 * with {@code FAIL_ON_TRAILING_TOKENS} rejects as soon as the enclosing object has more content.
 * These tests pin that nested members bind through the profile codec, the profile mapper and value
 * conversion, while null handling, wrong-shape rejection, number handling, root-level decoding,
 * trailing-token rejection after the whole document, and serialization stay as they were.
 */
class NestedVertxJsonBindingTest {

    record Note(String title, JsonObject meta) {}

    record Pair(JsonArray a, JsonObject m) {}

    record Batch(List<JsonObject> items, String tail) {}

    static Stream<Arguments> profiles() {
        return Stream.of(
                Arguments.of(new SystemJsonProfileCodec()),
                Arguments.of(new VertiqueJsonProfileCodec()),
                Arguments.of(new VertiqueStrictJsonProfileCodec()));
    }

    // --- profile codec decode ---

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("decode binds a nested JsonObject member followed by nothing, and by other fields")
    void decodeBindsNestedJsonObject(JsonProfileCodec profile) {
        Note last = profile.decode("{\"title\":\"a\",\"meta\":{\"k\":1}}", Note.class);
        assertEquals("a", last.title());
        assertEquals(new JsonObject().put("k", 1), last.meta());

        Note first = profile.decode("{\"meta\":{\"k\":1},\"title\":\"a\"}", Note.class);
        assertEquals("a", first.title());
        assertEquals(new JsonObject().put("k", 1), first.meta());

        Note empty = profile.decode("{\"meta\":{},\"title\":\"a\"}", Note.class);
        assertEquals(new JsonObject(), empty.meta());
        assertEquals("a", empty.title());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("decode binds nested JsonArray members, empty and non-empty, before other fields")
    void decodeBindsNestedJsonArray(JsonProfileCodec profile) {
        Pair empty = profile.decode("{\"a\":[]}", Pair.class);
        assertEquals(new JsonArray(), empty.a());
        assertNull(empty.m());

        Pair both = profile.decode("{\"a\":[1],\"m\":{}}", Pair.class);
        assertEquals(new JsonArray().add(1), both.a());
        assertEquals(new JsonObject(), both.m());

        Pair reversed = profile.decode(Buffer.buffer("{\"m\":{\"k\":[1,{\"x\":2}]},\"a\":[{}]}"), Pair.class);
        assertEquals(new JsonArray().add(new JsonObject()), reversed.a());
        assertEquals(new JsonObject().put("k", new JsonArray().add(1).add(new JsonObject().put("x", 2))), reversed.m());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("decode binds JsonObject elements of a collection member followed by another field")
    void decodeBindsJsonObjectCollectionElements(JsonProfileCodec profile) {
        Batch batch = profile.decode("{\"items\":[{\"a\":1},{}],\"tail\":\"t\"}", Batch.class);
        assertEquals(List.of(new JsonObject().put("a", 1), new JsonObject()), batch.items());
        assertEquals("t", batch.tail());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("an explicit null member still binds as null")
    void nullMemberBindsAsNull(JsonProfileCodec profile) {
        Note note = profile.decode("{\"title\":\"a\",\"meta\":null}", Note.class);
        assertNull(note.meta());
        Pair pair = profile.decode("{\"a\":null,\"m\":null}", Pair.class);
        assertNull(pair.a());
        assertNull(pair.m());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("a wrong shape for a nested member still fails")
    void wrongShapeStillFails(JsonProfileCodec profile) {
        assertThrows(JsonCodecException.class, () -> profile.decode("{\"meta\":[1],\"title\":\"a\"}", Note.class));
        assertThrows(JsonCodecException.class, () -> profile.decode("{\"a\":{\"k\":1},\"m\":{}}", Pair.class));
        assertThrows(JsonCodecException.class, () -> profile.decode("{\"meta\":\"text\"}", Note.class));
        assertThrows(JsonCodecException.class, () -> profile.decode("{\"a\":1}", Pair.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("text after the whole document is still rejected")
    void trailingTokenAfterRootStillFails(JsonProfileCodec profile) {
        assertThrows(
                JsonCodecException.class, () -> profile.decode("{\"title\":\"a\",\"meta\":{\"k\":1}} {}", Note.class));
        assertThrows(JsonCodecException.class, () -> profile.decode("{\"a\":[1]} x", Pair.class));
        assertThrows(JsonCodecException.class, () -> profile.decode("{\"k\":1} {}", JsonObject.class));
        assertThrows(JsonCodecException.class, () -> profile.decode("[1] []", JsonArray.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("root-level JsonObject and JsonArray still decode")
    void rootLevelStillDecodes(JsonProfileCodec profile) {
        assertEquals(new JsonObject().put("k", 1), profile.decode("{\"k\":1}", JsonObject.class));
        assertEquals(new JsonObject(), profile.decode("{}", JsonObject.class));
        assertEquals(new JsonArray().add(1), profile.decode("[1]", JsonArray.class));
        assertEquals(new JsonArray(), profile.decode("[]", JsonArray.class));
        assertNull(profile.decode("null", JsonObject.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("serialization of nested members is unchanged and round-trips")
    void serializationRoundTrips(JsonProfileCodec profile) {
        Note note = new Note("a", new JsonObject().put("k", 1).put("list", new JsonArray().add("x")));
        String json = profile.encodeToString(note);
        assertEquals("{\"title\":\"a\",\"meta\":{\"k\":1,\"list\":[\"x\"]}}", json);
        assertEquals(note, profile.decode(json, Note.class));
    }

    // --- profile mapper and value conversion ---

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("the profile mapper's readValue binds nested members")
    void mapperReadValueBindsNested(JsonProfileCodec profile) throws JsonProcessingException {
        ObjectMapper mapper = Jackson2JsonProfileCodec.objectMapper(profile);
        Note note = mapper.readValue("{\"title\":\"a\",\"meta\":{\"k\":1}}", Note.class);
        assertEquals(new JsonObject().put("k", 1), note.meta());
        Pair pair = mapper.readValue("{\"a\":[1],\"m\":{}}", Pair.class);
        assertEquals(new JsonArray().add(1), pair.a());
        assertEquals(new JsonObject(), pair.m());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    @DisplayName("convert and convertValue bind nested members from a map")
    void convertBindsNested(JsonProfileCodec profile) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("meta", Map.of("k", 1));
        source.put("title", "a");
        Note converted = profile.convert(source, Note.class);
        assertEquals(new JsonObject().put("k", 1), converted.meta());
        assertEquals("a", converted.title());

        Map<String, Object> pairSource = new LinkedHashMap<>();
        pairSource.put("a", List.of(1));
        pairSource.put("m", Map.of());
        Pair pair = Jackson2JsonProfileCodec.objectMapper(profile).convertValue(pairSource, Pair.class);
        assertEquals(new JsonArray().add(1), pair.a());
        assertEquals(new JsonObject(), pair.m());
    }

    // --- number handling ---

    @Test
    @DisplayName("a nested decimal binds as BigDecimal under vertique and vertique-strict and as double under system")
    void nestedDecimalFollowsProfileNumberPolicy() {
        String json = "{\"meta\":{\"d\":1.5},\"title\":\"a\"}";
        assertInstanceOf(
                BigDecimal.class,
                new VertiqueJsonProfileCodec()
                        .<Note>decode(json, Note.class)
                        .meta()
                        .getValue("d"));
        assertInstanceOf(
                Double.class,
                new SystemJsonProfileCodec()
                        .<Note>decode(json, Note.class)
                        .meta()
                        .getValue("d"));
        assertInstanceOf(
                BigDecimal.class,
                new VertiqueStrictJsonProfileCodec()
                        .<Note>decode(json, Note.class)
                        .meta()
                        .getValue("d"));
    }

    // --- mappers built from the recipe or the helper module ---

    @Test
    @DisplayName("a mapper carrying only VertxJsonSupport.module() and FAIL_ON_TRAILING_TOKENS binds nested members")
    void helperModuleAloneBindsNested() throws JsonProcessingException {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(VertxJsonSupport.module())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        Note note = mapper.readValue("{\"meta\":{\"k\":1},\"title\":\"a\"}", Note.class);
        assertEquals(new JsonObject().put("k", 1), note.meta());
        Pair pair = mapper.readValue("{\"a\":[1],\"m\":{}}", Pair.class);
        assertEquals(new JsonArray().add(1), pair.a());
    }

    @Test
    @DisplayName("nested members still bind after the baseline recipe is applied twice or to a built-in copy")
    void reappliedRecipeStillBindsNested() throws JsonProcessingException {
        ObjectMapper twice = JacksonDefaults.applySystem(JacksonDefaults.applySystem(new ObjectMapper()));
        assertEquals(
                new JsonObject().put("k", 1),
                twice.readValue("{\"meta\":{\"k\":1},\"title\":\"a\"}", Note.class)
                        .meta());

        ObjectMapper builtIn = Jackson2JsonProfileCodec.objectMapper(new VertiqueJsonProfileCodec());
        ObjectMapper reseeded = JacksonDefaults.applySystem(builtIn.copy());
        assertEquals(
                new JsonArray().add(1),
                reseeded.readValue("{\"a\":[1],\"m\":{}}", Pair.class).a());

        ObjectMapper preRegistered = new ObjectMapper().registerModule(new io.vertx.core.json.jackson.VertxModule());
        JacksonDefaults.applySystem(preRegistered);
        assertEquals(
                new JsonObject(),
                preRegistered
                        .readValue("{\"meta\":{},\"title\":\"a\"}", Note.class)
                        .meta());
    }

    @Test
    @DisplayName("an application profile built from the sanctioned seed binds nested members through the codec")
    void applicationProfileFromSeedBindsNested() {
        JsonProfileCodec app = Jackson2JsonProfiles.of(
                dev.vertique.core.json.JsonProfileId.of("app"), JacksonDefaults.applySystem(new ObjectMapper()));
        Note note = app.decode("{\"title\":\"a\",\"meta\":{\"k\":1}}", Note.class);
        assertEquals(new JsonObject().put("k", 1), note.meta());
    }
}
