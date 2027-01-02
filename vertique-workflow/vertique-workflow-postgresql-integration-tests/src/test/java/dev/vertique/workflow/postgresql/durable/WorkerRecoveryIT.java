// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.json.JsonObject;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Verifies delayed-job and outbox recovery and retry behavior across real worker processes. */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 150, unit = TimeUnit.SECONDS)
@DisplayName("Durable worker recovery")
public class WorkerRecoveryIT {

    private static final Duration STATE_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10);
    private static final long DELAYED_RETRY_MS = 5_000L;
    private static final long RELAY_RETRY_MS = 2_000L;
    private static final long RELAY_LEASE_TIMEOUT_MS = 1_000L;
    private static final String MAINTENANCE_JOB = "outbox-stale-lease-recovery";
    private static final String JOB_HISTORY = "flyway_durable_recovery_job_history";
    private static final String OUTBOX_HISTORY = "flyway_durable_recovery_outbox_history";

    static final PostgresContainer database = statementLoggingDatabase();

    private static PostgresContainer statementLoggingDatabase() {
        PostgresContainer postgres =
                new PostgresContainer("postgres:16-alpine").withDatabaseName("durable_worker_recovery_it");
        postgres.getContainer()
                .withCommand(
                        "postgres",
                        "-c",
                        "log_statement=all",
                        "-c",
                        "log_parameter_max_length=0",
                        "-c",
                        "log_parameter_max_length_on_error=0",
                        "-c",
                        "log_line_prefix=%m [%p] app=%a ");
        return postgres;
    }

    @org.junit.jupiter.api.BeforeAll
    static void migrate() throws Exception {
        migrate("classpath:db/migration/job", JOB_HISTORY);
        migrate("classpath:db/migration/inbox-outbox", OUTBOX_HISTORY);
        try (Connection connection =
                        DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "CREATE TABLE durable_business_rows (id VARCHAR(255) PRIMARY KEY, destination VARCHAR(255) NOT NULL)");
        }
    }

    private static void migrate(String location, String historyTable) {
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations(location)
                .table(historyTable)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    @Test
    @DisplayName("a surviving coordinator recovers a delayed claim before another worker succeeds")
    void recoversInterruptedDelayedClaim() throws Exception {
        String apiName = "durable-recovery-delayed-api";
        String deadWorkerName = "durable-recovery-delayed-dead";
        String survivingWorkerName = "durable-recovery-delayed-live";
        String receiptId = "recovered-" + UUID.randomUUID();
        String scope = "scope-" + UUID.randomUUID();

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given the API and first worker have fresh coordinator heartbeats and the first handler can be held
            DurableProcesses.Child api =
                    processes.startRelay("api", apiName, workerConfig(false, false), "red", false, null);
            api.awaitFreshHeartbeat(STATE_TIMEOUT);
            DurableProcesses.Child deadWorker = processes.startRelay(
                    "worker",
                    deadWorkerName,
                    jobMode(workerConfig(true, false), receiptId, "hold"),
                    "red",
                    false,
                    null);
            deadWorker.awaitFreshHeartbeat(STATE_TIMEOUT);

            // When the API commits scoped work and the worker holds its first real claim
            String executionId = api.enqueue(receiptId, "red", 3, scope);
            deadWorker.awaitMarker("JOB_HELD_READY|" + receiptId + "|0|", STATE_TIMEOUT);
            DurableProcesses.JobSnapshot held = processes.jobSnapshot(executionId);
            assertThat(held.state()).isEqualTo("PROCESSING");
            assertThat(held.attempt()).isZero();
            assertThat(held.lockedBy()).isEqualTo(deadWorker.nodeId());
            assertThat(held.startedAt()).isNotNull();

            // Then a real process death lets the surviving coordinator re-enqueue the claim before X can claim it
            deadWorker.killForcibly();
            DurableProcesses.JobSnapshot recovered = processes.awaitJobState(executionId, "ENQUEUED", 1, STATE_TIMEOUT);
            processes.awaitHeartbeatRemoved(deadWorker.nodeId(), STATE_TIMEOUT);
            assertThat(processes.jobRecoveryCount(apiName)).isPositive();
            assertThat(recovered.maxAttempts()).isEqualTo(3);
            assertThat(recovered.scheduledAt()).isNotNull();
            assertThat(recovered.databaseNow()).isAfterOrEqualTo(recovered.scheduledAt());
            assertThat(recovered.lockedBy()).isNull();
            assertThat(recovered.startedAt()).isNull();
            assertThat(recovered.errorType()).isEqualTo("NodeCrashException");
            assertThat(recovered.lastError()).contains("crashed");

            DurableProcesses.Child survivingWorker =
                    processes.startRelay("worker", survivingWorkerName, workerConfig(true, false), "red", false, null);
            survivingWorker.awaitFreshHeartbeat(STATE_TIMEOUT);
            survivingWorker.awaitMarker("JOB_STARTED|" + receiptId + "|1|" + scope + "|", STATE_TIMEOUT);
            survivingWorker.awaitReceipts(List.of(receiptId), STATE_TIMEOUT);
            DurableProcesses.JobSnapshot completed =
                    processes.awaitJobState(executionId, "SUCCEEDED", 1, STATE_TIMEOUT);
            assertThat(completed.scopeKey()).isEqualTo(scope);
            assertThat(completed.completedAt()).isNotNull();

            api.close();
            survivingWorker.close();
            processes.awaitNoSessions(apiName, SHUTDOWN_TIMEOUT);
            processes.awaitNoSessions(survivingWorkerName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.claimSelectCount(apiName)).isZero();
            assertThat(processes.claimSelectCount(survivingWorkerName)).isPositive();
        }
    }

    @Test
    @DisplayName("elected maintenance reclaims a dead relay claim and old tokens cannot settle it")
    void fencesInterruptedRelay() throws Exception {
        String coordinatorName = "durable-recovery-relay-coordinator";
        String deadWorkerName = "durable-recovery-relay-dead";
        String survivingWorkerName = "durable-recovery-relay-live";
        String aggregateId = "relay-recovered-" + UUID.randomUUID();

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given B is the sole eligible maintenance scheduler and its producer has no relay
            DurableProcesses.Child coordinator =
                    processes.startRelay("api", coordinatorName, maintenanceConfig(), "red", false, null);
            coordinator.awaitFreshHeartbeat(STATE_TIMEOUT);
            long reclaimBaseline = processes.outboxReclaimCount(coordinatorName);
            long cronBaseline = processes.cronSuccessCount(MAINTENANCE_JOB);

            // When W claims an entry and its service handler is held before settlement
            DurableProcesses.Child deadWorker = processes.startRelay(
                    "worker",
                    deadWorkerName,
                    billingMode(workerConfig(false, true), aggregateId, "hold"),
                    "red",
                    false,
                    null);
            coordinator.publish(aggregateId, "red", "scope-recovery", 3);
            deadWorker.awaitMarker("BILLING_HELD_READY|" + aggregateId + "|1|", STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot held = processes.outboxSnapshot(aggregateId);
            assertThat(held.state()).isEqualTo("PROCESSING");
            assertThat(held.attempt()).isZero();
            assertThat(held.claimedBy()).isNotBlank();
            assertThat(held.claimToken()).isNotNull();
            assertThat(held.claimedAt()).isNotNull();
            UUID deadToken = held.claimToken();

            // Then B's elected cron recovery clears the dead claim before X starts its relay
            deadWorker.killForcibly();
            processes.awaitOutboxReclaimCount(coordinatorName, reclaimBaseline + 1, STATE_TIMEOUT);
            processes.awaitCronSuccessCount(MAINTENANCE_JOB, cronBaseline + 1, STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot reclaimed =
                    processes.awaitOutboxState(aggregateId, "PENDING", STATE_TIMEOUT);
            assertThat(reclaimed.attempt()).isZero();
            assertThat(reclaimed.maxAttempts()).isEqualTo(3);
            assertThat(reclaimed.databaseNow())
                    .isAfterOrEqualTo(held.claimedAt().plusMillis(RELAY_LEASE_TIMEOUT_MS));
            assertThat(reclaimed.claimedAt()).isNull();
            assertThat(reclaimed.claimedBy()).isNull();
            assertThat(reclaimed.claimToken()).isNull();
            assertThat(processes.outboxReclaimCount(coordinatorName)).isGreaterThan(reclaimBaseline);

            // When X claims with a new token, the real repository rejects both stale settlement attempts
            DurableProcesses.Child survivingWorker = processes.startRelay(
                    "worker",
                    survivingWorkerName,
                    billingMode(workerConfig(false, true), aggregateId, "hold"),
                    "red",
                    false,
                    null);
            survivingWorker.awaitMarker("BILLING_STARTED|" + aggregateId + "|1|hold|", STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot reclaimedByX;
            long entryId = outboxId(aggregateId);
            try {
                reclaimedByX = processes.outboxSnapshot(aggregateId);
                assertThat(reclaimedByX.state()).isEqualTo("PROCESSING");
                assertThat(reclaimedByX.attempt()).isZero();
                assertThat(reclaimedByX.claimedBy()).isNotBlank().isNotEqualTo(held.claimedBy());
                assertThat(reclaimedByX.claimToken()).isNotNull().isNotEqualTo(deadToken);
                assertThat(survivingWorker.markDeadLetter(entryId, reclaimedByX.claimedBy(), deadToken))
                        .isFalse();
                assertThat(processes.outboxSnapshot(aggregateId).claimToken()).isEqualTo(reclaimedByX.claimToken());
            } finally {
                survivingWorker.releaseBilling(aggregateId);
            }

            DurableProcesses.OutboxSnapshot published =
                    processes.awaitOutboxState(aggregateId, "PUBLISHED", STATE_TIMEOUT);
            assertThat(published.attempt()).isZero();
            assertThat(published.publishedAt()).isNotNull();
            assertThat(published.claimedAt()).isNotNull();
            assertThat(published.claimedBy()).isEqualTo(reclaimedByX.claimedBy());
            assertThat(published.claimToken()).isNull();
            assertThat(survivingWorker.markDeadLetter(entryId, held.claimedBy(), deadToken))
                    .isFalse();
            DurableProcesses.OutboxSnapshot afterStaleSettlement = processes.outboxSnapshot(aggregateId);
            assertThat(afterStaleSettlement.state()).isEqualTo("PUBLISHED");
            assertThat(afterStaleSettlement.attempt()).isEqualTo(published.attempt());
            assertThat(afterStaleSettlement.publishedAt()).isEqualTo(published.publishedAt());
            assertThat(afterStaleSettlement.claimedAt()).isEqualTo(published.claimedAt());
            assertThat(afterStaleSettlement.claimedBy()).isEqualTo(published.claimedBy());
            assertThat(afterStaleSettlement.claimToken()).isNull();
            survivingWorker.assertReceipt(aggregateId);

            coordinator.close();
            survivingWorker.close();
            processes.awaitNoSessions(coordinatorName, SHUTDOWN_TIMEOUT);
            processes.awaitNoSessions(survivingWorkerName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.outboxClaimCount(coordinatorName)).isZero();
            assertThat(processes.outboxClaimCount(survivingWorkerName)).isPositive();
            assertThat(processes.outboxReclaimCount(coordinatorName)).isGreaterThan(reclaimBaseline);
        }
    }

    @Test
    @DisplayName("delayed retries observe the fixed due time, exhaust, and leave later work available")
    void keepsDelayedRetriesOnWorker() throws Exception {
        String apiName = "durable-retry-delayed-api";
        String workerName = "durable-retry-delayed-worker";
        String failingReceipt = "delayed-fail-" + UUID.randomUUID();
        String controlReceipt = "delayed-control-" + UUID.randomUUID();
        String scope = "scope-" + UUID.randomUUID();

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given A is a writer with no poller and W fails each real handler attempt
            DurableProcesses.Child api =
                    processes.startRelay("api", apiName, workerConfig(false, false), "red", false, null);
            DurableProcesses.Child worker = processes.startRelay(
                    "worker",
                    workerName,
                    jobMode(workerConfig(true, false), failingReceipt, "fail-first-hold-second"),
                    "red",
                    false,
                    null);
            String executionId = api.enqueue(failingReceipt, "red", 2, scope);

            // When the first handler failure schedules the retry
            String failedFirst = worker.awaitMarker("JOB_FAILED|" + failingReceipt + "|0|", STATE_TIMEOUT);
            String retryWrite = worker.awaitMarker("JOB_RETRY_WRITE_SUBMITTED|", STATE_TIMEOUT);
            DurableProcesses.JobSnapshot retry = processes.awaitJobState(executionId, "ENQUEUED", 1, STATE_TIMEOUT);
            Instant failedAt = timestamp(failedFirst, 3);
            Instant retrySubmittedAt = timestamp(retryWrite, 1);
            assertThat(retry.scheduledAt()).isNotNull();
            assertThat(retry.scheduledAt()).isAfterOrEqualTo(failedAt.plusMillis(DELAYED_RETRY_MS));
            assertThat(retry.scheduledAt()).isBeforeOrEqualTo(retrySubmittedAt.plusMillis(DELAYED_RETRY_MS));
            assertThat(retry.databaseNow()).isBefore(retry.scheduledAt());
            assertThat(worker.markers("JOB_STARTED|" + failingReceipt + "|")).hasSize(1);
            assertThat(retry.attempt()).isEqualTo(1);
            assertThat(retry.scopeKey()).isEqualTo(scope);

            // Then PostgreSQL claims the retry only after its fixed due time and holds it in the same worker
            worker.awaitMarker("JOB_HELD_READY|" + failingReceipt + "|1|", STATE_TIMEOUT);
            try {
                DurableProcesses.JobSnapshot processing =
                        processes.awaitJobState(executionId, "PROCESSING", 1, STATE_TIMEOUT);
                assertThat(processing.startedAt()).isNotNull().isAfterOrEqualTo(retry.scheduledAt());
                assertThat(processing.lockedBy()).isEqualTo(worker.nodeId());
                assertThat(worker.markers("JOB_STARTED|" + failingReceipt + "|"))
                        .hasSize(2);
            } finally {
                worker.releaseJob(failingReceipt);
            }
            worker.awaitMarker("JOB_FAILED|" + failingReceipt + "|1|", STATE_TIMEOUT);
            DurableProcesses.JobSnapshot deadLetter =
                    processes.awaitJobState(executionId, "DEAD_LETTER", 1, STATE_TIMEOUT);
            assertThat(deadLetter.errorType()).isNotBlank();
            assertThat(deadLetter.lastError()).contains("durable delayed delivery failure");

            String controlId = api.enqueue(controlReceipt, "red", 2, scope);
            worker.awaitReceipts(List.of(controlReceipt), STATE_TIMEOUT);
            DurableProcesses.JobSnapshot control = processes.awaitJobState(controlId, "SUCCEEDED", 0, STATE_TIMEOUT);
            assertThat(control.scopeKey()).isEqualTo(scope);
            assertThat(processes.jobSnapshot(executionId).state()).isEqualTo("DEAD_LETTER");

            api.close();
            worker.close();
            processes.awaitNoSessions(apiName, SHUTDOWN_TIMEOUT);
            processes.awaitNoSessions(workerName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.claimSelectCount(apiName)).isZero();
            assertThat(processes.claimSelectCount(workerName)).isPositive();
            assertThat(processes.outboxClaimCount(apiName)).isZero();
            assertThat(worker.markers("JOB_STARTED|" + failingReceipt + "|")).hasSize(2);
        }
    }

    @Test
    @DisplayName("relay retries observe the capped due time, exhaust, and publish later work")
    void keepsRelayRetriesOnWorker() throws Exception {
        String apiName = "durable-retry-relay-api";
        String workerName = "durable-retry-relay-worker";
        String failingAggregate = "relay-fail-" + UUID.randomUUID();
        String controlAggregate = "relay-control-" + UUID.randomUUID();

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given B writes without a relay and W fails the local service delivery
            DurableProcesses.Child api =
                    processes.startRelay("api", apiName, workerConfig(false, false), "red", false, null);
            DurableProcesses.Child worker = processes.startRelay(
                    "worker",
                    workerName,
                    billingMode(workerConfig(false, true), failingAggregate, "fail-first-hold-second"),
                    "red",
                    false,
                    null);
            api.publish(failingAggregate, "red", "scope-retry", 2);

            // When the first claim is held long enough to capture its relay owner, then fails
            worker.awaitMarker("BILLING_FAIL_READY|" + failingAggregate + "|1|", STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot firstClaim;
            try {
                firstClaim = processes.awaitOutboxState(failingAggregate, "PROCESSING", 0, STATE_TIMEOUT);
                assertThat(firstClaim.claimedBy()).isNotBlank();
            } finally {
                worker.releaseBilling(failingAggregate);
            }

            // Then the first delivery failure schedules the capped retry
            String failedFirst = worker.awaitMarker("BILLING_FAILED|" + failingAggregate + "|1|", STATE_TIMEOUT);
            String retryWrite = worker.awaitMarker("OUTBOX_RETRY_WRITE_SUBMITTED|", STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot retry =
                    processes.awaitOutboxState(failingAggregate, "PENDING", 1, STATE_TIMEOUT);
            Instant failedAt = timestamp(failedFirst, 3);
            Instant retrySubmittedAt = timestamp(retryWrite, 1);
            assertThat(retry.availableAt()).isNotNull();
            assertThat(retry.availableAt()).isAfterOrEqualTo(failedAt.plusMillis(RELAY_RETRY_MS));
            assertThat(retry.availableAt()).isBeforeOrEqualTo(retrySubmittedAt.plusMillis(RELAY_RETRY_MS));
            assertThat(retry.databaseNow()).isBefore(retry.availableAt());
            assertThat(worker.markers("BILLING_STARTED|" + failingAggregate + "|"))
                    .hasSize(1);
            assertThat(retry.attempt()).isEqualTo(1);

            // Then PostgreSQL claims the retry only after its capped due time and holds it in the same relay
            worker.awaitMarker("BILLING_HELD_READY|" + failingAggregate + "|2|", STATE_TIMEOUT);
            try {
                DurableProcesses.OutboxSnapshot processing =
                        processes.awaitOutboxState(failingAggregate, "PROCESSING", 1, STATE_TIMEOUT);
                assertThat(processing.claimedAt()).isNotNull().isAfterOrEqualTo(retry.availableAt());
                assertThat(processing.claimedAt()).isBeforeOrEqualTo(processing.databaseNow());
                assertThat(processing.claimedBy()).isEqualTo(firstClaim.claimedBy());
                assertThat(worker.markers("BILLING_STARTED|" + failingAggregate + "|"))
                        .hasSize(2);
            } finally {
                worker.releaseBilling(failingAggregate);
            }
            worker.awaitMarker("BILLING_FAILED|" + failingAggregate + "|2|", STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot deadLetter =
                    processes.awaitOutboxState(failingAggregate, "DEAD_LETTER", 1, STATE_TIMEOUT);
            assertThat(deadLetter.errorType()).isNotBlank();
            assertThat(deadLetter.lastError()).contains("durable relay delivery failure");

            api.publish(controlAggregate, "red", "scope-retry", 2);
            DurableProcesses.OutboxSnapshot published =
                    processes.awaitOutboxState(controlAggregate, "PUBLISHED", STATE_TIMEOUT);
            assertThat(published.attempt()).isZero();
            worker.assertReceipt(controlAggregate);
            assertThat(processes.outboxSnapshot(failingAggregate).state()).isEqualTo("DEAD_LETTER");

            api.close();
            worker.close();
            processes.awaitNoSessions(apiName, SHUTDOWN_TIMEOUT);
            processes.awaitNoSessions(workerName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.outboxClaimCount(apiName)).isZero();
            assertThat(processes.outboxClaimCount(workerName)).isPositive();
            assertThat(processes.outboxListenCount(apiName)).isZero();
            assertThat(worker.markers("BILLING_STARTED|" + failingAggregate + "|"))
                    .hasSize(2);
        }
    }

    private static long outboxId(String aggregateId) throws Exception {
        try (Connection connection =
                        DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
                var query = connection.prepareStatement("SELECT id FROM outbox WHERE aggregate_id = ?")) {
            query.setString(1, aggregateId);
            try (var result = query.executeQuery()) {
                if (!result.next()) {
                    throw new AssertionError("The committed outbox entry was not visible to the observer");
                }
                return result.getLong(1);
            }
        }
    }

    private static Instant timestamp(String marker, int field) {
        return Instant.parse(marker.split("\\|", -1)[field]);
    }

    private static JsonObject workerConfig(boolean pollerEnabled, boolean relayEnabled) {
        JsonObject redQueue = new JsonObject()
                .put("sleepDelayMs", 50)
                .put("instances", 1)
                .put("backoffStrategy", "FIXED")
                .put("backoffBaseDelayMs", DELAYED_RETRY_MS)
                .put("backoffMaxDelayMs", DELAYED_RETRY_MS);
        JsonObject relay = new JsonObject()
                .put("enabled", relayEnabled)
                .put("pollingIntervalMs", 100)
                .put("leaseTimeoutMs", RELAY_LEASE_TIMEOUT_MS)
                .put("backoffBaseDelayMs", 1_000)
                .put("backoffMaxDelayMs", RELAY_RETRY_MS);
        JsonObject coordinator = new JsonObject()
                .put("nodeHeartbeatIntervalMs", 200)
                .put("nodeHeartbeatTimeoutMs", 2_000)
                .put("scanIntervalMs", 250);
        return new JsonObject()
                .put(
                        "delayedJob",
                        new JsonObject()
                                .put("poller", new JsonObject().put("enabled", pollerEnabled))
                                .put("queues", new JsonObject().put("red", redQueue)))
                .put("inboxOutbox", new JsonObject().put("relay", relay))
                .put("job", new JsonObject().put("coordinator", coordinator))
                .put("cron", new JsonObject().put("clusterJobs", new JsonObject().put("enabled", false)));
    }

    private static JsonObject maintenanceConfig() {
        JsonObject config = workerConfig(false, false);
        config.put(
                "cron",
                new JsonObject()
                        .put("clusterJobs", new JsonObject().put("enabled", true))
                        .put(
                                "jobs",
                                new JsonObject().put(MAINTENANCE_JOB, new JsonObject().put("cron", "*/1 * * * * *"))));
        config.getJsonObject("inboxOutbox").getJsonObject("relay").put("leaseTimeoutMs", RELAY_LEASE_TIMEOUT_MS);
        return config;
    }

    private static JsonObject jobMode(JsonObject config, String id, String mode) {
        config.put("durableTest", new JsonObject().put("jobModes", new JsonObject().put(id, mode)));
        return config;
    }

    private static JsonObject billingMode(JsonObject config, String id, String mode) {
        config.put("durableTest", new JsonObject().put("billingModes", new JsonObject().put(id, mode)));
        return config;
    }
}
