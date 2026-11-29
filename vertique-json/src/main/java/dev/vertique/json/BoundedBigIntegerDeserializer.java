// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.deser.std.NumberDeserializers;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.io.IOException;
import java.math.BigInteger;

/**
 * The {@code vertique-strict} type-level {@link BigInteger} deserializer: reads a JSON number only.
 *
 * <p>The parser bounds the token length. A float token's decimal is checked against {@link DecimalBound} first, so
 * {@code 1e1001} is refused while the integral {@code 12e999} binds; the float token is then handed to Jackson's
 * standard {@code BigInteger} deserializer. A JSON string, boolean or container raises a
 * {@link MismatchedInputException} naming only the token kind.
 */
final class BoundedBigIntegerDeserializer extends StdScalarDeserializer<BigInteger> {

    private static final long serialVersionUID = 1L;

    /** Creates the deserializer. */
    BoundedBigIntegerDeserializer() {
        super(BigInteger.class);
    }

    @Override
    public BigInteger deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        JsonToken token = p.currentToken();
        if (token == JsonToken.VALUE_NUMBER_FLOAT) {
            DecimalBound.checkRead(p.getDecimalValue(), p);
        } else if (token != JsonToken.VALUE_NUMBER_INT) {
            throw MismatchedInputException.from(
                    p, BigInteger.class, "Expected a JSON number for BigInteger; got " + token);
        }
        return NumberDeserializers.BigIntegerDeserializer.instance.deserialize(p, ctxt);
    }

    @Override
    public LogicalType logicalType() {
        return LogicalType.Integer;
    }
}
