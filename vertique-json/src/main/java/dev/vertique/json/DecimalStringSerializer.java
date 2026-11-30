// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.introspect.AnnotatedConstructor;
import com.fasterxml.jackson.databind.introspect.AnnotatedField;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.introspect.AnnotatedMethod;
import com.fasterxml.jackson.databind.introspect.AnnotatedParameter;
import com.fasterxml.jackson.databind.ser.ContextualSerializer;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/**
 * Serializer router of {@link DecimalString}. For a {@link BigDecimal} property it returns
 * {@link DecimalStringValueSerializer}; for a supported container property it returns Jackson's standard serializer for
 * the property's type, which applies the leaf to each element through the annotation's {@code contentUsing}. Any other
 * property type, including a nested container, fails with a bounded message that names the property and quotes no
 * value.
 *
 * <p>INTERNAL framework seam: public so sibling modules can reference it, outside the compatibility promise. Applications
 * use {@link DecimalString}.
 */
public final class DecimalStringSerializer extends JsonSerializer<Object> implements ContextualSerializer {

    /** Creates the router; Jackson instantiates it through this constructor. */
    public DecimalStringSerializer() {
        // no state
    }

    @Override
    public JsonSerializer<?> createContextual(SerializerProvider provider, BeanProperty property)
            throws JsonMappingException {
        String rejection = rejection(property);
        if (rejection != null) {
            throw JsonMappingException.from(provider, rejection);
        }
        JavaType type = property.getType();
        if (type.hasRawClass(BigDecimal.class)) {
            return new DecimalStringValueSerializer();
        }
        return provider.findValueSerializer(type, property);
    }

    @Override
    public void serialize(Object value, JsonGenerator gen, SerializerProvider serializers) {
        throw new IllegalStateException("DecimalString serializer used without a property");
    }

    /**
     * Returns the failure message when {@code property} declares an unsupported shape, otherwise {@code null};
     * shared with {@link DecimalStringDeserializer}. The message names the property and quotes no value.
     */
    static String rejection(BeanProperty property) {
        if (property == null) {
            return "@DecimalString needs a property to annotate";
        }
        JavaType type = property.getType();
        String anyRejection = anyMemberRejection(property);
        if (anyRejection != null) {
            return anyRejection;
        }
        if (supported(type) && !hasWildcard(property.getMember())) {
            return null;
        }
        return "@DecimalString on property '" + property.getName() + "' ("
                + type.getRawClass().getName()
                + ") is not supported: use BigDecimal, Optional<BigDecimal>, BigDecimal[], "
                + "List/Set/Collection<BigDecimal> or Map<K, BigDecimal>, one container level only";
    }

    private static boolean supported(JavaType type) {
        if (type.hasRawClass(BigDecimal.class)) {
            return true;
        }
        JavaType content = type.getContentType();
        if (content == null || !content.hasRawClass(BigDecimal.class)) {
            return false;
        }
        if (type.isArrayType()) {
            return true;
        }
        if (type.isReferenceType()) {
            return type.hasRawClass(Optional.class);
        }
        Class<?> raw = type.getRawClass();
        boolean container = Collection.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw);
        // The element type must come from the declared type's own type arguments, not from a subclass's supertype.
        int bindings = type.containedTypeCount();
        return container && bindings > 0 && type.containedType(bindings - 1).hasRawClass(BigDecimal.class);
    }

    /**
     * Returns the failure message when {@code property} is an any-getter or any-setter member, otherwise
     * {@code null}; shared with {@link DecimalStringValueDeserializer}. The message names the property and quotes
     * no value.
     */
    static String anyMemberRejection(BeanProperty property) {
        if (property == null || !isAnyMember(property.getMember())) {
            return null;
        }
        return "@DecimalString on property '" + property.getName()
                + "' is not supported on a @JsonAnyGetter or @JsonAnySetter member";
    }

    /** An any-getter or any-setter has no property of its own to render as a string. */
    private static boolean isAnyMember(AnnotatedMember member) {
        if (member == null) {
            return false;
        }
        if (carriesEnabledAnyAnnotation(member)) {
            return true;
        }
        return member instanceof AnnotatedParameter parameter
                && parameter.getOwner() instanceof AnnotatedMember owner
                && carriesEnabledAnyAnnotation(owner);
    }

    /** {@code enabled = false} turns an any-getter or any-setter back into an ordinary property. */
    private static boolean carriesEnabledAnyAnnotation(AnnotatedMember member) {
        JsonAnyGetter getter = member.getAnnotation(JsonAnyGetter.class);
        JsonAnySetter setter = member.getAnnotation(JsonAnySetter.class);
        return (getter != null && getter.enabled()) || (setter != null && setter.enabled());
    }

    /** Jackson resolves a wildcard to its bound, so the declared member is checked for one. */
    private static boolean hasWildcard(AnnotatedMember member) {
        Type declared = declaredType(member);
        if (declared instanceof ParameterizedType parameterized) {
            for (Type argument : parameterized.getActualTypeArguments()) {
                if (argument instanceof WildcardType) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Type declaredType(AnnotatedMember member) {
        if (member instanceof AnnotatedField field) {
            return field.getAnnotated().getGenericType();
        }
        if (member instanceof AnnotatedMethod method) {
            Type[] parameters = method.getAnnotated().getGenericParameterTypes();
            return parameters.length == 1
                    ? parameters[0]
                    : method.getAnnotated().getGenericReturnType();
        }
        if (member instanceof AnnotatedParameter parameter) {
            Object owner = parameter.getOwner();
            Type[] parameters = null;
            if (owner instanceof AnnotatedConstructor constructor) {
                parameters = constructor.getAnnotated().getGenericParameterTypes();
            } else if (owner instanceof AnnotatedMethod method) {
                parameters = method.getAnnotated().getGenericParameterTypes();
            }
            if (parameters != null && parameter.getIndex() < parameters.length) {
                return parameters[parameter.getIndex()];
            }
        }
        return null;
    }
}
