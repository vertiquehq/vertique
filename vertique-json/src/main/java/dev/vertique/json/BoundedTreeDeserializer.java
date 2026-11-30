// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.deser.std.JsonNodeDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.jsontype.TypeDeserializer;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * The {@code vertique-strict} deserializer for the JSON tree types ({@link JsonNode}, {@code ObjectNode},
 * {@code ArrayNode} and any other node type): delegates to Jackson's standard tree deserializer, which reads without
 * recursion, then walks the result with an explicit stack, checks every decimal node against
 * {@link DecimalBound} and refuses a non-finite floating-point node.
 */
final class BoundedTreeDeserializer extends DelegatingDeserializer {

    private static final long serialVersionUID = 1L;

    /**
     * Creates the deserializer around a tree deserializer.
     *
     * @param delegate Jackson's tree deserializer for the target node type
     */
    BoundedTreeDeserializer(JsonDeserializer<?> delegate) {
        super(delegate);
    }

    /**
     * Returns the bounded deserializer for a node type, around Jackson's standard deserializer for it.
     *
     * @param nodeType the target node type
     * @return the bounded tree deserializer
     */
    static BoundedTreeDeserializer forType(Class<?> nodeType) {
        return new BoundedTreeDeserializer(JsonNodeDeserializer.getDeserializer(nodeType));
    }

    @Override
    protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> newDelegatee) {
        return new BoundedTreeDeserializer(newDelegatee);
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
     * Checks every number node of a tree, iteratively.
     *
     * @param value  the read tree, or anything else, which is returned unchecked
     * @param parser the parser, used only for the error location
     * @return {@code value}, unchanged
     * @throws StreamConstraintsException when a decimal node exceeds the bound
     * @throws MismatchedInputException   when a floating-point node is not finite; the message names the rule only
     */
    static Object checked(Object value, JsonParser parser) throws IOException {
        if (!(value instanceof JsonNode root)) {
            return value;
        }
        Deque<JsonNode> pending = new ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            JsonNode node = pending.pop();
            if (node.isBigDecimal()) {
                DecimalBound.checkRead(node.decimalValue(), parser);
            } else if ((node.isDouble() || node.isFloat()) && !Double.isFinite(node.doubleValue())) {
                throw MismatchedInputException.from(parser, JsonNode.class, FiniteFloatingPointSerdes.TREE_MESSAGE);
            } else if (node.isContainerNode()) {
                for (JsonNode child : node) {
                    if (child != null) {
                        pending.push(child);
                    }
                }
            }
        }
        return value;
    }
}
