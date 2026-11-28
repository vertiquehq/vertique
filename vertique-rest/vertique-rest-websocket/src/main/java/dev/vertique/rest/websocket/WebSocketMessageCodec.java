// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.websocket;

import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.VertiqueJson;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * JSON serialization/deserialization helper for WebSocket messages. Encodes, decodes and converts
 * through the process JSON profile, {@link VertiqueJson#codec()}, read at each call, for
 * consistency with the rest of the process.
 *
 * <p>Supports two-phase deserialization for pre-materialization processing by
 * {@link dev.vertique.sanitization.processing.InputObjectProcessor}: first decode to an intermediate
 * map/list structure, apply canonicalization and sanitization, then materialize to the target type.
 */
public class WebSocketMessageCodec {

    /**
     * Deserializes a JSON text message into an instance of the given type.
     *
     * @param <T>  the target type
     * @param text the JSON text to deserialize
     * @param type the target class
     * @return the deserialized instance; never {@code null}
     * @throws JsonCodecException if the text is not valid JSON or cannot be mapped to {@code type}
     */
    <T> T decode(String text, Class<T> type) {
        return VertiqueJson.codec().decode(text, type);
    }

    /**
     * Decodes JSON text to an intermediate representation ({@code Map}, {@code List}, or scalar)
     * suitable for pre-materialization processing by
     * {@link dev.vertique.sanitization.processing.InputObjectProcessor}.
     *
     * <p>The profile decodes an object to a {@link JsonObject} and an array to a {@link JsonArray};
     * this method hands the sanitizer their underlying {@code Map} and {@code List}, so every
     * top-level structure is walked. The unwrapped value is sanitizer input only: the message
     * delivered to the application is produced by {@link #convertFromIntermediate}.
     *
     * @param text the JSON text to decode; must not be {@code null}
     * @return the intermediate structure; never {@code null} for valid non-null JSON
     * @throws JsonCodecException if the text is not valid JSON
     */
    Object decodeToIntermediate(String text) {
        Object decoded = VertiqueJson.codec().decode(text, Object.class);
        if (decoded instanceof JsonObject object) {
            return object.getMap();
        }
        if (decoded instanceof JsonArray array) {
            return array.getList();
        }
        return decoded;
    }

    /**
     * Converts a processed intermediate representation to the target type.
     *
     * @param <T>          the target type
     * @param intermediate the processed intermediate (e.g. a {@code Map<String, Object>}
     *                     after canonicalization and sanitization); must not be {@code null}
     * @param type         the target class to convert to
     * @return the converted instance; never {@code null}
     * @throws JsonCodecException if the intermediate cannot be converted to {@code type}
     */
    <T> T convertFromIntermediate(Object intermediate, Class<T> type) {
        return VertiqueJson.codec().convert(intermediate, type);
    }

    /**
     * Serializes an object to a JSON text string.
     *
     * @param message the object to serialize; must not be {@code null}
     * @return the JSON representation; never {@code null}
     * @throws JsonCodecException if the object cannot be serialized
     */
    String encode(Object message) {
        return VertiqueJson.codec().encodeToString(message);
    }
}
