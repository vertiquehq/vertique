// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.reflect;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * General-purpose utility for annotation resolution over class hierarchies and meta-annotation
 * graphs.
 *
 * <p>Standard reflection ({@link Method#getAnnotations()}) only returns annotations declared
 * directly on a method or class. This utility provides two complementary resolution strategies:
 *
 * <ol>
 *   <li><b>Hierarchy resolution</b> — {@link #resolveMethodAnnotations} and
 *       {@link #resolveClassAnnotations} walk the full superclass chain and all transitively
 *       reachable interfaces so that annotations placed on abstract base classes or interface
 *       default methods are visible to interceptors and request processing pipelines.</li>
 *   <li><b>Meta-annotation resolution</b> — {@link #findMetaAnnotation} discovers annotations
 *       that are themselves annotated with the target type (composed annotations), supporting
 *       annotation aliasing patterns such as {@code @NormalizedInput} composed from
 *       {@code @Canonicalize(...)}.</li>
 * </ol>
 *
 * <p>Example — hierarchy resolution:
 * <pre>{@code
 * List<Annotation> annotations = AnnotationResolver.resolveMethodAnnotations(method);
 * annotations.stream()
 *     .filter(a -> a instanceof Transactional)
 *     .findFirst()
 *     .ifPresent(a -> ctx.withAttribute("transactional", true));
 * }</pre>
 *
 * <p>Example — meta-annotation lookup:
 * <pre>{@code
 * // @NormalizedInput is meta-annotated with @Canonicalize(TrimCanonicalizer.class)
 * Canonicalize canon = AnnotationResolver.findMetaAnnotation(field, Canonicalize.class);
 * }</pre>
 *
 * <p>Hierarchy traversal deduplicates by annotation <em>equality</em>, not by annotation type: an
 * annotation that is equal (same type, same member values) at several levels appears once, at its
 * first occurrence in class-before-interface traversal order. Annotations of the same type whose
 * member values differ are all kept, in traversal order, so a caller that takes the first
 * annotation of a type gets the nearest declaration.
 */
public final class AnnotationResolver {

    private AnnotationResolver() {}

    /**
     * Resolves all annotations present on a method by walking both the superclass chain and the
     * interface hierarchy of the method's declaring class.
     *
     * <p>Equivalent to {@link #resolveMethodAnnotations(Method, Class)
     * resolveMethodAnnotations(method, method.getDeclaringClass())}. Callers that resolve a method
     * in the context of a more specific type (for example a JAX-RS resource class whose superclass
     * declares the method but whose own interfaces contribute annotations) should pass that type as
     * the view.
     *
     * @param method the method whose annotations should be resolved; must not be {@code null}
     * @return an immutable, ordered list of all resolved annotations; never {@code null}
     */
    public static List<Annotation> resolveMethodAnnotations(Method method) {
        return resolveMethodAnnotations(method, method.getDeclaringClass());
    }

    /**
     * Resolves all annotations present on a method by walking the superclass chain from the
     * method's declaring class and the interface hierarchy of {@code viewType}.
     *
     * <p>Traversal order:
     * <ol>
     *   <li>Annotations directly declared on {@code method}</li>
     *   <li>Annotations from the declarations the method overrides (see
     *       {@link #inheritedDeclarations}) in each superclass of the declaring class
     *       (bottom-up)</li>
     *   <li>Annotations from the declarations it overrides in each transitively reachable interface
     *       of {@code viewType} (discovery order from {@link TypeResolver#getAllInterfaces})</li>
     * </ol>
     *
     * <p>{@code viewType} is the type in whose context the method is being resolved. For a method
     * declared by a superclass, pass the concrete subtype (so interfaces the subtype implements are
     * visible). For an inherited interface {@code default} method, pass the declaring interface so
     * its own super-interface hierarchy is consulted first — not a resource class that may list
     * sibling interfaces in a different order.
     *
     * <p>Deduplication is by annotation equality ({@link LinkedHashSet} semantics), not by type:
     * an annotation that is equal at several levels of the hierarchy is retained at its first
     * occurrence and the later equal ones are dropped. Annotations of the same type with differing
     * member values are all kept, in traversal order.
     *
     * @param method   the method whose annotations should be resolved; must not be {@code null}
     * @param viewType the type whose interface hierarchy supplies inherited annotations; must not
     *                 be {@code null}
     * @return an immutable, ordered list of all resolved annotations; never {@code null}
     */
    public static List<Annotation> resolveMethodAnnotations(Method method, Class<?> viewType) {
        Set<Annotation> annotations = new LinkedHashSet<>(List.of(method.getAnnotations()));

        // Declarations the method overrides: superclasses of its declaring class bottom-up, then the
        // interfaces of the view type (which may be more specific than the declaring class).
        for (Method declaration : inheritedDeclarations(method, viewType)) {
            Collections.addAll(annotations, declaration.getAnnotations());
        }

        return List.copyOf(annotations);
    }

    /**
     * Resolves all annotations present on a class by walking both the superclass chain and the
     * interface hierarchy.
     *
     * <p>Traversal order:
     * <ol>
     *   <li>Annotations directly declared on {@code clazz}</li>
     *   <li>Annotations from each superclass (bottom-up, stopping before {@link Object})</li>
     *   <li>Annotations from each transitively reachable interface (discovery order from
     *       {@link TypeResolver#getAllInterfaces})</li>
     * </ol>
     *
     * <p>Duplicates are dropped in the same way as {@link #resolveMethodAnnotations}: equal
     * annotations collapse to their first occurrence, while same-type annotations with differing
     * member values are all kept.
     *
     * @param clazz the class whose annotations should be resolved; must not be {@code null}
     * @return an immutable, ordered list of all resolved annotations; never {@code null}
     */
    public static List<Annotation> resolveClassAnnotations(Class<?> clazz) {
        Set<Annotation> annotations = new LinkedHashSet<>(List.of(clazz.getAnnotations()));

        // Walk superclass chain
        Class<?> current = clazz.getSuperclass();
        while (current != null && current != Object.class) {
            Collections.addAll(annotations, current.getAnnotations());
            current = current.getSuperclass();
        }

        // Walk interface hierarchy
        for (Class<?> iface : TypeResolver.getAllInterfaces(clazz)) {
            Collections.addAll(annotations, iface.getAnnotations());
        }

        return List.copyOf(annotations);
    }

    /**
     * Resolves all annotations present on a single method parameter by walking the declarations
     * the method overrides (see {@link #inheritedDeclarations}) on the method's superclass chain
     * and the BFS-ordered interface hierarchy of the method's declaring class. This is the
     * parameter-level analog of {@link #resolveMethodAnnotations(Method)}.
     *
     * <p>Equivalent to {@link #resolveParameterAnnotations(Method, int, Class)
     * resolveParameterAnnotations(method, parameterIndex, method.getDeclaringClass())}.
     *
     * @param method         the method whose parameter annotations should be resolved
     * @param parameterIndex the zero-based parameter index
     * @return an immutable array of merged annotations; never {@code null}
     * @throws IndexOutOfBoundsException if {@code parameterIndex} is negative or
     *     {@code >= method.getParameterCount()}
     */
    public static Annotation[] resolveParameterAnnotations(Method method, int parameterIndex) {
        return resolveParameterAnnotations(method, parameterIndex, method.getDeclaringClass());
    }

    /**
     * Resolves all annotations present on a single method parameter by walking the declarations
     * the method overrides (see {@link #inheritedDeclarations}) on the method's superclass chain
     * and the BFS-ordered interface hierarchy of {@code viewType}. This is the parameter-level
     * analog of {@link #resolveMethodAnnotations(Method, Class)}.
     *
     * <p>Use case: a JAX-RS resource impl class declares
     * {@code public Response get(String id)} and the matching interface method declares
     * {@code Response get(@PathParam("id") @DefaultValue("0") String id)}. Direct
     * {@code parameter.getAnnotations()} on the impl returns nothing for {@code id}; this helper
     * returns the merged {@code @PathParam} + {@code @DefaultValue} array sourced from the
     * interface declaration. When the impl method is declared by a superclass that does not
     * itself implement the interface, pass the resource class as {@code viewType}.
     *
     * <p>Traversal order:
     * <ol>
     *   <li>Annotations directly declared on the parameter at {@code parameterIndex} of {@code method}</li>
     *   <li>Annotations from the same parameter index of the matching method signature in each
     *       superclass of the declaring class (bottom-up)</li>
     *   <li>Annotations from the same parameter index of the matching method signature in each
     *       transitively reachable interface of {@code viewType} (BFS discovery order from
     *       {@link TypeResolver#getAllInterfaces})</li>
     * </ol>
     *
     * <p>Dedup policy matches {@link #resolveMethodAnnotations} and uses {@link LinkedHashSet}
     * equality, so member-less annotations (or instances with identical member values) collapse to
     * one entry. Same-type instances with differing member values (e.g. an override that supplies a
     * different {@code @DefaultValue("...")}) are all kept; consumers that only care about the first
     * matching annotation per type get override-wins semantics for free because the result preserves
     * direct → super → interface insertion order.
     *
     * @param method         the method whose parameter annotations should be resolved
     * @param parameterIndex the zero-based parameter index
     * @param viewType       the type whose interface hierarchy supplies inherited annotations; must
     *                       not be {@code null}
     * @return an immutable array of merged annotations; never {@code null}
     * @throws IndexOutOfBoundsException if {@code parameterIndex} is negative or
     *     {@code >= method.getParameterCount()}
     */
    public static Annotation[] resolveParameterAnnotations(Method method, int parameterIndex, Class<?> viewType) {
        if (parameterIndex < 0 || parameterIndex >= method.getParameterCount()) {
            throw new IndexOutOfBoundsException("parameterIndex %d out of bounds for method %s (parameterCount=%d)"
                    .formatted(parameterIndex, method, method.getParameterCount()));
        }
        Set<Annotation> annotations = new LinkedHashSet<>(List.of(method.getParameterAnnotations()[parameterIndex]));

        // The same declarations, in the same order, as resolveMethodAnnotations
        for (Method declaration : inheritedDeclarations(method, viewType)) {
            Collections.addAll(annotations, declaration.getParameterAnnotations()[parameterIndex]);
        }

        return annotations.toArray(new Annotation[0]);
    }

    // --- Inherited declarations ---

    /**
     * Returns the declarations {@code method} overrides or implements, in resolution order: the
     * superclasses of its declaring class, bottom-up, then the interfaces of {@code viewType}. The
     * method itself is not part of the result.
     *
     * <p>INTERNAL framework seam: shared by this class's hierarchy walks and by sibling framework
     * modules that must see the same declarations; not an application contract and outside the
     * module's compatibility promise.
     *
     * <p>A declaration is returned when {@code method} overrides it by the Java rules (JLS 8.4.2
     * and 8.4.8.1): its signature is a subsignature of the declaration's once the type variables of
     * the declaring class and of {@code viewType} are bound through their superclasses, interfaces
     * and owner types; the declaration is not static, private or compiler-generated; and it is
     * public, protected, or package-private and inherited into the overriding method's class (a
     * package-private declaration reaches another package only through a class of its own package
     * that overrides it). That is how
     * {@code class Users implements Crud<String> { void delete(String id) }} is recognized as
     * overriding {@code Crud<ID>.delete(ID)}, and why {@code purge(List<Integer>)} is not an
     * override of {@code purge(T)} in a {@code Base<List<String>>} although both erase to
     * {@code List}. A static or private {@code method} overrides nothing and gets an empty result.
     * A method with type parameters of its own overrides only a declaration with the same type
     * parameters; a non-generic method may override a generic declaration by erasure.
     *
     * <p>The method's declaring class must be {@code viewType} or one of its supertypes: results are
     * cached per view type.
     *
     * @param method   the method whose overridden declarations are wanted; must not be {@code null}
     * @param viewType the type whose interface hierarchy contributes declarations (the resource
     *                 class, or the declaring interface for an interface default method); must not
     *                 be {@code null}
     * @return the corresponding declarations, de-duplicated, never {@code null}
     */
    public static List<Method> inheritedDeclarations(Method method, Class<?> viewType) {
        return DECLARATIONS.get(viewType).computeIfAbsent(method, m -> computeDeclarations(m, viewType));
    }

    /**
     * Declarations by view type and method. A {@link ClassValue} keeps the cache with the view
     * class, so it never outlives the class loader that owns the type; the lookup is repeated per
     * route, per parameter and per policy axis, and the walk behind it reflects over every
     * supertype.
     */
    private static final ClassValue<ConcurrentMap<Method, List<Method>>> DECLARATIONS = new ClassValue<>() {
        @Override
        protected ConcurrentMap<Method, List<Method>> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private static List<Method> computeDeclarations(Method method, Class<?> viewType) {
        int modifiers = method.getModifiers();
        if (Modifier.isStatic(modifiers) || Modifier.isPrivate(modifiers)) {
            // A static or private method overrides nothing (JLS 8.4.8).
            return List.of();
        }
        Class<?> declaring = method.getDeclaringClass();
        Map<TypeVariable<?>, Type> bindings = bindingsFor(declaring, viewType);

        Set<Method> found = new LinkedHashSet<>();
        Class<?> current = declaring.getSuperclass();
        while (current != null && current != Object.class) {
            collectDeclarations(current, method, bindings, found);
            current = current.getSuperclass();
        }
        for (Class<?> iface : TypeResolver.getAllInterfaces(viewType)) {
            collectDeclarations(iface, method, bindings, found);
        }
        found.remove(method);
        return List.copyOf(found);
    }

    private static Map<TypeVariable<?>, Type> bindingsFor(Class<?> declaring, Class<?> viewType) {
        Map<TypeVariable<?>, Type> bindings = new LinkedHashMap<>(GenericBindings.of(declaring));
        GenericBindings.of(viewType).forEach(bindings::putIfAbsent);
        return bindings;
    }

    private static void collectDeclarations(
            Class<?> type, Method method, Map<TypeVariable<?>, Type> bindings, Set<Method> found) {
        // A class contributes every member the method can override (JLS 8.4.8.1: public and
        // protected, and package-private ones of its own package); an interface contributes its
        // public members, which getMethods() lists without resolving other signatures.
        Method[] candidates = type.isInterface() ? type.getMethods() : type.getDeclaredMethods();
        List<Method> exact = new ArrayList<>();
        List<Method> bound = new ArrayList<>();
        for (Method candidate : candidates) {
            if (candidate.getDeclaringClass() != type || !overridable(method, candidate, bindings, found)) {
                continue;
            }
            if (GenericBindings.corresponds(method, candidate, bindings)) {
                // A declaration with the very same erased signature precedes the ones that match
                // only through a bound type variable, whatever order the JVM lists them in.
                (Arrays.equals(candidate.getParameterTypes(), method.getParameterTypes()) ? exact : bound)
                        .add(candidate);
            }
        }
        found.addAll(exact);
        found.addAll(bound);
    }

    /**
     * Whether {@code candidate} can be overridden by {@code method} as far as modifiers and
     * visibility go (JLS 8.4.8.1): not static, not private, not a compiler-generated bridge or
     * synthetic member, and public, protected, or package-private and inherited into the overriding
     * method's class.
     *
     * <p>A package-private declaration is inherited only along a chain of classes of its own
     * package, so a class of another package overrides it only through a class of its package that
     * declares (and so itself overrides) the member; {@code found} holds the declarations the
     * walk already accepted, bottom-up, which is where such an intermediate declaration shows up.
     * A direct subclass of another package does not override it, as in javac.
     */
    private static boolean overridable(
            Method method, Method candidate, Map<TypeVariable<?>, Type> bindings, Set<Method> found) {
        int modifiers = candidate.getModifiers();
        if (Modifier.isStatic(modifiers)
                || Modifier.isPrivate(modifiers)
                || candidate.isBridge()
                || candidate.isSynthetic()) {
            return false;
        }
        Class<?> declaring = candidate.getDeclaringClass();
        if (Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers) || declaring.isInterface()) {
            return true;
        }
        if (inheritedAlongPackage(method.getDeclaringClass(), declaring)) {
            return true;
        }
        for (Method intermediate : found) {
            Class<?> owner = intermediate.getDeclaringClass();
            if (!owner.isInterface()
                    && inheritedAlongPackage(owner, declaring)
                    && GenericBindings.corresponds(intermediate, candidate, bindings)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a package-private member of {@code declaring} is inherited into {@code from}: every
     * class from {@code from} up to {@code declaring} lies in the member's runtime package (the
     * package name and the defining class loader). This is javac's {@code isInheritedIn}.
     */
    private static boolean inheritedAlongPackage(Class<?> from, Class<?> declaring) {
        for (Class<?> current = from; current != null && current != declaring; current = current.getSuperclass()) {
            if (!samePackage(current, declaring)) {
                return false;
            }
        }
        return true;
    }

    private static boolean samePackage(Class<?> left, Class<?> right) {
        return left.getClassLoader() == right.getClassLoader()
                && left.getPackageName().equals(right.getPackageName());
    }

    /**
     * Returns whether the signature of {@code method} is a subsignature of {@code candidate}'s
     * once the type variables of {@code method}'s declaring class and of {@code viewType} are
     * resolved (JLS 8.4.2). Modifiers and visibility are not considered.
     *
     * <p>INTERNAL framework seam for sibling framework modules that apply their own visibility
     * rules on top of the Java signature rule; not an application contract.
     *
     * @param method    the possibly overriding method; must not be {@code null}
     * @param candidate the possibly overridden declaration; must not be {@code null}
     * @param viewType  the type whose hierarchy binds the type variables (normally the resource or
     *                  consumer class); must not be {@code null}
     * @return {@code true} when {@code method}'s signature is a subsignature of {@code candidate}'s
     */
    public static boolean overridesBySignature(Method method, Method candidate, Class<?> viewType) {
        return GenericBindings.corresponds(method, candidate, bindingsFor(method.getDeclaringClass(), viewType));
    }

    // --- Meta-annotation resolution ---

    /**
     * Finds an annotation of the given type on the element, including annotations that are
     * themselves meta-annotated with the target type (composed annotations). Uses recursive
     * traversal with a visited set to handle cyclic meta-annotation graphs.
     *
     * <p>Example: if {@code @NormalizedInput} is meta-annotated with {@code @Canonicalize(...)},
     * then {@code findMetaAnnotation(field, Canonicalize.class)} will find the {@code @Canonicalize}
     * on the {@code @NormalizedInput} annotation.
     *
     * @param element        the annotated element to inspect
     * @param annotationType the annotation type to search for
     * @param <A>            the annotation type
     * @return the first matching annotation, or {@code null} if not found
     */
    public static <A extends Annotation> A findMetaAnnotation(AnnotatedElement element, Class<A> annotationType) {
        // Direct check first
        A direct = element.getAnnotation(annotationType);
        if (direct != null) return direct;
        // Walk meta-annotations recursively
        return findMetaAnnotationRecursive(element.getAnnotations(), annotationType, new HashSet<>());
    }

    /**
     * Searches a pre-resolved annotation list for the given type, including meta-annotations.
     *
     * @param annotations    the annotation list to search
     * @param annotationType the annotation type to find
     * @param <A>            the annotation type
     * @return the first matching annotation, or {@code null} if not found
     */
    public static <A extends Annotation> A findMetaAnnotation(List<Annotation> annotations, Class<A> annotationType) {
        // Direct check first
        for (Annotation ann : annotations) {
            if (annotationType.isInstance(ann)) {
                @SuppressWarnings("unchecked")
                A typed = (A) ann;
                return typed;
            }
        }
        // Walk meta-annotations recursively
        return findMetaAnnotationRecursive(annotations.toArray(new Annotation[0]), annotationType, new HashSet<>());
    }

    /**
     * Recursively walks the meta-annotation graph looking for the target annotation type.
     *
     * <p>JDK built-in annotations ({@code java.lang.annotation.*}) are skipped to avoid
     * infinite recursion. A {@code visited} set prevents re-visiting annotation types already
     * seen in the current traversal path.
     *
     * @param annotations    the annotation array to walk
     * @param annotationType the target annotation type
     * @param visited        set of annotation types already visited in this traversal
     * @param <A>            the annotation type
     * @return the first matching annotation, or {@code null} if not found
     */
    @SuppressWarnings("unchecked")
    private static <A extends Annotation> A findMetaAnnotationRecursive(
            Annotation[] annotations, Class<A> annotationType, Set<Class<? extends Annotation>> visited) {
        for (Annotation ann : annotations) {
            Class<? extends Annotation> annType = ann.annotationType();
            // Skip JDK annotations to avoid infinite recursion through Retention, Target, etc.
            if (annType.getName().startsWith("java.lang.annotation.")) continue;
            if (!visited.add(annType)) continue;

            // Check if this annotation itself is the target type
            if (annotationType.isInstance(ann)) return (A) ann;

            // Check annotations declared on this annotation's type
            A found = annType.getAnnotation(annotationType);
            if (found != null) return found;

            // Recurse deeper into annotations on this annotation's type
            A recursive = findMetaAnnotationRecursive(annType.getAnnotations(), annotationType, visited);
            if (recursive != null) return recursive;
        }
        return null;
    }
}
