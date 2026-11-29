// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.json.JsonProfileCodec;
import java.lang.reflect.Type;

/**
 * Shared profile materialization helpers for the request-body binding/decoding layers.
 *
 * <p>Centralizes the one rule every profile-aware materialization site obeys: bind the request body
 * via the resolved profile
 * ({@link JsonProfileCodec}) so its strict materialization
 * features apply, and translate any rejection to a single, frozen, value-free HTTP {@code 400}
 * surfaced through the standard error pipeline (a {@link ValidationException} carrying the static
 * message {@code "Request body rejected by JSON profile"}). Routing every site through here keeps
 * that message contract identical across the decoder, the reflective two-phase path, and the
 * binder, and guarantees no request-body scalar value leaks into the HTTP response.
 *
 * <p>The original rejection throwable (which may embed request-body scalar values) is retained as
 * the {@code cause} of the {@link ValidationException} for server-side diagnosis. It is never
 * serialized to the client: the REST error mapper surfaces only the static, value-free
 * {@code getMessage()}, so the sanitized client message and the full diagnostic cause coexist.
 *
 * <p>This is a stateless helper; it is not instantiated. It is {@code public} only so the
 * {@code request} sub-package binder ({@code DefaultBoundRequest}) can share the {@link #rejection}
 * factory; the {@code convertValue} seam stays package-private to the decoder/extractor sites.
 */
public final class ProfileBodyMaterialization {

    private ProfileBodyMaterialization() {}

    /**
     * Materializes {@code value} to {@code targetType} via {@code profile}, translating a
     * profile rejection to a 400 {@link ValidationException}.
     *
     * @param profile    the resolved profile; never {@code null}
     * @param value      the JSON value to materialize (an intermediate map or list)
     * @param targetType the declared type to materialize, a class or a generic type
     * @return the materialized value
     * @throws ValidationException when {@code profile} rejects the body (HTTP 400)
     */
    static Object convertValue(JsonProfileCodec profile, Object value, Type targetType) {
        try {
            return profile.convert(value, targetType);
        } catch (RuntimeException rejected) {
            throw rejection(rejected);
        }
    }

    /**
     * Builds the frozen 400 {@link ValidationException} for a profile rejection, so every
     * materialization and first-parse site surfaces an identical, static, value-free client message.
     *
     * <p>The underlying {@code rejected} throwable — which may embed request-body scalar values via
     * Jackson's {@code MismatchedInputException} — is retained as the exception {@code cause} for
     * server-side diagnosis; it is NOT interpolated into the client-facing message and is never
     * serialized to the client (the REST mapper surfaces only {@code getMessage()}).
     *
     * @param rejected the underlying profile rejection; retained as the exception cause
     * @return the {@link ValidationException} to throw, carrying a static value-free message and the
     *     original rejection as its cause
     */
    public static ValidationException rejection(Throwable rejected) {
        return new ValidationException("Request body rejected by JSON profile", rejected);
    }
}
