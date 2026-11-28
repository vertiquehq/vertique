// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.Module;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.json.jackson.VertxModule;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Stable, discoverable framework helper that provides Vert.x's Jackson {@link VertxModule}.
 *
 * <p>Registering the returned module on a custom {@link com.fasterxml.jackson.databind.ObjectMapper}
 * gives that mapper the same Vert.x JSON type support that {@code DatabindCodec.mapper()} ships with
 * — most importantly serializers/deserializers for {@link io.vertx.core.json.JsonObject} and
 * {@link io.vertx.core.json.JsonArray}, so those types round-trip with their values intact rather
 * than binding to an empty object.
 *
 * <p>The returned module is a {@link VertxModule} instance (same Jackson module type id) with one
 * difference: its {@code JsonObject} and {@code JsonArray} deserializers read the value through the
 * active {@link DeserializationContext} instead of starting a new top-level read. Vert.x's own
 * deserializers start a top-level read, which a mapper with
 * {@code DeserializationFeature.FAIL_ON_TRAILING_TOKENS} enabled rejects as soon as the enclosing
 * object has more content — so a {@code JsonObject} or {@code JsonArray} <em>member</em> of a bound
 * type could not bind any non-null value. Root-level reads, null handling, number handling and
 * wrong-shape errors are unchanged, and serializers are Vert.x's own.
 *
 * <p>Application-supplied profile mappers (see {@code dev.vertique.core.json.JsonProfileCodec})
 * are expected to register this module so that framework JSON boundaries handling
 * {@code JsonObject}/{@code JsonArray} continue to work regardless of the selected profile. This
 * helper exists so consumers reference a stable framework symbol instead of depending directly on
 * the {@code io.vertx.core.json.jackson.VertxModule} class name.
 */
public final class VertxJsonSupport {

    private VertxJsonSupport() {}

    /**
     * Returns a fresh Vert.x Jackson {@link Module} instance providing serializers and
     * deserializers for the Vert.x JSON types ({@link io.vertx.core.json.JsonObject},
     * {@link io.vertx.core.json.JsonArray}, and related scalar support), with {@code JsonObject} and
     * {@code JsonArray} deserializers that also bind those types as members of an enclosing value
     * under {@code FAIL_ON_TRAILING_TOKENS}.
     *
     * @return a new, non-null {@link Module} ready to register on an {@code ObjectMapper}
     */
    public static Module module() {
        VertxModule module = new VertxModule();
        // SimpleModule keeps one deserializer per type, so these replace Vert.x's own entries while
        // the module keeps VertxModule's type id.
        module.addDeserializer(JsonObject.class, new ObjectDeserializer());
        module.addDeserializer(JsonArray.class, new ArrayDeserializer());
        return module;
    }

    /**
     * Binds a {@link JsonObject} from the current value by reading a {@code Map<String, Object>}
     * through the active context, exactly the target type Vert.x's own deserializer reads.
     */
    private static final class ObjectDeserializer extends JsonDeserializer<JsonObject> {

        @Override
        public JsonObject deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            Map<String, Object> map =
                    ctxt.readValue(p, ctxt.getTypeFactory().constructMapType(Map.class, String.class, Object.class));
            return new JsonObject(map);
        }
    }

    /**
     * Binds a {@link JsonArray} from the current value by reading a {@code List} through the active
     * context, exactly the target type Vert.x's own deserializer reads.
     */
    private static final class ArrayDeserializer extends JsonDeserializer<JsonArray> {

        @Override
        public JsonArray deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            List<?> list = ctxt.readValue(p, List.class);
            return new JsonArray(list);
        }
    }
}
