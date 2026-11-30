// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.jsontype.TypeDeserializer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

/**
 * The {@code vertique-strict} deserializer for {@link JsonObject} and {@link JsonArray}: delegates to the
 * replacement deserializers of {@link VertxJsonSupport#module()}, which bind a value as a member of an enclosing
 * document and read nested members as plain {@code Map} and {@code List}, then walks the result with an explicit
 * stack, checks every decimal against {@link DecimalBound} and refuses a non-finite {@code Double} or
 * {@code Float}.
 */
final class BoundedVertxJsonDeserializer extends DelegatingDeserializer {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the deserializer around a Vert.x JSON deserializer.
     *
     * @param delegate the replacement {@code JsonObject} or {@code JsonArray} deserializer
     */
    BoundedVertxJsonDeserializer(JsonDeserializer<?> delegate) {
        super(delegate);
    }

    /**
     * Returns the bounded {@link JsonObject} deserializer.
     *
     * @return a new bounded deserializer around the replacement {@code JsonObject} deserializer
     */
    static BoundedVertxJsonDeserializer forObject() {
        return new BoundedVertxJsonDeserializer(new VertxJsonSupport.ObjectDeserializer());
    }

    /**
     * Returns the bounded {@link JsonArray} deserializer.
     *
     * @return a new bounded deserializer around the replacement {@code JsonArray} deserializer
     */
    static BoundedVertxJsonDeserializer forArray() {
        return new BoundedVertxJsonDeserializer(new VertxJsonSupport.ArrayDeserializer());
    }

    @Override
    protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> newDelegatee) {
        return new BoundedVertxJsonDeserializer(newDelegatee);
    }

    @Override
    public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        return checked(DecimalBound.guarded(() -> super.deserialize(p, ctxt), p), p);
    }

    @Override
    public Object deserialize(JsonParser p, DeserializationContext ctxt, Object intoValue) throws IOException {
        return checked(DecimalBound.guarded(() -> super.deserialize(p, ctxt, intoValue), p), p);
    }

    @Override
    public Object deserializeWithType(JsonParser p, DeserializationContext ctxt, TypeDeserializer typeDeserializer)
            throws IOException {
        return checked(DecimalBound.guarded(() -> super.deserializeWithType(p, ctxt, typeDeserializer), p), p);
    }

    /**
     * Checks every number inside a Vert.x JSON value, iteratively.
     *
     * @param value  the read value
     * @param parser the parser, used only for the error location
     * @return {@code value}, unchanged
     * @throws StreamConstraintsException when a decimal exceeds the bound
     * @throws MismatchedInputException   when a floating-point member is not finite; the message names the rule only
     */
    private static Object checked(Object value, JsonParser parser) throws IOException {
        Deque<Object> pending = new ArrayDeque<>();
        if (value != null) {
            pending.push(value);
        }
        while (!pending.isEmpty()) {
            Object current = pending.pop();
            Iterable<?> children;
            if (current instanceof BigDecimal decimal) {
                DecimalBound.checkRead(decimal, parser);
                continue;
            } else if ((current instanceof Double || current instanceof Float)
                    && !Double.isFinite(((Number) current).doubleValue())) {
                throw MismatchedInputException.from(parser, value.getClass(), FiniteFloatingPointSerdes.TREE_MESSAGE);
            } else if (current instanceof JsonObject object) {
                children = object.getMap().values();
            } else if (current instanceof JsonArray array) {
                children = array.getList();
            } else if (current instanceof Map<?, ?> map) {
                children = map.values();
            } else if (current instanceof Iterable<?> iterable) {
                children = iterable;
            } else {
                continue;
            }
            for (Object child : children) {
                if (child != null) {
                    pending.push(child);
                }
            }
        }
        return value;
    }
}
