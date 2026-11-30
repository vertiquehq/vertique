// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.NumberDeserializers;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * The {@code vertique-strict} {@link Number} deserializer: reads a JSON number only, through Jackson's standard
 * {@code Number} deserializer, and checks a {@link BigDecimal} result against {@link DecimalBound}.
 *
 * <p>A JSON string, boolean or container raises a {@link MismatchedInputException} naming only the token kind.
 */
final class BoundedNumberDeserializer extends StdScalarDeserializer<Object> {

    private static final long serialVersionUID = 1L;

    /** Creates the deserializer. */
    BoundedNumberDeserializer() {
        super(Number.class);
    }

    @Override
    public Object deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        JsonToken token = p.currentToken();
        if (token != JsonToken.VALUE_NUMBER_INT && token != JsonToken.VALUE_NUMBER_FLOAT) {
            throw MismatchedInputException.from(p, Number.class, "Expected a JSON number for Number; got " + token);
        }
        Object value;
        try {
            value = NumberDeserializers.NumberDeserializer.instance.deserialize(p, ctxt);
        } catch (NumberFormatException unreadable) {
            throw DecimalBound.unreadable(p);
        } catch (InvalidFormatException unreadable) {
            throw DecimalBound.refuseUnreadable(unreadable, p);
        }
        if (value instanceof BigDecimal decimal) {
            DecimalBound.checkRead(decimal, p);
        }
        return value;
    }

    @Override
    public LogicalType logicalType() {
        return NumberDeserializers.NumberDeserializer.instance.logicalType();
    }
}
