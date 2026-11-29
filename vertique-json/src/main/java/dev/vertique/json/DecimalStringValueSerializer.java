// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * Leaf serializer of {@link DecimalString}: writes a {@link BigDecimal} as a JSON string in the bounded plain form of
 * {@link BigDecimalAsStringSerializer}, the length computed from precision and scale before any string is built.
 *
 * <p>INTERNAL framework seam: public so sibling modules can reference it, outside the compatibility promise. Applications
 * use {@link DecimalString}.
 */
public final class DecimalStringValueSerializer extends JsonSerializer<BigDecimal> {

    private static final BigDecimalAsStringSerializer DELEGATE = new BigDecimalAsStringSerializer();

    /** Creates the serializer; Jackson instantiates it through this constructor. */
    public DecimalStringValueSerializer() {
        // no state
    }

    @Override
    public void serialize(BigDecimal value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
        DELEGATE.serialize(value, gen, serializers);
    }
}
