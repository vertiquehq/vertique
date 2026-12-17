// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.JobCoordinator;
import dev.vertique.job.JobCoordinatorConfig;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Dead-node recovery by a running coordinator, against a real PostgreSQL instance and through the production
 * {@code NotifyingJobRepository} decorator.
 *
 * <p>A dead node's delayed executions are recovered by a coordinator that reads them with {@code findByLockedBy} and
 * writes each recovery afterwards, fenced by the claim it read. Two tests place a re-claim between that read and the
 * writes: one by a live node, and one by the dead node's own identity at a new attempt, as a node that stalled past
 * the heartbeat timeout and woke would. The control recovers a retryable, an exhausted and a cron orphan together
 * with the cron owner. The remaining tests cover when a coordinator may recover at all: only after its own heartbeat
 * has been healthy for the full timeout, never its own node, and that a stopping node which still owns a cron job
 * keeps its heartbeat row.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class JobCoordinatorRecoveryFenceIT {

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("job_recovery_fence_test")
            .withMigration("classpath:db/migration/job");

    private static final String DEAD_NODE = "dead-node";
    private static final String LIVE_NODE = "live-node";

    static Pool pool;
    static PgDbExceptionMapper mapper = new PgDbExceptionMapper();

    @BeforeAll
    static void setUp(Vertx vertx, VertxTestContext ctx) {
        DbPoolConfig config = db.toPoolConfig();
        pool = PgBuilder.pool()
                .with(new io.vertx.sqlclient.PoolOptions().setMaxSize(10))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password()))
                .using(vertx)
                .build();
        ctx.completeNow();
    }

    @AfterAll
    static void tearDown() {
        if (pool != null) {
            pool.close();
        }
    }

    @BeforeEach
    void reset() throws Exception {
        await(pool.query("TRUNCATE TABLE job_executions, job_cron_owners, job_server_heartbeats CASCADE")
                .execute());
    }

    // --- The claim fence ---

    @Test
    @DisplayName("an orphan claimed again by another node between the coordinator's read and its write is left"
            + " untouched")
    void reclaimedOrphansAreLeftAlone(Vertx vertx) throws Exception {
        assertReclaimedOrphansAreLeftAlone(vertx, LIVE_NODE);
    }

    @Test
    @DisplayName("an orphan the same node re-claims at a new attempt between the coordinator's read and its write"
            + " is left untouched")
    void orphansReclaimedByTheSameNodeAreLeftAlone(Vertx vertx) throws Exception {
        // A node that stalled past the heartbeat timeout wakes and claims its own orphan again: the row has
        // the same locked_by and a new attempt, so only the attempt tells the stale write apart.
        assertReclaimedOrphansAreLeftAlone(vertx, DEAD_NODE);
    }

    private void assertReclaimedOrphansAreLeftAlone(Vertx vertx, String reclaimingNode) throws Exception {
        registerStale(DEAD_NODE);
        Orphans orphans = claimDelayedOrphansAsDeadNode();
        PgJobRepository reclaimingRepository = new PgJobRepository(pool, mapper, DbSchemas.empty(), reclaimingNode);
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger settledWrites = new AtomicInteger();

        // The coordinator's repository is the production decorator over the real repository; after its
        // read returns, the reclaiming node claims each orphan again.
        JobRepository decorated = decoratedRepository();
        JobRepository interleaving = mock(JobRepository.class, withSettings().defaultAnswer(delegatesTo(decorated)));
        doAnswer(invocation -> decorated.findByLockedBy(DEAD_NODE).compose(read -> {
                    if (read.isEmpty() || reads.getAndIncrement() > 0) {
                        return Future.succeededFuture(read);
                    }
                    Future<Void> reclaimed = reclaim(reclaimingRepository, orphans);
                    if (reclaimingNode.equals(DEAD_NODE)) {
                        // A node that woke up heartbeats again. The timestamp is in the future, so it cannot
                        // go stale a second time while the test runs.
                        reclaimed = reclaimed.compose(ignored -> pool.preparedQuery(
                                        "UPDATE job_server_heartbeats SET last_heartbeat = NOW() + interval '1 hour'"
                                                + " WHERE server_id = $1")
                                .execute(Tuple.of(DEAD_NODE))
                                .<Void>mapEmpty());
                    }
                    return reclaimed.map(read);
                }))
                .when(interleaving)
                .findByLockedBy(DEAD_NODE);
        doAnswer(invocation -> decorated
                        .abandonClaimedAndScheduleRetry(
                                invocation.getArgument(0),
                                invocation.getArgument(1),
                                invocation.getArgument(2),
                                invocation.getArgument(3),
                                invocation.getArgument(4),
                                invocation.getArgument(5),
                                invocation.getArgument(6),
                                invocation.getArgument(7))
                        .onComplete(result -> settledWrites.incrementAndGet()))
                .when(interleaving)
                .abandonClaimedAndScheduleRetry(any(), eq(DEAD_NODE), anyInt(), any(), any(), any(), any(), anyInt());
        doAnswer(invocation -> decorated
                        .completeClaimedExecution(
                                invocation.getArgument(0),
                                invocation.getArgument(1),
                                invocation.getArgument(2),
                                invocation.getArgument(3),
                                invocation.getArgument(4),
                                invocation.getArgument(5),
                                invocation.getArgument(6))
                        .onComplete(result -> settledWrites.incrementAndGet()))
                .when(interleaving)
                .completeClaimedExecution(any(), eq(DEAD_NODE), anyInt(), any(), any(), any(), any());

        // A renewal during the snapshot defeats the locked recheck. With a different
        // claimant the stale marker is still recovered and the attempt fences do the work.
        AtomicInteger rechecks = new AtomicInteger();
        doAnswer(invocation -> decorated
                        .recoverCronOwners(
                                invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2))
                        .onSuccess(result -> rechecks.incrementAndGet()))
                .when(interleaving)
                .recoverCronOwners(eq(DEAD_NODE), any(), any());
        runCoordinatorUntil(
                vertx,
                interleaving,
                () -> reclaimingNode.equals(DEAD_NODE)
                        ? rechecks.get() > 0
                        : settledWrites.get() >= 2 && !heartbeatServers().contains(DEAD_NODE));
        if (reclaimingNode.equals(DEAD_NODE)) {
            assertEquals(0, settledWrites.get(), "a renewed node must be left alone");
        }

        assertTrue(reads.get() >= 1, "the interleaving read must have happened");
        for (UUID id : orphans.all()) {
            JobExecution row = await(decorated.findById(id)).orElseThrow();
            assertEquals(JobState.PROCESSING, row.state(), "the new claim must stay PROCESSING");
            assertEquals(reclaimingNode, row.lockedBy(), "the new claim must keep its owner");
            assertNull(row.errorType(), "recovery must not have recorded a crash on the new claim");
        }
        assertEquals(
                1,
                await(decorated.findById(orphans.retryable())).orElseThrow().attemptNumber(),
                "the re-claim's attempt must not be advanced again by recovery");
        assertEquals(
                reclaimingNode.equals(DEAD_NODE),
                heartbeatServers().contains(DEAD_NODE),
                "only a node that is heartbeating again keeps its row");
    }

    @Test
    @DisplayName("control: without a re-claim recovery retries, dead-letters and abandons the orphans and revokes"
            + " the cron owner")
    void unclaimedOrphansAreRecovered(Vertx vertx) throws Exception {
        registerStale(DEAD_NODE);
        Orphans orphans = claimDelayedOrphansAsDeadNode();
        UUID cron = insertOwnedCronOrphan(DEAD_NODE);
        JobRepository decorated = decoratedRepository();

        runCoordinatorUntil(vertx, decorated, () -> !heartbeatServers().contains(DEAD_NODE));

        JobExecution retried = await(decorated.findById(orphans.retryable())).orElseThrow();
        assertEquals(JobState.ENQUEUED, retried.state());
        assertEquals(1, retried.attemptNumber());
        assertNull(retried.lockedBy());
        assertEquals(
                JobState.DEAD_LETTER,
                await(decorated.findById(orphans.exhausted())).orElseThrow().state());
        assertEquals(
                JobState.ABANDONED,
                await(decorated.findById(cron)).orElseThrow().state());
        assertEquals(0, ownerCount(DEAD_NODE));
    }

    @Test
    @DisplayName("an owner whose execution was purged is revoked, and only then is the dead node's row removed")
    void purgedOwnerIsRevoked(Vertx vertx) throws Exception {
        registerStale(DEAD_NODE);
        insertOwnedCronOrphan(DEAD_NODE);
        await(pool.query("DELETE FROM job_executions").execute());

        runCoordinatorUntil(
                vertx, decoratedRepository(), () -> !heartbeatServers().contains(DEAD_NODE));

        assertEquals(0, ownerCount(DEAD_NODE));
    }

    // --- When a coordinator may recover ---

    @Test
    @DisplayName(
            "a coordinator does not recover another node before its own heartbeat was healthy for the full timeout")
    void recoveryWaitsForTheFullTimeout(Vertx vertx) throws Exception {
        registerStale(DEAD_NODE);
        insertOwnedCronOrphan(DEAD_NODE);
        JobCoordinator coordinator = coordinator(vertx, decoratedRepository(), "surviving-node", 3_000);
        long startedAt = System.nanoTime();
        await(coordinator.start());
        try {
            awaitCondition(() -> ownerCount(DEAD_NODE) == 0, "the dead node's owner was never revoked");
            assertTrue(
                    System.nanoTime() - startedAt >= Duration.ofMillis(3_000).toNanos(),
                    "the owner was revoked before the coordinator had been healthy for the heartbeat timeout");
        } finally {
            await(coordinator.stop());
        }
    }

    @Test
    @DisplayName("a coordinator whose own heartbeat writes fail recovers nothing")
    void unhealthyCoordinatorRecoversNothing(Vertx vertx) throws Exception {
        registerStale(DEAD_NODE);
        UUID cron = insertOwnedCronOrphan(DEAD_NODE);
        JobRepository decorated = decoratedRepository();
        JobRepository failing = mock(JobRepository.class, withSettings().defaultAnswer(delegatesTo(decorated)));
        AtomicInteger attempts = new AtomicInteger();
        org.mockito.stubbing.Answer<Future<Void>> failure = invocation -> {
            attempts.incrementAndGet();
            return Future.failedFuture(new IllegalStateException("injected heartbeat failure"));
        };
        doAnswer(failure).when(failing).serverHeartbeat(anyString());
        doAnswer(failure).when(failing).serverHeartbeat(anyString(), any(Duration.class));
        doAnswer(failure).when(failing).serverHeartbeat(anyString(), any(Duration.class), anyMap());

        JobCoordinator coordinator = coordinator(vertx, failing, "unhealthy-node", 2_000);
        await(coordinator.start());
        try {
            // Twice the timeout, with many scan intervals in the second half.
            Thread.sleep(4_000);
        } finally {
            await(coordinator.stop());
        }

        assertTrue(attempts.get() > 1, "the coordinator must have kept trying to heartbeat");
        assertTrue(heartbeatServers().contains(DEAD_NODE));
        assertEquals(1, ownerCount(DEAD_NODE));
        assertEquals(
                JobState.PROCESSING,
                await(decorated.findById(cron)).orElseThrow().state());
    }

    @Test
    @DisplayName("a coordinator does not recover its own node, even when its stored heartbeat looks stale")
    void coordinatorExcludesItself(Vertx vertx) throws Exception {
        String self = "self-node";
        registerStale(self);
        UUID own = insertOwnedCronOrphan(self);
        registerStale(DEAD_NODE);
        insertOwnedCronOrphan(DEAD_NODE);

        // The heartbeat reports success without writing, so the stored row stays stale for the whole test.
        JobRepository decorated = decoratedRepository();
        JobRepository frozen = mock(JobRepository.class, withSettings().defaultAnswer(delegatesTo(decorated)));
        doAnswer(invocation -> Future.succeededFuture()).when(frozen).serverHeartbeat(self);
        doAnswer(invocation -> Future.succeededFuture()).when(frozen).serverHeartbeat(eq(self), any(Duration.class));
        doAnswer(invocation -> Future.succeededFuture(Optional.of(Set.of())))
                .when(frozen)
                .serverHeartbeat(eq(self), any(Duration.class), anyMap());

        JobCoordinator coordinator = coordinator(vertx, frozen, self, 2_000);
        await(coordinator.start());
        try {
            awaitCondition(() -> !heartbeatServers().contains(DEAD_NODE), "the other dead node was never recovered");
            // Several more scans, any of which would pick this node up if it were not excluded.
            Thread.sleep(1_500);
            assertTrue(heartbeatServers().contains(self));
            assertEquals(1, ownerCount(self));
            assertEquals(
                    JobState.PROCESSING,
                    await(decorated.findById(own)).orElseThrow().state());
        } finally {
            await(coordinator.stop());
        }
    }

    @Test
    @DisplayName("a stopping node that still owns a cron job keeps its heartbeat row, even with nothing PROCESSING")
    void stopKeepsHeartbeatOfAnOwningNode(Vertx vertx) throws Exception {
        String self = "stopping-node";
        JobCoordinator coordinator = coordinator(vertx, decoratedRepository(), self, 2_000);
        await(coordinator.start());
        try {
            assertTrue(heartbeatServers().contains(self));
            insertOwnedCronOrphan(self);
            await(pool.query("UPDATE job_executions SET state = 'SUCCEEDED'").execute());
        } finally {
            await(coordinator.stop());
        }

        assertTrue(heartbeatServers().contains(self));
        assertEquals(1, ownerCount(self));
    }

    @Test
    @DisplayName("the production repository graph forwards the writer's heartbeat timeout to the stored row")
    void heartbeatTimeoutIsForwarded() throws Exception {
        await(decoratedRepository().serverHeartbeat("publishing-node", Duration.ofMillis(1_234)));

        Long stored = await(pool.query("SELECT heartbeat_timeout_ms FROM job_server_heartbeats"
                        + " WHERE server_id = 'publishing-node'")
                .execute()
                .map(rows -> rows.iterator().next().getLong(0)));
        assertEquals(1_234L, stored);
    }

    // --- Scenario ---

    private record Orphans(UUID retryable, UUID exhausted) {
        List<UUID> all() {
            return List.of(retryable, exhausted);
        }
    }

    /** Saves one delayed execution per recovery branch and claims both as the dead node. */
    private Orphans claimDelayedOrphansAsDeadNode() throws Exception {
        PgJobRepository deadRepository = new PgJobRepository(pool, mapper, DbSchemas.empty(), DEAD_NODE);
        String queue = "fence-" + UUID.randomUUID();
        UUID retryable = await(deadRepository.save(execution(JobType.DELAYED, queue, 0, 3)));
        UUID exhausted = await(deadRepository.save(execution(JobType.DELAYED, queue, 2, 3)));
        List<JobExecution> claimed = await(deadRepository.claimNextJob(queue, 10));
        assertEquals(2, claimed.size(), "the dead node must claim both executions");
        return new Orphans(retryable, exhausted);
    }

    /** Stores a {@code PROCESSING} cron execution of the node together with its running owner row. */
    private UUID insertOwnedCronOrphan(String node) throws Exception {
        UUID id = UUID.randomUUID();
        await(pool.preparedQuery("WITH e AS (INSERT INTO job_executions (id, job_id, job_type, handler, state,"
                        + " locked_by) VALUES ($1, $2, 'CRON', 'job.fence', 'PROCESSING', $3) RETURNING id, job_id)"
                        + " INSERT INTO job_cron_owners (job_id, execution_id, node_id) SELECT job_id, id, $3 FROM e")
                .execute(Tuple.of(id, "fence-cron-" + id, node)));
        return id;
    }

    /** Puts each orphan back on the queue, at the next attempt, and claims it again as the given node. */
    private Future<Void> reclaim(PgJobRepository reclaimingRepository, Orphans orphans) {
        return pool.preparedQuery("UPDATE job_executions SET state = 'ENQUEUED', locked_by = NULL, started_at = NULL,"
                        + " attempt = attempt + 1, scheduled_at = NOW() - interval '1 second'"
                        + " WHERE id = ANY($1) RETURNING queue")
                .execute(Tuple.of(orphans.all().toArray(UUID[]::new)))
                .compose(rows -> {
                    String queue = rows.iterator().next().getString("queue");
                    return reclaimingRepository.claimNextJob(queue, 10);
                })
                .map(claimed -> {
                    assertEquals(2, claimed.size(), "the reclaiming node must claim both again");
                    return null;
                });
    }

    private static void registerStale(String node) throws Exception {
        await(pool.preparedQuery("INSERT INTO job_server_heartbeats (server_id, last_heartbeat, started_at)"
                        + " VALUES ($1, NOW() - interval '1 hour', NOW() - interval '2 hours')")
                .execute(Tuple.of(node)));
    }

    private static long ownerCount(String node) throws Exception {
        return await(pool.preparedQuery("SELECT COUNT(*) FROM job_cron_owners WHERE node_id = $1")
                .execute(Tuple.of(node))
                .map(rows -> rows.iterator().next().getLong(0)));
    }

    private static JobCoordinator coordinator(Vertx vertx, JobRepository repository, String serverId, int timeoutMs) {
        return new JobCoordinator(
                vertx,
                repository,
                JobCoordinatorConfig.builder()
                        // Wide enough that a slow build agent does not break heartbeat continuity mid-recovery.
                        .nodeHeartbeatIntervalMs(500)
                        .nodeHeartbeatTimeoutMs(timeoutMs)
                        .scanIntervalMs(250)
                        .build(),
                serverId);
    }

    private void runCoordinatorUntil(Vertx vertx, JobRepository repository, CheckedCondition handled) throws Exception {
        JobCoordinator coordinator = coordinator(vertx, repository, "surviving-node-" + UUID.randomUUID(), 2_000);
        await(coordinator.start());
        try {
            awaitCondition(handled, "the dead node was never handled");
        } finally {
            await(coordinator.stop());
        }
    }

    private static void awaitCondition(CheckedCondition condition, String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.holds()) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(100);
        }
    }

    @FunctionalInterface
    private interface CheckedCondition {
        boolean holds() throws Exception;
    }

    private static JobExecution execution(JobType type, String queue, int attempt, int maxAttempts) {
        return new JobExecution(
                UUID.randomUUID(),
                "fence-job-" + UUID.randomUUID(),
                type,
                "job.fence",
                queue,
                JobState.ENQUEUED,
                attempt,
                maxAttempts,
                null,
                0,
                null,
                Instant.now().minusSeconds(5),
                null,
                null,
                null,
                null,
                null,
                ProgressSnapshot.EMPTY,
                null,
                null,
                null);
    }

    private static List<String> heartbeatServers() throws Exception {
        List<String> servers = new java.util.ArrayList<>();
        for (Row row :
                await(pool.query("SELECT server_id FROM job_server_heartbeats").execute())) {
            servers.add(row.getString("server_id"));
        }
        return servers;
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static JobRepository decoratedRepository() {
        return DaggerJobCoordinatorRecoveryFenceIT_NodeComponent.factory()
                .create(pool)
                .jobRepository();
    }

    // --- The production repository graph ---

    @Singleton
    @Component(modules = {JobPostgresqlModule.class, ExceptionMapperModule.class})
    interface NodeComponent {

        /** The unqualified binding: the notifying decorator over the real repository. */
        JobRepository jobRepository();

        @Component.Factory
        interface Factory {
            NodeComponent create(@BindsInstance Pool pool);
        }
    }

    @Module
    static final class ExceptionMapperModule {

        @Provides
        @Singleton
        static PgDbExceptionMapper pgDbExceptionMapper() {
            return new PgDbExceptionMapper();
        }
    }
}
