// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.pagination.Page;
import dev.vertique.core.pagination.PageRequest;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.query.PageCursor;
import dev.vertique.job.query.JobExecutionFilter;
import dev.vertique.job.query.JobExecutionSort;
import dev.vertique.job.query.JobLogLevel;
import dev.vertique.job.query.JobScheduleFilter;
import dev.vertique.job.query.JobScheduleSummary;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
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

    private void assertCursorRejected(Future<?> result) {
        assertRejected(result);
        assertEquals(
                "page cursor does not belong to this listing", result.cause().getMessage());
        assertNull(result.cause().getCause());
    }

    private static PageRequest request(Object... keyset) {
        return PageRequest.after(token(10, false, keyset), 10);
    }

    private static String token(int pageSize, boolean backward, Object... keyset) {
        return PageCursor.of(Arrays.asList(keyset), pageSize, backward).toToken();
    }

    private static String encoded(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    @Nested
    class ExecutionListing {

        @Test
        @DisplayName("missing arguments fail the future")
        void missingArguments() {
            assertRejected(service.list(null, JobExecutionSort.CREATED_AT_ASC, PageRequest.first(10)));
            assertRejected(service.list(all, null, PageRequest.first(10)));
            assertRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, null));
        }

        @Test
        @DisplayName("a page size over 100 is rejected")
        void oversizedPage() {
            assertRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, PageRequest.first(101)));
        }

        @Test
        @DisplayName("the request's limit is checked, not the size the token was issued with")
        void limitOverridesTokenSize() {
            assertRejected(service.list(
                    all, JobExecutionSort.CREATED_AT_ASC, PageRequest.after(token(10, false, TIME, ID), 101)));

            @SuppressWarnings("unchecked")
            PreparedQuery<RowSet<Row>> query = mock(PreparedQuery.class);
            when(pool.preparedQuery(anyString())).thenReturn(query);
            when(query.execute(any(Tuple.class))).thenReturn(Future.failedFuture("store reached"));

            service.list(all, JobExecutionSort.CREATED_AT_ASC, PageRequest.after(token(500, false, TIME, ID), 10));

            verify(pool).preparedQuery(anyString());
        }

        @Test
        @DisplayName("a backward cursor is rejected")
        void backwardCursor() {
            assertRejected(service.list(
                    all, JobExecutionSort.CREATED_AT_ASC, PageRequest.after(token(10, true, TIME, ID), 10)));
        }

        @Test
        @DisplayName("a malformed token fails the future without echoing the token or a cause")
        void malformedToken() {
            for (String token : List.of(
                    "not base64 !",
                    encoded("not json"),
                    encoded("{}"),
                    encoded("{\"s\":10,\"v\":[\"odt:not-a-time\",\"uuid:" + ID + "\"]}"),
                    encoded("{\"s\":10,\"v\":[\"unknown:x\"]}"))) {
                assertCursorRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, PageRequest.after(token, 10)));
            }
        }

        @Test
        @DisplayName("a token without keyset values does not restart the listing")
        void smuggledFirstPage() {
            assertCursorRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, request()));
        }

        @Test
        @DisplayName("a cursor with the wrong arity is rejected")
        void wrongArity() {
            assertCursorRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, request(TIME)));
        }

        @Test
        @DisplayName("a cursor with the wrong key types is rejected")
        void wrongTypes() {
            assertCursorRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, request("text", ID)));
            assertCursorRejected(service.list(all, JobExecutionSort.CREATED_AT_ASC, request(TIME, 5L)));
        }

        @Test
        @DisplayName("a null creation time is rejected")
        void nullCreationKey() {
            assertCursorRejected(service.list(all, JobExecutionSort.CREATED_AT_DESC, request(null, ID)));
        }

        @Test
        @DisplayName("a null execution ID is rejected under a nullable order")
        void nullIdKey() {
            assertCursorRejected(service.list(all, JobExecutionSort.SCHEDULED_AT_ASC, request(TIME, null)));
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
            assertRejected(service.logs(null, Set.of(), PageRequest.first(10)));
        }
    }

    @Nested
    class Logs {

        @Test
        @DisplayName("missing or null-containing levels are rejected")
        void invalidLevels() {
            var withNull = new HashSet<JobLogLevel>();
            withNull.add(null);

            assertRejected(service.logs(ID, null, PageRequest.first(10)));
            assertRejected(service.logs(ID, withNull, PageRequest.first(10)));
        }

        @Test
        @DisplayName("an invalid page size or a backward cursor is rejected")
        void invalidPage() {
            assertRejected(service.logs(ID, Set.of(), PageRequest.first(101)));
            assertRejected(service.logs(ID, Set.of(), PageRequest.after(token(10, true, 5L), 10)));
        }

        @Test
        @DisplayName("a cursor that is not a single log ID is rejected")
        void invalidCursor() {
            assertRejected(service.logs(ID, Set.of(), null));
            assertCursorRejected(service.logs(ID, Set.of(), PageRequest.after(encoded("not json"), 10)));
            assertCursorRejected(service.logs(ID, Set.of(), request()));
            assertCursorRejected(service.logs(ID, Set.of(), request("text")));
            assertCursorRejected(service.logs(ID, Set.of(), request(TIME, ID)));
            assertCursorRejected(service.logs(ID, Set.of(), request((Object) null)));
        }
    }

    @Nested
    class Schedules {

        private final JobScheduleFilter filter = JobScheduleFilter.builder().build();

        @Test
        @DisplayName("a cursor that is not a single job ID is rejected")
        void invalidCursor() {
            assertRejected(service.schedules(filter, null));
            assertCursorRejected(service.schedules(filter, PageRequest.after(encoded("not json"), 10)));
            assertCursorRejected(service.schedules(filter, request()));
            assertCursorRejected(service.schedules(filter, request(5L)));
            assertCursorRejected(service.schedules(filter, request("a", "b")));
            assertCursorRejected(service.schedules(filter, request((Object) null)));
            assertRejected(service.schedules(null, PageRequest.first(10)));
        }

        @Test
        @DisplayName("a scope selection without the default scope is empty without a query")
        void otherScopesMatchNothing() {
            for (Set<String> scopes : List.of(Set.<String>of(), Set.of("blue", "green"))) {
                Future<Page<JobScheduleSummary>> result =
                        service.schedules(filter.withScopeKeys(scopes), PageRequest.first(10));

                assertTrue(result.succeeded());
                assertEquals(List.of(), result.result().items());
                assertNull(result.result().nextCursorToken());
                assertNull(result.result().previousCursorToken());
            }
            verifyNoInteractions(pool);
        }

        @Test
        @DisplayName("an invalid page is rejected even when the scope selection matches nothing")
        void invalidPageBeforeScopeShortcut() {
            var nothing = filter.withScopeKeys(Set.of());

            assertRejected(service.schedules(nothing, PageRequest.first(101)));
            assertRejected(service.schedules(nothing, PageRequest.after(token(10, true, "a"), 10)));
            assertCursorRejected(service.schedules(nothing, PageRequest.after(encoded("not json"), 10)));
            assertCursorRejected(service.schedules(nothing, request()));
            assertCursorRejected(service.schedules(nothing, request(5L)));
        }
    }
}
