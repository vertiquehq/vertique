// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * The {@code vertique-strict} type-level {@link BigDecimal} deserializer: reads a JSON number only, exactly and with
 * the scale of its text, and checks it against {@link DecimalBound}.
 *
 * <p>A JSON string, boolean or container raises a {@link MismatchedInputException} naming only the token kind. A
 * property carrying {@link DecimalString} is not affected: its annotation's deserializer reads the string form.
 */
final class BoundedBigDecimalDeserializer extends StdScalarDeserializer<BigDecimal> {

    private static final long serialVersionUID = 1L;

    /** Creates the deserializer. */
    BoundedBigDecimalDeserializer() {
        super(BigDecimal.class);
    }

    @Override
    public BigDecimal deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        JsonToken token = p.currentToken();
        if (token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT) {
            return DecimalBound.checkRead(DecimalBound.readDecimal(p), p);
        }
        throw MismatchedInputException.from(p, BigDecimal.class, "Expected a JSON number for BigDecimal; got " + token);
    }

    @Override
    public LogicalType logicalType() {
        return LogicalType.Float;
    }
}
