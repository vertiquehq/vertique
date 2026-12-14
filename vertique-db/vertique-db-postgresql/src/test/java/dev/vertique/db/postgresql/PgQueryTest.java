// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.postgresql;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.db.DbExceptionMapper;
import dev.vertique.db.exception.DataAccessException;
import dev.vertique.db.exception.InvalidDataAccessUsageException;
import dev.vertique.db.query.Condition;
import io.vertx.core.Future;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Verifies PostgreSQL query execution, exception translation and lock handling. */
@ExtendWith(MockitoExtension.class)
class PgQueryTest {

    @Mock
    private SqlClient client;

    @Mock
    private DbExceptionMapper exceptionMapper;

    @Mock
    private PreparedQuery<RowSet<Row>> prepared;

    @Mock
    private RowSet<Row> rows;

    @Mock
    private RowSet<Row> second;

    private PgQuery.Builder<Integer> query(String sql) {
        return PgQuery.<Integer>builder()
                .on(client)
                .exceptionMapper(exceptionMapper)
                .sql(sql);
    }

    @Test
    @DisplayName("Raw, locked and batch calls retain their SQL, bindings, results and failure mapping")
    void preservesRawLockedAndBatchCalls() {
        String sql = "SELECT id FROM t WHERE id = $1 ORDER BY id";
        Tuple params = Tuple.of(7);
        String update = "UPDATE t SET archived = true WHERE id = $1";
        List<Tuple> batch = List.of(Tuple.of(8), Tuple.of(9));
        var failure = new IllegalStateException("driver failure");
        var translated = new DataAccessException("mapped", failure);
        when(client.preparedQuery(sql)).thenReturn(prepared);
        when(client.preparedQuery(sql + " FOR UPDATE")).thenReturn(prepared);
        when(client.preparedQuery(update)).thenReturn(prepared);
        when(prepared.execute(same(params)))
                .thenReturn(Future.succeededFuture(rows))
                .thenReturn(Future.succeededFuture(rows))
                .thenReturn(Future.failedFuture(failure));
        when(prepared.executeBatch(same(batch))).thenReturn(Future.succeededFuture(rows));
        when(rows.rowCount()).thenReturn(2);
        when(exceptionMapper.translate(failure, "Query.rows() failed: " + sql)).thenReturn(translated);

        assertSame(rows, query(sql).params(params).rows().result());
        assertSame(
                rows,
                query(sql)
                        .params(params)
                        .queryClause(PgLockMode.FOR_UPDATE)
                        .rows()
                        .result());
        assertEquals(2, query(update).batch(batch).execute().result());
        assertSame(translated, query(sql).params(params).rows().cause());
        assertEquals(1, params.size());
        assertEquals(7, params.getInteger(0));
    }

    @Test
    @DisplayName("A batch totals all updates while an explicitly omitted filter still rejects batching")
    void reportsTotalsAndRejectsOmittedBatch() {
        String sql = "UPDATE t SET archived = true WHERE id = $1";
        var batch = List.of(Tuple.of(1), Tuple.of(2));
        var filtered = query(sql).batch(batch).where(Condition.omit());

        assertThrows(InvalidDataAccessUsageException.class, filtered::execute);
        verifyNoInteractions(client);

        when(client.preparedQuery(sql)).thenReturn(prepared);
        when(prepared.executeBatch(batch)).thenReturn(Future.succeededFuture(rows));
        when(rows.rowCount()).thenReturn(1);
        when(rows.next()).thenReturn(second);
        when(second.rowCount()).thenReturn(1);
        assertEquals(2, query(sql).batch(batch).execute().result());
    }

