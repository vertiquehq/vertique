// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.db.query.PagedResult;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies {@link PagedResult} derived accessors and its JSON representation. */
class PagedResultTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    @DisplayName("serializes items and both cursor tokens, without derived accessors")
    void json_withTokens() throws Exception {
        var result = new PagedResult<>(List.of("a", "b"), "next-token", "prev-token");
        assertEquals("""
                {"items":["a","b"],"nextCursorToken":"next-token","previousCursorToken":"prev-token"}""", mapper.writeValueAsString(result));
    }

    @Test
    @DisplayName("omits null cursor tokens from JSON")
    void json_withoutTokens() throws Exception {
        assertEquals("""
                {"items":[]}""", mapper.writeValueAsString(PagedResult.empty()));
    }

    @Test
    void empty_returnsEmptyResult() {
        PagedResult<String> result = PagedResult.empty();
        assertTrue(result.items().isEmpty());
        assertNull(result.nextCursorToken());
        assertNull(result.previousCursorToken());
        assertFalse(result.hasMore());
        assertFalse(result.hasPrevious());
        assertEquals(0, result.size());
    }

    @Test
    void hasMore_trueWhenNextTokenPresent() {
        var result = new PagedResult<>(List.of("a"), "next-token", null);
        assertTrue(result.hasMore());
    }

    @Test
    void hasMore_falseWhenNextTokenNull() {
        var result = new PagedResult<>(List.of("a"), null, null);
        assertFalse(result.hasMore());
    }

    @Test
    void hasPrevious_trueWhenPrevTokenPresent() {
        var result = new PagedResult<>(List.of("a"), null, "prev-token");
        assertTrue(result.hasPrevious());
    }

    @Test
    void hasPrevious_falseWhenPrevTokenNull() {
        var result = new PagedResult<>(List.of("a"), null, null);
        assertFalse(result.hasPrevious());
    }

    @Test
    void size_returnsItemCount() {
        var result = new PagedResult<>(List.of("a", "b", "c"), null, null);
        assertEquals(3, result.size());
    }
}
