// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import dev.vertique.core.exception.ValidationException;
import jakarta.annotation.Nullable;
import java.util.List;

/**
 * One page of a cursor-paginated result, independent of the backend that produced it.
 *
 * <p>A cursor token, when present, is a nonblank, opaque string supplied by the backend.
 * The caller decides how to protect tokens before sending them to an untrusted client.
 *
 * @param <T> the item type
 */
public interface Page<T> {

    /**
     * Returns the items on this page.
     *
     * @return the items, never null, possibly empty
     */
    List<T> items();

    /**
     * Returns the token of the following page.
     *
     * @return the raw cursor token, or {@code null} if there is no following page
     */
    @Nullable
    String nextCursorToken();

    /**
     * Returns the token of the preceding page.
     *
     * @return the raw cursor token, or {@code null} if there is no preceding page
     */
    @Nullable
    String previousCursorToken();

    /**
     * Returns whether a following page exists.
     *
     * @return {@code true} if {@link #nextCursorToken()} is not null
     */
    default boolean hasMore() {
        return nextCursorToken() != null;
    }

    /**
     * Returns whether a preceding page exists.
     *
     * @return {@code true} if {@link #previousCursorToken()} is not null
     */
    default boolean hasPrevious() {
        return previousCursorToken() != null;
    }

    /**
     * Returns the number of items on this page.
     *
     * @return the item count
     */
    default int size() {
        return items().size();
    }

    /**
     * Creates an immutable page. The items are copied.
     *
     * @param items               the items on the page, without null elements
     * @param nextCursorToken     the raw token of the following page, or {@code null}
     * @param previousCursorToken the raw token of the preceding page, or {@code null}
     * @param <T>                 the item type
     * @return the page
     * @throws ValidationException if a cursor is blank
     * @throws NullPointerException if {@code items} or one of its elements is null
     */
    static <T> Page<T> of(List<T> items, @Nullable String nextCursorToken, @Nullable String previousCursorToken) {
        return new ImmutablePage<>(items, nextCursorToken, previousCursorToken);
    }

    /**
     * Returns an empty page with no cursor tokens.
     *
     * @param <T> the item type
     * @return an empty page
     */
    static <T> Page<T> empty() {
        return new ImmutablePage<>(List.of(), null, null);
    }
}
