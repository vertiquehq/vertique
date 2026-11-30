// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.openapi;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import dev.vertique.json.DecimalString;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContextImpl;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.jackson.ModelResolver;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.jaxrs2.Reader;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.vertx.core.Future;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests for {@link BigDecimalModelConverter}: it publishes the decimal string schema only for
 * a {@link BigDecimal} that a schema property annotated with {@link DecimalString} holds, at one
 * container level, and leaves every other value (unannotated, nested, body parameter, return
 * value, {@code Future<BigDecimal>}) to the next converter.
 */
class BigDecimalModelConverterTest {

    private static final String SHAPES_RESOURCE = "/decimal-string/shapes.json";
    private static final java.nio.file.Path SHAPES_ORIGINAL =
            java.nio.file.Path.of("../../vertique-json/src/test/resources/decimal-string/shapes.json");

    // --- Fixtures ---

    /** One model mixing annotated and unannotated decimals at every supported position. */
    record MixedModel(
            @DecimalString BigDecimal a,
            BigDecimal b,
            @DecimalString Optional<BigDecimal> c,
            Optional<BigDecimal> d,
            @DecimalString Map<String, BigDecimal> e,
            @DecimalString List<BigDecimal> list,
            @DecimalString BigDecimal[] array,
            List<BigDecimal> plainList,
            @DecimalString List<List<BigDecimal>> nested) {}

    enum Kind {
        ONE
    }

    /** A subclass with a fixed element type, which the shape table refuses. */
    static class Prices extends ArrayList<BigDecimal> {}

    /**
     * One annotated public field per entry of the shared shape table, named by the entry id with
     * hyphens removed and the next letter upper-cased.
     */
    public static class Shapes<T> {
        @DecimalString
        public BigDecimal bigdecimal;

        @DecimalString
        public Optional<BigDecimal> optional;

        @DecimalString
        public List<BigDecimal> list;

        @DecimalString
        public ArrayList<BigDecimal> arraylist;

        @DecimalString
        public Set<BigDecimal> set;

        @DecimalString
        public SortedSet<BigDecimal> sortedset;

        @DecimalString
        public Collection<BigDecimal> collection;

        @DecimalString
        public Deque<BigDecimal> deque;

        @DecimalString
        public Map<String, BigDecimal> mapStringKey;

        @DecimalString
        public Map<BigDecimal, BigDecimal> mapDecimalKey;

        @DecimalString
        public TreeMap<String, BigDecimal> treemap;

        @DecimalString
        public EnumMap<Kind, BigDecimal> enummap;

        @DecimalString
        public BigDecimal[] array;

        @DecimalString
        @SuppressWarnings("rawtypes")
        public List rawList;

        @DecimalString
        public List<? extends BigDecimal> wildcardList;

        @DecimalString
        public Prices listSubclass;

        @DecimalString
        public T typeVariable;

        @DecimalString
        public List<List<BigDecimal>> nestedList;

        @DecimalString
        public BigDecimal[][] nestedArray;

        @DecimalString
        public Optional<List<BigDecimal>> optionalList;

        @DecimalString
        public Map<String, List<BigDecimal>> mapOfList;

        @DecimalString
        public Map<BigDecimal, String> mapStringValues;

        @DecimalString
        public String string;

        @DecimalString
        public Integer integer;

        @DecimalString
        public List<String> listString;
    }

    /** Same shapes of annotation, but a look-alike annotation from another package. */
    @Retention(RetentionPolicy.RUNTIME)
    @interface LookAlike {}

    record LookAlikeModel(@LookAlike BigDecimal amount) {}

    @Path("/dec")
    public static class DecimalResource {
        @POST
        @Path("/body")
        @Consumes("application/json")
        @Produces("application/json")
        public BigDecimal echo(BigDecimal body) {
            return body;
        }

        @POST
        @Path("/annotated-body")
        @Consumes("application/json")
        @Produces("application/json")
        public String annotatedBody(@DecimalString BigDecimal body) {
            return "";
        }

        @GET
        @Path("/future")
        @Produces("application/json")
        public Future<BigDecimal> future() {
            return Future.succeededFuture();
        }

