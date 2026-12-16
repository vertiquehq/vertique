// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Verifies the factories of {@link OffsetResult}, their validation and copying, and the derived navigation values. */
class OffsetResultTest {

    @Nested
    @DisplayName("factories")
    class Factories {

        @Test
        @DisplayName("of() carries the items and metadata")
        void ofCarriesValues() {
            OffsetResult<String> result = OffsetResult.of(List.of("a", "b"), 25L, 1, 10);

            assertEquals(List.of("a", "b"), result.items());
            assertEquals(25L, result.totalItems());
            assertEquals(1, result.page());
            assertEquals(10, result.pageSize());
            assertEquals(2, result.size());
            assertFalse(result.isEmpty());
        }

        @Test
        @DisplayName("of() copies the items into an unmodifiable list")
        void ofCopiesItems() {
            List<String> source = new ArrayList<>(List.of("a"));
            OffsetResult<String> result = OffsetResult.of(source, 1L, 0, 10);
            source.add("b");

            assertEquals(List.of("a"), result.items());
            assertThrows(
                    UnsupportedOperationException.class, () -> result.items().add("c"));
        }

        @Test
        @DisplayName("of() rejects null items and null elements")
        void ofRejectsNulls() {
            assertThrows(NullPointerException.class, () -> OffsetResult.of(null, 0L, 0, 10));
            assertThrows(NullPointerException.class, () -> OffsetResult.of(Arrays.asList("a", null), 2L, 0, 10));
        }

        @Test
        @DisplayName("of() rejects a negative total, a negative page and a non-positive page size")
        void ofRejectsInvalidMetadata() {
            assertThrows(IllegalArgumentException.class, () -> OffsetResult.of(List.of(), -1L, 0, 10));
            assertThrows(IllegalArgumentException.class, () -> OffsetResult.of(List.of(), 0L, -1, 10));
            assertThrows(IllegalArgumentException.class, () -> OffsetResult.of(List.of(), 0L, 0, 0));
        }

        @Test
        @DisplayName("empty() keeps the page number and size with no items and a zero total")
        void emptyKeepsPageAndSize() {
            OffsetResult<String> result = OffsetResult.empty(3, 15);

            assertTrue(result.items().isEmpty());
            assertTrue(result.isEmpty());
            assertEquals(0, result.size());
            assertEquals(0L, result.totalItems());
            assertEquals(3, result.page());
            assertEquals(15, result.pageSize());
        }

        @Test
        @DisplayName("empty() rejects a negative page and a non-positive page size")
        void emptyRejectsInvalidMetadata() {
            assertThrows(IllegalArgumentException.class, () -> OffsetResult.empty(-1, 10));
            assertThrows(IllegalArgumentException.class, () -> OffsetResult.empty(0, 0));
        }
    }

    @Nested
    @DisplayName("totalPages")
    class TotalPages {

        @Test
        @DisplayName("is 0 when there are no items")
        void zero() {
            assertEquals(0, pages(0L, 10));
        }

        @Test
        @DisplayName("rounds a partial page up and leaves an exact division unchanged")
        void ceiling() {
            assertEquals(1, pages(1L, 10));
            assertEquals(2, pages(20L, 10));
            assertEquals(3, pages(21L, 10));
        }

        @Test
        @DisplayName("saturates at Integer.MAX_VALUE")
        void saturates() {
            assertEquals(Integer.MAX_VALUE, pages(Integer.MAX_VALUE, 1));
            assertEquals(Integer.MAX_VALUE, pages(Integer.MAX_VALUE + 1L, 1));
            assertEquals(Integer.MAX_VALUE, pages(Long.MAX_VALUE, 1));
        }

        @Test
        @DisplayName("does not overflow for Long.MAX_VALUE items in a maximum-size page")
        void noLongOverflow() {
            // Long.MAX_VALUE / Integer.MAX_VALUE exceeds Integer.MAX_VALUE, so the count saturates.
            assertEquals(Integer.MAX_VALUE, pages(Long.MAX_VALUE, Integer.MAX_VALUE));
        }

        private int pages(long totalItems, int pageSize) {
            return OffsetResult.of(List.of(), totalItems, 0, pageSize).totalPages();
        }
    }

    @Nested
    @DisplayName("first and last")
    class FirstAndLast {

        @Test
        @DisplayName("an empty result is both first and last on page 0")
        void emptyResult() {
            OffsetResult<String> result = OffsetResult.empty(0, 10);

            assertTrue(result.first());
            assertTrue(result.last());
        }

        @Test
        @DisplayName("page 0 of several is first and not last")
        void firstPage() {
            OffsetResult<String> result = OffsetResult.of(List.of(), 30L, 0, 10);

            assertTrue(result.first());
            assertFalse(result.last());
        }

        @Test
        @DisplayName("a middle page is neither first nor last")
        void middlePage() {
            OffsetResult<String> result = OffsetResult.of(List.of(), 30L, 1, 10);

            assertFalse(result.first());
            assertFalse(result.last());
        }

        @Test
        @DisplayName("the final page and any page beyond it are last")
        void finalAndBeyond() {
            assertTrue(OffsetResult.of(List.of(), 30L, 2, 10).last());
            assertTrue(OffsetResult.of(List.of(), 30L, 99, 10).last());
        }
    }
}
