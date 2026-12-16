// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.core.exception.ValidationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies the factories and input validation of {@link PageRequest}. */
class PageRequestTest {

    @Test
    @DisplayName("First has no cursor")
    void firstHasNoCursor() {
        var request = PageRequest.first(10);
        assertEquals(10, request.limit());
        assertNull(request.cursor());
    }

    @Test
    @DisplayName("After carries cursor and limit")
    void afterCarriesCursorAndLimit() {
        var request = PageRequest.after("token", 5);
        assertEquals(5, request.limit());
        assertEquals("token", request.cursor());
    }

    @Test
    @DisplayName("Accepts any positive limit")
    void acceptsAnyPositiveLimit() {
        assertEquals(1, PageRequest.first(1).limit());
        assertEquals(Integer.MAX_VALUE, PageRequest.first(Integer.MAX_VALUE).limit());
    }

    @Test
    @DisplayName("Rejects non positive limit")
    void rejectsNonPositiveLimit() {
        assertThrows(ValidationException.class, () -> PageRequest.first(0));
        assertThrows(ValidationException.class, () -> PageRequest.first(-1));
        assertThrows(ValidationException.class, () -> PageRequest.after("token", 0));
        assertThrows(ValidationException.class, () -> new PageRequest(Integer.MIN_VALUE, null));
    }

    @Test
    @DisplayName("Rejects null after")
    void rejectsNullAfter() {
        assertThrows(ValidationException.class, () -> PageRequest.after(null, 10));
    }

    @Test
    @DisplayName("Rejects blank cursor")
    void rejectsBlankCursor() {
        assertThrows(ValidationException.class, () -> PageRequest.after("", 10));
        assertThrows(ValidationException.class, () -> PageRequest.after("  ", 10));
        assertThrows(ValidationException.class, () -> new PageRequest(10, "\t"));
    }

    @Test
    @DisplayName("Failure does not disclose cursor")
    void failureDoesNotDiscloseCursor() {
        var error = assertThrows(ValidationException.class, () -> PageRequest.after("secret-token", 0));
        assertFalse(error.getMessage().contains("secret-token"));
        assertNull(error.getCause());
    }
}
