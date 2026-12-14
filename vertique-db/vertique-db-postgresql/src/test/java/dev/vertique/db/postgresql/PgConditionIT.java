// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.postgresql;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.db.SqlRepository;
import dev.vertique.db.exception.InvalidDataAccessUsageException;
import dev.vertique.db.query.Condition;
import dev.vertique.db.query.OrderKey;
import dev.vertique.db.query.PageCursor;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Exercises filtered repository reads, paging and transaction visibility against PostgreSQL. */
@ExtendWith(VertxExtension.class)
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class PgConditionIT {

    private static final PostgresContainer DB = new PostgresContainer().withDatabaseName("conditions");
    private static final String SELECT_IDS = "SELECT id FROM tickets";
    private static Pool pool;
    private static SqlRepository repository;

    @BeforeAll
    static void setUp(Vertx vertx, VertxTestContext ctx) {
        DB.start();
        pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(3))
                .connectingTo(PgConnectOptionsFactory.create(DB.toPoolConfig()))
                .using(vertx)
                .build();
        repository = new PgSqlRepository(pool, new PgDbExceptionMapper());
        pool.query("CREATE TABLE tickets (id integer PRIMARY KEY, status text NOT NULL)")
                .execute()
                .compose(ignored -> pool.query("INSERT INTO tickets VALUES (3, 'OPEN'), (2, 'CLOSED'), (1, 'OPEN')")
                        .execute())
                .onComplete(ctx.succeeding(ignored -> ctx.completeNow()));
    }

    @AfterAll
    static void tearDown() throws Exception {
        try {
            if (pool != null) {
                await(pool.close());
            }
        } finally {
            DB.close();
        }
    }

    @Test
    @DisplayName("The repository filters regular reads, both page types and the offset total")
    void readsThroughAllFactories() throws Exception {
        var open = Condition.eq("status", "OPEN");

        var ids = await(repository
                .<Integer>query(SELECT_IDS)
                .where(open)
                .mapping(row -> row.getInteger("id"))
                .list());
        var keyset = await(repository
                .<Integer>pagedQuery(SELECT_IDS)
                .where(open)
                .mapping(row -> row.getInteger("id"))
                .orderBy("id")
                .uniqueKey("id")
                .pageSize(10)
                .page());
        var offset = await(repository
                .<Integer>offsetPagedQuery(SELECT_IDS)
                .where(open)
                .mapping(row -> row.getInteger("id"))
                .orderBy("id")
                .page(0, 10));

        assertEquals(List.of(1, 3), ids.stream().sorted().toList());
        assertEquals(List.of(1, 3), keyset.items());
        assertEquals(List.of(1, 3), offset.items());
        assertEquals(2L, offset.totalItems());
    }

    @Test
    @DisplayName("A locked read sees its own uncommitted row while a pool read does not")
    void usesSelectedTransactionAndLock() throws Exception {
        var pending = Condition.eq("status", "PENDING");
        // Ask PostgreSQL for the statement it received, including the final lock clause.
        String sql = "SELECT id, current_query() AS statement FROM tickets";

        var reads = await(repository.transaction().execute(connection -> connection
                .query("INSERT INTO tickets VALUES (4, 'PENDING')")
                .execute()
                .compose(ignored -> repository
                        .<LockedRow>query(sql)
                        .on(connection)
                        .where(pending)
                        .queryClause(PgLockMode.FOR_UPDATE)
                        .mapping(row -> new LockedRow(row.getInteger("id"), row.getString("statement")))
                        .one())
                .compose(inside -> repository
                        .<Integer>query(SELECT_IDS)
                        .where(pending)
                        .mapping(row -> row.getInteger("id"))
                        .list()
                        .map(outside -> new Reads(inside.orElseThrow(), outside)))));

        assertEquals(4, reads.inside().id());
        String statement = reads.inside().statement();
        assertTrue(statement.matches("(?is).*\\bWHERE\\b.*\"status\"\\s*=\\s*\\$1\\b.*\\bFOR UPDATE\\s*"), statement);
        assertEquals(List.of(), reads.outside());
    }

    @Test
    @DisplayName("An aliased join keeps the CTE predicate separate and groups the outer disjunction")
    void groupsExistingOrInsideJoinedCte() throws Exception {
        String sql = """
                WITH teams AS (
                    SELECT * FROM (VALUES (1, 'A', 'open'), (2, 'B', 'open'), (3, 'A', 'closed'))
                        AS v(id, team, status)
                    WHERE id > 0
                )
                SELECT t.id, 'WHERE $6' AS "LIMIT" FROM teams t
                JOIN (SELECT id FROM tickets WHERE id <= 3) AS visible ON visible.id = t.id
                /* WHERE $9 */ WHERE team = $1 OR team = $2
                """;
        var calls = new ArrayList<Statement>();

        var rows = await(repository
                .query(sql)
                .on(recordingClient(calls))
                .params(Tuple.of("A", "B"))
                .where(Condition.eq("t.status", "open"))
                .rows());

        var ids = new ArrayList<Integer>();
        rows.forEach(row -> ids.add(row.getInteger("id")));
        assertEquals(List.of(1, 2), ids.stream().sorted().toList());
        assertEquals(1, calls.size());
        assertEquals(List.of("A", "B", "open"), calls.getFirst().values());
        assertTrue(
                calls.getFirst().sql().contains("\"t\".\"status\" = $3"),
                calls.getFirst().sql());
    }

    @Test
    @DisplayName("Mixed ranks page forward and backward with compact cursor binds after the filter")
    void seeksMixedRanksBothWays() throws Exception {
        String sql = """
                SELECT id, rank FROM (VALUES
                    (1, 7, 'A', 'open'), (2, 7, 'A', 'open'), (3, NULL, 'A', 'open'), (4, 8, 'A', 'closed')
                ) AS t(id, rank, team, status) WHERE team = $1
                """;
        var calls = new ArrayList<Statement>();
        var query = repository
                .<Integer>pagedQuery(sql)
                .on(recordingClient(calls))
                .where(Condition.eq("status", "open"))
                .params(Tuple.of("A"))
                .mapping(row -> row.getInteger("id"))
                .orderBy(OrderKey.desc("rank").nullsLast(), OrderKey.asc("id"))
                .uniqueKey("id")
                .pageSize(1);

        var first = await(query.page());
        var second = await(query.page(PageCursor.fromToken(first.nextCursorToken())));
        var third = await(query.page(PageCursor.fromToken(second.nextCursorToken())));
        var backToSecond = await(query.page(PageCursor.fromToken(third.previousCursorToken())));
        var backToFirst = await(query.page(PageCursor.fromToken(backToSecond.previousCursorToken())));

        assertEquals(List.of(1), first.items());
        assertEquals(List.of(2), second.items());
        assertEquals(List.of(3), third.items());
        assertNull(third.nextCursorToken());
        assertEquals(List.of(2), backToSecond.items());
        assertEquals(List.of(1), backToFirst.items());
        assertNull(backToFirst.previousCursorToken());
        assertEquals(
                List.of(
                        List.of("A", "open"),
                        List.of("A", "open", 7, 1),
                        List.of("A", "open", 7, 2),
                        List.of("A", "open", 3),
                        List.of("A", "open", 7, 2)),
                calls.stream().map(Statement::values).toList());
        assertTrue(calls.get(1).sql().contains("\"rank\" < $3"), calls.get(1).sql());
        assertTrue(calls.get(1).sql().contains("\"id\" > $4"), calls.get(1).sql());
        assertTrue(calls.get(3).sql().contains("\"id\" < $3"), calls.get(3).sql());
        assertFalse(calls.get(3).sql().contains("$4"));
    }

    @Test
    @DisplayName("Offset count and data use the same filtered SQL and bindings before paging")
    void sharesCountAndDataBase() throws Exception {
        String sql = """
                SELECT id FROM (VALUES
                    (1, 'A', 'open'), (2, 'B', 'open'), (3, 'A', 'open'),
                    (4, 'A', 'closed'), (5, 'A', 'open')
                ) AS t(id, team, status) WHERE team = $1
                """;
        var calls = new ArrayList<Statement>();

        var page = await(repository
                .<Integer>offsetPagedQuery(sql)
                .on(recordingClient(calls))
                .params(Tuple.of("A"))
                .where(Condition.eq("status", "open"))
                .mapping(row -> row.getInteger("id"))
                .orderBy("id")
                .page(1, 2));

        assertEquals(List.of(5), page.items());
        assertEquals(3L, page.totalItems());
        assertEquals(2, calls.size());
        var count = calls.stream()
                .filter(call -> call.sql().startsWith("SELECT COUNT("))
                .findFirst()
                .orElseThrow();
        var data = calls.stream()
                .filter(call -> call.sql().contains(" ORDER BY "))
                .findFirst()
                .orElseThrow();
        assertEquals(List.of("A", "open"), data.values());
        assertEquals(data.values(), count.values());
        String base = data.sql().substring(0, data.sql().indexOf(" ORDER BY "));
        assertTrue(base.contains("\"status\" = $2"), base);
        assertEquals("SELECT COUNT(*) FROM (" + base + ") _cnt", count.sql());
        assertTrue(data.sql().endsWith("LIMIT 2 OFFSET 2"), data.sql());
    }

    @Test
    @DisplayName("Repeated where calls conjoin the team alternatives with the priority bound")
    void composesAlternativesAndBound() throws Exception {
        String sql = """
                SELECT id FROM (VALUES (1, 'A', 1), (2, 'B', 2), (3, 'A', 4), (4, 'C', 1))
                    AS t(id, team, priority)
                """;
        var calls = new ArrayList<Statement>();
        Condition[] teams = {Condition.eq("team", "A"), Condition.eqIfPresent("team", "B")};
        var alternatives = Condition.or(teams);
        teams[0] = Condition.eq("team", "C");

        var rows = await(repository
                .query(sql)
                .on(recordingClient(calls))
                .where(alternatives)
                .where(Condition.and(Condition.lt("priority", 3), Condition.eqIfPresent("id", null)))
                .rows());

        assertEquals(List.of(1, 2), sortedIds(rows));
        assertEquals(1, calls.size());
        assertEquals(List.of("A", "B", 3), calls.getFirst().values());
    }

    @Test
    @DisplayName("A bound SQL null, an absent optional value and IS NULL return distinct rows")
    void distinguishesNullAndOmission() throws Exception {
        String sql = "SELECT id FROM (VALUES (1, NULL), (2, 'Bob')) AS t(id, assignee)";
        var calls = new ArrayList<Statement>();
        var client = recordingClient(calls);

        var required = await(repository
                .query(sql)
                .on(client)
                .where(Condition.eq("assignee", null))
                .rows());
        var optional = await(repository
                .query(sql)
                .on(client)
                .where(Condition.eqIfPresent("assignee", null))
                .rows());
        var isNull = await(repository
                .query(sql)
                .on(client)
                .where(Condition.isNull("assignee"))
                .rows());

        assertEquals(List.of(), sortedIds(required));
        assertEquals(List.of(1, 2), sortedIds(optional));
        assertEquals(List.of(1), sortedIds(isNull));
        assertEquals(3, calls.size());
        assertEquals(1, calls.getFirst().values().size());
        assertNull(calls.getFirst().values().getFirst());
        assertEquals(new Statement(sql, List.of()), calls.get(1));
        assertTrue(
                calls.getLast().sql().contains("\"assignee\" IS NULL"),
                calls.getLast().sql());
        assertEquals(List.of(), calls.getLast().values());
    }

    @Test
    @DisplayName("A missing selection omits the predicate while an empty selection binds an empty varchar array")
    void emptyMembershipMatchesNothing() throws Exception {
        String sql = "SELECT id FROM (VALUES (1, 'east'), (2, 'west')) AS t(id, scope)";
        var calls = new ArrayList<Statement>();
        var client = recordingClient(calls);

        var absent = await(repository
                .query(sql)
                .on(client)
                .where(Condition.inIfPresent("scope", null))
                .rows());
        var empty = await(repository
                .query(sql)
                .on(client)
                .where(Condition.inIfPresent("scope", List.of()))
                .rows());

        assertEquals(List.of(1, 2), sortedIds(absent));
        assertEquals(List.of(), sortedIds(empty));
        assertEquals(2, calls.size());
        assertEquals(new Statement(sql, List.of()), calls.getFirst());
        var bound = calls.getLast();
        assertTrue(bound.sql().contains("\"scope\" = ANY($1::varchar[])"), bound.sql());
        assertEquals(1, bound.values().size());
        assertArrayEquals(
                new String[0], assertInstanceOf(String[].class, bound.values().getFirst()));
    }

    @Test
    @DisplayName("A seek still constrains both arms of the original OR after the filter group disappears")
    void groupsOriginalOrOnOmittedSeek() throws Exception {
        String sql = """
                SELECT id FROM (VALUES (1, 'A'), (2, 'B'), (3, 'C')) AS t(id, team)
                WHERE team = $1 OR team = $2
                """;
        var calls = new ArrayList<Statement>();
        var query = repository
                .<Integer>pagedQuery(sql)
                .on(recordingClient(calls))
                .params(Tuple.of("A", "B"))
                .where(Condition.or(Condition.omit(), Condition.eqIfPresent("id", null)))
                .mapping(row -> row.getInteger("id"))
                .orderBy("id")
                .uniqueKey("id")
                .pageSize(1);

        var first = await(query.page());
        var second = await(query.page(PageCursor.fromToken(first.nextCursorToken())));

        assertEquals(List.of(1), first.items());
        assertEquals(List.of(2), second.items());
        assertNull(second.nextCursorToken());
        assertEquals(2, calls.size());
        assertEquals(List.of("A", "B", 1), calls.getLast().values());
    }

    @Test
    @DisplayName("Both pagers terminate a trailing comment even with no remaining predicates")
    void endsCommentsWhenOmitted() throws Exception {
        await(pool.query("CREATE TABLE t AS SELECT id FROM (VALUES (1), (2)) AS ids(id)")
                .execute());
        String sql = "SELECT id FROM t -- WHERE previous";
        var calls = new ArrayList<Statement>();
        var client = recordingClient(calls);
        var omitted = Condition.omit();

        var keyset = await(repository
                .<Integer>pagedQuery(sql)
                .on(client)
                .where(omitted)
                .mapping(row -> row.getInteger("id"))
                .orderBy("id")
                .uniqueKey("id")
                .page(PageCursor.of(List.of(1), 1, false)));
        var offset = await(repository
                .<Integer>offsetPagedQuery(sql)
                .on(client)
                .where(omitted)
                .mapping(row -> row.getInteger("id"))
                .orderBy("id")
                .page(1, 1));

        assertEquals(List.of(2), keyset.items());
        assertEquals(List.of(2), offset.items());
        assertEquals(2L, offset.totalItems());
        assertEquals(3, calls.size());
        var seek = calls.getFirst();
        assertTrue(seek.sql().matches("(?is).*-- WHERE previous\\h*\\R\\s*WHERE\\b.*"), seek.sql());
        assertEquals(List.of(1), seek.values());
        assertEquals(List.of(), calls.get(1).values());
        assertEquals(List.of(), calls.get(2).values());
    }

    @Test
    @DisplayName("The optional inclusive lower bound precedes the strict upper bound when present")
    void includesPresentLowerBound() throws Exception {
        String sql = "SELECT score AS id FROM (VALUES (9), (10), (11)) AS t(score)";
        var calls = new ArrayList<Statement>();
        var client = recordingClient(calls);
        var upper = Condition.ltIfPresent("score", 11);

        var bounded = await(repository
                .query(sql)
                .on(client)
                .where(Condition.gteIfPresent("score", 10), upper)
                .rows());
        var unbounded = await(repository
                .query(sql)
                .on(client)
                .where(Condition.gteIfPresent("score", null), upper)
                .rows());

        assertEquals(List.of(10), sortedIds(bounded));
        assertEquals(List.of(9, 10), sortedIds(unbounded));
        assertEquals(2, calls.size());
        assertEquals(List.of(10, 11), calls.getFirst().values());
        assertEquals(List.of(11), calls.getLast().values());
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.gteIfPresent("t..score", null));
    }

    @Test
    @DisplayName("An embedded OR remains grouped before the JSON field and both values are bound")
    void composesTypedJsonPredicate() throws Exception {
        String base = """
                SELECT id FROM (VALUES
                    (1, 7, 1, 0, '{"priority":"high"}'::jsonb),
                    (2, 7, 0, 2, '{"priority":"high"}'::jsonb),
                    (3, 7, 1, 0, '{"priority":"low"}'::jsonb),
                    (4, 7, 0, 0, '{"priority":"high"}'::jsonb),
                    (5, 8, 1, 0, '{"priority":"high"}'::jsonb)
                ) AS t(id, tenant, owner, delegate, metadata) WHERE tenant = $1
                """;
        var principals = Condition.or(Condition.eq("owner", 1), Condition.eq("delegate", 2));
        var predicate = Condition.sql(
                "{0} AND {1} ->> {2} = {3}", principals, Condition.identifier("t.metadata"), "priority", "high");
        var calls = new ArrayList<Statement>();

        var rows = await(repository
                .query(base)
                .on(recordingClient(calls))
                .params(Tuple.of(7))
                .where(predicate)
                .rows());

        assertEquals(List.of(1, 2), sortedIds(rows));
        assertEquals(1, calls.size());
        var call = calls.getFirst();
        assertEquals(List.of(7, 1, 2, "priority", "high"), call.values());
        assertTrue(call.sql().contains("\"t\".\"metadata\" ->> $4 = $5"), call.sql());
    }

    @Test
    @DisplayName("Commented limits and dollar-quoted parentheses do not hide the next page")
    void pagesAcrossProtectedTemplateText() throws Exception {
        String sql = "SELECT id FROM (VALUES (1), (2)) AS t(id)";
        var filter = Condition.sql("id > {0} /* LIMIT */ AND $q$ ( $q$ = $q$ ( $q$", 0);
        var calls = new ArrayList<Statement>();
        var client = recordingClient(calls);

        var keyset = await(repository
                .<Integer>pagedQuery(sql)
                .on(client)
                .where(filter)
                .mapping(row -> row.getInteger("id"))
                .orderBy("id")
                .uniqueKey("id")
                .page(PageCursor.of(List.of(1), 1, false)));
        var offset = await(repository
                .<Integer>offsetPagedQuery(sql)
                .on(client)
                .where(filter)
                .mapping(row -> row.getInteger("id"))
                .orderBy("id")
                .page(1, 1));

        assertEquals(List.of(2), keyset.items());
        assertEquals(List.of(2), offset.items());
        assertEquals(2L, offset.totalItems());
        assertEquals(3, calls.size());
        var seek = calls.getFirst();
        assertTrue(seek.sql().contains("id > $1 /* LIMIT */ AND $q$ ( $q$ = $q$ ( $q$"), seek.sql());
        assertTrue(seek.sql().contains(" AND (\"id\") > ($2)"), seek.sql());
        assertEquals(List.of(0, 1), seek.values());
        assertEquals(List.of(0), calls.get(1).values());
        assertEquals(List.of(0), calls.get(2).values());
    }

    private static List<Integer> sortedIds(RowSet<Row> rows) {
        var ids = new ArrayList<Integer>();
        rows.forEach(row -> ids.add(row.getInteger("id")));
        return ids.stream().sorted().toList();
    }

    private record Statement(String sql, List<Object> values) {}

    /** Snapshot each binding at execution and submit that exact SQL and tuple to PostgreSQL. */
    @SuppressWarnings("unchecked")
    private static SqlClient recordingClient(List<Statement> calls) {
        var client = mock(SqlClient.class);
        when(client.preparedQuery(anyString())).thenAnswer(preparation -> {
            String sql = preparation.getArgument(0);
            PreparedQuery<RowSet<Row>> prepared = mock(PreparedQuery.class);
            when(prepared.execute(any(Tuple.class))).thenAnswer(execution -> {
                Tuple tuple = execution.getArgument(0);
                var values = IntStream.range(0, tuple.size())
                        .mapToObj(tuple::getValue)
                        .toList();
                calls.add(new Statement(sql, values));
                return pool.preparedQuery(sql).execute(tuple);
            });
            return prepared;
        });
        return client;
    }

    private record LockedRow(int id, String statement) {}

    private record Reads(LockedRow inside, List<Integer> outside) {}

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