        @GET
        @Path("/model")
        @Produces("application/json")
        public MixedModel model() {
            return null;
        }
    }

    private static List<ModelConverter> chain(boolean decimalFirst) {
        return decimalFirst
                ? List.of(
                        new ScalarOptionalModelConverter(),
                        new BigDecimalModelConverter(),
                        new FutureModelConverter(),
                        new ModelResolver(Json.mapper()))
                : List.of(
                        new FutureModelConverter(),
                        new ScalarOptionalModelConverter(),
                        new BigDecimalModelConverter(),
                        new ModelResolver(Json.mapper()));
    }

    // --- Direct resolve() behavior ---

    @Test
    @DisplayName("resolve() maps an annotated schema-property BigDecimal to the decimal string schema")
    void annotatedSchemaPropertyBigDecimal_resolvesToDecimalString() throws Exception {
        AnnotatedType type = new AnnotatedType()
                .type(BigDecimal.class)
                .schemaProperty(true)
                .ctxAnnotations(annotationsOf(MixedModel.class, "a"));
        Iterator<ModelConverter> emptyChain = Collections.emptyIterator();

        Schema<?> result = new BigDecimalModelConverter().resolve(type, null, emptyChain);

        assertDecimalStringSchema(result, "annotated BigDecimal");
    }

    @Test
    @DisplayName("resolve() delegates an unannotated BigDecimal to the next converter")
    void unannotatedBigDecimal_delegatesToChain() {
        Schema<?> marker = new Schema<>();
        CapturingModelConverter next = new CapturingModelConverter(marker);
        AnnotatedType type = new AnnotatedType().type(BigDecimal.class).schemaProperty(true);

        Schema<?> result = new BigDecimalModelConverter()
                .resolve(type, null, List.<ModelConverter>of(next).iterator());

        assertSame(marker, result);
        assertSame(type, next.capturedType);
    }

    @Test
    @DisplayName("resolve() delegates an annotated BigDecimal that is not a schema property (body parameter)")
    void annotatedNonPropertyBigDecimal_delegatesToChain() throws Exception {
        Schema<?> marker = new Schema<>();
        CapturingModelConverter next = new CapturingModelConverter(marker);
        AnnotatedType type = new AnnotatedType()
                .type(BigDecimal.class)
                .schemaProperty(false)
                .ctxAnnotations(annotationsOf(MixedModel.class, "a"));

        Schema<?> result = new BigDecimalModelConverter()
                .resolve(type, null, List.<ModelConverter>of(next).iterator());

        assertSame(marker, result);
        assertSame(type, next.capturedType);
    }

    @Test
    @DisplayName("resolve() delegates a BigDecimal[] container call to the next converter, so an array stays an array")
    void annotatedArrayContainerCall_delegatesToChain() throws Exception {
        Schema<?> marker = new Schema<>();
        CapturingModelConverter next = new CapturingModelConverter(marker);
        AnnotatedType type = new AnnotatedType()
                .type(BigDecimal[].class)
                .schemaProperty(true)
                .ctxAnnotations(annotationsOf(MixedModel.class, "array"));

        Schema<?> result = new BigDecimalModelConverter()
                .resolve(type, null, List.<ModelConverter>of(next).iterator());

        assertSame(marker, result);
        assertSame(type, next.capturedType);
    }

    @Test
    @DisplayName("resolve() passes non-BigDecimal types through to the next converter unchanged")
    void nonBigDecimalType_delegatesToChain() {
        Schema<?> marker = new Schema<>();
        CapturingModelConverter next = new CapturingModelConverter(marker);
        AnnotatedType type = new AnnotatedType().type(String.class);

        Schema<?> result = new BigDecimalModelConverter()
                .resolve(type, null, List.<ModelConverter>of(next).iterator());

        assertSame(marker, result);
        assertSame(type, next.capturedType);
    }

