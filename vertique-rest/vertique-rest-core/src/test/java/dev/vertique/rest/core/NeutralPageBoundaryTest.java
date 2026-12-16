// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.pagination.OffsetResult;
import dev.vertique.core.pagination.Page;
import dev.vertique.core.pagination.PageRequest;
import dev.vertique.rest.core.pagination.CursorCodec;
import dev.vertique.rest.core.pagination.CursorPage;
import dev.vertique.rest.core.pagination.CursorPageRequest;
import dev.vertique.rest.core.pagination.HmacCursorCodec;
import dev.vertique.rest.core.pagination.OffsetPage;
import dev.vertique.rest.core.pagination.PlainCursorCodec;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Verifies cursor handling and offset navigation across service and REST pages. */
class NeutralPageBoundaryTest {

    @Test
    @DisplayName("Offset conversion preserves the extra page for one item beyond 2^53")
    void offsetConversionPreservesPartialFinalPage() {
        OffsetResult<String> result = OffsetResult.of(List.of("a"), 9_007_199_254_740_993L, 1_073_741_823, 8_388_608);

        OffsetPage<String> response = OffsetPage.from(result);

        assertEquals(1_073_741_825, response.totalPages());
        assertFalse(response.last());
        assertEquals(response, OffsetPage.of(result.items(), result.totalItems(), result.page(), result.pageSize()));
    }

    @Test
    @DisplayName("A REST response cannot be passed to a service as a raw page")
    void cursorPageIsNotAServicePage() {
        assertFalse(Page.class.isAssignableFrom(CursorPage.class));
    }

    @Test
    @DisplayName("Every public conversion between REST and service cursor pages requires a codec")
    void conversionsRequireExplicitCodec() {
        assertCodecRequired(CursorPage.class, "from");
        assertCodecRequired(CursorPageRequest.class, "toPageRequest");
    }

    private static void assertCodecRequired(Class<?> type, String name) {
        for (Method method : type.getMethods()) {
            if (method.getName().equals(name)) {
                assertTrue(Arrays.asList(method.getParameterTypes()).contains(CursorCodec.class), method::toString);
            }
        }
    }

    @Nested
    class RoundTrip {

        @Test
        @DisplayName("Explicit plain encoding preserves the backend token in both directions")
        void plainCursorPassesThroughUnchanged() {
            Page<String> page = Page.of(List.of("a"), "next_42", null);

            CursorPage<String> response = CursorPage.from(page, PlainCursorCodec.INSTANCE);
            CursorPageRequest request = new CursorPageRequest(response.nextCursor(), 7);

            assertEquals("next_42", response.nextCursor());
            assertEquals(PageRequest.after("next_42", 7), request.toPageRequest(PlainCursorCodec.INSTANCE, 10, 50));
        }

        @Test
        @DisplayName("A single HMAC signature protects each cursor and the next request caps the client limit")
        void signedCursorsRecoverExactPositionsWithBoundedLimit() {
            CursorCodec codec = new HmacCursorCodec("k1", "0123456789abcdef0123456789abcdef", null);
            Page<String> page = Page.of(List.of("a"), "next:42", "prev:17");

            CursorPage<String> response = CursorPage.from(page, codec);
            CursorPageRequest next = new CursorPageRequest(response.nextCursor(), 500);
            CursorPageRequest previous = new CursorPageRequest(response.previousCursor(), 0);

            assertEquals("next:42", codec.decode(response.nextCursor()));
            assertEquals("prev:17", codec.decode(response.previousCursor()));
            assertEquals(PageRequest.after("next:42", 50), next.toPageRequest(codec, 10, 50));
            assertEquals(PageRequest.after("prev:17", 1), previous.toPageRequest(codec, 10, 50));
        }
    }
}
