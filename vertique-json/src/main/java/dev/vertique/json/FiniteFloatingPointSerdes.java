// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.exc.StreamReadException;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.deser.Deserializers;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.jsontype.TypeDeserializer;
import com.fasterxml.jackson.databind.type.ArrayType;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.databind.type.ReferenceType;
import com.fasterxml.jackson.databind.util.AccessPattern;
import java.io.IOException;
import java.util.Arrays;
import java.util.OptionalDouble;

/**
 * The {@code vertique-strict} floating-point deserializers: {@code double}, {@code float}, their wrappers,
 * {@code double[]}, {@code float[]} and {@code OptionalDouble} read a JSON number only, and only one whose value is
 * finite in the target type.
 *
 * <p>The JSON strings {@code "NaN"}, {@code "Infinity"} and {@code "-Infinity"} are refused like any other string;
 * the parsed value is checked with {@code isFinite}, so a number beyond the target's range ({@code 1e400} into a
 * {@code double}, {@code 1e39} into a {@code float}) is refused rather than read as an infinity. A primitive position
 * refuses an explicit {@code null} and keeps its default when the document omits it; a primitive array element
 * refuses {@code null}. Bare non-finite tokens never reach these deserializers: the parser refuses them.
 *
 * <p>Writing is checked once, at the generator ({@link FiniteGeneratorDecorator}), which covers every position.
 * The tree and untyped reads refuse a non-finite node in their walks ({@link BoundedTreeDeserializer},
 * {@link BoundedVertxJsonDeserializer}).
 *
 * <p>Every refusal is a {@link MismatchedInputException} naming the token kind and the target type or the rule,
 * never the value.
 */
final class FiniteFloatingPointSerdes extends Deserializers.Base {

    /** The value-free message of a non-finite number met in a JSON tree or an untyped value. */
    static final String TREE_MESSAGE =
            "Refused a non-finite floating-point number: the strict profile reads finite numbers only";

    @Override
    public JsonDeserializer<?> findBeanDeserializer(
            JavaType type, DeserializationConfig config, BeanDescription beanDesc) {
        return forClass(type.getRawClass());
    }

    @Override
    public JsonDeserializer<?> findReferenceDeserializer(
            ReferenceType refType,
            DeserializationConfig config,
            BeanDescription beanDesc,
            TypeDeserializer contentTypeDeserializer,
            JsonDeserializer<?> contentDeserializer) {
        return refType.getRawClass() == OptionalDouble.class ? forClass(OptionalDouble.class) : null;
    }

    @Override
    public JsonDeserializer<?> findArrayDeserializer(
            ArrayType type,
            DeserializationConfig config,
            BeanDescription beanDesc,
            TypeDeserializer elementTypeDeserializer,
            JsonDeserializer<?> elementDeserializer) {
        Class<?> raw = type.getRawClass();
        if (raw == double[].class) {
            return new FiniteArrayDeserializer(false);
        }
        if (raw == float[].class) {
            return new FiniteArrayDeserializer(true);
        }
        return null;
    }

    @Override
    public boolean hasDeserializerFor(DeserializationConfig config, Class<?> valueType) {
        return forClass(valueType) != null || valueType == double[].class || valueType == float[].class;
    }

    private static JsonDeserializer<?> forClass(Class<?> raw) {
        if (raw == double.class || raw == Double.class) {
            return new FiniteDeserializer(raw, false, raw == double.class);
        }
        if (raw == float.class || raw == Float.class) {
            return new FiniteDeserializer(raw, true, raw == float.class);
        }
        if (raw == OptionalDouble.class) {
            return new FiniteDeserializer(raw, false, false);
        }
        return null;
    }

