// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import java.math.BigDecimal;

/**
 * Deserializer router of {@link DecimalString}. For a {@link BigDecimal} property it returns
 * {@link DecimalStringValueDeserializer}; for a supported container property it returns Jackson's standard
 * deserializer for the property's type, which applies the leaf to each element through the annotation's
 * {@code contentUsing}. Any other property type, including a nested container, fails with a bounded message that names
 * the property and quotes no value.
 *
 * <p>INTERNAL framework seam: public so sibling modules can reference it, outside the compatibility promise. Applications
 * use {@link DecimalString}.
 */
public final class DecimalStringDeserializer extends JsonDeserializer<Object> implements ContextualDeserializer {

    /** Creates the router; Jackson instantiates it through this constructor. */
    public DecimalStringDeserializer() {
        // no state
    }

    @Override
    public JsonDeserializer<?> createContextual(DeserializationContext ctxt, BeanProperty property)
            throws JsonMappingException {
        String rejection = DecimalStringSerializer.rejection(property);
        if (rejection != null) {
            throw JsonMappingException.from(ctxt, rejection);
        }
        JavaType type = property.getType();
        if (type.hasRawClass(BigDecimal.class)) {
            return new DecimalStringValueDeserializer();
        }
        return ctxt.findContextualValueDeserializer(type, property);
    }

    @Override
    public Object deserialize(JsonParser p, DeserializationContext ctxt) {
        throw new IllegalStateException("DecimalString deserializer used without a property");
    }
}
