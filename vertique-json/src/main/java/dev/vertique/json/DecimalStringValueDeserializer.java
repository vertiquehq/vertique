// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import java.io.IOException;
import java.math.BigDecimal;

/**
 * Leaf deserializer of {@link DecimalString}: reads only a JSON string, with the grammar and length bound of
 * {@link BigDecimalStrictStringDeserializer}; every other token is refused without echoing its content.
 *
 * <p>INTERNAL framework seam: public so sibling modules can reference it, outside the compatibility promise. Applications
 * use {@link DecimalString}.
 */
public final class DecimalStringValueDeserializer extends JsonDeserializer<BigDecimal>
        implements ContextualDeserializer {

    private static final BigDecimalStrictStringDeserializer DELEGATE = new BigDecimalStrictStringDeserializer();

    /** Creates the deserializer; Jackson instantiates it through this constructor. */
    public DecimalStringValueDeserializer() {
        // no state
    }

    /**
     * Refuses an any-setter member, which Jackson reaches only through the annotation's element deserializer and
     * which has no property of its own to read as a string.
     */
    @Override
    public JsonDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property)
            throws JsonMappingException {
        String rejection = DecimalStringSerializer.anyMemberRejection(property);
        if (rejection != null) {
            throw JsonMappingException.from(ctxt, rejection);
        }
        return this;
    }

    @Override
    public BigDecimal deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        return DELEGATE.deserialize(p, ctxt);
    }
}
