// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.pagination.Page;
import dev.vertique.core.pagination.PageRequest;
import dev.vertique.db.query.OrderKey;
import dev.vertique.db.query.PageCursor;
import dev.vertique.db.query.PagedQuery;
import dev.vertique.db.query.PagedResult;
import dev.vertique.db.query.QueryClause;
import io.vertx.core.Future;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

/** Verifies the backend-neutral page request terminal of the keyset builder. */
@ExtendWith(MockitoExtension.class)
class PagedQueryPageRequestTest {

    @Mock
    private SqlClient client;

    @Mock
    private DbExceptionMapper exceptionMapper;

    @Mock
    private PreparedQuery<RowSet<Row>> prepared;

    @Mock
    private RowSet<Row> rows;

    @Test
    @DisplayName("Paged result is a page")
    void pagedResultIsAPage() {
        var result = new PagedResult<>(List.of("a"), "next", "previous");
        Page<String> page = result;
        assertEquals(List.of("a"), page.items());
        assertEquals("next", page.nextCursorToken());
        assertEquals("previous", page.previousCursorToken());
    }

    @Test
    @DisplayName("First page uses the request limit")
    void firstPageUsesTheRequestLimit() {
        var fetchCounts = new ArrayList<Integer>();
        stubEmptyResult();

        Future<Page<String>> future = builder(fetchCounts).page(PageRequest.first(7));

        assertTrue(future.succeeded());
        assertInstanceOf(PagedResult.class, future.result());
        assertEquals(List.of(8), fetchCounts);
    }

    @Test
    @DisplayName("Cursor page uses the request limit instead of the token size")
    void cursorPageUsesTheRequestLimitInsteadOfTheTokenSize() {
        var fetchCounts = new ArrayList<Integer>();
        stubEmptyResult();
        String token = PageCursor.of(List.of(42), 20, false).toToken();

        Future<Page<String>> future = builder(fetchCounts).page(PageRequest.after(token, 3));

        assertTrue(future.succeeded());
        assertEquals(List.of(4), fetchCounts);
    }

    @Test
    @DisplayName("Returns the result of the cursor terminal without copying")
    void returnsTheResultOfTheCursorTerminalWithoutCopying() {
        var expected = new PagedResult<>(List.of("a"), "next", null);
        var builder = builder(new ArrayList<>());
        builder.fixedResult = expected;

        assertSame(expected, builder.page(PageRequest.first(5)).result());
    }

    @Test
    @DisplayName("Malformed token fails the future before any statement")
    void malformedTokenFailsTheFutureBeforeAnyStatement() {
        assertRejected(PageRequest.after("not-a-cursor-secret", 10), "not-a-cursor-secret");
    }

    @Test
    @DisplayName("First page looking token fails the future")
    void firstPageLookingTokenFailsTheFuture() {
        String token = PageCursor.first(10).toToken();
        assertRejected(PageRequest.after(token, 10), token);
    }

    @Test
    @DisplayName("Wrong key count fails the future")
    void wrongKeyCountFailsTheFuture() {
        String token = PageCursor.of(List.of(1, 2), 10, false).toToken();
        assertRejected(PageRequest.after(token, 10), token);
    }

    @Test
    @DisplayName("Null value in disallow column fails the future")
    void nullValueInDisallowColumnFailsTheFuture() {
        String token = encode("{\"v\":[\"null:\"],\"s\":10,\"b\":false}");
        assertRejected(PageRequest.after(token, 10), token);
    }

    @Test
    @DisplayName("Maximum int limit fails the future")
    void maximumIntLimitFailsTheFuture() {
        Future<Page<String>> future = builder(new ArrayList<>()).page(PageRequest.first(Integer.MAX_VALUE));

        assertTrue(future.failed());
        assertInstanceOf(ValidationException.class, future.cause());
        Mockito.verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Cursor terminal keeps its illegal argument failure")
    void cursorTerminalKeepsItsIllegalArgumentFailure() {
        Future<PagedResult<String>> future = builder(new ArrayList<>()).page(PageCursor.of(List.of(1, 2), 10, false));

        assertTrue(future.failed());
        assertSame(IllegalArgumentException.class, future.cause().getClass());
        Mockito.verifyNoInteractions(client);
    }

    private void assertRejected(PageRequest request, String token) {
        Future<Page<String>> future = builder(new ArrayList<>()).page(request);

        assertTrue(future.failed());
        ValidationException failure = assertInstanceOf(ValidationException.class, future.cause());
        assertNull(failure.getCause());
        assertFalse(failure.getMessage().contains(token));
        Mockito.verifyNoInteractions(client);
    }

    private void stubEmptyResult() {
        @SuppressWarnings("unchecked")
        io.vertx.sqlclient.RowIterator<Row> iterator = Mockito.mock(io.vertx.sqlclient.RowIterator.class);
        Mockito.when(iterator.hasNext()).thenReturn(false);
        Mockito.when(rows.iterator()).thenReturn(iterator);
        Mockito.when(client.preparedQuery(Mockito.anyString())).thenReturn(prepared);
        Mockito.when(prepared.execute(Mockito.any(Tuple.class))).thenReturn(Future.succeededFuture(rows));
    }

    private StubQuery.Builder builder(List<Integer> fetchCounts) {
        return new StubQuery.Builder(fetchCounts)
                .on(client)
                .sql("SELECT id FROM t")
                .exceptionMapper(exceptionMapper)
                .mapping(row -> "x")
                .orderBy("id")
                .uniqueKey("id");
    }

    private static String encode(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    static final class StubQuery extends PagedQuery<String> {

        private final List<Integer> fetchCounts;
        private final PagedResult<String> fixedResult;

        StubQuery(Builder builder) {
            super(builder);
            this.fetchCounts = builder.fetchCounts;
            this.fixedResult = builder.fixedResult;
        }

        @Override
        public Future<PagedResult<String>> page(PageCursor cursor) {
            return fixedResult != null ? Future.succeededFuture(fixedResult) : super.page(cursor);
        }

        @Override
        protected String buildPaginatedSql(
                String baseSql,
                List<OrderKey> orderKeys,
                boolean hasKeysetValues,
                List<Object> keysetValues,
                int baseParamCount,
                int fetchCount,
                QueryClause queryClause) {
            fetchCounts.add(fetchCount);
            return baseSql;
        }

        static final class Builder extends PagedQuery.Builder<String, Builder> {

            private final List<Integer> fetchCounts;
            private PagedResult<String> fixedResult;

            Builder(List<Integer> fetchCounts) {
                this.fetchCounts = fetchCounts;
            }

            @Override
            protected Builder self() {
                return this;
            }

            @Override
            protected StubQuery build() {
                return new StubQuery(this);
            }
        }
    }
}
