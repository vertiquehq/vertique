// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.exception.QueryTimeoutException;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.JobQueueBucket;
import dev.vertique.job.JobQueueSample;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration tests for {@link PgJobQueueProbe} against a real PostgreSQL instance: which rows count as due, how
 * unlisted queues are folded, schema placement, and the transaction-local statement budget.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class PgJobQueueProbeIT {

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("job_queue_probe_test")
            .withMigration("classpath:db/migration/job");

    private static final JobQueueBucket EMPTY = new JobQueueBucket(0, null);

    private final List<Pool> pools = new ArrayList<>();
    private Vertx vertx;
    private Pool pool;
    private Instant base;

    @BeforeEach
    void setUp(Vertx vertx) throws Exception {
        this.vertx = vertx;
        pool = newPool(1, null);
        await(pool.query("TRUNCATE TABLE job_executions CASCADE").execute());
        // Eligibility is judged by the database clock, so the seeded instants are derived from it.
        base = await(pool.query("SELECT now()").execute())
                .iterator()
                .next()
                .getOffsetDateTime(0)
                .toInstant()
                .truncatedTo(ChronoUnit.MILLIS);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (Pool created : pools) {
            await(created.close());
        }
        pools.clear();
    }

    // --- Eligibility ---

    @Test
    @DisplayName("counts enqueued delayed rows that are due, in every scope, and nothing else")
    void countsOnlyDueDelayedRows() throws Exception {
        Instant oldest = base.minusSeconds(90);
        insert("DELAYED", "mail", "ENQUEUED", "tenant-a", oldest, base.minus(Duration.ofDays(400)));
        insert("DELAYED", "mail", "ENQUEUED", "tenant-b", base.minusSeconds(1), base);
        insert("DELAYED", "mail", "ENQUEUED", "default", base.plusSeconds(3600), base);
        insert("DELAYED", "mail", "ENQUEUED", "default", null, base);
        insert("DELAYED", "mail", "PROCESSING", "default", base.minusSeconds(600), base);
        insert("CRON", "mail", "ENQUEUED", "default", base.minusSeconds(600), base);

        JobQueueSample sample = sample(Set.of("mail", "reports"));

        assertEquals(Map.of("mail", new JobQueueBucket(2, oldest), "reports", EMPTY, "other", EMPTY), sample.buckets());
        assertTrue(!sample.asOf().isBefore(oldest.plusSeconds(90)));
    }

    @Test
    @DisplayName("an empty table yields the database timestamp and zero-filled buckets")
    void emptyTable() throws Exception {
        JobQueueSample sample = sample(Set.of("mail"));

        assertEquals(Map.of("mail", EMPTY, "other", EMPTY), sample.buckets());
        assertTrue(Duration.between(base, sample.asOf()).abs().compareTo(Duration.ofMinutes(5)) < 0);
    }

    @Test
    @DisplayName("without named queues everything is counted as other")
    void noNamedQueues() throws Exception {
        insert("DELAYED", "mail", "ENQUEUED", "default", base.minusSeconds(5), base);
        insert("DELAYED", "reports", "ENQUEUED", "default", base.minusSeconds(9), base);

        assertEquals(
                Map.of("other", new JobQueueBucket(2, base.minusSeconds(9))),
                sample(Set.of()).buckets());
    }

    @Test
    @DisplayName("queue names match exactly and a queue literally called other joins the overflow bucket")
    void exactNamesAndLiteralOther() throws Exception {
        insert("DELAYED", "mail", "ENQUEUED", "default", base.minusSeconds(5), base);
        insert("DELAYED", "Mail", "ENQUEUED", "default", base.minusSeconds(7), base);
        insert("DELAYED", "other", "ENQUEUED", "default", base.minusSeconds(11), base);

        assertEquals(
                Map.of(
                        "mail",
                        new JobQueueBucket(1, base.minusSeconds(5)),
                        "other",
                        new JobQueueBucket(2, base.minusSeconds(11))),
                sample(Set.of("mail")).buckets());
    }

    @Test
    @DisplayName("invalid names fail the read without touching the database")
    void invalidNames() {
        List<String> statements = new CopyOnWriteArrayList<>();
        PgJobQueueProbe probe = probe(recording(pool, statements), DbSchemas.empty());

        ExecutionException failure = assertThrows(ExecutionException.class, () -> await(probe.sample(Set.of("other"))));

        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        assertEquals(List.of(), statements);
    }

    // --- Statement shape and placement ---

    @Test
    @DisplayName("one aggregate over the mapped schema serves all buckets, however many queues exist")
    void oneAggregateInTheMappedSchema() throws Exception {
        await(pool.query("DROP SCHEMA IF EXISTS probe_jobs CASCADE").execute());
        await(pool.query("CREATE SCHEMA probe_jobs").execute());
        await(pool.query("CREATE TABLE probe_jobs.job_executions (LIKE public.job_executions INCLUDING ALL)")
                .execute());
        try {
            // Decoy rows in the default schema must not contribute.
            insert("DELAYED", "mail", "ENQUEUED", "default", base.minusSeconds(9999), base);
            await(pool.preparedQuery("INSERT INTO probe_jobs.job_executions(job_id, job_type, handler, queue, state,"
                            + " scheduled_at) SELECT 'bulk-' || g, 'DELAYED', 'h', 'tenant-' || g, 'ENQUEUED', $1"
                            + " FROM generate_series(1, 500) g")
                    .execute(Tuple.of(at(base.minusSeconds(3)))));
            await(pool.query("INSERT INTO probe_jobs.job_executions(job_id, job_type, handler, queue, state,"
                            + " scheduled_at) SELECT 'done-' || g, 'DELAYED', 'h', 'mail', 'SUCCEEDED', NOW()"
                            + " FROM generate_series(1, 5000) g")
                    .execute());
            await(pool.preparedQuery("INSERT INTO probe_jobs.job_executions(job_id, job_type, handler, queue, state,"
                            + " scheduled_at) VALUES ('m', 'DELAYED', 'h', 'mail', 'ENQUEUED', $1),"
                            + " ('r', 'DELAYED', 'h', 'reports', 'ENQUEUED', $1)")
                    .execute(Tuple.of(at(base.minusSeconds(4)))));
            List<String> statements = new CopyOnWriteArrayList<>();
            PgJobQueueProbe probe = probe(
                    recording(pool, statements),
                    new DbSchemas(Map.of(JobMigrationsModule.INSTANCE_NAME, "probe_jobs")));

            JobQueueSample sample = await(probe.sample(Set.of("mail", "reports")));

            assertEquals(
                    Map.of(
                            "mail", new JobQueueBucket(1, base.minusSeconds(4)),
                            "reports", new JobQueueBucket(1, base.minusSeconds(4)),
                            "other", new JobQueueBucket(500, base.minusSeconds(3))),
                    sample.buckets());
            List<String> reads = statements.stream()
                    .filter(sql -> sql.contains("job_executions"))
                    .toList();
            assertEquals(1, reads.size());
            assertTrue(reads.getFirst().contains("\"probe_jobs\".\"job_executions\""));
        } finally {
            await(pool.query("DROP SCHEMA probe_jobs CASCADE").execute());
        }
    }

    @Test
    @DisplayName("the dedicated Dagger module provides this probe with the same placement rules")
    void moduleProvidesTheProbe() {
        assertInstanceOf(
                PgJobQueueProbe.class,
                JobQueueProbePostgresqlModule.jobQueueProbe(pool, new PgDbExceptionMapper(), Optional.empty()));
    }

    // --- Statement budget ---

    @Test
    @DisplayName("an unlimited session is capped at one second inside the transaction only")
    void capsAnUnlimitedSession() throws Exception {
        assertEquals("1s", budgetInsideTransaction(pool));
        assertEquals("0", show(pool));
    }

    @Test
    @DisplayName("a longer deployment limit is lowered to one second")
    void lowersALongerLimit() throws Exception {
        Pool limited = newPool(1, "5s");

        assertEquals("1s", budgetInsideTransaction(limited));
        assertEquals("5s", show(limited));
    }

    @Test
    @DisplayName("a shorter deployment limit is kept")
    void keepsAShorterLimit() throws Exception {
        Pool limited = newPool(1, "200ms");

        assertEquals("200ms", budgetInsideTransaction(limited));
        assertEquals("200ms", show(limited));
    }

    @Test
    @DisplayName("a blocked read is cancelled, releases its connection and a later read succeeds")
    void blockedReadIsCancelled() throws Exception {
        insert("DELAYED", "mail", "ENQUEUED", "default", base.minusSeconds(5), base);
        Pool blockerPool = newPool(1, null);
        SqlConnection blocker = await(blockerPool.getConnection());
        PgJobQueueProbe probe = probe(pool, DbSchemas.empty());
        try {
            await(blocker.query("BEGIN").execute());
            await(blocker.query("LOCK TABLE job_executions IN ACCESS EXCLUSIVE MODE")
                    .execute());

            ExecutionException failure =
                    assertThrows(ExecutionException.class, () -> await(probe.sample(Set.of("mail"))));

            assertInstanceOf(QueryTimeoutException.class, rootTranslated(failure.getCause()));
            // The pool holds a single connection, so this only answers once the read released it.
            assertEquals("0", show(pool));
        } finally {
            await(blocker.query("ROLLBACK").execute());
            await(blocker.close());
        }

        assertEquals(
                1, await(probe.sample(Set.of("mail"))).buckets().get("mail").due());
        assertNull(await(probe.sample(Set.of("mail"))).buckets().get("other").oldestDueAt());
    }

    // --- Helpers ---

    private static Throwable rootTranslated(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    private Pool newPool(int size, String statementTimeout) {
        DbPoolConfig config = db.toPoolConfig();
        PgConnectOptions options = new PgConnectOptions()
                .setHost(config.host())
                .setPort(config.port())
                .setDatabase(config.database())
                .setUser(config.user())
                .setPassword(config.password());
        if (statementTimeout != null) {
            options.addProperty("statement_timeout", statementTimeout);
        }
        Pool created = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(size))
                .connectingTo(options)
                .using(vertx)
                .build();
        pools.add(created);
        return created;
    }

    private static PgJobQueueProbe probe(Pool target, DbSchemas schemas) {
        return new PgJobQueueProbe(target, new PgDbExceptionMapper(), schemas);
    }

    private JobQueueSample sample(Set<String> names) throws Exception {
        return await(probe(pool, DbSchemas.empty()).sample(names));
    }

    private static String budgetInsideTransaction(Pool target) throws Exception {
        return await(target.withTransaction(conn -> conn.query(PgJobQueueProbe.SQL_STATEMENT_BUDGET)
                .execute()
                .compose(ignored -> conn.query("SHOW statement_timeout").execute())
                .map(PgJobQueueProbeIT::first)));
    }

    private static String show(Pool target) throws Exception {
        return await(target.query("SHOW statement_timeout").execute().map(PgJobQueueProbeIT::first));
    }

    private static String first(RowSet<Row> rows) {
        return rows.iterator().next().getString(0);
    }

    private void insert(String type, String queue, String state, String scope, Instant scheduledAt, Instant createdAt)
            throws Exception {
        await(pool.preparedQuery("INSERT INTO job_executions(id, job_id, job_type, handler, queue, state, scope_key,"
                        + " scheduled_at, created_at) VALUES ($1, $2, $3, 'h', $4, $5, $6, $7, $8)")
                .execute(Tuple.from(Arrays.asList(
                        UUID.randomUUID(),
                        "job-" + UUID.randomUUID(),
                        type,
                        queue,
                        state,
                        scope,
                        scheduledAt == null ? null : at(scheduledAt),
                        at(createdAt)))));
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static <T> T await(Future<T> future) throws InterruptedException, ExecutionException, TimeoutException {
        return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    /** Wraps a pool so that every statement text prepared or run inside a transaction is recorded. */
    private static Pool recording(Pool delegate, List<String> statements) {
        return (Pool) Proxy.newProxyInstance(
                Pool.class.getClassLoader(), new Class<?>[] {Pool.class}, (proxy, method, args) -> {
                    if (method.getName().equals("withTransaction") && args.length == 1) {
                        @SuppressWarnings("unchecked")
                        Function<SqlConnection, Future<Object>> work =
                                (Function<SqlConnection, Future<Object>>) args[0];
                        return delegate.withTransaction(conn -> work.apply(recording(conn, statements)));
                    }
                    return invoke(method, delegate, args);
                });
    }

    private static SqlConnection recording(SqlConnection delegate, List<String> statements) {
        return (SqlConnection) Proxy.newProxyInstance(
                SqlConnection.class.getClassLoader(), new Class<?>[] {SqlConnection.class}, (proxy, method, args) -> {
                    boolean statement =
                            method.getName().equals("query") || method.getName().equals("preparedQuery");
                    if (statement && args != null && args[0] instanceof String sql) {
                        statements.add(sql);
                    }
                    return invoke(method, delegate, args);
                });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
