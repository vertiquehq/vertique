// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.deser.Deserializers;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * The {@code vertique-strict} hook choosing a bounded deserializer for every target that can hold a decimal, by what
 * the target can hold rather than by exact class.
 *
 * <ul>
 *   <li>{@link BigDecimal}: {@link BoundedBigDecimalDeserializer};
 *   <li>{@link Number}: {@link BoundedNumberDeserializer};
 *   <li>any other type a {@code BigDecimal} is assignable to ({@code Object}, {@code Serializable},
 *       {@code Comparable}): {@link BoundedUntypedObjectDeserializer};
 *   <li>{@link BigInteger}: {@link BoundedBigIntegerDeserializer};
 *   <li>{@link JsonObject} and {@link JsonArray}: {@link BoundedVertxJsonDeserializer};
 *   <li>every JSON tree type: {@link BoundedTreeDeserializer}.
 * </ul>
 *
 * <p>Jackson asks this hook for content types too, so the same choice applies inside an {@code Optional}, an array,
 * a collection or a map. A property carrying its own deserializer, such as one annotated {@link DecimalString}, is
 * not affected.
 */
final class StrictDecimalDeserializers extends Deserializers.Base {

    @Override
    public JsonDeserializer<?> findBeanDeserializer(
            JavaType type, DeserializationConfig config, BeanDescription beanDesc) {
        Class<?> raw = type.getRawClass();
        if (raw == JsonObject.class) {
            return BoundedVertxJsonDeserializer.forObject();
        }
        if (raw == JsonArray.class) {
            return BoundedVertxJsonDeserializer.forArray();
        }
        if (raw == BigInteger.class) {
            return new BoundedBigIntegerDeserializer();
        }
        if (!raw.isAssignableFrom(BigDecimal.class)) {
            return null;
        }
        if (raw == BigDecimal.class) {
            return new BoundedBigDecimalDeserializer();
        }
        if (raw == Number.class) {
            return new BoundedNumberDeserializer();
        }
        return new BoundedUntypedObjectDeserializer();
    }

    @Override
    public JsonDeserializer<?> findTreeNodeDeserializer(
            Class<? extends JsonNode> nodeType, DeserializationConfig config, BeanDescription beanDesc) {
        return BoundedTreeDeserializer.forType(nodeType);
    }

    @Override
    public boolean hasDeserializerFor(DeserializationConfig config, Class<?> valueType) {
        return valueType == JsonObject.class
                || valueType == JsonArray.class
                || valueType == BigInteger.class
                || valueType.isAssignableFrom(BigDecimal.class)
                || JsonNode.class.isAssignableFrom(valueType);
    }
}
