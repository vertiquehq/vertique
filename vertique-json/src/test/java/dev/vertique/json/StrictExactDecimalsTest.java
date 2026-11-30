// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import dev.vertique.core.json.JsonProfileId;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The {@code vertique-strict} profile writes and reads decimals as plain JSON numbers, binds untyped
 * decimals as exact {@link BigDecimal}, refuses to write an oversized decimal, keeps bounded plain-form
 * map keys and declares no schema override.
 */
class StrictExactDecimalsTest {

    record Quote(BigDecimal price, Optional<BigDecimal> discount) {}

    record Scaled(BigDecimal value) {}

    record Plain(BigDecimal price) {}

    record Tolerant(String name) {}

    private static ObjectMapper profileMapper(String id) {
        return Jackson2JsonProfileCodec.objectMapper(
                new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of(id)));
    }

    private static ObjectMapper strict() {
        return profileMapper("vertique-strict");
    }

    // --- Typed decimals (typed read and write as plain numbers) ---

    @Test
    @DisplayName("typed decimals are written as plain JSON numbers and an empty Optional is omitted")
    void typedDecimalsAreWrittenAsPlainNumbers() throws Exception {
        // Given: the strict mapper, a quote with price 12.50 and discount 0.1000, one with no discount
        // and a value 1E+3.
        ObjectMapper mapper = strict();

        // When: they are encoded.
        String full =
                mapper.writeValueAsString(new Quote(new BigDecimal("12.50"), Optional.of(new BigDecimal("0.1000"))));
        String noDiscount = mapper.writeValueAsString(new Quote(new BigDecimal("12.50"), Optional.empty()));
        String exponent = mapper.writeValueAsString(new Scaled(new BigDecimal("1E+3")));

        // Then: numbers with their scale, never strings or scientific notation.
        assertAll(
                () -> assertEquals("{\"price\":12.50,\"discount\":0.1000}", full),
                () -> assertEquals("{\"price\":12.50}", noDiscount),
                () -> assertEquals("{\"value\":1000}", exponent));
    }

    @Test
    @DisplayName("a decimal number decodes exactly with its scale and a JSON string is a mismatched input")
    void typedDecimalsReadFromNumbersOnly() throws Exception {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();

        // When: a number and a quoted number are decoded into a BigDecimal property.
        Plain fromNumber = mapper.readValue("{\"price\":12.50}", Plain.class);

        // Then: the number keeps its scale, and the string is refused.
        assertEquals(new BigDecimal("12.50"), fromNumber.price());
        assertEquals(2, fromNumber.price().scale());
        assertThrows(MismatchedInputException.class, () -> mapper.readValue("{\"price\":\"12.50\"}", Plain.class));
    }

    @Test
    @DisplayName("every other vertique default behaves as under vertique: unknown properties and Optional support")
    void otherVertiqueDefaultsAreKept() throws Exception {
        // Given: the strict and the vertique mappers.
        ObjectMapper strict = strict();
        ObjectMapper vertique = profileMapper("vertique");
        String json = "{\"name\":\"a\",\"unknown\":1}";

        // When: a document with an unknown property is decoded under each and an Optional encoded.
        Exception underStrict = assertThrows(Exception.class, () -> strict.readValue(json, Tolerant.class));
        Exception underVertique = assertThrows(Exception.class, () -> vertique.readValue(json, Tolerant.class));

        // Then: the unknown property is refused the same way and Optional encodes identically.
        assertEquals(underVertique.getClass(), underStrict.getClass());
        assertEquals(vertique.writeValueAsString(Optional.of("x")), strict.writeValueAsString(Optional.of("x")));
    }

    // --- Untyped decimals ---

    private static final String UNTYPED = "{\"a\":0.1000,\"b\":[1e-7,30000000000000000000000000000.5],\"c\":1E+3}";

    private static final String UNTYPED_REENCODED =
            "{\"a\":0.1000,\"b\":[0.0000001,30000000000000000000000000000.5],\"c\":1000}";

    @Test
    @DisplayName("untyped decimals bind as BigDecimal with the scale of their text and re-encode as plain numbers")
    void untypedDecimalsAreExact() throws Exception {
        // Given: the strict mapper and a document with untyped decimals.
        ObjectMapper mapper = strict();

        // When: it is decoded into Object and Map<String,Object> and encoded again.
        Object asObject = mapper.readValue(UNTYPED, Object.class);
        Map<String, Object> asMap = mapper.readValue(UNTYPED, new TypeReference<Map<String, Object>>() {});

        // Then: every decimal is a BigDecimal with its text's scale and the re-encoded text is plain.
        for (Map<?, ?> map : List.of((Map<?, ?>) asObject, asMap)) {
            List<?> b = (List<?>) map.get("b");
            assertAll(
                    () -> assertEquals(new BigDecimal("0.1000"), map.get("a")),
                    () -> assertEquals(4, ((BigDecimal) map.get("a")).scale()),
                    () -> assertEquals(7, ((BigDecimal) b.get(0)).scale()),
                    () -> assertEquals(new BigDecimal("30000000000000000000000000000.5"), b.get(1)),
                    () -> assertEquals(-3, ((BigDecimal) map.get("c")).scale()));
        }
        assertEquals(UNTYPED_REENCODED, mapper.writeValueAsString(asObject));
        assertEquals(UNTYPED_REENCODED, mapper.writeValueAsString(asMap));
    }

    @Test
    @DisplayName("a JsonNode keeps each decimal's scale because trailing zeros are not stripped")
    void treeKeepsScale() throws Exception {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();

        // When: the document is decoded into a JsonNode and encoded again.
        JsonNode node = mapper.readValue(UNTYPED, JsonNode.class);

        // Then: 0.1000 stays at scale 4 and the re-encoded text is plain.
        assertTrue(node.get("a").isBigDecimal());
        assertEquals(4, node.get("a").decimalValue().scale());
        assertEquals(UNTYPED_REENCODED, mapper.writeValueAsString(node));
    }

    // --- Write bounds ---

    private static void assertWriteRefused(ObjectMapper mapper, BigDecimal value) {
        JsonMappingException e = assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(value));
        String message = e.getOriginalMessage();
        assertAll(
                () -> assertTrue(message.matches("(?s).*1,?000.*"), "message names the bound: " + message),
                () -> assertTrue(!message.contains("0000000000"), "message carries no digits: " + message));
    }

    @Test
    @DisplayName("a decimal over the scale or plain-length bound is refused on write with a message naming the bound")
    void oversizedDecimalIsRefusedOnWrite() {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();

        // When / Then: scale 1,001, scale -1,001 and a 1,001-character plain form are each refused.
        assertWriteRefused(mapper, BigDecimal.ONE.scaleByPowerOfTen(-1001));
        assertWriteRefused(mapper, new BigDecimal("1E+1001"));
        assertWriteRefused(mapper, new BigDecimal("1E+1000"));
    }

    @Test
    @DisplayName("a refused scale is reported with the offending scale, and the bound, but not the value")
    void scaleRefusalNamesTheScale() {
        // Given: the strict mapper and 1E+1001, whose scale is -1001.
        ObjectMapper mapper = strict();

        // When: it is written.
        JsonMappingException e =
                assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(new BigDecimal("1E+1001")));

        // Then: the message holds the scale as a number and still names the bound.
        String message = e.getOriginalMessage();
        assertAll(
                () -> assertTrue(message.contains("-1001") || message.contains("1001"), "names the scale: " + message),
                () -> assertTrue(message.matches("(?s).*1,?000.*"), "names the bound: " + message),
                () -> assertTrue(!message.contains("E+"), "no value text: " + message));
    }

    @Test
    @DisplayName("a refused plain length is reported with the computed length, and the bound, but not the digits")
    void lengthRefusalNamesThePlainLength() {
        // Given: the strict mapper and a value of scale 0 whose plain form is 1,001 digits long.
        ObjectMapper mapper = strict();
        BigDecimal oversized = new BigDecimal("1E+1000");
        assertEquals(1001, oversized.toPlainString().length());

        // When: it is written.
        JsonMappingException e = assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(oversized));

        // Then: the message holds the plain length and the bound, and none of the digits.
        String message = e.getOriginalMessage();
        assertAll(
                () -> assertTrue(message.contains("1001"), "names the plain length: " + message),
                () -> assertTrue(message.matches("(?s).*1,?000.*"), "names the bound: " + message),
                () -> assertTrue(!message.contains("0000000000"), "carries no digits: " + message));
    }

    @Test
    @DisplayName("decimals whose plain form fits in 1,000 characters write as plain numbers and read back equal")
    void decimalsAtTheBoundRoundTrip() throws Exception {
        // Given: the strict mapper, a scale-998 value ("0." and 998 digits) and 1E+999 (1,000 digits).
        ObjectMapper mapper = strict();
        BigDecimal smallest = BigDecimal.ONE.scaleByPowerOfTen(-998);
        BigDecimal largest = new BigDecimal("1E+999");

        // When: each is written and read back.
        String smallText = mapper.writeValueAsString(smallest);
        String largeText = mapper.writeValueAsString(largest);

        // Then: the text is the plain form and the value is equal.
        assertEquals(smallest.toPlainString(), smallText);
        assertEquals(largest.toPlainString(), largeText);
        assertEquals(smallest, mapper.readValue(smallText, BigDecimal.class));
        assertEquals(0, largest.compareTo(mapper.readValue(largeText, BigDecimal.class)));
    }

    // --- Map keys ---

    @Test
    @DisplayName("a BigDecimal map key is written in plain form and read back; an exponent key is refused")
    void mapKeysStayBoundedPlainForm() throws Exception {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();
        TypeReference<Map<BigDecimal, String>> keyed = new TypeReference<>() {};

        // When: a map keyed by 1E-7 is encoded, and plain and exponent keys are decoded.
        String encoded = mapper.writeValueAsString(Map.of(new BigDecimal("1E-7"), "a"));
        Map<BigDecimal, String> plain = mapper.readValue("{\"0.0000001\":\"a\"}", keyed);
        JsonMappingException exponent =
                assertThrows(JsonMappingException.class, () -> mapper.readValue("{\"1E-7\":\"a\"}", keyed));

        // Then: the key is plain, reads back equal, and the refusal names no key text.
        assertEquals("{\"0.0000001\":\"a\"}", encoded);
        assertEquals(Map.of(new BigDecimal("1E-7"), "a"), plain);
        assertTrue(!exponent.getOriginalMessage().contains("1E-7"), exponent.getOriginalMessage());
    }

    @Test
    @DisplayName("Map<String,BigDecimal> values are written as plain numbers and read from numbers only")
    void mapValuesAreNumbers() throws Exception {
        // Given: the strict mapper.
        ObjectMapper mapper = strict();
        TypeReference<Map<String, BigDecimal>> valued = new TypeReference<>() {};

        // When: a map is encoded and number and string values decoded.
        String encoded = mapper.writeValueAsString(Map.of("k", new BigDecimal("1.50")));
        Map<String, BigDecimal> read = mapper.readValue("{\"k\":1.50}", valued);

        // Then: numbers round-trip with scale and a string value is refused.
        assertEquals("{\"k\":1.50}", encoded);
        assertEquals(2, read.get("k").scale());
        assertThrows(MismatchedInputException.class, () -> mapper.readValue("{\"k\":\"1.50\"}", valued));
    }

    // --- Schema overrides ---

    @Test
    @DisplayName("the system, vertique and vertique-strict profile codecs declare no schema override")
    void noBuiltInProfileDeclaresAnOverride() {
        // Given: the three built-in profile codecs.
        // When: their overrides are listed.
        // Then: every list is empty.
        assertAll(
                () -> assertTrue(
                        new SystemJsonProfileCodec().jsonSchemaTypeOverrides().isEmpty()),
                () -> assertTrue(
                        new VertiqueJsonProfileCodec().jsonSchemaTypeOverrides().isEmpty()),
                () -> assertTrue(new VertiqueStrictJsonProfileCodec()
                        .jsonSchemaTypeOverrides()
                        .isEmpty()));
    }

    @Test
    @DisplayName("an untyped decimal in a Map<String,Object> is an exact BigDecimal")
    void untypedMapValueIsBigDecimal() throws Exception {
        // Given: the strict mapper and a single decimal.
        // When: it is decoded into an untyped map value.
        Map<String, Object> map = strict().readValue("{\"d\":1.5}", new TypeReference<>() {});

        // Then: it is a BigDecimal, not a double.
        assertInstanceOf(BigDecimal.class, map.get("d"));
    }
}
