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
import java.math.BigInteger;

/**
 * The {@code vertique-strict} type-level {@link BigInteger} deserializer: reads a JSON number only.
 *
 * <p>The parser bounds the token length. A float token's decimal is checked against {@link DecimalBound} first, so
 * {@code 1e1001} is refused while the integral {@code 12e999} binds; the decimal is then converted exactly, so an
 * integral float token such as {@code 1.0} binds and a non-zero fraction such as {@code 1.5} is refused. A JSON
 * string, boolean or container, and a fraction, raise a {@link MismatchedInputException} naming only the token kind
 * and the target type.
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
        if (token == JsonToken.VALUE_NUMBER_INT) {
            return p.getBigIntegerValue();
        }
        if (token != JsonToken.VALUE_NUMBER_FLOAT) {
            throw MismatchedInputException.from(
                    p, BigInteger.class, "Expected a JSON number for BigInteger; got " + token);
        }
        BigDecimal decimal = DecimalBound.checkRead(DecimalBound.readDecimal(p), p);
        try {
            return decimal.toBigIntegerExact();
        } catch (ArithmeticException fraction) {
            throw MismatchedInputException.from(
                    p, BigInteger.class, StrictScalarDeserializers.notWholeMessage("BigInteger"));
        }
    }

    @Override
    public LogicalType logicalType() {
        return LogicalType.Integer;
    }
}
