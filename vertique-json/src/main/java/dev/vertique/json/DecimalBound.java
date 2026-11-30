// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.core.exc.StreamReadException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * The single decimal bound of the {@code vertique-strict} profile: 1,000.
 *
 * <p>On read, a numeric token longer than {@value #MAX} characters is refused by the parser's
 * {@code maxNumberLength}, and every {@link BigDecimal} a strict deserializer produces is checked here for a scale
 * magnitude of at most {@value #MAX}. On write, a {@link BigDecimal} whose scale magnitude exceeds {@value #MAX}, or
 * whose plain form would exceed {@value #MAX} characters, is refused before the plain form is built. The read side
 * deliberately checks no plain-form length: the write bound alone is enough for the profile to read back everything
 * it writes.
 *
 * <p>Every rejection message names only the bound, never the value.
 */
final class DecimalBound {

    /** The bound: the longest numeric token, the largest scale magnitude and the longest written plain form. */
    static final int MAX = 1000;

    /** The value-free message of a read-side rejection. */
    static final String READ_MESSAGE = "Decimal number exceeds the maximum scale magnitude of 1,000";

    /** The value-free message of a write-side rejection. */
    static final String WRITE_MESSAGE =
            "BigDecimal exceeds the write bound: scale magnitude at most 1,000 and plain form at most 1,000 characters";

    private DecimalBound() {}

    /**
     * Returns the parser's numeric token length limit under the bound: the smaller of the inherited limit and
     * {@value #MAX}.
     *
     * @param inherited the operator's inherited {@code maxNumberLength}
     * @return {@code min(inherited, 1000)}
     */
    static int maxNumberLength(int inherited) {
        return Math.min(inherited, MAX);
    }

    /**
     * Checks a decimal produced on read.
     *
     * @param value  the decimal; never {@code null}
     * @param parser the parser that produced it, used only for the error location; may be {@code null}
     * @return {@code value}, unchanged
     * @throws StreamConstraintsException when its scale magnitude exceeds {@value #MAX}
     */
    static BigDecimal checkRead(BigDecimal value, JsonParser parser) throws StreamConstraintsException {
        int scale = value.scale();
        if (scale > MAX || scale < -MAX) {
            throw new StreamConstraintsException(READ_MESSAGE, parser == null ? null : parser.currentTokenLocation());
        }
        return value;
    }

    /**
     * Reads the decimal of the parser's current numeric token, refusing a token the parser cannot convert, such as
     * one whose exponent overflows {@code int}, with the value-free read-side rejection instead of a message that
     * quotes the token.
     *
     * @param parser the parser positioned on a numeric token; never {@code null}
     * @return the exact decimal
     * @throws StreamConstraintsException when the token cannot be converted
     * @throws IOException                when the parser fails for another reason
     */
    static BigDecimal readDecimal(JsonParser parser) throws IOException {
        if (parser.isNaN()) {
            // A non-finite double from a token buffer or a conversion has no decimal form.
            throw new StreamConstraintsException(FiniteFloatingPointSerdes.TREE_MESSAGE, parser.currentTokenLocation());
        }
        try {
            return parser.getDecimalValue();
        } catch (NumberFormatException | StreamReadException unreadable) {
            if (unreadable instanceof StreamConstraintsException constraint) {
                throw constraint;
            }
            throw unreadable(parser);
        }
    }

    /**
     * Maps the failure of a Jackson deserializer that could not convert a numeric token to a {@link BigDecimal} to
     * the value-free read-side refusal, because Jackson's own message quotes the token.
     *
     * @param failure the failure raised by the delegate; never {@code null}
     * @param parser  the parser, used only for the error location; may be {@code null}
     * @return the value-free refusal to throw when {@code failure} is such a conversion failure, else
     *     {@code failure} itself
     */
    static IOException refuseUnreadable(InvalidFormatException failure, JsonParser parser) {
        return BigDecimal.class.equals(failure.getTargetType()) ? unreadable(parser) : failure;
    }

    /** A read performed by a delegate deserializer. */
    @FunctionalInterface
    interface DelegateRead {
        /**
         * Performs the read.
         *
         * @return the value read
         * @throws IOException when the read fails
         */
        Object read() throws IOException;
    }

    /**
     * Runs a delegate deserializer, mapping its failure to convert a numeric token to the value-free read-side
     * refusal, because Jackson's own message quotes the token.
     *
     * @param delegate the read to run
     * @param parser   the parser, used only for the error location
     * @return what the delegate read
     * @throws IOException the value-free refusal, or any other failure of the delegate unchanged
     */
    static Object guarded(DelegateRead delegate, JsonParser parser) throws IOException {
        try {
            return delegate.read();
        } catch (NumberFormatException unreadable) {
            throw unreadable(parser);
        } catch (InvalidFormatException unreadable) {
            throw refuseUnreadable(unreadable, parser);
        }
    }

    /**
     * Builds the value-free refusal of a numeric token the parser cannot convert. The cause is deliberately not
     * chained, because the parser's own message quotes the token.
     *
     * @param parser the parser, used only for the error location; may be {@code null}
     * @return the refusal to throw
     */
    static StreamConstraintsException unreadable(JsonParser parser) {
        return new StreamConstraintsException(READ_MESSAGE, parser == null ? null : parser.currentTokenLocation());
    }

    /**
     * Returns the plain form of a decimal about to be written, refusing it first when it exceeds the write bound.
     * The length is computed from precision and scale, so an oversized value is refused without building its
     * digits.
     *
     * @param value the decimal; never {@code null}
     * @return {@link BigDecimal#toPlainString()} of {@code value}
     * @throws IllegalArgumentException with {@link #writeMessage} when the scale magnitude exceeds {@value #MAX} or
     *     the plain form would exceed {@value #MAX} characters
     */
    static String plainForWrite(BigDecimal value) {
        if (!withinWriteBound(value)) {
            throw new IllegalArgumentException(writeMessage(value));
        }
        return value.toPlainString();
    }

    /**
     * Builds the message of a write-side rejection: the bound, the offending scale and the computed plain length,
     * never the value.
     *
     * @param value the refused decimal; never {@code null}
     * @return {@link #WRITE_MESSAGE} followed by the scale and the plain length of {@code value}
     */
    static String writeMessage(BigDecimal value) {
        return WRITE_MESSAGE + " (scale " + value.scale() + ", plain form length " + plainLength(value) + ")";
    }

    /**
     * Tells whether a decimal about to be written is within the write bound, without building its plain form.
     *
     * @param value the decimal; never {@code null}
     * @return {@code true} when its scale magnitude is at most {@value #MAX} and its plain form would be at most
     *     {@value #MAX} characters
     */
    static boolean withinWriteBound(BigDecimal value) {
        int scale = value.scale();
        return scale <= MAX && scale >= -MAX && plainLength(value) <= MAX;
    }

    /**
     * Computes the length of {@link BigDecimal#toPlainString()} without building it.
     *
     * @param value the decimal; never {@code null}
     * @return the exact plain-form length
     */
    private static long plainLength(BigDecimal value) {
        int scale = value.scale();
        if (value.signum() == 0 && scale <= 0) {
            return 1;
        }
        long precision = value.precision();
        long digits;
        if (scale <= 0) {
            digits = precision - scale;
        } else if (precision > scale) {
            digits = precision + 1;
        } else {
            digits = scale + 2L;
        }
        return value.signum() < 0 ? digits + 1 : digits;
    }
}
