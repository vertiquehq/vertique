// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.kafka.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import dev.vertique.kafka.DeserializationException;
import dev.vertique.kafka.KafkaRecordHeaders;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Unit tests for the {@code Object} value type of {@link JacksonKafkaDeserializer}. */
class JacksonKafkaDeserializerObjectValueTest {

    @Test
    @DisplayName("objectValueIsAJsonObject: an Object value type receives a JsonObject for an object and a JsonArray"
            + " for an array")
    void objectValueIsAJsonObject() throws DeserializationException {
        // Given a deserializer whose value type is Object, built with the no-argument constructor
        JacksonKafkaDeserializer<Object> deserializer = new JacksonKafkaDeserializer<>(Object.class);

        // When it deserializes a JSON object and a JSON array
        Object object = deserializer.deserialize(
                "{\"name\":\"order\",\"count\":5}".getBytes(StandardCharsets.UTF_8),
                "test-topic",
                KafkaRecordHeaders.empty());
        Object array = deserializer.deserialize(
                "[1,2]".getBytes(StandardCharsets.UTF_8), "test-topic", KafkaRecordHeaders.empty());

        // Then the object is a JsonObject and the array is a JsonArray, with their members
        JsonObject asObject = assertInstanceOf(JsonObject.class, object);
        assertEquals("order", asObject.getString("name"));
        assertEquals(5, asObject.getInteger("count"));
        JsonArray asArray = assertInstanceOf(JsonArray.class, array);
        assertEquals(2, asArray.size());
    }
}
