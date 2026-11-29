// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.openapi;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContextImpl;
import io.swagger.v3.core.jackson.ModelResolver;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.media.Schema;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.Iterator;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VertxJsonModelConverter}: it resolves Vert.x's {@code JsonObject} and {@code
 * JsonArray} to the plain object and array they serialize as, and passes every other type on to the
 * next converter in the chain.
 */
class VertxJsonModelConverterTest {

    /** A record with a plain member, which the converter must leave to swagger-core's own resolver. */
    record Named(String name) {}

    private static String resolveWith(List<ModelConverter> converters, Class<?> type) {
        Schema<?> schema = new ModelConverterContextImpl(converters).resolve(new AnnotatedType().type(type));
        assertNotNull(schema, () -> "the chain resolves " + type.getName());
        return Json.pretty(schema);
    }

    @Test
    @DisplayName("resolve() maps JsonObject to a plain object and JsonArray to an array of anything")
    void resolvesWrappersAsPlainObjectAndArray() {
        // Given: swagger-core's resolver with the converter configured ahead of it
        List<ModelConverter> chain = List.of(new VertxJsonModelConverter(), new ModelResolver(Json.mapper()));

        // When: the chain resolves JsonObject, JsonArray and a record with a String member
        String object = resolveWith(chain, JsonObject.class);
        String array = resolveWith(chain, JsonArray.class);
        String named = resolveWith(chain, Named.class);
        String recordWithoutConverter = resolveWith(List.of(new ModelResolver(Json.mapper())), Named.class);

        // Then: JsonObject is an object with no properties, and JsonArray an array whose items accept anything
        assertAll(
                "the wrappers",
                () -> assertEquals(
                        Json.mapper().readTree("{\"type\":\"object\"}"),
                        Json.mapper().readTree(object),
                        "JsonObject schema"),
                () -> assertEquals(
                        Json.mapper().readTree("{\"type\":\"array\",\"items\":{}}"),
                        Json.mapper().readTree(array),
                        "JsonArray schema"),
                // And: the record resolves exactly as it does without the converter
                () -> assertEquals(recordWithoutConverter, named, "record schema"));
    }

    @Test
    @DisplayName("resolve() passes other types through to the next converter unchanged")
    void passesOtherTypesToTheNextConverter() {
        // Given: the converter, and a next converter that records what it receives
        VertxJsonModelConverter converter = new VertxJsonModelConverter();
        Schema<?> marker = new Schema<>();
        CapturingModelConverter next = new CapturingModelConverter(marker);
        Iterator<ModelConverter> chain = List.<ModelConverter>of(next).iterator();
        AnnotatedType type = new AnnotatedType().type(String.class);

        // When: it resolves a type it does not own
        Schema<?> result = converter.resolve(type, null, chain);

        // Then: the next converter's schema is returned, and it received the same annotated type
        assertSame(marker, result);
        assertSame(type, next.capturedType);
    }
}
