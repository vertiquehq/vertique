// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.JobState;
import dev.vertique.job.ProgressSnapshot;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration tests for {@link PgJobRepository#heartbeat} against a real PostgreSQL instance: a periodic progress
 * flush must never replace the progress a cron execution's completion stored, whichever commits first, while a
 * delayed execution keeps its unconditional write.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class PgJobRepositoryCronHeartbeatIT {

    private static final long LOCK_WAIT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);

    private static final ProgressSnapshot STALE = new ProgressSnapshot(10, 3, 0, "running");
    private static final ProgressSnapshot TERMINAL = new ProgressSnapshot(10, 10, 0, "done");

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("job_cron_heartbeat_test")
            .withMigration("classpath:db/migration/job");

    static Pool pool;
    static PgJobRepository repository;

    @BeforeAll
    static void setUpPool(Vertx vertx) {
        DbPoolConfig config = db.toPoolConfig();
        pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(5))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password()))
                .using(vertx)
                .build();
        repository = new PgJobRepository(pool, new PgDbExceptionMapper(), DbSchemas.empty(), "heartbeat-node");
    }

    @AfterAll
    static void tearDownPool() throws Exception {
        if (pool != null) {
            await(pool.close());
        }
    }

    @BeforeEach
    void truncate() throws Exception {
        await(pool.query("TRUNCATE TABLE job_executions CASCADE").execute());
    }

    @Test
    @DisplayName("a progress flush that waited on the completion's row lock does not replace the terminal progress")
    void flushLosingTheRaceKeepsTerminalProgress() throws Exception {
        UUID id = seed("CRON", JobState.PROCESSING);

        Future<Void> flush;
        SqlConnection completing = await(pool.getConnection());
        try {
            Transaction transaction = await(completing.begin());
            await(completing
                    .preparedQuery("UPDATE job_executions SET state = 'SUCCEEDED', completed_at = NOW(),"
                            + " progress = $2::jsonb WHERE id = $1")
                    .execute(Tuple.of(id, JsonObject.mapFrom(TERMINAL))));

            flush = repository.heartbeat(id, STALE);
            awaitLockWaiter();
            await(transaction.commit());
        } finally {
            await(completing.close());
        }
        await(flush);

        assertEquals(JobState.SUCCEEDED.name(), state(id));
        assertEquals("done", progress(id).getString("status"));
        assertEquals(10, progress(id).getLong("succeeded"));
    }

    @Test
    @DisplayName("a progress flush after the completion leaves a finished cron execution untouched")
    void flushAfterCompletionChangesNothing() throws Exception {
        UUID id = seed("CRON", JobState.PROCESSING);
        await(repository.completeExecution(id, JobState.SUCCEEDED, null, null, TERMINAL));
        OffsetDateTime before = updatedAt(id);

        await(repository.heartbeat(id, STALE));

        assertEquals("done", progress(id).getString("status"));
        assertEquals(before, updatedAt(id), "a finished execution's updated_at is not moved either");
    }

    @Test
    void nulInStatusCannotPreventCompletion() throws Exception {
        UUID id = seed("CRON", JobState.PROCESSING);
        ProgressSnapshot progress = new ProgressSnapshot(2, 2, 0, "do\0ne");
        await(repository.completeExecution(id, JobState.SUCCEEDED, null, null, progress));
        assertEquals("done", progress(id).getString("status"));
        await(repository.heartbeat(id, STALE));
        assertEquals("done", progress(id).getString("status"));
    }

    @Test
    @DisplayName("an abandoned cron execution keeps its progress as well")
    void abandonedCronExecutionKeepsItsProgress() throws Exception {
        UUID id = seed("CRON", JobState.PROCESSING);
        await(repository.completeExecution(id, JobState.ABANDONED, "node lost", "Abandoned", TERMINAL));

        await(repository.heartbeat(id, STALE));

        assertEquals("done", progress(id).getString("status"));
    }

    @Test
    @DisplayName("a processing cron execution still takes the flush")
    void processingCronExecutionTakesTheFlush() throws Exception {
        UUID id = seed("CRON", JobState.PROCESSING);
        await(pool.preparedQuery("UPDATE job_executions SET updated_at = NOW() - interval '1 hour' WHERE id = $1")
                .execute(Tuple.of(id)));
        OffsetDateTime before = updatedAt(id);

        await(repository.heartbeat(id, STALE));

        assertEquals("running", progress(id).getString("status"));
        assertTrue(updatedAt(id).isAfter(before));
    }

    @Test
    @DisplayName("a delayed execution keeps the unconditional write")
    void delayedExecutionIsStillWritten() throws Exception {
        UUID id = seed("DELAYED", JobState.PROCESSING);
        await(repository.completeExecution(id, JobState.SUCCEEDED, null, null, TERMINAL));

        await(repository.heartbeat(id, STALE));

        assertEquals("running", progress(id).getString("status"));
    }

    @Test
    @DisplayName("a flush for a missing execution succeeds without recreating it")
    void missingExecutionIsNotAnError() throws Exception {
        UUID id = UUID.randomUUID();

        await(repository.heartbeat(id, STALE));

        assertTrue(await(repository.findById(id)).isEmpty());
    }

    // --- Helpers ---

    private static UUID seed(String jobType, JobState state) throws Exception {
        UUID id = UUID.randomUUID();
        await(pool.preparedQuery("INSERT INTO job_executions(id, job_id, job_type, handler, queue, state,"
                        + " scheduled_at, progress) VALUES ($1, $2, $3, 'h', 'default', $4, NOW(), '{}'::jsonb)")
                .execute(Tuple.of(id, "job-" + id, jobType, state.name())));
        return id;
    }

    private static Row row(UUID id) throws Exception {
        return await(pool.preparedQuery("SELECT state, progress, updated_at FROM job_executions WHERE id = $1")
                        .execute(Tuple.of(id)))
                .iterator()
                .next();
    }

    private static String state(UUID id) throws Exception {
        return row(id).getString("state");
    }

    private static JsonObject progress(UUID id) throws Exception {
        return (JsonObject) row(id).getJson("progress");
    }

    private static OffsetDateTime updatedAt(UUID id) throws Exception {
        return row(id).getOffsetDateTime("updated_at");
    }

    private static void awaitLockWaiter() throws Exception {
        long deadline = System.nanoTime() + LOCK_WAIT_TIMEOUT_NANOS;
        while (await(pool.query("SELECT count(*) FROM pg_stat_activity"
                                        + " WHERE datname = current_database() AND wait_event_type = 'Lock'")
                                .execute())
                        .iterator()
                        .next()
                        .getLong(0)
                < 1) {
            if (System.nanoTime() > deadline) {
                fail("the progress flush never reached the row lock wait");
            }
            Thread.sleep(20);
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
