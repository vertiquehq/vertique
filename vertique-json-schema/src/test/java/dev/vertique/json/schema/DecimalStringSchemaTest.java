// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json.schema;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonSchemaFragment;
import dev.vertique.core.json.JsonSchemaTypeOverride;
import dev.vertique.json.DecimalString;
import dev.vertique.json.DefaultJsonProfileRegistry;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Verifies that the generator publishes every {@code BigDecimal} position of a {@link DecimalString}
 * property as the bounded decimal-string fragment in both directions, in the default mode and under the
 * built-in profiles; that a misplaced annotation fails with a bounded {@link JsonSchemaGenerationException};
 * that the annotation wins over an application profile's {@code BigDecimal} override at its own positions;
 * and that a root-level annotation has no effect. The shared case table {@code decimal-string/shapes.json}
 * drives the accepted and rejected shapes; it is a verbatim copy of the table in {@code vertique-json}.
 */
class DecimalStringSchemaTest {

    private static final String TABLE_RESOURCE = "/decimal-string/shapes.json";
    private static final Path ORIGINAL_TABLE =
            Path.of("../vertique-json/src/test/resources/decimal-string/shapes.json");
    private static final Path COPIED_TABLE = Path.of("src/test/resources/decimal-string/shapes.json");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String FRAGMENT_JSON =
            "{\"type\":\"string\",\"format\":\"decimal\",\"maxLength\":100,\"pattern\":\"^-?[0-9]+(\\\\.[0-9]+)?$\"}";
    /** An Optional position admits null, as an unannotated Optional does: the same fragment with type [string, null]. */
    private static final String NULLABLE_FRAGMENT_JSON =
            "{\"type\":[\"string\",\"null\"],\"format\":\"decimal\",\"maxLength\":100,\"pattern\":\"^-?[0-9]+(\\\\.[0-9]+)?$\"}";

    private static final String OVERRIDE_JSON = "{\"type\":\"string\",\"format\":\"money\"}";

    // --- Case-table holders: one annotated property named "amount" per entry ---

    public enum Kind {
        A,
        B
    }

    public static class Prices extends ArrayList<BigDecimal> {
        private static final long serialVersionUID = 1L;
    }

    public static class HBigDecimal {
        @DecimalString
        public BigDecimal amount;
    }

    public static class HOptional {
        @DecimalString
        public Optional<BigDecimal> amount;
    }

    public static class HList {
        @DecimalString
        public List<BigDecimal> amount;
    }

    public static class HArrayList {
        @DecimalString
        public ArrayList<BigDecimal> amount;
    }

    public static class HSet {
        @DecimalString
        public Set<BigDecimal> amount;
    }

    public static class HSortedSet {
        @DecimalString
        public SortedSet<BigDecimal> amount;
    }

    public static class HCollection {
        @DecimalString
        public Collection<BigDecimal> amount;
    }

    public static class HDeque {
        @DecimalString
        public Deque<BigDecimal> amount;
    }

    public static class HMapStringKey {
        @DecimalString
        public Map<String, BigDecimal> amount;
    }

    public static class HMapDecimalKey {
        @DecimalString
        public Map<BigDecimal, BigDecimal> amount;
    }

    public static class HTreeMap {
        @DecimalString
        public TreeMap<String, BigDecimal> amount;
    }

    public static class HEnumMap {
        @DecimalString
        public EnumMap<Kind, BigDecimal> amount;
    }

    public static class HArray {
        @DecimalString
        public BigDecimal[] amount;
    }

    @SuppressWarnings("rawtypes")
    public static class HRawList {
        @DecimalString
        public List amount;
    }

    public static class HWildcardList {
        @DecimalString
        public List<? extends BigDecimal> amount;
    }

    public static class HListSubclass {
        @DecimalString
        public Prices amount;
    }

    public static class HTypeVariable<T> {
        @DecimalString
        public T amount;
    }

    public static class HNestedList {
        @DecimalString
        public List<List<BigDecimal>> amount;
    }

    public static class HNestedArray {
        @DecimalString
        public BigDecimal[][] amount;
    }

    public static class HOptionalList {
        @DecimalString
        public Optional<List<BigDecimal>> amount;
    }

    public static class HMapOfList {
        @DecimalString
        public Map<String, List<BigDecimal>> amount;
    }

    public static class HMapStringValues {
        @DecimalString
        public Map<BigDecimal, String> amount;
    }

    public static class HString {
        @DecimalString
        public String amount;
    }

    public static class HInteger {
        @DecimalString
        public Integer amount;
    }

