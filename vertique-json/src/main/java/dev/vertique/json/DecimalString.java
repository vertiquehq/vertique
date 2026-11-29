// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a property whose {@code BigDecimal} values travel as bounded plain-decimal strings of at most
 * {@link #MAX_LENGTH} characters matching {@link #PLAIN_DECIMAL}.
 *
 * <p>The property may be a {@code BigDecimal}, or one container level around it: an {@code Optional}, a
 * {@code BigDecimal[]}, a {@code List}, {@code Set} or {@code Collection} of {@code BigDecimal}, or a {@code Map} of
 * any key type with {@code BigDecimal} values; map keys use Jackson's key handling and are not touched. Empty, null
 * and absent values follow Jackson's standard behaviour for the container.
 *
 * <p>It is an ordinary Jackson annotation and works with any Jackson 2 mapper; nothing is registered. Jackson's
 * property-over-type precedence makes it win over a profile's type-level {@code BigDecimal} serializers and
 * deserializers. Reading accepts only JSON strings (a JSON number at an annotated position is refused); writing
 * refuses a value whose plain form would exceed {@link #MAX_LENGTH} characters before building any string. Any other
 * property type, including a nested container, fails when the mapper builds the property's serializer or
 * deserializer, with a bounded message that names the property and quotes no value.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@JacksonAnnotationsInside
@JsonSerialize(using = DecimalStringSerializer.class, contentUsing = DecimalStringValueSerializer.class)
@JsonDeserialize(using = DecimalStringDeserializer.class, contentUsing = DecimalStringValueDeserializer.class)
public @interface DecimalString {

    /** The longest accepted or written plain form, in characters. */
    int MAX_LENGTH = 100;

    /** The accepted plain-decimal grammar. */
    String PLAIN_DECIMAL = "-?[0-9]+(\\.[0-9]+)?";

    /** {@link #PLAIN_DECIMAL} anchored for a schema {@code pattern}. */
    String ANCHORED_PLAIN_DECIMAL_PATTERN = "^" + PLAIN_DECIMAL + "$";
}
