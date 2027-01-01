// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.build;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies which mutations the changed-line filter passes to PIT for execution. */
class ChangedLinesTest {

    private static final Map<String, Set<Integer>> LINES = Map.of("example/Retry.java", Set.of(5, 12));

    @Test
    @DisplayName("top-level and nested classes keep only added lines in their source file")
    void filtersBySourceFileAndLine() {
        assertTrue(ChangedLines.keep(LINES, "example/Retry", "Retry.java", 5));
        assertFalse(ChangedLines.keep(LINES, "example/Retry", "Retry.java", 6));
        assertTrue(ChangedLines.keep(LINES, "example/Retry$Policy", "Retry.java", 12));
        assertFalse(ChangedLines.keep(LINES, "example/Retry$Policy", "Retry.java", 11));
    }

    @Test
    @DisplayName("mutations with an unknown source file or line reach the report")
    void retainsAmbiguousSourcePositions() {
        assertTrue(ChangedLines.keep(LINES, "example/Retry", "Other.java", 6));
        assertTrue(ChangedLines.keep(LINES, "other/Retry", "Retry.java", 6));
        assertTrue(ChangedLines.keep(LINES, "example/Retry", "Retry.java", 0));
        assertTrue(ChangedLines.keep(LINES, "example/Retry", "Retry.java", -1));
    }
}
