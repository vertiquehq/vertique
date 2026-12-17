// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.scope.ScopeKey;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

/** Validation and copying shared by the job query filters. */
final class JobFilters {

    private static final Instant FIRST = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant END = Instant.parse("+10000-01-01T00:00:00Z");

    private JobFilters() {}

    /**
     * Validates and snapshots an optional scope selection.
     *
     * @param scopeKeys the selection, or {@code null} for no restriction
     * @return an immutable copy, or {@code null} when {@code scopeKeys} is {@code null}
     * @throws ValidationException if a key is {@code null} or not a valid scope key
     */
    static @Nullable Set<String> scopeKeys(@Nullable Set<String> scopeKeys) {
        if (scopeKeys == null) {
            return null;
        }
        var copy = new HashSet<>(scopeKeys);
        for (String key : copy) {
            try {
                ScopeKey.requireValid(key);
            } catch (IllegalArgumentException e) {
                throw new ValidationException("scopeKeys contains an invalid scope key", e);
            }
        }
        return Set.copyOf(copy);
    }

    /**
     * Rejects a time bound that is finer than the microseconds persistence stores.
     *
     * @param name  the filter field, for the message
     * @param value the bound, or {@code null}
     * @throws ValidationException if the bound is outside years 1–9999 UTC or has sub-microsecond precision
     */
    static void microseconds(String name, @Nullable Instant value) {
        if (value != null && (value.isBefore(FIRST) || !value.isBefore(END))) {
            throw new ValidationException(name + " must be within years 1 to 9999 UTC");
        }
        if (value != null && value.getNano() % 1_000 != 0) {
            throw new ValidationException(name + " must not be more precise than a microsecond");
        }
    }

    /**
     * Rejects a reversed or empty half-open interval. An interval with a missing bound is accepted.
     *
     * @param name   the interval, for the message
     * @param from   the inclusive lower bound, or {@code null}
     * @param before the exclusive upper bound, or {@code null}
     * @throws ValidationException if both bounds are present and {@code from} is not before {@code before}
     */
    static void interval(String name, @Nullable Instant from, @Nullable Instant before) {
        if (from != null && before != null && !from.isBefore(before)) {
            throw new ValidationException(name + "From must be before " + name + "Before");
        }
    }
}
