// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import java.util.List;

/** The {@link OffsetResult} returned by {@link OffsetResult#of} and {@link OffsetResult#empty}. */
record ImmutableOffsetResult<T>(List<T> items, long totalItems, int page, int pageSize) implements OffsetResult<T> {

    ImmutableOffsetResult {
        items = List.copyOf(items);
        if (totalItems < 0) {
            throw new IllegalArgumentException("totalItems must be >= 0, got: " + totalItems);
        }
        if (page < 0) {
            throw new IllegalArgumentException("page must be >= 0, got: " + page);
        }
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be >= 1, got: " + pageSize);
        }
    }
}
