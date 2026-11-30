// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import dev.vertique.core.json.JsonProfileId;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Verifies that a {@link DecimalString} property travels as a bounded plain-decimal string under any
 * Jackson mapper: a plain {@code ObjectMapper} with the JDK 8 module and the {@code system},
 * {@code vertique} and {@code vertique-strict} built-in profiles, plus a mapper prepared by
 * {@link JacksonDefaults#applySystem(ObjectMapper)}.
 *
 * <p>Covers every supported shape on records and beans, the round trip, the refusal of a JSON number at
 * each annotated position, map keys, empty, null and absent values, misplaced property types and the
 * shared decimal-shape case table {@code decimal-string/shapes.json}. Only annotated-property behavior is
 * asserted; unannotated siblings are another test's concern.
 */
class DecimalStringBindingTest {

    private static final String TABLE_RESOURCE = "/decimal-string/shapes.json";

    // --- Fixtures: the invoice of the contract, as a record and as a bean ---

    record Invoice(
            @DecimalString BigDecimal total,
            @DecimalString Optional<BigDecimal> tax,
            @DecimalString List<BigDecimal> lines,
            @DecimalString Map<BigDecimal, BigDecimal> byRate,
            @DecimalString BigDecimal[] grid,
            BigDecimal fee) {}

    public static class InvoiceBean {
        @DecimalString
        public BigDecimal total;

        @DecimalString
        public Optional<BigDecimal> tax = Optional.empty();

        @DecimalString
        public List<BigDecimal> lines;

        @DecimalString
        public Map<BigDecimal, BigDecimal> byRate;

        @DecimalString
        public BigDecimal[] grid;

        public BigDecimal fee;
    }

    record OptionalPair(@DecimalString Optional<BigDecimal> annotated, Optional<BigDecimal> plain) {}

    private static Invoice sampleInvoice() {
        return new Invoice(
                new BigDecimal("12.50"),
                Optional.of(new BigDecimal("0.075")),
                List.of(new BigDecimal("1.10"), new BigDecimal("2.20")),
                Map.of(new BigDecimal("1.5"), new BigDecimal("3.30")),
                new BigDecimal[] {new BigDecimal("5.50")},
                new BigDecimal("6.60"));
    }

    private static InvoiceBean sampleBean() {
        Invoice record = sampleInvoice();
        InvoiceBean bean = new InvoiceBean();
        bean.total = record.total();
        bean.tax = record.tax();
        bean.lines = record.lines();
        bean.byRate = record.byRate();
        bean.grid = record.grid();
        bean.fee = record.fee();
        return bean;
    }

    private static String snapshot(Invoice i) {
        return snapshot(i.total(), i.tax(), i.lines(), i.byRate(), i.grid(), i.fee());
    }

    private static String snapshot(InvoiceBean b) {
        return snapshot(b.total, b.tax, b.lines, b.byRate, b.grid, b.fee);
    }

    private static String snapshot(
            BigDecimal total,
            Optional<BigDecimal> tax,
            List<BigDecimal> lines,
            Map<BigDecimal, BigDecimal> byRate,
            BigDecimal[] grid,
            BigDecimal fee) {
        return total + "|" + tax + "|" + lines + "|" + byRate + "|" + Arrays.toString(grid) + "|" + fee;
    }

    /** The wire text every mapper must produce for the sample, identical under each profile. */
    private static final String[] EXPECTED_FRAGMENTS = {
        "\"total\":\"12.50\"",
        "\"tax\":\"0.075\"",
        "\"lines\":[\"1.10\",\"2.20\"]",
        "\"byRate\":{\"1.5\":\"3.30\"}",
        "\"grid\":[\"5.50\"]"
    };

    // --- Mappers ---

    private static ObjectMapper plain() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new Jdk8Module());
        mapper.configOverride(Optional.class)
                .setInclude(JsonInclude.Value.construct(JsonInclude.Include.NON_ABSENT, null));
        return mapper;
    }

    private static ObjectMapper profile(String id) {
        return Jackson2JsonProfileCodec.objectMapper(
                new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of(id)));
    }

    static Stream<Arguments> mappers() {
        return Stream.of(
                Arguments.of("plain ObjectMapper with Jdk8Module", plain()),
                Arguments.of("system", profile("system")),
                Arguments.of("vertique", profile("vertique")),
                Arguments.of("vertique-strict", profile("vertique-strict")),
                Arguments.of("applySystem", JacksonDefaults.applySystem(new ObjectMapper())));
    }

    private static String originalMessage(Exception e) {
        return e instanceof JsonMappingException jme ? jme.getOriginalMessage() : e.getMessage();
    }

    // --- Write, read and round trip ---

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("every annotated BigDecimal is a quoted plain-decimal string and fee stays a number")
    void writesAnnotatedValuesAsStrings(String name, ObjectMapper mapper) throws Exception {
        // Given: an invoice record and a bean holding the sample values.
        // When: both are encoded.
        String recordJson = mapper.writeValueAsString(sampleInvoice());
        String beanJson = mapper.writeValueAsString(sampleBean());

        // Then: every annotated BigDecimal is a quoted plain string (the unannotated fee is the profile's own
        // business).
        for (String fragment : EXPECTED_FRAGMENTS) {
            assertTrue(recordJson.contains(fragment), name + " record lacks " + fragment + " in " + recordJson);
            assertTrue(beanJson.contains(fragment), name + " bean lacks " + fragment + " in " + beanJson);
        }
    }

    @Test
    @DisplayName(
            "under vertique-strict an unannotated sibling BigDecimal is a JSON number while annotated ones are strings")
    void strictWritesUnannotatedSiblingAsNumber() throws Exception {
        // Given: the strict mapper and the sample invoice, whose fee carries no annotation.
        ObjectMapper mapper = profile("vertique-strict");

        // When: the invoice is encoded.
        String json = mapper.writeValueAsString(sampleInvoice());

        // Then: fee is a JSON number, and every annotated value stays a quoted string.
        assertTrue(json.contains("\"fee\":6.60"), json);
        for (String fragment : EXPECTED_FRAGMENTS) {
            assertTrue(json.contains(fragment), "lacks " + fragment + " in " + json);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("the written text decodes back to equal values with their scales")
    void roundTripsWithScales(String name, ObjectMapper mapper) throws Exception {
        // Given: the sample encoded under this mapper.
        Invoice invoice = sampleInvoice();
        InvoiceBean bean = sampleBean();

        // When: the text is decoded again.
        Invoice recordBack = mapper.readValue(mapper.writeValueAsString(invoice), Invoice.class);
        InvoiceBean beanBack = mapper.readValue(mapper.writeValueAsString(bean), InvoiceBean.class);

        // Then: values and scales are equal.
        assertEquals(snapshot(invoice), snapshot(recordBack));
        assertEquals(snapshot(bean), snapshot(beanBack));
    }

    // --- A JSON number is refused at every annotated position ---

    private static final String[] NUMBER_INPUTS = {
        "{\"total\":12.50}",
        "{\"total\":\"12.50\",\"tax\":0.075}",
        "{\"lines\":[\"1.10\",2.20]}",
        "{\"byRate\":{\"1.5\":3.30}}",
        "{\"grid\":[5.50]}"
    };

    private static final String[] INPUT_DIGITS = {"12.50", "0.075", "2.20", "3.30", "5.50"};

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("a JSON number at any annotated position is a mismatched input naming no digits")
    void numberIsRefusedAtEveryPosition(String name, ObjectMapper mapper) {
        for (Class<?> target : List.of(Invoice.class, InvoiceBean.class)) {
            for (String input : NUMBER_INPUTS) {
                // When: a document with a number at an annotated position is decoded.
                MismatchedInputException failure =
                        assertThrows(MismatchedInputException.class, () -> mapper.readValue(input, target), input);

                // Then: no input digits are echoed.
                for (String digits : INPUT_DIGITS) {
                    assertFalse(
                            originalMessage(failure).contains(digits),
                            name + " " + target.getSimpleName() + " message quotes " + digits);
                }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("a 101-character string and an exponent string are refused at every annotated position")
    void invalidStringIsRefusedAtEveryPosition(String name, ObjectMapper mapper) {
        String tooLong = "1".repeat(DecimalString.MAX_LENGTH + 1);
        for (String bad : new String[] {tooLong, "1e3"}) {
            String[] inputs = {
                "{\"total\":\"" + bad + "\"}",
                "{\"tax\":\"" + bad + "\"}",
                "{\"lines\":[\"" + bad + "\"]}",
                "{\"byRate\":{\"1.5\":\"" + bad + "\"}}",
                "{\"grid\":[\"" + bad + "\"]}"
            };
            for (String input : inputs) {
                MismatchedInputException failure =
                        assertThrows(MismatchedInputException.class, () -> mapper.readValue(input, Invoice.class));
                assertFalse(originalMessage(failure).contains(bad), name + " message quotes the rejected text");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("a 100-character plain value is accepted at the bound")
    void valueAtTheBoundIsAccepted(String name, ObjectMapper mapper) throws Exception {
        String atBound = "1".repeat(DecimalString.MAX_LENGTH);

        Invoice back = mapper.readValue("{\"total\":\"" + atBound + "\"}", Invoice.class);

        assertEquals(new BigDecimal(atBound), back.total());
        assertTrue(mapper.writeValueAsString(back).contains("\"total\":\"" + atBound + "\""));
    }

    // --- Map keys, empty, null and absent ---

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("a BigDecimal map key goes through Jackson's key handling: 1.5 is a plain key and the value a string")
    void mapKeysUseStockKeyHandling(String name, ObjectMapper mapper) throws Exception {
        // Given: a map keyed by a BigDecimal.
        // When: it is encoded and decoded.
        String json = mapper.writeValueAsString(sampleInvoice());
        Invoice back = mapper.readValue("{\"byRate\":{\"1.5\":\"3.30\"}}", Invoice.class);

        // Then: the key is the plain text of the key and the value a quoted string.
        assertTrue(json.contains("\"byRate\":{\"1.5\":\"3.30\"}"), json);
        assertEquals(Map.of(new BigDecimal("1.5"), new BigDecimal("3.30")), back.byRate());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("an empty Optional is omitted as for an unannotated one; JSON null and absent read as empty")
    void emptyNullAndAbsentOptional(String name, ObjectMapper mapper) throws Exception {
        // Given: an annotated and an unannotated empty Optional.
        // When: written, and read from null and from absent.
        String json = mapper.writeValueAsString(new OptionalPair(Optional.empty(), Optional.empty()));
        Invoice fromNull = mapper.readValue("{\"tax\":null}", Invoice.class);
        Invoice fromAbsent = mapper.readValue("{}", Invoice.class);

        // Then: the annotated one is treated exactly as the unannotated one (omitted under NON_ABSENT),
        // and both reads give an empty Optional.
        boolean plainOmitted = !json.contains("\"plain\"");
        assertEquals(plainOmitted, !json.contains("\"annotated\""), name + " wrote " + json);
        if (!name.equals("system") && !name.equals("applySystem")) {
            assertEquals("{}", json, name);
        }
        assertEquals(Optional.empty(), fromNull.tax());
        assertEquals(Optional.empty(), fromAbsent.tax());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("a present Optional is a string and a null list element writes and reads as null")
    void presentOptionalAndNullElement(String name, ObjectMapper mapper) throws Exception {
        // Given: a present annotated Optional and a list holding a null element.
        String optionalJson =
                mapper.writeValueAsString(new OptionalPair(Optional.of(new BigDecimal("0.075")), Optional.empty()));
        Invoice withNull =
                new Invoice(null, Optional.empty(), Arrays.asList(null, new BigDecimal("1.10")), null, null, null);

        // When: the list is round-tripped.
        String listJson = mapper.writeValueAsString(withNull);
        Invoice back = mapper.readValue(listJson, Invoice.class);

        // Then: the Optional is a string and the null element survives in place.
        assertTrue(optionalJson.contains("\"annotated\":\"0.075\""), optionalJson);
        assertTrue(listJson.contains("\"lines\":[null,\"1.10\"]"), listJson);
        assertEquals(Arrays.asList(null, new BigDecimal("1.10")), back.lines());
    }

    // --- The bound on write ---

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("1E+999999999 is refused on write at once, with a message that names the bound only")
    void hugeExponentFailsFastOnWrite(String name, ObjectMapper mapper) {
        Invoice huge = new Invoice(new BigDecimal("1E+999999999"), Optional.empty(), null, null, null, null);

        JsonMappingException failure = assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(huge)));

        String message = originalMessage(failure);
        assertTrue(message.contains(String.valueOf(DecimalString.MAX_LENGTH)), message);
        assertFalse(message.contains("1E+"), "message must not quote the value: " + message);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName("a 101-character plain form is refused on write inside a container too")
    void oversizedPlainFormIsRefusedOnWrite(String name, ObjectMapper mapper) {
        BigDecimal oversized = new BigDecimal("1".repeat(DecimalString.MAX_LENGTH + 1));
        Invoice invoice = new Invoice(null, Optional.empty(), List.of(oversized), null, null, null);

        JsonMappingException failure =
                assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(invoice));

        assertFalse(originalMessage(failure).contains(oversized.toPlainString()));
    }

    // --- Misplaced property types ---

    public static class OnString {
        @DecimalString
        public String amount;
    }

    public static class OnInteger {
        @DecimalString
        public Integer amount;
    }

    public static class OnStringList {
        @DecimalString
        public List<String> amount;
    }

    public static class OnStringValuedMap {
        @DecimalString
        public Map<BigDecimal, String> amount;
    }

    public static class OnNestedList {
        @DecimalString
        public List<List<BigDecimal>> amount;
    }

    private static final String SENTINEL = "sentinel-4711";

    static Stream<Arguments> misplaced() {
        OnString string = new OnString();
        string.amount = SENTINEL;
        OnInteger integer = new OnInteger();
        integer.amount = 4711;
        OnStringList stringList = new OnStringList();
        stringList.amount = List.of(SENTINEL);
        OnStringValuedMap map = new OnStringValuedMap();
        map.amount = Map.of(new BigDecimal("4711.4711"), SENTINEL);
        OnNestedList nested = new OnNestedList();
        nested.amount = List.of(List.of(new BigDecimal("4711.4711")));
        return Stream.of(
                Arguments.of("String", string, "{\"amount\":\"" + SENTINEL + "\"}"),
                Arguments.of("Integer", integer, "{\"amount\":4711}"),
                Arguments.of("List<String>", stringList, "{\"amount\":[\"" + SENTINEL + "\"]}"),
                Arguments.of("Map<BigDecimal, String>", map, "{\"amount\":{\"4711.4711\":\"" + SENTINEL + "\"}}"),
                Arguments.of("List<List<BigDecimal>>", nested, "{\"amount\":[[\"4711.4711\"]]}"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("misplaced")
    @DisplayName(
            "a misplaced type fails on write and on read with a bounded message naming the property, quoting no value")
    void misplacedTypeFailsBounded(String type, Object holder, String json) {
        for (ObjectMapper mapper :
                List.of(plain(), profile("system"), profile("vertique"), profile("vertique-strict"))) {
            // When: a mapper builds the serializer and then the deserializer of the property.
            JsonMappingException onWrite =
                    assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(holder), type);
            JsonMappingException onRead =
                    assertThrows(JsonMappingException.class, () -> mapper.readValue(json, holder.getClass()), type);

            // Then: each message names the property, is bounded and quotes no value.
            for (JsonMappingException failure : List.of(onWrite, onRead)) {
                String message = originalMessage(failure);
                assertTrue(message.contains("amount"), type + " message must name the property: " + message);
                assertTrue(message.length() < 1000, type + " message must be bounded");
                assertFalse(message.contains("4711"), type + " message quotes a value: " + message);
            }
        }
    }

    // --- An any-getter or any-setter is not a supported position ---

    public static class OnAnyGetter {
        private final Map<String, BigDecimal> extras = Map.of("k", new BigDecimal("4711.4711"));

        @JsonAnyGetter
        @DecimalString
        public Map<String, BigDecimal> extras() {
            return extras;
        }
    }

    public static class OnAnySetterField {
        @JsonAnySetter
        @DecimalString
        public Map<String, BigDecimal> extras = new HashMap<>();
    }

    public static class OnAnySetterMethod {
        private final Map<String, BigDecimal> extras = new HashMap<>();

        @JsonAnySetter
        @DecimalString
        public void extra(String key, BigDecimal value) {
            extras.put(key, value);
        }
    }

    public static class OnDisabledAnyGetter {
        @JsonAnyGetter(enabled = false)
        @DecimalString
        public Map<String, BigDecimal> getExtras() {
            return Map.of("k", new BigDecimal("1.50"));
        }
    }

    @Test
    @DisplayName("a disabled any-getter is an ordinary map property, so its values are written as strings")
    void disabledAnyGetterIsAnOrdinaryProperty() throws Exception {
        for (ObjectMapper mapper :
                List.of(plain(), profile("system"), profile("vertique"), profile("vertique-strict"))) {
            // When: a mapper writes a bean whose annotated map getter has its any-getter role switched off.
            String json = mapper.writeValueAsString(new OnDisabledAnyGetter());

            // Then: the map is the property "extras" and its value is a decimal string.
            assertEquals("{\"extras\":{\"k\":\"1.50\"}}", json);
        }
    }

    @Test
    @DisplayName("an annotated any-getter fails on write with a bounded message naming the property, quoting no value")
    void anyGetterFailsBoundedOnWrite() {
        for (ObjectMapper mapper :
                List.of(plain(), profile("system"), profile("vertique"), profile("vertique-strict"))) {
            // When: a mapper writes a bean whose any-getter map carries the annotation.
            JsonMappingException failure =
                    assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(new OnAnyGetter()));

            // Then: the failure is the bounded refusal, not a wrapped ClassCastException.
            assertBoundedAnyRefusal(failure, "extras");
        }
    }

    @Test
    @DisplayName(
            "an annotated any-setter field fails while its deserializer is built, with a bounded message naming it")
    void anySetterFieldFailsBoundedOnRead() {
        for (ObjectMapper mapper :
                List.of(plain(), profile("system"), profile("vertique"), profile("vertique-strict"))) {
            // When: a mapper builds the deserializer of a bean whose any-setter field carries the annotation.
            JsonMappingException failure = assertThrows(
                    JsonMappingException.class,
                    () -> mapper.readValue("{\"k\":\"4711.4711\"}", OnAnySetterField.class));

            // Then: the failure is the bounded refusal naming the property.
            assertBoundedAnyRefusal(failure, "extras");
        }
    }

    @Test
    @DisplayName(
            "an annotated any-setter method fails while its deserializer is built, with a bounded message naming it")
    void anySetterMethodFailsBoundedOnRead() {
        for (ObjectMapper mapper :
                List.of(plain(), profile("system"), profile("vertique"), profile("vertique-strict"))) {
            // When: a mapper builds the deserializer of a bean whose any-setter method carries the annotation.
            JsonMappingException failure = assertThrows(
                    JsonMappingException.class,
                    () -> mapper.readValue("{\"k\":\"4711.4711\"}", OnAnySetterMethod.class));

            // Then: the failure is the bounded refusal naming the position.
            assertBoundedAnyRefusal(failure, "extra");
        }
    }

    private static void assertBoundedAnyRefusal(JsonMappingException failure, String name) {
        for (Throwable link = failure; link != null; link = link.getCause()) {
            assertFalse(link instanceof ClassCastException, "must not be a ClassCastException: " + link);
        }
        String message = originalMessage(failure);
        assertTrue(message.contains(name), "message must name the property: " + message);
        assertTrue(message.length() < 1000, "message must be bounded");
        assertFalse(message.contains("4711"), "message quotes a value: " + message);
    }

    // --- The shared case table: one holder per entry, found by id ---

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

    /** The wire sample of each accepted entry, with one decimal string at the annotated position. */
    private static final Map<String, String> SAMPLES = Map.ofEntries(
            Map.entry("bigdecimal", "{\"amount\":\"1.10\"}"),
            Map.entry("optional", "{\"amount\":\"1.10\"}"),
            Map.entry("list", "{\"amount\":[\"1.10\"]}"),
            Map.entry("arraylist", "{\"amount\":[\"1.10\"]}"),
            Map.entry("set", "{\"amount\":[\"1.10\"]}"),
            Map.entry("sortedset", "{\"amount\":[\"1.10\"]}"),
            Map.entry("collection", "{\"amount\":[\"1.10\"]}"),
            Map.entry("deque", "{\"amount\":[\"1.10\"]}"),
            Map.entry("map-string-key", "{\"amount\":{\"k\":\"1.10\"}}"),
            Map.entry("map-decimal-key", "{\"amount\":{\"1.5\":\"1.10\"}}"),
            Map.entry("treemap", "{\"amount\":{\"k\":\"1.10\"}}"),
            Map.entry("enummap", "{\"amount\":{\"A\":\"1.10\"}}"),
            Map.entry("array", "{\"amount\":[\"1.10\"]}"));

    record Shape(String id, String type, boolean accepted, String reason) {}

    private static List<Shape> shapes() throws IOException {
        try (InputStream in = DecimalStringBindingTest.class.getResourceAsStream(TABLE_RESOURCE)) {
            assertNotNull(in, TABLE_RESOURCE + " must be on the test classpath");
            return new ObjectMapper().readValue(in, new TypeReference<List<Shape>>() {});
        }
    }

    /** Strips package and outer-class qualifiers so a declared type compares with the table's text. */
    private static String simpleTypeText(java.lang.reflect.Type type) {
        return type.getTypeName().replaceAll("\\b[a-z][A-Za-z0-9_]*\\.", "").replace("DecimalStringBindingTest$", "");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappers")
    @DisplayName(
            "every entry of the shared case table binds when accepted and fails at contextualization when rejected")
    void sharedCaseTableDrivesTheRealSerdes(String name, ObjectMapper mapper) throws Exception {
        List<Shape> table = shapes();
        assertEquals(
                HOLDERS.keySet(), new HashSet<>(table.stream().map(Shape::id).toList()));
        assertTrue(table.stream().anyMatch(Shape::accepted) && table.stream().anyMatch(s -> !s.accepted()));

        for (Shape shape : table) {
            // Given: the holder of this entry carries exactly the declared type the table names.
            Class<?> holder = HOLDERS.get(shape.id());
            Field field = holder.getField("amount");
            assertEquals(shape.type(), simpleTypeText(field.getGenericType()), shape.id());
            assertFalse(shape.reason().isBlank(), shape.id() + " needs a reason");

            if (shape.accepted()) {
                // Then: the sample binds, writes back unchanged, and a number at the position is refused.
                String sample = SAMPLES.get(shape.id());
                assertNotNull(sample, shape.id() + " needs a sample");
                Object bound = assertDoesNotThrow(() -> mapper.readValue(sample, holder), shape.id());
                assertEquals(sample, mapper.writeValueAsString(bound), shape.id());
                String number = sample.replace("\"1.10\"", "1.10");
                assertThrows(MismatchedInputException.class, () -> mapper.readValue(number, holder), shape.id());
            } else {
                // Then: both directions fail while the property's (de)serializer is built.
                Object instance = holder.getDeclaredConstructor().newInstance();
                assertNull(field.get(instance));
                JsonMappingException onWrite =
                        assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(instance), shape.id());
                JsonMappingException onRead =
                        assertThrows(JsonMappingException.class, () -> mapper.readValue("{}", holder), shape.id());
                for (JsonMappingException failure : List.of(onWrite, onRead)) {
                    assertTrue(originalMessage(failure).contains("amount"), shape.id() + ": " + failure.getMessage());
                }
            }
        }
    }
}
