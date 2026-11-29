// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json.schema;

import static dev.vertique.json.schema.SchemaAssertions.assertCanonicalForm;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonSchemaTypeOverride;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.Jackson2JsonProfiles;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.json.schema.Draft;
import io.vertx.json.schema.JsonSchema;
import io.vertx.json.schema.JsonSchemaOptions;
import io.vertx.json.schema.Validator;
import java.io.IOException;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * How both schema directions describe Vert.x's {@code JsonObject} and {@code JsonArray}: as the
 * plain {@code Map<String, Object>} and {@code List<Object>} they serialize as, at the root and as a
 * member, with a profile's schema-type override still winning and every other opaque type still
 * described as any JSON value.
 *
 * <p>Every document is generated under the registry's built-in {@code vertique} profile unless a test
 * builds its own, and members are compared with the members of a {@code Map} and a {@code List} on
 * the same record, so the shapes are equal by comparison rather than by a copied literal.
 */
class VertxJsonWrapperSchemaTest {

    /** The member kinds of the proofs: the two wrappers and the two plain containers they stand for. */
    record View(JsonObject o, JsonArray a, Map<String, Object> m, List<Object> l) {}

    /** A member holding the {@code Buffer} wrapper, which stays any JSON value. */
    record HoldsBuffer(Buffer b) {}

    /** An opaque type: a module-registered plain deserializer, no bean properties. */
    static final class HandMadeOpaque {
        final String raw;

        HandMadeOpaque(String raw) {
            this.raw = raw;
        }
    }

    static final class HandMadeOpaqueDeserializer extends StdDeserializer<HandMadeOpaque> {
        HandMadeOpaqueDeserializer() {
            super(HandMadeOpaque.class);
        }

        @Override
        public HandMadeOpaque deserialize(
                com.fasterxml.jackson.core.JsonParser parser,
                com.fasterxml.jackson.databind.DeserializationContext ctxt)
                throws IOException {
            return new HandMadeOpaque(parser.getValueAsString());
        }
    }

    /** A record holding the hand-made opaque type as a member. */
    record HoldsHandMadeOpaque(HandMadeOpaque h) {}

    private static final Type MAP_OF_STRING_TO_OBJECT = new TypeReference<Map<String, Object>>() {}.getType();

    private static final Type LIST_OF_OBJECT = new TypeReference<List<Object>>() {}.getType();

    private static final JsonSchemaOptions VALIDATOR_OPTIONS =
            new JsonSchemaOptions().setDraft(Draft.DRAFT202012).setBaseUri("https://vertique.local/");

