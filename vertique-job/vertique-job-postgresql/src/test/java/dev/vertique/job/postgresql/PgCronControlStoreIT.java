// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.util.UUIDV7;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import dev.vertique.job.control.CronControlState;
import dev.vertique.job.control.CronControlStore.ChangeOutcome;
import dev.vertique.job.control.CronControlStore.ManualOutcome;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration tests for {@link PgCronControlStore} against PostgreSQL: revision-checked changes, the resume boundary,
 * nominal and manual admission under the control row lock, receipts, rollback and lock timeouts. Races are made
 * deterministic by holding the row lock on a second connection.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class PgCronControlStoreIT {

    static final PostgresContainer db =
            new PostgresContainer().withDatabaseName("cron_control_test").withMigration("classpath:db/migration/job");

    private static final String JOB = "a/b";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    static Pool pool;
    static Context context;
    static PgJobRepository repository;
    static PgCronControlStore store;

    @BeforeAll
    static void setUp(Vertx vertx) {
        DbPoolConfig config = db.toPoolConfig();
        pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(6))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password()))
                .using(vertx)
                .build();
        context = vertx.getOrCreateContext();
        repository = new PgJobRepository(pool, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node");
        store = new PgCronControlStore(repository, repository, DbSchemas.empty());
    }

    @AfterAll
    static void tearDown() {
        if (pool != null) {
            pool.close();
        }
    }

    @BeforeEach
    void reset() throws Exception {
        await(pool.query("TRUNCATE TABLE job_executions, job_cron_controls CASCADE")
                .execute());
        call(() -> store.provision(List.of(JOB), TIMEOUT));
    }

    // --- Provisioning and reads ---

    @Test
    @DisplayName("a provisioned job starts active at revision 0 with no resume boundary or receipt")
    void provisionedState() throws Exception {
        assertEquals(new CronControlState(false, 0, null, null), find());
    }

    @Test
    @DisplayName("provisioning again does not reset an existing row")
    void provisioningPreservesState() throws Exception {
        change(0, true);

        call(() -> store.provision(List.of(JOB), TIMEOUT));

        CronControlState state = find();
        assertTrue(state.paused());
        assertEquals(1, state.revision());
    }

    @Test
    @DisplayName("a job without a control row fails closed on every operation")
    void missingRow() {
        assertThrows(ExecutionException.class, () -> call(() -> store.find("unknown", TIMEOUT)));
        assertThrows(ExecutionException.class, () -> call(() -> store.change("unknown", 0, true, TIMEOUT)));
        assertThrows(ExecutionException.class, () -> call(() -> store.admitTick(nominal("unknown", tick()), TIMEOUT)));
        assertThrows(
                ExecutionException.class,
                () -> call(() -> store.admitManual(manual("unknown"), 0, UUID.randomUUID(), TIMEOUT)));
    }

    @Test
    @DisplayName("the store is bound only to its own worker and node identity")
    void boundToWorker() {
        assertTrue(store.isBoundTo(repository, "test-node"));
        assertFalse(store.isBoundTo(repository, "other-node"));
        assertFalse(store.isBoundTo(
                new PgJobRepository(pool, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"), "test-node"));
    }

    // --- Pause and resume ---

    @Test
    @DisplayName("pause advances the revision once, and pausing again at the new revision changes nothing")
    void pause() throws Exception {
        ChangeOutcome.Applied paused = assertInstanceOf(ChangeOutcome.Applied.class, change(0, true));
        assertTrue(paused.changed());
        assertEquals(1, paused.state().revision());

        ChangeOutcome.Applied again = assertInstanceOf(ChangeOutcome.Applied.class, change(1, true));
        assertFalse(again.changed());
        assertEquals(1, again.state().revision());
    }

    @Test
    @DisplayName("a stale revision is refused whichever flag it asks for")
    void staleChange() throws Exception {
        change(0, true);

        assertInstanceOf(ChangeOutcome.Stale.class, change(0, true));
        assertInstanceOf(ChangeOutcome.Stale.class, change(0, false));
    }

    @Test
    @DisplayName("an exhausted revision cannot change")
    void exhaustedRevision() throws Exception {
        await(pool.query("UPDATE job_cron_controls SET revision = 9223372036854775807")
                .execute());

        assertInstanceOf(ChangeOutcome.Stale.class, change(Long.MAX_VALUE, true));
    }

    @Test
    @DisplayName("resume sets the boundary to database time read after the lock wait")
    void resumeBoundaryFollowsLockWait() throws Exception {
        change(0, true);
        Held held = holdRow();
        Future<ChangeOutcome> resume = start(() -> store.change(JOB, 1, false, TIMEOUT));
        Thread.sleep(400);
        assertFalse(resume.isComplete());
        Instant beforeRelease = await(pool.query("SELECT clock_timestamp() AS t")
                .execute()
                .map(rows -> rows.iterator().next().getOffsetDateTime("t").toInstant()));

        held.commit();

        ChangeOutcome.Applied applied = assertInstanceOf(ChangeOutcome.Applied.class, await(resume));
        assertFalse(applied.state().paused());
        assertFalse(applied.state().resumedAt().isBefore(beforeRelease));
    }

    @Test
    @DisplayName("resume never moves the boundary backwards")
    void resumeBoundaryIsMonotone() throws Exception {
        change(0, true);
        Instant future = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        await(pool.preparedQuery("UPDATE job_cron_controls SET resumed_at = $1")
                .execute(Tuple.of(future.atOffset(java.time.ZoneOffset.UTC))));

        ChangeOutcome.Applied applied = assertInstanceOf(ChangeOutcome.Applied.class, change(1, false));

        assertEquals(future, applied.state().resumedAt());
    }

    // --- Nominal admission ---

    @Test
    @DisplayName("a tick is elected once and does not change the revision")
    void tickElection() throws Exception {
        Instant tick = tick();

        assertTrue(call(() -> store.admitTick(nominal(JOB, tick), TIMEOUT)).isPresent());
        assertTrue(call(() -> store.admitTick(nominal(JOB, tick), TIMEOUT)).isEmpty());

        assertEquals(1, executionCount());
        assertEquals(0, find().revision());
    }

    @Test
    @DisplayName("a paused job admits no tick")
    void pausedTick() throws Exception {
        change(0, true);

        assertTrue(call(() -> store.admitTick(nominal(JOB, tick()), TIMEOUT)).isEmpty());
        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a tick at or before the resume boundary is refused and a later one is admitted")
    void resumeFloor() throws Exception {
        change(0, true);
        ChangeOutcome.Applied applied = assertInstanceOf(ChangeOutcome.Applied.class, change(1, false));
        Instant boundary = applied.state().resumedAt();

        assertTrue(call(() -> store.admitTick(nominal(JOB, boundary), TIMEOUT)).isEmpty());
        assertTrue(call(() -> store.admitTick(nominal(JOB, boundary.minusSeconds(60)), TIMEOUT))
                .isEmpty());
        assertTrue(call(() -> store.admitTick(nominal(JOB, boundary.plusSeconds(1)), TIMEOUT))
                .isPresent());
        assertEquals(1, executionCount());
    }

    @Test
    @DisplayName("a tick waiting on the row lock loses to a pause that commits first")
    void pauseWinsAgainstWaitingTick() throws Exception {
        Held held = holdRow();
        Future<Optional<UUID>> admission = start(() -> store.admitTick(nominal(JOB, tick()), TIMEOUT));
        Thread.sleep(300);
        assertFalse(admission.isComplete());

        await(held.connection
                .query("UPDATE job_cron_controls SET paused = TRUE, revision = revision + 1")
                .execute());
        held.commit();

        assertTrue(await(admission).isEmpty());
        assertEquals(0, executionCount());
    }

    // --- Manual admission ---

    @Test
    @DisplayName("an admission commits the execution and the receipt together")
    void manualAdmission() throws Exception {
        UUID requestId = UUID.randomUUID();
        JobExecution execution = manual(JOB);

        ManualOutcome.Admitted admitted = assertInstanceOf(
                ManualOutcome.Admitted.class, call(() -> store.admitManual(execution, 0, requestId, TIMEOUT)));

        CronControlState.Receipt expected = new CronControlState.Receipt(requestId, 0, 1, execution.id());
        assertEquals(expected, admitted.receipt());
        assertEquals(new CronControlState(false, 1, null, expected), find());
        Row row = await(pool.query("SELECT * FROM job_executions").execute().map(rows -> rows.iterator()
                .next()));
        assertEquals(execution.id(), row.getUUID("id"));
        assertEquals("PROCESSING", row.getString("state"));
        assertEquals("test-node", row.getString("locked_by"));
        assertNull(row.getOffsetDateTime("scheduled_at"));
    }

    @Test
    @DisplayName("a manual run does not occupy a nominal slot")
    void manualLeavesTickFree() throws Exception {
        call(() -> store.admitManual(manual(JOB), 0, UUID.randomUUID(), TIMEOUT));
        call(() -> store.admitManual(manual(JOB), 1, UUID.randomUUID(), TIMEOUT));

        assertTrue(call(() -> store.admitTick(nominal(JOB, tick()), TIMEOUT)).isPresent());
        assertEquals(3, executionCount());
    }

    @Test
    @DisplayName("the identical request replays after a pause and after its execution was purged")
    void replay() throws Exception {
        UUID requestId = UUID.randomUUID();
        JobExecution execution = manual(JOB);
        call(() -> store.admitManual(execution, 0, requestId, TIMEOUT));
        change(1, true);
        await(pool.query("DELETE FROM job_executions").execute());

        ManualOutcome.Replayed replayed = assertInstanceOf(
                ManualOutcome.Replayed.class, call(() -> store.admitManual(manual(JOB), 0, requestId, TIMEOUT)));

        assertEquals(execution.id(), replayed.receipt().executionId());
        assertEquals(1, replayed.receipt().admittedRevision());
        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a paused job refuses a fresh request at the current revision")
    void pausedManual() throws Exception {
        change(0, true);

        assertInstanceOf(
                ManualOutcome.Paused.class, call(() -> store.admitManual(manual(JOB), 1, UUID.randomUUID(), TIMEOUT)));
        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a request whose receipt was replaced is stale")
    void replacedReceipt() throws Exception {
        UUID first = UUID.randomUUID();
        call(() -> store.admitManual(manual(JOB), 0, first, TIMEOUT));
        call(() -> store.admitManual(manual(JOB), 1, UUID.randomUUID(), TIMEOUT));

        assertInstanceOf(ManualOutcome.Stale.class, call(() -> store.admitManual(manual(JOB), 0, first, TIMEOUT)));
        assertEquals(2, executionCount());
    }

    @Test
    @DisplayName("the same request id with the current revision is a new request")
    void reusedRequestId() throws Exception {
        UUID requestId = UUID.randomUUID();
        call(() -> store.admitManual(manual(JOB), 0, requestId, TIMEOUT));

        assertInstanceOf(
                ManualOutcome.Admitted.class, call(() -> store.admitManual(manual(JOB), 1, requestId, TIMEOUT)));
        assertEquals(2, executionCount());
    }

    @Test
    @DisplayName("two concurrent submissions of one request admit once and replay once")
    void concurrentSameRequest() throws Exception {
        UUID requestId = UUID.randomUUID();
        Held held = holdRow();
        Future<ManualOutcome> first = start(() -> store.admitManual(manual(JOB), 0, requestId, TIMEOUT));
        Future<ManualOutcome> second = start(() -> store.admitManual(manual(JOB), 0, requestId, TIMEOUT));
        Thread.sleep(300);

        held.commit();

        List<ManualOutcome> outcomes = List.of(await(first), await(second));
        assertEquals(
                1,
                outcomes.stream()
                        .filter(ManualOutcome.Admitted.class::isInstance)
                        .count());
        assertEquals(
                1,
                outcomes.stream()
                        .filter(ManualOutcome.Replayed.class::isInstance)
                        .count());
        assertEquals(1, executionCount());
    }

    @Test
    @DisplayName("two concurrent requests at one revision admit once and conflict once")
    void concurrentDistinctRequests() throws Exception {
        Held held = holdRow();
        Future<ManualOutcome> first = start(() -> store.admitManual(manual(JOB), 0, UUID.randomUUID(), TIMEOUT));
        Future<ManualOutcome> second = start(() -> store.admitManual(manual(JOB), 0, UUID.randomUUID(), TIMEOUT));
        Thread.sleep(300);

        held.commit();

        List<ManualOutcome> outcomes = List.of(await(first), await(second));
        assertEquals(
                1,
                outcomes.stream()
                        .filter(ManualOutcome.Admitted.class::isInstance)
                        .count());
        assertEquals(
                1,
                outcomes.stream().filter(ManualOutcome.Stale.class::isInstance).count());
        assertEquals(1, executionCount());
    }

    @Test
    @DisplayName("a failure writing the receipt rolls back the execution insert")
    void receiptFailureRollsBack() throws Exception {
        await(pool.query("CREATE FUNCTION reject_cron_receipt() RETURNS trigger LANGUAGE plpgsql"
                        + " AS $$ BEGIN RAISE EXCEPTION 'injected'; END $$")
                .execute());
        await(pool.query("CREATE TRIGGER reject_cron_receipt BEFORE UPDATE ON job_cron_controls"
                        + " FOR EACH ROW EXECUTE FUNCTION reject_cron_receipt()")
                .execute());
        try {
            assertThrows(
                    ExecutionException.class,
                    () -> call(() -> store.admitManual(manual(JOB), 0, UUID.randomUUID(), TIMEOUT)));
            assertEquals(0, executionCount());
            assertEquals(new CronControlState(false, 0, null, null), find());
        } finally {
            await(pool.query("DROP TRIGGER reject_cron_receipt ON job_cron_controls")
                    .execute());
            await(pool.query("DROP FUNCTION reject_cron_receipt()").execute());
        }
    }

    @Test
    @DisplayName("an admission blocked on the row lock past its timeout fails and leaves nothing behind")
    void lockTimeout() throws Exception {
        Held held = holdRow();
        try {
            assertThrows(
                    ExecutionException.class,
                    () -> call(() -> store.admitManual(manual(JOB), 0, UUID.randomUUID(), Duration.ofMillis(500))));
        } finally {
            held.commit();
        }

        assertEquals(new CronControlState(false, 0, null, null), find());
        assertEquals(0, executionCount());
    }

    // --- Helpers ---

    /** The row lock held by a transaction on its own connection. */
    private record Held(SqlConnection connection, Transaction transaction) {
        void commit() throws Exception {
            await(transaction.commit());
            await(connection.close());
        }
    }

    private static Held holdRow() throws Exception {
        SqlConnection connection = await(pool.getConnection());
        Transaction transaction = await(connection.begin());
        await(connection
                .preparedQuery("SELECT 1 FROM job_cron_controls WHERE job_id = $1 FOR UPDATE")
                .execute(Tuple.of(JOB)));
        return new Held(connection, transaction);
    }

    /** Starts a store call on a Vert.x context, which deadline-bounded transactions require. */
    private static <T> Future<T> start(Supplier<Future<T>> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        context.runOnContext(ignored -> operation.get().onComplete(ar -> {
            if (ar.succeeded()) {
                result.complete(ar.result());
            } else {
                result.completeExceptionally(ar.cause());
            }
        }));
        return Future.fromCompletionStage(result);
    }

    private static <T> T call(Supplier<Future<T>> operation) throws Exception {
        return await(start(operation));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private static CronControlState find() throws Exception {
        return call(() -> store.find(JOB, TIMEOUT));
    }

    private static ChangeOutcome change(long expectedRevision, boolean paused) throws Exception {
        return call(() -> store.change(JOB, expectedRevision, paused, TIMEOUT));
    }

    private static long executionCount() throws Exception {
        return await(pool.query("SELECT COUNT(*) FROM job_executions")
                .execute()
                .map(rows -> rows.iterator().next().getLong(0)));
    }

    private static Instant tick() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS);
    }

    private static JobExecution nominal(String jobId, Instant scheduledAt) {
        return execution(UUID.randomUUID(), jobId, scheduledAt);
    }

    private static JobExecution manual(String jobId) {
        return execution(UUIDV7.randomUUID(), jobId, null);
    }

    private static JobExecution execution(UUID id, String jobId, Instant scheduledAt) {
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
}
