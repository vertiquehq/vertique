// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.type.TypeFactory;
import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.json.Jackson2JsonProfileCodec;
import dev.vertique.rest.core.request.RequestBodyDecoder;
import dev.vertique.rest.core.request.RequestValue;
import dev.vertique.rest.jaxrs.request.BoundRequest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Fallback {@link RequestBodyDecoder} that decodes JSON request bodies.
 *
 * <p>Accepts requests when the {@code Content-Type} is either unset ({@code null}) or
 * JSON-compatible (contains {@code "json"}, e.g. {@code application/json},
 * {@code application/problem+json}).
 *
 * <p>Dispatches decoding by target type:
 * <ul>
 *   <li>{@link JsonObject} — returns the raw JSON object from the body value</li>
 *   <li>{@link JsonArray} — returns the raw JSON array from the body value</li>
 *   <li>{@link String} — returns the raw JSON string representation</li>
 *   <li>{@code List<T>} — maps each JSON array element to {@code T} via the resolved profile</li>
 *   <li>Any other type — maps the JSON object to the target type via the resolved profile</li>
 * </ul>
 *
 * <p><b>Profile-aware materialization:</b> POJO and collection binding use the
 * JSON profile resolved for the method (stashed on the {@link RoutingContext}
 * under {@link BoundRequest#KEY_RESOLVED_BODY_PROFILE}) when present, applying the profile's strict
 * materialization features; when absent — the route's profile resolved to the process codec's own
 * profile — binding runs the process profile ({@link VertiqueJson#codec()}). A profiled
 * materialization rejection surfaces as an HTTP {@code 400} via a {@code ValidationException}.
 *
 * <p>Priority: {@code 1100} (fallback, runs last among framework defaults).
 */
class JsonRequestBodyDecoder implements RequestBodyDecoder {

    /**
     * Whether each declared collection body type is a convertible collection, keyed by the declared
     * {@link Type} itself.
     *
     * <p>{@link TypeFactory#constructType(Type)} walks the declared type's generic hierarchy to bind
     * {@code Collection<E>}, and Jackson's own type cache does not amortize a
     * {@link ParameterizedType} input, so the classification walk would otherwise run per request. The
     * {@link TypeFactory} it resolves against is always Jackson's default one — the classification
     * only decides whether the declared type is a convertible collection, so the cached verdict is
     * valid whatever profile binds the elements.
     *
     * <p>Retention is bounded by the set of distinct declared body parameter types, which is fixed
     * at route registration; the reflective {@link ParameterizedType} implementations define
     * {@code equals}/{@code hashCode}, so routes declaring the same type share one entry. This
     * decoder is a singleton, so the map dies with its Dagger component.
     */
    private final ConcurrentMap<Type, Boolean> declaredCollectionTypes = new ConcurrentHashMap<>();

    @Override
    public int priority() {
        return 1100;
    }

    /**
     * Returns {@code true} when the content type is unset or JSON-compatible.
     *
     * @param targetType  the desired Java type (ignored)
     * @param contentType the {@code Content-Type} header value, or {@code null} if absent
     * @return {@code true} if {@code contentType} is {@code null} or contains {@code "json"}
     */
    @Override
    public boolean canDecode(Class<?> targetType, String contentType) {
        return contentType == null || contentType.toLowerCase(Locale.ROOT).contains("json");
    }

    /**
     * Decodes the request body to the target type using JSON deserialization.
     *
     * <p>Handles both JSON objects and JSON arrays. For collection target types the full declared
     * generic type drives element binding (see {@link #decodeArray}).
     *
     * @param ctx         the current routing context (source of the resolved profile; the
     *                    binding of an object or array body is recorded on it)
     * @param body        the request body value
     * @param targetType  the raw Java class for the result
     * @param genericType the full generic type (e.g. {@code List<MyPojo>}), or {@code null}
     * @return the decoded body value, or {@code null} if the body is absent
     */
    @Override
    public Object decode(RoutingContext ctx, RequestValue body, Class<?> targetType, Type genericType) {
        if (targetType == JsonObject.class) {
            return body.getJsonObject();
        }
        if (targetType == JsonArray.class) {
            return body.getJsonArray();
        }
        if (targetType == String.class) {
            return body.getString();
        }

        // A JSON profile whose mapper differs from the process codec's, resolved
        // for this method, is stashed on the routing context under
        // KEY_RESOLVED_BODY_PROFILE. When present, that profile owns MATERIALIZATION (POJO +
        // collection binding); when absent, the calls below run the process profile, which is the
        // profile that route resolved to.
        JsonProfileCodec profile = RequestBodyProfileResolver.effectiveProfile(ctx);

        // JSON array → List<T>, Set<T>, or T[]
        if (Collection.class.isAssignableFrom(targetType) || targetType.isArray()) {
            JsonArray jsonArray = body.getJsonArray();
            if (jsonArray != null) {
                return decodeArray(ctx, jsonArray, targetType, genericType, profile);
            }
        }

        // JSON object → POJO
        JsonObject jsonBody = body.getJsonObject();
        if (jsonBody == null) {
            return null;
        }
        // A body the binder rejects becomes the frozen value-free 400.
        Object bound = ProfileBodyMaterialization.convertValue(profile, jsonBody.getMap(), targetType);
        BodyBindingMark.record(ctx, BodyBindingMark.Kind.JSON, Jackson2JsonProfileCodec.objectMapper(profile));
        return bound;
    }

    /**
     * Decodes a JSON array to a typed collection or array through the profile's
     * {@code convert} for proper type coercion.
     *
     * <p>Handles {@code List<T>}, {@code Set<T>}, and {@code T[]} targets.
     * The declared type goes to the profile, so that
     * scalar elements (e.g. Integer → Long) are coerced to the declared element type.
     *
     * <p>For a collection target carrying declared type info the whole declared type is classified
     * through {@link TypeFactory#constructType(Type)}, so the element comes from the type's
     * {@code Collection<E>} supertype binding rather than from a type-argument position: a declared
     * argument is not the element type ({@code class Weird<A, B> extends ArrayList<B>} declared
     * {@code Weird<Other, Dto>} binds {@code Dto}). That classification is memoized in
     * {@link #declaredCollectionTypes}, so the generic-hierarchy walk for it runs once per declared
     * type rather than once per request.
     *
     * <p>The gate for entering that resolution is {@code genericType != null} — <em>not</em> whether
     * {@code genericType} is itself a {@link ParameterizedType}. A concrete, non-generic collection
     * subtype ({@code final class Dtos extends ArrayList<Dto> {}} used as the plain field/parameter
     * type {@code Dtos}) reflects as a plain {@link Class}, not a {@code ParameterizedType} — yet
     * {@link TypeFactory#constructType(Type)} still walks its generic superclass chain and resolves
     * {@code Dto} correctly, exactly as it does for a directly-parameterized declaration. Gating on
     * {@code instanceof ParameterizedType} would reject that use site's own type before ever asking
     * Jackson, the same mistake the reflective {@code TypeClassifier} and the APT
     * {@code AnnotationCollector} both had to correct — a use site with no local type argument can
     * still have its element fixed by its own declaration.
     *
     * <p>A resolved {@link JavaType} content type of plain {@code java.lang.Object} is <em>not</em> by
     * itself a signal that there is "no binding to report" — {@code List<Object>}, {@code List<?>},
     * and {@code Bag<Object>} (a concrete subtype parameterized with {@code Object}) all legitimately
     * resolve their content type to {@code Object} and must still route through {@link #convertList}
     * exactly as any other explicitly declared collection does. What distinguishes those from a
     * genuinely raw target is {@link JavaType#getBindings()}: a directly-parameterized or
     * generic-supertype-fixed declaration always leaves a non-empty binding behind (verified against
     * {@code List<Object>}, {@code List<?>}, and {@code Bag<Object>}), while a raw {@code List} with no
     * generic signature at all — whose content type also resolves to {@code Object} the same way a raw
     * {@code Collection} does — leaves {@code getBindings()} empty.
     *
     * <p>A non-static (owner-bound) inner collection body type — for example {@code Outer<Dto>.Inner}
     * where {@code Inner extends ArrayList<T>} — cannot be constructed without an enclosing instance.
     * That shape is rejected with {@link ValidationException} (HTTP 400) before Jackson materialization;
     * prefer a top-level {@code List}/{@code Set} or a static collection subtype. The gate therefore
     * falls through to the untyped branch only when content type is {@code Object} <em>and</em>
     * bindings are empty together on a constructible target.
     *
     * <p>The classification is the same regardless of profile; the element binding then routes
     * through {@code profile}, which is the route's profile or the process profile. A profile
     * rejection is translated to a {@link dev.vertique.core.exception.ValidationException}
     * (HTTP 400).
     *
     * @param ctx           the current routing context; the binding is recorded on it once an element
     *     type has been materialized by a profile
     * @param jsonArray     the JSON array to decode
     * @param targetType    the raw target class (e.g. {@code List.class}, {@code Set.class}, or array)
     * @param genericType   the full generic type for element type resolution
     * @param profile       the profile for element binding: the route's resolved profile, or the
     *     process profile
     * @return the decoded collection or array
     */
    private Object decodeArray(
            RoutingContext ctx, JsonArray jsonArray, Class<?> targetType, Type genericType, JsonProfileCodec profile) {
        // T[] — array target
        if (targetType.isArray()) {
            return convertList(ctx, jsonArray.getList(), targetType, profile);
        }

        // List<T>, Set<T>, or other Collection<T> with declared type info. The full declared type
        // goes to Jackson, which binds the element from the Collection<E> supertype binding — a
        // declared type argument is not the element type (class Weird<A, B> extends ArrayList<B>
        // declared Weird<Other, Dto> has element Dto, and no argument position is reliably the
        // element). The gate is genericType != null, not "is a ParameterizedType": a non-generic
        // fixed subtype (Dtos extends ArrayList<Dto>, used as the plain type Dtos) reflects as a
        // Class, not a ParameterizedType, yet Jackson still resolves its element from the class's
        // own generic superclass.
        //
        // A content type of plain Object is NOT by itself "no binding to report" — List<Object>,
        // List<?>, and Bag<Object> all legitimately resolve to Object and must still convert. The
        // discriminator is content type == Object AND getBindings().isEmpty() together. Owner-bound
        // non-static inner collection types are rejected before this gate (see
        // {@link #rejectOwnerBoundInnerCollection}).
        if (genericType != null) {
            rejectOwnerBoundInnerCollection(genericType);
            boolean convertible = declaredCollectionTypes.computeIfAbsent(
                    genericType,
                    declared -> isConvertibleCollectionType(
                            TypeFactory.defaultInstance().constructType(declared)));
            if (convertible) {
                return convertList(ctx, jsonArray.getList(), genericType, profile);
            }
        }

        // Raw collection or unknown generic — return appropriate collection type
        @SuppressWarnings("unchecked")
        java.util.List<Object> rawList = jsonArray.getList();
        if (Set.class.isAssignableFrom(targetType)) {
            return new LinkedHashSet<>(rawList);
        }
        return rawList;
    }

    /**
     * Fails closed when {@code genericType} erases to a non-static member class. Such a collection
     * cannot be constructed without an enclosing instance, and materializing a plain
     * {@link LinkedHashSet} / {@code ArrayList} would not be assignable to the declared parameter.
     *
     * @param genericType the declared collection body type
     * @throws ValidationException when the erased raw type is a non-static member class
     */
    private static void rejectOwnerBoundInnerCollection(Type genericType) {
        Class<?> raw = null;
        if (genericType instanceof Class<?> cls) {
            raw = cls;
        } else if (genericType instanceof ParameterizedType parameterized
                && parameterized.getRawType() instanceof Class<?> parameterizedRaw) {
            raw = parameterizedRaw;
        }
        if (raw != null && raw.isMemberClass() && !java.lang.reflect.Modifier.isStatic(raw.getModifiers())) {
            throw new ValidationException("Cannot decode request body to owner-bound inner collection type "
                    + raw.getName()
                    + ": no enclosing instance is available at decode time");
        }
    }

    /**
     * Returns whether {@code declaredType} carries enough element information to route through
     * {@link #convertList} rather than the untyped fallback.
     *
     * @param declaredType the resolved collection {@link JavaType}
     * @return {@code true} when the type is collection-like with a non-{@code Object} content type,
     *     or with a content type of {@code Object} that still carries non-empty bindings
     *     ({@code List<Object>}, {@code List<?>}, {@code Bag<Object>})
     */
    private static boolean isConvertibleCollectionType(JavaType declaredType) {
        return declaredType.isCollectionLikeType()
                && declaredType.getContentType() != null
                && (declaredType.getContentType().getRawClass() != Object.class
                        || !declaredType.getBindings().isEmpty());
    }

    /**
     * Binds a JSON list to the declared {@link Type} via {@code profile}, translating a rejection to a
     * 400 {@link dev.vertique.core.exception.ValidationException}.
     *
     * @param ctx           the current routing context; the binding is recorded on it after the
     *     materialization succeeds
     * @param list          the raw element list from the JSON array
     * @param type          the declared target collection/array {@link Type}
     * @param profile       the profile that materializes the elements
     * @return the materialized collection or array
     * @throws ValidationException when {@code profile} rejects the body (HTTP 400)
     */
    private static Object convertList(RoutingContext ctx, java.util.List<?> list, Type type, JsonProfileCodec profile) {
        // A body the binder rejects becomes the frozen value-free 400.
        Object bound = ProfileBodyMaterialization.convertValue(profile, list, type);
        BodyBindingMark.record(ctx, BodyBindingMark.Kind.JSON, Jackson2JsonProfileCodec.objectMapper(profile));
        return bound;
    }
}
