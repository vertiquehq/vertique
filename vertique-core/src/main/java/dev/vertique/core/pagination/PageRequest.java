// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import dev.vertique.core.exception.ValidationException;
import jakarta.annotation.Nullable;

/**
 * A backend-neutral request for one page of a cursor-paginated result.
 *
 * <p>The cursor is the raw, opaque token the backend returned in a {@link Page}; only that backend interprets it. A
 * {@code null} cursor asks for the first page. No maximum limit is imposed here: an endpoint or a backend applies its
 * own bounds.
 *
 * @param limit  the maximum number of items on the page, at least 1
 * @param cursor the backend's cursor token, or {@code null} for the first page
 */
public record PageRequest(int limit, @Nullable String cursor) {

    /**
     * Validates the request. Failure messages never contain the cursor.
     *
     * @throws ValidationException if {@code limit} is not positive or {@code cursor} is blank
     */
    public PageRequest {
        if (limit <= 0) {
            throw new ValidationException("Page limit must be positive");
        }
        validateCursor(cursor);
    }

    static void validateCursor(@Nullable String cursor) {
        if (cursor != null && cursor.isBlank()) {
            throw new ValidationException("Page cursor must not be blank");
        }
    }

    /**
     * Creates a request for the first page.
     *
     * @param limit the maximum number of items on the page, at least 1
     * @return a first-page request
     * @throws ValidationException if {@code limit} is not positive
     */
    public static PageRequest first(int limit) {
        return new PageRequest(limit, null);
    }

    /**
     * Creates a request for the page a cursor token addresses.
     *
     * @param cursor the backend's cursor token
     * @param limit  the maximum number of items on the page, at least 1
     * @return a request carrying the cursor
     * @throws ValidationException if {@code cursor} is null or blank, or {@code limit} is not positive
     */
    public static PageRequest after(String cursor, int limit) {
        if (cursor == null) {
            throw new ValidationException("Page cursor must not be null");
        }
        return new PageRequest(limit, cursor);
    }
}
