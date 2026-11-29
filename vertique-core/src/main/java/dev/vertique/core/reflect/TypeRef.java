// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.reflect;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;

/**
 * A literal for a generic type: {@code new TypeRef<List<Item>>() {}.type()}. Captures the sole type argument of
 * the direct generic superclass of the instance's class, {@code TypeRef<X>} for a direct anonymous subclass. An
 * intermediate class between it and {@code TypeRef} must declare one type variable and pass it straight through as
 * its superclass's argument, as {@code abstract class Sub<V> extends TypeRef<V>} does.
 *
 * <p>A literal is not a value: instances do not override {@code equals} or {@code hashCode}.
 *
 * @param <T> the type the literal states
 */
public abstract class TypeRef<T> {
    private static final String MESSAGE = "TypeRef must be created as an anonymous parameterized subclass";

    private final Type type;

    /**
     * @throws IllegalArgumentException when the direct superclass is not parameterized with one type argument, or an
     *     intermediate class transforms its type variable, as {@code class ListRef<X> extends TypeRef<List<X>>} does
     */
    protected TypeRef() {
        ParameterizedType parent = singleArgument(getClass().getGenericSuperclass());
        this.type = parent.getActualTypeArguments()[0];
        Class<?> raw = (Class<?>) parent.getRawType();
        while (raw != TypeRef.class) {
            ParameterizedType next = singleArgument(raw.getGenericSuperclass());
            if (raw.getTypeParameters().length != 1
                    || !raw.getTypeParameters()[0].equals(next.getActualTypeArguments()[0])) {
                throw new IllegalArgumentException(MESSAGE);
            }
            raw = (Class<?>) next.getRawType();
        }
    }

    private static ParameterizedType singleArgument(Type superclass) {
        if (superclass instanceof ParameterizedType parameterized
                && parameterized.getActualTypeArguments().length == 1) {
            return parameterized;
        }
        throw new IllegalArgumentException(MESSAGE);
    }

    /** The captured type; equal to the declared type, the same instance on every call. */
    public final Type type() {
        return type;
    }

    /** The captured type's {@code getTypeName()}. */
    @Override
    public String toString() {
        return type.getTypeName();
    }
}
