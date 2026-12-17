// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
import dev.vertique.job.CronRepository.ManualOutcome;
import dev.vertique.job.CronRepository.TickOutcome;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Integration tests for the recovery and removal of a node against PostgreSQL: the registration an admission needs,
 * {@link PgJobRepository#recoverCronOwners}, {@link PgJobRepository#removeServerIfIdle} and the guarded
 * {@link PgJobRepository#removeServer}.
 *
 * <p>A heartbeat is made stale by moving the stored timestamp. Races are made deterministic by holding the contended
 * row in an open transaction on a second connection and waiting until the call under test is blocked on it.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class PgCronNodeRecoveryIT {

    static final PostgresContainer db =
            new PostgresContainer().withDatabaseName("cron_node_recovery").withMigration("classpath:db/migration/job");

    private static final String NODE = "node-a";
    private static final String OTHER_NODE = "node-b";
    private static final String JOB = "nightly";
    private static final String OTHER_JOB = "hourly";
    private static final Duration HEARTBEAT_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Instant TICK = Instant.parse("2026-01-01T00:00:00Z");

    static Pool pool;
    static Context context;
    static PgJobRepository repository;
    static PgCronRepository store;

    @BeforeAll
    static void setUp(Vertx vertx) {
        DbPoolConfig config = db.toPoolConfig();
        pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(12))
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
        store = new PgCronRepository(repository);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (pool != null) {
            await(pool.close());
        }
    }

    @BeforeEach
    void reset() throws Exception {
        execute("TRUNCATE TABLE job_executions, job_schedules, job_cron_owners, job_server_heartbeats CASCADE");
        call(() -> store.provision(List.of(definition(JOB), definition(OTHER_JOB)), TIMEOUT));
        await(repository.serverHeartbeat(NODE, HEARTBEAT_TIMEOUT));
        await(repository.serverHeartbeat(OTHER_NODE, HEARTBEAT_TIMEOUT));
    }

    // --- The registration an admission needs ---

    private enum Admission {
        UNMANAGED_TICK {
            @Override
            Object notReady() {
                return TickOutcome.NOT_READY;
            }

            @Override
            Future<Object> start(JobExecution execution) {
                return store.electTick(execution).map(Object.class::cast);
            }
        },
        MANAGED_TICK {
            @Override
            Object notReady() {
                return TickOutcome.NOT_READY;
            }

            @Override
            Future<Object> start(JobExecution execution) {
                return store.admitManagedTick(execution, TIMEOUT).map(Object.class::cast);
            }
        },
        MANUAL {
            @Override
            Object notReady() {
                return new ManualOutcome.NotReady();
            }

            @Override
            Future<Object> start(JobExecution execution) {
                return store.admitManual(execution, TIMEOUT).map(Object.class::cast);
            }
        };

        abstract Future<Object> start(JobExecution execution);

        /** The outcome of an admission whose node has no fresh heartbeat. */
        abstract Object notReady();

        JobExecution candidate() {
            return execution(JOB, this == MANUAL ? null : TICK, NODE);
        }
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("an admission by a node without a heartbeat row is not ready, stores nothing and registers nothing")
    void missingRegistration(Admission admission) throws Exception {
        deleteHeartbeat(NODE);
        JobExecution execution = admission.candidate();

        assertEquals(admission.notReady(), call(() -> admission.start(execution)));

        assertEquals(0, count("job_executions"));
        assertEquals(0, count("job_cron_owners"));
        assertFalse(registered(NODE));
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("another node's heartbeat row is no registration for the owner")
    void registrationIsPerNode(Admission admission) throws Exception {
        deleteHeartbeat(NODE);
        assertTrue(registered(OTHER_NODE));
        JobExecution execution = admission.candidate();

        assertEquals(admission.notReady(), call(() -> admission.start(execution)));

        assertEquals(0, count("job_executions"));
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("an admission waiting behind a removal of its node is not ready once the removal commits")
    void admissionLosesToRemoval(Admission admission) throws Exception {
        JobExecution execution = admission.candidate();
        Held held = begin();
        Future<Object> attempt;
        try {
            await(held.connection
                    .preparedQuery("DELETE FROM job_server_heartbeats WHERE server_id = $1")
                    .execute(Tuple.of(NODE)));
            attempt = start(() -> admission.start(execution));
            awaitLockWaiters(1);
        } finally {
            held.commit();
        }

        assertEquals(admission.notReady(), await(attempt));
        assertEquals(0, count("job_executions"));
        assertEquals(0, count("job_cron_owners"));
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("an admission waiting behind a removal of its node succeeds once the removal rolls back")
    void admissionOutlivesRolledBackRemoval(Admission admission) throws Exception {
        JobExecution execution = admission.candidate();
        Held held = begin();
        Future<Object> attempt;
        try {
            await(held.connection
                    .preparedQuery("DELETE FROM job_server_heartbeats WHERE server_id = $1")
                    .execute(Tuple.of(NODE)));
            attempt = start(() -> admission.start(execution));
            awaitLockWaiters(1);
        } finally {
            held.rollback();
        }

        assertDoesNotThrow(() -> await(attempt));
        assertEquals(Set.of(execution.id()), owned(NODE));
    }

    @Test
    @DisplayName("a heartbeat write does not wait for an admission's hold on the row")
    void heartbeatWriteDoesNotWaitForAdmission() throws Exception {
        Held held = begin();
        try {
            await(held.connection
                    .preparedQuery("SELECT 1 FROM job_server_heartbeats WHERE server_id = $1 FOR KEY SHARE")
                    .execute(Tuple.of(NODE)));

            assertDoesNotThrow(() -> repository
                    .serverHeartbeat(NODE, HEARTBEAT_TIMEOUT)
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(2, TimeUnit.SECONDS));
        } finally {
            held.rollback();
        }
    }

    // --- Recovery ---

    @ParameterizedTest
    @EnumSource(
            value = JobState.class,
            names = {"PROCESSING", "ABANDONED", "CANCELLED", "FAILED", "SUCCEEDED", "DEAD_LETTER"})
    @DisplayName("a stale node's running owner is revoked whatever its execution's state; only PROCESSING is changed")
    void runningOwnerIsRevokedInAnyState(JobState state) throws Exception {
        JobExecution execution = running(JOB, NODE);
        setState(execution, state);
        makeStale(NODE);

        List<JobExecution> changed = recover(NODE).orElseThrow();

        assertEquals(Set.of(), owned(NODE));
        if (state == JobState.PROCESSING) {
            assertEquals(List.of(execution.id()), ids(changed));
            assertEquals(JobState.ABANDONED, changed.get(0).state());
            assertEquals(JobState.ABANDONED, state(execution));
        } else {
            assertEquals(List.of(), changed);
            assertEquals(state, state(execution));
        }
    }

    @Test
    @DisplayName("a stale node's owner is revoked when its execution has been purged")
    void purgedOwnerIsRevoked() throws Exception {
        JobExecution execution = running(JOB, NODE);
        execute("DELETE FROM job_executions");
        makeStale(NODE);

        assertEquals(List.of(), recover(NODE).orElseThrow());

        assertEquals(Set.of(), owned(NODE));
        assertEquals(TickOutcome.ELECTED, elect(execution(JOB, TICK.plus(1, ChronoUnit.HOURS), OTHER_NODE)));
        assertFalse(call(() -> store.activate(JOB, execution.id())));
    }

    @Test
    @DisplayName("a stale node's unexpired reservation is revoked")
    void reservationIsRevoked() throws Exception {
        JobExecution execution = execution(JOB, TICK, NODE);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        makeStale(NODE);

        assertEquals(List.of(execution.id()), ids(recover(NODE).orElseThrow()));

        assertEquals(Set.of(), owned(NODE));
        assertFalse(call(() -> store.activate(JOB, execution.id())));
    }

    @Test
    @DisplayName("every owner of the node is revoked, and nothing of another node is touched")
    void recoveryIsScopedToTheNode() throws Exception {
        JobExecution first = running(JOB, NODE);
        JobExecution second = running(OTHER_JOB, NODE);
        JobExecution foreign = running("foreign", OTHER_NODE);
        makeStale(NODE);
        makeStale(OTHER_NODE);

        List<JobExecution> changed = recover(NODE).orElseThrow();

        assertEquals(Set.of(first.id(), second.id()), Set.copyOf(ids(changed)));
        assertEquals(2, changed.size());
        assertEquals(Set.of(), owned(NODE));
        assertEquals(Set.of(foreign.id()), owned(OTHER_NODE));
        assertEquals(JobState.PROCESSING, state(foreign));
    }

    @Test
    @DisplayName("a processing cron execution of the node without an owner is abandoned, a delayed one is left alone")
    void onlyCronExecutionsAreAbandoned() throws Exception {
        UUID cron = insertProcessing(JobType.CRON, NODE);
        UUID delayed = insertProcessing(JobType.DELAYED, NODE);
        makeStale(NODE);

        assertEquals(List.of(cron), ids(recover(NODE).orElseThrow()));

        assertEquals(
                JobState.PROCESSING,
                await(repository.findById(delayed)).orElseThrow().state());
    }

    @Test
    @DisplayName("an owner is revoked by its node, even when its execution is claimed by another node")
    void ownersAreRevokedIndependentlyOfHistory() throws Exception {
        JobExecution execution = running(JOB, NODE);
        await(pool.preparedQuery("UPDATE job_executions SET locked_by = $1").execute(Tuple.of(OTHER_NODE)));
        makeStale(NODE);

        assertEquals(List.of(), recover(NODE).orElseThrow());

        assertEquals(Set.of(), owned(NODE));
        assertEquals(JobState.PROCESSING, state(execution));
    }

    @Test
    @DisplayName("a stale node with nothing to recover reports an empty list, again on a repeated call")
    void nothingToRecover() throws Exception {
        makeStale(NODE);

        assertEquals(Optional.of(List.of()), recover(NODE));
        assertEquals(Optional.of(List.of()), recover(NODE));
    }

    @Test
    @DisplayName("recovery leaves the heartbeat row in place")
    void recoveryKeepsHeartbeat() throws Exception {
        running(JOB, NODE);
        makeStale(NODE);

        assertTrue(recover(NODE).isPresent());

        assertTrue(registered(NODE));
    }

    @Test
    @DisplayName("a fresh node is not recovered")
    void freshNode() throws Exception {
        JobExecution execution = running(JOB, NODE);

        assertTrue(recover(NODE).isEmpty());

        assertEquals(Set.of(execution.id()), owned(NODE));
        assertEquals(JobState.PROCESSING, state(execution));
    }

    @Test
    @DisplayName("a node without a heartbeat row is not recovered")
    void unknownNode() throws Exception {
        JobExecution execution = running(JOB, NODE);
        deleteHeartbeat(NODE);

        assertTrue(recover(NODE).isEmpty());

        assertEquals(Set.of(execution.id()), owned(NODE));
        assertEquals(JobState.PROCESSING, state(execution));
        assertFalse(registered(NODE));
    }

    @Test
    @DisplayName("a failure while abandoning executions rolls back the revoked owners")
    void recoveryRollsBack() throws Exception {
        JobExecution execution = running(JOB, NODE);
        makeStale(NODE);
        execute("""
                CREATE FUNCTION reject_abandon() RETURNS trigger LANGUAGE plpgsql
                    AS $$ BEGIN RAISE EXCEPTION 'injected'; END $$;
                CREATE TRIGGER reject_abandon BEFORE UPDATE ON job_executions
                    FOR EACH ROW EXECUTE FUNCTION reject_abandon()
                """);
        try {
            assertThrows(ExecutionException.class, () -> recover(NODE));

            assertEquals(Set.of(execution.id()), owned(NODE));
            assertEquals(JobState.PROCESSING, state(execution));
        } finally {
            execute("DROP FUNCTION reject_abandon() CASCADE");
        }

        assertEquals(List.of(execution.id()), ids(recover(NODE).orElseThrow()));
    }

    @Test
    @DisplayName("a commit the database refuses leaves the owner and the execution as they were")
    void recoveryCommitFailure() throws Exception {
        JobExecution execution = running(JOB, NODE);
        makeStale(NODE);
        execute("""
                CREATE FUNCTION reject_recovery_commit() RETURNS trigger LANGUAGE plpgsql
                    AS $$ BEGIN RAISE EXCEPTION 'injected'; END $$;
                CREATE CONSTRAINT TRIGGER reject_recovery_commit AFTER DELETE ON job_cron_owners
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_recovery_commit()
                """);
        try {
            assertThrows(ExecutionException.class, () -> recover(NODE));

            assertEquals(Set.of(execution.id()), owned(NODE));
            assertEquals(JobState.PROCESSING, state(execution));
        } finally {
            execute("DROP FUNCTION reject_recovery_commit() CASCADE");
        }
    }

    @Test
    @DisplayName("concurrent scanners all succeed, and each execution is reported by exactly one of them")
    void concurrentScanners() throws Exception {
        JobExecution first = running(JOB, NODE);
        JobExecution second = running(OTHER_JOB, NODE);
        JobExecution third = running("third", NODE);
        makeStale(NODE);

        List<Future<Optional<List<JobExecution>>>> scans = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            scans.add(start(() -> repository.recoverCronOwners(NODE, HEARTBEAT_TIMEOUT, peerTimeout -> true)));
        }

        List<UUID> reported = new ArrayList<>();
        for (Future<Optional<List<JobExecution>>> scan : scans) {
            reported.addAll(ids(await(scan).orElseThrow()));
        }
        assertEquals(3, reported.size());
        assertEquals(Set.of(first.id(), second.id(), third.id()), Set.copyOf(reported));
    }

    @Test
    void delayedClaimWaitsForMembershipAndSkipsAfterRemoval() throws Exception {
        PgJobRepository worker = new PgJobRepository(pool, new PgDbExceptionMapper(), DbSchemas.empty(), NODE);
        await(worker.serverHeartbeat(NODE, HEARTBEAT_TIMEOUT));
        await(pool.preparedQuery("INSERT INTO job_executions (id,job_id,job_type,handler,queue,state,scheduled_at)"
                        + " VALUES ($1,'delayed','DELAYED','service','urgent','ENQUEUED',now())")
                .execute(Tuple.of(UUID.randomUUID())));
        Held held = begin();
        Future<List<JobExecution>> claim;
        try {
            await(held.connection
                    .preparedQuery("DELETE FROM job_server_heartbeats WHERE server_id = $1")
                    .execute(Tuple.of(NODE)));
            claim = start(() -> worker.claimNextJob("urgent", 1));
            awaitLockWaiters(1);
        } finally {
            held.commit();
        }
        assertTrue(await(claim).isEmpty());
        await(worker.serverHeartbeat(NODE, HEARTBEAT_TIMEOUT));
        assertEquals(1, await(worker.claimNextJob("urgent", 1)).size());
        makeStale(NODE);
        call(() -> worker.removeServerIfIdle(NODE, HEARTBEAT_TIMEOUT));
        assertTrue(await(worker.findDeadServers(HEARTBEAT_TIMEOUT)).contains(NODE));
    }

    @Test
    void trackedCronSaveCannotOutliveIdleMarkerRemoval() throws Exception {
        PgJobRepository worker = new PgJobRepository(pool, new PgDbExceptionMapper(), DbSchemas.empty(), NODE);
        await(worker.serverHeartbeat(NODE, HEARTBEAT_TIMEOUT));
        JobExecution fire = execution(JOB, TICK, NODE);
        Held held = begin();
        Future<UUID> saved;
        try {
            await(held.connection
                    .preparedQuery("DELETE FROM job_server_heartbeats WHERE server_id = $1")
                    .execute(Tuple.of(NODE)));
            saved = start(() -> worker.save(fire));
            awaitLockWaiters(1);
        } finally {
            held.commit();
        }
        assertThrows(ExecutionException.class, () -> await(saved));
        assertEquals(0, count("job_executions"));
        await(worker.serverHeartbeat(NODE, HEARTBEAT_TIMEOUT));
        assertEquals(fire.id(), await(worker.save(fire)));
        call(() -> worker.removeServer(NODE));
        assertTrue(registered(NODE));
        assertEquals(0, count("job_cron_owners"));
    }

    @Test
    @DisplayName("recovery blocked on the heartbeat row past its bound fails and changes nothing")
    void recoveryLockTimeout() throws Exception {
        JobExecution execution = running(JOB, NODE);
        makeStale(NODE);
        Held held = holdHeartbeat(NODE);
        try {
            assertThrows(ExecutionException.class, () -> recover(NODE));
        } finally {
            held.rollback();
        }

        assertEquals(Set.of(execution.id()), owned(NODE));
        assertEquals(JobState.PROCESSING, state(execution));
    }

    @Test
    void scannerLosesQualificationWhileWaitingForMarker() throws Exception {
        JobExecution execution = running(JOB, NODE);
        makeStale(NODE);
        var qualified = new java.util.concurrent.atomic.AtomicBoolean(true);
        Held held = holdHeartbeat(NODE);
        Future<Optional<List<JobExecution>>> recovery;
        try {
            recovery =
                    start(() -> repository.recoverCronOwners(NODE, HEARTBEAT_TIMEOUT, peerTimeout -> qualified.get()));
            awaitLockWaiters(1);
            qualified.set(false);
        } finally {
            held.rollback();
        }
        assertTrue(await(recovery).isEmpty());
        assertEquals(Set.of(execution.id()), owned(NODE));
        assertEquals(JobState.PROCESSING, state(execution));
    }

    @Test
    void renewalUsesTimeAfterWaitingForLock() throws Exception {
        JobExecution execution = running(JOB, NODE);
        makeStale(NODE);
        Held held = holdHeartbeat(NODE);
        Future<Void> renewal;
        try {
            renewal = start(() -> repository.serverHeartbeat(NODE, Duration.ofMillis(450)));
            awaitLockWaiters(1);
            Thread.sleep(600);
        } finally {
            held.rollback();
        }
        await(renewal);
        assertTrue(call(() -> repository.recoverCronOwners(NODE, Duration.ofMillis(450), peerTimeout -> true))
                .isEmpty());
        assertEquals(Set.of(execution.id()), owned(NODE));
    }

    // --- Heartbeat refresh against the recheck ---

    @Test
    @DisplayName("recovery that waits behind a heartbeat refresh sees the refreshed row and changes nothing")
    void refreshBeatsRecovery() throws Exception {
        JobExecution execution = running(JOB, NODE);
        makeStale(NODE);
        Held held = begin();
        Future<Optional<List<JobExecution>>> recovery;
        try {
            refresh(held, NODE);
            recovery = start(() -> repository.recoverCronOwners(NODE, HEARTBEAT_TIMEOUT, peerTimeout -> true));
            awaitLockWaiters(1);
        } finally {
            held.commit();
        }

        assertTrue(await(recovery).isEmpty());
        assertEquals(Set.of(execution.id()), owned(NODE));
        assertEquals(JobState.PROCESSING, state(execution));
    }

    @Test
    @DisplayName("recovery that waits behind a refresh which rolls back still recovers the node")
    void rolledBackRefreshDoesNotProtect() throws Exception {
        JobExecution execution = running(JOB, NODE);
        makeStale(NODE);
        Held held = begin();
        Future<Optional<List<JobExecution>>> recovery;
        try {
            refresh(held, NODE);
            recovery = start(() -> repository.recoverCronOwners(NODE, HEARTBEAT_TIMEOUT, peerTimeout -> true));
            awaitLockWaiters(1);
        } finally {
            held.rollback();
        }

        assertEquals(List.of(execution.id()), ids(await(recovery).orElseThrow()));
    }

    @Test
    @DisplayName("expiry is judged after the lock wait: a heartbeat that expires while recovery waits is recovered")
    void expiryIsJudgedAfterLockWait() throws Exception {
        JobExecution execution = running(JOB, NODE);
        setHeartbeatAgeMs(NODE, HEARTBEAT_TIMEOUT.toMillis() - 700);
        Held held = holdHeartbeat(NODE);
        Future<Optional<List<JobExecution>>> recovery;
        try {
            recovery = start(() -> repository.recoverCronOwners(NODE, HEARTBEAT_TIMEOUT, peerTimeout -> true));
            awaitLockWaiters(1);
            await(held.connection.query("SELECT pg_sleep(0.9)").execute());
        } finally {
            held.rollback();
        }

        assertEquals(List.of(execution.id()), ids(await(recovery).orElseThrow()));
    }

    @Test
    @DisplayName("idle removal that waits behind a heartbeat refresh keeps the row")
    void refreshBeatsRemoval() throws Exception {
        makeStale(NODE);
        Held held = begin();
        Future<Void> removal;
        try {
            refresh(held, NODE);
            removal = start(() -> repository.removeServerIfIdle(NODE, HEARTBEAT_TIMEOUT));
            awaitLockWaiters(1);
        } finally {
            held.commit();
        }

        await(removal);
        assertTrue(registered(NODE));
    }

    // --- Admission against recovery and removal ---

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("expiry while waiting for ownership rolls the admission back before recovery")
    void recoveryWaitsForAdmission(Admission admission) throws Exception {
        JobExecution execution = admission.candidate();
        Held blocker = blockReservation(JOB);
        Future<Object> attempt;
        Future<Optional<List<JobExecution>>> recovery;
        try {
            // The admission has found the heartbeat fresh, holds its row and now waits for the owner key.
            attempt = start(() -> admission.start(execution));
            awaitLockWaiters(1);
            makeStale(NODE);
            recovery = start(() -> repository.recoverCronOwners(NODE, HEARTBEAT_TIMEOUT, peerTimeout -> true));
            awaitLockWaiters(2);
            assertFalse(recovery.isComplete());
        } finally {
            blocker.rollback();
        }

        assertEquals(admission.notReady(), await(attempt));
        assertTrue(await(recovery).orElseThrow().isEmpty());
        assertEquals(Set.of(), owned(NODE));
        assertEquals(0, count("job_executions"));
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("idle removal waits for rollback when the heartbeat expires during reservation")
    void idleRemovalWaitsForAdmission(Admission admission) throws Exception {
        assertRemovalWaitsForAdmission(admission, true, () -> repository.removeServerIfIdle(NODE, HEARTBEAT_TIMEOUT));
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("shutdown removal waits for an admission of the node that has not committed, and keeps the row")
    void shutdownRemovalWaitsForAdmission(Admission admission) throws Exception {
        assertRemovalWaitsForAdmission(admission, false, () -> repository.removeServer(NODE));
    }

    private void assertRemovalWaitsForAdmission(Admission admission, boolean stale, Supplier<Future<Void>> remove)
            throws Exception {
        JobExecution execution = admission.candidate();
        Held blocker = blockReservation(JOB);
        Future<Object> attempt;
        Future<Void> removal;
        try {
            attempt = start(() -> admission.start(execution));
            awaitLockWaiters(1);
            if (stale) {
                makeStale(NODE);
            }
            removal = start(remove);
            awaitLockWaiters(2);
            assertFalse(removal.isComplete());
        } finally {
            blocker.rollback();
        }

        Object result = await(attempt);
        await(removal);
        if (stale) {
            assertEquals(admission.notReady(), result);
            assertFalse(registered(NODE));
            assertEquals(0, count("job_executions"));
            assertTrue(owned(NODE).isEmpty());
        } else {
            assertTrue(registered(NODE));
            assertEquals(Set.of(execution.id()), owned(NODE));
        }
    }

    // --- The writer's timeout ---

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("an admission by a node whose published timeout has passed is not ready and stores nothing")
    void expiredRegistration(Admission admission) throws Exception {
        setHeartbeatAgeMs(NODE, HEARTBEAT_TIMEOUT.plusMinutes(1).toMillis());
        JobExecution execution = admission.candidate();

        assertEquals(admission.notReady(), call(() -> admission.start(execution)));

        assertEquals(0, count("job_executions"));
        assertEquals(0, count("job_cron_owners"));
        assertTrue(registered(NODE));
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("a refused admission succeeds when repeated after the node's next heartbeat")
    void admissionAfterRenewal(Admission admission) throws Exception {
        makeStale(NODE);
        JobExecution execution = admission.candidate();
        assertEquals(admission.notReady(), call(() -> admission.start(execution)));

        await(repository.serverHeartbeat(NODE, HEARTBEAT_TIMEOUT));
        call(() -> admission.start(execution));

        assertEquals(Set.of(execution.id()), owned(NODE));
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName(
            "freshness is judged after the lock wait: a heartbeat that expires while an admission waits refuses it")
    void freshnessIsJudgedAfterLockWait(Admission admission) throws Exception {
        setHeartbeatAgeMs(NODE, HEARTBEAT_TIMEOUT.toMillis() - 700);
        JobExecution execution = admission.candidate();
        // The holder changes nothing, so no newer row version prompts a recheck of the row.
        Held held = holdHeartbeat(NODE);
        Future<Object> attempt;
        try {
            attempt = start(() -> admission.start(execution));
            awaitLockWaiters(1);
            await(held.connection.query("SELECT pg_sleep(0.9)").execute());
        } finally {
            held.rollback();
        }

        assertEquals(admission.notReady(), await(attempt));
        assertEquals(0, count("job_executions"));
        assertEquals(0, count("job_cron_owners"));
    }

    @ParameterizedTest
    @EnumSource(Admission.class)
    @DisplayName("a legacy marker cannot establish freshness for a new admission")
    void legacyRegistrationNeedsRenewal(Admission admission) throws Exception {
        registerLegacy(NODE);
        JobExecution execution = admission.candidate();
        assertEquals(admission.notReady(), call(() -> admission.start(execution)));
        assertEquals(0, count("job_executions"));
        await(repository.serverHeartbeat(NODE, HEARTBEAT_TIMEOUT));
        call(() -> admission.start(execution));
        assertEquals(Set.of(execution.id()), owned(NODE));
    }

    @Test
    @DisplayName("a writer's longer timeout protects its node from a scanner with a shorter one")
    void writersLongerTimeoutWins() throws Exception {
        await(repository.serverHeartbeat(NODE, Duration.ofHours(1)));
        setHeartbeatAgeMs(NODE, Duration.ofMinutes(10).toMillis());

        assertFalse(await(repository.findDeadServers(HEARTBEAT_TIMEOUT)).contains(NODE));
        assertTrue(recover(NODE).isEmpty());
        remove(false);
        assertTrue(registered(NODE));
    }

    @Test
    @DisplayName("a writer's shorter timeout lets a scanner with a longer one recover and remove its node")
    void writersShorterTimeoutWins() throws Exception {
        Duration scanner = Duration.ofHours(1);
        setHeartbeatAgeMs(NODE, Duration.ofMinutes(10).toMillis());

        assertTrue(await(repository.findDeadServers(scanner)).contains(NODE));
        assertEquals(
                Optional.of(List.of()), call(() -> repository.recoverCronOwners(NODE, scanner, peerTimeout -> true)));
        call(() -> repository.removeServerIfIdle(NODE, scanner));
        assertFalse(registered(NODE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a row without a published timeout is judged by the scanner's timeout")
    void legacyRowUsesScannersTimeout(boolean expired) throws Exception {
        registerLegacy(NODE);
        setHeartbeatAgeMs(NODE, Duration.ofMinutes(10).toMillis());
        Duration scanner = expired ? HEARTBEAT_TIMEOUT : Duration.ofHours(1);

        assertEquals(expired, await(repository.findDeadServers(scanner)).contains(NODE));
        assertEquals(
                expired,
                call(() -> repository.recoverCronOwners(NODE, scanner, peerTimeout -> true))
                        .isPresent());
        call(() -> repository.removeServerIfIdle(NODE, scanner));
        assertEquals(!expired, registered(NODE));
    }

    @Test
    void recheckPassesTheLockedWritersTimeoutToTheScanner() throws Exception {
        Duration slower = Duration.ofMinutes(2);
        await(repository.serverHeartbeat(NODE, slower));
        setHeartbeatAgeMs(NODE, slower.multipliedBy(2).toMillis());
        assertTrue(call(() -> repository.recoverCronOwners(NODE, HEARTBEAT_TIMEOUT, required -> {
                    assertEquals(slower, required);
                    return false;
                }))
                .isEmpty());
        assertTrue(registered(NODE));
        assertTrue(call(() -> repository.recoverCronOwners(NODE, HEARTBEAT_TIMEOUT, slower::equals))
                .isPresent());
    }

    @Test
    @DisplayName("a heartbeat without a timeout inserts none and keeps a published one on refresh")
    void heartbeatWithoutTimeout() throws Exception {
        setHeartbeatAgeMs(NODE, Duration.ofMinutes(10).toMillis());
        await(repository.serverHeartbeat(NODE));

        assertEquals(HEARTBEAT_TIMEOUT.toMillis(), publishedTimeoutMs(NODE));
        assertFalse(await(repository.findDeadServers(HEARTBEAT_TIMEOUT)).contains(NODE));

        deleteHeartbeat(NODE);
        await(repository.serverHeartbeat(NODE));
        assertNull(publishedTimeoutMs(NODE));
    }

    @Test
    @DisplayName("a later heartbeat replaces the published timeout")
    void heartbeatReplacesTimeout() throws Exception {
        await(repository.serverHeartbeat(NODE, Duration.ofSeconds(90)));

        assertEquals(90_000L, publishedTimeoutMs(NODE));
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1_000_000_000L, 999_999L})
    @DisplayName("a heartbeat timeout under one millisecond is rejected and writes nothing")
    void timeoutUnderOneMillisecond(long nanos) throws Exception {
        deleteHeartbeat(NODE);

        ExecutionException failure = assertThrows(
                ExecutionException.class, () -> await(repository.serverHeartbeat(NODE, Duration.ofNanos(nanos))));

        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        assertFalse(registered(NODE));
    }

    // --- After recovery ---

    @Test
    @DisplayName("a release, revocation or activation by the recovered node does not touch a successor")
    void staleOwnerOperations() throws Exception {
        JobExecution old = running(JOB, NODE);
        makeStale(NODE);
        assertTrue(recover(NODE).isPresent());
        JobExecution successor = execution(JOB, TICK.plus(1, ChronoUnit.HOURS), OTHER_NODE);
        assertEquals(TickOutcome.ELECTED, elect(successor));

        assertFalse(call(() -> store.activate(JOB, old.id())));
        call(() -> store.revoke(JOB, old.id()));
        call(() -> store.release(JOB, old.id()));
        assertEquals(Set.of(successor.id()), owned(OTHER_NODE));

        assertTrue(call(() -> store.activate(JOB, successor.id())));
        call(() -> store.release(JOB, old.id()));
        assertEquals(Set.of(successor.id()), owned(OTHER_NODE));
    }

    @Test
    @DisplayName("the abandoned tick keeps its nominal slot, and the next tick is electable")
    void abandonedTickKeepsItsSlot() throws Exception {
        running(JOB, NODE);
        makeStale(NODE);
        assertTrue(recover(NODE).isPresent());

        assertEquals(TickOutcome.LOST, elect(execution(JOB, TICK, OTHER_NODE)));
        assertEquals(Set.of(), owned(OTHER_NODE));
        assertEquals(TickOutcome.ELECTED, elect(execution(JOB, TICK.plus(1, ChronoUnit.HOURS), OTHER_NODE)));
    }

    @Test
    @DisplayName("a manual run is admitted on another node once the owner's node is recovered")
    void manualRunAfterRecovery() throws Exception {
        running(JOB, NODE);
        assertInstanceOf(
                ManualOutcome.Busy.class, call(() -> store.admitManual(execution(JOB, null, OTHER_NODE), TIMEOUT)));
        makeStale(NODE);
        assertTrue(recover(NODE).isPresent());

        assertInstanceOf(
                ManualOutcome.Admitted.class, call(() -> store.admitManual(execution(JOB, null, OTHER_NODE), TIMEOUT)));
    }

    // --- Removal ---

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("an idle node is removed, on shutdown and as a stale node")
    void idleNodeIsRemoved(boolean shutdown) throws Exception {
        if (!shutdown) {
            makeStale(NODE);
        }

        remove(shutdown);

        assertFalse(registered(NODE));
        assertTrue(registered(OTHER_NODE));
    }

    @Test
    @DisplayName("idle removal keeps a fresh node")
    void idleRemovalKeepsFreshNode() throws Exception {
        remove(false);

        assertTrue(registered(NODE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a node that owns a running job is not removed, even when its execution has finished")
    void runningOwnerBlocksRemoval(boolean shutdown) throws Exception {
        JobExecution execution = running(JOB, NODE);
        setState(execution, JobState.SUCCEEDED);
        makeStale(NODE);

        remove(shutdown);

        assertTrue(registered(NODE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a node that owns a job whose execution was purged is not removed")
    void purgedOwnerBlocksRemoval(boolean shutdown) throws Exception {
        running(JOB, NODE);
        execute("DELETE FROM job_executions");
        makeStale(NODE);

        remove(shutdown);

        assertTrue(registered(NODE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("a node that holds only a reservation is not removed")
    void reservationBlocksRemoval(boolean shutdown) throws Exception {
        JobExecution execution = execution(JOB, TICK, NODE);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        setState(execution, JobState.FAILED);
        makeStale(NODE);

        remove(shutdown);

        assertTrue(registered(NODE));
    }

    @ParameterizedTest
    @EnumSource(
            value = JobType.class,
            names = {"CRON", "DELAYED"})
    @DisplayName("a node with a processing execution of any type is not removed")
    void processingBlocksRemoval(JobType type) throws Exception {
        insertProcessing(type, NODE);

        remove(true);
        assertTrue(registered(NODE));

        makeStale(NODE);
        remove(false);
        assertTrue(registered(NODE));
    }

    @Test
    @DisplayName("a stopped node's kept row lets a later scan revoke its owner and then remove it")
    void stoppedNodeIsRecoveredLater() throws Exception {
        JobExecution execution = running(JOB, NODE);
        remove(true);
        assertTrue(registered(NODE));

        makeStale(NODE);
        assertEquals(List.of(execution.id()), ids(recover(NODE).orElseThrow()));
        remove(false);

        assertFalse(registered(NODE));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("removing a node without a heartbeat row succeeds")
    void removalOfUnknownNode(boolean shutdown) throws Exception {
        deleteHeartbeat(NODE);

        remove(shutdown);

        assertFalse(registered(NODE));
    }

    // --- Helpers ---

    private static Optional<List<JobExecution>> recover(String node) throws Exception {
        return call(() -> repository.recoverCronOwners(node, HEARTBEAT_TIMEOUT, peerTimeout -> true));
    }

    private static void remove(boolean shutdown) throws Exception {
        call(() -> shutdown ? repository.removeServer(NODE) : repository.removeServerIfIdle(NODE, HEARTBEAT_TIMEOUT));
    }

    private static TickOutcome elect(JobExecution execution) throws Exception {
        return call(() -> store.electTick(execution));
    }

    /** Admits the job's first nominal tick for the node and activates the owner. */
    private static JobExecution running(String jobId, String node) throws Exception {
        JobExecution execution = execution(jobId, TICK, node);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        assertTrue(call(() -> store.activate(jobId, execution.id())));
        return execution;
    }

    private static UUID insertProcessing(JobType type, String node) throws Exception {
        UUID id = UUID.randomUUID();
        await(pool.preparedQuery("INSERT INTO job_executions (id, job_id, job_type, handler, state, locked_by)"
                        + " VALUES ($1, $2, $3, 'test.handler', 'PROCESSING', $4)")
                .execute(Tuple.of(id, "job-" + id, type.name(), node)));
        return id;
    }

    private static void setState(JobExecution execution, JobState state) throws Exception {
        await(pool.preparedQuery("UPDATE job_executions SET state = $2 WHERE id = $1")
                .execute(Tuple.of(execution.id(), state.name())));
    }

    private static JobState state(JobExecution execution) throws Exception {
        return await(repository.findById(execution.id())).orElseThrow().state();
    }

    private static List<UUID> ids(List<JobExecution> executions) {
        return executions.stream().map(JobExecution::id).toList();
    }

    private static Set<UUID> owned(String node) throws Exception {
        return await(pool.preparedQuery("SELECT execution_id FROM job_cron_owners WHERE node_id = $1")
                .execute(Tuple.of(node))
                .map(rows -> {
                    Set<UUID> result = new java.util.HashSet<>();
                    rows.forEach(row -> result.add(row.getUUID(0)));
                    return result;
                }));
    }

    private static boolean registered(String node) throws Exception {
        return await(pool.preparedQuery("SELECT 1 FROM job_server_heartbeats WHERE server_id = $1")
                        .execute(Tuple.of(node))
                        .map(rows -> rows.size()))
                == 1;
    }

    /** Replaces the node's row with one that has no published timeout. */
    private static void registerLegacy(String node) throws Exception {
        deleteHeartbeat(node);
        await(repository.serverHeartbeat(node));
    }

    private static Long publishedTimeoutMs(String node) throws Exception {
        return await(pool.preparedQuery("SELECT heartbeat_timeout_ms FROM job_server_heartbeats WHERE server_id = $1")
                .execute(Tuple.of(node))
                .map(rows -> rows.iterator().next().getLong(0)));
    }

    private static void deleteHeartbeat(String node) throws Exception {
        await(pool.preparedQuery("DELETE FROM job_server_heartbeats WHERE server_id = $1")
                .execute(Tuple.of(node)));
    }

    private static void makeStale(String node) throws Exception {
        setHeartbeatAgeMs(node, Duration.ofHours(1).toMillis());
    }

    private static void setHeartbeatAgeMs(String node, long ageMs) throws Exception {
        await(pool.preparedQuery("UPDATE job_server_heartbeats"
                        + " SET last_heartbeat = clock_timestamp() - ($2::bigint * interval '1 millisecond')"
                        + " WHERE server_id = $1")
                .execute(Tuple.of(node, ageMs)));
    }

    private static void refresh(Held held, String node) throws Exception {
        await(held.connection
                .preparedQuery(
                        "UPDATE job_server_heartbeats SET last_heartbeat = clock_timestamp() WHERE server_id = $1")
                .execute(Tuple.of(node)));
    }

    private static long count(String table) throws Exception {
        return await(pool.query("SELECT COUNT(*) FROM " + table)
                .execute()
                .map(rows -> rows.iterator().next().getLong(0)));
    }

    private static void execute(String sql) throws Exception {
        await(pool.query(sql).execute());
    }

    /** A transaction on its own connection. */
    private record Held(SqlConnection connection, Transaction transaction) {
        void commit() throws Exception {
            await(transaction.commit());
            await(connection.close());
        }

        void rollback() throws Exception {
            await(transaction.rollback());
            await(connection.close());
        }
    }

    private static Held begin() throws Exception {
        SqlConnection connection = await(pool.getConnection());
        return new Held(connection, await(connection.begin()));
    }

    private static Held holdHeartbeat(String node) throws Exception {
        Held held = begin();
        await(held.connection
                .preparedQuery("SELECT 1 FROM job_server_heartbeats WHERE server_id = $1 FOR UPDATE")
                .execute(Tuple.of(node)));
        return held;
    }

    /** Holds an uncommitted owner of the job, so an admission blocks at its reservation until this rolls back. */
    private static Held blockReservation(String jobId) throws Exception {
        Held held = begin();
        await(held.connection
                .preparedQuery("INSERT INTO job_cron_owners (job_id, execution_id, node_id) VALUES ($1, $2, 'blocker')")
                .execute(Tuple.of(jobId, UUID.randomUUID())));
        return held;
    }

    /** Waits until at least {@code sessions} other sessions of this database are blocked on a lock. */
    private static void awaitLockWaiters(int sessions) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (await(pool.query("SELECT COUNT(*) FROM pg_stat_activity"
                                + " WHERE datname = current_database() AND wait_event_type = 'Lock'")
                        .execute()
                        .map(rows -> rows.iterator().next().getLong(0)))
                < sessions) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(sessions + " session(s) never waited for a lock");
            }
            Thread.sleep(20);
        }
    }

    /** Starts a call on a Vert.x context, which deadline-bounded transactions require. */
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

    private static CronJobSchedule definition(String jobId) {
        return new CronJobSchedule(
                jobId,
                "0 0 1 * * *",
                null,
                "service:test.op",
                "SINGLE_INSTANCE",
                "UTC",
                true,
                "SKIP",
                true,
                null,
                null,
                null,
                null);
    }

    private static JobExecution execution(String jobId, Instant scheduledAt, String lockedBy) {
        return new JobExecution(
                UUID.randomUUID(),
                jobId,
                JobType.CRON,
                "test.handler",
                "cron",
                JobState.PROCESSING,
                0,
                1,
                null,
                0,
                lockedBy,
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
