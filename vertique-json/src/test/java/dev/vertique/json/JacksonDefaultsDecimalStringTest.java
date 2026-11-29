// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.DefaultDeserializationContext;
import dev.vertique.core.json.JsonProfileId;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Verifies that the default mappers register no decimal-string serializer or deserializer for a type:
 * the {@code system} and {@code vertique} profiles and a mapper prepared by
 * {@link JacksonDefaults#applySystem(ObjectMapper)} keep Jackson's stock wire shape for an unannotated
 * {@code BigDecimal} and {@code String}, and reach no decimal-string serde through the module list or a
 * type lookup. The string serdes bind only through {@link DecimalString}.
 */
class JacksonDefaultsDecimalStringTest {

    public static class Plain {
        public BigDecimal amount;
        public String label;
    }

    private static ObjectMapper profile(String id) {
        return Jackson2JsonProfileCodec.objectMapper(
                new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of(id)));
    }

    static Stream<Arguments> defaultMappers() {
        return Stream.of(
                Arguments.of("system", profile("system")),
                Arguments.of("vertique", profile("vertique")),
                Arguments.of("applySystem", JacksonDefaults.applySystem(new ObjectMapper())));
    }

    private static boolean isDecimalStringSerde(Class<?> type) {
        String name = type.getName();
        return name.contains("DecimalString") || name.contains("BigDecimalAsString") || name.contains("StrictString");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("defaultMappers")
    @DisplayName("no registered module is a decimal-string module")
    void noDecimalStringModuleIsRegistered(String name, ObjectMapper mapper) {
        List<String> ids = new ArrayList<>();
        for (Object id : mapper.getRegisteredModuleIds()) {
            ids.add(String.valueOf(id));
        }

        for (String id : ids) {
            assertFalse(id.toLowerCase().contains("decimal"), name + " registers " + id);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("defaultMappers")
    @DisplayName("an unannotated BigDecimal is a JSON number and an unannotated String keeps its stock shape")
    void unannotatedPropertiesKeepStockWireShapes(String name, ObjectMapper mapper) throws Exception {
        // Given: an unannotated BigDecimal and String property.
        Plain value = new Plain();
        value.amount = new BigDecimal("12.50");
        value.label = "text";

        // When: written and read.
        String json = mapper.writeValueAsString(value);
        Plain back = mapper.readValue(json, Plain.class);

        // Then: the BigDecimal is a number, the String a string, and both round trip.
        assertEquals("{\"amount\":12.50,\"label\":\"text\"}", json);
        assertEquals(new BigDecimal("12.50"), back.amount);
        assertEquals("text", back.label);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("defaultMappers")
    @DisplayName("looking up BigDecimal and String serdes never reaches a decimal-string serde")
    void typeLookupsNeverReachADecimalStringSerde(String name, ObjectMapper mapper) throws Exception {
        for (Class<?> type : List.of(BigDecimal.class, String.class)) {
            JsonSerializer<?> serializer =
                    mapper.getSerializerProviderInstance().findValueSerializer(type);
            assertNotNull(serializer);
            assertFalse(isDecimalStringSerde(serializer.getClass()), name + " serializer for " + type);

            DeserializationConfig config = mapper.getDeserializationConfig();
            try (var parser = mapper.getFactory().createParser("{}")) {
                DefaultDeserializationContext context = ((DefaultDeserializationContext)
                                mapper.getDeserializationContext())
                        .createInstance(config, parser, mapper.getInjectableValues());
                JsonDeserializer<?> deserializer = context.findRootValueDeserializer(mapper.constructType(type));
                assertNotNull(deserializer);
                assertFalse(isDecimalStringSerde(deserializer.getClass()), name + " deserializer for " + type);
            }
        }
    }

    static Stream<Arguments> mappersBuiltByTheRecipe() {
        return Stream.of(
                Arguments.of("vertique", profile("vertique")),
                Arguments.of("applySystem", JacksonDefaults.applySystem(new ObjectMapper())));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mappersBuiltByTheRecipe")
    @DisplayName("Vert.x's module is the last registered module, so applySystem adds nothing after it")
    void vertxModuleIsRegisteredLast(String name, ObjectMapper mapper) {
        List<Object> ids = new ArrayList<>(mapper.getRegisteredModuleIds());

        assertEquals(VertxJsonSupport.module().getTypeId(), ids.get(ids.size() - 1), name);
    }
}
