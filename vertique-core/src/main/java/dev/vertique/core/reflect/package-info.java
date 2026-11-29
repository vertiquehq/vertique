// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

/**
 * Reflection helpers over generic types and annotations, shared by the framework's runtime scanners.
 *
 * <h2>Key types</h2>
 * <ul>
 *   <li>{@link dev.vertique.core.reflect.TypeRef} — a literal for a generic type.
 *   <li>{@link dev.vertique.core.reflect.TypeResolver} — resolves type arguments and member types
 *       across a class and interface hierarchy.
 *   <li>{@link dev.vertique.core.reflect.AnnotationResolver} — resolves annotations across the
 *       superclass chain and interface hierarchy, including meta-annotations.
 * </ul>
 */
package dev.vertique.core.reflect;
