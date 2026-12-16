// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.query.PageCursor;
import dev.vertique.db.query.PagedResult;
import dev.vertique.job.query.JobExecutionFilter;
import dev.vertique.job.query.JobExecutionSort;
import dev.vertique.job.query.JobLogLevel;
import dev.vertique.job.query.JobScheduleFilter;
import dev.vertique.job.query.JobScheduleSummary;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Verifies that {@link PgJobExecutionQueryService} rejects invalid arguments before it touches the pool. */
class PgJobExecutionQueryServiceTest {

    private static final Instant START = Instant.parse("2026-01-02T03:04:05Z");
    private static final OffsetDateTime TIME = START.atOffset(ZoneOffset.UTC);
    private static final UUID ID = UUID.fromString("018f0000-0000-7000-8000-000000000001");

    private final Pool pool = mock(Pool.class);
    private final PgJobExecutionQueryService service =
            new PgJobExecutionQueryService(pool, new PgDbExceptionMapper(), DbSchemas.empty(), Set.of());
    private final JobExecutionFilter all = JobExecutionFilter.builder().build();

    private void assertRejected(Future<?> result) {
        assertTrue(result.failed());
        assertInstanceOf(ValidationException.class, result.cause());
        verifyNoInteractions(pool);
    }

    private static PageCursor cursor(Object... keyset) {
        return PageCursor.of(Arrays.asList(keyset), 10, false);
    }

    @Nested
    class ExecutionListing {

        @Test
        @DisplayName("missing arguments fail the future")
        void missingArguments() {
            assertRejected(service.list(null, JobExecutionSort.CREATED_AT_ASC, PageCursor.first(10)));
            assertRejected(service.list(all, null, PageCursor.first(10)));
            assertRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, null));
        }

        @Test
        @DisplayName("a page size over 100 is rejected")
        void oversizedPage() {
            assertRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, PageCursor.first(101)));
        }

        @Test
        @DisplayName("a backward cursor is rejected")
        void backwardCursor() {
            assertRejected(
                    service.list(all, JobExecutionSort.CREATED_AT_ASC, PageCursor.of(List.of(TIME, ID), 10, true)));
        }

        @Test
        @DisplayName("a cursor with the wrong arity is rejected")
        void wrongArity() {
            assertRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, cursor(TIME)));
        }

        @Test
        @DisplayName("a cursor with the wrong key types is rejected")
        void wrongTypes() {
            assertRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, cursor("text", ID)));
            assertRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, cursor(TIME, 5L)));
        }

        @Test
        @DisplayName("a null creation time is rejected")
        void nullCreationKey() {
            assertRejected(service.list(all, JobExecutionSort.CREATED_AT_DESC, cursor(null, ID)));
        }

        @Test
        @DisplayName("a null execution ID is rejected under a nullable order")
        void nullIdKey() {
            assertRejected(service.list(all, JobExecutionSort.SCHEDULED_AT_ASC, cursor(TIME, null)));
        }
    }

    @Nested
    class Statistics {

        @Test
        @DisplayName("both creation bounds are required, even for a selection that matches nothing")
        void bothBoundsRequired() {
            assertRejected(service.stats(all));
            assertRejected(service.stats(all.withScopeKeys(Set.of())));
            assertRejected(service.stats(
                    JobExecutionFilter.builder().createdFrom(START).build()));
            assertRejected(service.stats(
                    JobExecutionFilter.builder().createdBefore(START).build()));
        }

        @Test
        @DisplayName("a window longer than 24 hours is rejected")
        void windowTooLong() {
            assertRejected(service.stats(JobExecutionFilter.builder()
                    .createdFrom(START)
                    .createdBefore(START.plusSeconds(86_400).plusNanos(1_000))
                    .build()));
        }

        @Test
        @DisplayName("a missing filter fails the future")
        void missingFilter() {
            assertRejected(service.stats(null));
        }
    }

    @Nested
    class Items {

        @Test
        @DisplayName("a missing execution ID fails the future of every item read")
        void missingId() {
            assertRejected(service.getScopeKey(null));
            assertRejected(service.getById(null));
            assertRejected(service.diagnostics(null));
            assertRejected(service.payload(null));
            assertRejected(service.logs(null, Set.of(), PageCursor.first(10)));
        }
    }

    @Nested
    class Logs {

        @Test
        @DisplayName("missing or null-containing levels are rejected")
        void invalidLevels() {
            var withNull = new HashSet<JobLogLevel>();
            withNull.add(null);

            assertRejected(service.logs(ID, null, PageCursor.first(10)));
            assertRejected(service.logs(ID, withNull, PageCursor.first(10)));
        }

        @Test
        @DisplayName("a cursor that is not a single log ID is rejected")
        void invalidCursor() {
            assertRejected(service.logs(ID, Set.of(), null));
            assertRejected(service.logs(ID, Set.of(), cursor("text")));
            assertRejected(service.logs(ID, Set.of(), cursor(TIME, ID)));
            assertRejected(service.logs(ID, Set.of(), cursor((Object) null)));
        }
    }

    @Nested
    class Schedules {

        private final JobScheduleFilter filter = JobScheduleFilter.builder().build();

        @Test
        @DisplayName("a cursor that is not a single job ID is rejected")
        void invalidCursor() {
            assertRejected(service.schedules(filter, null));
            assertRejected(service.schedules(filter, cursor(5L)));
            assertRejected(service.schedules(filter, cursor("a", "b")));
            assertRejected(service.schedules(null, PageCursor.first(10)));
        }

        @Test
        @DisplayName("a scope selection without the default scope is empty without a query")
        void otherScopesMatchNothing() {
            for (Set<String> scopes : List.of(Set.<String>of(), Set.of("blue", "green"))) {
                Future<PagedResult<JobScheduleSummary>> result =
                        service.schedules(filter.withScopeKeys(scopes), PageCursor.first(10));

                assertTrue(result.succeeded());
                assertEquals(List.of(), result.result().items());
            }
            verifyNoInteractions(pool);
        }

        @Test
        @DisplayName("an invalid page is rejected even when the scope selection matches nothing")
        void invalidPageBeforeScopeShortcut() {
            assertRejected(service.schedules(filter.withScopeKeys(Set.of()), PageCursor.first(101)));
        }
    }
}
