// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.json;

import io.vertx.core.json.DecodeException;
import io.vertx.core.json.EncodeException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.json.jackson.JacksonCodec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The one canonical JSON writer: object keys ordered recursively by {@link String#compareTo}, array order kept,
 * compact output, through Vert.x's streaming codec.
 *
 * <p>Framework seam: public only so sibling framework modules can share one writer. It is INTERNAL, not an
 * application contract, and sits outside the module's maturity promise.
 */
public final class CanonicalJson {

    /**
     * Vert.x's streaming codec, used only to read and to write canonical schema text. It reads floating-point
     * numbers as doubles, keeps the last of repeated keys, accepts JSON comments and applies the operator's
     * {@code vertx.jackson.defaultRead*} limits; it needs no data-binding library.
     */
    private static final JacksonCodec CODEC = new JacksonCodec();

    private CanonicalJson() {}

    /**
     * Reads one JSON value as Map, List or scalars (floats as Double); failures never echo input.
     *
     * @param json the JSON text; not {@code null}
     * @return a {@code Map}, a {@code List}, a scalar, or {@code null} for the JSON {@code null}
     * @throws IllegalArgumentException if {@code json} is not well-formed JSON; the message never quotes the text
     */
    public static Object read(String json) {
        try {
            return plain(CODEC.fromString(json));
        } catch (DecodeException e) {
            // The parser's message quotes the source, so neither it nor the cause may be propagated.
            throw new IllegalArgumentException("JSON is not well-formed");
        }
    }

    /**
     * Writes Map, List, JsonObject, JsonArray and scalars canonically: object keys ordered recursively by
     * {@link String#compareTo}, array order kept, compact output. Numbers are written by their own class
     * (BigDecimal, BigInteger, Long, Integer, Double, Float), never re-parsed.
     *
     * @param value the value to write
     * @return the canonical compact JSON text
     * @throws IllegalArgumentException if the value holds a type JSON cannot represent; the message never quotes it
     */
    public static String write(Object value) {
        try {
            return CODEC.toString(ordered(value), false);
        } catch (EncodeException e) {
            throw new IllegalArgumentException("JSON value could not be written");
        }
    }

    private static Object plain(Object node) {
        if (node instanceof JsonObject object) {
            return plain(object.getMap());
        }
        if (node instanceof JsonArray array) {
            return plain(array.getList());
        }
        if (node instanceof Map<?, ?> object) {
            Map<String, Object> plain = new LinkedHashMap<>();
            for (Map.Entry<?, ?> member : object.entrySet()) {
                plain.put((String) member.getKey(), plain(member.getValue()));
            }
            return plain;
        }
        if (node instanceof List<?> array) {
            List<Object> plain = new ArrayList<>(array.size());
            for (Object element : array) {
                plain.add(plain(element));
            }
            return plain;
        }
        return node;
    }

    private static Object ordered(Object node) {
        if (node instanceof JsonObject object) {
            return ordered(object.getMap());
        }
        if (node instanceof JsonArray array) {
            return ordered(array.getList());
        }
        if (node instanceof Map<?, ?> object) {
            List<String> keys = new ArrayList<>(object.size());
            for (Object key : object.keySet()) {
                keys.add((String) key);
            }
            keys.sort(String::compareTo);
            Map<String, Object> ordered = new LinkedHashMap<>();
            for (String key : keys) {
                ordered.put(key, ordered(object.get(key)));
            }
            return ordered;
        }
        if (node instanceof List<?> array) {
            List<Object> ordered = new ArrayList<>(array.size());
            for (Object element : array) {
                ordered.add(ordered(element));
            }
            return ordered;
        }
        return node;
    }
}
