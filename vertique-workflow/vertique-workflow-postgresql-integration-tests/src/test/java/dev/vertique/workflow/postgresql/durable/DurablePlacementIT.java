// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Verifies durable work placement across combined, split, and restarted application processes. */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 150, unit = TimeUnit.SECONDS)
@DisplayName("Durable work deployment matrix")
public class DurablePlacementIT {

    private static final Duration STATE_TIMEOUT = Duration.ofSeconds(18);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(8);
    private static final String JOB_HISTORY = "flyway_durable_placement_job_history";
    private static final String OUTBOX_HISTORY = "flyway_durable_placement_outbox_history";
    private static final String WORKFLOW_HISTORY = "flyway_durable_placement_workflow_history";

    static final PostgresContainer database = statementLoggingDatabase();

    private static PostgresContainer statementLoggingDatabase() {
        PostgresContainer postgres =
                new PostgresContainer("postgres:16-alpine").withDatabaseName("durable_placement_it");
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

    @BeforeAll
    static void migrate() throws Exception {
        migrate("classpath:db/migration/job", JOB_HISTORY);
        migrate("classpath:db/migration/inbox-outbox", OUTBOX_HISTORY);
        migrate("classpath:db/migration/workflow", WORKFLOW_HISTORY);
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
    @DisplayName("configured API queues stay idle until matching workers claim them")
    void specializesByQueue() throws Exception {
        String aName = appName("queue-a");
        String bName = appName("queue-b");
        String redWorkerName = appName("queue-red-worker");
        String blueWorkerName = appName("queue-blue-worker");
        String redA = id("red-a");
        String redB = id("red-b");
        String blueA = id("blue-a");
        String blueB = id("blue-b");
        JsonObject apiConfig = config(false, false, "POLLING", false, false)
                .put(
                        "delayedJob",
                        new JsonObject()
                                .put("poller", new JsonObject().put("enabled", false))
                                .put("queues", queues(2, 2)));

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given A and B have the same valid red and blue queues but no local consumers
            DurableProcesses.Child a = processes.startFull("api", aName, apiConfig, "red");
            DurableProcesses.Child b = processes.startB(bName, apiConfig, "red");
            assertReady(a, "api");
            assertReady(b, "api");
            assertThat(a.deployments()).noneMatch(DurablePlacementIT::consumerDeployment);
            assertThat(b.deployments()).noneMatch(DurablePlacementIT::consumerDeployment);
            assertDistinctChildren(a, b);

            // When both APIs commit one due job to each queue before either worker starts
            String redAId = a.enqueue(redA, "red", 1, "alpha");
            String blueAId = a.enqueue(blueA, "blue", 1, "alpha");
            String redBId = b.enqueue(redB, "red", 1, "beta");
            String blueBId = b.enqueue(blueB, "blue", 1, "beta");

            // Then all four independent rows remain enqueued at attempt zero with their original queue and scope
            assertJob(processes, redAId, "ENQUEUED", "red", "alpha", 0);
            assertJob(processes, redBId, "ENQUEUED", "red", "beta", 0);
            assertJob(processes, blueAId, "ENQUEUED", "blue", "alpha", 0);
            assertJob(processes, blueBId, "ENQUEUED", "blue", "beta", 0);

            DurableProcesses.Child redWorker = processes.startFull(
                    "worker",
                    redWorkerName,
                    config(null, false, "POLLING", false, false)
                            .put("delayedJob", new JsonObject().put("queues", queues(2, null))),
                    "red");
            assertReady(redWorker, "worker");
            assertThat(redWorker.deployments()).contains("delayed-job-poller-red:SERVICES:2:100");
            assertThat(redWorker.deployments()).noneMatch(value -> value.startsWith("delayed-job-poller-blue:"));
            redWorker.awaitReceipts(List.of(redA, redB), STATE_TIMEOUT);
            processes.awaitJobState(redAId, "SUCCEEDED", 0, STATE_TIMEOUT);
            processes.awaitJobState(redBId, "SUCCEEDED", 0, STATE_TIMEOUT);
            assertJob(processes, blueAId, "ENQUEUED", "blue", "alpha", 0);
            assertJob(processes, blueBId, "ENQUEUED", "blue", "beta", 0);

            DurableProcesses.Child blueWorker = processes.startFull(
                    "worker",
                    blueWorkerName,
                    config(null, false, "POLLING", false, false)
                            .put("delayedJob", new JsonObject().put("queues", queues(null, 2))),
                    "red");
            assertReady(blueWorker, "worker");
            assertThat(blueWorker.deployments()).contains("delayed-job-poller-blue:SERVICES:2:100");
            blueWorker.awaitReceipts(List.of(blueA, blueB), STATE_TIMEOUT);
            processes.awaitJobState(blueAId, "SUCCEEDED", 0, STATE_TIMEOUT);
            processes.awaitJobState(blueBId, "SUCCEEDED", 0, STATE_TIMEOUT);

            closeChildren(processes, List.of(a, b, redWorker, blueWorker));
            assertThat(processes.claimSelectCount(aName)).isZero();
            assertThat(processes.claimSelectCount(bName)).isZero();
            assertThat(processes.claimSelectCount(redWorkerName)).isPositive();
            assertThat(processes.claimSelectCount(blueWorkerName)).isPositive();
        }
    }

    @Test
    @DisplayName("delayed writes remain invisible with the caller transaction and roll back together")
    void joinsDelayedCallerTransaction() throws Exception {
        String definitionId = seedDocument("placement-delayed-write");
        String apiName = appName("transaction-api");
        String workerName = appName("transaction-worker");
        String committed = id("commit");
        String rolledBack = id("rollback");

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given a worker is ready before A opens a delayed write transaction
            DurableProcesses.Child worker =
                    processes.startFull("worker", workerName, config(null, false, "POLLING", true, false), "red");
            assertReady(worker, "worker");
            processes.awaitClaimSelectCount(workerName, 1, STATE_TIMEOUT);
            DurableProcesses.Child api =
                    processes.startFull("api", apiName, config(false, false, "POLLING", false, false), "red");
            assertReady(api, "api");

            // When A stages business, workflow, delayed-job, and outbox writes on one uncommitted connection
            String pending = api.recordPending(committed, "red", "alpha", definitionId);
            PendingIds ids = pendingIds(pending);

            // Then the independent observer sees none of those writes before commit
            assertThat(processes.businessRowCount(committed)).isZero();
            assertThat(processes.workflowInstanceSnapshot(ids.workflowId())).isNull();
            assertThat(processes.jobSnapshot(ids.jobId())).isNull();
            assertThat(processes.outboxSnapshot(committed)).isNull();

            api.commitRecord(committed);
            assertThat(processes.businessRowCount(committed)).isEqualTo(1);
            worker.awaitReceipt(committed + "-job", STATE_TIMEOUT);
            DurableProcesses.JobSnapshot completed =
                    processes.awaitJobState(ids.jobId(), "SUCCEEDED", 0, STATE_TIMEOUT);
            assertThat(completed.queue()).isEqualTo("default");
            assertThat(completed.scopeKey()).isEqualTo("alpha");
            assertThat(processes.outboxSnapshot(committed).state()).isEqualTo("PENDING");
            assertThat(processes.outboxSnapshot(committed).attempt()).isZero();
            processes.awaitWorkflowState(ids.workflowId(), "WAITING", STATE_TIMEOUT);

            String rollbackMarker = api.recordPending(rolledBack, "red", "alpha", definitionId);
            PendingIds rollbackIds = pendingIds(rollbackMarker);
            api.rollbackRecord(rolledBack);

            // And a fresh rollback removes all transaction-owned rows and emits no delayed handler effect
            assertThat(processes.businessRowCount(rolledBack)).isZero();
            assertThat(processes.workflowInstanceSnapshot(rollbackIds.workflowId()))
                    .isNull();
            assertThat(processes.jobSnapshot(rollbackIds.jobId())).isNull();
            assertThat(processes.outboxSnapshot(rolledBack)).isNull();
            assertThat(worker.markers("RECEIVED|" + rolledBack + "-job")).isEmpty();

            closeChildren(processes, List.of(api, worker));
            assertThat(processes.claimSelectCount(apiName)).isZero();
            assertThat(processes.claimSelectCount(workerName)).isPositive();
        }
    }

