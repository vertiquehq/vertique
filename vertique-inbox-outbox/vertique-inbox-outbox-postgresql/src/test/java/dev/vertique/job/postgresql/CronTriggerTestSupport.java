// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.util.UUIDV7;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.InboxService;
import dev.vertique.inboxoutbox.postgresql.InboxPostgresqlModule;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobNodeId;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import dev.vertique.job.control.CronControlStore;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;

/**
 * Production Dagger graphs and PostgreSQL helpers for the manual cron admission tests.
 *
 * <p>The tests live in this module because it is the one whose test classpath holds both the job and the inbox
 * PostgreSQL adapters. Only the pool, the schema placement and, where stated, the trigger namespace are supplied by
 * the test; the store, the inbox service and the adapter between them come from the shipped modules.
 */
final class CronTriggerTestSupport {

    static final Duration TIMEOUT = Duration.ofSeconds(5);
    static final String SOURCE_PREFIX = "vertique.job.cron.trigger.v1.";

    private CronTriggerTestSupport() {}

    /** Store, inbox and trigger adapter with the trigger namespace left unbound. */
    @Singleton
    @Component(
            modules = {
                InboxPostgresqlModule.class,
                CronControlPostgresqlModule.class,
                CronTriggerPostgresqlModule.class,
                MapperModule.class
            })
    interface DefaultGraph {

        CronControlStore store();

        JobRepository jobRepository();

        @JobNodeId
        String nodeId();

        InboxService inboxService();

        @Component.Factory
        interface Factory {
            DefaultGraph create(@BindsInstance Pool pool, @BindsInstance DbSchemas schemas);
        }
    }

    /** The same graph with an application-chosen trigger namespace. */
    @Singleton
    @Component(
            modules = {
                InboxPostgresqlModule.class,
                CronControlPostgresqlModule.class,
                CronTriggerPostgresqlModule.class,
                MapperModule.class
            })
    interface NamespacedGraph {

        CronControlStore store();

        @Component.Factory
        interface Factory {
            NamespacedGraph create(
                    @BindsInstance Pool pool,
                    @BindsInstance DbSchemas schemas,
                    @BindsInstance CronTriggerPostgresqlModule.Namespace namespace);
        }
    }

    /** Pause-only installation: neither the inbox nor the trigger adapter is wired. */
    @Singleton
    @Component(modules = {CronControlPostgresqlModule.class, MapperModule.class})
    interface PauseOnlyGraph {

        CronControlStore store();

        @Component.Factory
        interface Factory {
            PauseOnlyGraph create(@BindsInstance Pool pool, @BindsInstance DbSchemas schemas);
        }
    }

    @Module
    static final class MapperModule {

        @Provides
        @Singleton
        static PgDbExceptionMapper pgDbExceptionMapper() {
            return new PgDbExceptionMapper();
        }
    }

    static DefaultGraph defaultGraph(Pool pool, DbSchemas schemas) {
        return DaggerCronTriggerTestSupport_DefaultGraph.factory().create(pool, schemas);
    }

    static NamespacedGraph namespacedGraph(Pool pool, DbSchemas schemas, String namespace) {
        return DaggerCronTriggerTestSupport_NamespacedGraph.factory()
                .create(pool, schemas, new CronTriggerPostgresqlModule.Namespace(namespace));
    }

    static PauseOnlyGraph pauseOnlyGraph(Pool pool, DbSchemas schemas) {
        return DaggerCronTriggerTestSupport_PauseOnlyGraph.factory().create(pool, schemas);
    }

    static Pool pool(Vertx vertx, PostgresContainer db) {
        DbPoolConfig config = db.toPoolConfig();
        return PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(8))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password()))
                .using(vertx)
                .build();
    }

    /** Applies both shipped migration sets to the default schema, each under its own history. */
    static void migrateDefaultSchema(PostgresContainer db) {
        Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations("classpath:db/migration/job")
                .table("flyway_job_history")
                .load()
                .migrate();
        // The job run left the schema non-empty, so this history baselines below V1
        Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations("classpath:db/migration/inbox-outbox")
                .table("flyway_inbox_outbox_history")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    /** Applies one shipped migration set to a schema of its own. */
    static void migrateSchema(PostgresContainer db, String instance, String schema) {
        Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations("classpath:db/migration/" + instance)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
                .load()
                .migrate();
    }

    static CronJobSchedule schedule(String jobId) {
        return new CronJobSchedule(
                jobId,
                "0 0 8 * * *",
                "test.handler",
                "eventbus:test.handler",
                "SINGLE_INSTANCE",
                "UTC",
                true,
                "SKIP",
                true,
                null,
                null);
    }

    static JobExecution manual(String jobId) {
        return execution(UUIDV7.randomUUID(), jobId, null);
    }

    static JobExecution execution(UUID id, String jobId, Instant scheduledAt) {
        return new JobExecution(
                id,
                jobId,
                JobType.CRON,
                "test.handler",
                "cron",
                JobState.PROCESSING,
                0,
                1,
                null,
                0,
                "test-node",
                scheduledAt,
                null,
                Instant.now(),
                null,
                null,
                null,
                ProgressSnapshot.EMPTY,
                Map.of(),
                Map.of(),
                DurableMetadata.empty());
    }

    /** Starts a store call on a Vert.x context, which deadline-bounded transactions require. */
    static <T> Future<T> start(Context context, Supplier<Future<T>> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        context.runOnContext(ignored -> {
            try {
                operation.get().onComplete(ar -> {
                    if (ar.succeeded()) {
                        result.complete(ar.result());
                    } else {
                        result.completeExceptionally(ar.cause());
                    }
                });
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        return Future.fromCompletionStage(result);
    }

    static <T> T call(Context context, Supplier<Future<T>> operation) throws Exception {
        return await(start(context, operation));
    }

    static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    static void sql(Pool pool, String statement) throws Exception {
        await(pool.query(statement).execute());
    }

    static long number(Pool pool, String query) throws Exception {
        return await(
                pool.query(query).execute().map(rows -> rows.iterator().next().getLong(0)));
    }

    static String text(Pool pool, String query) throws Exception {
        return await(
                pool.query(query).execute().map(rows -> rows.iterator().next().getString(0)));
    }

    /** A lock held by a transaction on its own connection. */
    record Held(SqlConnection connection, Transaction transaction) {
        void commit() throws Exception {
            try {
                await(transaction.commit());
            } finally {
                await(connection.close());
            }
        }
    }

    /** Locks the schedule row of {@code jobId}, which must be a plain literal without quotes. */
    static Held holdSchedule(Pool pool, String jobId) throws Exception {
        SqlConnection connection = await(pool.getConnection());
        Transaction transaction = await(connection.begin());
        await(connection
                .query("SELECT 1 FROM job_schedules WHERE job_id = '" + jobId + "' FOR UPDATE")
                .execute());
        return new Held(connection, transaction);
    }

    /** Waits until exactly {@code expected} backends of this database are blocked on a lock. */
    static void awaitLockWaiters(Pool pool, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        long waiting;
        while ((waiting = number(
                        pool,
                        "SELECT COUNT(*) FROM pg_stat_activity"
                                + " WHERE datname = current_database() AND wait_event_type = 'Lock'"))
                != expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("expected " + expected + " lock waiters, saw " + waiting);
            }
            Thread.sleep(10);
        }
    }
}
