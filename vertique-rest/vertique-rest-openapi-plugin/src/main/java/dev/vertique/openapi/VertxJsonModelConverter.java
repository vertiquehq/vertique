// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.openapi;

import com.fasterxml.jackson.databind.JavaType;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.Iterator;

/**
 * Swagger {@link ModelConverter} that resolves Vert.x's {@link JsonObject} and {@link JsonArray} to
 * the plain JSON object and array they serialize as in the generated OpenAPI specification.
 *
 * <p>Without this converter, swagger-core describes each wrapper as a bean: {@code JsonObject} with
 * {@code map} and {@code empty} properties, {@code JsonArray} with {@code list}, {@code null} and
 * {@code empty} properties. With it, {@code JsonObject} is an {@code object} schema with no
 * properties and {@code JsonArray} is an {@code array} schema whose items accept any value, the same
 * shapes the runtime schema generators publish for the two wrappers.
 *
 * <p>Register this converter in the {@code swagger-maven-plugin} configuration:
 *
 * <pre>{@code
 * <modelConverterClasses>
 *     <modelConverterClass>dev.vertique.openapi.VertxJsonModelConverter</modelConverterClass>
 * </modelConverterClasses>
 * }</pre>
 *
 * <p><strong>Chain-end contract:</strong> for any other type, delegates to the next converter via
 * {@link ConverterChain#delegate}, which returns {@code null} rather than throwing when this
 * converter is last in the configured chain.
 */
public final class VertxJsonModelConverter implements ModelConverter {

    /**
     * Creates a converter after safely initializing swagger-core's shared registry.
     */
    public VertxJsonModelConverter() {
        ConverterRegistryBootstrap.initialize();
    }

    /**
     * Resolves the schema for the given type: an {@code object} schema with no properties for
     * {@link JsonObject}, an {@code array} schema whose items accept any value for {@link JsonArray},
     * and the next converter's result for every other type.
     *
     * @param type the annotated type being resolved
     * @param context the current model converter context
     * @param chain the remaining converters in the resolution chain
     * @return the wrapper's plain schema, or the result of the next converter in {@code chain}, or
     *     {@code null} if the chain is exhausted
     */
    @Override
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
        JavaType javaType = Json.mapper().constructType(type.getType());
        if (javaType != null) {
            if (JsonObject.class.equals(javaType.getRawClass())) {
                return new ObjectSchema();
            }
            if (JsonArray.class.equals(javaType.getRawClass())) {
                return new ArraySchema().items(new Schema<>());
            }
        }
        return ConverterChain.delegate(type, context, chain);
    }
}
