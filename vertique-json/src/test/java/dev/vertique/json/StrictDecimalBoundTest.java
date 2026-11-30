// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.core.json.JsonProfileId;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.Serializable;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The {@code vertique-strict} profile bounds every decimal-producing read target: a scale magnitude over
 * 1,000 or a numeric token over 1,000 characters is refused on each target kind, nested and at depth,
 * while values inside the bound ({@code 0.1000}, {@code 1e-999}, {@code 12e999}) are accepted.
 */
class StrictDecimalBoundTest {

    public static class NumberBean {
        public Number n;
    }

    public static class ObjectBean {
        public Object o;
    }

    record Note(String title, JsonObject meta) {}

    record Pair(JsonArray a, JsonObject m) {}

    private static ObjectMapper strict() {
        return Jackson2JsonProfileCodec.objectMapper(
                new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of("vertique-strict")));
    }

    /**
     * One decode target: the type, how the leaf token is placed in a document (the placed leaf is the
     * given text, possibly nested), whether that leaf can be nested at depth, whether a fraction is
     * holdable, and how to reach the decoded leaf.
     */
    record Target(
            String name,
            JavaType type,
            Function<String, String> document,
            boolean nestable,
            boolean holdsFraction,
            Function<Object, Object> leaf) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static JavaType type(Class<?> raw, Class<?>... params) {
        return params.length == 0
                ? strict().getTypeFactory().constructType(raw)
                : strict().getTypeFactory().constructParametricType(raw, params);
    }

    private static Object firstLeaf(Object value) {
        Object current = value;
        while (true) {
            if (current instanceof Optional<?> o) {
                current = o.orElseThrow();
            } else if (current instanceof Map<?, ?> m) {
                current = m.values().iterator().next();
            } else if (current instanceof List<?> l) {
                current = l.get(0);
            } else if (current instanceof JsonObject jo) {
                current = jo.getMap().values().iterator().next();
            } else if (current instanceof JsonArray ja) {
                current = ja.getList().get(0);
            } else if (current instanceof NumberBean b) {
                current = b.n;
            } else if (current instanceof ObjectBean b) {
                current = b.o;
            } else if (current instanceof JsonNode n && (n.isObject() || n.isArray())) {
                current = n.elements().next();
            } else if (current instanceof JsonNode n && n.isNumber()) {
                return n.decimalValue();
            } else {
                return current;
            }
        }
    }

    private static final Function<String, String> BARE = token -> token;
    private static final Function<String, String> IN_OBJECT = token -> "{\"k\":" + token + "}";
    private static final Function<String, String> IN_ARRAY = token -> "[" + token + "]";

    private static List<Target> targets() {
        ObjectMapper m = strict();
        JavaType mapOfObject = m.getTypeFactory().constructMapType(Map.class, String.class, Object.class);
        JavaType mapOfNumber = m.getTypeFactory().constructMapType(Map.class, String.class, Number.class);
        JavaType listOfObject = m.getTypeFactory().constructCollectionType(List.class, Object.class);
        return List.of(
                new Target("BigDecimal", type(BigDecimal.class), BARE, false, true, o -> o),
                new Target(
                        "Optional<BigDecimal>",
                        type(Optional.class, BigDecimal.class),
                        BARE,
                        false,
                        true,
                        StrictDecimalBoundTest::firstLeaf),
                new Target("BigInteger", type(BigInteger.class), BARE, false, false, o -> o),
                new Target("Number", type(Number.class), BARE, false, true, o -> o),
                new Target("Object", type(Object.class), BARE, true, true, StrictDecimalBoundTest::firstLeaf),
                new Target("Serializable", type(Serializable.class), BARE, false, true, o -> o),
                new Target("Comparable", type(Comparable.class), BARE, false, true, o -> o),
                new Target("Map<String,Object>", mapOfObject, IN_OBJECT, true, true, StrictDecimalBoundTest::firstLeaf),
                new Target(
                        "Map<String,Number>", mapOfNumber, IN_OBJECT, false, true, StrictDecimalBoundTest::firstLeaf),
                new Target("List<Object>", listOfObject, IN_ARRAY, true, true, StrictDecimalBoundTest::firstLeaf),
                new Target(
                        "POJO with a Number field",
                        type(NumberBean.class),
                        t -> "{\"n\":" + t + "}",
                        false,
                        true,
                        StrictDecimalBoundTest::firstLeaf),
                new Target(
                        "POJO with an Object field",
                        type(ObjectBean.class),
                        t -> "{\"o\":" + t + "}",
                        true,
                        true,
                        StrictDecimalBoundTest::firstLeaf),
                new Target("JsonNode", type(JsonNode.class), BARE, true, true, StrictDecimalBoundTest::firstLeaf),
                new Target(
                        "ObjectNode", type(ObjectNode.class), IN_OBJECT, true, true, StrictDecimalBoundTest::firstLeaf),
                new Target("ArrayNode", type(ArrayNode.class), IN_ARRAY, true, true, StrictDecimalBoundTest::firstLeaf),
                new Target(
                        "JsonObject", type(JsonObject.class), IN_OBJECT, true, true, StrictDecimalBoundTest::firstLeaf),
                new Target("JsonArray", type(JsonArray.class), IN_ARRAY, true, true, StrictDecimalBoundTest::firstLeaf),
                new Target(
                        "Optional<Object>",
                        type(Optional.class, Object.class),
                        BARE,
                        true,
                        true,
                        StrictDecimalBoundTest::firstLeaf),
                new Target(
                        "Optional<JsonNode>",
                        type(Optional.class, JsonNode.class),
                        BARE,
                        true,
                        true,
                        StrictDecimalBoundTest::firstLeaf),
                new Target(
                        "Optional<Map<String,Object>>",
                        m.getTypeFactory().constructParametricType(Optional.class, mapOfObject),
                        IN_OBJECT,
                        true,
                        true,
                        StrictDecimalBoundTest::firstLeaf));
    }

    /** Wraps the token {@code depth} times, alternating objects and arrays. */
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

    private static String documentFor(Target target, String token, int depth) {
        // The target's own wrapper surrounds a leaf that is itself nested depth levels deep.
        return target.document().apply(depth == 0 ? token : nest(token, depth));
    }

    private static final String LONG_TOKEN = "1" + "0".repeat(1000);

    private static final List<String> OVERSIZED = List.of("1e-1001", "1e1001", LONG_TOKEN);

    private static final int[] DEPTHS = {0, 1, 10, 500};

    static Stream<Arguments> rejectedCases() {
        List<Arguments> cases = new ArrayList<>();
        for (Target target : targets()) {
            for (String token : OVERSIZED) {
                for (int depth : DEPTHS) {
                    if (depth > 0 && !target.nestable()) {
                        continue;
                    }
                    cases.add(Arguments.of(
                            target.name() + " @depth " + depth + " token " + abbreviated(token), target, token, depth));
                }
            }
        }
        return cases.stream();
    }

    private static String abbreviated(String token) {
        return token.length() > 20 ? token.length() + " chars" : token;
    }

    private static boolean isBoundRejection(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof StreamConstraintsException || t instanceof MismatchedInputException) {
                return true;
            }
        }
        return false;
    }

    private static void assertRejectedNamingNoValue(Exception e, String token) {
        assertTrue(isBoundRejection(e), "expected a bound rejection but was " + e);
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t instanceof JsonProcessingException jpe ? jpe.getOriginalMessage() : t.getMessage();
            assertTrue(
                    message == null || !message.contains(token.length() > 20 ? "0000000000" : token),
                    "message must not echo the number text: " + message);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedCases")
    @DisplayName("an oversized decimal is refused on every target kind, nested and at depth")
    void oversizedDecimalIsRefused(String name, Target target, String token, int depth) {
        // Given: the strict mapper and a document placing an oversized number in the target.
        ObjectMapper mapper = strict();
        String json = documentFor(target, token, depth);

        // When: the document is decoded into the target.
        Exception e = assertThrows(Exception.class, () -> mapper.readValue(json, target.type()));

        // Then: it is a bound rejection that names no number text.
        assertRejectedNamingNoValue(e, token);
    }

    // --- An exponent beyond int range ---

    private static final List<String> OVERFLOWING_EXPONENTS = List.of("1e99999999999", "-1.5e-99999999999");

    /** A decode target and the document that places the token in it. */
    record Overflow(String name, JavaType type, Function<String, String> document) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Arguments> overflowingExponentCases() {
        ObjectMapper m = strict();
        List<Overflow> targets = List.of(
                new Overflow("BigDecimal", type(BigDecimal.class), BARE),
                new Overflow("Number", type(Number.class), BARE),
                new Overflow("BigInteger", type(BigInteger.class), BARE),
                new Overflow("long", m.constructType(long.class), BARE),
                new Overflow("int", m.constructType(int.class), BARE),
                new Overflow("Object", type(Object.class), BARE),
                new Overflow("JsonNode", type(JsonNode.class), BARE),
                new Overflow(
                        "JsonObject field", type(Note.class), t -> "{\"title\":\"t\",\"meta\":{\"k\":" + t + "}}"));
        List<Arguments> cases = new ArrayList<>();
        for (Overflow target : targets) {
            for (String token : OVERFLOWING_EXPONENTS) {
                cases.add(Arguments.of(target.name() + " token " + token, target, token));
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("overflowingExponentCases")
    @DisplayName("a number whose exponent overflows int is refused without quoting the number text")
    void overflowingExponentIsRefusedWithoutQuotingIt(String name, Overflow target, String token) {
        // Given: the strict mapper and a document placing a number with an exponent beyond int range in the target.
        ObjectMapper mapper = strict();

        // When: the document is decoded.
        Exception e = assertThrows(
                Exception.class, () -> mapper.readValue(target.document().apply(token), target.type()));

        // Then: neither the exception nor any cause quotes the exponent digits.
        for (Throwable t = e; t != null; t = t.getCause()) {
            String original = t instanceof JsonProcessingException jpe ? jpe.getOriginalMessage() : null;
            for (String message : new String[] {original, t.getMessage()}) {
                assertTrue(
                        message == null || !message.contains("99999999999"),
                        () -> "message must not echo the number text: " + message);
            }
        }
    }

    @Test
    @DisplayName("converting a non-finite double into BigDecimal or BigInteger is refused as non-finite")
    void nonFiniteConversionIsRefusedAsNonFinite() {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();

        for (double value : new double[] {Double.NaN, Double.POSITIVE_INFINITY}) {
            for (Class<?> target : List.of(BigDecimal.class, BigInteger.class)) {
                // When: an in-memory non-finite double is converted to the exact type.
                Exception e = assertThrows(IllegalArgumentException.class, () -> mapper.convertValue(value, target));

                // Then: the refusal says the number is not finite, not that it exceeds the scale bound.
                boolean named = false;
                for (Throwable t = e; t != null; t = t.getCause()) {
                    named |= t.getMessage() != null && t.getMessage().contains("non-finite");
                }
                assertTrue(named, () -> "refusal must name a non-finite number: " + e.getMessage());
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonStringTargets")
    @DisplayName("a quoted oversized number into a Number target is refused")
    void quotedOversizedNumberIsRefused(String name, Target target) {
        // Given: the strict mapper and an oversized number in a JSON string.
        ObjectMapper mapper = strict();

        // When / Then: decoding the quoted text into the Number target is refused.
        for (String token : OVERSIZED) {
            Exception e = assertThrows(Exception.class, () -> mapper.readValue("\"" + token + "\"", target.type()));
            assertRejectedNamingNoValue(e, token);
        }
    }

    static Stream<Arguments> nonStringTargets() {
        return targets().stream()
                .filter(t -> t.name().equals("Number")
                        || t.name().equals("BigDecimal")
                        || t.name().equals("BigInteger"))
                .map(t -> Arguments.of(t.name(), t));
    }

    // --- Accepted values ---

    static Stream<Arguments> acceptedCases(String token) {
        List<Arguments> cases = new ArrayList<>();
        for (Target target : targets()) {
            if (!target.holdsFraction() && !token.equals("12e999")) {
                continue;
            }
            for (int depth : DEPTHS) {
                if (depth > 0 && !target.nestable()) {
                    continue;
                }
                cases.add(Arguments.of(target.name() + " @depth " + depth, target, depth));
            }
        }
        return cases.stream();
    }

    static Stream<Arguments> trailingZeroCases() {
        return acceptedCases("0.1000");
    }

    static Stream<Arguments> smallScaleCases() {
        return acceptedCases("1e-999");
    }

    static Stream<Arguments> largeExponentCases() {
        return acceptedCases("12e999");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("trailingZeroCases")
    @DisplayName("0.1000 is accepted on every decimal-holding target and keeps scale 4")
    void trailingZerosAreKept(String name, Target target, int depth) throws Exception {
        // Given: the strict mapper and 0.1000 placed in the target.
        // When: it is decoded.
        Object result = strict().readValue(documentFor(target, "0.1000", depth), target.type());

        // Then: the leaf is a BigDecimal of scale 4.
        BigDecimal leaf = assertInstanceOf(BigDecimal.class, target.leaf().apply(result));
        assertEquals(4, leaf.scale());
        assertEquals(new BigDecimal("0.1000"), leaf);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("smallScaleCases")
    @DisplayName("1e-999 is accepted on every decimal-holding target")
    void smallestScaleIsAccepted(String name, Target target, int depth) throws Exception {
        // Given: the strict mapper and 1e-999 placed in the target.
        // When: it is decoded.
        Object result = strict().readValue(documentFor(target, "1e-999", depth), target.type());

        // Then: the leaf is the exact value, scale 999.
        BigDecimal leaf = assertInstanceOf(BigDecimal.class, target.leaf().apply(result));
        assertEquals(0, new BigDecimal("1e-999").compareTo(leaf));
        assertEquals(999, leaf.scale());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("largeExponentCases")
    @DisplayName("12e999, an integral value, is accepted on every target including BigInteger")
    void largeIntegralExponentIsAccepted(String name, Target target, int depth) throws Exception {
        // Given: the strict mapper and 12e999 placed in the target.
        // When: it is decoded.
        Object result = strict().readValue(documentFor(target, "12e999", depth), target.type());

        // Then: the leaf holds the integral value 12 * 10^999.
        Object leaf = target.leaf().apply(result);
        assertNotNull(leaf);
        BigInteger expected = new BigDecimal("12e999").toBigIntegerExact();
        if (leaf instanceof BigInteger bi) {
            assertEquals(expected, bi);
        } else {
            assertEquals(0, new BigDecimal(expected).compareTo((BigDecimal) leaf));
        }
    }

    @Test
    @DisplayName("a JSON string into a BigDecimal, Number or BigInteger target at an unannotated position is refused")
    void quotedNumbersAreRefusedOnNumberTargets() {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();

        // When / Then: a quoted ordinary number is refused by each number target.
        for (Class<?> target : List.of(BigDecimal.class, Number.class, BigInteger.class)) {
            Exception e = assertThrows(Exception.class, () -> mapper.readValue("\"12.50\"", target));
            assertTrue(isBoundRejection(e), "expected a rejection for " + target + " but was " + e);
        }
    }

    // --- Nested Vert.x members ---

    @Test
    @DisplayName("a nested JsonObject or JsonArray member holding 1e-1001 or a repeated key is refused")
    void nestedVertxMembersAreBounded() {
        // Given: the strict mapper and documents whose JsonObject or JsonArray member is invalid.
        ObjectMapper mapper = strict();

        // When / Then: each is rejected.
        assertRejectedNamingNoValue(
                assertThrows(
                        Exception.class,
                        () -> mapper.readValue("{\"meta\":{\"d\":1e-1001},\"title\":\"a\"}", Note.class)),
                "1e-1001");
        assertRejectedNamingNoValue(
                assertThrows(Exception.class, () -> mapper.readValue("{\"a\":[[1e-1001]],\"m\":{}}", Pair.class)),
                "1e-1001");
        assertRejectedNamingNoValue(
                assertThrows(Exception.class, () -> mapper.readValue("{\"m\":{\"x\":{\"d\":1e-1001}}}", Pair.class)),
                "1e-1001");
        assertThrows(
                Exception.class, () -> mapper.readValue("{\"meta\":{\"k\":1,\"k\":2},\"title\":\"a\"}", Note.class));
        assertThrows(Exception.class, () -> mapper.readValue("{\"m\":{\"x\":{\"k\":1,\"k\":2}}}", Pair.class));
    }

    @Test
    @DisplayName("a valid nested member binds as a plain Map or List, not as a JsonObject or JsonArray")
    void validNestedMembersBindAsPlainContainers() throws Exception {
        // Given: the strict mapper and documents with valid nested members.
        ObjectMapper mapper = strict();

        // When: they are decoded.
        Note note = mapper.readValue("{\"meta\":{\"k\":{\"x\":0.1000},\"l\":[1]},\"title\":\"a\"}", Note.class);
        Pair pair = mapper.readValue("{\"a\":[{\"x\":1},[2]],\"m\":{}}", Pair.class);

        // Then: nested members are Map and List and the decimal is exact.
        assertEquals("a", note.title());
        Map<?, ?> k = assertInstanceOf(Map.class, note.meta().getMap().get("k"));
        assertEquals(4, ((BigDecimal) k.get("x")).scale());
        assertInstanceOf(List.class, note.meta().getMap().get("l"));
        assertInstanceOf(Map.class, pair.a().getList().get(0));
        assertInstanceOf(List.class, pair.a().getList().get(1));
    }

    // --- Depth ---

    @Test
    @DisplayName("a 1,000-deep untyped strict decode succeeds on a thread with a 512 KB stack")
    void deepUntypedDecodeNeedsNoDeepStack() throws Exception {
        // Given: a document nested 1,000 levels deep and the strict mapper.
        ObjectMapper mapper = strict();
        String json = nest("0.1000", 1000);
        AtomicReference<Object> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        // When: it is decoded into Object on a thread with a 512 KB stack.
        Thread thread = new Thread(
                null,
                () -> {
                    try {
                        result.set(mapper.readValue(json, Object.class));
                    } catch (Throwable t) {
                        failure.set(t);
                    }
                },
                "deep-decode",
                512 * 1024);
        thread.start();
        thread.join();

        // Then: it succeeds and the innermost decimal is exact.
        assertEquals(null, failure.get(), () -> String.valueOf(failure.get()));
        Object leaf = result.get();
        while (leaf instanceof Map<?, ?> m || leaf instanceof List<?>) {
            leaf = leaf instanceof Map<?, ?> m ? m.values().iterator().next() : ((List<?>) leaf).get(0);
        }
        assertEquals(new BigDecimal("0.1000"), leaf);
    }
}
