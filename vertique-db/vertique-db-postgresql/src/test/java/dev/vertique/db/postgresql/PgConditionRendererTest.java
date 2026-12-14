// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.postgresql;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.db.exception.InvalidDataAccessUsageException;
import dev.vertique.db.query.Condition;
import dev.vertique.db.query.PageCursor;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowIterator;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.logging.StreamHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Verifies PostgreSQL composition at the SQL client boundary of the public builders. */
@ExtendWith(MockitoExtension.class)
class PgConditionRendererTest {
    @Mock
    private Pool client;

    @Mock
    private PreparedQuery<RowSet<Row>> prepared;

    @Mock
    private RowSet<Row> rows;

    private PgSqlRepository repository;

    @BeforeEach
    void setUp() {
        repository = new PgSqlRepository(client, new PgDbExceptionMapper());
    }

    @Test
    @DisplayName("Reusing a builder after a line comment keeps the filter live and the caller's tuple intact")
    void rebuildsFromFinalTuple() {
        stubSuccessfulRead();
        Tuple base = Tuple.of("A");
        var query = repository
                .query("SELECT id FROM t WHERE team = $1 -- team")
                .params(base)
                .where(Condition.eq("status", "open"));

        assertSame(rows, query.rows().result());
        assertSame(rows, query.params(base).rows().result());

        var sql = ArgumentCaptor.forClass(String.class);
        var params = ArgumentCaptor.forClass(Tuple.class);
        verify(client, times(2)).preparedQuery(sql.capture());
        verify(prepared, times(2)).execute(params.capture());
        assertEquals(sql.getAllValues().getFirst(), sql.getAllValues().getLast());
        String statement = sql.getValue();
        assertTrue(
                statement.matches(
                        "(?is).*WHERE\\s*\\(\\s*team = \\$1 -- team\\h*\\R\\s*\\)\\s*AND\\s*\\(*\\s*\"status\"\\s*=\\s*\\$2\\s*\\)*\\s*"),
                statement);
        assertNotSame(params.getAllValues().getFirst(), params.getAllValues().getLast());
        for (Tuple tuple : params.getAllValues()) {
            assertEquals(2, tuple.size());
            assertEquals("A", tuple.getString(0));
            assertEquals("open", tuple.getString(1));
        }
        assertEquals(1, base.size());
        assertEquals("A", base.getString(0));
    }

