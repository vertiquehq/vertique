// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.pagination.PageRequest;
import dev.vertique.core.util.UUIDV7;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository.ChangeOutcome;
import dev.vertique.job.CronRepository.ManualOutcome;
import dev.vertique.job.CronRepository.TickOutcome;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.operations.JobCancellation;
import dev.vertique.job.operations.JobRetry;
import dev.vertique.job.operations.JobRetryTarget;
import dev.vertique.job.query.JobDiagnostics;
import dev.vertique.job.query.JobExecutionDetail;
import dev.vertique.job.query.JobExecutionFilter;
import dev.vertique.job.query.JobExecutionSort;
import dev.vertique.job.query.JobExecutionSummary;
import dev.vertique.job.query.JobInput;
import dev.vertique.job.query.JobLogItem;
import dev.vertique.job.query.JobScheduleFilter;
import dev.vertique.job.query.JobScheduleSummary;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Proves that the execution query service, the execution commands and the cron repository read and write only
 * the schema mapped to the {@code job} instance.
 *
 * <p>The default search path holds a second, fully migrated set of job tables whose rows share the IDs, queue and job
 * names of the mapped rows but differ in content. Each test runs while another connection holds those decoy tables in
 * {@code ACCESS EXCLUSIVE} mode, so any read or write that resolves to them fails on the service pool's lock timeout,
 * and the decoy rows are compared before and after through the locking connection.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class JobAdministrationPlacementIT {

    private static final String SCHEMA = "ops";
    private static final String MIGRATIONS = "classpath:db/migration/job";
    private static final DbSchemas PLACEMENT = new DbSchemas(Map.of("job", SCHEMA));

    private static final String HANDLER = "job.delayed.placed";
    private static final String QUEUE = "placed";
    private static final String SCOPE = "placed";
    private static final String CRON_JOB = "nightly";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static final UUID DEAD = UUID.fromString("00000000-0000-7000-8000-0000000000d1");
    private static final UUID RUNNING = UUID.fromString("00000000-0000-7000-8000-0000000000d2");
    private static final UUID DUE = UUID.fromString("00000000-0000-7000-8000-0000000000d3");
    private static final UUID DECOY_ONLY = UUID.fromString("00000000-0000-7000-8000-0000000000d4");

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("job_administration_placement");

    static Pool pool;
    static Context context;
    static PgDbExceptionMapper mapper = new PgDbExceptionMapper();

    private Instant created;
    private Connection decoys;
    private String decoysBefore;
    private PgJobExecutionQueryService queries;
    private PgJobOperations operations;

    @BeforeAll
    static void setUpDatabase(Vertx vertx) {
        // The mapped schema first: while it migrates, no object of the same name exists on the default search path.
        Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations(MIGRATIONS)
                .schemas(SCHEMA)
                .defaultSchema(SCHEMA)
                .load()
                .migrate();
        Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations(MIGRATIONS)
                .load()
                .migrate();

        DbPoolConfig config = db.toPoolConfig();
        pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(4))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password())
                        .addProperty("lock_timeout", "2s"))
                .using(vertx)
                .build();
        context = vertx.getOrCreateContext();
    }

    @AfterAll
    static void tearDownPool() throws Exception {
        if (pool != null) {
            await(pool.close());
        }
    }

    @BeforeEach
    void seedAndLockDecoys(Vertx vertx) throws Exception {
        created = Instant.now().minusSeconds(600).truncatedTo(ChronoUnit.SECONDS);
        seedMapped();
        seedDecoys();
        // Without this the decoys would prove nothing: an unqualified name must resolve to them.
        assertEquals("4", scalar("SELECT count(*)::text FROM job_executions"));

        Set<JobRetryTarget> targets = Set.of(new JobRetryTarget(HANDLER, QUEUE));
        queries = new PgJobExecutionQueryService(pool, mapper, PLACEMENT, targets);
        operations = new PgJobOperations(pool, mapper, PLACEMENT, targets, Set.of(), vertx);

        decoys = jdbc();
        decoys.setAutoCommit(false);
        try (Statement statement = decoys.createStatement()) {
            statement.execute("LOCK TABLE public.job_executions, public.job_logs, public.job_schedules,"
                    + " public.job_cron_owners IN ACCESS EXCLUSIVE MODE");
        }
        decoysBefore = decoySnapshot();
    }

    @AfterEach
    void assertDecoysUntouchedAndRelease() throws Exception {
        if (decoys == null) {
            return;
        }
        try {
            assertEquals(decoysBefore, decoySnapshot());
        } finally {
            try {
                decoys.rollback();
            } finally {
                decoys.close();
            }
        }
    }

    // --- Queries ---

    @Test
    @DisplayName("the execution listing returns only mapped rows")
    void list() throws Exception {
        var page = call(() -> queries.list(
                JobExecutionFilter.builder().build(), JobExecutionSort.CREATED_AT_DESC, PageRequest.first(20)));

        assertEquals(
                Set.of(DEAD, RUNNING, DUE),
                page.items().stream().map(JobExecutionSummary::executionId).collect(Collectors.toSet()));
        assertTrue(page.items().stream().allMatch(item -> SCOPE.equals(item.scopeKey())));
    }

    @Test
    @DisplayName("the scope lookup and the detail read the mapped row behind a shared ID")
    void scopeAndDetail() throws Exception {
        assertEquals(SCOPE, call(() -> queries.getScopeKey(DEAD)));

        JobExecutionDetail detail = call(() -> queries.getById(DEAD));

        assertEquals(JobState.DEAD_LETTER, detail.summary().state());
        assertEquals(SCOPE, detail.summary().scopeKey());
        assertTrue(detail.retryEligible());
    }

    @Test
    @DisplayName("an ID stored only on the default search path is missing")
    void decoyOnlyIdIsMissing() {
        ExecutionException failure =
                assertThrows(ExecutionException.class, () -> call(() -> queries.getById(DECOY_ONLY)));

        assertInstanceOf(JobExecutionNotFoundException.class, failure.getCause());
    }

    @Test
    @DisplayName("diagnostics come from the mapped row")
    void diagnostics() throws Exception {
        JobDiagnostics diagnostics = call(() -> queries.diagnostics(DEAD));

        assertEquals(SCOPE, diagnostics.scopeKey());
        assertEquals("mapped failure", diagnostics.errorMessage());
    }

    @Test
    @DisplayName("stored input comes from the mapped row")
    void payload() throws Exception {
        JobInput input = call(() -> queries.payload(DEAD));

        assertEquals(SCOPE, input.scopeKey());
        assertEquals("mapped", new JsonObject(input.payloadJson()).getString("from"));
        assertEquals("mapped", new JsonObject(input.parametersJson()).getString("from"));
    }

    @Test
    @DisplayName("the log listing reads the mapped parent and its mapped log rows")
    void logs() throws Exception {
        var page = call(() -> queries.logs(DEAD, Set.of(), PageRequest.first(20)));

        assertEquals(
                List.of("mapped log"),
                page.items().stream().map(JobLogItem::message).toList());
        assertEquals(SCOPE, page.items().get(0).scopeKey());
    }

    @Test
    @DisplayName("the schedule listing returns only mapped schedules")
    void schedules() throws Exception {
        var page = call(() -> queries.schedules(JobScheduleFilter.builder().build(), PageRequest.first(20)));

        assertEquals(
                List.of("0 0 1 * * *"),
                page.items().stream().map(JobScheduleSummary::cronExpression).toList());
    }

    // --- Commands ---

    @Test
    @DisplayName("a retry writes both the child and the link in the mapped schema")
    void retry() throws Exception {
        JobRetry result = call(() -> operations.retry(DEAD, 0));

        assertTrue(result.created());
        UUID child = result.retryExecutionId();
        assertEquals(
                child.toString(),
                scalar("SELECT retry_execution_id::text FROM ops.job_executions WHERE id = '" + DEAD + "'"));
        assertEquals(
                DEAD + " ENQUEUED " + SCOPE + " mapped",
                scalar("SELECT retry_of_execution_id::text || ' ' || state || ' ' || scope_key || ' '"
                        + " || (payload->>'from') FROM ops.job_executions WHERE id = '" + child + "'"));
        assertEquals("4", scalar("SELECT count(*)::text FROM ops.job_executions"));
        assertEquals(new JobRetry(DEAD, child, false), call(() -> operations.retry(DEAD, 0)));
    }

    @Test
    @DisplayName("a cancellation locks and updates the mapped row")
    void cancel() throws Exception {
        JobCancellation result = call(() -> operations.cancel(RUNNING, 0));

        assertEquals(new JobCancellation(RUNNING, JobState.CANCELLED, 0, true), result);
        assertEquals("CANCELLED", scalar("SELECT state FROM ops.job_executions WHERE id = '" + RUNNING + "'"));
    }

    // --- Cron control ---

    @Test
    @DisplayName(
            "control promotion, reads, changes, late saves, tick admission and manual admission stay in the mapped schema")
    void cronControl() throws Exception {
        var repository = new PgJobRepository(pool, mapper, PLACEMENT, "placement-node");
        var store = new PgCronRepository(repository);
        call(() -> repository.serverHeartbeat("placement-node", Duration.ofHours(1)));
        var definition = new CronJobSchedule(
                CRON_JOB,
                "0 0 2 * * *",
                null,
                "service:placed.op",
                "SINGLE_INSTANCE",
                "UTC",
                true,
                "SKIP",
                true,
                null,
                null,
                null,
                null);

        call(() -> store.provision(List.of(definition), TIMEOUT));
        CronJobSchedule provisioned =
                call(() -> store.findSchedule(CRON_JOB, TIMEOUT)).orElseThrow();
        assertTrue(provisioned.enabled());
        assertEquals(0L, provisioned.revision());
        assertNull(provisioned.resumedAt());

        assertInstanceOf(ChangeOutcome.Applied.class, call(() -> store.change(CRON_JOB, 0, true, TIMEOUT)));
        call(() -> store.saveSchedule(definition));
        assertEquals(
                "false 1",
                scalar("SELECT enabled::text || ' ' || revision FROM ops.job_schedules WHERE job_id = '" + CRON_JOB
                        + "'"));

        assertInstanceOf(ChangeOutcome.Applied.class, call(() -> store.change(CRON_JOB, 1, false, TIMEOUT)));
        assertEquals(
                "true 2 true",
                scalar("SELECT enabled::text || ' ' || revision || ' ' || (resumed_at IS NOT NULL)::text"
                        + " FROM ops.job_schedules WHERE job_id = '" + CRON_JOB + "'"));

        JobExecution nominal = cronExecution(Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.SECONDS));
        assertEquals(TickOutcome.ELECTED, call(() -> store.admitManagedTick(nominal, TIMEOUT)));
        assertEquals("1", scalar("SELECT count(*)::text FROM ops.job_executions WHERE id = '" + nominal.id() + "'"));
        assertEquals(
                nominal.id() + " placement-node",
                scalar("SELECT execution_id::text || ' ' || node_id FROM ops.job_cron_owners WHERE job_id = '"
                        + CRON_JOB + "'"));
        call(() -> store.release(CRON_JOB, nominal.id()));

        JobExecution manual = cronExecution(null);
        ManualOutcome.Admitted admitted =
                assertInstanceOf(ManualOutcome.Admitted.class, call(() -> store.admitManual(manual, TIMEOUT)));
        assertEquals(
                "1",
                scalar("SELECT count(*)::text FROM ops.job_executions WHERE id = '" + admitted.executionId()
                        + "' AND scheduled_at IS NULL"));
        assertEquals("2", scalar("SELECT revision::text FROM ops.job_schedules WHERE job_id = '" + CRON_JOB + "'"));
    }

    @Test
    @DisplayName("schedule reads, fire time updates and unmanaged tick election stay in the mapped schema")
    void schedulePersistence() throws Exception {
        var repository = new PgJobRepository(pool, mapper, PLACEMENT, "placement-node");
        var cron = new PgCronRepository(repository);
        call(() -> repository.serverHeartbeat("placement-node", Duration.ofHours(1)));

        var unmanaged = call(() -> cron.findSchedule(CRON_JOB)).orElseThrow();
        assertEquals("0 0 1 * * *", unmanaged.cronExpression());
        assertNull(unmanaged.revision());
        assertNull(unmanaged.resumedAt());

        Instant fired = created;
        Instant next = created.plusSeconds(3600);
        call(() -> cron.updateScheduleFireTimes(CRON_JOB, fired, next));
        var updated = call(() -> cron.findSchedule(CRON_JOB, TIMEOUT)).orElseThrow();
        assertEquals(fired, updated.lastFiredAt());
        assertEquals(next, updated.nextFireAt());

        JobExecution nominal = cronExecution(next);
        assertEquals(TickOutcome.ELECTED, call(() -> cron.electTick(nominal)));
        assertEquals("1", scalar("SELECT count(*)::text FROM ops.job_executions WHERE id = '" + nominal.id() + "'"));
        String owner = "SELECT count(*)::text FROM ops.job_cron_owners WHERE execution_id = '" + nominal.id() + "'";
        assertTrue(call(() -> cron.activate(CRON_JOB, nominal.id())));
        assertEquals("1", scalar(owner + " AND reserved_until IS NULL"));
        call(() -> cron.revoke(CRON_JOB, nominal.id()));
        assertEquals("1", scalar(owner));
        call(() -> cron.release(CRON_JOB, nominal.id()));
        assertEquals("0", scalar(owner));
    }

    @Test
    @DisplayName("cron owner recovery and idle removal of a node stay in the mapped schema")
    void nodeRecovery() throws Exception {
        var repository = new PgJobRepository(pool, mapper, PLACEMENT, "placement-node");
        String node = "placement-dead-node";
        Duration timeout = Duration.ofSeconds(30);
        execute("DELETE FROM ops.job_server_heartbeats WHERE server_id = '" + node + "'");
        execute("DELETE FROM public.job_server_heartbeats WHERE server_id = '" + node + "'");
        UUID owned = UUIDV7.randomUUID();
        execute("INSERT INTO ops.job_executions (id, job_id, job_type, handler, state, locked_by) VALUES ('" + owned
                + "', 'placed-recovery', 'CRON', 'h', 'PROCESSING', '" + node + "')");
        execute("INSERT INTO ops.job_cron_owners (job_id, execution_id, node_id) VALUES ('placed-recovery', '" + owned
                + "', '" + node + "')");

        // A heartbeat row in the default schema is not this node's registration.
        execute("INSERT INTO public.job_server_heartbeats (server_id, last_heartbeat)" + " VALUES ('" + node
                + "', NOW() - interval '1 hour')");
        // The fixture already holds exclusive locks on the decoy owners and executions.
        // Its snapshot checks both tables through the connection that owns those locks.
        try {
            assertTrue(call(() -> repository.recoverCronOwners(node, timeout, peerTimeout -> true))
                    .isEmpty());
            assertEquals(
                    owned.toString(),
                    scalar("SELECT execution_id::text FROM ops.job_cron_owners WHERE node_id = '" + node + "'"));

            execute("INSERT INTO ops.job_server_heartbeats (server_id, last_heartbeat)" + " VALUES ('" + node
                    + "', NOW() - interval '1 hour')");
            List<JobExecution> changed = call(() -> repository.recoverCronOwners(node, timeout, peerTimeout -> true))
                    .orElseThrow();

            assertEquals(List.of(owned), changed.stream().map(JobExecution::id).toList());
            assertEquals("0", scalar("SELECT COUNT(*)::text FROM ops.job_cron_owners WHERE node_id = '" + node + "'"));
            assertEquals("ABANDONED", scalar("SELECT state FROM ops.job_executions WHERE id = '" + owned + "'"));
            call(() -> repository.removeServerIfIdle(node, timeout));

            String heartbeat = ".job_server_heartbeats WHERE server_id = '" + node + "'";
            assertEquals("0", scalar("SELECT count(*)::text FROM ops" + heartbeat));
            assertEquals("1", scalar("SELECT count(*)::text FROM public" + heartbeat));
        } finally {
            execute("DELETE FROM public.job_server_heartbeats WHERE server_id = '" + node + "'");
        }
    }

    // --- Fixtures ---

    private void seedMapped() throws SQLException {
        String table = SCHEMA + ".job_executions";
        execute("TRUNCATE " + table + ", " + SCHEMA + ".job_logs, " + SCHEMA + ".job_schedules, " + SCHEMA
                + ".job_cron_owners CASCADE");
        execute(insertExecution(table, DEAD, "DEAD_LETTER", SCOPE, "mapped"));
        execute(insertExecution(table, RUNNING, "PROCESSING", SCOPE, "mapped"));
        execute(insertExecution(table, DUE, "ENQUEUED", SCOPE, "mapped"));
        execute("INSERT INTO ops.job_logs (execution_id, level, message) VALUES ('" + DEAD
                + "', 'INFO', 'mapped log')");
        execute("INSERT INTO ops.job_schedules (job_id, cron_expression) VALUES ('" + CRON_JOB + "', '0 0 1 * * *')");
    }

    private void seedDecoys() throws SQLException {
        String table = "public.job_executions";
        execute(
                "TRUNCATE public.job_executions, public.job_logs, public.job_schedules, public.job_cron_owners CASCADE");
        execute("INSERT INTO public.job_cron_owners (job_id, execution_id, node_id) VALUES ('" + CRON_JOB + "', '"
                + DECOY_ONLY + "', 'decoy-node')");
        execute(insertExecution(table, DEAD, "SUCCEEDED", "decoy", "decoy"));
        execute(insertExecution(table, RUNNING, "SUCCEEDED", "decoy", "decoy"));
        execute(insertExecution(table, DUE, "ENQUEUED", "decoy", "decoy"));
        execute(insertExecution(table, DECOY_ONLY, "ENQUEUED", "decoy", "decoy"));
        execute("INSERT INTO public.job_logs (execution_id, level, message) VALUES ('" + DEAD
                + "', 'INFO', 'decoy log')");
        execute("INSERT INTO public.job_schedules (job_id, cron_expression, enabled, revision) VALUES ('" + CRON_JOB
                + "', '0 0 23 * * *', FALSE, 7)");
    }

    private String insertExecution(String table, UUID id, String state, String scope, String origin) {
        String at = "'" + created + "'::timestamptz";
        String json = "'{\"from\": \"" + origin + "\"}'::jsonb";
        return "INSERT INTO " + table
                + " (id, job_id, job_type, handler, queue, state, scope_key, payload, parameters, last_error,"
                + " scheduled_at, created_at, updated_at) VALUES ('" + id + "', 'placed-job', 'DELAYED', '" + HANDLER
                + "', '" + QUEUE + "', '" + state + "', '" + scope + "', " + json + ", " + json + ", '" + origin
                + " failure', " + at + ", " + at + ", " + at + ")";
    }

    private static JobExecution cronExecution(Instant scheduledAt) {
        return new JobExecution(
                UUIDV7.randomUUID(),
                CRON_JOB,
                JobType.CRON,
                "test.handler",
                "cron",
                JobState.PROCESSING,
                0,
                1,
                null,
                0,
                "placement-node",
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

    /** Every decoy row, read through the connection that holds the locks. */
    private String decoySnapshot() throws SQLException {
        try (Statement statement = decoys.createStatement();
                ResultSet rows = statement.executeQuery("SELECT jsonb_build_object("
                        + "'executions', (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.id) FROM public.job_executions t),"
                        + " 'logs', (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.id) FROM public.job_logs t),"
                        + " 'schedules', (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.job_id) FROM public.job_schedules t),"
                        + " 'owners', (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.job_id) FROM public.job_cron_owners t)"
                        + ")::text")) {
            rows.next();
            return rows.getString(1);
        }
    }

    // --- Database access ---

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(db.jdbcUrl(), db.username(), db.password());
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = jdbc();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String scalar(String sql) throws Exception {
        return await(pool.preparedQuery(sql).execute(Tuple.tuple()))
                .iterator()
                .next()
                .getString(0);
    }

    /** Runs a store or service call on a Vert.x context, which deadline-bounded transactions require. */
    private static <T> T call(Supplier<Future<T>> operation) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        context.runOnContext(ignored -> operation.get().onComplete(ar -> {
            if (ar.succeeded()) {
                result.complete(ar.result());
            } else {
                result.completeExceptionally(ar.cause());
            }
        }));
        return result.get(10, TimeUnit.SECONDS);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