    public static class HListString {
        @DecimalString
        public List<String> amount;
    }

    private static final Map<String, Class<?>> HOLDERS = Map.ofEntries(
            Map.entry("bigdecimal", HBigDecimal.class),
            Map.entry("optional", HOptional.class),
            Map.entry("list", HList.class),
            Map.entry("arraylist", HArrayList.class),
            Map.entry("set", HSet.class),
            Map.entry("sortedset", HSortedSet.class),
            Map.entry("collection", HCollection.class),
            Map.entry("deque", HDeque.class),
            Map.entry("map-string-key", HMapStringKey.class),
            Map.entry("map-decimal-key", HMapDecimalKey.class),
            Map.entry("treemap", HTreeMap.class),
            Map.entry("enummap", HEnumMap.class),
            Map.entry("array", HArray.class),
            Map.entry("raw-list", HRawList.class),
            Map.entry("wildcard-list", HWildcardList.class),
            Map.entry("list-subclass", HListSubclass.class),
            Map.entry("type-variable", HTypeVariable.class),
            Map.entry("nested-list", HNestedList.class),
            Map.entry("nested-array", HNestedArray.class),
            Map.entry("optional-list", HOptionalList.class),
            Map.entry("map-of-list", HMapOfList.class),
            Map.entry("map-string-values", HMapStringValues.class),
            Map.entry("string", HString.class),
            Map.entry("integer", HInteger.class),
            Map.entry("list-string", HListString.class));

    /** Where, below the property schema, an accepted entry holds its {@code BigDecimal} position. */
    private static final Map<String, String> POSITIONS = Map.ofEntries(
            Map.entry("bigdecimal", ""),
            Map.entry("optional", ""),
            Map.entry("list", "/items"),
            Map.entry("arraylist", "/items"),
            Map.entry("set", "/items"),
            Map.entry("sortedset", "/items"),
            Map.entry("collection", "/items"),
            Map.entry("deque", "/items"),
            Map.entry("map-string-key", "/additionalProperties"),
            Map.entry("map-decimal-key", "/additionalProperties"),
            Map.entry("treemap", "/additionalProperties"),
            Map.entry("enummap", "/additionalProperties"),
            Map.entry("array", "/items"));

    record Shape(String id, String type, boolean accepted, String reason) {}

    // --- Fixtures for the constraint, override and root cases ---

    public static class Invoice {
        @DecimalString
        @Min(1)
        @Max(999)
        @DecimalMin("0.01")
        @DecimalMax("999.99")
        @Digits(integer = 3, fraction = 2)
        public BigDecimal total;

        @DecimalString
        public Optional<BigDecimal> tax;

        @DecimalString
        public List<BigDecimal> lines;

        @DecimalString
        public Map<BigDecimal, BigDecimal> byRate;

        @DecimalString
        public BigDecimal[] grid;

        public BigDecimal fee;
    }

    public static class WithOverride {
        @DecimalString
        public BigDecimal total;

        public BigDecimal fee;

        @DecimalString
        public Map<BigDecimal, BigDecimal> byRate;
    }

    public static class WithRootAnnotation {
        public BigDecimal fee;

        @DecimalString
        public BigDecimal compute() {
            return BigDecimal.ONE;
        }

        @DecimalString
        public String label() {
            return "x";
        }
    }

    // --- Generators ---

