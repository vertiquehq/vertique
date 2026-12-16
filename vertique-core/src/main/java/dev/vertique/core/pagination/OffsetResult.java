// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import java.util.List;

/**
 * One page of an offset-paginated result, independent of the backend that produced it.
 *
 * <p>Carries the items of the page with the total item count, the zero-based page number and the page size. The
 * navigation values are derived from those.
 *
 * @param <T> the item type
 */
public interface OffsetResult<T> {

    /**
     * Returns the items on this page.
     *
     * @return the items, never null, possibly empty
     */
    List<T> items();

    /**
     * Returns the total number of items across all pages.
     *
     * @return the total item count, not negative
     */
    long totalItems();

    /**
     * Returns the number of this page.
     *
     * @return the zero-based page number
     */
    int page();

    /**
     * Returns the maximum number of items per page.
     *
     * @return the page size, at least 1
     */
    int pageSize();

    /**
     * Returns the total number of pages: {@code totalItems / pageSize} rounded up, 0 when there are no items, and
     * {@link Integer#MAX_VALUE} when the count does not fit in an {@code int}.
     *
     * @return the total number of pages
     */
    default int totalPages() {
        long total = totalItems();
        if (total == 0) {
            return 0;
        }
        // Overflow-safe ceiling division: (total + pageSize - 1) can wrap a long
        long pages = total / pageSize() + (total % pageSize() == 0 ? 0 : 1);
        return (int) Math.min(pages, Integer.MAX_VALUE);
    }

    /**
     * Returns whether this is the first page.
     *
     * @return {@code true} if {@link #page()} is 0
     */
    default boolean first() {
        return page() == 0;
    }

    /**
     * Returns whether this is the last page.
     *
     * @return {@code true} if {@link #page()} is at least {@code totalPages() - 1}, or if there are no pages
     */
    default boolean last() {
        int pages = totalPages();
        return pages == 0 || page() >= pages - 1;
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
     * Returns whether this page contains no items.
     *
     * @return {@code true} if {@link #items()} is empty
     */
    default boolean isEmpty() {
        return items().isEmpty();
    }

    /**
     * Creates an immutable page. The items are copied.
     *
     * @param items      the items on the page, without null elements
     * @param totalItems the total number of items across all pages, not negative
     * @param page       the zero-based page number, not negative
     * @param pageSize   the maximum number of items per page, at least 1
     * @param <T>        the item type
     * @return the page
     * @throws NullPointerException     if {@code items} or one of its elements is null
     * @throws IllegalArgumentException if {@code totalItems} or {@code page} is negative, or {@code pageSize} is less
     *                                  than 1
     */
    static <T> OffsetResult<T> of(List<T> items, long totalItems, int page, int pageSize) {
        return new ImmutableOffsetResult<>(items, totalItems, page, pageSize);
    }

    /**
     * Creates an empty page with a total item count of 0.
     *
     * @param page     the zero-based page number, not negative
     * @param pageSize the maximum number of items per page, at least 1
     * @param <T>      the item type
     * @return an empty page
     * @throws IllegalArgumentException if {@code page} is negative or {@code pageSize} is less than 1
     */
    static <T> OffsetResult<T> empty(int page, int pageSize) {
        return new ImmutableOffsetResult<>(List.of(), 0, page, pageSize);
    }
}
