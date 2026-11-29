// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * Leaf deserializer of {@link DecimalString}: reads only a JSON string, with the grammar and length bound of
 * {@link BigDecimalStrictStringDeserializer}; every other token is refused without echoing its content.
 *
 * <p>INTERNAL framework seam: public so sibling modules can reference it, outside the compatibility promise. Applications
 * use {@link DecimalString}.
 */
public final class DecimalStringValueDeserializer extends JsonDeserializer<BigDecimal> {

    private static final BigDecimalStrictStringDeserializer DELEGATE = new BigDecimalStrictStringDeserializer();

    /** Creates the deserializer; Jackson instantiates it through this constructor. */
    public DecimalStringValueDeserializer() {
        // no state
    }

    @Override
    public BigDecimal deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        return DELEGATE.deserialize(p, ctxt);
    }
}
