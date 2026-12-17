// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.core.exception.ValidationException;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies scope replacement, validation and snapshotting of {@link JobScheduleFilter}. */
class JobScheduleFilterTest {

    private final JobScheduleFilter base = JobScheduleFilter.builder()
            .jobId("nightly")
            .enabled(true)
            .tracked(false)
            .build();

    @Test
    @DisplayName("replacing the scope leaves every other field unchanged")
    void replacementKeepsOtherFields() {
        var replaced = base.withScopeKey("blue");

        assertEquals(Set.of("blue"), replaced.scopeKeys());
        assertEquals(base, replaced.withScopeKey(null));
    }

    @Test
    @DisplayName("an omitted scope selection stays distinct from an empty one")
    void omittedAndEmptyDiffer() {
        assertNull(base.scopeKeys());
        assertEquals(Set.of(), base.withScopeKeys(Set.of()).scopeKeys());
        assertNull(base.withScopeKeys(Set.of()).withScopeKeys(null).scopeKeys());
    }

    @Test
    @DisplayName("the selection is a snapshot of the caller's set")
    void snapshotsCallerSet() {
        var keys = new HashSet<>(Set.of("blue"));
        var filter = base.withScopeKeys(keys);
        keys.add("green");

        assertEquals(Set.of("blue"), filter.scopeKeys());
    }

    @Test
    @DisplayName("an invalid key is a validation failure")
    void invalidKey() {
        assertThrows(ValidationException.class, () -> base.withScopeKey("  "));
        assertThrows(
                ValidationException.class,
                () -> JobScheduleFilter.builder().scopeKeys(Set.of("a\nb")).build());
    }
}