    @Test
    @DisplayName("resolve() returns null instead of throwing when last in an empty chain for a non-BigDecimal type")
    void lastInChain_nonBigDecimal_returnsNull() {
        AnnotatedType type = new AnnotatedType().type(String.class);

        Schema<?> result = new BigDecimalModelConverter().resolve(type, null, Collections.emptyIterator());

        assertNull(result);
    }

    @Test
    @DisplayName("resolve() on a Map<BigDecimal, ?> passes through to the next converter (keys are not bounded)")
    void mapOfBigDecimalKeys_delegatesToChainUnchanged() {
        Schema<?> marker = new Schema<>();
        CapturingModelConverter next = new CapturingModelConverter(marker);
        JavaType mapType = Json.mapper().getTypeFactory().constructMapType(Map.class, BigDecimal.class, String.class);
        AnnotatedType type = new AnnotatedType().type(mapType);

        Schema<?> result = new BigDecimalModelConverter()
                .resolve(type, null, List.<ModelConverter>of(next).iterator());

        assertSame(marker, result);
        assertSame(type, next.capturedType);
    }

    // --- Mixed model through the full chain ---

    @ParameterizedTest(name = "decimal converter first = {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("annotated BigDecimal, Optional, List, array and Map value properties are decimal strings")
    void annotatedProperties_areDecimalStrings(boolean decimalFirst) {
        Schema<?> model = resolveModel(MixedModel.class, chain(decimalFirst));

        assertDecimalStringSchema(property(model, "a"), "a");
        assertDecimalStringSchema(property(model, "c"), "c (Optional)");
        Schema<?> e = property(model, "e");
        assertEquals("object", e.getType());
        assertDecimalStringSchema((Schema<?>) e.getAdditionalProperties(), "e value");
        Schema<?> list = property(model, "list");
        assertEquals("array", list.getType());
        assertDecimalStringSchema(list.getItems(), "list item");
        Schema<?> array = property(model, "array");
        assertEquals("array", array.getType(), "a BigDecimal[] must stay an array");
        assertDecimalStringSchema(array.getItems(), "array item");
    }

    @ParameterizedTest(name = "decimal converter first = {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("unannotated BigDecimal and Optional<BigDecimal> properties are numbers beside annotated ones")
    void unannotatedProperties_areNumbers(boolean decimalFirst) {
        Schema<?> model = resolveModel(MixedModel.class, chain(decimalFirst));

        assertNumberSchema(property(model, "b"), "b");
        assertNumberSchema(property(model, "d"), "d (Optional)");
        Schema<?> plainList = property(model, "plainList");
        assertEquals("array", plainList.getType());
        assertNumberSchema(plainList.getItems(), "plainList item");
    }

    @ParameterizedTest(name = "decimal converter first = {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("an annotated nested container is left to the next converter and publishes no strings")
    void nestedContainerProperty_isLeftToNextConverter(boolean decimalFirst) {
        Schema<?> model = resolveModel(MixedModel.class, chain(decimalFirst));

        JsonNode nested = Json.mapper().valueToTree(property(model, "nested"));

        assertFalse(
                contains(nested, "format", "decimal"), "nested container must publish no decimal format: " + nested);
        assertFalse(contains(nested, "type", "string"), "nested container must publish no strings: " + nested);
    }

    @Test
    @DisplayName("a look-alike annotation with another fully qualified name is not honoured")
    void lookAlikeAnnotation_isNotHonoured() {
        Schema<?> model = resolveModel(LookAlikeModel.class, chain(true));

        assertNumberSchema(property(model, "amount"), "amount");
    }

    // --- Resource through the swagger reader ---

    @ParameterizedTest(name = "decimal converter registered first = {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("one build: annotated decimals are strings; body, return, Future and unannotated ones are numbers")
    void resourceBuild_publishesOnlyAnnotatedDecimalsAsStrings(boolean decimalRegisteredFirst) {
        BigDecimalModelConverter decimal = new BigDecimalModelConverter();
        FutureModelConverter future = new FutureModelConverter();
        ModelConverters registry = ModelConverters.getInstance();
        if (decimalRegisteredFirst) {
            registry.addConverter(decimal);
            registry.addConverter(future);
        } else {
            registry.addConverter(future);
            registry.addConverter(decimal);
        }
        try {
            OpenAPI openApi = new Reader(new OpenAPI()).read(Set.of(DecimalResource.class));

            Schema<?> model = openApi.getComponents().getSchemas().get("MixedModel");
            assertNotNull(model, "MixedModel must be a component schema");
            assertDecimalStringSchema(property(model, "a"), "a");
            assertDecimalStringSchema(property(model, "c"), "c");
            assertDecimalStringSchema((Schema<?>) property(model, "e").getAdditionalProperties(), "e value");
            assertNumberSchema(property(model, "b"), "b");
            assertNumberSchema(property(model, "d"), "d");

            Operation body = openApi.getPaths().get("/dec/body").getPost();
            assertNumberSchema(
                    body.getRequestBody()
                            .getContent()
                            .values()
                            .iterator()
                            .next()
                            .getSchema(),
                    "body parameter");
            assertNumberSchema(responseSchema(body), "return value");
            Operation annotatedBody =
                    openApi.getPaths().get("/dec/annotated-body").getPost();
            assertNumberSchema(
                    annotatedBody
                            .getRequestBody()
                            .getContent()
                            .values()
                            .iterator()
                            .next()
                            .getSchema(),
                    "annotated body parameter");
            assertNumberSchema(
                    responseSchema(openApi.getPaths().get("/dec/future").getGet()), "Future<BigDecimal> content");
        } finally {
            registry.removeConverter(decimal);
            registry.removeConverter(future);
        }
    }

    // --- Shared shape table ---

    @Test
    @DisplayName("the plugin's shape table is a byte-for-byte copy of the vertique-json table")
    void shapeTable_isByteEqualToOriginal() throws IOException {
        byte[] original = Files.readAllBytes(SHAPES_ORIGINAL);
        byte[] copy;
        try (InputStream in = BigDecimalModelConverterTest.class.getResourceAsStream(SHAPES_RESOURCE)) {
            assertNotNull(in, "the copied table must be on the test classpath");
            copy = in.readAllBytes();
        }

        assertArrayEquals(original, copy);
    }

    @Test
    @DisplayName("the Shapes fixture has exactly one property per entry of the shape table")
    void shapesFixture_coversEveryTableEntry() throws IOException {
        List<String> ids = new ArrayList<>();
        for (JsonNode entry : shapeTable()) {
            ids.add(fieldName(entry.get("id").asText()));
        }
        List<String> fields = new ArrayList<>();
        for (var field : Shapes.class.getFields()) {
            fields.add(field.getName());
        }
        assertEquals(ids.stream().sorted().toList(), fields.stream().sorted().toList());
    }

    static Stream<Arguments> shapeEntries() throws IOException {
        List<Arguments> arguments = new ArrayList<>();
        for (JsonNode entry : shapeTable()) {
            arguments.add(Arguments.of(
                    entry.get("id").asText(),
                    entry.get("type").asText(),
                    entry.get("accepted").asBoolean()));
        }
        return arguments.stream();
    }

    @ParameterizedTest(name = "{0}: {1} accepted={2}")
    @MethodSource("shapeEntries")
    @DisplayName("every shape-table entry publishes decimal strings when accepted and none when rejected")
    void shapeTableEntry_publishesStringsOnlyWhenAccepted(String id, String typeText, boolean accepted) {
        Schema<?> shapes = resolveModel(Shapes.class, chain(true));
        Schema<?> property = property(shapes, fieldName(id));
        JsonNode tree = Json.mapper().valueToTree(property);

        if (accepted) {
            Schema<?> leaf = leafOf(property);
            assertDecimalStringSchema(leaf, id);
            if (leaf != property) {
                assertNotEquals("string", property.getType(), id + ": the container must stay a container");
            }
        } else if (BUILD_TIME_INDISTINGUISHABLE.contains(id)) {
            // Swagger resolves the wildcard and unwraps the Optional before any converter runs, so these two misplaced
            // shapes reach the converter as a plain List<BigDecimal>. The runtime serializer and the runtime schema
            // generator still refuse them, so a misplaced annotation fails the application there.
            assertDecimalStringSchema(leafOf(property), id);
        } else {
            assertFalse(contains(tree, "format", "decimal"), id + " must publish no decimal format: " + tree);
            if (typeText.contains("BigDecimal") && !"Map<BigDecimal, String>".equals(typeText)) {
                assertFalse(contains(tree, "type", "string"), id + " must publish no strings: " + tree);
            }
        }
    }

    /** Rejected table entries that swagger erases to an accepted shape before any converter sees them. */
    private static final java.util.Set<String> BUILD_TIME_INDISTINGUISHABLE =
            java.util.Set.of("wildcard-list", "optional-list");

    // --- Helpers ---

    private static JsonNode shapeTable() throws IOException {
        try (InputStream in = BigDecimalModelConverterTest.class.getResourceAsStream(SHAPES_RESOURCE)) {
            assertNotNull(in, "the copied table must be on the test classpath");
            return Json.mapper().readTree(in);
        }
    }

    private static String fieldName(String id) {
        StringBuilder out = new StringBuilder();
        boolean upper = false;
        for (char c : id.toCharArray()) {
            if (c == '-') {
                upper = true;
            } else {
                out.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return out.toString();
    }

    private static Annotation[] annotationsOf(Class<?> owner, String component) throws Exception {
        return owner.getDeclaredField(component).getAnnotations();
    }

    private static Schema<?> leafOf(Schema<?> schema) {
        if (schema.getItems() != null) {
            return schema.getItems();
        }
        if (schema.getAdditionalProperties() instanceof Schema<?> value) {
            return value;
        }
        return schema;
    }

    private static boolean contains(JsonNode node, String field, String value) {
        if (node.isObject()) {
            if (node.has(field) && value.equals(node.get(field).asText())) {
                return true;
            }
            for (JsonNode child : node) {
                if (contains(child, field, value)) {
                    return true;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                if (contains(child, field, value)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Schema<?> responseSchema(Operation operation) {
        var response = operation.getResponses().values().iterator().next();
        assertNotNull(response.getContent(), "the response must have content");
        return response.getContent().values().iterator().next().getSchema();
    }

    private static Schema<?> resolveModel(Class<?> type, List<ModelConverter> converters) {
        ModelConverterContextImpl context = new ModelConverterContextImpl(converters);
        Schema<?> resolved = context.resolve(new AnnotatedType().type(type));
        assertNotNull(resolved, type.getSimpleName() + " must resolve to a schema");
        String ref = resolved.get$ref();
        if (ref == null) {
            return resolved;
        }
        Schema<?> model = context.getDefinedModels().get(ref.substring(ref.lastIndexOf('/') + 1));
        assertNotNull(model, "defined models must contain the referenced model");
        return model;
    }

    private static Schema<?> property(Schema<?> owner, String name) {
        Map<String, Schema> properties = owner.getProperties();
        assertNotNull(properties, "schema must carry properties: " + owner);
        Schema<?> schema = properties.get(name);
        assertNotNull(schema, "property '" + name + "' must be present: " + properties.keySet());
        return schema;
    }

    private static void assertDecimalStringSchema(Schema<?> schema, String label) {
        assertNotNull(schema, label + " must have a schema");
        assertInstanceOf(StringSchema.class, schema, label + " must be a string schema: " + schema);
        assertEquals("string", schema.getType(), label);
        assertEquals("decimal", schema.getFormat(), label);
        assertEquals("^-?[0-9]+(\\.[0-9]+)?$", schema.getPattern(), label);
        assertEquals(Integer.valueOf(100), schema.getMaxLength(), label);
    }

    private static void assertNumberSchema(Schema<?> schema, String label) {
        assertNotNull(schema, label + " must have a schema");
        assertEquals("number", schema.getType(), label + " must be a number schema: " + schema);
        assertNull(schema.getPattern(), label + " must carry no decimal pattern");
        assertNotEquals("decimal", schema.getFormat(), label + " must not carry the decimal format");
        assertTrue(schema.getMaxLength() == null, label + " must carry no max length");
    }
}
