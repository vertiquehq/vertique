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
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.deser.Deserializers;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.jsontype.TypeDeserializer;
import com.fasterxml.jackson.databind.type.ArrayType;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.databind.type.ReferenceType;
import com.fasterxml.jackson.databind.util.AccessPattern;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Date;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The {@code vertique-strict} scalar deserializers: a JSON value binds only to a target of its own JSON type.
 *
 * <ul>
 *   <li><strong>Integer positions</strong> — {@code int}, {@code long}, {@code short}, {@code byte}, their wrappers,
 *       {@code int[]}, {@code long[]}, {@code short[]}, {@code OptionalInt}, {@code OptionalLong},
 *       {@code AtomicInteger} and {@code AtomicLong} — read a JSON number only. A float token is read as its decimal,
 *       checked against {@link DecimalBound} and converted exactly, so {@code 1.0} binds while {@code 1.5} or a value
 *       outside the target's range is refused. {@code BigInteger} follows the same rule in
 *       {@link BoundedBigIntegerDeserializer}.
 *   <li><strong>Booleans</strong> ({@code boolean}, {@code Boolean}, {@code boolean[]}) read {@code true} and
 *       {@code false} only.
 *   <li><strong>Characters</strong> ({@code char}, {@code Character}) read a one-character JSON string only.
 *   <li><strong>Primitive positions</strong> refuse an explicit {@code null}, while a property the document omits
 *       keeps the type's default ({@code getNullValue} throws, {@code getAbsentValue} does not); a primitive array
 *       element refuses {@code null} too.
 *   <li><strong>Date-time targets</strong> — the {@code java.time} date, time and instant types and
 *       {@link Date} — refuse a JSON number or boolean before their own deserializer runs; {@code Duration} and
 *       {@code Period} keep their numeric form. <strong>Enums</strong> keep Jackson's deserializer, which refuses a
 *       number under {@code FAIL_ON_NUMBERS_FOR_ENUMS}. Both are wrapped by {@link #modifier()}.
 * </ul>
 *
 * <p>Every refusal is a {@link MismatchedInputException} whose message names the JSON token kind and the target type
 * and never the value, with no cause. A wrapped deserializer's {@link MismatchedInputException} or
 * {@link StreamReadException} — Jackson's own messages quote the input — is replaced the same way. Floating-point
 * targets are {@link FiniteFloatingPointSerdes}'.
 */
final class StrictScalarDeserializers extends Deserializers.Base {

    /** The java.time types strict writes as strings and reads from strings only. */
    private static final Set<Class<?>> DATE_TIME_TYPES = Set.of(
            Instant.class,
            LocalDate.class,
            LocalDateTime.class,
            LocalTime.class,
            OffsetDateTime.class,
            OffsetTime.class,
            ZonedDateTime.class);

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
        Class<?> raw = refType.getRawClass();
        return raw == OptionalInt.class || raw == OptionalLong.class ? forClass(raw) : null;
    }

    @Override
    public JsonDeserializer<?> findArrayDeserializer(
            ArrayType type,
            DeserializationConfig config,
            BeanDescription beanDesc,
            TypeDeserializer elementTypeDeserializer,
            JsonDeserializer<?> elementDeserializer) {
        Class<?> raw = type.getRawClass();
        if (raw == int[].class) {
            return new WholeArrayDeserializer(Whole.INT);
        }
        if (raw == long[].class) {
            return new WholeArrayDeserializer(Whole.LONG);
        }
        if (raw == short[].class) {
            return new WholeArrayDeserializer(Whole.SHORT);
        }
        if (raw == boolean[].class) {
            return new BooleanArrayDeserializer();
        }
        return null;
    }

    @Override
    public boolean hasDeserializerFor(DeserializationConfig config, Class<?> valueType) {
        return forClass(valueType) != null
                || valueType == int[].class
                || valueType == long[].class
                || valueType == short[].class
                || valueType == boolean[].class;
    }

    /**
     * Returns the strict deserializer for a scalar class, or {@code null} when this hook leaves it alone.
     *
     * @param raw the target class
     * @return the deserializer, or {@code null}
     */
    private static JsonDeserializer<?> forClass(Class<?> raw) {
        for (Whole kind : Whole.values()) {
            if (raw == kind.primitive) {
                return new WholeNumberDeserializer(kind, true);
            }
            if (raw == kind.boxed) {
                return new WholeNumberDeserializer(kind, false);
            }
        }
        if (raw == boolean.class || raw == Boolean.class) {
            return new BooleanDeserializer(raw == boolean.class);
        }
        if (raw == char.class || raw == Character.class) {
            return new CharacterDeserializer(raw == char.class);
        }
        return null;
    }

    /**
     * Returns the modifier wrapping the date-time and enum deserializers that Jackson and its modules provide.
     *
     * @return a new modifier
     */
    static BeanDeserializerModifier modifier() {
        return new TextShapedModifier();
    }

    // --- Messages: token kind and target type, never the value ---

    /**
     * Names the JSON kind of a token.
     *
     * @param token the current token; may be {@code null}
     * @return {@code string}, {@code boolean}, {@code number}, {@code null}, {@code object}, {@code array} or
     *     {@code value}
     */
    static String kind(JsonToken token) {
        if (token == null) {
            return "value";
        }
        return switch (token) {
            case VALUE_STRING -> "string";
            case VALUE_TRUE, VALUE_FALSE -> "boolean";
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> "number";
            case VALUE_NULL -> "null";
            case START_OBJECT, END_OBJECT, FIELD_NAME -> "object";
            case START_ARRAY, END_ARRAY -> "array";
            default -> "value";
        };
    }

    /**
     * The message of a token of another JSON type than the target's.
     *
     * @param token  the offending token
     * @param target the target type's name
     * @return the value-free message
     */
    static String wrongTypeMessage(JsonToken token, String target) {
        return "Cannot bind a JSON " + kind(token) + " to " + target
                + ": the strict profile binds a value only to a target of its own JSON type";
    }

    /**
     * The message of a number with a non-zero fraction or outside the range of an integer target.
     *
     * @param target the target type's name
     * @return the value-free message
     */
    static String notWholeMessage(String target) {
        return "JSON number is not a valid " + target + ": an integer target takes a whole number within its range";
    }

    /**
     * The message of a value of the target's own JSON type that the target's deserializer did not accept.
     *
     * @param token  the token
     * @param target the target type's name
     * @return the value-free message
     */
    static String invalidMessage(JsonToken token, String target) {
        return "JSON " + kind(token) + " is not a valid " + target + " value";
    }

    /**
     * Creates a value-free refusal at the parser's current location.
     *
     * @param p       the parser
     * @param type    the target type
     * @param message the value-free message
     * @return the exception, with no cause
     */
    static MismatchedInputException refusal(JsonParser p, Class<?> type, String message) {
        return MismatchedInputException.from(p, type, message);
    }

    /**
     * Refuses an explicit {@code null} into a primitive position.
     *
     * @param ctxt   the context
     * @param type   the primitive type
     * @param target the target type's name
     * @return the exception, with no cause
     */
    static MismatchedInputException nullRefusal(DeserializationContext ctxt, Class<?> type, String target) {
        return refusal(ctxt.getParser(), type, wrongTypeMessage(JsonToken.VALUE_NULL, target));
    }

    // --- Integer positions ---

    /** One integer target kind: its primitive and boxed classes, its exact range and its boxing. */
    enum Whole {
        INT(int.class, Integer.class, Integer.MIN_VALUE, Integer.MAX_VALUE) {
            @Override
            Object box(long value) {
                return (int) value;
            }
        },
        LONG(long.class, Long.class, Long.MIN_VALUE, Long.MAX_VALUE) {
            @Override
            Object box(long value) {
                return value;
            }
        },
        SHORT(short.class, Short.class, Short.MIN_VALUE, Short.MAX_VALUE) {
            @Override
            Object box(long value) {
                return (short) value;
            }
        },
        BYTE(byte.class, Byte.class, Byte.MIN_VALUE, Byte.MAX_VALUE) {
            @Override
            Object box(long value) {
                return (byte) value;
            }
        },
        ATOMIC_INTEGER(null, AtomicInteger.class, Integer.MIN_VALUE, Integer.MAX_VALUE) {
            @Override
            Object box(long value) {
                return new AtomicInteger((int) value);
            }
        },
        ATOMIC_LONG(null, AtomicLong.class, Long.MIN_VALUE, Long.MAX_VALUE) {
            @Override
            Object box(long value) {
                return new AtomicLong(value);
            }
        },
        OPTIONAL_INT(null, OptionalInt.class, Integer.MIN_VALUE, Integer.MAX_VALUE) {
            @Override
            Object box(long value) {
                return OptionalInt.of((int) value);
            }

            @Override
            Object nullValue() {
                return OptionalInt.empty();
            }
        },
        OPTIONAL_LONG(null, OptionalLong.class, Long.MIN_VALUE, Long.MAX_VALUE) {
            @Override
            Object box(long value) {
                return OptionalLong.of(value);
            }

            @Override
            Object nullValue() {
                return OptionalLong.empty();
            }
        };

        /** The primitive class, or {@code null} for a kind that has none. */
        final Class<?> primitive;

        /** The reference class. */
        final Class<?> boxed;

        /** The smallest value the target holds. */
        final long min;

        /** The largest value the target holds. */
        final long max;

        Whole(Class<?> primitive, Class<?> boxed, long min, long max) {
            this.primitive = primitive;
            this.boxed = boxed;
            this.min = min;
            this.max = max;
        }

        /**
         * Boxes a value already checked to be within the range.
         *
         * @param value the value
         * @return the target's value
         */
        abstract Object box(long value);

        /**
         * The value of an explicit {@code null} into the reference class.
         *
         * @return {@code null}, or an empty optional
         */
        Object nullValue() {
            return null;
        }
    }

    /**
     * Reads the current token as a whole number within a range: an integer token, or a float token whose decimal is
     * within the bound and converts exactly.
     *
     * @param p      the parser, positioned at the value
     * @param type   the target type, for the error
     * @param target the target type's name
     * @param min    the smallest value the target holds
     * @param max    the largest value the target holds
     * @return the value
     * @throws IOException a value-free {@link MismatchedInputException} for another token kind, a fraction or a value
     *     out of range; a {@code StreamConstraintsException} for a decimal beyond the bound
     */
    static long readWhole(JsonParser p, Class<?> type, String target, long min, long max) throws IOException {
        JsonToken token = p.currentToken();
        if (token == JsonToken.VALUE_NUMBER_INT) {
            JsonParser.NumberType numberType;
            long value;
            try {
                numberType = p.getNumberType();
                if (numberType != JsonParser.NumberType.INT && numberType != JsonParser.NumberType.LONG) {
                    throw refusal(p, type, notWholeMessage(target));
                }
                value = p.getLongValue();
            } catch (StreamReadException unreadable) {
                throw refusal(p, type, notWholeMessage(target));
            }
            if (value < min || value > max) {
                throw refusal(p, type, notWholeMessage(target));
            }
            return value;
        }
        if (token == JsonToken.VALUE_NUMBER_FLOAT) {
            if (p.isNaN()) {
                // A non-finite double from a token buffer has no decimal form.
                throw refusal(p, type, notWholeMessage(target));
            }
            BigDecimal decimal;
            try {
                decimal = p.getDecimalValue();
            } catch (NumberFormatException unreadable) {
                throw DecimalBound.unreadable(p);
            } catch (StreamReadException unreadable) {
                throw refusal(p, type, notWholeMessage(target));
            }
            DecimalBound.checkRead(decimal, p);
            long value;
            try {
                value = decimal.longValueExact();
            } catch (ArithmeticException notWhole) {
                throw refusal(p, type, notWholeMessage(target));
            }
            if (value < min || value > max) {
                throw refusal(p, type, notWholeMessage(target));
            }
            return value;
        }
        throw refusal(p, type, wrongTypeMessage(token, target));
    }

    /** An integer scalar, wrapper, optional or atomic. */
    static final class WholeNumberDeserializer extends StdScalarDeserializer<Object> {

        private static final long serialVersionUID = 1L;

        private final Whole kind;

        private final boolean primitive;

        private final String target;

        WholeNumberDeserializer(Whole kind, boolean primitive) {
            super(primitive ? kind.primitive : kind.boxed);
            this.kind = kind;
            this.primitive = primitive;
            this.target = primitive ? kind.primitive.getName() : kind.boxed.getSimpleName();
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            return kind.box(readWhole(p, handledType(), target, kind.min, kind.max));
        }

        @Override
        public Object getNullValue(DeserializationContext ctxt) throws JsonMappingException {
            if (primitive) {
                throw nullRefusal(ctxt, handledType(), target);
            }
            return kind.nullValue();
        }

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return primitive ? kind.box(0) : kind.nullValue();
        }

        @Override
        public Object getEmptyValue(DeserializationContext ctxt) {
            return primitive ? kind.box(0) : kind.nullValue();
        }

        @Override
        public AccessPattern getNullAccessPattern() {
            return primitive ? AccessPattern.DYNAMIC : AccessPattern.CONSTANT;
        }

        @Override
        public LogicalType logicalType() {
            return LogicalType.Integer;
        }
    }

    /** An {@code int[]}, {@code long[]} or {@code short[]}; a {@code null} element is refused. */
    static final class WholeArrayDeserializer extends StdDeserializer<Object> {

        private static final long serialVersionUID = 1L;

        private final Whole kind;

        WholeArrayDeserializer(Whole kind) {
            super(kind == Whole.INT ? int[].class : kind == Whole.LONG ? long[].class : short[].class);
            this.kind = kind;
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            String target = kind.primitive.getName();
            if (!p.isExpectedStartArrayToken()) {
                throw refusal(p, handledType(), wrongTypeMessage(p.currentToken(), target + "[]"));
            }
            long[] values = new long[8];
            int size = 0;
            JsonToken token;
            while ((token = p.nextToken()) != JsonToken.END_ARRAY) {
                if (token == JsonToken.VALUE_NULL) {
                    throw refusal(p, kind.primitive, wrongTypeMessage(token, target));
                }
                if (size == values.length) {
                    values = Arrays.copyOf(values, size * 2);
                }
                values[size++] = readWhole(p, kind.primitive, target, kind.min, kind.max);
            }
            return switch (kind) {
                case INT -> {
                    int[] out = new int[size];
                    for (int i = 0; i < size; i++) {
                        out[i] = (int) values[i];
                    }
                    yield out;
                }
                case SHORT -> {
                    short[] out = new short[size];
                    for (int i = 0; i < size; i++) {
                        out[i] = (short) values[i];
                    }
                    yield out;
                }
                default -> Arrays.copyOf(values, size);
            };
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

    // --- Booleans and characters ---

    /** A {@code boolean} or {@code Boolean}: {@code true} and {@code false} only. */
    static final class BooleanDeserializer extends StdScalarDeserializer<Boolean> {

        private static final long serialVersionUID = 1L;

        private final boolean primitive;

        private final String target;

        BooleanDeserializer(boolean primitive) {
            super(primitive ? boolean.class : Boolean.class);
            this.primitive = primitive;
            this.target = primitive ? "boolean" : "Boolean";
        }

        @Override
        public Boolean deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            return readBoolean(p, handledType(), target);
        }

        @Override
        public Boolean getNullValue(DeserializationContext ctxt) throws JsonMappingException {
            if (primitive) {
                throw nullRefusal(ctxt, handledType(), target);
            }
            return null;
        }

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return primitive ? Boolean.FALSE : null;
        }

        @Override
        public Object getEmptyValue(DeserializationContext ctxt) {
            return primitive ? Boolean.FALSE : null;
        }

        @Override
        public AccessPattern getNullAccessPattern() {
            return primitive ? AccessPattern.DYNAMIC : AccessPattern.CONSTANT;
        }

        @Override
        public LogicalType logicalType() {
            return LogicalType.Boolean;
        }
    }

    private static Boolean readBoolean(JsonParser p, Class<?> type, String target) throws IOException {
        JsonToken token = p.currentToken();
        if (token == JsonToken.VALUE_TRUE) {
            return Boolean.TRUE;
        }
        if (token == JsonToken.VALUE_FALSE) {
            return Boolean.FALSE;
        }
        throw refusal(p, type, wrongTypeMessage(token, target));
    }

    /** A {@code boolean[]}; a {@code null} element is refused. */
    static final class BooleanArrayDeserializer extends StdDeserializer<boolean[]> {

        private static final long serialVersionUID = 1L;

        BooleanArrayDeserializer() {
            super(boolean[].class);
        }

        @Override
        public boolean[] deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            if (!p.isExpectedStartArrayToken()) {
                throw refusal(p, boolean[].class, wrongTypeMessage(p.currentToken(), "boolean[]"));
            }
            boolean[] values = new boolean[8];
            int size = 0;
            JsonToken token;
            while ((token = p.nextToken()) != JsonToken.END_ARRAY) {
                if (token == JsonToken.VALUE_NULL) {
                    throw refusal(p, boolean.class, wrongTypeMessage(token, "boolean"));
                }
                if (size == values.length) {
                    values = Arrays.copyOf(values, size * 2);
                }
                values[size++] = readBoolean(p, boolean.class, "boolean");
            }
            return Arrays.copyOf(values, size);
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

    /** A {@code char} or {@code Character}: a JSON string of exactly one character. */
    static final class CharacterDeserializer extends StdScalarDeserializer<Character> {

        private static final long serialVersionUID = 1L;

        private final boolean primitive;

        private final String target;

        CharacterDeserializer(boolean primitive) {
            super(primitive ? char.class : Character.class);
            this.primitive = primitive;
            this.target = primitive ? "char" : "Character";
        }

        @Override
        public Character deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            JsonToken token = p.currentToken();
            if (token != JsonToken.VALUE_STRING) {
                throw refusal(p, handledType(), wrongTypeMessage(token, target));
            }
            String text = p.getText();
            if (text.length() != 1) {
                throw refusal(p, handledType(), invalidMessage(token, target) + ": a character takes exactly one");
            }
            return text.charAt(0);
        }

        @Override
        public Character getNullValue(DeserializationContext ctxt) throws JsonMappingException {
            if (primitive) {
                throw nullRefusal(ctxt, handledType(), target);
            }
            return null;
        }

        @Override
        public Object getAbsentValue(DeserializationContext ctxt) {
            return primitive ? Character.valueOf('\0') : null;
        }

        @Override
        public Object getEmptyValue(DeserializationContext ctxt) {
            return primitive ? Character.valueOf('\0') : null;
        }

        @Override
        public AccessPattern getNullAccessPattern() {
            return primitive ? AccessPattern.DYNAMIC : AccessPattern.CONSTANT;
        }

        @Override
        public LogicalType logicalType() {
            return LogicalType.Textual;
        }
    }

    // --- Date-time and enum targets: wrapped ---

    /** Wraps the date-time and enum deserializers Jackson and its modules provide. */
    private static final class TextShapedModifier extends BeanDeserializerModifier {

        private static final long serialVersionUID = 1L;

        @Override
        public JsonDeserializer<?> modifyDeserializer(
                DeserializationConfig config, BeanDescription beanDesc, JsonDeserializer<?> deserializer) {
            Class<?> raw = beanDesc.getBeanClass();
            if (DATE_TIME_TYPES.contains(raw) || Date.class.isAssignableFrom(raw)) {
                return new TextShapedDeserializer(deserializer, raw, true);
            }
            return deserializer;
        }

        @Override
        public JsonDeserializer<?> modifyEnumDeserializer(
                DeserializationConfig config,
                JavaType type,
                BeanDescription beanDesc,
                JsonDeserializer<?> deserializer) {
            return new TextShapedDeserializer(deserializer, type.getRawClass(), false);
        }
    }

    /**
     * A date-time or enum deserializer, wrapped: a date-time target refuses a JSON number or boolean before its own
     * deserializer runs, and a refusal by the wrapped deserializer is replaced by a value-free one.
     */
    static final class TextShapedDeserializer extends DelegatingDeserializer {

        private static final long serialVersionUID = 1L;

        private final Class<?> target;

        private final boolean refuseNumbersAndBooleans;

        TextShapedDeserializer(JsonDeserializer<?> delegate, Class<?> target, boolean refuseNumbersAndBooleans) {
            super(delegate);
            this.target = target;
            this.refuseNumbersAndBooleans = refuseNumbersAndBooleans;
        }

        @Override
        protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> newDelegatee) {
            return new TextShapedDeserializer(newDelegatee, target, refuseNumbersAndBooleans);
        }

        @Override
        public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            JsonToken token = p.currentToken();
            if (refuseNumbersAndBooleans && (token != null && (token.isNumeric() || token.isBoolean()))) {
                throw refusal(p, target, wrongTypeMessage(token, target.getSimpleName()));
            }
            try {
                return super.deserialize(p, ctxt);
            } catch (MismatchedInputException | StreamReadException refused) {
                String message = token == JsonToken.VALUE_STRING
                        ? invalidMessage(token, target.getSimpleName())
                        : wrongTypeMessage(token, target.getSimpleName());
                throw refusal(p, target, message);
            }
        }
    }
}
