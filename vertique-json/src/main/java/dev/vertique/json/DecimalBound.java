// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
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
     * Returns the plain form of a decimal about to be written, refusing it first when it exceeds the write bound.
     * The length is computed from precision and scale, so an oversized value is refused without building its
     * digits.
     *
     * @param value the decimal; never {@code null}
     * @return {@link BigDecimal#toPlainString()} of {@code value}
     * @throws IllegalArgumentException with {@link #WRITE_MESSAGE} when the scale magnitude exceeds {@value #MAX} or
     *     the plain form would exceed {@value #MAX} characters
     */
    static String plainForWrite(BigDecimal value) {
        if (!withinWriteBound(value)) {
            throw new IllegalArgumentException(WRITE_MESSAGE);
        }
        return value.toPlainString();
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
