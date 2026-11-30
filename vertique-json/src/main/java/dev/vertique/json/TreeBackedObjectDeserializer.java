// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.jsontype.TypeDeserializer;
import com.fasterxml.jackson.databind.node.POJONode;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An untyped ({@code Object}) deserializer that adds no recursion with depth: it reads the value as a JSON tree
 * through a tree deserializer that reads without recursion, then converts the tree with an explicit stack into the
 * shapes Jackson's standard untyped deserializer produces — {@link LinkedHashMap} for an object, {@link ArrayList}
 * for an array, and {@code String}, {@code Boolean}, the node's {@code Number} or {@code null} for a scalar.
 * {@code USE_JAVA_ARRAY_FOR_JSON_ARRAY} is not honoured; no built-in recipe enables it.
 *
 * <p>Any check of the values belongs to the tree deserializer it is given.
 */
class TreeBackedObjectDeserializer extends StdDeserializer<Object> {

    private static final long serialVersionUID = 1L;

    /** The tree deserializer reading each value. */
    private final JsonDeserializer<?> treeReader;

    /**
     * Creates the deserializer.
     *
     * @param treeReader a deserializer producing a {@link JsonNode} without recursion
     */
    TreeBackedObjectDeserializer(JsonDeserializer<?> treeReader) {
        super(Object.class);
        this.treeReader = treeReader;
    }

    @Override
    public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        JsonNode tree = (JsonNode) treeReader.deserialize(p, ctxt);
        return toJava(tree);
    }

    @Override
    public Object deserializeWithType(JsonParser p, DeserializationContext ctxt, TypeDeserializer typeDeserializer)
            throws IOException {
        JsonToken token = p.currentToken();
        if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY || token == JsonToken.FIELD_NAME) {
            return typeDeserializer.deserializeTypedFromAny(p, ctxt);
        }
        return deserialize(p, ctxt);
    }

    @Override
    public LogicalType logicalType() {
        return LogicalType.Untyped;
    }

    @Override
    public boolean isCachable() {
        return true;
    }

    /** One container still to fill: the tree node and the Java container receiving its members. */
    private record Pending(JsonNode node, Object target) {}

    /**
     * Converts a tree into plain Java values with an explicit stack.
     *
     * @param root the tree; may be {@code null}
     * @return the converted value
     */
    static Object toJava(JsonNode root) {
        if (root == null || !root.isContainerNode()) {
            return scalar(root);
        }
        Object result = container(root);
        Deque<Pending> pending = new ArrayDeque<>();
        pending.push(new Pending(root, result));
        while (!pending.isEmpty()) {
            Pending current = pending.pop();
            if (current.node().isObject()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) current.target();
                for (Map.Entry<String, JsonNode> field : current.node().properties()) {
                    map.put(field.getKey(), member(field.getValue(), pending));
                }
            } else {
                @SuppressWarnings("unchecked")
                List<Object> list = (List<Object>) current.target();
                for (JsonNode element : current.node()) {
                    list.add(member(element, pending));
                }
            }
        }
        return result;
    }

    private static Object member(JsonNode node, Deque<Pending> pending) {
        if (node == null || !node.isContainerNode()) {
            return scalar(node);
        }
        Object child = container(node);
        pending.push(new Pending(node, child));
        return child;
    }

    private static Object container(JsonNode node) {
        if (node.isObject()) {
            return new LinkedHashMap<String, Object>();
        }
        return new ArrayList<>(node.size());
    }

    private static Object scalar(JsonNode node) {
        if (node == null) {
            return null;
        }
        return switch (node.getNodeType()) {
            case STRING -> node.textValue();
            case NUMBER -> node.numberValue();
            case BOOLEAN -> node.booleanValue();
            case BINARY -> binary(node);
            case POJO -> ((POJONode) node).getPojo();
            default -> null;
        };
    }

    private static byte[] binary(JsonNode node) {
        try {
            return node.binaryValue();
        } catch (IOException impossible) {
            // A binary node holds its bytes; only a text node decodes and can fail.
            throw new IllegalStateException(impossible);
        }
    }
}
