// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/**
 * Integration tests for the node heartbeat that also releases the owners of finished executions, against PostgreSQL,
 * and for the idle-in-transaction limit of the bounded owner transactions.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class PgJobRepositoryOwnerReleaseIT {

    static final PostgresContainer db =
            new PostgresContainer().withDatabaseName("cron_owner_release").withMigration("classpath:db/migration/job");

    private static final String NODE = "node-a";
    private static final String OTHER_NODE = "node-b";
    private static final String JOB = "nightly";
    private static final String OTHER_JOB = "hourly";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    static Pool pool;
    static Context context;
    static PgJobRepository repository;

    @BeforeAll
    static void setUp(Vertx vertx) {
        pool = openPool(vertx, 4, Map.of());
        context = vertx.getOrCreateContext();
        repository = repository(pool, DbSchemas.empty());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (pool != null) {
            await(pool.close());
        }
    }

    @BeforeEach
    void reset() throws Exception {
        execute("TRUNCATE TABLE job_cron_owners, job_server_heartbeats");
    }

    // --- What is released ---

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a finished execution's owner is deleted, whether it is reserved or running")
    void finishedOwnerIsDeleted(boolean reserved) throws Exception {
        UUID finished = own(JOB, NODE, reserved);
        UUID kept = own(OTHER_JOB, NODE, !reserved);

        assertEquals(Optional.of(Set.of(kept)), heartbeat(Map.of(finished, JOB)));

        assertEquals(Set.of(kept), tokens());
    }

    @Test
    @DisplayName("any number of finished executions is released in one call")
    void allFinishedOwnersAreDeleted() throws Exception {
        UUID first = own(JOB, NODE, false);
        UUID second = own(OTHER_JOB, NODE, true);

        assertEquals(Optional.of(Set.of()), heartbeat(Map.of(first, JOB, second, OTHER_JOB)));

        assertEquals(Set.of(), tokens());
    }

    @Test
    @DisplayName("an owner of the same token under another job is kept")
    void wrongJob() throws Exception {
        UUID token = own(JOB, NODE, false);

        assertEquals(Optional.of(Set.of(token)), heartbeat(Map.of(token, OTHER_JOB)));

        assertEquals(Set.of(token), tokens());
    }

    @Test
    @DisplayName("another node's owner is neither deleted nor reported")
    void wrongNode() throws Exception {
        UUID token = own(JOB, OTHER_NODE, false);

        assertEquals(Optional.of(Set.of()), heartbeat(Map.of(token, JOB)));

        assertEquals(Set.of(token), tokens());
    }

    @Test
    @DisplayName("another token of the same job is kept and reported")
    void wrongToken() throws Exception {
        UUID token = own(JOB, NODE, false);

        assertEquals(Optional.of(Set.of(token)), heartbeat(Map.of(UUID.randomUUID(), JOB)));

        assertEquals(Set.of(token), tokens());
    }

    @Test
    @DisplayName("tokens paired with each other's jobs release neither owner")
    void crossedPairs() throws Exception {
        UUID first = own(JOB, NODE, false);
        UUID second = own(OTHER_JOB, NODE, false);

        assertEquals(Optional.of(Set.of(first, second)), heartbeat(Map.of(first, OTHER_JOB, second, JOB)));
    }

    @Test
    @DisplayName("a repeated release of a finished execution does not touch the job's successor")
    void staleRelease() throws Exception {
        UUID old = own(JOB, NODE, false);
        assertEquals(Optional.of(Set.of()), heartbeat(Map.of(old, JOB)));
        UUID successor = own(JOB, NODE, true);

        assertEquals(Optional.of(Set.of(successor)), heartbeat(Map.of(old, JOB)));

        assertEquals(Set.of(successor), tokens());
    }

    @Test
    @DisplayName("an execution that owns nothing is a clean release")
    void absent() throws Exception {
        assertEquals(Optional.of(Set.of()), heartbeat(Map.of(UUID.randomUUID(), JOB)));
    }

    @Test
    @DisplayName("an empty map records the heartbeat and reports the node's reserved and running tokens")
    void emptyMap() throws Exception {
        UUID running = own(JOB, NODE, false);
        UUID reserved = own(OTHER_JOB, NODE, true);
        own("foreign", OTHER_NODE, false);

        assertEquals(Optional.of(Set.of(running, reserved)), heartbeat(Map.of()));

        assertEquals(TIMEOUT.toMillis(), publishedTimeoutMs());
    }

    // --- Locks and connections ---

    @Test
    @DisplayName("a held owner row is skipped without waiting, reported as owned, and released by a later call")
    void heldOwnerIsSkipped() throws Exception {
        UUID held = own(JOB, NODE, false);
        UUID free = own(OTHER_JOB, NODE, false);
        Map<UUID, String> finished = Map.of(held, JOB, free, OTHER_JOB);
        SqlConnection connection = await(pool.getConnection());
        try {
            Transaction transaction = await(connection.begin());
            await(connection
                    .preparedQuery("SELECT 1 FROM job_cron_owners WHERE job_id = $1 FOR UPDATE")
                    .execute(Tuple.of(JOB)));
            try {
                long started = System.nanoTime();
                assertEquals(Optional.of(Set.of(held)), heartbeat(finished));
                assertTrue(System.nanoTime() - started < Duration.ofSeconds(5).toNanos());
            } finally {
                await(transaction.rollback());
            }
        } finally {
            await(connection.close());
        }

        assertEquals(Optional.of(Set.of()), heartbeat(finished));
    }

    @Test
    @DisplayName("the heartbeat and the release complete on a pool of one connection")
    void oneConnection(Vertx vertx) throws Exception {
        UUID token = own(JOB, NODE, false);
        Pool single = openPool(vertx, 1, Map.of());
        try {
            assertEquals(
                    Optional.of(Set.of()),
                    await(repository(single, DbSchemas.empty()).serverHeartbeat(NODE, TIMEOUT, Map.of(token, JOB))));
        } finally {
            await(single.close());
        }
    }

    @ParameterizedTest
    @CsvSource({"SHARE, false", "SHARE, true", "ACCESS EXCLUSIVE, false", "ACCESS EXCLUSIVE, true"})
    @DisplayName("table contention never holds up a heartbeat and a read needs no write lock")
    void tableLock(String mode, boolean release) throws Exception {
        UUID token = own(JOB, NODE, false);
        Map<UUID, String> finished = release ? Map.of(token, JOB) : Map.of();
        SqlConnection holder = await(pool.getConnection());
        try {
            Transaction lock = await(holder.begin());
            try {
                await(holder.query("LOCK TABLE job_cron_owners IN " + mode + " MODE")
                        .execute());
                for (int attempt = 1; attempt <= 4; attempt++) {
                    Duration timeout = TIMEOUT.plusSeconds(attempt);
                    Optional<Set<UUID>> result = repository
                            .serverHeartbeat(NODE, timeout, finished)
                            .toCompletionStage()
                            .toCompletableFuture()
                            .get(3, TimeUnit.SECONDS);
                    assertEquals(timeout.toMillis(), publishedTimeoutMs());
                    assertEquals(
                            !release && mode.equals("SHARE") ? Optional.of(Set.of(token)) : Optional.empty(), result);
                }
            } finally {
                await(lock.rollback());
            }
        } finally {
            await(holder.close());
        }
        assertEquals(Set.of(token), tokens());
        assertEquals(Optional.of(Set.of()), heartbeat(Map.of(token, JOB)));
    }

    // --- Failures ---

    @Test
    @DisplayName("a failed cleanup keeps the committed heartbeat, answers unknown and logs no driver message")
    void cleanupFailure() throws Exception {
        UUID token = own(JOB, NODE, false);
        execute("""
                CREATE FUNCTION reject_owner_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'private detail'; END $$;
                CREATE TRIGGER reject_owner_delete BEFORE DELETE ON job_cron_owners
                    FOR EACH ROW EXECUTE FUNCTION reject_owner_delete()
                """);
        Logger logger = (Logger) LoggerFactory.getLogger(PgJobRepository.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertEquals(Optional.empty(), heartbeat(Map.of(token, JOB)));
        } finally {
            logger.detachAppender(appender);
            execute("DROP FUNCTION reject_owner_delete() CASCADE");
        }

        assertEquals(TIMEOUT.toMillis(), publishedTimeoutMs());
        assertEquals(Set.of(token), tokens());
        List<ILoggingEvent> warnings = appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .toList();
        assertEquals(1, warnings.size());
        assertFalse(warnings.get(0).getFormattedMessage().contains("private detail"));
        assertNull(warnings.get(0).getThrowableProxy());
    }

    @Test
    @DisplayName("a heartbeat that cannot be recorded fails the call and releases nothing")
    void markerFailure() throws Exception {
        UUID token = own(JOB, NODE, false);
        execute("""
                CREATE FUNCTION reject_heartbeat() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'rejected'; END $$;
                CREATE TRIGGER reject_heartbeat BEFORE INSERT ON job_server_heartbeats
                    FOR EACH ROW EXECUTE FUNCTION reject_heartbeat()
                """);
        try {
            assertThrows(ExecutionException.class, () -> heartbeat(Map.of(token, JOB)));
        } finally {
            execute("DROP FUNCTION reject_heartbeat() CASCADE");
        }

        assertEquals(Set.of(token), tokens());
    }

    // --- Placement ---

    @Test
    @DisplayName("the heartbeat and the release use the schema mapped for the job instance")
    void mappedSchema() throws Exception {
        UUID unmapped = own(JOB, NODE, false);
        execute("""
                CREATE SCHEMA mapped_jobs;
                CREATE TABLE mapped_jobs.job_cron_owners (LIKE public.job_cron_owners INCLUDING ALL);
                CREATE TABLE mapped_jobs.job_server_heartbeats (LIKE public.job_server_heartbeats INCLUDING ALL)
                """);
        try {
            UUID finished = UUID.randomUUID();
            UUID kept = UUID.randomUUID();
            await(pool.preparedQuery("INSERT INTO mapped_jobs.job_cron_owners (job_id, execution_id, node_id)"
                            + " VALUES ($1, $2, $5), ($3, $4, $5)")
                    .execute(Tuple.of(JOB, finished, OTHER_JOB, kept, NODE)));
            PgJobRepository mapped = repository(pool, new DbSchemas(Map.of("job", "mapped_jobs")));

            assertEquals(
                    Optional.of(Set.of(kept)), await(mapped.serverHeartbeat(NODE, TIMEOUT, Map.of(finished, JOB))));

            assertEquals(Set.of(unmapped), tokens());
            assertEquals(
                    Long.valueOf(1),
                    await(pool.query("SELECT COUNT(*) FROM mapped_jobs.job_server_heartbeats")
                            .execute()
                            .map(rows -> rows.iterator().next().getLong(0))));
            assertEquals(
                    Long.valueOf(0),
                    await(pool.query("SELECT COUNT(*) FROM public.job_server_heartbeats")
                            .execute()
                            .map(rows -> rows.iterator().next().getLong(0))));
        } finally {
            execute("DROP SCHEMA mapped_jobs CASCADE");
        }
    }

    // --- The bounded owner transactions ---

    @ParameterizedTest
    @CsvSource({"0, 10s", "1min, 10s", "3s, 3s"})
    @DisplayName("an owner transaction is limited to 10 s idle, and keeps a shorter server limit")
    void idleInTransactionLimit(String serverLimit, String expected, Vertx vertx) throws Exception {
        UUID token = own(JOB, NODE, false);
        execute("""
                CREATE TABLE observed_idle_limit (value TEXT);
                CREATE FUNCTION observe_idle_limit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO observed_idle_limit VALUES (current_setting('idle_in_transaction_session_timeout'));
                    RETURN OLD;
                END $$;
                CREATE TRIGGER observe_idle_limit BEFORE DELETE ON job_cron_owners
                    FOR EACH ROW EXECUTE FUNCTION observe_idle_limit()
                """);
        Pool limited = openPool(vertx, 1, Map.of("idle_in_transaction_session_timeout", serverLimit));
        try {
            PgCronRepository store = repository(limited, DbSchemas.empty()).cronRepository();
            CompletableFuture<Void> released = new CompletableFuture<>();
            context.runOnContext(ignored -> store.release(JOB, token).onComplete(result -> {
                if (result.succeeded()) {
                    released.complete(null);
                } else {
                    released.completeExceptionally(result.cause());
                }
            }));
            released.get(15, TimeUnit.SECONDS);

            assertEquals(
                    expected,
                    await(pool.query("SELECT value FROM observed_idle_limit")
                            .execute()
                            .map(rows -> rows.iterator().next().getString(0))));
        } finally {
            await(limited.close());
            execute("DROP FUNCTION observe_idle_limit() CASCADE; DROP TABLE observed_idle_limit");
        }
    }

    // --- Helpers ---

    private static Pool openPool(Vertx vertx, int size, Map<String, String> settings) {
        DbPoolConfig config = db.toPoolConfig();
        PgConnectOptions options = new PgConnectOptions()
                .setHost(config.host())
                .setPort(config.port())
                .setDatabase(config.database())
                .setUser(config.user())
                .setPassword(config.password());
        settings.forEach(options::addProperty);
        return PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(size))
                .connectingTo(options)
                .using(vertx)
                .build();
    }

    private static PgJobRepository repository(Pool on, DbSchemas schemas) {
        return new PgJobRepository(on, new PgDbExceptionMapper(), schemas, NODE);
    }

    private static Optional<Set<UUID>> heartbeat(Map<UUID, String> finished) throws Exception {
        return await(repository.serverHeartbeat(NODE, TIMEOUT, finished));
    }

    private static UUID own(String jobId, String node, boolean reserved) throws Exception {
        UUID token = UUID.randomUUID();
        await(pool.preparedQuery(
                        "INSERT INTO job_cron_owners (job_id, execution_id, node_id, reserved_until)"
                                + " VALUES ($1, $2, $3, CASE WHEN $4::boolean THEN clock_timestamp() + interval '1 minute' END)")
                .execute(Tuple.of(jobId, token, node, reserved)));
        return token;
    }

    private static Set<UUID> tokens() throws Exception {
        return await(
                pool.query("SELECT execution_id FROM job_cron_owners").execute().map(rows -> {
                    Set<UUID> tokens = new java.util.HashSet<>();
                    rows.forEach(row -> tokens.add(row.getUUID(0)));
                    return tokens;
                }));
    }

    private static long publishedTimeoutMs() throws Exception {
        return await(pool.preparedQuery("SELECT heartbeat_timeout_ms FROM job_server_heartbeats WHERE server_id = $1")
                .execute(Tuple.of(NODE))
                .map(rows -> rows.iterator().next().getLong(0)));
    }

    private static void execute(String sql) throws Exception {
        await(pool.query(sql).execute());
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }
}
