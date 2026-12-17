// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.exception.ValidationException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies the accessors, navigation flags and immutability of {@link Page}. */
class PageTest {

    @Test
    @DisplayName("Exposes items and raw tokens")
    void exposesItemsAndRawTokens() {
        Page<String> page = Page.of(List.of("a", "b"), "next", "previous");
        assertEquals(List.of("a", "b"), page.items());
        assertEquals("next", page.nextCursorToken());
        assertEquals("previous", page.previousCursorToken());
        assertTrue(page.hasMore());
        assertTrue(page.hasPrevious());
        assertEquals(2, page.size());
    }

    @Test
    @DisplayName("Null tokens mean no neighbours")
    void nullTokensMeanNoNeighbours() {
        Page<String> page = Page.of(List.of("a"), null, null);
        assertNull(page.nextCursorToken());
        assertNull(page.previousCursorToken());
        assertFalse(page.hasMore());
        assertFalse(page.hasPrevious());
    }

    @Test
    @DisplayName("Rejects blank next and previous cursor tokens")
    void rejectsBlankCursorTokens() {
        for (String blank : List.of("", " \t")) {
            assertThrows(ValidationException.class, () -> Page.of(List.of("a"), blank, null));
            assertThrows(ValidationException.class, () -> Page.of(List.of("a"), null, blank));
        }
    }

    @Test
    @DisplayName("Empty has no items or tokens")
    void emptyHasNoItemsOrTokens() {
        Page<String> page = Page.empty();
        assertTrue(page.items().isEmpty());
        assertNull(page.nextCursorToken());
        assertNull(page.previousCursorToken());
        assertEquals(0, page.size());
    }

    @Test
    @DisplayName("Copies items")
    void copiesItems() {
        var source = new ArrayList<>(List.of("a"));
        Page<String> page = Page.of(source, null, null);
        source.add("b");
        assertEquals(List.of("a"), page.items());
        assertThrows(UnsupportedOperationException.class, () -> page.items().add("c"));
    }

    @Test
    @DisplayName("Rejects null items")
    void rejectsNullItems() {
        assertThrows(NullPointerException.class, () -> Page.<String>of(null, null, null));
    }
}
