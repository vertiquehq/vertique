// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.context.DurableMetadata;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository.ChangeOutcome;
import dev.vertique.job.CronRepository.ManualOutcome;
import dev.vertique.job.CronRepository.TickOutcome;
import dev.vertique.job.JobAttribution;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.authz.PrincipalKey;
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
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Integration tests for {@link PgCronRepository} against PostgreSQL: promotion of schedule rows, revision-checked
 * changes and the schedules they return, the resume boundary, schedule reads with their control fields, ownership of those fields against supplied values, nominal and manual admission under the schedule
 * row lock and lock timeouts. Races are made deterministic by holding the row lock on a
 * second connection.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class PgCronRepositoryIT {

    static final PostgresContainer db =
            new PostgresContainer().withDatabaseName("cron_control_test").withMigration("classpath:db/migration/job");

    private static final String JOB = "a/b";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Instant FABRICATED_BOUNDARY = Instant.parse("2099-01-01T00:00:00Z");

    static Pool pool;
    static Context context;
    static PgJobRepository repository;
    static PgCronRepository store;

    @BeforeAll
    static void setUp(Vertx vertx) {
        pool = openPool(vertx, new PoolOptions().setMaxSize(6));
        context = vertx.getOrCreateContext();
        repository = new PgJobRepository(pool, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node");
        store = new PgCronRepository(repository);
    }

    private static Pool openPool(Vertx vertx, PoolOptions options) {
        DbPoolConfig config = db.toPoolConfig();
        return PgBuilder.pool()
                .with(options)
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password()))
                .using(vertx)
                .build();
    }

    @Test
    void saturatedPoolRefusesBeforeManagedDeadlineAndLateConnectionCannotElect(Vertx vertx) throws Exception {
        assertLateConnectionCannotElect(
                vertx,
                (isolated, candidate) -> isolated.admitManagedTick(candidate, Duration.ofSeconds(2)),
                (isolated, candidate) -> isolated.admitManagedTick(candidate, TIMEOUT));
    }

    @Test
    @DisplayName("an ordinary election behind a saturated pool is refused, and its late connection cannot elect")
    void saturatedPoolRefusesBeforeOrdinaryDeadlineAndLateConnectionCannotElect(Vertx vertx) throws Exception {
        assertLateConnectionCannotElect(vertx, PgCronRepository::electTick, PgCronRepository::electTick);
    }

    /**
     * Holds the pool's only connection until {@code refused} has answered, and returns it at once, while part of the
     * two-second budget is still left. {@code elected} then admits the same candidate on the free pool.
     */
    private static void assertLateConnectionCannotElect(
            Vertx vertx,
            BiFunction<PgCronRepository, JobExecution, Future<TickOutcome>> refused,
            BiFunction<PgCronRepository, JobExecution, Future<TickOutcome>> elected)
            throws Exception {
        Pool one = openPool(vertx, new PoolOptions().setMaxSize(1));
        try {
            PgCronRepository isolated = new PgCronRepository(
                    new PgJobRepository(one, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
            JobExecution candidate = nominal(JOB, tick());
            SqlConnection held = await(one.getConnection());
            try {
                Future<TickOutcome> attempt = start(() -> refused.apply(isolated, candidate));
                assertEquals(
                        TickOutcome.NOT_READY,
                        attempt.toCompletionStage().toCompletableFuture().get(3, TimeUnit.SECONDS));
            } finally {
                await(held.close());
            }
            // The one connection serializes this query behind the expired attempt.
            await(one.query("SELECT 1").execute());
            assertEquals(0, executionCount());
            assertEquals(0, ownerCount());
            assertEquals(TickOutcome.ELECTED, call(() -> elected.apply(isolated, candidate)));
            assertEquals(1, executionCount());
            assertEquals(1, ownerCount());
        } finally {
            await(one.close());
        }
    }

    private static long ownerCount() throws Exception {
        return await(pool.query("SELECT COUNT(*) FROM job_cron_owners")
                .execute()
                .map(rows -> rows.iterator().next().getLong(0)));
    }

    @Test
    void fullWaitQueueDefersAnUnstartedAdmission(Vertx vertx) throws Exception {
        Pool bounded = openPool(vertx, new PoolOptions().setMaxSize(1).setMaxWaitQueueSize(1));
        try {
            PgCronRepository isolated = new PgCronRepository(
                    new PgJobRepository(bounded, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
            SqlConnection held = await(bounded.getConnection());
            Future<SqlConnection> queued = bounded.getConnection();
            try {
                assertEquals(TickOutcome.NOT_READY, call(() -> isolated.electTick(nominal(JOB, tick()))));
                assertEquals(0, executionCount());
            } finally {
                await(held.close());
                await(await(queued).close());
            }
        } finally {
            await(bounded.close());
        }
    }

    @Test
    void setupConsumesDeadlineBeforeFirstStatement() throws Exception {
        Pool slow = org.mockito.Mockito.mock(Pool.class);
        SqlConnection conn = org.mockito.Mockito.mock(SqlConnection.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        org.mockito.Mockito.when(
                        conn.query(org.mockito.ArgumentMatchers.anyString()).execute())
                .thenAnswer(call -> {
                    // Complete setup on the same context before the delayed transaction timer gets a turn.
                    Thread.sleep(100);
                    return Future.succeededFuture();
                });
        org.mockito.Mockito.when(slow.withTransaction(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> {
                    java.util.function.Function<SqlConnection, Future<Object>> work = call.getArgument(0);
                    return work.apply(conn);
                });
        PgCronRepository isolated = new PgCronRepository(
                new PgJobRepository(slow, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
        assertEquals(
                TickOutcome.NOT_READY,
                call(() -> isolated.admitManagedTick(nominal(JOB, tick()), Duration.ofMillis(50))));
        org.mockito.Mockito.verify(conn, org.mockito.Mockito.never())
                .preparedQuery(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void connectionRefusedBeforeWorkDefersTheNominalTick() throws Exception {
        Pool unavailable = org.mockito.Mockito.mock(Pool.class);
        org.mockito.Mockito.when(unavailable.withTransaction(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Future.failedFuture(new java.net.ConnectException("refused")));
        PgCronRepository isolated = new PgCronRepository(
                new PgJobRepository(unavailable, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
        JobExecution candidate = nominal(JOB, tick());
        assertEquals(TickOutcome.NOT_READY, call(() -> isolated.electTick(candidate)));
        assertEquals(TickOutcome.NOT_READY, call(() -> isolated.admitManagedTick(candidate, TIMEOUT)));
        assertEquals(0, executionCount());
    }

    @Test
    void exhaustedServerConnectionsDeferBeforeWork() throws Exception {
        Pool full = org.mockito.Mockito.mock(Pool.class);
        org.mockito.Mockito.when(full.withTransaction(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Future.failedFuture(
                        new io.vertx.pgclient.PgException("too many connections", "FATAL", "53300", null)));
        PgCronRepository isolated = new PgCronRepository(
                new PgJobRepository(full, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
        assertEquals(TickOutcome.NOT_READY, call(() -> isolated.electTick(nominal(JOB, tick()))));
    }

    @Test
    void deadlineBeforeWorkDoesNotConsumeTheMissedTick() throws Exception {
        Pool slow = org.mockito.Mockito.mock(Pool.class);
        org.mockito.Mockito.when(slow.withTransaction(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Future.failedFuture(
                        new dev.vertique.db.exception.TransactionDeadlineExceededException("pool wait")));
        PgCronRepository isolated = new PgCronRepository(
                new PgJobRepository(slow, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
        assertEquals(TickOutcome.NOT_READY, call(() -> isolated.electTick(nominal(JOB, tick()))));
    }

    @Test
    void connectionLostAfterCommitDoesNotInviteAnotherAttempt() throws Exception {
        Pool lost = org.mockito.Mockito.mock(Pool.class);
        org.mockito.Mockito.when(lost.withTransaction(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    java.util.function.Function<SqlConnection, Future<Object>> work = invocation.getArgument(0);
                    return pool.withTransaction(work)
                            .compose(ignored ->
                                    Future.failedFuture(new java.net.ConnectException("lost acknowledgement")));
                });
        PgCronRepository isolated = new PgCronRepository(
                new PgJobRepository(lost, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
        JobExecution candidate = nominal(JOB, tick());
        ExecutionException error =
                assertThrows(ExecutionException.class, () -> call(() -> isolated.admitManagedTick(candidate, TIMEOUT)));
        org.junit.jupiter.api.Assertions.assertInstanceOf(
                dev.vertique.db.exception.ConnectionException.class, error.getCause());
        assertEquals(1, executionCount());
    }

    @AfterAll
    static void tearDown() {
        if (pool != null) {
            pool.close();
        }
    }

    @BeforeEach
    void reset() throws Exception {
        await(pool.query("TRUNCATE TABLE job_executions, job_schedules, job_cron_owners CASCADE")
                .execute());
        await(repository.serverHeartbeat("test-node", Duration.ofHours(1)));
        provision(JOB);
    }

    // --- Provisioning and reads ---

    @Test
    @DisplayName("an incomplete provisioning batch fails and rolls back every new schedule")
    void incompleteProvisioning() throws Exception {
        await(pool.query("""
                CREATE FUNCTION skip_schedule() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN IF NEW.job_id = 'skip' THEN RETURN NULL; END IF; RETURN NEW; END $$;
                CREATE TRIGGER skip_schedule BEFORE INSERT ON job_schedules
                    FOR EACH ROW EXECUTE FUNCTION skip_schedule()
                """).execute());
        try {
            assertThrows(
                    ExecutionException.class,
                    () -> call(() -> store.provision(List.of(definition("first"), definition("skip")), TIMEOUT)));
            assertEquals(
                    0,
                    await(pool.query("SELECT job_id FROM job_schedules WHERE job_id IN ('first', 'skip')")
                                    .execute())
                            .size());
        } finally {
            await(pool.query("DROP FUNCTION skip_schedule() CASCADE").execute());
        }
    }

    @Test
    @DisplayName("a new schedule is provisioned active at revision 0 with no resume boundary")
    void provisionedState() throws Exception {
        assertControl(true, 0L, null, find());
        assertTrue(scheduleRow(JOB).getBoolean("enabled"));
    }

    @Test
    @DisplayName("promoting an unmanaged schedule derives paused from its stored enabled flag")
    void promotionPreservesDisabled() throws Exception {
        call(() -> store.saveSchedule(definition("legacy", "0 0 1 * * *", false, null)));

        provision("legacy");

        assertControl(false, 0L, null, find("legacy"));
        assertFalse(scheduleRow("legacy").getBoolean("enabled"));
    }

    @Test
    @DisplayName("promoting an unmanaged schedule keeps its recorded fire time")
    void promotionPreservesHistory() throws Exception {
        Instant fired = tick();
        call(() -> store.saveSchedule(definition("legacy", "0 0 1 * * *", true, null)));
        call(() -> store.updateScheduleFireTimes("legacy", fired, fired.plusSeconds(60)));

        provision("legacy");

        assertEquals(
                fired, scheduleRow("legacy").getOffsetDateTime("last_fired_at").toInstant());
    }

    @Test
    @DisplayName("provisioning again resets neither the pause nor the revision")
    void provisioningPreservesPause() throws Exception {
        change(0, true);

        provision(JOB);

        assertControl(false, 1L, null, find());
    }

    @Test
    @DisplayName("provisioning again does not move the resume boundary")
    void provisioningPreservesResumeBoundary() throws Exception {
        change(0, true);
        change(1, false);
        CronJobSchedule resumed = find();

        provision(JOB);

        assertEquals(resumed, find());
    }

    @Test
    @DisplayName("a promotion blocked on the row lock past its timeout fails and leaves the schedule unmanaged")
    void promotionLockTimeout() throws Exception {
        call(() -> store.saveSchedule(definition("legacy", "0 0 1 * * *", true, null)));
        Held held = holdRow("legacy");
        try {
            assertThrows(
                    ExecutionException.class,
                    () -> call(() -> store.provision(List.of(definition("legacy")), Duration.ofMillis(500))));
        } finally {
            held.commit();
        }

        assertNull(scheduleRow("legacy").getLong("revision"));
    }

    @Test
    @DisplayName("a promotion that waited behind another one does not reset the state it finds")
    void promotionWaitingBehindAnother() throws Exception {
        call(() -> store.saveSchedule(definition("legacy", "0 0 1 * * *", true, null)));
        Held held = holdRow("legacy");
        await(held.connection
                .query("UPDATE job_schedules SET enabled = FALSE, revision = 1 WHERE job_id = 'legacy'")
                .execute());
        Future<Void> promotion = start(() -> store.provision(List.of(definition("legacy")), TIMEOUT));
        awaitLockWaiter();

        held.commit();

        await(promotion);
        assertControl(false, 1L, null, find("legacy"));
    }

    @Test
    @DisplayName("a job without a schedule row fails closed")
    void missingRow() {
        assertThrows(ExecutionException.class, () -> call(() -> store.change("unknown", 0, true, TIMEOUT)));
        assertThrows(
                ExecutionException.class,
                () -> call(() -> store.admitManagedTick(nominal("unknown", tick()), TIMEOUT)));
    }

    @Test
    @DisplayName("an unmanaged schedule fails closed and is left unchanged")
    void unmanagedRow() throws Exception {
        call(() -> store.saveSchedule(definition("unmanaged", "0 0 1 * * *", true, null)));

        assertThrows(ExecutionException.class, () -> call(() -> store.change("unmanaged", 0, true, TIMEOUT)));
        assertThrows(
                ExecutionException.class,
                () -> call(() -> store.admitManagedTick(nominal("unmanaged", tick()), TIMEOUT)));

        Row row = scheduleRow("unmanaged");
        assertTrue(row.getBoolean("enabled"));
        assertNull(row.getLong("revision"));
        assertNull(row.getOffsetDateTime("resumed_at"));
        assertEquals(0, executionCount());
    }

    // --- Schedule reads ---

    @Test
    @DisplayName("a managed schedule is read with its definition, fire times and control fields")
    void readManaged() throws Exception {
        Instant fired = tick();
        Instant next = fired.plusSeconds(60);
        call(() -> store.updateScheduleFireTimes(JOB, fired, next));

        CronJobSchedule expected = new CronJobSchedule(
                JOB,
                "0 0 1 * * *",
                null,
                "service:test.op",
                "SINGLE_INSTANCE",
                "UTC",
                true,
                "SKIP",
                true,
                fired,
                next,
                0L,
                null);

        assertEquals(Optional.of(expected), call(() -> store.findSchedule(JOB)));
        assertEquals(Optional.of(expected), call(() -> store.findSchedule(JOB, TIMEOUT)));
    }

    @Test
    @DisplayName("a paused schedule is read as disabled at its advanced revision")
    void readPaused() throws Exception {
        change(0, true);

        CronJobSchedule read = call(() -> store.findSchedule(JOB)).orElseThrow();

        assertTrue(read.managed());
        assertControl(false, 1L, null, read);
        assertEquals(Optional.of(read), call(() -> store.findSchedule(JOB, TIMEOUT)));
    }

    @Test
    @DisplayName("a resumed schedule is read as enabled with its stored resume boundary")
    void readResumed() throws Exception {
        change(0, true);
        change(1, false);
        Instant stored = scheduleRow(JOB).getOffsetDateTime("resumed_at").toInstant();

        CronJobSchedule read = call(() -> store.findSchedule(JOB)).orElseThrow();

        assertControl(true, 2L, stored, read);
        assertEquals(Optional.of(read), call(() -> store.findSchedule(JOB, TIMEOUT)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("an unmanaged schedule is read with null control fields, whatever its enabled flag")
    void readUnmanaged(boolean enabled) throws Exception {
        call(() -> store.saveSchedule(definition("unmanaged", "0 0 1 * * *", enabled, null)));

        CronJobSchedule expected = definition("unmanaged", "0 0 1 * * *", enabled, null);

        assertFalse(expected.managed());
        assertEquals(Optional.of(expected), call(() -> store.findSchedule("unmanaged")));
        assertEquals(Optional.of(expected), call(() -> store.findSchedule("unmanaged", TIMEOUT)));
    }

    @Test
    @DisplayName("revision zero is managed, while the same definition without a revision is not")
    void revisionZeroIsManaged() throws Exception {
        call(() -> store.saveSchedule(definition("unmanaged", "0 0 1 * * *", true, null)));

        CronJobSchedule unmanaged = find("unmanaged");
        assertNull(unmanaged.revision());
        assertFalse(unmanaged.managed());

        provision("unmanaged");

        CronJobSchedule promoted = find("unmanaged");
        assertEquals(0L, promoted.revision());
        assertTrue(promoted.managed());
    }

    @Test
    @DisplayName("a job without a schedule row reads as empty")
    void readMissing() throws Exception {
        assertTrue(call(() -> store.findSchedule("unknown")).isEmpty());
        assertTrue(call(() -> store.findSchedule("unknown", TIMEOUT)).isEmpty());
    }

    @Test
    @DisplayName("a bounded schedule read blocked past its timeout fails")
    void readLockTimeout() throws Exception {
        SqlConnection connection = await(pool.getConnection());
        Held held = new Held(connection, await(connection.begin()));
        try {
            await(connection
                    .query("LOCK TABLE job_schedules IN ACCESS EXCLUSIVE MODE")
                    .execute());
            assertThrows(ExecutionException.class, () -> call(() -> store.findSchedule(JOB, Duration.ofMillis(500))));
        } finally {
            held.commit();
        }
    }

    // --- Pause and resume ---

    @Test
    @DisplayName("pause advances the revision once, and pausing again at the new revision changes nothing")
    void pause() throws Exception {
        ChangeOutcome.Applied paused = assertInstanceOf(ChangeOutcome.Applied.class, change(0, true));
        assertEquals(1L, paused.schedule().revision());

        ChangeOutcome.Applied again = assertInstanceOf(ChangeOutcome.Applied.class, change(1, true));
        assertEquals(1L, again.schedule().revision());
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
        await(pool.query("UPDATE job_schedules SET revision = 9223372036854775807")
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
        assertTrue(applied.schedule().enabled());
        assertFalse(applied.schedule().resumedAt().isBefore(beforeRelease));
    }

    @Test
    @DisplayName("resume never moves the boundary backwards")
    void resumeBoundaryIsMonotone() throws Exception {
        change(0, true);
        Instant future = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        await(pool.preparedQuery("UPDATE job_schedules SET resumed_at = $1")
                .execute(Tuple.of(future.atOffset(java.time.ZoneOffset.UTC))));

        ChangeOutcome.Applied applied = assertInstanceOf(ChangeOutcome.Applied.class, change(1, false));

        assertEquals(future, applied.schedule().resumedAt());
    }

    // --- Schedules returned by a change ---

    @Test
    @DisplayName("a pause returns the full stored schedule, including definition and fire times")
    void pauseReturnsStoredSchedule() throws Exception {
        Instant fired = tick();
        Instant next = fired.plusSeconds(60);
        call(() -> store.updateScheduleFireTimes(JOB, fired, next));

        ChangeOutcome.Applied applied = assertInstanceOf(ChangeOutcome.Applied.class, change(0, true));

        CronJobSchedule expected = new CronJobSchedule(
                JOB,
                "0 0 1 * * *",
                null,
                "service:test.op",
                "SINGLE_INSTANCE",
                "UTC",
                false,
                "SKIP",
                true,
                fired,
                next,
                1L,
                null);
        assertEquals(expected, applied.schedule());
        assertEquals(Optional.of(expected), call(() -> store.findSchedule(JOB)));
        assertEquals(Optional.of(expected), call(() -> store.findSchedule(JOB, TIMEOUT)));
    }

    @Test
    @DisplayName("a resume returns the full stored schedule with the boundary it wrote")
    void resumeReturnsStoredSchedule() throws Exception {
        Instant fired = tick();
        Instant next = fired.plusSeconds(60);
        call(() -> store.updateScheduleFireTimes(JOB, fired, next));
        change(0, true);

        ChangeOutcome.Applied applied = assertInstanceOf(ChangeOutcome.Applied.class, change(1, false));

        Instant boundary = scheduleRow(JOB).getOffsetDateTime("resumed_at").toInstant();
        CronJobSchedule expected = new CronJobSchedule(
                JOB,
                "0 0 1 * * *",
                null,
                "service:test.op",
                "SINGLE_INSTANCE",
                "UTC",
                true,
                "SKIP",
                true,
                fired,
                next,
                2L,
                boundary);
        assertEquals(expected, applied.schedule());
        assertEquals(Optional.of(expected), call(() -> store.findSchedule(JOB)));
        assertEquals(Optional.of(expected), call(() -> store.findSchedule(JOB, TIMEOUT)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a change to the flag already stored returns the full schedule and writes nothing")
    void noOpReturnsStoredSchedule(boolean paused) throws Exception {
        Instant fired = tick();
        call(() -> store.updateScheduleFireTimes(JOB, fired, fired.plusSeconds(60)));
        change(0, true);
        if (!paused) {
            change(1, false);
        }
        CronJobSchedule before = find();
        Object updatedAt = scheduleRow(JOB).getOffsetDateTime("updated_at");

        ChangeOutcome.Applied applied = assertInstanceOf(ChangeOutcome.Applied.class, change(paused ? 1 : 2, paused));

        assertEquals(before, applied.schedule());
        assertEquals(before, find());
        assertEquals(updatedAt, scheduleRow(JOB).getOffsetDateTime("updated_at"));
    }

    @Test
    @DisplayName("pause disables and keeps the resume boundary, and only a resume advances it")
    void enabledAndResumeBoundary() throws Exception {
        ChangeOutcome.Applied paused = assertInstanceOf(ChangeOutcome.Applied.class, change(0, true));
        assertControl(false, 1L, null, paused.schedule());

        ChangeOutcome.Applied resumed = assertInstanceOf(ChangeOutcome.Applied.class, change(1, false));
        Instant firstBoundary = resumed.schedule().resumedAt();
        assertNotNull(firstBoundary);
        assertControl(true, 2L, firstBoundary, resumed.schedule());

        ChangeOutcome.Applied pausedAgain = assertInstanceOf(ChangeOutcome.Applied.class, change(2, true));
        assertControl(false, 3L, firstBoundary, pausedAgain.schedule());

        ChangeOutcome.Applied resumedAgain = assertInstanceOf(ChangeOutcome.Applied.class, change(3, false));
        assertTrue(resumedAgain.schedule().enabled());
        assertEquals(4L, resumedAgain.schedule().revision());
        assertFalse(resumedAgain.schedule().resumedAt().isBefore(firstBoundary));
    }

    @Test
    @DisplayName("a late fire time update for an older fire keeps the newer fire times")
    void lateFireTimeUpdate() throws Exception {
        Instant older = tick().minusSeconds(120);
        Instant newer = older.plusSeconds(60);
        call(() -> store.updateScheduleFireTimes(JOB, newer, newer.plusSeconds(60)));

        call(() -> store.updateScheduleFireTimes(JOB, older, newer));

        assertEquals(newer, find().lastFiredAt());
        assertEquals(newer.plusSeconds(60), find().nextFireAt());
    }

    @Test
    @DisplayName("a late fire time update for an older fire takes its next fire time when that one is later")
    void lateFireTimeUpdateWithLaterNextFire() throws Exception {
        Instant older = tick().minusSeconds(120);
        Instant newer = older.plusSeconds(60);
        Instant laterNext = newer.plusSeconds(600);
        call(() -> store.updateScheduleFireTimes(JOB, newer, newer.plusSeconds(60)));

        call(() -> store.updateScheduleFireTimes(JOB, older, laterNext));

        assertEquals(newer, find().lastFiredAt());
        assertEquals(laterNext, find().nextFireAt());
    }

    @Test
    @DisplayName("a fire time update for a newer fire replaces the next fire time, even with an earlier one")
    void newerFireTimeUpdateReplacesNextFire() throws Exception {
        Instant older = tick().minusSeconds(120);
        Instant newer = older.plusSeconds(60);
        call(() -> store.updateScheduleFireTimes(JOB, older, newer.plusSeconds(600)));

        call(() -> store.updateScheduleFireTimes(JOB, newer, newer.plusSeconds(60)));

        assertEquals(newer, find().lastFiredAt());
        assertEquals(newer.plusSeconds(60), find().nextFireAt());
    }

    // --- Nominal admission ---

    @Test
    @DisplayName("a tick is elected once and does not change the revision")
    void tickElection() throws Exception {
        Instant tick = tick();

        JobExecution execution =
                nominal(JOB, tick).withInitiatedBy(JobAttribution.capture(JobAttribution.Kind.SCHEDULED, null));
        assertEquals(TickOutcome.ELECTED, call(() -> store.admitManagedTick(execution, TIMEOUT)));
        assertEquals(TickOutcome.LOST, call(() -> store.admitManagedTick(nominal(JOB, tick), TIMEOUT)));

        assertEquals(
                new JobAttribution(
                        JobAttribution.Kind.SCHEDULED,
                        new PrincipalKey(PrincipalType.SYSTEM, "system:scheduledJob"),
                        null),
                await(repository.findById(execution.id())).orElseThrow().initiatedBy());
        assertEquals(1, executionCount());
        assertEquals(0L, find().revision());
    }

    @Test
    @DisplayName("a paused job admits no tick")
    void pausedTick() throws Exception {
        change(0, true);

        assertEquals(TickOutcome.REFUSED, call(() -> store.admitManagedTick(nominal(JOB, tick()), TIMEOUT)));
        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a tick at or before the resume boundary is refused and a later one is admitted")
    void resumeFloor() throws Exception {
        change(0, true);
        ChangeOutcome.Applied applied = assertInstanceOf(ChangeOutcome.Applied.class, change(1, false));
        Instant boundary = applied.schedule().resumedAt();

        assertEquals(TickOutcome.REFUSED, call(() -> store.admitManagedTick(nominal(JOB, boundary), TIMEOUT)));
        assertEquals(
                TickOutcome.REFUSED,
                call(() -> store.admitManagedTick(nominal(JOB, boundary.minusSeconds(60)), TIMEOUT)));
        assertEquals(
                TickOutcome.ELECTED,
                call(() -> store.admitManagedTick(nominal(JOB, boundary.plusSeconds(1)), TIMEOUT)));
        assertEquals(1, executionCount());
    }

    @Test
    @DisplayName("a tick waiting on the row lock loses to a pause that commits first")
    void pauseWinsAgainstWaitingTick() throws Exception {
        Held held = holdRow();
        Future<TickOutcome> admission = start(() -> store.admitManagedTick(nominal(JOB, tick()), TIMEOUT));
        Thread.sleep(300);
        assertFalse(admission.isComplete());

        await(held.connection
                .query("UPDATE job_schedules SET enabled = FALSE, revision = revision + 1")
                .execute());
        held.commit();

        assertEquals(TickOutcome.REFUSED, await(admission));
        assertEquals(0, executionCount());
    }

    // --- Manual admission ---

    @Test
    @DisplayName("a manual run stores its execution and returns database time, without writing the schedule row")
    void manualAdmission() throws Exception {
        Instant before = databaseTime();
        Row schedule = scheduleRow(JOB);
        var initiator =
                new JobAttribution(JobAttribution.Kind.MANUAL, new PrincipalKey(PrincipalType.USER, "operator"), null);
        JobExecution execution = manual().withInitiatedBy(initiator);

        ManualOutcome.Admitted admitted = assertInstanceOf(ManualOutcome.Admitted.class, admit(execution));

        assertEquals(execution.id(), admitted.executionId());
        assertEquals(
                initiator,
                await(repository.findById(execution.id())).orElseThrow().initiatedBy());
        assertFalse(admitted.admittedAt().isBefore(before));
        assertFalse(admitted.admittedAt().isAfter(databaseTime()));
        Row stored = await(pool.query("SELECT * FROM job_executions").execute())
                .iterator()
                .next();
        assertEquals(execution.id(), stored.getUUID("id"));
        assertNull(stored.getOffsetDateTime("scheduled_at"));
        assertControl(true, 0L, null, find());
        assertEquals(schedule.getOffsetDateTime("updated_at"), scheduleRow(JOB).getOffsetDateTime("updated_at"));
    }

    @Test
    @DisplayName("repeated manual runs are separate executions and do not change the revision")
    void repeatedManualAdmission() throws Exception {
        ManualOutcome.Admitted first = assertInstanceOf(ManualOutcome.Admitted.class, admit(manual()));
        call(() -> store.release(JOB, first.executionId()));
        assertInstanceOf(ManualOutcome.Admitted.class, admit(manual()));

        assertEquals(2, executionCount());
        assertControl(true, 0L, null, find());
    }

    @Test
    @DisplayName("a manual run does not occupy a nominal slot")
    void manualLeavesTickFree() throws Exception {
        ManualOutcome.Admitted admitted = assertInstanceOf(ManualOutcome.Admitted.class, admit(manual()));
        call(() -> store.release(JOB, admitted.executionId()));

        assertEquals(TickOutcome.ELECTED, call(() -> store.admitManagedTick(nominal(JOB, tick()), TIMEOUT)));
        assertEquals(2, executionCount());
    }

    @Test
    @DisplayName("a paused job admits no manual run")
    void pausedManualAdmission() throws Exception {
        change(0, true);

        assertInstanceOf(ManualOutcome.Paused.class, admit(manual()));

        assertEquals(0, executionCount());
        assertControl(false, 1L, null, find());
    }

    @Test
    @DisplayName("a manual run waiting on the row lock loses to a pause that commits first")
    void pauseWinsAgainstWaitingManualAdmission() throws Exception {
        Held held = holdRow();
        Future<ManualOutcome> admission;
        try {
            admission = start(() -> store.admitManual(manual(), TIMEOUT));
            awaitLockWaiter();
            await(held.connection
                    .query("UPDATE job_schedules SET enabled = FALSE, revision = revision + 1")
                    .execute());
        } finally {
            held.commit();
        }

        assertInstanceOf(ManualOutcome.Paused.class, await(admission));
        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a manual admission rejects an execution with a nominal tick")
    void manualRejectsTick() throws Exception {
        // The transaction translates the failure, so only the refusal and the empty table are asserted.
        assertThrows(ExecutionException.class, () -> admit(nominal(JOB, tick())));

        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a manual admission for a job without a managed schedule row fails closed")
    void manualRequiresManagedRow() throws Exception {
        assertThrows(ExecutionException.class, () -> admit(execution(UUID.randomUUID(), "unknown", null)));
        call(() -> store.saveSchedule(definition("unmanaged", "0 0 1 * * *", true, null)));
        assertThrows(ExecutionException.class, () -> admit(execution(UUID.randomUUID(), "unmanaged", null)));

        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a commit the database refuses rolls the manual execution back")
    void manualCommitFailureRollsBack() throws Exception {
        await(pool.query("""
                CREATE FUNCTION reject_commit() RETURNS trigger LANGUAGE plpgsql
                    AS $$ BEGIN RAISE EXCEPTION 'injected'; END $$;
                CREATE CONSTRAINT TRIGGER reject_commit AFTER INSERT ON job_executions
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_commit()
                """).execute());
        try {
            assertThrows(ExecutionException.class, () -> admit(manual()));

            assertEquals(0, executionCount());
        } finally {
            await(pool.query("DROP FUNCTION reject_commit() CASCADE").execute());
        }

        assertInstanceOf(ManualOutcome.Admitted.class, admit(manual()));
    }

    // --- Definition saves ---

    @Test
    @DisplayName("a late save of an enabled definition does not lift a pause or move the revision")
    void lateSaveKeepsPause() throws Exception {
        change(0, true);

        call(() -> store.saveSchedule(definition(JOB)));

        assertControl(false, 1L, null, find());
    }

    @Test
    @DisplayName("a late save of a disabled definition does not pause an active managed schedule")
    void lateSaveKeepsActive() throws Exception {
        call(() -> store.saveSchedule(definition(JOB, "0 0 1 * * *", false, null)));

        assertControl(true, 0L, null, find());
    }

    @Test
    @DisplayName("a late save preserves the resume boundary")
    void lateSaveKeepsResumeBoundary() throws Exception {
        change(0, true);
        change(1, false);
        CronJobSchedule resumed = find();

        call(() -> store.saveSchedule(definition(JOB)));

        assertEquals(resumed, find());
    }

    @Test
    @DisplayName("a late save still updates the definition and next fire time, and keeps the recorded fire time")
    void lateSaveUpdatesDefinition() throws Exception {
        Instant fired = tick();
        Instant next = fired.plusSeconds(3600);
        call(() -> store.updateScheduleFireTimes(JOB, fired, fired.plusSeconds(60)));
        change(0, true);

        call(() -> store.saveSchedule(definition(JOB, "0 30 4 * * *", true, next)));

        Row row = scheduleRow(JOB);
        assertEquals("0 30 4 * * *", row.getString("cron_expression"));
        assertEquals(next, row.getOffsetDateTime("next_fire_at").toInstant());
        assertEquals(fired, row.getOffsetDateTime("last_fired_at").toInstant());
        assertFalse(row.getBoolean("enabled"));
    }

    @Test
    @DisplayName("a save of an unmanaged definition still takes the enabled flag")
    void unmanagedSaveTakesEnabled() throws Exception {
        call(() -> store.saveSchedule(definition("unmanaged", "0 0 1 * * *", true, null)));

        call(() -> store.saveSchedule(definition("unmanaged", "0 0 1 * * *", false, null)));

        Row row = scheduleRow("unmanaged");
        assertFalse(row.getBoolean("enabled"));
        assertNull(row.getLong("revision"));
    }

    @Test
    @DisplayName("a save waiting behind an uncommitted pause preserves the pause once it commits")
    void saveWaitingBehindPause() throws Exception {
        Held held = holdRow();
        await(held.connection
                .query("UPDATE job_schedules SET enabled = FALSE, revision = revision + 1")
                .execute());
        Future<Void> save = start(() -> store.saveSchedule(definition(JOB, "0 30 4 * * *", true, null)));
        awaitLockWaiter();

        held.commit();

        await(save);
        assertControl(false, 1L, null, find());
        assertEquals("0 30 4 * * *", scheduleRow(JOB).getString("cron_expression"));
    }

    // --- Supplied control fields ---

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a save that inserts a row ignores a supplied revision and resume boundary")
    void saveInsertIgnoresSuppliedControl(boolean enabled) throws Exception {
        call(() -> store.saveSchedule(withControl("fabricated", enabled, 42L, FABRICATED_BOUNDARY)));

        assertControl(enabled, null, null, find("fabricated"));
        Row row = scheduleRow("fabricated");
        assertNull(row.getLong("revision"));
        assertNull(row.getOffsetDateTime("resumed_at"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a save that updates an unmanaged row takes the enabled flag but no revision or resume boundary")
    void saveUpdateOfUnmanagedIgnoresSuppliedControl(boolean enabled) throws Exception {
        call(() -> store.saveSchedule(definition("unmanaged", "0 0 1 * * *", !enabled, null)));

        call(() -> store.saveSchedule(withControl("unmanaged", enabled, 42L, FABRICATED_BOUNDARY)));

        assertControl(enabled, null, null, find("unmanaged"));
        Row row = scheduleRow("unmanaged");
        assertNull(row.getLong("revision"));
        assertNull(row.getOffsetDateTime("resumed_at"));
    }

    @Test
    @DisplayName("a save that updates a paused row keeps its stored control fields over supplied ones")
    void saveUpdateOfPausedIgnoresSuppliedControl() throws Exception {
        change(0, true);
        change(1, false);
        change(2, true);
        CronJobSchedule stored = find();

        call(() -> store.saveSchedule(withControl(JOB, true, 42L, FABRICATED_BOUNDARY)));

        assertEquals(stored, find());
    }

    @Test
    @DisplayName("a save of a stale schedule read before a pause and resume does not roll either back")
    void saveOfStaleReadKeepsControl() throws Exception {
        CronJobSchedule stale = find();
        change(0, true);
        change(1, false);
        CronJobSchedule stored = find();

        call(() -> store.saveSchedule(stale));

        assertEquals(stored, find());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("provisioning a new row starts it active at revision 0, whatever control fields are supplied")
    void provisionInsertIgnoresSuppliedControl(boolean enabled) throws Exception {
        call(() -> store.provision(List.of(withControl("fabricated", enabled, 42L, FABRICATED_BOUNDARY)), TIMEOUT));

        assertControl(true, 0L, null, find("fabricated"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("promotion keeps the stored enabled flag and starts at revision 0, whatever is supplied")
    void promotionIgnoresSuppliedControl(boolean storedEnabled) throws Exception {
        call(() -> store.saveSchedule(definition("legacy", "0 0 1 * * *", storedEnabled, null)));

        call(() -> store.provision(List.of(withControl("legacy", !storedEnabled, 42L, FABRICATED_BOUNDARY)), TIMEOUT));

        assertControl(storedEnabled, 0L, null, find("legacy"));
    }

    @Test
    @DisplayName("provisioning a managed row changes nothing, whatever control fields are supplied")
    void provisionOfManagedIgnoresSuppliedControl() throws Exception {
        change(0, true);
        change(1, false);
        change(2, true);
        CronJobSchedule stored = find();

        call(() -> store.provision(List.of(withControl(JOB, true, 42L, FABRICATED_BOUNDARY)), TIMEOUT));

        assertEquals(stored, find());
    }

    // --- Deadlines ---

    @Test
    @DisplayName("a change blocked on the row lock past its timeout fails and leaves the state unchanged")
    void changeLockTimeout() throws Exception {
        Held held = holdRow();
        try {
            assertThrows(
                    ExecutionException.class, () -> call(() -> store.change(JOB, 0, true, Duration.ofMillis(500))));
        } finally {
            held.commit();
        }

        assertControl(true, 0L, null, find());
    }

    @Test
    @DisplayName("a tick blocked on the row lock past its timeout fails and admits nothing")
    void tickLockTimeout() throws Exception {
        Held held = holdRow();
        try {
            assertThrows(
                    ExecutionException.class,
                    () -> call(() -> store.admitManagedTick(nominal(JOB, tick()), Duration.ofMillis(500))));
        } finally {
            held.commit();
        }

        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a manual admission blocked on the row lock past its timeout fails and admits nothing")
    void manualLockTimeout() throws Exception {
        Held held = holdRow();
        try {
            assertThrows(
                    ExecutionException.class, () -> call(() -> store.admitManual(manual(), Duration.ofMillis(500))));
        } finally {
            held.commit();
        }

        assertEquals(0, executionCount());
    }

    @Test
    @DisplayName("a second lock wait releases the schedule row within the original admission budget")
    void manualConsecutiveLockWaits() throws Exception {
        SqlConnection tableConnection = await(pool.getConnection());
        Held table = new Held(tableConnection, await(tableConnection.begin()));
        try {
            await(tableConnection
                    .query("LOCK TABLE job_executions IN ACCESS EXCLUSIVE MODE")
                    .execute());
            Held row = holdRow();
            Future<ManualOutcome> admission;
            long started = System.nanoTime();
            try {
                admission = start(() -> store.admitManual(manual(), Duration.ofSeconds(2)));
                awaitLockWaiter();
                await(row.connection.query("SELECT pg_sleep(1.1)").execute());
            } finally {
                row.commit();
            }
            assertThrows(ExecutionException.class, () -> await(admission));
            // The local deadline can fire while PostgreSQL is still running the blocked insert.
            holdRow().commit();
            assertTrue(System.nanoTime() - started < Duration.ofMillis(2750).toNanos());
        } finally {
            table.commit();
        }

        assertEquals(0, executionCount());
    }

    // --- Helpers ---

    private static ManualOutcome admit(JobExecution execution) throws Exception {
        return call(() -> store.admitManual(execution, TIMEOUT));
    }

    private static JobExecution manual() {
        return execution(UUID.randomUUID(), JOB, null);
    }

    private static Instant databaseTime() throws Exception {
        return await(pool.query("SELECT clock_timestamp() AS t")
                .execute()
                .map(rows -> rows.iterator().next().getOffsetDateTime("t").toInstant()));
    }

    /** The row lock held by a transaction on its own connection. */
    private record Held(SqlConnection connection, Transaction transaction) {
        void commit() throws Exception {
            await(transaction.commit());
            await(connection.close());
        }
    }

    private static Held holdRow() throws Exception {
        return holdRow(JOB);
    }

    private static Held holdRow(String jobId) throws Exception {
        SqlConnection connection = await(pool.getConnection());
        Transaction transaction = await(connection.begin());
        await(connection
                .preparedQuery("SELECT 1 FROM job_schedules WHERE job_id = $1 FOR UPDATE")
                .execute(Tuple.of(jobId)));
        return new Held(connection, transaction);
    }

    /** Starts a store call on a Vert.x context, which deadline-bounded transactions require. */
    private static <T> Future<T> start(Supplier<Future<T>> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        context.runOnContext(ignored -> Future.<Void>succeededFuture()
                .compose(nothing -> operation.get())
                .onComplete(ar -> {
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

    /** Waits until another session of this database is blocked on a lock. */
    private static void awaitLockWaiter() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (await(pool.query("SELECT COUNT(*) FROM pg_stat_activity"
                                + " WHERE datname = current_database() AND wait_event_type = 'Lock'")
                        .execute()
                        .map(rows -> rows.iterator().next().getLong(0)))
                == 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("no session started waiting for the row lock");
            }
            Thread.sleep(20);
        }
    }

    private static void provision(String jobId) throws Exception {
        call(() -> store.provision(List.of(definition(jobId)), TIMEOUT));
    }

    private static CronJobSchedule definition(String jobId) {
        return definition(jobId, "0 0 1 * * *", true, null);
    }

    private static CronJobSchedule definition(String jobId, String expression, boolean enabled, Instant nextFireAt) {
        return new CronJobSchedule(
                jobId,
                expression,
                null,
                "service:test.op",
                "SINGLE_INSTANCE",
                "UTC",
                enabled,
                "SKIP",
                true,
                null,
                nextFireAt,
                null,
                null);
    }

    private static CronJobSchedule withControl(String jobId, boolean enabled, Long revision, Instant resumedAt) {
        return new CronJobSchedule(
                jobId,
                "0 0 1 * * *",
                null,
                "service:test.op",
                "SINGLE_INSTANCE",
                "UTC",
                enabled,
                "SKIP",
                true,
                null,
                null,
                revision,
                resumedAt);
    }

    private static void assertControl(boolean enabled, Long revision, Instant resumedAt, CronJobSchedule schedule) {
        assertEquals(enabled, schedule.enabled(), "enabled");
        assertEquals(revision, schedule.revision(), "revision");
        assertEquals(resumedAt, schedule.resumedAt(), "resumedAt");
    }

    private static Row scheduleRow(String jobId) throws Exception {
        return await(pool.preparedQuery("SELECT * FROM job_schedules WHERE job_id = $1")
                .execute(Tuple.of(jobId))
                .map(rows -> rows.iterator().next()));
    }

    private static CronJobSchedule find() throws Exception {
        return find(JOB);
    }

    private static CronJobSchedule find(String jobId) throws Exception {
        return call(() -> store.findSchedule(jobId, TIMEOUT)).orElseThrow();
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