    private static JsonProfileCodec vertiqueProfile() {
        return new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of("vertique"));
    }

    private static String output(JsonProfileCodec profile, Type type) {
        return AnnotationJsonSchemaGenerator.forOutputProfile(profile).generateCanonical(type);
    }

    private static String input(JsonProfileCodec profile, Type type) {
        return AnnotationJsonSchemaGenerator.forInputProfile(profile).generateCanonical(type);
    }

    /**
     * Follows a local {@code #/$defs/...} reference, so a member compares by its schema whether the
     * generator inlined it or shared it through the definitions.
     */
    private static JsonNode resolve(JsonNode document, JsonNode node) {
        JsonNode current = node;
        while (current.has("$ref")) {
            String ref = current.get("$ref").asText();
            assertTrue(ref.startsWith("#/"), () -> "only a local reference is followed: " + ref);
            JsonNode target = document.at(ref.substring(1));
            assertFalse(target.isMissingNode(), () -> "the reference " + ref + " resolves in " + document);
            current = target;
        }
        return current;
    }

    private static JsonNode member(JsonNode document, String name) {
        JsonNode node = document.path("properties").path(name);
        assertFalse(node.isMissingNode(), () -> "the document describes member " + name + ": " + document);
        return resolve(document, node);
    }

    private static boolean valid(Validator validator, String body) {
        return Boolean.TRUE.equals(validator.validate(new JsonObject(body)).getValid());
    }

    @Test
    @DisplayName("The output direction describes JsonObject as a Map<String,Object> and JsonArray as a List<Object>")
    void outputDescribesWrappersAsMapAndList() {
        // Given: the vertique profile and the record View with wrapper and plain container members
        JsonProfileCodec profile = vertiqueProfile();

        // When: the output direction describes View, and each wrapper as a root
        JsonNode view = assertCanonicalForm(output(profile, View.class));
        String rootObject = output(profile, JsonObject.class);
        String rootArray = output(profile, JsonArray.class);

        // Then: each wrapper member has exactly the schema of its plain member, with no bean property such as
        // map or list, and each wrapper root has the schema of its plain container root
        assertAll(
                "the output schemas",
                () -> assertEquals(member(view, "m"), member(view, "o"), "o has the schema of m"),
                () -> assertFalse(member(view, "o").has("properties"), "o carries no bean property such as map"),
                () -> assertEquals(member(view, "l"), member(view, "a"), "a has the schema of l"),
                () -> assertFalse(member(view, "a").has("properties"), "a carries no bean property such as list"),
                () -> assertEquals(
                        output(profile, MAP_OF_STRING_TO_OBJECT),
                        rootObject,
                        "root JsonObject is a Map<String,Object>"),
                () -> assertEquals(output(profile, LIST_OF_OBJECT), rootArray, "root JsonArray is a List<Object>"));
    }

    @Test
    @DisplayName("The input direction describes JsonObject as a Map<String,Object> and JsonArray as a List<Object>")
    void inputDescribesWrappersAsMapAndList() {
        // Given: the vertique profile and the record View with wrapper and plain container members
        JsonProfileCodec profile = vertiqueProfile();

        // When: the input direction describes View, and each wrapper as a root
        JsonNode view = assertCanonicalForm(input(profile, View.class));
        String rootObject = input(profile, JsonObject.class);
        String rootArray = input(profile, JsonArray.class);

        // Then: the wrapper members are the object and the array schema, equal to those of the plain members,
        // and each wrapper root has the schema of its plain container root
        assertAll(
                "the input schemas",
                () -> assertEquals("{\"type\":\"object\"}", member(view, "o").toString(), "o is an object"),
                () -> assertEquals(
                        "{\"items\":{},\"type\":\"array\"}", member(view, "a").toString(), "a is an array of anything"),
                () -> assertEquals(member(view, "m"), member(view, "o"), "o has the schema of m"),
                () -> assertEquals(member(view, "l"), member(view, "a"), "a has the schema of l"),
                () -> assertEquals(
                        input(profile, MAP_OF_STRING_TO_OBJECT), rootObject, "root JsonObject is a Map<String,Object>"),
                () -> assertEquals(input(profile, LIST_OF_OBJECT), rootArray, "root JsonArray is a List<Object>"));
    }

    @Test
    @DisplayName("The input schema accepts an object and an array and refuses null and the wrong shape")
    void inputSchemaRefusesNullAndWrongShapes() {
        // Given: the validator of View's input schema under the vertique profile
        Validator validator = Validator.create(
                JsonSchema.of(new JsonObject(input(vertiqueProfile(), View.class))), VALIDATOR_OPTIONS);

        // When / Then: the object and the array validate, and null and the wrong shape do not
        assertAll(
                "the bodies",
                () -> assertTrue(valid(validator, "{\"o\":{}}"), "{\"o\":{}} is valid"),
                () -> assertTrue(valid(validator, "{\"a\":[]}"), "{\"a\":[]} is valid"),
                () -> assertFalse(valid(validator, "{\"o\":null}"), "{\"o\":null} is invalid"),
                () -> assertFalse(valid(validator, "{\"a\":null}"), "{\"a\":null} is invalid"),
                () -> assertFalse(valid(validator, "{\"o\":[1]}"), "{\"o\":[1]} is invalid"),
                () -> assertFalse(valid(validator, "{\"a\":{}}"), "{\"a\":{}} is invalid"));
    }

    @Test
    @DisplayName("A profile's schema-type override for a wrapper wins, in its own direction")
    void profileOverrideWinsForAWrapper() {
        // Given: one profile per direction, each overriding JsonObject and JsonArray with its own marker
        String objectMarker = "wrapper-object-marker";
        String arrayMarker = "wrapper-array-marker";
        JsonProfileCodec outputProfile = HardeningFixtures.profile(
                "wrapper-output",
                List.of(
                        JsonSchemaTypeOverride.output(JsonObject.class, HardeningFixtures.markerFragment(objectMarker)),
                        JsonSchemaTypeOverride.output(JsonArray.class, HardeningFixtures.markerFragment(arrayMarker))));
        JsonProfileCodec inputProfile = HardeningFixtures.profile(
                "wrapper-input",
                List.of(
                        JsonSchemaTypeOverride.input(JsonObject.class, HardeningFixtures.markerFragment(objectMarker)),
                        JsonSchemaTypeOverride.input(JsonArray.class, HardeningFixtures.markerFragment(arrayMarker))));
        JsonProfileCodec bothProfile = HardeningFixtures.profile(
                "wrapper-both",
                List.of(
                        JsonSchemaTypeOverride.both(JsonObject.class, HardeningFixtures.markerFragment(objectMarker)),
                        JsonSchemaTypeOverride.both(JsonArray.class, HardeningFixtures.markerFragment(arrayMarker))));

        // When: each direction describes View under each profile
        String outputUnderOutput = output(outputProfile, View.class);
        String inputUnderInput = input(inputProfile, View.class);
        String outputUnderBoth = output(bothProfile, View.class);
        String inputUnderBoth = input(bothProfile, View.class);
        String inputUnderOutput = input(outputProfile, View.class);
        String outputUnderInput = output(inputProfile, View.class);

        // Then: a declared direction carries both fragments, and the other direction carries neither
        assertAll(
                "the declared directions",
                () -> assertTrue(
                        outputUnderOutput.contains(objectMarker) && outputUnderOutput.contains(arrayMarker),
                        () -> "OUTPUT override in the output direction: " + outputUnderOutput),
                () -> assertTrue(
                        inputUnderInput.contains(objectMarker) && inputUnderInput.contains(arrayMarker),
                        () -> "INPUT override in the input direction: " + inputUnderInput),
                () -> assertTrue(
                        outputUnderBoth.contains(objectMarker) && outputUnderBoth.contains(arrayMarker),
                        () -> "BOTH override in the output direction: " + outputUnderBoth),
                () -> assertTrue(
                        inputUnderBoth.contains(objectMarker) && inputUnderBoth.contains(arrayMarker),
                        () -> "BOTH override in the input direction: " + inputUnderBoth));
        assertAll(
                "the other direction",
                () -> assertFalse(
                        inputUnderOutput.contains(objectMarker) || inputUnderOutput.contains(arrayMarker),
                        () -> "OUTPUT override must not reach the input direction: " + inputUnderOutput),
                () -> assertFalse(
                        outputUnderInput.contains(objectMarker) || outputUnderInput.contains(arrayMarker),
                        () -> "INPUT override must not reach the output direction: " + outputUnderInput));
    }

    @Test
    @DisplayName("Buffer and a hand-made opaque type are still described as any JSON value")
    void otherOpaqueTypesStillAcceptAnyValue() {
        // Given: a profile whose mapper registers a plain deserializer for the hand-made opaque type
        ObjectMapper mapper = new ObjectMapper();
        SimpleModule module = new SimpleModule("hand-made-opaque");
        module.addDeserializer(HandMadeOpaque.class, new HandMadeOpaqueDeserializer());
        mapper.registerModule(module);
        JsonProfileCodec opaqueProfile = Jackson2JsonProfiles.of(JsonProfileId.of("hand-made-opaque"), mapper);

        // When: the input direction describes a record holding each type
        JsonNode buffer = assertCanonicalForm(input(vertiqueProfile(), HoldsBuffer.class));
        JsonNode opaque = assertCanonicalForm(input(opaqueProfile, HoldsHandMadeOpaque.class));

        // Then: each member is the empty schema, which accepts any JSON value
        assertAll(
                "the members",
                () -> assertEquals("{}", buffer.path("properties").path("b").toString(), "Buffer member"),
                () -> assertEquals("{}", opaque.path("properties").path("h").toString(), "hand-made opaque member"));
    }
}
