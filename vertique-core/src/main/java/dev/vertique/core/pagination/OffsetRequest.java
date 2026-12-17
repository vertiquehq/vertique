// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import dev.vertique.core.exception.ValidationException;

/**
 * A backend-neutral request for one page of an offset-paginated result.
 *
 * <p>Pages are numbered from zero. Sorting is not part of the request: a caller passes its ordering to the backend
 * separately. No maximum page size is imposed here: an endpoint or a backend applies its own bounds.
 *
 * @param page     the zero-based page number, not negative
 * @param pageSize the maximum number of items on the page, at least 1
 */
public record OffsetRequest(int page, int pageSize) {

    /**
     * Validates the request.
     *
     * @throws ValidationException if {@code page} is negative or {@code pageSize} is not positive
     */
    public OffsetRequest {
        if (page < 0) {
            throw new ValidationException("Page number must not be negative");
        }
        if (pageSize <= 0) {
            throw new ValidationException("Page size must be positive");
        }
    }
}
