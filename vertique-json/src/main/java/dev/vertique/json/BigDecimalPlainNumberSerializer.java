// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.WritableTypeId;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;
import com.fasterxml.jackson.databind.ser.std.StdScalarSerializer;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * The {@code vertique-strict} type-level {@link BigDecimal} serializer: writes a plain JSON number, never scientific
 * notation, keeping a non-negative scale ({@code 1.50} stays {@code 1.50}).
 *
 * <p>A value whose scale magnitude exceeds 1,000, or whose plain form would exceed 1,000 characters, is refused with
 * a {@link JsonMappingException} naming only the bound, before its plain form is built (see {@link DecimalBound}).
 * A property carrying {@link DecimalString} is not affected: Jackson's property-over-type precedence applies the
 * annotation's serializer instead.
 */
final class BigDecimalPlainNumberSerializer extends StdScalarSerializer<BigDecimal> {

    private static final long serialVersionUID = 1L;

    /** Creates the serializer. */
    BigDecimalPlainNumberSerializer() {
        super(BigDecimal.class);
    }

    @Override
    public void serialize(BigDecimal value, JsonGenerator gen, SerializerProvider provider) throws IOException {
        String plain;
        try {
            plain = DecimalBound.plainForWrite(value);
        } catch (IllegalArgumentException rejected) {
            throw JsonMappingException.from(gen, rejected.getMessage());
        }
        gen.writeNumber(plain);
    }

    @Override
    public void serializeWithType(
            BigDecimal value, JsonGenerator gen, SerializerProvider provider, TypeSerializer typeSer)
            throws IOException {
        WritableTypeId typeId = typeSer.writeTypePrefix(gen, typeSer.typeId(value, JsonToken.VALUE_NUMBER_FLOAT));
        serialize(value, gen, provider);
        typeSer.writeTypeSuffix(gen, typeId);
    }

    @Override
    public void acceptJsonFormatVisitor(JsonFormatVisitorWrapper visitor, JavaType typeHint)
            throws JsonMappingException {
        visitFloatFormat(visitor, typeHint, JsonParser.NumberType.BIG_DECIMAL);
    }
}
