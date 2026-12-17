// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Verifies validation, scope replacement and snapshotting of {@link JobExecutionFilter}. */
class JobExecutionFilterTest {

    @Test
    @DisplayName("out-of-range instants are rejected before a query reaches the store")
    void utcBounds() {
        for (Instant value : new Instant[] {Instant.MIN, Instant.parse("+10000-01-01T00:00:00Z")}) {
            assertThrows(
                    ValidationException.class,
                    () -> JobExecutionFilter.builder().createdFrom(value).build());
        }
        JobExecutionFilter.builder()
                .createdFrom(Instant.parse("0001-01-01T00:00:00Z"))
                .createdBefore(Instant.parse("9999-12-31T23:59:59.999999Z"))
                .build();
    }

    private static final Instant START = Instant.parse("2026-01-02T03:04:05.123456Z");

    @Nested
    class Scopes {

        @Test
        @DisplayName("an omitted scope selection stays distinct from an empty one")
        void omittedAndEmptyDiffer() {
            var omitted = JobExecutionFilter.builder().build();
            var empty = omitted.withScopeKeys(Set.of());

            assertNull(omitted.scopeKeys());
            assertEquals(Set.of(), empty.scopeKeys());
            assertEquals(Set.of(), empty.toBuilder().build().scopeKeys());
        }

        @Test
        @DisplayName("null clears the restriction through both with-methods")
        void nullClears() {
            var scoped = JobExecutionFilter.builder().build().withScopeKey("blue");

            assertNull(scoped.withScopeKey(null).scopeKeys());
            assertNull(scoped.withScopeKeys(null).scopeKeys());
        }

        @Test
        @DisplayName("replacing the scope leaves every other field unchanged")
        void replacementKeepsOtherFields() {
            var base = JobExecutionFilter.builder()
                    .states(Set.of(JobState.FAILED))
                    .jobType(JobType.DELAYED)
                    .jobId("job")
                    .handler("handler")
                    .queue("mail")
                    .createdFrom(START)
                    .createdBefore(START.plusSeconds(1))
                    .completedFrom(START)
                    .completedBefore(START.plusSeconds(2))
                    .scheduledThrough(START)
                    .scopeKeys(Set.of("blue"))
                    .build();

            var replaced = base.withScopeKey("green");

            assertEquals(Set.of("green"), replaced.scopeKeys());
            assertEquals(Set.of("blue"), base.scopeKeys());
            assertEquals(base, replaced.withScopeKey("blue"));
        }

        @Test
        @DisplayName("the selection is a snapshot of the caller's set")
        void snapshotsCallerSet() {
            var keys = new HashSet<>(Set.of("blue"));
            var viaWith = JobExecutionFilter.builder().build().withScopeKeys(keys);
            var viaBuilder = JobExecutionFilter.builder().scopeKeys(keys).build();

            keys.add("green");

            assertEquals(Set.of("blue"), viaWith.scopeKeys());
            assertEquals(Set.of("blue"), viaBuilder.scopeKeys());
            assertThrows(UnsupportedOperationException.class, () -> viaWith.scopeKeys()
                    .add("red"));
        }

        @Test
        @DisplayName("an asterisk is an ordinary key")
        void asteriskIsLiteral() {
            assertEquals(
                    Set.of("*"),
                    JobExecutionFilter.builder().build().withScopeKey("*").scopeKeys());
        }

        @Test
        @DisplayName("an invalid or null key is a validation failure")
        void invalidKeys() {
            var base = JobExecutionFilter.builder().build();

            assertThrows(ValidationException.class, () -> base.withScopeKey(""));
            assertThrows(ValidationException.class, () -> base.withScopeKey(" padded"));
            var withNull = new HashSet<>(Arrays.asList("blue", null));
            assertThrows(ValidationException.class, () -> base.withScopeKeys(withNull));
        }
    }

    @Nested
    class States {

        @Test
        @DisplayName("states default to empty and are a snapshot")
        void defaultAndSnapshot() {
            var states = new HashSet<>(Set.of(JobState.FAILED));
            var filter = JobExecutionFilter.builder().states(states).build();
            states.add(JobState.SUCCEEDED);

            assertEquals(Set.of(), JobExecutionFilter.builder().build().states());
            assertEquals(Set.of(JobState.FAILED), filter.states());
        }

        @Test
        @DisplayName("a null state element is rejected")
        void nullElement() {
            var states = new HashSet<JobState>();
            states.add(null);

            assertThrows(
                    ValidationException.class,
                    () -> JobExecutionFilter.builder().states(states).build());
        }
    }

    @Nested
    class Times {

        @Test
        @DisplayName("every time bound rejects sub-microsecond precision")
        void finerPrecision() {
            Instant fine = START.plusNanos(1);

            assertThrows(
                    ValidationException.class,
                    () -> JobExecutionFilter.builder().createdFrom(fine).build());
            assertThrows(
                    ValidationException.class,
                    () -> JobExecutionFilter.builder().createdBefore(fine).build());
            assertThrows(
                    ValidationException.class,
                    () -> JobExecutionFilter.builder().completedFrom(fine).build());
            assertThrows(
                    ValidationException.class,
                    () -> JobExecutionFilter.builder().completedBefore(fine).build());
            assertThrows(
                    ValidationException.class,
                    () -> JobExecutionFilter.builder().scheduledThrough(fine).build());
        }

        @Test
        @DisplayName("empty and reversed creation intervals are rejected")
        void creationInterval() {
            assertThrows(ValidationException.class, () -> JobExecutionFilter.builder()
                    .createdFrom(START)
                    .createdBefore(START)
                    .build());
            assertThrows(ValidationException.class, () -> JobExecutionFilter.builder()
                    .createdFrom(START)
                    .createdBefore(START.minusSeconds(1))
                    .build());
        }

        @Test
        @DisplayName("empty and reversed completion intervals are rejected")
        void completionInterval() {
            assertThrows(ValidationException.class, () -> JobExecutionFilter.builder()
                    .completedFrom(START)
                    .completedBefore(START)
                    .build());
            assertThrows(ValidationException.class, () -> JobExecutionFilter.builder()
                    .completedFrom(START)
                    .completedBefore(START.minusSeconds(1))
                    .build());
        }

        @Test
        @DisplayName("a single bound is accepted on its own")
        void singleBound() {
            assertEquals(
                    START,
                    JobExecutionFilter.builder().createdFrom(START).build().createdFrom());
            assertEquals(
                    START,
                    JobExecutionFilter.builder().completedBefore(START).build().completedBefore());
        }
    }
}
