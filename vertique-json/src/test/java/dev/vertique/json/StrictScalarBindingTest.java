// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.FloatNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.core.json.JsonProfileId;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The {@code vertique-strict} profile binds a JSON value only to a target of its own JSON type and refuses
 * non-finite numbers in both directions. Every refusal is a {@link MismatchedInputException} that names the
 * token kind and the target type and never quotes the value, in a property, a list item and a map value.
 */
class StrictScalarBindingTest {

    enum Color {
        RED,
        GREEN
    }

    // --- Property holders: one record per target kind, so a primitive is reachable as a property ---

    record IntP(int v) {}

    record LongP(long v) {}

    record ShortP(short v) {}

    record ByteP(byte v) {}

    record DoubleP(double v) {}

    record FloatP(float v) {}

    record BoolP(boolean v) {}

    record CharP(char v) {}

    record IntArr(int[] v) {}

    record LongArr(long[] v) {}

    record ShortArr(short[] v) {}

    record DoubleArr(double[] v) {}

    record FloatArr(float[] v) {}

    record BoolArr(boolean[] v) {}

    record Boxed<T>(T v) {}

    record Defaults(int i, boolean b, double d) {}

    record Priced(@DecimalString BigDecimal annotated, BigDecimal plain) {}

    record Untyped(Object value) {}

    record Chars(CharSequence c) {}

    record Text(String c) {}

    /**
     * A refusal or acceptance target. {@code bean} holds it as property {@code v}; {@code element} is its
     * boxed type for the list-item and map-value shapes, or {@code null} for a primitive and an array;
     * {@code named} is the text the message must contain to name the target type.
     */
    record Target(String name, Class<?> bean, Class<?> element, String named) {}

    private static Target prim(String name, Class<?> bean) {
        return new Target(name, bean, null, name);
    }

    private static Target arr(String name, Class<?> bean, String elementName) {
        return new Target(name + "[]", bean, null, elementName);
    }

    private static Target boxed(Class<?> element) {
        return new Target(element.getSimpleName(), Boxed.class, element, element.getSimpleName());
    }

    private static final Target INT = prim("int", IntP.class);
    private static final Target LONG = prim("long", LongP.class);
    private static final Target SHORT = prim("short", ShortP.class);
    private static final Target BYTE = prim("byte", ByteP.class);
    private static final Target DOUBLE = prim("double", DoubleP.class);
    private static final Target FLOAT = prim("float", FloatP.class);
    private static final Target BOOL = prim("boolean", BoolP.class);
    private static final Target CHAR = prim("char", CharP.class);

    private static final Target INT_ARR = arr("int", IntArr.class, "int");
    private static final Target LONG_ARR = arr("long", LongArr.class, "long");
    private static final Target SHORT_ARR = arr("short", ShortArr.class, "short");
    private static final Target DOUBLE_ARR = arr("double", DoubleArr.class, "double");
    private static final Target FLOAT_ARR = arr("float", FloatArr.class, "float");
    private static final Target BOOL_ARR = arr("boolean", BoolArr.class, "boolean");

    private static final List<Target> INTEGER_BOXED = List.of(
            boxed(Integer.class),
            boxed(Long.class),
            boxed(Short.class),
            boxed(Byte.class),
            boxed(BigInteger.class),
            boxed(OptionalInt.class),
            boxed(OptionalLong.class),
            boxed(AtomicInteger.class),
            boxed(AtomicLong.class));
    private static final List<Target> INTEGER_PRIMITIVE_AND_ARRAYS =
            List.of(INT, LONG, SHORT, BYTE, INT_ARR, LONG_ARR, SHORT_ARR);
    private static final List<Target> FLOATING_BOXED =
            List.of(boxed(Double.class), boxed(Float.class), boxed(OptionalDouble.class));
    private static final List<Target> DATE_TIME = List.of(
            boxed(Instant.class),
            boxed(LocalDate.class),
            boxed(LocalDateTime.class),
            boxed(LocalTime.class),
            boxed(OffsetDateTime.class),
            boxed(ZonedDateTime.class),
            boxed(Date.class));