    @Test
    @DisplayName("Unsupported outer statements and paging clauses fail synchronously before client access")
    void rejectsUnsupportedOuterShapes() {
        var filter = Condition.eq("id", 1);
        for (String sql : List.of(
                "DELETE FROM t",
                "SELECT id INTO other FROM t",
                "WITH moved AS (DELETE FROM t RETURNING id) SELECT id FROM moved",
                "WITH added AS (INSERT INTO t VALUES (1) RETURNING id) SELECT id FROM added",
                "WITH changed AS (UPDATE t SET id = 2 RETURNING id) SELECT id FROM changed",
                "SELECT id FROM t ORDER BY id",
                "SELECT id FROM t ORDER /* split */ BY id",
                "SELECT id FROM t GROUP /* split */ BY id",
                "SELECT count(*) FROM t HAVING count(*) > 0",
                "SELECT id FROM t WINDOW w AS (ORDER BY id)",
                "SELECT id FROM t LIMIT 1",
                "SELECT id FROM t OFFSET 2",
                "SELECT id FROM t FETCH FIRST ROW ONLY",
                "SELECT id FROM t UNION ALL SELECT id FROM u",
                "SELECT id FROM t INTERSECT SELECT id FROM u",
                "SELECT id FROM t EXCEPT SELECT id FROM u",
                "SELECT 1.;",
                "SELECT 1. LIMIT 1",
                "SELECT id FROM t;",
                "SELECT id FROM t; SELECT id FROM u",
                "SELECT id FROM (SELECT id FROM t",
                "SELECT id FROM t)",
                "SELECT 'unclosed FROM t",
                "SELECT \"unclosed FROM t",
                "SELECT id FROM t /* unclosed",
                "SELECT $q$unclosed FROM t")) {
            var query = repository.query(sql).where(filter);
            assertThrows(InvalidDataAccessUsageException.class, query::rows, sql);
        }
        for (String suffix : List.of(
                "ORDER BY id", "ORDER -- split\nBY id", "LIMIT 1", "OFFSET 1", "FOR UPDATE", "FOR /* split */ SHARE")) {
            String sql = "SELECT id FROM t " + suffix;
            var keyset = repository
                    .<Integer>pagedQuery(sql)
                    .mapping(row -> row.getInteger(0))
                    .orderBy("id")
                    .where(filter);
            var offset = repository
                    .<Integer>offsetPagedQuery(sql)
                    .mapping(row -> row.getInteger(0))
                    .orderBy("id")
                    .where(filter);
            assertThrows(IllegalArgumentException.class, keyset::page, sql);
            assertThrows(IllegalArgumentException.class, () -> offset.page(0), sql);
        }
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("A CTE that starts with another WITH still rejects a modifying command before client access")
    void rejectsUpdateAfterNestedWith() {
        String sql = """
                WITH changed AS (
                    WITH ids AS (SELECT 1 AS id)
                    UPDATE t SET n = 1 FROM ids WHERE t.id = ids.id RETURNING t.id
                ) SELECT id FROM changed
                """;
        var query = repository.query(sql).where(Condition.eq("id", 1));

        assertThrows(InvalidDataAccessUsageException.class, query::rows);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("A nested WITH may select rows with a lock inside the CTE")
    void acceptsLockedSelectAfterNestedWith() {
        stubSuccessfulRead();
        String sql = """
                WITH selected AS (
                    WITH ids AS (SELECT 1 AS id)
                    SELECT t.id FROM t JOIN ids ON t.id = ids.id FOR UPDATE OF t
                ) SELECT id FROM selected""";

        var result = repository.query(sql).where(Condition.eq("id", 1)).rows();

        assertSame(rows, result.result());
        verify(client).preparedQuery(sql + " WHERE \"id\" = $1");
    }

    @Test
    @DisplayName("Keyword labels and qualified names leave the outer filter after FROM on all three builders")
    void distinguishesKeywordLabelsFromClauses() {
        var filter = Condition.eq("id", 1);
        for (String base : List.of(
                "SELECT id, id AS nowait, id AS where, id AS limit FROM tickets",
                "SELECT id, id AS where FROM tickets",
                "SELECT id, id AS limit FROM tickets",
                "SELECT t.id, t.where FROM (SELECT id, id AS where FROM tickets) t")) {
            var regular = PgQuery.builder()
                    .on(client)
                    .exceptionMapper(repository.exceptionMapper())
                    .sql(base)
                    .where(filter)
                    .build();
            var keyset = PgPagedQuery.<Integer>builder()
                    .on(client)
                    .exceptionMapper(repository.exceptionMapper())
                    .sql(base)
                    .where(filter)
                    .mapping(row -> row.getInteger("id"))
                    .orderBy("id")
                    .uniqueKey("id")
                    .build();
            var offset = PgOffsetPagedQuery.<Integer>builder()
                    .on(client)
                    .exceptionMapper(repository.exceptionMapper())
                    .sql(base)
                    .where(filter)
                    .mapping(row -> row.getInteger("id"))
                    .orderBy("id")
                    .build();

            String expected = base + " WHERE \"id\" = $1";
            assertEquals(expected, regular.sql());
            assertEquals(expected, keyset.sql());
            assertEquals(expected, offset.sql());
        }
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("A boolean column named nowait remains part of the original predicate")
    void acceptsNowaitAsBooleanColumn() {
        stubSuccessfulRead();
        String base = "SELECT id FROM (VALUES (1, TRUE)) t(id, nowait) WHERE nowait";

        var result = repository.query(base).where(Condition.eq("id", 1)).rows();

        assertSame(rows, result.result());
        var sql = ArgumentCaptor.forClass(String.class);
        verify(client).preparedQuery(sql.capture());
        assertTrue(sql.getValue().matches(".* WHERE\\s*\\(\\s*nowait\\s*\\) AND \\(\"id\" = \\$1\\)"), sql.getValue());
    }

    @Test
    @DisplayName("A bare table alias named nowait leaves room for a new WHERE")
    void acceptsNowaitAsBareAlias() {
        stubSuccessfulRead();
        String base = "SELECT id FROM tickets nowait";

        var result = repository.query(base).where(Condition.eq("id", 1)).rows();

        assertSame(rows, result.result());
        verify(client).preparedQuery(base + " WHERE \"id\" = $1");
    }

    @Test
    @DisplayName("Actual outer row locks are rejected even across comments or with wait policies")
    void rejectsOuterLocksWithWaitPoliciesAndComments() {
        for (String lock :
                List.of("FOR UPDATE NOWAIT", "FOR KEY SHARE SKIP LOCKED", "FOR /* mode */ NO KEY -- lock\nUPDATE")) {
            var query = repository.query("SELECT id FROM tickets " + lock).where(Condition.eq("id", 1));
            assertThrows(IllegalArgumentException.class, query::rows, lock);
        }
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("An AS label named as does not hide the following outer WHERE")
    void groupsExistingWhereAfterAsLabel() {
        var query = PgQuery.builder()
                .on(client)
                .exceptionMapper(repository.exceptionMapper())
                .sql("SELECT 1 AS as WHERE true")
                .where(Condition.sql("1 = {0}", 1))
                .build();

        assertTrue(
                query.sql().matches("SELECT 1 AS as WHERE\\s*\\(\\s*true\\s*\\)\\s+AND\\s+\\(+1 = \\$1\\)+"),
                query.sql());
        assertEquals(1, query.params().size());
        assertEquals(1, query.params().getValue(0));
    }

    @Test
    @DisplayName("Both setter orders reject a missing base position and a batch before execution")
    void rejectsConflictingBindings() {
        String mismatched = "SELECT id FROM t WHERE team = $2";
        String plain = "SELECT id FROM t";
        var filter = Condition.eq("status", "open");
        Tuple params = Tuple.of("A");
        var batch = List.of(params);

        var paramsFirst = repository.query(mismatched).params(params).where(filter);
        var paramsLast = repository.query(mismatched).where(filter).params(params);
        var batchFirst = repository.query(plain).batch(batch).where(filter);
        var batchLast = repository.query(plain).where(filter).batch(batch);

        assertThrows(InvalidDataAccessUsageException.class, paramsFirst::rows);
        assertThrows(InvalidDataAccessUsageException.class, paramsLast::rows);
        assertThrows(InvalidDataAccessUsageException.class, batchFirst::execute);
        assertThrows(InvalidDataAccessUsageException.class, batchLast::execute);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Numbering counts repeated positions once, including binds inside a CTE, and rejects gaps or overflow")
    void checksRepeatedGappedAndOverflowPositions() {
        var filter = Condition.eq("status", "open");
        for (String predicate : List.of(
                "id = $0",
                "id = $1",
                "id = $1 OR id = $3",
                "id = $2147483648",
                "id = $9999999999999999999999",
                "id = $1 AND '$2' <> ''")) {
            var query = repository
                    .query("SELECT id FROM t WHERE " + predicate)
                    .params(Tuple.of(1, 2))
                    .where(filter);
            assertThrows(InvalidDataAccessUsageException.class, query::rows, predicate);
        }
        verifyNoInteractions(client);

        stubSuccessfulRead();
        String cte = "WITH c AS (SELECT id, team, status FROM t WHERE id > $1 ORDER BY id LIMIT 10)";
        String repeated = "team = $2 OR team = $2";
        var query = repository
                .query(cte + " SELECT id FROM c WHERE " + repeated)
                .where(filter)
                .params(Tuple.of(7, "A"));
        assertSame(rows, query.rows().result());

        var sql = ArgumentCaptor.forClass(String.class);
        var params = ArgumentCaptor.forClass(Tuple.class);
        verify(client).preparedQuery(sql.capture());
        verify(prepared).execute(params.capture());
        assertTrue(sql.getValue().contains(cte), sql.getValue());
        assertTrue(sql.getValue().contains(repeated), sql.getValue());
        assertTrue(sql.getValue().contains("\"status\" = $3"), sql.getValue());
        assertEquals(3, params.getValue().size());
        assertEquals(7, params.getValue().getInteger(0));
        assertEquals("A", params.getValue().getString(1));
        assertEquals("open", params.getValue().getString(2));
    }

    @Test
    @DisplayName("AND and OR containing only absent filters leave the query and bindings untouched")
    void omitsAbsentGroups() {
        stubSuccessfulRead();
        String base = "SELECT id FROM t";
        var all = Condition.and(Condition.eqIfPresent("team", null), Condition.ltIfPresent("score", null));
        var any = Condition.or(Condition.gteIfPresent("score", null), Condition.inIfPresent("scope", null));

        var result = repository.query(base).where(all, any).rows();

        assertSame(rows, result.result());
        verify(client).preparedQuery(base);
        var params = ArgumentCaptor.forClass(Tuple.class);
        verify(prepared).execute(params.capture());
        assertEquals(0, params.getValue().size());
    }

    @Test
    @DisplayName("Membership snapshots one scalar or one varchar array in selection order")
    void snapshotsScalarAndArrayMembership() {
        stubSuccessfulRead();
        var selected = new ArrayList<>(List.of("east"));
        var one = Condition.in("scope", selected);
        selected.add("west");
        var several = Condition.in("scope", selected);
        selected.clear();
        String base = "SELECT id FROM t";

        assertSame(rows, repository.query(base).where(one).rows().result());
        assertSame(rows, repository.query(base).where(several).rows().result());

        var sql = ArgumentCaptor.forClass(String.class);
        var params = ArgumentCaptor.forClass(Tuple.class);
        verify(client, times(2)).preparedQuery(sql.capture());
        verify(prepared, times(2)).execute(params.capture());
        var scalar = params.getAllValues().getFirst();
        assertTrue(
                sql.getAllValues().getFirst().contains("\"scope\" = $1"),
                sql.getAllValues().getFirst());
        assertEquals(1, scalar.size());
        assertEquals("east", scalar.getValue(0));
        var array = params.getAllValues().getLast();
        assertTrue(sql.getValue().contains("\"scope\" = ANY($1::varchar[])"), sql.getValue());
        assertEquals(1, array.size());
        assertArrayEquals(new String[] {"east", "west"}, assertInstanceOf(String[].class, array.getValue(0)));
    }

    @Test
    @DisplayName("Reordered and repeated slots snapshot their arguments and bind once per occurrence")
    void bindsInOccurrenceOrder() {
        Object[] arguments = {"x", "y"};
        var reordered = Condition.sql("a = {1} OR b = {0} OR c = {1}", arguments);
        arguments[1] = "changed";

        var query = PgQuery.builder()
                .on(client)
                .exceptionMapper(repository.exceptionMapper())
                .sql("SELECT id FROM t WHERE tenant = $1")
                .params(Tuple.of(7))
                .where(reordered)
                .build();

        assertTrue(query.sql().contains("a = $2 OR b = $3 OR c = $4"), query.sql());
        assertFalse(query.sql().contains("x"));
        assertFalse(query.sql().contains("y"));
        assertEquals(4, query.params().size());
        assertEquals(7, query.params().getValue(0));
        assertEquals("y", query.params().getValue(1));
        assertEquals("x", query.params().getValue(2));
        assertEquals("y", query.params().getValue(3));

        String[] tags = {"first", "second"};
        var array = Condition.sql("tags = {0}", (Object) tags);
        tags[0] = "changed";
        var typed = PgQuery.builder()
                .on(client)
                .exceptionMapper(repository.exceptionMapper())
                .sql("SELECT id FROM t")
                .where(array, Condition.sql("v IS NOT DISTINCT FROM {0}", (Object) null))
                .build();
        assertEquals(2, typed.params().size());
        assertArrayEquals(
                new String[] {"first", "second"},
                assertInstanceOf(String[].class, typed.params().getValue(0)));
        assertNull(typed.params().getValue(1));
        assertTrue(typed.sql().contains("tags = $1"), typed.sql());
        assertTrue(typed.sql().contains("v IS NOT DISTINCT FROM $2"), typed.sql());
    }

    @Test
    @DisplayName("Only executable slots bind and a trailing line comment cannot swallow the next filter")
    void preservesProtectedSlots() {
        String protectedText = """
                 AND 'it''s {9}' = "{9}""name" AND E'\\'{9}' = $tag$ {9} $tag$
                 AND $$ {9} $$ <> '$1; {9}' /* {9} /* {9} */ {9} */
                 -- {9}
                """.stripTrailing();
        String template = "jsonb_exists(t.doc, {0}) AND t.doc ? {1}" + protectedText;

        var query = PgQuery.builder()
                .on(client)
                .exceptionMapper(repository.exceptionMapper())
                .sql("SELECT id FROM t")
                .where(Condition.sql(template, "a", "b"))
                .where(Condition.eq("id", 7))
                .build();

        assertTrue(query.sql().contains("jsonb_exists(t.doc, $1) AND t.doc ? $2" + protectedText), query.sql());
        assertTrue(query.sql().matches("(?s).*-- \\{9\\}\\h*\\R\\s*\\)*\\s*AND\\s+\"id\" = \\$3.*"), query.sql());
        assertEquals(3, query.params().size());
        assertEquals("a", query.params().getValue(0));
        assertEquals("b", query.params().getValue(1));
        assertEquals(7, query.params().getValue(2));
    }

    @Test
    @DisplayName("Each nested occurrence binds independently before the keyset seek")
    @SuppressWarnings("unchecked")
    void repeatsNestedSlotsBeforeSeek() {
        stubSuccessfulRead();
        when(rows.iterator()).thenReturn(mock(RowIterator.class));
        var owner = Condition.eq("owner", 9);
        var repeated = Condition.sql("{0} OR NOT {0}", owner);

        var page = repository
                .<Integer>pagedQuery("SELECT id FROM t WHERE tenant = $1")
                .params(Tuple.of(7))
                .where(repeated)
                .mapping(row -> row.getInteger(0))
                .orderBy("id")
                .uniqueKey("id")
                .page(PageCursor.of(List.of(23), 1, false));

        assertTrue(page.succeeded());
        var sql = ArgumentCaptor.forClass(String.class);
        var params = ArgumentCaptor.forClass(Tuple.class);
        verify(client).preparedQuery(sql.capture());
        verify(prepared).execute(params.capture());
        assertTrue(sql.getValue().contains("(\"owner\" = $2) OR NOT (\"owner\" = $3)"), sql.getValue());
        assertTrue(sql.getValue().contains(" AND (\"id\") > ($4)"), sql.getValue());
        assertEquals(4, params.getValue().size());
        assertEquals(7, params.getValue().getValue(0));
        assertEquals(9, params.getValue().getValue(1));
        assertEquals(9, params.getValue().getValue(2));
        assertEquals(23, params.getValue().getValue(3));
    }

    @Test
    @DisplayName("Composed SQL binds caller text and rejection diagnostics omit input markers")
    void keepsDataOutOfSqlAndDiagnostics() {
        var logger = Logger.getLogger("dev.vertique.db");
        var previous = logger.getLevel();
        var logs = new ByteArrayOutputStream();
        var handler = new StreamHandler(logs, new SimpleFormatter());
        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            logger.setLevel(Level.ALL);
            String value = "O'Brien {0}";
            var identifier = Condition.identifier("t.note");
            var filter = Condition.sql("{0} = {1}", identifier, value);
            assertNoInputs(filter.toString());
            assertNoInputs(identifier.toString());

            var malformed = assertThrows(
                    InvalidDataAccessUsageException.class, () -> Condition.sql("templateMarker = {0", "valueMarker"));
            var invalid =
                    assertThrows(InvalidDataAccessUsageException.class, () -> Condition.identifier("t..pathMarker"));
            var mismatch = repository
                    .query("SELECT id FROM baseMarker WHERE id = $2")
                    .params(Tuple.of("tupleMarker"))
                    .where(filter);
            var rejected = assertThrows(InvalidDataAccessUsageException.class, mismatch::rows);
            for (Throwable failure : List.of(malformed, invalid, rejected)) {
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    assertNoInputs(cause.toString());
                }
            }
            verifyNoInteractions(client);

            stubSuccessfulRead();
            assertSame(
                    rows,
                    repository.query("SELECT id FROM t").where(filter).rows().result());
            var sql = ArgumentCaptor.forClass(String.class);
            var params = ArgumentCaptor.forClass(Tuple.class);
            verify(client).preparedQuery(sql.capture());
            verify(prepared).execute(params.capture());
            assertTrue(
                    sql.getValue().matches("SELECT id FROM t WHERE \\(*\"t\"\\.\"note\" = \\$1\\)*"), sql.getValue());
            assertEquals(1, params.getValue().size());
            assertEquals(value, params.getValue().getValue(0));
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previous);
            handler.close();
        }
        assertNoInputs(logs.toString());
    }

    private static void assertNoInputs(String diagnostic) {
        for (String marker : List.of(
                "O'Brien",
                "t.note",
                "\"note\"",
                "{0}",
                "templateMarker",
                "valueMarker",
                "pathMarker",
                "baseMarker",
                "tupleMarker")) {
            assertFalse(diagnostic.contains(marker), "Composition diagnostics must not disclose inputs");
        }
    }

    private void stubSuccessfulRead() {
        when(client.preparedQuery(anyString())).thenReturn(prepared);
        when(prepared.execute(any(Tuple.class))).thenReturn(Future.succeededFuture(rows));
    }
}
