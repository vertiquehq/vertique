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
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.exception.TransactionDeadlineExceededException;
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
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration tests for the single-instance ownership of {@link PgCronRepository} against PostgreSQL: reservation with
 * the execution insert, activation, token-matched release and revocation, expiry on the database clock and
 * independence from execution state and retention. Node recovery and the node registration an admission needs are
 * covered by {@link PgCronNodeRecoveryIT}. Expiry is produced by moving the stored deadline, and races are made
 * deterministic by holding the owner row on a second connection.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class PgCronOwnershipIT {

    static final PostgresContainer db =
            new PostgresContainer().withDatabaseName("cron_ownership_test").withMigration("classpath:db/migration/job");

    private static final String JOB = "nightly";
    private static final String OTHER_JOB = "hourly";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Instant TICK = Instant.parse("2026-01-01T00:00:00Z");

    static Pool pool;
    static Context context;
    static PgJobRepository repository;
    static PgCronRepository store;

    @BeforeAll
    static void setUp(Vertx vertx) {
        pool = pool(vertx, 8);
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
        await(pool.query("TRUNCATE TABLE job_executions, job_schedules, job_cron_owners, job_server_heartbeats CASCADE")
                .execute());
        // An admission needs the heartbeat row of the node it names as owner.
        await(repository.serverHeartbeat("node-a", Duration.ofHours(1)));
        call(() -> store.provision(List.of(definition(JOB), definition(OTHER_JOB)), TIMEOUT));
    }

    // --- Reservation ---

    @Test
    @DisplayName("an elected tick reserves its job for its execution and worker, for 60 seconds of database time")
    void electionReserves() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        Instant before = databaseTime();

        assertEquals(TickOutcome.ELECTED, elect(execution));

        Instant after = databaseTime();
        Row owner = owner(JOB);
        assertEquals(execution.id(), owner.getUUID("execution_id"));
        assertEquals("node-a", owner.getString("node_id"));
        Instant until = owner.getOffsetDateTime("reserved_until").toInstant();
        assertFalse(until.isBefore(before.plusSeconds(60)));
        assertFalse(until.isAfter(after.plusSeconds(60)));
    }

    @Test
    @DisplayName("a managed tick reserves its job in the same way")
    void managedTickReserves() throws Exception {
        JobExecution execution = nominal(JOB, 0);

        assertEquals(TickOutcome.ELECTED, admitTick(execution));

        assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
    }

    @Test
    @DisplayName("a manual run reserves its job in the same way")
    void manualReserves() throws Exception {
        JobExecution execution = manual(JOB);

        assertInstanceOf(ManualOutcome.Admitted.class, admitManual(execution));

        assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
    }

    @Test
    @DisplayName("an unmanaged election needs no schedule row")
    void unmanagedElectionReserves() throws Exception {
        JobExecution execution = nominal("unregistered", 0);

        assertEquals(TickOutcome.ELECTED, elect(execution));

        assertEquals(execution.id(), owner("unregistered").getUUID("execution_id"));
    }

    @Test
    @DisplayName("a busy election rolls its execution back, and the same tick is electable after release")
    void busyElectionRollsBack() throws Exception {
        JobExecution first = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(first));

        assertEquals(TickOutcome.BUSY, elect(nominal(JOB, 1)));
        assertEquals(List.of(first.id()), executionIds());
        assertEquals(first.id(), owner(JOB).getUUID("execution_id"));

        call(() -> store.release(JOB, first.id()));

        assertEquals(TickOutcome.ELECTED, elect(nominal(JOB, 1)));
    }

    @Test
    @DisplayName("a tick that already has an execution is lost, even while that execution owns the job")
    void nominalConflictIsLost() throws Exception {
        JobExecution first = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(first));

        assertEquals(TickOutcome.LOST, elect(nominal(JOB, 0)));
        assertEquals(TickOutcome.LOST, admitTick(nominal(JOB, 0)));

        assertEquals(first.id(), owner(JOB).getUUID("execution_id"));
    }

    @Test
    @DisplayName("a lost election leaves a free job free")
    void lostElectionReservesNothing() throws Exception {
        JobExecution first = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(first));
        call(() -> store.release(JOB, first.id()));

        assertEquals(TickOutcome.LOST, elect(nominal(JOB, 0)));

        assertEquals(0, ownerCount());
    }

    @Test
    @DisplayName("a paused job refuses a tick without reserving")
    void pausedTickReservesNothing() throws Exception {
        call(() -> store.change(JOB, 0, true, TIMEOUT));

        assertEquals(TickOutcome.REFUSED, admitTick(nominal(JOB, 0)));

        assertEquals(0, ownerCount());
    }

    @Test
    @DisplayName("a tick at or before the resume boundary is refused without reserving")
    void resumeFloorReservesNothing() throws Exception {
        await(pool.query("UPDATE job_schedules SET resumed_at = '2099-01-01T00:00:00Z'")
                .execute());

        assertEquals(TickOutcome.REFUSED, admitTick(nominal(JOB, 0)));

        assertEquals(0, ownerCount());
    }

    @Test
    @DisplayName("pause is reported before ownership to a manual run")
    void pauseBeforeBusy() throws Exception {
        assertEquals(TickOutcome.ELECTED, elect(nominal(JOB, 0)));
        call(() -> store.change(JOB, 0, true, TIMEOUT));

        assertInstanceOf(ManualOutcome.Paused.class, admitManual(manual(JOB)));
    }

    @Test
    @DisplayName("an execution without a worker identity is refused and leaves nothing behind")
    void workerIdentityIsRequired() throws Exception {
        assertThrows(ExecutionException.class, () -> elect(execution(JOB, TICK, null)));
        assertThrows(ExecutionException.class, () -> admitTick(execution(JOB, TICK, null)));
        assertThrows(ExecutionException.class, () -> admitManual(execution(JOB, null, null)));

        assertEquals(List.of(), executionIds());
        assertEquals(0, ownerCount());
    }

    @Test
    @DisplayName("a commit the database refuses leaves neither the execution nor the reservation")
    void commitFailureLeavesNothing() throws Exception {
        await(pool.query("""
                CREATE FUNCTION reject_owner_commit() RETURNS trigger LANGUAGE plpgsql
                    AS $$ BEGIN RAISE EXCEPTION 'injected'; END $$;
                CREATE CONSTRAINT TRIGGER reject_owner_commit AFTER INSERT ON job_cron_owners
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_owner_commit()
                """).execute());
        try {
            assertThrows(ExecutionException.class, () -> elect(nominal(JOB, 0)));

            assertEquals(List.of(), executionIds());
            assertEquals(0, ownerCount());
        } finally {
            await(pool.query("DROP FUNCTION reject_owner_commit() CASCADE").execute());
        }
    }

    // --- Manual and nominal ---

    @Test
    @DisplayName("a manual owner blocks unmanaged and managed ticks, reserved and running")
    void manualBlocksNominal() throws Exception {
        JobExecution manual = manual(JOB);
        assertInstanceOf(ManualOutcome.Admitted.class, admitManual(manual));

        assertEquals(TickOutcome.BUSY, elect(nominal(JOB, 0)));
        assertEquals(TickOutcome.BUSY, admitTick(nominal(JOB, 0)));
        assertTrue(activate(manual));
        assertEquals(TickOutcome.BUSY, elect(nominal(JOB, 0)));
        assertEquals(TickOutcome.BUSY, admitTick(nominal(JOB, 0)));

        assertEquals(List.of(manual.id()), executionIds());
    }

    @Test
    @DisplayName("a nominal owner blocks a manual run, reserved and running")
    void nominalBlocksManual() throws Exception {
        JobExecution nominal = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, admitTick(nominal));

        assertInstanceOf(ManualOutcome.Busy.class, admitManual(manual(JOB)));
        assertTrue(activate(nominal));
        assertInstanceOf(ManualOutcome.Busy.class, admitManual(manual(JOB)));

        assertEquals(List.of(nominal.id()), executionIds());
    }

    @Test
    @DisplayName("a second manual run is refused until the first is released")
    void manualBlocksManual() throws Exception {
        JobExecution first = manual(JOB);
        assertInstanceOf(ManualOutcome.Admitted.class, admitManual(first));

        assertInstanceOf(ManualOutcome.Busy.class, admitManual(manual(JOB)));
        call(() -> store.release(JOB, first.id()));
        assertInstanceOf(ManualOutcome.Admitted.class, admitManual(manual(JOB)));
    }

    @Test
    @DisplayName("jobs are owned independently")
    void independentJobs() throws Exception {
        JobExecution first = nominal(JOB, 0);
        JobExecution other = nominal(OTHER_JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(first));
        assertTrue(activate(first));

        assertEquals(TickOutcome.ELECTED, elect(other));
        assertTrue(activate(other));
        call(() -> store.release(OTHER_JOB, other.id()));

        assertEquals(first.id(), owner(JOB).getUUID("execution_id"));
        assertEquals(1, ownerCount());
    }

    @Test
    @DisplayName("an uncommitted owner of one job does not hold up another job")
    void independentJobsDoNotWait() throws Exception {
        Held held = begin();
        try {
            await(held.connection
                    .preparedQuery("INSERT INTO job_cron_owners (job_id, execution_id, node_id) VALUES ($1, $2, 'x')")
                    .execute(Tuple.of(JOB, UUID.randomUUID())));

            assertEquals(TickOutcome.ELECTED, elect(nominal(OTHER_JOB, 0)));
        } finally {
            held.rollback();
        }
    }

    // --- Activation ---

    @Test
    @DisplayName("activation removes the expiry, once")
    void activation() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));

        assertTrue(activate(execution));

        assertNull(owner(JOB).getOffsetDateTime("reserved_until"));
        assertFalse(activate(execution));
        assertNull(owner(JOB).getOffsetDateTime("reserved_until"));
    }

    @Test
    @DisplayName("activation of an unknown token or of another job's token changes nothing")
    void activationMatchesJobAndToken() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));

        assertFalse(call(() -> store.activate(JOB, UUID.randomUUID())));
        assertFalse(call(() -> store.activate(OTHER_JOB, execution.id())));

        assertTrue(owner(JOB).getOffsetDateTime("reserved_until") != null);
    }

    @Test
    @DisplayName("an expired reservation cannot be activated, even before a successor replaces it")
    void expiredActivation() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        expire(JOB);

        assertFalse(activate(execution));
    }

    @Test
    @DisplayName("concurrent activations of one reservation have one winner")
    void concurrentActivations() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));

        List<Future<Boolean>> attempts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            attempts.add(start(() -> store.activate(JOB, execution.id())));
        }

        int winners = 0;
        for (Future<Boolean> attempt : attempts) {
            if (await(attempt)) {
                winners++;
            }
        }
        assertEquals(1, winners);
    }

    @Test
    @DisplayName("an activation that waits past its expiry behind a lock that changed nothing is refused")
    void activationJudgesExpiryAfterLockWait() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        await(pool.query("UPDATE job_cron_owners SET reserved_until = clock_timestamp() + interval '700 milliseconds'")
                .execute());
        Held held = holdOwner(JOB);
        Future<Boolean> activation;
        try {
            activation = start(() -> store.activate(JOB, execution.id()));
            awaitLockWaiter();
            await(held.connection.query("SELECT pg_sleep(0.9)").execute());
        } finally {
            held.rollback();
        }

        assertFalse(await(activation));
        assertTrue(owner(JOB).getOffsetDateTime("reserved_until") != null);
    }

    @Test
    @DisplayName("an activation that waits behind a successor's reservation is refused")
    void activationLosesToSuccessor() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        UUID successor = UUID.randomUUID();
        Held held = holdOwner(JOB);
        Future<Boolean> activation;
        try {
            activation = start(() -> store.activate(JOB, execution.id()));
            awaitLockWaiter();
            await(held.connection
                    .preparedQuery("UPDATE job_cron_owners SET execution_id = $1, node_id = 'node-b'")
                    .execute(Tuple.of(successor)));
        } finally {
            held.commit();
        }

        assertFalse(await(activation));
        assertEquals(successor, owner(JOB).getUUID("execution_id"));
    }

    @Test
    @DisplayName("a contender that waits behind an activation is busy, even though the reservation it saw had expired")
    void contenderLosesToActivation() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        expire(JOB);
        Held held = begin();
        Future<TickOutcome> contender;
        try {
            await(held.connection
                    .query("UPDATE job_cron_owners SET reserved_until = NULL")
                    .execute());
            contender = start(() -> store.electTick(nominal(JOB, 1)));
            awaitLockWaiter();
        } finally {
            held.commit();
        }

        assertEquals(TickOutcome.BUSY, await(contender));
        assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
    }

    @Test
    @DisplayName("concurrent contenders for a free job elect one execution and store no other")
    void concurrentContenders() throws Exception {
        List<Future<TickOutcome>> attempts = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            JobExecution candidate = nominal(JOB, i);
            attempts.add(start(() -> store.electTick(candidate)));
        }

        List<TickOutcome> outcomes = new ArrayList<>();
        for (Future<TickOutcome> attempt : attempts) {
            outcomes.add(await(attempt));
        }

        assertEquals(1, outcomes.stream().filter(TickOutcome.ELECTED::equals).count());
        assertEquals(5, outcomes.stream().filter(TickOutcome.BUSY::equals).count());
        assertEquals(List.of(owner(JOB).getUUID("execution_id")), executionIds());
    }

    @Test
    @DisplayName("concurrent contenders for an expired reservation produce one successor")
    void concurrentTakeover() throws Exception {
        JobExecution stranded = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(stranded));
        expire(JOB);

        List<Future<TickOutcome>> attempts = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            JobExecution candidate = nominal(JOB, i);
            attempts.add(start(() -> store.electTick(candidate)));
        }

        int elected = 0;
        for (Future<TickOutcome> attempt : attempts) {
            if (await(attempt) == TickOutcome.ELECTED) {
                elected++;
            }
        }
        assertEquals(1, elected);
        assertEquals(2, executionIds().size());
    }

    // --- Lost confirmation, release and revocation ---

    @Test
    @DisplayName("a reservation whose confirmation was lost blocks until it expires, then a successor takes over")
    void strandedReservation() throws Exception {
        JobExecution stranded = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(stranded));
        assertEquals(TickOutcome.BUSY, elect(nominal(JOB, 1)));
        expire(JOB);

        JobExecution successor = nominal(JOB, 1);
        assertEquals(TickOutcome.ELECTED, elect(successor));

        assertFalse(activate(stranded));
        assertTrue(activate(successor));
    }

    @Test
    @DisplayName("a stale release or revocation does not touch a successor")
    void staleRelease() throws Exception {
        JobExecution stranded = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(stranded));
        expire(JOB);
        JobExecution successor = nominal(JOB, 1);
        assertEquals(TickOutcome.ELECTED, elect(successor));

        call(() -> store.revoke(JOB, stranded.id()));
        call(() -> store.release(JOB, stranded.id()));
        assertEquals(successor.id(), owner(JOB).getUUID("execution_id"));

        assertTrue(activate(successor));
        call(() -> store.release(JOB, stranded.id()));
        assertEquals(successor.id(), owner(JOB).getUUID("execution_id"));
    }

    @Test
    @DisplayName("release removes a running owner and can be repeated")
    void releaseRunning() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        assertTrue(activate(execution));

        call(() -> store.release(JOB, execution.id()));
        assertEquals(0, ownerCount());
        call(() -> store.release(JOB, execution.id()));
        assertEquals(0, ownerCount());
    }

    @Test
    @DisplayName("release removes a reservation")
    void releaseReserved() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));

        call(() -> store.release(JOB, execution.id()));

        assertEquals(0, ownerCount());
    }

    @Test
    @DisplayName("revocation removes the matching reservation, expired or not")
    void revokeReserved() throws Exception {
        JobExecution first = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(first));
        call(() -> store.revoke(JOB, first.id()));
        assertEquals(0, ownerCount());

        JobExecution second = nominal(JOB, 1);
        assertEquals(TickOutcome.ELECTED, elect(second));
        expire(JOB);
        call(() -> store.revoke(JOB, second.id()));
        assertEquals(0, ownerCount());
    }

    @Test
    @DisplayName("revocation leaves a running owner in place")
    void revokeRunning() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        assertTrue(activate(execution));

        call(() -> store.revoke(JOB, execution.id()));

        assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
    }

    // --- Independence from the execution lifecycle ---

    @Test
    @DisplayName("abandoning a running execution, as after a missed heartbeat, does not release its job")
    void abandonmentKeepsOwner() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        assertTrue(activate(execution));

        assertTrue(await(repository.completeExecution(
                        execution.id(), JobState.ABANDONED, "heartbeat lost", "Abandoned", ProgressSnapshot.EMPTY))
                .isPresent());

        assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
        assertNull(owner(JOB).getOffsetDateTime("reserved_until"));
        assertEquals(TickOutcome.BUSY, elect(nominal(JOB, 1)));
    }

    @Test
    @DisplayName("a terminal state does not release the job")
    void completionKeepsOwner() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        assertTrue(activate(execution));

        assertTrue(await(repository.completeExecution(
                        execution.id(), JobState.SUCCEEDED, null, null, ProgressSnapshot.EMPTY))
                .isPresent());

        assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
    }

    @Test
    @DisplayName("purging the execution of a running owner does not release its job")
    void purgeKeepsOwner() throws Exception {
        JobExecution execution = manual(JOB);
        assertInstanceOf(ManualOutcome.Admitted.class, admitManual(execution));
        assertTrue(activate(execution));
        await(pool.query("UPDATE job_executions SET state = 'ABANDONED',"
                        + " completed_at = NOW() - interval '10 days', updated_at = NOW() - interval '10 days'")
                .execute());

        assertEquals(1, await(repository.purgeTerminalExecutions(Duration.ofDays(7), 100)));

        assertEquals(List.of(), executionIds());
        assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
        assertInstanceOf(ManualOutcome.Busy.class, admitManual(manual(JOB)));
    }

    @Test
    @DisplayName("a worker's heartbeat row is not removed while it owns a job, and is once the job is released")
    void ownerKeepsHeartbeat() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        assertTrue(activate(execution));
        // Finished, so the owner row alone is what protects the heartbeat.
        await(repository.completeExecution(execution.id(), JobState.SUCCEEDED, null, null, ProgressSnapshot.EMPTY));

        call(() -> repository.removeServer("node-a"));

        assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
        assertEquals(1, heartbeatCount("node-a"));

        call(() -> store.release(JOB, execution.id()));
        call(() -> repository.removeServer("node-a"));

        assertEquals(0, heartbeatCount("node-a"));
    }

    @Test
    @DisplayName("owned executions are the node's reserved and running tokens, and no other node's")
    void ownedExecutions() throws Exception {
        assertEquals(
                Set.of(),
                await(repository.serverHeartbeat("node-a", Duration.ofHours(1), Map.of()))
                        .orElseThrow());
        JobExecution running = nominal(JOB, 0);
        JobExecution reserved = nominal(OTHER_JOB, 0);
        JobExecution foreign = execution("foreign", TICK, "node-b");
        await(repository.serverHeartbeat("node-b", Duration.ofHours(1)));
        assertEquals(TickOutcome.ELECTED, elect(running));
        assertTrue(activate(running));
        assertEquals(TickOutcome.ELECTED, elect(reserved));
        assertEquals(TickOutcome.ELECTED, elect(foreign));

        assertEquals(
                Set.of(running.id(), reserved.id()),
                await(repository.serverHeartbeat("node-a", Duration.ofHours(1), Map.of()))
                        .orElseThrow());
        assertEquals(
                Set.of(foreign.id()),
                await(repository.serverHeartbeat("node-b", Duration.ofHours(1), Map.of()))
                        .orElseThrow());

        call(() -> store.release(JOB, running.id()));

        assertEquals(
                Set.of(reserved.id()),
                await(repository.serverHeartbeat("node-a", Duration.ofHours(1), Map.of()))
                        .orElseThrow());
    }

    private static long heartbeatCount(String serverId) throws Exception {
        return await(pool.preparedQuery("SELECT COUNT(*) FROM job_server_heartbeats WHERE server_id = $1")
                .execute(Tuple.of(serverId))
                .map(rows -> rows.iterator().next().getLong(0)));
    }

    // --- Connections and bounds ---

    @Test
    @DisplayName("every admission and owner operation completes on a pool of one connection")
    void oneConnection(Vertx vertx) throws Exception {
        Pool single = pool(vertx, 1);
        try {
            var narrow = new PgCronRepository(
                    new PgJobRepository(single, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
            JobExecution unmanaged = nominal(JOB, 0);
            assertEquals(TickOutcome.ELECTED, call(() -> narrow.electTick(unmanaged)));
            assertEquals(TickOutcome.BUSY, call(() -> narrow.electTick(nominal(JOB, 1))));
            assertTrue(call(() -> narrow.activate(JOB, unmanaged.id())));
            call(() -> narrow.release(JOB, unmanaged.id()));

            JobExecution managed = nominal(JOB, 1);
            assertEquals(TickOutcome.ELECTED, call(() -> narrow.admitManagedTick(managed, TIMEOUT)));
            assertInstanceOf(ManualOutcome.Busy.class, call(() -> narrow.admitManual(manual(JOB), TIMEOUT)));
            call(() -> narrow.revoke(JOB, managed.id()));

            assertInstanceOf(ManualOutcome.Admitted.class, call(() -> narrow.admitManual(manual(JOB), TIMEOUT)));
        } finally {
            await(single.close());
        }
    }

    @Test
    @DisplayName("an election blocked on the owner row past its bound fails and stores nothing")
    void electionLockTimeout() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        Held held = holdOwner(JOB);
        try {
            assertThrows(ExecutionException.class, () -> elect(nominal(JOB, 1)));
        } finally {
            held.rollback();
        }

        assertEquals(List.of(execution.id()), executionIds());
    }

    @Test
    @DisplayName("activation blocked on the owner row past its bound fails and leaves the reservation")
    void activationLockTimeout() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        Held held = holdOwner(JOB);
        try {
            assertThrows(ExecutionException.class, () -> activate(execution));
        } finally {
            held.rollback();
        }

        assertTrue(owner(JOB).getOffsetDateTime("reserved_until") != null);
    }

    @Test
    @DisplayName("release blocked on the owner row past its bound fails and can be repeated")
    void releaseLockTimeout() throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        Held held = holdOwner(JOB);
        try {
            assertThrows(ExecutionException.class, () -> call(() -> store.release(JOB, execution.id())));
        } finally {
            held.rollback();
        }

        call(() -> store.release(JOB, execution.id()));
        assertEquals(0, ownerCount());
    }

    @Test
    @DisplayName("release waiting for a connection stays unanswered past its bound, then fails with its token intact")
    void releasePoolWait(Vertx vertx) throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        assertTrue(activate(execution));
        Pool single = pool(vertx, 1);
        try {
            var narrow = new PgCronRepository(
                    new PgJobRepository(single, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
            SqlConnection held = await(single.getConnection());
            Future<Void> release;
            try {
                long started = System.nanoTime();
                release = start(() -> narrow.release(JOB, execution.id()));
                // The bound is measured from the call, but nothing enforces it until a connection is acquired.
                Thread.sleep(PgCronRepository.OWNERSHIP_TIMEOUT.plusMillis(500).toMillis());
                assertFalse(
                        release.isComplete(),
                        "answered without a connection after " + Duration.ofNanos(System.nanoTime() - started));
            } finally {
                await(held.close());
            }

            ExecutionException failure = assertThrows(ExecutionException.class, () -> await(release));
            TimeoutException timeout = assertInstanceOf(TimeoutException.class, failure.getCause());
            assertInstanceOf(TransactionDeadlineExceededException.class, timeout.getCause());
            // The one connection serializes this query behind the failed attempt's rollback.
            await(single.query("SELECT 1").execute());
            assertEquals(execution.id(), owner(JOB).getUUID("execution_id"));
            assertNull(owner(JOB).getOffsetDateTime("reserved_until"));

            call(() -> narrow.release(JOB, execution.id()));
            assertEquals(0, ownerCount());
        } finally {
            await(single.close());
        }
    }

    @Test
    @DisplayName("an owner operation keeps a lock timeout shorter than its own bound")
    void shorterLockTimeoutIsKept(Vertx vertx) throws Exception {
        JobExecution execution = nominal(JOB, 0);
        assertEquals(TickOutcome.ELECTED, elect(execution));
        Pool limited = pool(vertx, 1, Map.of("lock_timeout", "200ms"));
        Held held = holdOwner(JOB);
        try {
            await(limited.query("SELECT 1").execute());
            var bounded = new PgCronRepository(
                    new PgJobRepository(limited, new PgDbExceptionMapper(), DbSchemas.empty(), "test-node"));
            long started = System.nanoTime();

            assertThrows(ExecutionException.class, () -> call(() -> bounded.release(JOB, execution.id())));

            assertTrue(System.nanoTime() - started
                    < PgCronRepository.OWNERSHIP_TIMEOUT.minusMillis(500).toNanos());
        } finally {
            held.rollback();
            await(limited.close());
        }
    }

    // --- Helpers ---

    private static Pool pool(Vertx vertx, int size) {
        return pool(vertx, size, Map.of());
    }

    private static Pool pool(Vertx vertx, int size, Map<String, String> settings) {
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

    private static TickOutcome elect(JobExecution execution) throws Exception {
        return call(() -> store.electTick(execution));
    }

    private static TickOutcome admitTick(JobExecution execution) throws Exception {
        return call(() -> store.admitManagedTick(execution, TIMEOUT));
    }

    private static ManualOutcome admitManual(JobExecution execution) throws Exception {
        return call(() -> store.admitManual(execution, TIMEOUT));
    }

    private static boolean activate(JobExecution execution) throws Exception {
        return call(() -> store.activate(execution.jobId(), execution.id()));
    }

    private static void expire(String jobId) throws Exception {
        await(pool.preparedQuery("UPDATE job_cron_owners SET reserved_until = clock_timestamp() - interval '1 second'"
                        + " WHERE job_id = $1")
                .execute(Tuple.of(jobId)));
    }

    private static Row owner(String jobId) throws Exception {
        return await(pool.preparedQuery("SELECT * FROM job_cron_owners WHERE job_id = $1")
                .execute(Tuple.of(jobId))
                .map(rows -> rows.iterator().next()));
    }

    private static long ownerCount() throws Exception {
        return await(pool.query("SELECT COUNT(*) FROM job_cron_owners")
                .execute()
                .map(rows -> rows.iterator().next().getLong(0)));
    }

    private static List<UUID> executionIds() throws Exception {
        return await(pool.query("SELECT id FROM job_executions ORDER BY created_at, id")
                .execute()
                .map(rows -> {
                    List<UUID> ids = new ArrayList<>();
                    rows.forEach(row -> ids.add(row.getUUID("id")));
                    return ids;
                }));
    }

    private static Instant databaseTime() throws Exception {
        return await(pool.query("SELECT clock_timestamp() AS t")
                .execute()
                .map(rows -> rows.iterator().next().getOffsetDateTime("t").toInstant()));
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

    private static Held holdOwner(String jobId) throws Exception {
        Held held = begin();
        await(held.connection
                .preparedQuery("SELECT 1 FROM job_cron_owners WHERE job_id = $1 FOR UPDATE")
                .execute(Tuple.of(jobId)));
        return held;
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
                throw new AssertionError("no session started waiting for the owner row");
            }
            Thread.sleep(20);
        }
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

    /** A candidate for the job's {@code n}-th nominal tick. */
    private static JobExecution nominal(String jobId, int n) {
        return execution(jobId, TICK.plus(n, ChronoUnit.HOURS), "node-a");
    }

    private static JobExecution manual(String jobId) {
        return execution(jobId, null, "node-a");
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