    /**
     * Reads the current token as a finite number.
     *
     * @param p      the parser, positioned at the value
     * @param type   the target type, for the error
     * @param target the target type's name
     * @param asFloat {@code true} to read a {@code float}, {@code false} to read a {@code double}
     * @return the value, as a {@code double} holding the {@code float} when {@code asFloat}
     * @throws IOException a value-free {@link MismatchedInputException} for another token kind or a value that is not
     *     finite in the target type
     */
    static double readFinite(JsonParser p, Class<?> type, String target, boolean asFloat) throws IOException {
        JsonToken token = p.currentToken();
        if (token != JsonToken.VALUE_NUMBER_INT && token != JsonToken.VALUE_NUMBER_FLOAT) {
            throw StrictScalarDeserializers.refusal(p, type, StrictScalarDeserializers.wrongTypeMessage(token, target));
        }
        double value;
        try {
            value = asFloat ? p.getFloatValue() : p.getDoubleValue();
        } catch (StreamReadException unreadable) {
            throw StrictScalarDeserializers.refusal(p, type, nonFiniteMessage(target));
        }
        if (!Double.isFinite(value)) {
            throw StrictScalarDeserializers.refusal(p, type, nonFiniteMessage(target));
        }
        return value;
    }

    private static String nonFiniteMessage(String target) {
        return "JSON number is not finite as " + target + ": the strict profile reads finite numbers only";
    }

    /** A {@code double}, {@code float}, their wrappers, or an {@code OptionalDouble}. */
    static final class FiniteDeserializer extends StdScalarDeserializer<Object> {

        private static final long serialVersionUID = 1L;

        private final boolean asFloat;

        private final boolean primitive;

        private final String target;

        FiniteDeserializer(Class<?> type, boolean asFloat, boolean primitive) {
            super(type);
            this.asFloat = asFloat;
            this.primitive = primitive;
            this.target = primitive ? type.getName() : type.getSimpleName();
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            double value = readFinite(p, handledType(), target, asFloat);
            if (handledType() == OptionalDouble.class) {
                return OptionalDouble.of(value);
            }
            return asFloat ? (Object) (float) value : (Object) value;
        }

        @Override
        public Object getNullValue(DeserializationContext ctxt) throws JsonMappingException {
            if (primitive) {
                throw StrictScalarDeserializers.nullRefusal(ctxt, handledType(), target);
            }
            return handledType() == OptionalDouble.class ? OptionalDouble.empty() : null;
        }

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return defaultValue();
        }

        @Override
        public Object getEmptyValue(DeserializationContext ctxt) {
            return defaultValue();
        }

        private Object defaultValue() {
            if (primitive) {
                return asFloat ? (Object) 0.0f : (Object) 0.0d;
            }
            return handledType() == OptionalDouble.class ? OptionalDouble.empty() : null;
        }

        @Override
        public AccessPattern getNullAccessPattern() {
            return primitive ? AccessPattern.DYNAMIC : AccessPattern.CONSTANT;
        }

        @Override
        public LogicalType logicalType() {
            return LogicalType.Float;
        }
    }

    /** A {@code double[]} or {@code float[]}; a {@code null} element is refused. */
    static final class FiniteArrayDeserializer extends StdDeserializer<Object> {

        private static final long serialVersionUID = 1L;

        private final boolean asFloat;

        FiniteArrayDeserializer(boolean asFloat) {
            super(asFloat ? float[].class : double[].class);
            this.asFloat = asFloat;
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            Class<?> element = asFloat ? float.class : double.class;
            String target = element.getName();
            if (!p.isExpectedStartArrayToken()) {
                throw StrictScalarDeserializers.refusal(
                        p, handledType(), StrictScalarDeserializers.wrongTypeMessage(p.currentToken(), target + "[]"));
            }
            double[] values = new double[8];
            int size = 0;
            JsonToken token;
            while ((token = p.nextToken()) != JsonToken.END_ARRAY) {
                if (token == JsonToken.VALUE_NULL) {
                    throw StrictScalarDeserializers.refusal(
                            p, element, StrictScalarDeserializers.wrongTypeMessage(token, target));
                }
                if (size == values.length) {
                    values = Arrays.copyOf(values, size * 2);
                }
                values[size++] = readFinite(p, element, target, asFloat);
            }
            if (!asFloat) {
                return Arrays.copyOf(values, size);
            }
            float[] out = new float[size];
            for (int i = 0; i < size; i++) {
                out[i] = (float) values[i];
            }
            return out;
        }

        @Override
        public Object deserializeWithType(JsonParser p, DeserializationContext ctxt, TypeDeserializer typeDeserializer)
                throws IOException {
            return typeDeserializer.deserializeTypedFromArray(p, ctxt);
        }

        @Override
        public LogicalType logicalType() {
            return LogicalType.Array;
        }
    }
}
