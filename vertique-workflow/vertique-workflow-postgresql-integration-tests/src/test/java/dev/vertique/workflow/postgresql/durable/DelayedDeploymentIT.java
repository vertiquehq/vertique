// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Verifies delayed-job deployment selection and transactional handoff across real child JVMs. */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
@DisplayName("Delayed job poller deployment")
public class DelayedDeploymentIT {

    private static final Duration STATE_TIMEOUT = Duration.ofSeconds(12);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);
    private static final String INVALID_VALUE_MARKER = "invalid-poller-config-marker-5e8a";

    static final PostgresContainer database = statementLoggingDatabase();

    private static PostgresContainer statementLoggingDatabase() {
        PostgresContainer postgres = new PostgresContainer("postgres:16-alpine")
                .withDatabaseName("durable_delayed_deployment_it")
                .withMigration("classpath:db/migration/job");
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

    // Two bounded child-process lifecycles plus the five-second default poll need an aggregate CI deadline.
    @Test
    @Timeout(value = 150, unit = TimeUnit.SECONDS)
    @DisplayName("an API without configured queues writes while the enabled default worker completes the job")
    void defaultQueueHandsOff() throws Exception {
        String apiName = "durable-default-api";
        String workerName = "durable-default-worker";
        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given an API whose empty queue configuration explicitly disables local polling
            DurableProcesses.Child api = processes.start("api", apiName, disabledPollerConfig(), false);
            assertThat(api.statusLine()).startsWith("READY|api|");
            assertThat(api.deployments()).noneMatch(descriptor -> descriptor.startsWith("delayed-job-poller-"));
            assertThat(api.deployments()).anyMatch(descriptor -> descriptor.startsWith("job-coordinator:SERVICES:"));

            String receiptId = "receipt-default-" + UUID.randomUUID();
            // When the API commits one valid default-queue job and the same binary starts without an opt-out
            String executionId = api.enqueue(receiptId, "default");

            DurableProcesses.Child worker = processes.start("worker", workerName, new JsonObject(), true);
            assertThat(worker.statusLine()).startsWith("READY|worker|");
            assertThat(worker.deployments()).contains("delayed-job-poller-default:SERVICES:1:100");
            assertThat(worker.hasDefaultSupplierEvidence()).isTrue();
            assertThat(api.pid()).isNotEqualTo(worker.pid());
            assertThat(api.nodeId()).isNotBlank().isNotEqualTo(worker.nodeId());

            // Then the enabled worker delivers the receipt and a later empty claim is observed after completion
            worker.awaitReceipt(receiptId, STATE_TIMEOUT);
            processes.awaitJobSucceeded(executionId, STATE_TIMEOUT);
            processes.awaitClaimSelectCount(workerName, 2, Duration.ofSeconds(14));

            api.close();
            worker.close();
            processes.awaitNoSessions(apiName, SHUTDOWN_TIMEOUT);
            processes.awaitNoSessions(workerName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);

            assertThat(processes.claimSelectCount(apiName)).isZero();
            assertThat(processes.claimSelectCount(workerName)).isGreaterThanOrEqualTo(2);
        }
    }

    @Test
    @DisplayName("an API with red and blue queues contributes no pollers while its enabled worker serves both")
    void configuredQueuesCanBeExcluded() throws Exception {
        String apiName = "durable-configured-api";
        String workerName = "durable-configured-worker";
        JsonObject queues = configuredQueues();
        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given an API with valid red and blue queues and local polling disabled
            DurableProcesses.Child api = processes.start("api", apiName, disabledPollerConfig(queues), false);
            assertThat(api.statusLine()).startsWith("READY|api|");
            assertThat(api.deployments()).noneMatch(descriptor -> descriptor.startsWith("delayed-job-poller-"));
            assertThat(api.deployments()).anyMatch(descriptor -> descriptor.startsWith("job-coordinator:SERVICES:"));

            String redReceipt = "receipt-red-" + UUID.randomUUID();
            String blueReceipt = "receipt-blue-" + UUID.randomUUID();
            // When the API commits one job per queue and an enabled configured worker starts
            String redExecution = api.enqueue(redReceipt, "red");
            String blueExecution = api.enqueue(blueReceipt, "blue");

            DurableProcesses.Child worker =
                    processes.start("worker", workerName, configuredWorkerConfig(queues), false);
            assertThat(worker.statusLine()).startsWith("READY|worker|");
            assertThat(worker.deployments())
                    .contains("delayed-job-poller-red:SERVICES:2:100", "delayed-job-poller-blue:SERVICES:1:100");
            assertThat(api.pid()).isNotEqualTo(worker.pid());
            assertThat(api.nodeId()).isNotBlank().isNotEqualTo(worker.nodeId());

            // Then only the worker claims and completes both jobs
            worker.awaitReceipts(List.of(redReceipt, blueReceipt), STATE_TIMEOUT);
            processes.awaitJobSucceeded(redExecution, STATE_TIMEOUT);
            processes.awaitJobSucceeded(blueExecution, STATE_TIMEOUT);

            api.close();
            worker.close();
            processes.awaitNoSessions(apiName, SHUTDOWN_TIMEOUT);
            processes.awaitNoSessions(workerName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);

            assertThat(processes.claimSelectCount(apiName)).isZero();
            assertThat(processes.claimSelectCount(workerName)).isGreaterThan(0);
        }
    }

    @Test
    @DisplayName("a malformed poller enabled value fails startup without echoing the rejected value")
    void rejectsMalformedPollerSwitch() throws Exception {
        String applicationName = "durable-invalid-api";
        JsonObject malformed = new JsonObject()
                .put(
                        "delayedJob",
                        new JsonObject()
                                .put(
                                        "poller",
                                        new JsonObject()
                                                .put("enabled", new JsonObject().put("marker", INVALID_VALUE_MARKER))));
        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given an object where the poller-enabled boolean is required
            // When the application graph is collected
            DurableProcesses.Child child = processes.start("api", applicationName, malformed, false);
            // Then startup reports the fixed configuration path without the rejected marker
            assertThat(child.statusLine())
                    .contains("ConfigurationException")
                    .contains("delayedJob.poller")
                    .contains("VALUE_NOT_ECHOED");
            child.awaitExit(Duration.ofSeconds(5));
            assertThat(child.outputContains(INVALID_VALUE_MARKER)).isFalse();
            processes.awaitNoSessions(applicationName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);

            assertThat(processes.claimSelectCount(applicationName)).isZero();
            assertThat(processes.databaseLogsContain(INVALID_VALUE_MARKER)).isFalse();
        }
    }

    private static JsonObject disabledPollerConfig() {
        return disabledPollerConfig(null);
    }

    private static JsonObject disabledPollerConfig(JsonObject queues) {
        JsonObject delayedJob = new JsonObject().put("poller", new JsonObject().put("enabled", false));
        if (queues != null) {
            delayedJob.put("queues", queues.copy());
        }
        return new JsonObject().put("delayedJob", delayedJob);
    }

    private static JsonObject configuredWorkerConfig(JsonObject queues) {
        return new JsonObject().put("delayedJob", new JsonObject().put("queues", queues.copy()));
    }

    private static JsonObject configuredQueues() {
        return new JsonObject()
                .put("red", new JsonObject().put("sleepDelayMs", 100).put("instances", 2))
                .put("blue", new JsonObject().put("sleepDelayMs", 100).put("instances", 1));
    }
}
