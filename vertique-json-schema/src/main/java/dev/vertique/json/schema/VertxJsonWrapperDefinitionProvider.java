// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json.schema;

import com.fasterxml.classmate.ResolvedType;
import com.github.victools.jsonschema.generator.CustomDefinition;
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2;
import com.github.victools.jsonschema.generator.SchemaGenerationContext;
import java.util.List;
import java.util.Map;

/**
 * The Victools general-type definition provider that describes Vert.x's {@code JsonObject} as a
 * {@code Map<String, Object>} and {@code JsonArray} as a {@code List<Object>}, the plain JSON object
 * and array they serialize as, in both schema directions.
 *
 * <p>It matches the erased type by fully qualified class name, because this module has no Vert.x
 * dependency. It delegates to the generator's own definition of the plain container, so the two
 * shapes are equal by construction. It is registered after the profile override provider, so a
 * profile's schema-type override for a wrapper keeps precedence, and ahead of the input direction's
 * opaque-type description, so every other opaque type, {@code Buffer} included, still accepts any
 * JSON value.
 */
final class VertxJsonWrapperDefinitionProvider implements CustomDefinitionProviderV2 {

    private static final String JSON_OBJECT = "io.vertx.core.json.JsonObject";

    private static final String JSON_ARRAY = "io.vertx.core.json.JsonArray";

    @Override
    public CustomDefinition provideCustomSchemaDefinition(ResolvedType resolvedType, SchemaGenerationContext context) {
        if (resolvedType == null) {
            return null;
        }
        String name = resolvedType.getErasedType().getName();
        ResolvedType plain;
        if (JSON_OBJECT.equals(name)) {
            plain = context.getTypeContext().resolve(Map.class, String.class, Object.class);
        } else if (JSON_ARRAY.equals(name)) {
            plain = context.getTypeContext().resolve(List.class, Object.class);
        } else {
            return null;
        }
        return new CustomDefinition(
                context.createDefinition(plain),
                CustomDefinition.DefinitionType.STANDARD,
                CustomDefinition.AttributeInclusion.NO);
    }
}
