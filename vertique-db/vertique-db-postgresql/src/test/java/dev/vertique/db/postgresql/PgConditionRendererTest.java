// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.postgresql;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.db.exception.InvalidDataAccessUsageException;
import dev.vertique.db.query.Condition;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.List;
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

    private void stubSuccessfulRead() {
        when(client.preparedQuery(anyString())).thenReturn(prepared);
        when(prepared.execute(any(Tuple.class))).thenReturn(Future.succeededFuture(rows));
    }
}