    @Test
    @DisplayName("a combined node deploys configured pollers and dispatches each queue locally")
    void keepsCombinedQueueCounts() throws Exception {
        String nodeName = appName("combined-queues");
        String red = id("combined-red");
        String blue = id("combined-blue");
        JsonObject combined = config(null, null, "POLLING", false, false)
                .put("delayedJob", new JsonObject().put("queues", queues(2, 1)));

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given the same full application graph runs the configured workers and retains the coordinator
            DurableProcesses.Child node = processes.startFull("api", nodeName, combined, "red");
            assertReady(node, "api");
            assertThat(node.deployments())
                    .contains(
                            "delayed-job-poller-red:SERVICES:2:100",
                            "delayed-job-poller-blue:SERVICES:1:100",
                            "outbox-relay:SERVICES:1:100")
                    .anyMatch(value -> value.startsWith("job-coordinator:SERVICES:"));

            // When the combined node commits one job to each configured queue
            String redId = node.enqueue(red, "red", 1, "alpha");
            String blueId = node.enqueue(blue, "blue", 1, "alpha");

            // Then its own workers deliver both and the observer records both terminal rows
            node.awaitReceipts(List.of(red, blue), STATE_TIMEOUT);
            processes.awaitJobState(redId, "SUCCEEDED", 0, STATE_TIMEOUT);
            processes.awaitJobState(blueId, "SUCCEEDED", 0, STATE_TIMEOUT);
            closeChildren(processes, List.of(node));
            assertThat(processes.claimSelectCount(nodeName)).isPositive();
        }
    }

    @Test
    @DisplayName("a caller rollback removes an outbox entry and a committed control is published by the worker")
    void rollsBackOutboxWithCaller() throws Exception {
        String apiName = appName("outbox-api");
        String workerName = appName("outbox-worker");
        String rolledBack = id("outbox-rollback");
        String control = id("outbox-control");

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given a polling relay worker is ready and A has no local relay
            DurableProcesses.Child worker =
                    processes.startFull("worker", workerName, config(false, true, "POLLING", false, false), "red");
            assertReady(worker, "worker");
            assertThat(worker.deployments()).contains("outbox-relay:SERVICES:1:100");
            DurableProcesses.Child api =
                    processes.startFull("api", apiName, config(false, false, "POLLING", false, false), "red");
            assertReady(api, "api");
            assertThat(api.deployments()).noneMatch(value -> value.startsWith("outbox-relay:"));

            // When A inserts a business row and publishes on a held connection, then explicitly rolls back
            api.publishPending(rolledBack, "red", "alpha");
            assertThat(processes.businessRowCount(rolledBack)).isZero();
            assertThat(processes.outboxSnapshot(rolledBack)).isNull();
            api.rollbackPublish(rolledBack);

            // Then the rollback leaves no row or worker attempt, while a later committed control is published
            assertThat(processes.businessRowCount(rolledBack)).isZero();
            assertThat(processes.outboxSnapshot(rolledBack)).isNull();
            api.publish(control, "red", "alpha", null);
            DurableProcesses.OutboxSnapshot published = processes.awaitOutboxState(control, "PUBLISHED", STATE_TIMEOUT);
            assertThat(published.attempt()).isZero();
            worker.assertReceipt(control);

            closeChildren(processes, List.of(api, worker));
            assertThat(processes.outboxClaimCount(apiName)).isZero();
            assertThat(processes.outboxClaimCount(workerName)).isPositive();
            assertThat(processes.outboxListenCount(workerName)).isZero();
        }
    }

    @Test
    @DisplayName("combined relay instances claim separately before settling their held effects")
    void keepsCombinedRelayIdentity() throws Exception {
        String singleName = appName("relay-single");
        String multiName = appName("relay-multi");
        String first = id("held-first");
        String second = id("held-second");
        JsonObject singleConfig = config(null, null, "LISTEN_NOTIFY", false, false);
        // Build the multi-instance configuration without mutating unrelated settings.
        JsonObject multiConfig = config(null, null, "LISTEN_NOTIFY", false, false);
        multiConfig
                .getJsonObject("inboxOutbox")
                .getJsonObject("relay")
                .put("instances", 2)
                .put("batchSize", 1);
        multiConfig.put(
                "durableTest",
                new JsonObject()
                        .put("billingModes", new JsonObject().put(first, "hold").put(second, "hold")));

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given one combined node has the default single relay deployment and publishes a control
            DurableProcesses.Child single = processes.startFull("api", singleName, singleConfig, "red");
            assertReady(single, "api");
            assertThat(single.deployments())
                    .contains("outbox-relay:SERVICES:1:100", "delayed-job-poller-default:SERVICES:1:100");
            String singleAggregate = id("single-relay");
            single.publish(singleAggregate, "red", "alpha", null);
            processes.awaitOutboxState(singleAggregate, "PUBLISHED", STATE_TIMEOUT);
            single.assertReceipt(singleAggregate);
            closeChildren(processes, List.of(single));
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.outboxListenCount(singleName)).isPositive();

            // When the same graph runs two relay instances and each handler effect is held before settlement
            DurableProcesses.Child multi = processes.startFull("api", multiName, multiConfig, "red");
            assertReady(multi, "api");
            assertThat(multi.deployments())
                    .contains("outbox-relay:SERVICES:2:100", "delayed-job-poller-default:SERVICES:1:100");
            String relayBase = multi.awaitMarker("RELAY_BASE|", STATE_TIMEOUT).substring("RELAY_BASE|".length());
            multi.publish(first, "red", "alpha", null);
            multi.awaitMarker("BILLING_HELD_READY|" + first + "|", STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot firstClaim = processes.outboxSnapshot(first);
            assertThat(firstClaim.state()).isEqualTo("PROCESSING");
            assertThat(firstClaim.claimedBy()).isIn(relayBase + "-0", relayBase + "-1");
            assertThat(firstClaim.attempt()).isZero();
            assertThat(firstClaim.claimToken()).isNotNull();

            // When the second effect is published after the first relay instance is held
            multi.publish(second, "red", "alpha", null);
            multi.awaitMarker("BILLING_HELD_READY|" + second + "|", STATE_TIMEOUT);

            // Then PostgreSQL exposes the second relay instance's distinct claim while both effects are held
            DurableProcesses.OutboxSnapshot secondClaim = processes.outboxSnapshot(second);
            assertThat(secondClaim.state()).isEqualTo("PROCESSING");
            assertThat(secondClaim.claimedBy()).isIn(relayBase + "-0", relayBase + "-1");
            assertThat(secondClaim.claimedBy()).isNotEqualTo(firstClaim.claimedBy());
            assertThat(List.of(firstClaim.claimedBy(), secondClaim.claimedBy()))
                    .containsExactlyInAnyOrder(relayBase + "-0", relayBase + "-1");
            assertThat(secondClaim.claimToken()).isNotNull().isNotEqualTo(firstClaim.claimToken());
            assertThat(secondClaim.attempt()).isZero();
            multi.releaseBilling(first);
            multi.releaseBilling(second);
            processes.awaitOutboxState(first, "PUBLISHED", 0, STATE_TIMEOUT);
            processes.awaitOutboxState(second, "PUBLISHED", 0, STATE_TIMEOUT);
            multi.assertReceipt(first);
            multi.assertReceipt(second);

            closeChildren(processes, List.of(multi));
            assertThat(processes.outboxClaimCount(multiName)).isPositive();
            assertThat(processes.outboxListenCount(multiName)).isPositive();
        }
    }

    @Test
    @DisplayName("recording, delayed enqueue, and outbox publication share one caller transaction")
    void recordsAndWritesAtomically() throws Exception {
        String definitionId = seedDocument("placement-recording");
        String apiName = appName("record-api");
        String workerName = appName("record-worker");
        String aggregate = id("record-commit");
        String rolledBack = id("record-rollback");

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given an active available document with no CODE definitions and a recording-only A
            assertThat(processes.activeWorkflowDocument(definitionId)).isTrue();
            assertThat(processes.workflowCodeDefinitionCount()).isZero();
            DurableProcesses.Child api =
                    processes.startFull("api", apiName, config(false, false, "POLLING", false, false), "red");
            assertReady(api, "api");
            assertThat(api.deployments()).noneMatch(value -> value.startsWith("workflow-executor:"));

            // When A stages all three writers on one connection and the observer checks before completion
            String pending = api.recordPending(aggregate, "red", "alpha", definitionId);
            PendingIds committedIds = pendingIds(pending);
            assertThat(processes.businessRowCount(aggregate)).isZero();
            assertThat(processes.workflowInstanceSnapshot(committedIds.workflowId()))
                    .isNull();
            assertThat(processes.jobSnapshot(committedIds.jobId())).isNull();
            assertThat(processes.outboxSnapshot(aggregate)).isNull();
            api.commitRecord(aggregate);

            // Then the observer sees a pending START, an ENQUEUED delayed job, and a PENDING outbox entry
            assertThat(processes.businessRowCount(aggregate)).isEqualTo(1);
            assertThat(processes
                            .workflowInstanceSnapshot(committedIds.workflowId())
                            .state())
                    .isEqualTo("PENDING");
            assertThat(processes.workflowStartCommand(committedIds.workflowId()).state())
                    .isEqualTo("PENDING");
            assertJob(processes, committedIds.jobId(), "ENQUEUED", "default", "alpha", 0);
            assertThat(processes.outboxSnapshot(aggregate).state()).isEqualTo("PENDING");

            String rollbackPending = api.recordPending(rolledBack, "red", "alpha", definitionId);
            PendingIds rollbackIds = pendingIds(rollbackPending);
            api.rollbackRecord(rolledBack);
            assertThat(processes.businessRowCount(rolledBack)).isZero();
            assertThat(processes.workflowInstanceSnapshot(rollbackIds.workflowId()))
                    .isNull();
            assertThat(processes.workflowStartCommand(rollbackIds.workflowId())).isNull();
            assertThat(processes.workflowCommandRowCount(rollbackIds.workflowId()))
                    .isZero();
            assertThat(processes.workflowCommandQueueRowCount(rollbackIds.workflowId()))
                    .isZero();
            assertThat(processes.workflowDedupRowCount(rollbackIds.workflowId()))
                    .isZero();
            assertThat(processes.jobSnapshot(rollbackIds.jobId())).isNull();
            assertThat(processes.outboxSnapshot(rolledBack)).isNull();

            JsonObject workerConfig = config(null, true, "POLLING", true, false)
                    .put("durableTest", new JsonObject().put("billingModes", new JsonObject().put(aggregate, "hold")));
            DurableProcesses.Child worker = processes.startFull("worker", workerName, workerConfig, "red");
            assertReady(worker, "worker");
            String relayBase = worker.awaitMarker("RELAY_BASE|", STATE_TIMEOUT).substring("RELAY_BASE|".length());
            processes.awaitWorkflowState(committedIds.workflowId(), "WAITING", STATE_TIMEOUT);
            worker.awaitMarker("BILLING_HELD_READY|" + aggregate + "|", STATE_TIMEOUT);
            worker.awaitReceipt(aggregate + "-job", STATE_TIMEOUT);
            processes.awaitJobState(committedIds.jobId(), "SUCCEEDED", 0, STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot heldOutbox =
                    processes.awaitOutboxState(aggregate, "PROCESSING", 0, STATE_TIMEOUT);
            assertThat(heldOutbox.claimedBy()).isEqualTo(relayBase + "-0");
            worker.releaseBilling(aggregate);
            assertThat(processes
                            .awaitOutboxState(aggregate, "PUBLISHED", 0, STATE_TIMEOUT)
                            .attempt())
                    .isZero();
            worker.assertReceipt(aggregate);

            // And a workflow signal applied by W completes the document while A remains claim-free
            api.signalWorkflow(committedIds.workflowId(), id("reservation"));
            processes.awaitWorkflowState(committedIds.workflowId(), "COMPLETED", STATE_TIMEOUT);
            DurableProcesses.WorkflowCommandSnapshot started =
                    processes.workflowStartCommand(committedIds.workflowId());
            assertThat(started.state()).isEqualTo("COMPLETE");
            assertThat(started.claimedBy()).isNotBlank();

            closeChildren(processes, List.of(api, worker));
            assertThat(processes.claimSelectCount(apiName)).isZero();
            assertThat(processes.outboxClaimCount(apiName)).isZero();
            assertThat(processes.outboxListenCount(apiName)).isZero();
            assertNoWorkflowCommandClaims(processes, apiName);
            assertThat(processes.workflowHeadReadCount(workerName)).isPositive();
            assertThat(processes.workflowClaimLookupCount(workerName)).isPositive();
            assertThat(processes.workflowClaimUpdateCount(workerName)).isPositive();
            assertThat(processes.workflowIntakeSampleCount(workerName)).isPositive();
        }
    }

    @Test
    @DisplayName("one full artifact changes consumer roles on restart while workflow and pulse stay active")
    void changesRolesOnRestart() throws Exception {
        String definitionId = seedDocument("placement-restart");
        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given the same process artifact first starts with both omitted consumer switches
            assertThat(assertRestartRole(processes, "omitted-first", null, null, definitionId, true, null))
                    .isNull();

            // When both consumer switches are set false, the workflow executor and local pulse stay enabled
            RestartBacklog backlog = assertRestartRole(processes, "disabled", false, false, definitionId, false, null);
            assertThat(backlog).isNotNull();

            // And restarting with both settings omitted drains those exact persisted IDs
            assertThat(assertRestartRole(processes, "omitted-again", null, null, definitionId, true, backlog))
                    .isNull();

            // Then explicit true selects the same consumers and drains fresh control work
            assertThat(assertRestartRole(processes, "enabled", true, true, definitionId, true, null))
                    .isNull();
        }
    }

    @Test
    @DisplayName("one worker serves two applications through compatible contracts and original scopes")
    void servesTwoApplications() throws Exception {
        String aName = appName("two-app-a");
        String bName = appName("two-app-b");
        String workerName = appName("two-app-worker");
        String aAggregate = id("aggregate-alpha");
        String bAggregate = id("aggregate-beta");
        String aReceipt = id("job-alpha");
        String bReceipt = id("job-beta");

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given A and the compatible B application run without consumers in different scopes
            DurableProcesses.Child a =
                    processes.startFull("api", aName, config(false, false, "POLLING", false, false), "red");
            DurableProcesses.Child b = processes.startB(bName, config(false, false, "POLLING", false, false), "red");
            assertReady(a, "api");
            assertReady(b, "api");
            assertDistinctChildren(a, b);

            // When each application commits one due job and one immediately available outbox entry
            String aJob = a.enqueue(aReceipt, "red", 1, "alpha");
            String bJob = b.enqueue(bReceipt, "red", 1, "beta");
            a.publish(aAggregate, "red", "alpha", null);
            b.publish(bAggregate, "red", "beta", null);

            // Then all work is independently visible before W starts and retains its application scope
            assertJob(processes, aJob, "ENQUEUED", "red", "alpha", 0);
            assertJob(processes, bJob, "ENQUEUED", "red", "beta", 0);
            assertThat(processes.outboxSnapshot(aAggregate).state()).isEqualTo("PENDING");
            assertThat(processes.outboxSnapshot(aAggregate).scopeKey()).isEqualTo("alpha");
            assertThat(processes.outboxSnapshot(bAggregate).state()).isEqualTo("PENDING");
            assertThat(processes.outboxSnapshot(bAggregate).scopeKey()).isEqualTo("beta");

            JsonObject workerConfig = config(null, true, "POLLING", false, false)
                    .put("delayedJob", new JsonObject().put("queues", queues(1, null)))
                    .put(
                            "durableTest",
                            new JsonObject()
                                    .put(
                                            "jobModes",
                                            new JsonObject()
                                                    .put(aReceipt, "hold")
                                                    .put(bReceipt, "hold"))
                                    .put(
                                            "billingModes",
                                            new JsonObject()
                                                    .put(aAggregate, "hold")
                                                    .put(bAggregate, "hold")));
            DurableProcesses.Child worker = processes.startFull("worker", workerName, workerConfig, "red");
            assertReady(worker, "worker");
            worker.awaitMarker("JOB_HELD_READY|" + aReceipt + "|", STATE_TIMEOUT);
            worker.awaitMarker("JOB_HELD_READY|" + bReceipt + "|", STATE_TIMEOUT);
            worker.awaitMarker("BILLING_HELD_READY|" + aAggregate + "|", STATE_TIMEOUT);
            worker.awaitMarker("BILLING_HELD_READY|" + bAggregate + "|", STATE_TIMEOUT);

            DurableProcesses.JobSnapshot aClaim = processes.jobSnapshot(aJob);
            DurableProcesses.JobSnapshot bClaim = processes.jobSnapshot(bJob);
            assertThat(aClaim.state()).isEqualTo("PROCESSING");
            assertThat(bClaim.state()).isEqualTo("PROCESSING");
            assertThat(aClaim.lockedBy()).isEqualTo(worker.nodeId());
            assertThat(bClaim.lockedBy()).isEqualTo(worker.nodeId());
            assertThat(aClaim.attempt()).isZero();
            assertThat(bClaim.attempt()).isZero();

            DurableProcesses.OutboxSnapshot aClaimed = processes.outboxSnapshot(aAggregate);
            DurableProcesses.OutboxSnapshot bClaimed = processes.outboxSnapshot(bAggregate);
            String relayBase = worker.awaitMarker("RELAY_BASE|", STATE_TIMEOUT).substring("RELAY_BASE|".length());
            assertThat(aClaimed.state()).isEqualTo("PROCESSING");
            assertThat(bClaimed.state()).isEqualTo("PROCESSING");
            assertThat(aClaimed.claimedBy()).isEqualTo(relayBase + "-0");
            assertThat(bClaimed.claimedBy()).isEqualTo(relayBase + "-0");
            assertThat(aClaimed.attempt()).isZero();
            assertThat(bClaimed.attempt()).isZero();

            worker.releaseJob(aReceipt);
            worker.releaseJob(bReceipt);
            worker.releaseBilling(aAggregate);
            worker.releaseBilling(bAggregate);
            worker.awaitReceipts(List.of(aReceipt, bReceipt), STATE_TIMEOUT);
            DurableProcesses.JobSnapshot aSettled = processes.awaitJobState(aJob, "SUCCEEDED", 0, STATE_TIMEOUT);
            DurableProcesses.JobSnapshot bSettled = processes.awaitJobState(bJob, "SUCCEEDED", 0, STATE_TIMEOUT);
            assertThat(aSettled.queue()).isEqualTo("red");
            assertThat(bSettled.queue()).isEqualTo("red");
            assertThat(aSettled.scopeKey()).isEqualTo("alpha");
            assertThat(bSettled.scopeKey()).isEqualTo("beta");
            assertThat(processes
                            .awaitOutboxState(aAggregate, "PUBLISHED", 0, STATE_TIMEOUT)
                            .scopeKey())
                    .isEqualTo("alpha");
            assertThat(processes
                            .awaitOutboxState(bAggregate, "PUBLISHED", 0, STATE_TIMEOUT)
                            .scopeKey())
                    .isEqualTo("beta");
            worker.assertReceipt(aAggregate);
            worker.assertReceipt(bAggregate);
            assertThat(processes.businessRowCount(aAggregate)).isEqualTo(1);
            assertThat(processes.businessRowCount(bAggregate)).isEqualTo(1);
            assertThat(a.markers("RECEIVED|" + aReceipt)).isEmpty();
            assertThat(b.markers("RECEIVED|" + bReceipt)).isEmpty();
            assertThat(a.deployments()).noneMatch(DurablePlacementIT::consumerDeployment);
            assertThat(b.deployments()).noneMatch(DurablePlacementIT::consumerDeployment);

            closeChildren(processes, List.of(a, b, worker));
            assertThat(processes.claimSelectCount(aName)).isZero();
            assertThat(processes.claimSelectCount(bName)).isZero();
            assertThat(processes.outboxClaimCount(aName)).isZero();
            assertThat(processes.outboxClaimCount(bName)).isZero();
            assertThat(processes.claimSelectCount(workerName)).isPositive();
            assertThat(processes.outboxClaimCount(workerName)).isPositive();
        }
    }

    @Test
    @DisplayName("split workers independently poll and relay under both strategies and queue defaults")
    void splitsWorkersAcrossStrategies() throws Exception {
        // Given all four fresh combinations of relay strategy and delayed queue selection
        for (String strategy : List.of("POLLING", "LISTEN_NOTIFY")) {
            for (boolean configuredRed : List.of(false, true)) {
                assertSplitWorkerCombination(strategy, configuredRed);
            }
        }
    }

    private static void assertSplitWorkerCombination(String strategy, boolean configuredRed) throws Exception {
        String suffix = strategy.toLowerCase(Locale.ROOT) + (configuredRed ? "-red" : "-default");
        String apiName = appName("split-api-" + suffix);
        String pollerName = appName("split-poller-" + suffix);
        String relayName = appName("split-relay-" + suffix);
        String queue = configuredRed ? "red" : "default";
        String receipt = id("split-receipt");
        String aggregate = id("split-outbox");
        JsonObject writer = splitConfig(strategy, false, false, configuredRed);
        JsonObject pollerConfig = splitConfig(strategy, configuredRed ? null : true, false, configuredRed)
                .put("durableTest", new JsonObject().put("jobModes", new JsonObject().put(receipt, "hold")));
        JsonObject relayConfig = splitConfig(strategy, false, configuredRed ? null : true, configuredRed)
                .put("durableTest", new JsonObject().put("billingModes", new JsonObject().put(aggregate, "hold")));

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given A commits one job and one outbox entry before either split worker starts
            DurableProcesses.Child api = processes.startFull("api", apiName, writer, "red");
            assertReady(api, "api");
            assertThat(api.deployments()).noneMatch(DurablePlacementIT::consumerDeployment);
            String jobId = api.enqueue(receipt, queue, 1, "alpha");
            api.publish(aggregate, "red", "alpha", null);
            assertJob(processes, jobId, "ENQUEUED", queue, "alpha", 0);
            DurableProcesses.OutboxSnapshot pendingBeforeWorkers = processes.outboxSnapshot(aggregate);
            assertThat(pendingBeforeWorkers.state()).isEqualTo("PENDING");
            assertThat(pendingBeforeWorkers.attempt()).isZero();
            assertThat(pendingBeforeWorkers.claimedBy()).isNull();

            // When W starts only the queue poller and X starts only the relay concurrently
            DurableProcesses.Child poller = processes.startFull("worker", pollerName, pollerConfig, "red");
            DurableProcesses.Child relay = processes.startFull("worker", relayName, relayConfig, "red");
            poller.awaitMarker("JOB_HELD_READY|" + receipt + "|", STATE_TIMEOUT);
            relay.awaitMarker("BILLING_HELD_READY|" + aggregate + "|", STATE_TIMEOUT);
            assertReady(poller, "worker");
            assertReady(relay, "worker");
            String expectedQueueDeployment = "delayed-job-poller-" + queue + ":SERVICES:1:100";
            assertThat(poller.deployments())
                    .contains(expectedQueueDeployment)
                    .noneMatch(value -> value.startsWith("outbox-relay:"))
                    .anyMatch(value -> value.startsWith("job-coordinator:SERVICES:"));
            assertThat(relay.deployments())
                    .contains("outbox-relay:SERVICES:1:100")
                    .noneMatch(value -> value.startsWith("delayed-job-poller-"))
                    .anyMatch(value -> value.startsWith("job-coordinator:SERVICES:"));
            poller.awaitFreshHeartbeat(STATE_TIMEOUT);
            relay.awaitFreshHeartbeat(STATE_TIMEOUT);
            assertThat(processes.heartbeatPresent(poller.nodeId())).isTrue();
            assertThat(processes.heartbeatPresent(relay.nodeId())).isTrue();

            // Then both workers retain enabled cron definitions but arm no cron timer or workflow executor
            for (DurableProcesses.Child worker : List.of(poller, relay)) {
                DurableProcesses.CronStatus cron = worker.cronStatus();
                assertThat(cron.registeredDefinitions()).contains("pulse~", "sweep~");
                assertThat(cron.activeTimers()).isEmpty();
                assertThat(worker.markers("CRON_EFFECT|")).isEmpty();
                assertThat(worker.deployments()).noneMatch(value -> value.startsWith("workflow-executor:"));
                assertThat(processes.cronScheduleReadCount(worker.applicationName()))
                        .isZero();
                assertThat(processes.cronExecutionInsertCount(worker.applicationName()))
                        .isZero();
                assertThat(processes.cronOwnerReservationCount(worker.applicationName()))
                        .isZero();
                assertNoWorkflowCommandClaims(processes, worker.applicationName());
            }

            DurableProcesses.JobSnapshot claimedJob = processes.jobSnapshot(jobId);
            assertThat(claimedJob.state()).isEqualTo("PROCESSING");
            assertThat(claimedJob.queue()).isEqualTo(queue);
            assertThat(claimedJob.scopeKey()).isEqualTo("alpha");
            assertThat(claimedJob.lockedBy()).isEqualTo(poller.nodeId());
            assertThat(claimedJob.attempt()).isZero();
            DurableProcesses.OutboxSnapshot claimedOutbox = processes.outboxSnapshot(aggregate);
            String relayBase = relay.awaitMarker("RELAY_BASE|", STATE_TIMEOUT).substring("RELAY_BASE|".length());
            assertThat(claimedOutbox.state()).isEqualTo("PROCESSING");
            assertThat(claimedOutbox.scopeKey()).isEqualTo("alpha");
            assertThat(claimedOutbox.claimedBy()).isEqualTo(relayBase + "-0");
            assertThat(claimedOutbox.attempt()).isZero();

            poller.releaseJob(receipt);
            relay.releaseBilling(aggregate);
            poller.awaitReceipt(receipt, STATE_TIMEOUT);
            assertThat(processes
                            .awaitJobState(jobId, "SUCCEEDED", 0, STATE_TIMEOUT)
                            .scopeKey())
                    .isEqualTo("alpha");
            assertThat(processes
                            .awaitOutboxState(aggregate, "PUBLISHED", 0, STATE_TIMEOUT)
                            .scopeKey())
                    .isEqualTo("alpha");
            relay.assertReceipt(aggregate);

            closeChildren(processes, List.of(api, poller, relay));
            assertThat(processes.claimSelectCount(apiName)).isZero();
            assertThat(processes.outboxClaimCount(apiName)).isZero();
            assertThat(processes.outboxListenCount(apiName)).isZero();
            assertThat(processes.claimSelectCount(pollerName)).isPositive();
            assertThat(processes.outboxClaimCount(pollerName)).isZero();
            assertThat(processes.outboxListenCount(pollerName)).isZero();
            assertThat(processes.claimSelectCount(relayName)).isZero();
            assertThat(processes.outboxClaimCount(relayName)).isPositive();
            if (strategy.equals("LISTEN_NOTIFY")) {
                assertThat(processes.outboxListenCount(relayName)).isPositive();
            } else {
                assertThat(processes.outboxListenCount(relayName)).isZero();
            }
        }
    }

    private static RestartBacklog assertRestartRole(
            DurableProcesses processes,
            String label,
            Boolean poller,
            Boolean relay,
            String definitionId,
            boolean consumersEnabled,
            RestartBacklog backlogToDrain)
            throws Exception {
        String applicationName = appName("restart-" + label);
        String aggregate = id("restart-outbox");
        String receipt = id("restart-job");
        JsonObject config = cronPulseConfig(poller, relay);
        DurableProcesses.Child node = processes.startFull("api", applicationName, config, "red");
        assertReady(node, "api");
        assertThat(node.deployments()).anyMatch(value -> value.startsWith("job-coordinator:SERVICES:"));
        assertThat(node.deployments()).anyMatch(value -> value.startsWith("workflow-executor:"));
        assertThat(node.deployments().stream().anyMatch(value -> value.startsWith("delayed-job-poller-")))
                .isEqualTo(consumersEnabled);
        assertThat(node.deployments().stream().anyMatch(value -> value.startsWith("outbox-relay:")))
                .isEqualTo(consumersEnabled);
        node.awaitCronEffects("pulse", 1, STATE_TIMEOUT);

        // The workflow executor stays active across each role while the same active document remains resolvable.
        String workflowId = node.startWorkflow(definitionId, id("restart-start"), "alpha", id("restart-order"));
        processes.awaitWorkflowState(workflowId, "WAITING", STATE_TIMEOUT);
        node.signalWorkflow(workflowId, id("restart-reservation"));
        processes.awaitWorkflowState(workflowId, "COMPLETED", STATE_TIMEOUT);

        if (backlogToDrain != null) {
            node.awaitReceipt(backlogToDrain.receiptId(), STATE_TIMEOUT);
            DurableProcesses.JobSnapshot drainedJob =
                    processes.awaitJobState(backlogToDrain.jobId(), "SUCCEEDED", 0, STATE_TIMEOUT);
            assertThat(drainedJob.queue()).isEqualTo("default");
            assertThat(drainedJob.scopeKey()).isEqualTo("alpha");
            DurableProcesses.OutboxSnapshot drainedOutbox =
                    processes.awaitOutboxState(backlogToDrain.aggregateId(), "PUBLISHED", 0, STATE_TIMEOUT);
            assertThat(drainedOutbox.scopeKey()).isEqualTo("alpha");
            node.assertReceipt(backlogToDrain.aggregateId());
        }

        String jobId = node.enqueue(receipt, "default", 1, "alpha");
        node.publish(aggregate, "red", "alpha", null);
        if (consumersEnabled) {
            node.awaitReceipt(receipt, STATE_TIMEOUT);
            DurableProcesses.JobSnapshot completed = processes.awaitJobState(jobId, "SUCCEEDED", 0, STATE_TIMEOUT);
            assertThat(completed.queue()).isEqualTo("default");
            assertThat(completed.scopeKey()).isEqualTo("alpha");
            DurableProcesses.OutboxSnapshot published =
                    processes.awaitOutboxState(aggregate, "PUBLISHED", 0, STATE_TIMEOUT);
            assertThat(published.attempt()).isZero();
            assertThat(published.scopeKey()).isEqualTo("alpha");
            node.assertReceipt(aggregate);
        } else {
            assertJob(processes, jobId, "ENQUEUED", "default", "alpha", 0);
            assertThat(processes.outboxSnapshot(aggregate).state()).isEqualTo("PENDING");
            assertThat(processes.claimSelectCount(applicationName)).isZero();
            assertThat(processes.outboxClaimCount(applicationName)).isZero();
        }
        closeChildren(processes, List.of(node));
        processes.awaitNoSessions(applicationName, SHUTDOWN_TIMEOUT);
        processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
        return consumersEnabled ? null : new RestartBacklog(jobId, aggregate, receipt);
    }

    private record RestartBacklog(String jobId, String aggregateId, String receiptId) {}

    private static JsonObject splitConfig(
            String strategy, Boolean pollerEnabled, Boolean relayEnabled, boolean configuredRed) {
        JsonObject config = config(pollerEnabled, relayEnabled, strategy, false, false)
                .put(
                        "cron",
                        new JsonObject()
                                .put("perInstanceJobs", new JsonObject().put("enabled", false))
                                .put("clusterJobs", new JsonObject().put("enabled", false))
                                .put("jobs", splitCronJobs()))
                .put("durableCron", new JsonObject().put("enabled", true));
        if (configuredRed) {
            config.getJsonObject("delayedJob").put("queues", queues(1, null));
        }
        return config;
    }

    private static JsonObject splitCronJobs() {
        return new JsonObject()
                .put("pulse", new JsonObject().put("enabled", true))
                .put("sweep", new JsonObject().put("enabled", true))
                .put("configured", new JsonObject().put("enabled", false))
                .put("annotated-disabled", new JsonObject().put("enabled", false))
                .put("config-disabled", new JsonObject().put("enabled", false))
                .put("outbox-stale-lease-recovery", new JsonObject().put("enabled", false))
                .put("outbox-cleanup", new JsonObject().put("enabled", false));
    }

    private static JsonObject cronPulseConfig(Boolean poller, Boolean relay) {
        JsonObject config = config(poller, relay, "POLLING", true, true);
        config.put("durableCron", new JsonObject().put("enabled", true));
        config.put(
                "cron",
                new JsonObject()
                        .put(
                                "jobs",
                                new JsonObject()
                                        .put("pulse", new JsonObject().put("enabled", true))
                                        .put("sweep", new JsonObject().put("enabled", false))
                                        .put("configured", new JsonObject().put("enabled", false))
                                        .put("annotated-disabled", new JsonObject().put("enabled", false))
                                        .put("config-disabled", new JsonObject().put("enabled", false))
                                        .put("outbox-stale-lease-recovery", new JsonObject().put("enabled", false))
                                        .put("outbox-cleanup", new JsonObject().put("enabled", false))));
        return config;
    }

    private static JsonObject config(
            Boolean pollerEnabled,
            Boolean relayEnabled,
            String relayStrategy,
            boolean workflowExecutor,
            boolean workflowFastPoll) {
        JsonObject poller = new JsonObject();
        if (pollerEnabled != null) {
            poller.put("enabled", pollerEnabled);
        }
        JsonObject relay = new JsonObject();
        if (relayEnabled != null) {
            relay.put("enabled", relayEnabled);
        }
        if (relayStrategy != null) {
            relay.put("strategy", relayStrategy).put("pollingIntervalMs", 100);
        }
        JsonObject workflow = new JsonObject().put("executor", new JsonObject().put("enabled", workflowExecutor));
        if (workflowFastPoll) {
            workflow.getJsonObject("executor").put("pollIntervalMs", 100);
        }
        return new JsonObject()
                .put("delayedJob", new JsonObject().put("poller", poller))
                .put("inboxOutbox", new JsonObject().put("relay", relay))
                .put("workflow", workflow);
    }

    private static JsonObject queues(Integer redInstances, Integer blueInstances) {
        JsonObject queues = new JsonObject();
        if (redInstances != null) {
            queues.put("red", new JsonObject().put("sleepDelayMs", 100).put("instances", redInstances));
        }
        if (blueInstances != null) {
            queues.put("blue", new JsonObject().put("sleepDelayMs", 100).put("instances", blueInstances));
        }
        return queues;
    }

    private static String seedDocument(String prefix) throws Exception {
        String definitionId = id(prefix);
        Vertx vertx = Vertx.vertx();
        PgConnectOptions connectOptions = new PgConnectOptions()
                .setHost(database.toPoolConfig().host())
                .setPort(database.toPoolConfig().port())
                .setDatabase(database.toPoolConfig().database())
                .setUser(database.toPoolConfig().user())
                .setPassword(database.toPoolConfig().password());
        connectOptions.addProperty("application_name", appName("document-seeder"));
        Pool pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(2))
                .connectingTo(connectOptions)
                .using(vertx)
                .build();
        try {
            DurableNode.seedActiveDocument(vertx, pool, connectOptions, new JsonObject(), definitionId);
            return definitionId;
        } finally {
            pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static void assertNoWorkflowCommandClaims(DurableProcesses processes, String applicationName) {
        assertThat(processes.workflowHeadReadCount(applicationName)).isZero();
        assertThat(processes.workflowClaimLookupCount(applicationName)).isZero();
        assertThat(processes.workflowClaimUpdateCount(applicationName)).isZero();
    }

    private static void assertJob(
            DurableProcesses processes, String jobId, String state, String queue, String scope, int attempt)
            throws Exception {
        DurableProcesses.JobSnapshot snapshot = processes.jobSnapshot(jobId);
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.state()).isEqualTo(state);
        assertThat(snapshot.queue()).isEqualTo(queue);
        assertThat(snapshot.scopeKey()).isEqualTo(scope);
        assertThat(snapshot.attempt()).isEqualTo(attempt);
    }

    private static PendingIds pendingIds(String marker) {
        String[] fields = marker.split("\\|", -1);
        if (fields.length != 5 || !fields[0].equals("RECORD_PENDING")) {
            throw new AssertionError("The staged full write did not include all four generated row identities");
        }
        return new PendingIds(fields[2], fields[3], fields[4]);
    }

    private static void assertReady(DurableProcesses.Child child, String mode) {
        assertThat(child.statusLine()).startsWith("READY|" + mode + "|");
        assertThat(child.pid()).isPositive();
        assertThat(child.nodeId()).isNotBlank();
    }

    private static void assertDistinctChildren(DurableProcesses.Child first, DurableProcesses.Child second) {
        assertThat(first.pid()).isNotEqualTo(second.pid());
        assertThat(first.nodeId()).isNotEqualTo(second.nodeId());
    }

    private static boolean consumerDeployment(String descriptor) {
        return descriptor.startsWith("delayed-job-poller-") || descriptor.startsWith("outbox-relay:");
    }

    private static void closeChildren(DurableProcesses processes, List<DurableProcesses.Child> children)
            throws Exception {
        for (DurableProcesses.Child child : children) {
            child.close();
            processes.awaitNoSessions(child.applicationName(), SHUTDOWN_TIMEOUT);
        }
        processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
    }

    private static String appName(String purpose) {
        return "durable-placement-" + purpose + "-"
                + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String id(String purpose) {
        return purpose + "-" + UUID.randomUUID();
    }

    private record PendingIds(String workflowId, String jobId, String outboxId) {}
}
