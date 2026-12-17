// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.core.pagination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.core.exception.ValidationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies the page number and page size validation of {@link OffsetRequest}. */
class OffsetRequestTest {

    @Test
    @DisplayName("accepts page 0 with page size 1")
    void acceptsLowerBounds() {
        OffsetRequest request = new OffsetRequest(0, 1);

        assertEquals(0, request.page());
        assertEquals(1, request.pageSize());
    }

    @Test
    @DisplayName("imposes no upper bound")
    void acceptsUpperBounds() {
        OffsetRequest request = new OffsetRequest(Integer.MAX_VALUE, Integer.MAX_VALUE);

        assertEquals(Integer.MAX_VALUE, request.page());
        assertEquals(Integer.MAX_VALUE, request.pageSize());
    }

    @Test
    @DisplayName("rejects a negative page number")
    void rejectsNegativePage() {
        assertThrows(ValidationException.class, () -> new OffsetRequest(-1, 20));
        assertThrows(ValidationException.class, () -> new OffsetRequest(Integer.MIN_VALUE, 20));
    }

    @Test
    @DisplayName("rejects a zero or negative page size")
    void rejectsNonPositivePageSize() {
        assertThrows(ValidationException.class, () -> new OffsetRequest(0, 0));
        assertThrows(ValidationException.class, () -> new OffsetRequest(0, -1));
    }
}
