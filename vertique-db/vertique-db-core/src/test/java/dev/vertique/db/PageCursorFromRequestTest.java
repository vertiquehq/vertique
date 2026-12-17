// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.pagination.PageRequest;
import dev.vertique.db.query.PageCursor;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Verifies the conversion of a backend-neutral page request to a keyset cursor. */
class PageCursorFromRequestTest {

    @Test
    @DisplayName("Request without cursor is the first page")
    void requestWithoutCursorIsTheFirstPage() {
        var cursor = PageCursor.from(PageRequest.first(15));
        assertTrue(cursor.isFirstPage());
        assertEquals(15, cursor.pageSize());
        assertFalse(cursor.backward());
    }

    @Test
    @DisplayName("Forward token round trips with the request limit")
    void forwardTokenRoundTripsWithTheRequestLimit() {
        List<Object> values = List.of("alice", UUID.randomUUID());
        String token = PageCursor.of(values, 20, false).toToken();

        var cursor = PageCursor.from(PageRequest.after(token, 5));

        assertEquals(values, cursor.keysetValues());
        assertEquals(5, cursor.pageSize());
        assertFalse(cursor.backward());
    }

    @Test
    @DisplayName("Backward token stays backward with an updated limit")
    void backwardTokenStaysBackwardWithAnUpdatedLimit() {
        String token = PageCursor.of(List.of(42L), 5, true).toToken();

        var cursor = PageCursor.from(PageRequest.after(token, 50));

        assertEquals(List.of(42L), cursor.keysetValues());
        assertEquals(50, cursor.pageSize());
        assertTrue(cursor.backward());
    }

    @Test
    @DisplayName("Accepts the largest limit that leaves room for the extra row")
    void acceptsTheLargestLimitThatLeavesRoomForTheExtraRow() {
        var cursor = PageCursor.from(PageRequest.first(Integer.MAX_VALUE - 1));
        assertEquals(Integer.MAX_VALUE - 1, cursor.pageSize());
    }

    @Test
    @DisplayName("Rejects a limit that would overflow the fetch size")
    void rejectsALimitThatWouldOverflowTheFetchSize() {
        assertThrows(ValidationException.class, () -> PageCursor.from(PageRequest.first(Integer.MAX_VALUE)));
    }

    @ParameterizedTest
    @DisplayName("Rejects unusable tokens without disclosing them")
    @ValueSource(
            strings = {
                "{}",
                "not json",
                "{\"v\":[],\"s\":10,\"b\":false}",
                "{\"s\":10}",
                "{\"v\":[\"str:a\"],\"s\":0}",
                "{\"v\":[\"str:a\"],\"s\":\"ten\"}",
                "{\"v\":[\"secret-without-prefix\"],\"s\":10}",
                "{\"v\":[\"uuid:secret-not-a-uuid\"],\"s\":10}",
                "{\"v\":[\"date:secret-not-a-date\"],\"s\":10}",
                "{\"v\":[\"unknownsecret:x\"],\"s\":10}",
                "{\"v\":[null],\"s\":10}",
                "{\"v\":[7],\"s\":10}"
            })
    void rejectsUnusableTokensWithoutDisclosingThem(String json) {
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));

        var error = assertThrows(ValidationException.class, () -> PageCursor.from(PageRequest.after(token, 10)));

        assertEquals("Invalid cursor", error.getMessage());
        assertNull(error.getCause());
    }

    @Test
    @DisplayName("Rejects a token that is not base64")
    void rejectsATokenThatIsNotBase64() {
        var error = assertThrows(ValidationException.class, () -> PageCursor.from(PageRequest.after("%%%", 10)));
        assertEquals("Invalid cursor", error.getMessage());
        assertNull(error.getCause());
    }
}
