// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Verifies that {@link CronJobSchedule#managed()} depends on the presence of a revision and nothing else. */
class CronJobScheduleTest {

    @ParameterizedTest
    @CsvSource(
            nullValues = "null",
            value = {
                "true, null, null, false",
                "false, null, null, false",
                "true, null, 2026-01-01T00:00:00Z, false",
                "true, 0, null, true",
                "false, 0, null, true",
                "false, 1, null, true",
                "true, 2, 2026-01-01T00:00:00Z, true"
            })
    @DisplayName("a schedule is managed exactly when it has a revision, including revision zero")
    void managed(boolean enabled, Long revision, Instant resumedAt, boolean managed) {
        CronJobSchedule schedule = new CronJobSchedule(
                "job",
                "0 0 1 * * *",
                null,
                "service:test.op",
                "SINGLE_INSTANCE",
                "UTC",
                enabled,
                "SKIP",
                true,
                null,
                null,
                revision,
                resumedAt);

        assertEquals(managed, schedule.managed());
    }
}
