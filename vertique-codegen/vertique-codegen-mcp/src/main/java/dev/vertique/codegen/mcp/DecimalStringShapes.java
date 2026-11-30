// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.codegen.mcp;

import java.util.Optional;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;

/**
 * Decides whether a tool parameter type is a shape {@code @DecimalString} can apply to: {@code BigDecimal}, or a
 * single {@code Optional}, array, {@code Collection} or {@code Map} level whose content is {@code BigDecimal}.
 *
 * <p>The content type of a collection or map is read from the declared type's resolved {@code Collection<E>} or
 * {@code Map<K, V>} supertype, so it does not depend on the position of the type argument. Anything else, including
 * a nested container, a raw type, a wildcard, a type variable or a type that declares no type arguments itself, is
 * unsupported.
 */
final class DecimalStringShapes {

    /** The fully-qualified name of the annotation, matched by name so the processor needs no dependency on it. */
    static final String DECIMAL_STRING = "dev.vertique.json.DecimalString";

    private static final String BIG_DECIMAL = "java.math.BigDecimal";
    private static final String OPTIONAL = "java.util.Optional";
    private static final String COLLECTION = "java.util.Collection";
    private static final String MAP = "java.util.Map";

    private final Types types;

    DecimalStringShapes(Types types) {
        this.types = types;
    }

    /**
     * Returns {@code true} when {@code type} is a shape {@code @DecimalString} supports.
     *
     * @param type the declared parameter type
     * @return whether the annotation may be carried onto a component of that type
     */
    boolean isSupported(TypeMirror type) {
        if (isBigDecimal(type)) {
            return true;
        }
        if (type instanceof ArrayType array) {
            return isBigDecimal(array.getComponentType());
        }
        if (!(type instanceof DeclaredType declared)
                || declared.getTypeArguments().isEmpty()) {
            return false;
        }
        if (qualifiedName(declared).equals(OPTIONAL)) {
            return isBigDecimal(declared.getTypeArguments().get(0));
        }
        return content(declared, COLLECTION, 0)
                .or(() -> content(declared, MAP, 1))
                .filter(this::isBigDecimal)
                .isPresent();
    }

    /** Resolves the type argument at {@code index} of the {@code target} supertype of {@code type}, if it has one. */
    private Optional<TypeMirror> content(DeclaredType type, String target, int index) {
        if (qualifiedName(type).equals(target)) {
            return type.getTypeArguments().size() > index
                    ? Optional.of(type.getTypeArguments().get(index))
                    : Optional.empty();
        }
        for (TypeMirror supertype : types.directSupertypes(type)) {
            if (supertype instanceof DeclaredType declared) {
                Optional<TypeMirror> found = content(declared, target, index);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }

    private boolean isBigDecimal(TypeMirror type) {
        return type instanceof DeclaredType declared && qualifiedName(declared).equals(BIG_DECIMAL);
    }

    private static String qualifiedName(DeclaredType declared) {
        return ((TypeElement) declared.asElement()).getQualifiedName().toString();
    }
}
