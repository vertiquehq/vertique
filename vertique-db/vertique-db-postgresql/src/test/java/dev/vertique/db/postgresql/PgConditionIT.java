// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.db.SqlRepository;
import dev.vertique.db.query.Condition;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import java.util.List;
import java.util.concurrent.TimeUnit;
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

    private record LockedRow(int id, String statement) {}

    private record Reads(LockedRow inside, List<Integer> outside) {}

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