    private static JsonProfileCodec builtIn(String id) {
        return new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of(id));
    }

    private static JsonProfileCodec moneyProfile() {
        return HardeningFixtures.profile(
                "money-override",
                List.of(JsonSchemaTypeOverride.both(BigDecimal.class, JsonSchemaFragment.parse(OVERRIDE_JSON))));
    }

    private static Arguments mode(String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        return Arguments.of(name, generator);
    }

    static Stream<Arguments> modes() {
        return Stream.of(
                mode("default", AnnotationJsonSchemaGenerator::withVictoolsDefaults),
                mode("input system", () -> AnnotationJsonSchemaGenerator.forInputProfile(builtIn("system"))),
                mode("input vertique", () -> AnnotationJsonSchemaGenerator.forInputProfile(builtIn("vertique"))),
                mode(
                        "input vertique-strict",
                        () -> AnnotationJsonSchemaGenerator.forInputProfile(builtIn("vertique-strict"))),
                mode("output system", () -> AnnotationJsonSchemaGenerator.forOutputProfile(builtIn("system"))),
                mode("output vertique", () -> AnnotationJsonSchemaGenerator.forOutputProfile(builtIn("vertique"))),
                mode(
                        "output vertique-strict",
                        () -> AnnotationJsonSchemaGenerator.forOutputProfile(builtIn("vertique-strict"))));
    }

    static Stream<Arguments> overrideModes() {
        return Stream.of(
                mode("input override", () -> AnnotationJsonSchemaGenerator.forInputProfile(moneyProfile())),
                mode("output override", () -> AnnotationJsonSchemaGenerator.forOutputProfile(moneyProfile())));
    }

    private static JsonNode document(AnnotationJsonSchemaGenerator generator, Type type) {
        return SchemaAssertions.assertCanonicalForm(generator.generateCanonical(type));
    }

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Shape> shapes() throws IOException {
        try (InputStream in = DecimalStringSchemaTest.class.getResourceAsStream(TABLE_RESOURCE)) {
            assertNotNull(in, TABLE_RESOURCE + " must be on the test classpath");
            return MAPPER.readValue(in, new TypeReference<List<Shape>>() {});
        }
    }

    // --- Tests ---

    @Test
    @DisplayName("the copied case table is byte-equal to the table in vertique-json")
    void copiedCaseTableIsByteEqual() throws IOException {
        // Given: the table in vertique-json and its copy in this module.
        // When: both are read as bytes.
        // Then: they are equal, so the two modules prove the same shapes.
        assertArrayEquals(Files.readAllBytes(ORIGINAL_TABLE), Files.readAllBytes(COPIED_TABLE));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("modes")
    @DisplayName("every accepted entry of the case table publishes the decimal-string fragment at its position")
    void acceptedShapesPublishTheFragment(String name, Supplier<AnnotationJsonSchemaGenerator> generator)
            throws IOException {
        // Given: a holder with one @DecimalString property per accepted case-table entry.
        List<Shape> table = shapes();
        assertEquals(
                HOLDERS.keySet(), new HashSet<>(table.stream().map(Shape::id).toList()));
        JsonNode fragment = json(FRAGMENT_JSON);

        for (Shape shape : table.stream().filter(Shape::accepted).toList()) {
            // When: the schema is generated.
            JsonNode document = document(generator.get(), HOLDERS.get(shape.id()));

            // Then: the BigDecimal position is exactly the fragment, never a number.
            JsonNode position = document.at("/properties/amount" + POSITIONS.get(shape.id()));
            JsonNode expected = "optional".equals(shape.id()) ? json(NULLABLE_FRAGMENT_JSON) : fragment;
            assertEquals(expected, position, name + " " + shape.id() + " in " + document);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("modes")
    @DisplayName("every rejected entry of the case table fails with a bounded diagnostic naming the property")
    void rejectedShapesFailBounded(String name, Supplier<AnnotationJsonSchemaGenerator> generator) throws IOException {
        for (Shape shape : shapes().stream().filter(s -> !s.accepted()).toList()) {
            // Given: a holder whose annotated property has a rejected declared type.
            Class<?> holder = HOLDERS.get(shape.id());

            // When: the schema is generated.
            JsonSchemaGenerationException failure = assertThrows(
                    JsonSchemaGenerationException.class,
                    () -> generator.get().generateCanonical(holder),
                    name + " " + shape.id());

            // Then: the message names the property and is bounded.
            String message = String.valueOf(failure.getMessage());
            assertTrue(message.contains("amount"), name + " " + shape.id() + " must name the property: " + message);
            assertTrue(message.length() < 1000, name + " " + shape.id() + " message must be bounded");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("modes")
    @DisplayName("an invoice publishes every annotated position as a string and suppresses numeric keywords")
    void invoicePublishesStringsWithoutNumericKeywords(String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        // Given: an invoice whose total also carries @Min, @Max, @DecimalMin, @DecimalMax and @Digits.
        JsonNode fragment = json(FRAGMENT_JSON);

        // When: the schema is generated.
        JsonNode document = document(generator.get(), Invoice.class);

        // Then: each annotated position is exactly the fragment, with no numeric keyword.
        assertEquals(fragment, document.at("/properties/total"), name + " total");
        assertEquals(json(NULLABLE_FRAGMENT_JSON), document.at("/properties/tax"), name + " tax");
        assertEquals(fragment, document.at("/properties/lines/items"), name + " lines");
        assertEquals(fragment, document.at("/properties/byRate/additionalProperties"), name + " byRate");
        assertEquals(fragment, document.at("/properties/grid/items"), name + " grid");
        for (String keyword : List.of("minimum", "maximum", "multipleOf", "exclusiveMinimum", "exclusiveMaximum")) {
            assertFalse(document.at("/properties/total").has(keyword), name + " total has " + keyword);
        }

        // And: the unannotated fee stays a number.
        assertEquals("number", document.at("/properties/fee/type").asText(), name + " fee");
    }

    @Test
    @DisplayName("the published fragment equals the annotation's constants")
    void fragmentEqualsTheAnnotationConstants() {
        // Given: the default generator and the annotation's constants.
        // When: a decimal-string property is described.
        JsonNode position = document(AnnotationJsonSchemaGenerator.withVictoolsDefaults(), HBigDecimal.class)
                .at("/properties/amount");

        // Then: every member of the fragment equals the annotation's value.
        assertEquals("string", position.path("type").asText());
        assertEquals("decimal", position.path("format").asText());
        assertEquals(DecimalString.MAX_LENGTH, position.path("maxLength").asInt(-1));
        assertEquals(
                DecimalString.ANCHORED_PLAIN_DECIMAL_PATTERN,
                position.path("pattern").asText());
        assertEquals(4, position.size(), "the fragment holds exactly these four members: " + position);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("overrideModes")
    @DisplayName("an annotated property wins over a profile's BigDecimal override and a map key takes neither")
    void annotationWinsOverProfileOverride(String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        // Given: an application profile that overrides BigDecimal, and an annotated, an unannotated and a map property.
        // When: the schema is generated under it.
        JsonNode document = document(generator.get(), WithOverride.class);

        // Then: the annotated property is the fragment, the unannotated one is the override.
        assertEquals(json(FRAGMENT_JSON), document.at("/properties/total"), name + " total");
        assertEquals(json(OVERRIDE_JSON), document.at("/properties/fee"), name + " fee");

        // And: each map value is the fragment and the key carries nothing from the annotation or the override.
        JsonNode byRate = document.at("/properties/byRate");
        assertEquals(json(FRAGMENT_JSON), byRate.at("/additionalProperties"), name + " byRate value");
        assertFalse(byRate.toString().contains("money"), name + " key must not carry the override: " + byRate);
        assertFalse(byRate.has("propertyNames"), name + " key must have no propertyNames: " + byRate);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("modes")
    @DisplayName("an annotation on a method outside any property has no effect")
    void rootAnnotationHasNoEffect(String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        // Given: a type whose non-property methods carry @DecimalString.
        // When: the schema is generated.
        JsonNode document = document(generator.get(), WithRootAnnotation.class);

        // Then: generation succeeds and the unannotated BigDecimal stays a number.
        assertEquals("number", document.at("/properties/fee/type").asText(), name + " fee");
    }

    /** A record whose component carries the annotation. */
    public record PriceRecord(@DecimalString BigDecimal total, BigDecimal fee) {}

    /** A bean whose getter carries the annotation. */
    public static final class PriceBean {
        private BigDecimal total;
        private BigDecimal fee;

        @DecimalString
        public BigDecimal getTotal() {
            return total;
        }

        public void setTotal(BigDecimal total) {
            this.total = total;
        }

        public BigDecimal getFee() {
            return fee;
        }

        public void setFee(BigDecimal fee) {
            this.fee = fee;
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("modes")
    @DisplayName(
            "an annotated record component and an annotated getter publish the fragment; the sibling stays a number")
    void recordComponentAndGetterPublishTheFragment(String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        // Given: a record and a bean, each with one annotated and one plain BigDecimal.
        // When: their schemas are generated.
        JsonNode record = document(generator.get(), PriceRecord.class);
        JsonNode bean = document(generator.get(), PriceBean.class);

        // Then: the annotated property is the fragment and the plain one is a number.
        assertEquals(json(FRAGMENT_JSON), record.at("/properties/total"), name + " record total");
        assertEquals(json(FRAGMENT_JSON), bean.at("/properties/total"), name + " bean total");
        assertEquals("number", record.at("/properties/fee/type").asText(), name + " record fee");
        assertEquals("number", bean.at("/properties/fee/type").asText(), name + " bean fee");
    }

    /** A bean whose setters, and nothing else, carry the annotation. */
    public static final class SetterOnlyBean {
        private BigDecimal total;
        private List<BigDecimal> lines;

        public BigDecimal getTotal() {
            return total;
        }

        @DecimalString
        public void setTotal(BigDecimal total) {
            this.total = total;
        }

        public List<BigDecimal> getLines() {
            return lines;
        }

        @DecimalString
        public void setLines(List<BigDecimal> lines) {
            this.lines = lines;
        }
    }

    /** A bean whose creator parameters, and nothing else, carry the annotation. */
    public static final class CreatorOnlyBean {
        private final BigDecimal total;
        private final List<BigDecimal> lines;

        @JsonCreator
        public CreatorOnlyBean(
                @JsonProperty("total") @DecimalString BigDecimal total,
                @JsonProperty("lines") @DecimalString List<BigDecimal> lines) {
            this.total = total;
            this.lines = lines;
        }

        public BigDecimal getTotal() {
            return total;
        }

        public List<BigDecimal> getLines() {
            return lines;
        }
    }

    static Stream<Arguments> inputModes() {
        return Stream.of(
                mode("input system", () -> AnnotationJsonSchemaGenerator.forInputProfile(builtIn("system"))),
                mode("input vertique", () -> AnnotationJsonSchemaGenerator.forInputProfile(builtIn("vertique"))),
                mode(
                        "input vertique-strict",
                        () -> AnnotationJsonSchemaGenerator.forInputProfile(builtIn("vertique-strict"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inputModes")
    @DisplayName("an annotation on a setter only, or on a creator parameter only, publishes the fragment as input")
    void setterOnlyAndCreatorOnlyPlacementsPublishTheFragment(
            String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        // Given: a bean annotated only on its setters and a bean annotated only on its creator parameters.
        // When: their input schemas are generated.
        JsonNode setter = document(generator.get(), SetterOnlyBean.class);
        JsonNode creator = document(generator.get(), CreatorOnlyBean.class);

        // Then: the scalar and the list element are the decimal-string fragment in both.
        JsonNode fragment = json(FRAGMENT_JSON);
        assertEquals(fragment, setter.at("/properties/total"), name + " setter total");
        assertEquals(fragment, setter.at("/properties/lines/items"), name + " setter lines");
        assertEquals(fragment, creator.at("/properties/total"), name + " creator total");
        assertEquals(fragment, creator.at("/properties/lines/items"), name + " creator lines");
    }

    /** A bean whose any-getter map carries the annotation. */
    public static final class AnyGetterBean {
        public BigDecimal fee;

        @JsonAnyGetter
        @DecimalString
        public Map<String, BigDecimal> extras() {
            return Map.of();
        }
    }

    /** A bean whose any-setter field carries the annotation. */
    public static final class AnySetterFieldBean {
        public BigDecimal fee;

        @JsonAnySetter
        @DecimalString
        public Map<String, BigDecimal> extras = new HashMap<>();
    }

    /** A bean whose two-argument any-setter method carries the annotation. */
    public static final class AnySetterMethodBean {
        public BigDecimal fee;

        @JsonAnySetter
        @DecimalString
        public void extra(String key, BigDecimal value) {}
    }

    private static void assertRefusedNamingTheProperty(
            Supplier<AnnotationJsonSchemaGenerator> generator, Class<?> holder, String property, String label) {
        JsonSchemaGenerationException failure = assertThrows(
                JsonSchemaGenerationException.class, () -> generator.get().generateCanonical(holder), label);
        String message = String.valueOf(failure.getMessage());
        assertTrue(message.contains(property), label + " must name the property: " + message);
        assertTrue(message.length() < 1000, label + " message must be bounded");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("modes")
    @DisplayName("an annotated any-getter fails schema generation with a diagnostic naming the property")
    void anyGetterFailsBounded(String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        // Given: a bean whose any-getter carries @DecimalString.
        // When / Then: schema generation fails in every mode, naming the property.
        assertRefusedNamingTheProperty(generator, AnyGetterBean.class, "extras", name + " any-getter");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inputModes")
    @DisplayName("an annotated any-setter field fails input schema generation with a diagnostic naming the property")
    void anySetterFieldFailsBounded(String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        // Given: a bean whose any-setter field carries @DecimalString.
        // When / Then: input schema generation fails, naming the property.
        assertRefusedNamingTheProperty(generator, AnySetterFieldBean.class, "extras", name + " any-setter field");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inputModes")
    @DisplayName("an annotated any-setter method fails input schema generation with a diagnostic naming the property")
    void anySetterMethodFailsBounded(String name, Supplier<AnnotationJsonSchemaGenerator> generator) {
        // Given: a bean whose two-argument any-setter method carries @DecimalString.
        // When / Then: input schema generation fails, naming the property.
        assertRefusedNamingTheProperty(generator, AnySetterMethodBean.class, "extra", name + " any-setter method");
    }
}
