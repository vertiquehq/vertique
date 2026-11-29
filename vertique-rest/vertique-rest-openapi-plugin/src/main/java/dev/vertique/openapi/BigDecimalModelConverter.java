// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.openapi;

import com.fasterxml.jackson.databind.JavaType;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import java.lang.annotation.Annotation;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Swagger {@link ModelConverter} that publishes the {@code vertique-strict} decimal string schema
 * for a {@link BigDecimal} held by a schema property annotated with {@code
 * dev.vertique.json.DecimalString}.
 *
 * <p>Every other {@code BigDecimal} (unannotated, a body parameter, a return value, the payload of
 * a {@code Future}) stays a JSON {@code number}, the default Jackson wire form. The annotation is
 * matched by its fully qualified name, so this module carries no dependency on {@code
 * vertique-json}; a look-alike annotation from another package is ignored.
 *
 * <p>Register this converter in the {@code swagger-maven-plugin} configuration, typically
 * alongside {@link FutureModelConverter}:
 *
 * <pre>{@code
 * <modelConverterClasses>
 *     <modelConverterClass>dev.vertique.openapi.FutureModelConverter</modelConverterClass>
 *     <modelConverterClass>dev.vertique.openapi.BigDecimalModelConverter</modelConverterClass>
 * </modelConverterClasses>
 * }</pre>
 *
 * <p><strong>Supported shapes.</strong> Swagger passes the property's annotations to every resolve
 * call below the property, so the converter publishes strings for one container level: a {@code
 * BigDecimal}, an {@code Optional<BigDecimal>}, a {@code BigDecimal[]}, a {@code List}, {@code Set}
 * or {@code Collection} subtype whose own last type argument is exactly {@code BigDecimal}, and a
 * {@code Map} subtype whose own last type argument is exactly {@code BigDecimal} (the values; map
 * keys are never resolved as schemas). Any other annotated shape (nested containers, wildcard or
 * raw element types, a subclass with a fixed element type) is left to the next converter, which
 * publishes the stock schema: the annotation is dropped from the call so deeper calls do not see
 * it.
 *
 * <p><strong>Grammar mirror.</strong> The emitted {@code pattern} and {@code maxLength} describe the
 * same plain decimal literal grammar enforced at runtime by {@code
 * dev.vertique.json.BigDecimalStrictStringDeserializer} (no exponent notation, at most 100
 * characters) — but the spec-side pattern is deliberately <strong>anchored</strong>
 * ({@code ^-?[0-9]+(\.[0-9]+)?$}), unlike the deserializer's unanchored {@code -?[0-9]+(\.[0-9]+)?}.
 * JSON Schema {@code pattern} has ECMA-262 <em>search</em> semantics — like {@link
 * java.util.regex.Matcher#find()} — so an unanchored pattern would match any string that merely
 * <em>contains</em> a digit run. {@link java.util.regex.Matcher#matches()}, which the deserializer
 * uses, is implicitly anchored to the whole input.
 *
 * <p>A <em>Java</em>-based validator can still accept a value carrying one trailing line terminator
 * (e.g. {@code "1.50\n"}), because Java's {@code $} — without {@code MULTILINE} — matches either at
 * the end of input or immediately before a final line terminator ({@code \n}, {@code \r\n}, {@code
 * \r}, {@code U+0085}, {@code U+2028} and {@code U+2029} all slip through). An <em>ECMA-262</em>
 * validator has no such gap. In every case the direction is safe: the deserializer requires the
 * entire input, terminator included, to fall inside the grammar, so a value a lenient client-side
 * validator let through is still rejected with a 400 at the boundary.
 *
 * <p><strong>Chain-end contract:</strong> delegates to the next converter via {@link
 * ConverterChain#delegate}, which returns {@code null} rather than throwing when this converter is
 * last in the configured chain.
 */
public final class BigDecimalModelConverter implements ModelConverter {

    /**
     * Creates a converter after safely initializing swagger-core's shared registry.
     */
    public BigDecimalModelConverter() {
        ConverterRegistryBootstrap.initialize();
    }

    /** Maximum accepted length, in characters, of the decimal literal (mirrors the deserializer). */
    private static final int MAX_LENGTH = 100;

    /**
     * The plain decimal literal grammar, anchored with {@code ^}/{@code $} because JSON Schema
     * {@code pattern} has ECMA-262 search (unanchored) semantics — see the class-level "Grammar
     * mirror" note.
     */
    private static final String DECIMAL_PATTERN = "^-?[0-9]+(\\.[0-9]+)?$";

    /** Fully qualified name of the annotation that selects the string form. */
    private static final String DECIMAL_STRING = "dev.vertique.json.DecimalString";

    /**
     * Resolves the schema for the given type. The call whose raw class is exactly {@link
     * BigDecimal} and which carries the decimal-string annotation for a schema property returns the
     * string schema. A container-level call carrying the annotation for an unsupported shape
     * continues the chain without the annotation. Everything else is delegated unchanged.
     *
     * @param type the annotated type being resolved
     * @param context the current model converter context
     * @param chain the remaining converters in the resolution chain
     * @return a {@link StringSchema} for an annotated {@link BigDecimal} property, or the result of
     *     the next converter in {@code chain}, or {@code null} if the chain is exhausted
     */
    @Override
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
        if (!isAnnotated(type)) {
            return ConverterChain.delegate(type, context, chain);
        }
        JavaType javaType = Json.mapper().constructType(type.getType());
        if (javaType != null && BigDecimal.class.equals(javaType.getRawClass())) {
            if (type.isSchemaProperty()) {
                return new StringSchema()
                        .format("decimal")
                        .pattern(DECIMAL_PATTERN)
                        .maxLength(MAX_LENGTH);
            }
            return ConverterChain.delegate(type, context, chain);
        }
        if (isSupportedContainer(type.getType(), javaType)) {
            return ConverterChain.delegate(type, context, chain);
        }
        return ConverterChain.delegate(withoutDecimalString(type), context, chain);
    }

    private static boolean isAnnotated(AnnotatedType type) {
        Annotation[] annotations = type.getCtxAnnotations();
        if (annotations == null) {
            return false;
        }
        for (Annotation annotation : annotations) {
            if (DECIMAL_STRING.equals(annotation.annotationType().getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSupportedContainer(Type declared, JavaType javaType) {
        if (javaType == null) {
            return false;
        }
        Class<?> raw = javaType.getRawClass();
        if (raw.isArray()) {
            return BigDecimal.class.equals(raw.getComponentType());
        }
        if (!(Optional.class.equals(raw)
                || Collection.class.isAssignableFrom(raw) && isSupportedCollection(raw)
                || Map.class.isAssignableFrom(raw))) {
            return false;
        }
        if (declared instanceof ParameterizedType parameterized) {
            Type[] arguments = parameterized.getActualTypeArguments();
            return arguments.length > 0 && BigDecimal.class.equals(arguments[arguments.length - 1]);
        }
        if (declared instanceof JavaType) {
            // Jackson already resolved wildcards to their bound, so it cannot tell them apart.
            JavaType last = lastOwnTypeArgument(javaType);
            return last != null && BigDecimal.class.equals(last.getRawClass());
        }
        return false;
    }

    private static boolean isSupportedCollection(Class<?> raw) {
        return List.class.isAssignableFrom(raw) || Set.class.isAssignableFrom(raw) || Collection.class.equals(raw);
    }

    private static JavaType lastOwnTypeArgument(JavaType javaType) {
        int count = javaType.containedTypeCount();
        return count == 0 ? null : javaType.containedType(count - 1);
    }

    private static AnnotatedType withoutDecimalString(AnnotatedType type) {
        List<Annotation> kept = new ArrayList<>();
        for (Annotation annotation : type.getCtxAnnotations()) {
            if (!DECIMAL_STRING.equals(annotation.annotationType().getName())) {
                kept.add(annotation);
            }
        }
        return new AnnotatedType()
                .type(type.getType())
                .name(type.getName())
                .parent(type.getParent())
                .jsonUnwrappedHandler(type.getJsonUnwrappedHandler())
                .skipOverride(type.isSkipOverride())
                .schemaProperty(type.isSchemaProperty())
                .ctxAnnotations(kept.toArray(Annotation[]::new))
                .resolveAsRef(type.isResolveAsRef())
                .resolveEnumAsRef(type.isResolveEnumAsRef())
                .jsonViewAnnotation(type.getJsonViewAnnotation())
                .includePropertiesWithoutJSONView(type.isIncludePropertiesWithoutJSONView())
                .skipSchemaName(type.isSkipSchemaName())
                .skipJsonIdentity(type.isSkipJsonIdentity())
                .propertyName(type.getPropertyName())
                .subtype(type.isSubtype())
                .components(type.getComponents());
    }
}
