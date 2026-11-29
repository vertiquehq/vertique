// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.reflect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TypeRef")
class TypeRefTest {

    @SuppressWarnings("unused")
    private List<Map<String, Integer>> nested;

    @SuppressWarnings("unused")
    private List<? extends Number> wildcard;

    @SuppressWarnings("unused")
    private String[] array;

    @SuppressWarnings("unused")
    private List<String> list;

    abstract static class Sub<T> extends TypeRef<T> {}

    abstract static class ListRef<X> extends TypeRef<List<X>> {}

    @SuppressWarnings("rawtypes")
    static class Raw extends TypeRef {}

    private static Type declared(String field) throws NoSuchFieldException {
        return TypeRefTest.class.getDeclaredField(field).getGenericType();
    }

    @Test
    @DisplayName("captures a nested parameterized type equal to the declared type")
    void capturesNestedType() throws Exception {
        TypeRef<List<Map<String, Integer>>> ref = new TypeRef<>() {};

        assertEquals(declared("nested"), ref.type());
    }

    @Test
    @DisplayName("captures a wildcard type equal to the declared type")
    void capturesWildcardType() throws Exception {
        TypeRef<List<? extends Number>> ref = new TypeRef<>() {};

        assertEquals(declared("wildcard"), ref.type());
    }

    @Test
    @DisplayName("captures an array type equal to the declared type")
    void capturesArrayType() throws Exception {
        TypeRef<String[]> ref = new TypeRef<>() {};

        assertEquals(declared("array"), ref.type());
    }

    @Test
    @DisplayName("returns the same instance on every call")
    void returnsSameInstance() {
        TypeRef<List<String>> ref = new TypeRef<>() {};

        assertSame(ref.type(), ref.type());
    }

    @Test
    @DisplayName("toString is the captured type name")
    void toStringIsTypeName() {
        TypeRef<List<String>> ref = new TypeRef<>() {};

        assertEquals("java.util.List<java.lang.String>", ref.toString());
        assertEquals(ref.type().getTypeName(), ref.toString());
    }

    @Test
    @DisplayName("refuses a raw subclass")
    void refusesRawSubclass() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, Raw::new);

        assertEquals("TypeRef must be created as an anonymous parameterized subclass", failure.getMessage());
    }

    @Test
    @DisplayName("captures through a pass-through intermediate subclass")
    void capturesThroughPassThroughSubclass() throws Exception {
        Sub<List<String>> ref = new Sub<>() {};

        assertEquals(declared("list"), ref.type());
    }

    @Test
    @DisplayName("refuses a transforming intermediate subclass")
    void refusesTransformingSubclass() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new ListRef<String>() {});

        assertEquals("TypeRef must be created as an anonymous parameterized subclass", failure.getMessage());
    }
}
