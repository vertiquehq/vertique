// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.fail;

import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.exception.QueryTimeoutException;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.control.CronControlStore.ChangeOutcome;
import dev.vertique.job.exception.JobStoreUnavailableException;
import dev.vertique.job.query.JobExecutionFilter;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
 * Proves that the statement and lock budgets the administration services set for their own transactions never extend
 * a shorter limit configured for the deployment's connections.
 *
 * <p>Each call runs against a lock held by another connection, on a pool whose limit is far below the service's own
 * cap. The call must fail while the lock is still held and before that cap could have expired; a service that replaced
 * the shorter limit with its cap would still be waiting.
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
            statement.execute("INSERT INTO job_cron_controls (job_id) VALUES ('" + JOB + "')"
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
    @DisplayName("statistics keep a statement timeout shorter than their two-second cap")
    void statisticsKeepShorterStatementTimeout() throws Exception {
        pool = limitedPool("statement_timeout");
        var service = new PgJobExecutionQueryService(pool, mapper, DbSchemas.empty(), Set.of());
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        JobExecutionFilter window = JobExecutionFilter.builder()
                .createdFrom(now.minus(Duration.ofHours(1)))
                .createdBefore(now)
                .build();
        hold("LOCK TABLE job_executions IN ACCESS EXCLUSIVE MODE");

        Throwable failure = failureWithin(Duration.ofMillis(1500), () -> service.stats(window));

        assertInstanceOf(JobStoreUnavailableException.class, failure);
        blocker.rollback();
        await(service.stats(window));
        assertEquals(DEPLOYMENT_LIMIT, show("statement_timeout"));
    }

    @Test
    @DisplayName("the queue probe keeps a statement timeout shorter than its one-second cap")
    void probeKeepsShorterStatementTimeout() throws Exception {
        pool = limitedPool("statement_timeout");
        var probe = new PgJobQueueProbe(pool, mapper, DbSchemas.empty());
        hold("LOCK TABLE job_executions IN ACCESS EXCLUSIVE MODE");

        Throwable failure = failureWithin(Duration.ofMillis(800), () -> probe.sample(Set.of("mail")));

        assertInstanceOf(
                QueryTimeoutException.class,
                failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure);
        blocker.rollback();
        await(probe.sample(Set.of("mail")));
        assertEquals(DEPLOYMENT_LIMIT, show("statement_timeout"));
    }

    @Test
    @DisplayName("a control change keeps a lock timeout shorter than the caller's timeout")
    void controlChangeKeepsShorterLockTimeout() throws Exception {
        pool = limitedPool("lock_timeout");
        var repository = new PgJobRepository(pool, mapper, DbSchemas.empty(), "budget-node");
        var store = new PgCronControlStore(repository, repository, DbSchemas.empty());
        hold("SELECT 1 FROM job_cron_controls WHERE job_id = '" + JOB + "' FOR UPDATE");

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