    private static ObjectMapper strict() {
        return Jackson2JsonProfileCodec.objectMapper(
                new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of("vertique-strict")));
    }

    @SafeVarargs
    private static List<Target> all(List<Target>... groups) {
        List<Target> out = new ArrayList<>();
        for (List<Target> g : groups) {
            out.addAll(g);
        }
        return out;
    }

    // --- The refused cells ---

    /** One refused token: the document text, the words naming its kind, and the value that must not appear. */
    record Cell(String label, String token, List<String> kindWords, String forbidden, List<Target> targets) {}

    private static Cell cell(
            String label, String token, List<String> kindWords, String forbidden, List<Target> targets) {
        return new Cell(label, token, kindWords, forbidden, targets);
    }

    private static final List<String> STRING_KIND = List.of("string", "text");
    private static final List<String> BOOLEAN_KIND = List.of("boolean", "true", "false");
    private static final List<String> NUMBER_KIND = List.of("number", "numeric", "integer", "float", "decimal");
    private static final List<String> NULL_KIND = List.of("null");

    private static List<Cell> refusedCells() {
        List<Target> numberTargets = all(
                List.of(INT, LONG, SHORT, BYTE, DOUBLE, FLOAT, INT_ARR, LONG_ARR, SHORT_ARR, DOUBLE_ARR, FLOAT_ARR),
                INTEGER_BOXED,
                FLOATING_BOXED,
                List.of(boxed(Double.class), boxed(BigDecimal.class)));
        List<Target> primitiveKinds = List.of(INT, LONG, SHORT, BYTE, DOUBLE, FLOAT, BOOL, CHAR);
        return List.of(
                cell("quoted number", "\"7351\"", STRING_KIND, "7351", numberTargets),
                cell("quoted boolean", "\"true\"", STRING_KIND, null, List.of(BOOL, BOOL_ARR, boxed(Boolean.class))),
                cell(
                        "boolean into number, string, character, date-time",
                        "true",
                        BOOLEAN_KIND,
                        null,
                        all(
                                numberTargets,
                                List.of(
                                        boxed(String.class),
                                        CHAR,
                                        boxed(Character.class),
                                        boxed(Color.class),
                                        boxed(BigDecimal.class)),
                                DATE_TIME)),
                cell(
                        "number into boolean, string, character, date-time",
                        "7351",
                        NUMBER_KIND,
                        "7351",
                        all(
                                List.of(
                                        BOOL,
                                        BOOL_ARR,
                                        CHAR,
                                        boxed(Boolean.class),
                                        boxed(String.class),
                                        boxed(Character.class)),
                                DATE_TIME)),
                cell("number into enum", "7351", NUMBER_KIND, "7351", List.of(boxed(Color.class))),
                cell("enum ordinal", "1", NUMBER_KIND, null, List.of(boxed(Color.class))),
                cell(
                        "fraction into integer position",
                        "7351.5",
                        NUMBER_KIND,
                        "7351",
                        all(INTEGER_PRIMITIVE_AND_ARRAYS, INTEGER_BOXED)),
                cell(
                        "fraction one and a half",
                        "1.5",
                        NUMBER_KIND,
                        "1.5",
                        all(List.of(INT, LONG, SHORT), INTEGER_BOXED)),
                cell(
                        "int out of range",
                        "3000000000",
                        NUMBER_KIND,
                        "3000000000",
                        List.of(
                                INT,
                                INT_ARR,
                                boxed(Integer.class),
                                boxed(OptionalInt.class),
                                boxed(AtomicInteger.class))),
                cell(
                        "long out of range",
                        "9223372036854775808",
                        NUMBER_KIND,
                        "9223372036854775808",
                        List.of(LONG, LONG_ARR, boxed(Long.class), boxed(OptionalLong.class), boxed(AtomicLong.class))),
                cell(
                        "short out of range",
                        "40000",
                        NUMBER_KIND,
                        "40000",
                        List.of(SHORT, SHORT_ARR, boxed(Short.class))),
                cell("byte out of range", "300", NUMBER_KIND, "300", List.of(BYTE, boxed(Byte.class))),
                cell(
                        "explicit null",
                        "null",
                        NULL_KIND,
                        null,
                        List.of(INT, LONG, SHORT, BYTE, DOUBLE, FLOAT, BOOL, CHAR)),
                cell(
                        "empty string",
                        "\"\"",
                        STRING_KIND,
                        null,
                        all(
                                primitiveKinds,
                                List.of(
                                        boxed(Integer.class),
                                        boxed(Long.class),
                                        boxed(Double.class),
                                        boxed(Float.class),
                                        boxed(Boolean.class),
                                        boxed(Character.class),
                                        boxed(BigDecimal.class),
                                        boxed(BigInteger.class),
                                        boxed(Color.class),
                                        boxed(AtomicInteger.class)))));
    }

    private static final List<Target> PRIMITIVE_ARRAYS =
            List.of(INT_ARR, LONG_ARR, SHORT_ARR, DOUBLE_ARR, FLOAT_ARR, BOOL_ARR);

    /** One refusal case: label, the document, the type to read it into, and the cell's expectations. */
    record Refusal(String label, String document, JavaType type, Cell cell, Target target) {}

    private static List<Refusal> expand(ObjectMapper m, List<Cell> cells) {
        List<Refusal> out = new ArrayList<>();
        for (Cell c : cells) {
            for (Target t : c.targets()) {
                boolean array = t.name().endsWith("[]");
                String token = c.token();
                if (array) {
                    out.add(new Refusal(
                            c.label() + " -> " + t.name() + " element",
                            "{\"v\":[" + token + "]}",
                            m.constructType(t.bean()),
                            c,
                            t));
                    continue;
                }
                if (t.element() == null) {
                    out.add(new Refusal(
                            c.label() + " -> " + t.name(), "{\"v\":" + token + "}", m.constructType(t.bean()), c, t));
                    continue;
                }
                var tf = m.getTypeFactory();
                JavaType holder = t.bean() == Boxed.class
                        ? tf.constructParametricType(Boxed.class, t.element())
                        : m.constructType(t.bean());
                out.add(new Refusal(c.label() + " -> " + t.name(), "{\"v\":" + token + "}", holder, c, t));
                out.add(new Refusal(
                        c.label() + " -> List<" + t.name() + "> item",
                        "[" + token + "]",
                        tf.constructCollectionType(List.class, t.element()),
                        c,
                        t));
                out.add(new Refusal(
                        c.label() + " -> Map<String," + t.name() + "> value",
                        "{\"k\":" + token + "}",
                        tf.constructMapType(Map.class, String.class, t.element()),
                        c,
                        t));
            }
        }
        return out;
    }

    static Stream<Arguments> refusals() {
        ObjectMapper m = strict();
        return expand(m, refusedCells()).stream().map(r -> Arguments.of(r.label(), r));
    }

    private static String originalMessage(Throwable t) {
        return t instanceof JsonProcessingException jpe ? jpe.getOriginalMessage() : String.valueOf(t.getMessage());
    }

    private static void assertValueFree(Throwable failure, String forbidden) {
        if (forbidden == null) {
            return;
        }
        for (Throwable link = failure; link != null; link = link.getCause()) {
            Throwable t = link;
            String message = originalMessage(t);
            assertFalse(
                    message.contains(forbidden),
                    () -> "a refusal must not quote the value, but "
                            + t.getClass().getSimpleName() + " says: " + message);
        }
    }

    // --- TP-001 (AC-029): refused cells ---

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    @DisplayName("a value of another JSON type is refused with a message naming token kind and target type")
    void crossTypeCellIsRefused(String label, Refusal refusal) {
        // Given: the strict mapper and a document that puts the token at the target position.
        ObjectMapper mapper = strict();

        // When: the document is decoded.
        MismatchedInputException failure = assertThrows(
                MismatchedInputException.class, () -> mapper.readValue(refusal.document(), refusal.type()));

        // Then: the message names the token kind and the target type, and neither it nor a cause quotes the value.
        String message = originalMessage(failure).toLowerCase(Locale.ROOT);
        assertAll(
                () -> assertTrue(
                        message.contains(refusal.target().named().toLowerCase(Locale.ROOT)),
                        () -> "must name target type " + refusal.target().named() + ": " + message),
                () -> assertTrue(
                        refusal.cell().kindWords().stream().anyMatch(message::contains),
                        () -> "must name the token kind " + refusal.cell().kindWords() + ": " + message),
                () -> assertValueFree(failure, refusal.cell().forbidden()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("primitiveArrayNulls")
    @DisplayName("an explicit null element of a primitive array is refused without quoting anything")
    void nullElementOfPrimitiveArrayIsRefused(String label, Class<?> bean) {
        // Given: the strict mapper and a property holding a primitive array with a null element.
        ObjectMapper mapper = strict();

        // When: it is decoded.
        JsonProcessingException failure =
                assertThrows(JsonProcessingException.class, () -> mapper.readValue("{\"v\":[1,null]}", bean));

        // Then: it is a mismatched input.
        assertInstanceOf(MismatchedInputException.class, failure);
    }

    static Stream<Arguments> primitiveArrayNulls() {
        return PRIMITIVE_ARRAYS.stream().map(t -> Arguments.of(t.name() + " null element", t.bean()));
    }

    // --- TP-001: accepted cells ---

    private static String show(Object value) {
        if (value instanceof AtomicInteger a) {
            return String.valueOf(a.get());
        }
        if (value instanceof AtomicLong a) {
            return String.valueOf(a.get());
        }
        if (value instanceof int[] a) {
            return Arrays.toString(a);
        }
        if (value instanceof long[] a) {
            return Arrays.toString(a);
        }
        if (value instanceof short[] a) {
            return Arrays.toString(a);
        }
        return String.valueOf(value);
    }

    private static Object holderValue(Object holder) {
        try {
            if (holder instanceof List<?> l) {
                return l.get(0);
            }
            if (holder instanceof Map<?, ?> m) {
                return m.values().iterator().next();
            }
            var accessor = holder.getClass().getDeclaredMethod("v");
            accessor.setAccessible(true);
            return accessor.invoke(holder);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static Stream<Arguments> integralFloatCells() {
        ObjectMapper m = strict();
        List<Target> positions = all(List.of(INT, LONG, SHORT, BYTE, INT_ARR, LONG_ARR, SHORT_ARR), INTEGER_BOXED);
        List<Arguments> out = new ArrayList<>();
        for (String token : List.of("1.0", "5.0")) {
            String digit = token.substring(0, 1);
            for (Target t : positions) {
                boolean array = t.name().endsWith("[]");
                String doc = array ? "{\"v\":[" + token + "]}" : "{\"v\":" + token + "}";
                JavaType type = t.bean() == Boxed.class
                        ? m.getTypeFactory().constructParametricType(Boxed.class, t.element())
                        : m.constructType(t.bean());
                String expected = array
                        ? "[" + digit + "]"
                        : t.element() == OptionalInt.class
                                ? "OptionalInt[" + digit + "]"
                                : t.element() == OptionalLong.class ? "OptionalLong[" + digit + "]" : digit;
                out.add(Arguments.of(token + " into " + t.name(), doc, type, expected));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("integralFloatCells")
    @DisplayName("an integral float token binds into every integer position")
    void integralFloatBindsIntoIntegerPosition(String label, String document, JavaType type, String expected)
            throws Exception {
        // Given: the strict mapper and a document with 1.0 or 5.0 at an integer position.
        ObjectMapper mapper = strict();

        // When: it is decoded.
        Object holder = mapper.readValue(document, type);

        // Then: the exact integer is bound.
        assertEquals(expected, show(holderValue(holder)));
    }

    static Stream<Arguments> acceptedCells() {
        return Stream.of(
                Arguments.of("string into String", "\"hello\"", String.class, "hello"),
                Arguments.of("string into enum by name", "\"RED\"", Color.class, "RED"),
                Arguments.of("string into Character", "\"x\"", Character.class, "x"),
                Arguments.of("string into Instant", "\"2024-01-02T03:04:05Z\"", Instant.class, "2024-01-02T03:04:05Z"),
                Arguments.of("string into LocalDate", "\"2024-01-02\"", LocalDate.class, "2024-01-02"),
                Arguments.of("string into LocalTime", "\"03:04:05\"", LocalTime.class, "03:04:05"),
                Arguments.of(
                        "string into LocalDateTime",
                        "\"2024-01-02T03:04:05\"",
                        LocalDateTime.class,
                        "2024-01-02T03:04:05"),
                Arguments.of(
                        "string into OffsetDateTime",
                        "\"2024-01-02T03:04:05Z\"",
                        OffsetDateTime.class,
                        "2024-01-02T03:04:05Z"),
                Arguments.of(
                        "string into UUID",
                        "\"123e4567-e89b-12d3-a456-426614174000\"",
                        UUID.class,
                        "123e4567-e89b-12d3-a456-426614174000"),
                Arguments.of("number into Integer", "7351", Integer.class, "7351"),
                Arguments.of("number into Long", "7351", Long.class, "7351"),
                Arguments.of("number into Double", "7351.5", Double.class, "7351.5"),
                Arguments.of("number into BigDecimal", "7351.50", BigDecimal.class, "7351.50"),
                Arguments.of("number into BigInteger", "7351", BigInteger.class, "7351"),
                Arguments.of("boolean into Boolean", "true", Boolean.class, "true"),
                Arguments.of("null into Integer", "null", Integer.class, "null"),
                Arguments.of("null into String", "null", String.class, "null"),
                Arguments.of("null into Boolean", "null", Boolean.class, "null"),
                Arguments.of("null into Instant", "null", Instant.class, "null"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("acceptedCells")
    @DisplayName("a value of the target's own JSON type binds, in a property, a list item and a map value")
    void ownTypeCellIsAccepted(String label, String token, Class<?> element, String expected) throws Exception {
        // Given: the strict mapper and a token of the target's own JSON type.
        ObjectMapper mapper = strict();
        var tf = mapper.getTypeFactory();

        // When: it is decoded as a property, a list item and a map value.
        Object property = mapper.readValue("{\"v\":" + token + "}", tf.constructParametricType(Boxed.class, element));
        Object item = mapper.readValue("[" + token + "]", tf.constructCollectionType(List.class, element));
        Object value = mapper.readValue("{\"k\":" + token + "}", tf.constructMapType(Map.class, String.class, element));

        // Then: each binds as before.
        assertAll(
                () -> assertEquals(expected, show(holderValue(property))),
                () -> assertEquals(expected, show(holderValue(item))),
                () -> assertEquals(expected, show(holderValue(value))));
    }

    @Test
    @DisplayName("a primitive component the document omits keeps its default while an explicit null is refused")
    void omittedPrimitiveKeepsDefault() throws Exception {
        // Given: the strict mapper and a record of primitive components.
        ObjectMapper mapper = strict();

        // When: a document omits all of them, and another sends an explicit null for one.
        Defaults omitted = mapper.readValue("{}", Defaults.class);
        Defaults partial = mapper.readValue("{\"i\":5}", Defaults.class);

        // Then: omission keeps the defaults and null is refused.
        assertAll(
                () -> assertEquals(new Defaults(0, false, 0.0), omitted),
                () -> assertEquals(new Defaults(5, false, 0.0), partial),
                () -> assertThrows(
                        MismatchedInputException.class, () -> mapper.readValue("{\"i\":null}", Defaults.class)),
                () -> assertThrows(
                        MismatchedInputException.class, () -> mapper.readValue("{\"b\":null}", Defaults.class)),
                () -> assertThrows(
                        MismatchedInputException.class, () -> mapper.readValue("{\"d\":null}", Defaults.class)));
    }

    @Test
    @DisplayName("a JSON number binds into a Duration, which keeps its numeric form")
    void durationKeepsNumericForm() throws Exception {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();

        // When: a JSON number is decoded into a Duration.
        Boxed<?> read = mapper.readValue(
                "{\"v\":5}", mapper.getTypeFactory().constructParametricType(Boxed.class, Duration.class));

        // Then: it binds.
        assertInstanceOf(Duration.class, read.v());
    }

    @Test
    @DisplayName("an annotated decimal still reads a JSON string while the unannotated sibling refuses one")
    void annotatedDecimalStringIsExempt() throws Exception {
        // Given: the strict mapper and a record with an annotated and an unannotated BigDecimal.
        ObjectMapper mapper = strict();

        // When: the annotated property gets a string, and then the unannotated one gets a string too.
        Priced ok = mapper.readValue("{\"annotated\":\"12.50\",\"plain\":12.50}", Priced.class);
        MismatchedInputException failure = assertThrows(
                MismatchedInputException.class,
                () -> mapper.readValue("{\"annotated\":\"12.50\",\"plain\":\"12.50\"}", Priced.class));

        // Then: the annotated string binds exactly and the unannotated string names the target and not the value.
        assertAll(
                () -> assertEquals(new BigDecimal("12.50"), ok.annotated()),
                () -> assertEquals(new BigDecimal("12.50"), ok.plain()),
                () -> assertTrue(originalMessage(failure).contains("BigDecimal"), originalMessage(failure)),
                () -> assertValueFree(failure, "12.50"));
    }

    @Test
    @DisplayName("a CharSequence target is a string target: a number or boolean is refused like for a String")
    void charSequenceRefusesNonStrings() throws Exception {
        // Given: the strict mapper, a CharSequence property and a String property.
        ObjectMapper mapper = strict();

        // When: a number and a boolean are decoded into each.
        for (String token : List.of("5", "true")) {
            MismatchedInputException forString = assertThrows(
                    MismatchedInputException.class, () -> mapper.readValue("{\"c\":" + token + "}", Text.class));
            MismatchedInputException forChars = assertThrows(
                    MismatchedInputException.class, () -> mapper.readValue("{\"c\":" + token + "}", Chars.class));

            // Then: the CharSequence refusal names the same token kind as the String one and quotes no value.
            List<String> kind = token.equals("5") ? NUMBER_KIND : BOOLEAN_KIND;
            String stringMessage = originalMessage(forString).toLowerCase(Locale.ROOT);
            String charsMessage = originalMessage(forChars).toLowerCase(Locale.ROOT);
            assertAll(
                    () -> assertTrue(kind.stream().anyMatch(stringMessage::contains), stringMessage),
                    () -> assertTrue(kind.stream().anyMatch(charsMessage::contains), charsMessage),
                    () -> assertValueFree(forChars, token.equals("5") ? "5" : null));
        }

        // And: a string still binds.
        assertEquals("x", mapper.readValue("{\"c\":\"x\"}", Chars.class).c().toString());
    }

    // --- TP-002 (AC-030): non-finite reads ---

    private static List<Refusal> nonFiniteReads(ObjectMapper m) {
        List<Target> floating = all(List.of(DOUBLE, FLOAT, DOUBLE_ARR, FLOAT_ARR), FLOATING_BOXED);
        List<Cell> cells = List.of(
                cell("string NaN", "\"NaN\"", STRING_KIND, "NaN", floating),
                cell("string Infinity", "\"Infinity\"", STRING_KIND, "Infinity", floating),
                cell("string -Infinity", "\"-Infinity\"", STRING_KIND, "Infinity", floating),
                cell(
                        "1e400",
                        "1e400",
                        NUMBER_KIND,
                        "1e400",
                        List.of(
                                DOUBLE,
                                DOUBLE_ARR,
                                FLOAT,
                                FLOAT_ARR,
                                boxed(Double.class),
                                boxed(OptionalDouble.class))),
                cell(
                        "-1e400",
                        "-1e400",
                        NUMBER_KIND,
                        "1e400",
                        List.of(
                                DOUBLE,
                                DOUBLE_ARR,
                                FLOAT,
                                FLOAT_ARR,
                                boxed(Double.class),
                                boxed(OptionalDouble.class))),
                cell("1e39", "1e39", NUMBER_KIND, "1e39", List.of(FLOAT, FLOAT_ARR, boxed(Float.class))));
        return expand(m, cells);
    }

    static Stream<Arguments> nonFiniteReadRefusals() {
        return nonFiniteReads(strict()).stream().map(r -> Arguments.of(r.label(), r));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonFiniteReadRefusals")
    @DisplayName("a non-finite string or a number that is not finite in the target type is refused value-free")
    void nonFiniteReadIsRefused(String label, Refusal refusal) {
        // Given: the strict mapper and a floating-point position holding a non-finite value.
        ObjectMapper mapper = strict();

        // When: the document is decoded.
        MismatchedInputException failure = assertThrows(
                MismatchedInputException.class, () -> mapper.readValue(refusal.document(), refusal.type()));

        // Then: the message names the target type and neither it nor a cause quotes the value.
        String message = originalMessage(failure).toLowerCase(Locale.ROOT);
        assertAll(
                () -> assertTrue(
                        message.contains(refusal.target().named().toLowerCase(Locale.ROOT)),
                        () -> "must name target type " + refusal.target().named() + ": " + message),
                () -> assertValueFree(failure, refusal.cell().forbidden()));
    }

    static Stream<Arguments> bareNonFiniteTokens() {
        List<Arguments> out = new ArrayList<>();
        for (String token : List.of("NaN", "Infinity", "-Infinity")) {
            out.add(Arguments.of(token + " into double", "{\"v\":" + token + "}", DoubleP.class));
            out.add(Arguments.of(token + " into double[]", "{\"v\":[" + token + "]}", DoubleArr.class));
            out.add(Arguments.of(token + " into float", "{\"v\":" + token + "}", FloatP.class));
            out.add(Arguments.of(token + " into untyped", token, Object.class));
            out.add(Arguments.of(token + " into untyped property", "{\"value\":" + token + "}", Untyped.class));
            out.add(Arguments.of(token + " into tree", token, JsonNode.class));
            out.add(Arguments.of(token + " into Map", "{\"k\":" + token + "}", Map.class));
            out.add(Arguments.of(token + " into JsonObject member", "{\"k\":" + token + "}", JsonObject.class));
            out.add(Arguments.of(token + " into JsonArray member", "[" + token + "]", JsonArray.class));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bareNonFiniteTokens")
    @DisplayName("a bare non-finite token is refused at every position")
    void bareNonFiniteTokenIsRefused(String label, String document, Class<?> type) {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();

        // When / Then: the document is refused.
        assertThrows(JsonProcessingException.class, () -> mapper.readValue(document, type));
    }

    // --- TP-002: non-finite writes ---

    static Stream<Arguments> nonFiniteWrites() {
        List<Arguments> out = new ArrayList<>();
        for (double d : new double[] {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            float f = (float) d;
            String n = Double.toString(d);
            out.add(Arguments.of("double property " + n, new DoubleP(d)));
            out.add(Arguments.of("float property " + n, new FloatP(f)));
            out.add(Arguments.of("Double boxed property " + n, new Boxed<>(d)));
            out.add(Arguments.of("double[] " + n, new DoubleArr(new double[] {1.0, d})));
            out.add(Arguments.of("double[] root " + n, new double[] {d}));
            out.add(Arguments.of("float[] " + n, new FloatArr(new float[] {1.0f, f})));
            out.add(Arguments.of("List<Double> " + n, List.of(1.0, d)));
            out.add(Arguments.of("Map value " + n, Map.of("k", d)));
            out.add(Arguments.of("Object value " + n, new Untyped(d)));
            out.add(Arguments.of("DoubleNode root " + n, DoubleNode.valueOf(d)));
            out.add(Arguments.of("FloatNode root " + n, FloatNode.valueOf(f)));
            out.add(Arguments.of(
                    "ObjectNode with DoubleNode " + n,
                    JsonNodeFactory.instance.objectNode().set("k", DoubleNode.valueOf(d))));
            out.add(Arguments.of("JsonObject member " + n, new JsonObject().put("k", d)));
            out.add(Arguments.of(
                    "JsonArray member " + n, new JsonArray().add(1.0).add(d)));
            out.add(Arguments.of("JsonObject float member " + n, new JsonObject().put("k", f)));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonFiniteWrites")
    @DisplayName("writing a non-finite number fails at the generator with a message naming the rule")
    void nonFiniteWriteFails(String label, Object value) {
        // Given: the strict mapper and a value holding a non-finite number.
        ObjectMapper mapper = strict();

        // When: it is written.
        JsonProcessingException failure =
                assertThrows(JsonProcessingException.class, () -> mapper.writeValueAsString(value));

        // Then: the message names the finite rule and neither it nor a cause quotes the value.
        assertAll(
                () -> assertTrue(
                        originalMessage(failure).toLowerCase(Locale.ROOT).contains("finite"),
                        () -> "must name the rule: " + originalMessage(failure)),
                () -> assertValueFree(failure, "NaN"),
                () -> assertValueFree(failure, "Infinity"));
    }

    @Test
    @DisplayName("finite double and float values write and read as plain JSON numbers")
    void finiteNumbersRoundTrip() throws Exception {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();

        // When: finite values are written and read back.
        String json = mapper.writeValueAsString(new Object[] {1.5, 2.5f, new double[] {0.25, -3.0}});
        DoubleP read = mapper.readValue("{\"v\":1.5}", DoubleP.class);
        FloatP readFloat = mapper.readValue("{\"v\":2.5}", FloatP.class);

        // Then: they are plain numbers.
        assertAll(
                () -> assertEquals("[1.5,2.5,[0.25,-3.0]]", json),
                () -> assertEquals(1.5, read.v()),
                () -> assertEquals(2.5f, readFloat.v()));
    }

    @Test
    @DisplayName("a tree holding a decimal whose plain form exceeds 1,000 characters fails to write")
    void oversizedDecimalNodeFailsToWrite() {
        // Given: the strict mapper and trees holding a DecimalNode of plain form 1,001 characters.
        ObjectMapper mapper = strict();
        ObjectNode member =
                JsonNodeFactory.instance.objectNode().set("v", DecimalNode.valueOf(new BigDecimal("1E+1000")));
        JsonNode root = DecimalNode.valueOf(new BigDecimal("1E+1000"));

        // When / Then: each write fails, and a node of 1,000 characters writes.
        assertAll(
                () -> assertThrows(JsonProcessingException.class, () -> mapper.writeValueAsString(member)),
                () -> assertThrows(JsonProcessingException.class, () -> mapper.writeValueAsString(root)),
                () -> assertEquals(
                        1000,
                        mapper.writeValueAsString(DecimalNode.valueOf(new BigDecimal("1E+999")))
                                .length()));
    }
}
