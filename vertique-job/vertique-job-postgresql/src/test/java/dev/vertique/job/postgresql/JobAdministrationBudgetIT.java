// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.fail;

import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.CronRepository.ChangeOutcome;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Proves that the lock budget the cron repository sets for its own transactions never extends a shorter limit
 * configured for the deployment's connections.
 *
 * <p>The call runs against a lock held by another connection, on a pool whose limit is far below the caller's timeout.
 * It must fail while the lock is still held and before that timeout could have expired; a repository that replaced the
 * shorter limit with its own would still be waiting.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class JobAdministrationBudgetIT {

    private static final String DEPLOYMENT_LIMIT = "200ms";
    private static final String JOB = "nightly";

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("job_administration_budget")
            .withMigration("classpath:db/migration/job");

    private final PgDbExceptionMapper mapper = new PgDbExceptionMapper();

    private Vertx vertx;
    private Pool pool;
    private Connection blocker;

    @BeforeEach
    void setUp(Vertx vertx) throws SQLException {
        this.vertx = vertx;
        blocker = DriverManager.getConnection(db.jdbcUrl(), db.username(), db.password());
        try (Statement statement = blocker.createStatement()) {
            statement.execute("INSERT INTO job_schedules (job_id, cron_expression, revision) VALUES ('" + JOB
                    + "', '0 0 3 * * *', 0)"
                    + " ON CONFLICT (job_id) DO NOTHING");
        }
        blocker.setAutoCommit(false);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (blocker != null) {
                try {
                    blocker.rollback();
                } finally {
                    blocker.close();
                }
            }
        } finally {
            if (pool != null) {
                await(pool.close());
            }
        }
    }

    @Test
    @DisplayName("a control change keeps a lock timeout shorter than the caller's timeout")
    void controlChangeKeepsShorterLockTimeout() throws Exception {
        pool = limitedPool("lock_timeout");
        var repository = new PgJobRepository(pool, mapper, DbSchemas.empty(), "budget-node");
        var store = new PgCronRepository(repository);
        hold("SELECT 1 FROM job_schedules WHERE job_id = '" + JOB + "' FOR UPDATE");

        failureWithin(Duration.ofSeconds(2), () -> store.change(JOB, 0, true, Duration.ofSeconds(10)));

        blocker.rollback();
        // The same change succeeds once the row is free, so the held lock was the only obstacle.
        CompletableFuture<ChangeOutcome> released = new CompletableFuture<>();
        vertx.getOrCreateContext().runOnContext(ignored -> store.change(JOB, 0, true, Duration.ofSeconds(10))
                .onSuccess(released::complete)
                .onFailure(released::completeExceptionally));
        assertInstanceOf(ChangeOutcome.Applied.class, released.get(10, TimeUnit.SECONDS));
        assertEquals(DEPLOYMENT_LIMIT, show("lock_timeout"));
    }

    @Test
    @DisplayName("a bounded schedule read keeps a lock timeout shorter than the caller's timeout")
    void scheduleReadKeepsShorterLockTimeout() throws Exception {
        pool = limitedPool("lock_timeout");
        var store = new PgCronRepository(new PgJobRepository(pool, mapper, DbSchemas.empty(), "budget-node"));
        hold("LOCK TABLE job_schedules IN ACCESS EXCLUSIVE MODE");

        assertInstanceOf(
                TimeoutException.class,
                failureWithin(Duration.ofSeconds(2), () -> store.findSchedule(JOB, Duration.ofSeconds(10))));

        blocker.rollback();
        assertEquals(DEPLOYMENT_LIMIT, show("lock_timeout"));
    }

    @Test
    void scheduleReadReportsShorterStatementDeadlineAsTimeout() throws Exception {
        pool = limitedPool("statement_timeout");
        var store = new PgCronRepository(new PgJobRepository(pool, mapper, DbSchemas.empty(), "budget-node"));
        hold("LOCK TABLE job_schedules IN ACCESS EXCLUSIVE MODE");

        assertInstanceOf(
                TimeoutException.class,
                failureWithin(Duration.ofSeconds(2), () -> store.findSchedule(JOB, Duration.ofSeconds(10))));

        blocker.rollback();
        assertEquals(DEPLOYMENT_LIMIT, show("statement_timeout"));
    }

    // --- Helpers ---

    /** A single warmed-up connection with the given limit, so later reads of the setting see the same session. */
    private Pool limitedPool(String setting) throws Exception {
        DbPoolConfig config = db.toPoolConfig();
        Pool created = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(1))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password())
                        .addProperty(setting, DEPLOYMENT_LIMIT))
                .using(vertx)
                .build();
        await(created.query("SELECT 1").execute());
        return created;
    }

    private void hold(String sql) throws SQLException {
        try (Statement statement = blocker.createStatement()) {
            statement.execute(sql);
        }
    }

    private String show(String setting) throws Exception {
        return await(pool.query("SHOW " + setting).execute()).iterator().next().getString(0);
    }

    /** Runs the call on a Vert.x context and returns its failure, which must arrive within {@code limit}. */
    private <T> Throwable failureWithin(Duration limit, Supplier<Future<T>> operation) throws InterruptedException {
        CompletableFuture<T> result = new CompletableFuture<>();
        vertx.getOrCreateContext().runOnContext(ignored -> operation.get().onComplete(ar -> {
            if (ar.succeeded()) {
                result.complete(ar.result());
            } else {
                result.completeExceptionally(ar.cause());
            }
        }));
        try {
            result.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            return fail("expected the blocked call to fail");
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (TimeoutException e) {
            return fail("the blocked call outlived the deployment limit of " + DEPLOYMENT_LIMIT);
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
