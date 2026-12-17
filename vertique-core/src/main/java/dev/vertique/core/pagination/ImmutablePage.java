// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import jakarta.annotation.Nullable;
import java.util.List;

/** The {@link Page} returned by {@link Page#of} and {@link Page#empty}. */
record ImmutablePage<T>(
        List<T> items,
        @Nullable String nextCursorToken,
        @Nullable String previousCursorToken) implements Page<T> {

    ImmutablePage {
        items = List.copyOf(items);
        PageRequest.validateCursor(nextCursorToken);
        PageRequest.validateCursor(previousCursorToken);
    }
}