    @Test
    @DisplayName("A batch with a query clause fails the future unless filtering requires synchronous rejection")
    void batchClauseFailureTiming() {
        var batch = List.of(Tuple.of(1));
        var filter = Condition.eq("id", 1);
        String sql = "SELECT id FROM t";
        var batchFirst = query(sql).batch(batch).queryClause(PgLockMode.FOR_UPDATE);
        var clauseFirst = query(sql).queryClause(PgLockMode.FOR_UPDATE).batch(batch);

        for (var legacy : List.of(batchFirst, clauseFirst)) {
            Future<Integer> result = legacy.execute();
            assertTrue(result.failed());
            assertInstanceOf(InvalidDataAccessUsageException.class, result.cause());
        }

        var filteredBatchFirst =
                query(sql).batch(batch).queryClause(PgLockMode.FOR_UPDATE).where(filter);
        var filteredClauseFirst =
                query(sql).where(filter).queryClause(PgLockMode.FOR_UPDATE).batch(batch);
        assertThrows(InvalidDataAccessUsageException.class, filteredBatchFirst::execute);
        assertThrows(InvalidDataAccessUsageException.class, filteredClauseFirst::execute);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Only the filtered builder distinguishes quoted lock text from an outer lock")
    void distinguishesQuotedAndOuterLock() {
        String quoted = "SELECT 'FOR UPDATE' FROM t";
        String locked = "SELECT id FROM t FOR UPDATE";
        var filter = Condition.eq("id", 7);

        var filtered = query(quoted).where(filter).build();
        assertTrue(filtered.buildSql().startsWith(quoted));
        assertTrue(filtered.buildSql().contains("\"id\" = $1"));
        assertEquals(7, filtered.params().getInteger(0));
        assertThrows(
                IllegalArgumentException.class,
                () -> query(locked).where(filter).build());
        assertThrows(IllegalArgumentException.class, () -> query(quoted).build());
        assertThrows(IllegalArgumentException.class, () -> query(locked).build());
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("Filtered queries translate driver failures using the configured mapper and submitted SQL")
    void translatesFailureAfterComposition() {
        var failure = new IllegalStateException("driver failure");
        var translated = new DataAccessException("mapped", failure);
        when(client.preparedQuery(anyString())).thenReturn(prepared);
        when(prepared.execute(any(Tuple.class))).thenReturn(Future.failedFuture(failure));
        when(exceptionMapper.translate(same(failure), anyString())).thenReturn(translated);

        var result = query("SELECT id FROM t").where(Condition.eq("id", 7)).rows();

        assertSame(translated, result.cause());
        var sql = ArgumentCaptor.forClass(String.class);
        var params = ArgumentCaptor.forClass(Tuple.class);
        verify(client).preparedQuery(sql.capture());
        verify(prepared).execute(params.capture());
        assertTrue(sql.getValue().contains("\"id\" = $1"));
        assertEquals(1, params.getValue().size());
        assertEquals(7, params.getValue().getInteger(0));
        verify(exceptionMapper).translate(failure, "Query.rows() failed: " + sql.getValue());
    }

    // -- PgLockMode SQL fragments --

    @Test
    void pgLockMode_forUpdate_hasSql() {
        assertEquals("FOR UPDATE", PgLockMode.FOR_UPDATE.sql());
    }

    @Test
    void pgLockMode_forUpdateSkipLocked_hasSql() {
        assertEquals("FOR UPDATE SKIP LOCKED", PgLockMode.FOR_UPDATE_SKIP_LOCKED.sql());
    }

    @Test
    void pgLockMode_forUpdateNowait_hasSql() {
        assertEquals("FOR UPDATE NOWAIT", PgLockMode.FOR_UPDATE_NOWAIT.sql());
    }

    @Test
    void pgLockMode_forShare_hasSql() {
        assertEquals("FOR SHARE", PgLockMode.FOR_SHARE.sql());
    }

    @Test
    void pgLockMode_forKeyShare_hasSql() {
        assertEquals("FOR KEY SHARE", PgLockMode.FOR_KEY_SHARE.sql());
    }

    // -- Inline lock clause validation --

    @ParameterizedTest
    @ValueSource(
            strings = {
                "SELECT * FROM t FOR UPDATE",
                "SELECT * FROM t for update",
                "SELECT * FROM t FOR SHARE",
                "SELECT * FROM t FOR NO KEY UPDATE",
                "SELECT * FROM t FOR KEY SHARE"
            })
    void build_rejectsInlineForLock(String sql) {
        assertThrows(IllegalArgumentException.class, () -> PgQuery.<String>builder()
                .on(client)
                .exceptionMapper(exceptionMapper)
                .sql(sql)
                .build());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM t WHERE status = $1 SKIP LOCKED", "SELECT * FROM t SKIP LOCKED"})
    void build_rejectsInlineSkipLocked(String sql) {
        assertThrows(IllegalArgumentException.class, () -> PgQuery.<String>builder()
                .on(client)
                .exceptionMapper(exceptionMapper)
                .sql(sql)
                .build());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM t NOWAIT", "SELECT * FROM t WHERE id = $1 NOWAIT"})
    void build_rejectsInlineNowait(String sql) {
        assertThrows(IllegalArgumentException.class, () -> PgQuery.<String>builder()
                .on(client)
                .exceptionMapper(exceptionMapper)
                .sql(sql)
                .build());
    }

    @Test
    void build_acceptsNormalSql() {
        assertDoesNotThrow(() -> PgQuery.<String>builder()
                .on(client)
                .exceptionMapper(exceptionMapper)
                .sql("SELECT id, name FROM items WHERE id = $1")
                .build());
    }

    @Test
    void builder_appendsQueryClauseViaBuildSql() {
        var q = PgQuery.<String>builder()
                .on(client)
                .exceptionMapper(exceptionMapper)
                .sql("SELECT * FROM items WHERE id = $1")
                .queryClause(PgLockMode.FOR_UPDATE)
                .build();
        assertEquals("SELECT * FROM items WHERE id = $1 FOR UPDATE", q.buildSql());
    }
}
