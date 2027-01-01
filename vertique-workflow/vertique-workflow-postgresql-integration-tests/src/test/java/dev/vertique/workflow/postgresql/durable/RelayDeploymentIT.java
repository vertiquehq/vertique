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

/** Verifies that a disabled local outbox relay leaves publishing available to destination workers. */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 150, unit = TimeUnit.SECONDS)
@DisplayName("Transactional outbox relay deployment")
public class RelayDeploymentIT {

    private static final Duration STATE_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(8);
    private static final String INVALID_POLLER_VALUE_MARKER = "invalid-poller-config-marker-b812";
    private static final String INVALID_RELAY_VALUE_MARKER = "invalid-relay-config-marker-3d71";
    private static final String JOB_HISTORY = "flyway_durable_job_history";
    private static final String OUTBOX_HISTORY = "flyway_durable_outbox_history";

    static final PostgresContainer database = statementLoggingDatabase();

    private static PostgresContainer statementLoggingDatabase() {
        PostgresContainer postgres =
                new PostgresContainer("postgres:16-alpine").withDatabaseName("durable_relay_deployment_it");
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
    @DisplayName("APIs publish only to destination-capable workers under polling and LISTEN/NOTIFY")
    void publishesOnlyOnEligibleDestinations() throws Exception {
        // Given a disabled API pair and workers that support only their own stable service target
        for (String strategy : List.of("POLLING", "LISTEN_NOTIFY")) {
            assertDestinationIsolation(strategy);
        }
    }

    private static void assertDestinationIsolation(String strategy) throws Exception {
        String prefix = "durable-" + strategy.toLowerCase(Locale.ROOT);
        String redApiName = prefix + "-api-red";
        String blueApiName = prefix + "-api-blue";
        String redWorkerName = prefix + "-worker-red";
        String blueWorkerName = prefix + "-worker-blue";
        String redAggregate = "red-" + UUID.randomUUID();
        String blueAggregate = "blue-" + UUID.randomUUID();

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given API nodes with valid delayed-job and outbox settings but local relay execution disabled
            DurableProcesses.Child redApi =
                    processes.startRelay("api", redApiName, consumerConfig(false, strategy, null), "red", false, null);
            DurableProcesses.Child blueApi = processes.startRelay(
                    "api", blueApiName, consumerConfig(false, strategy, null), "blue", false, null);
            assertThat(redApi.statusLine()).startsWith("READY|api|");
            assertThat(blueApi.statusLine()).startsWith("READY|api|");
            assertThat(redApi.deployments()).noneMatch(descriptor -> descriptor.startsWith("outbox-relay:"));
            assertThat(blueApi.deployments()).noneMatch(descriptor -> descriptor.startsWith("outbox-relay:"));
            assertThat(redApi.nodeId()).isNotBlank().isNotEqualTo(blueApi.nodeId());
            assertThat(redApi.pid()).isNotEqualTo(blueApi.pid());

            // When each API stages its business write and outbox row in a held PostgreSQL transaction
            redApi.publishPending(redAggregate, "red", "alpha");
            blueApi.publishPending(blueAggregate, "blue", "beta");

            // Then the independent observer sees neither write before either transaction commits
            assertThat(processes.businessRowCount(redAggregate)).isZero();
            assertThat(processes.businessRowCount(blueAggregate)).isZero();
            assertThat(processes.outboxSnapshot(redAggregate)).isNull();
            assertThat(processes.outboxSnapshot(blueAggregate)).isNull();

            redApi.commitPublish(redAggregate);
            blueApi.commitPublish(blueAggregate);
            assertThat(processes.businessRowCount(redAggregate)).isEqualTo(1);
            assertThat(processes.businessRowCount(blueAggregate)).isEqualTo(1);
            assertThat(processes.outboxSnapshot(redAggregate).state()).isEqualTo("PENDING");
            assertThat(processes.outboxSnapshot(blueAggregate).state()).isEqualTo("PENDING");
            assertThat(processes.outboxSnapshot(redAggregate).destination()).isEqualTo("red.charge");
            assertThat(processes.outboxSnapshot(blueAggregate).destination()).isEqualTo("blue.charge");
            assertThat(processes.outboxSnapshot(redAggregate).scopeKey()).isEqualTo("alpha");
            assertThat(processes.outboxSnapshot(blueAggregate).scopeKey()).isEqualTo("beta");

            // W starts first and publishes red while blue remains pending for X
            DurableProcesses.Child redWorker = processes.startRelay(
                    "worker", redWorkerName, consumerConfig(true, strategy, null), "red", false, null);
            assertThat(redWorker.statusLine()).startsWith("READY|worker|");
            assertThat(redWorker.deployments()).contains("outbox-relay:SERVICES:1:100");
            processes.awaitOutboxState(redAggregate, "PUBLISHED", STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot blueBeforeX = processes.outboxSnapshot(blueAggregate);
            assertThat(blueBeforeX.state()).isEqualTo("PENDING");
            redWorker.assertReceipt(redAggregate);

            // X starts with only blue support and publishes that row, retaining both nodes' own effects
            DurableProcesses.Child blueWorker = processes.startRelay(
                    "worker", blueWorkerName, consumerConfig(true, strategy, null), "blue", false, null);
            assertThat(blueWorker.statusLine()).startsWith("READY|worker|");
            assertThat(blueWorker.deployments()).contains("outbox-relay:SERVICES:1:100");
            assertThat(List.of(redApi.pid(), blueApi.pid(), redWorker.pid(), blueWorker.pid()))
                    .doesNotHaveDuplicates();
            assertThat(List.of(redApi.nodeId(), blueApi.nodeId(), redWorker.nodeId(), blueWorker.nodeId()))
                    .doesNotHaveDuplicates();
            processes.awaitOutboxState(blueAggregate, "PUBLISHED", STATE_TIMEOUT);
            blueWorker.assertReceipt(blueAggregate);
            redWorker.assertNoReceipt(blueAggregate);
            blueWorker.assertNoReceipt(redAggregate);
            redApi.assertNoReceipt(redAggregate);
            blueApi.assertNoReceipt(blueAggregate);
            processes.awaitOutboxClaimCount(redWorkerName, 2, SHUTDOWN_TIMEOUT);
            processes.awaitOutboxClaimCount(blueWorkerName, 2, SHUTDOWN_TIMEOUT);
            if (strategy.equals("LISTEN_NOTIFY")) {
                processes.awaitOutboxListenCount(redWorkerName, 1, SHUTDOWN_TIMEOUT);
                processes.awaitOutboxListenCount(blueWorkerName, 1, SHUTDOWN_TIMEOUT);
            }

            redApi.close();
            blueApi.close();
            redWorker.close();
            blueWorker.close();
            for (String applicationName : List.of(redApiName, blueApiName, redWorkerName, blueWorkerName)) {
                processes.awaitNoSessions(applicationName, SHUTDOWN_TIMEOUT);
            }
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);

            // Neither API ever listens or claims. Both enabled workers provide positive SQL evidence.
            assertThat(processes.outboxClaimCount(redApiName)).isZero();
            assertThat(processes.outboxClaimCount(blueApiName)).isZero();
            assertThat(processes.outboxListenCount(redApiName)).isZero();
            assertThat(processes.outboxListenCount(blueApiName)).isZero();
            assertThat(processes.outboxClaimCount(redWorkerName)).isPositive();
            assertThat(processes.outboxClaimCount(blueWorkerName)).isPositive();
            long expectedListeners = strategy.equals("LISTEN_NOTIFY") ? 1 : 0;
            assertThat(processes.outboxListenCount(redWorkerName)).isEqualTo(expectedListeners);
            assertThat(processes.outboxListenCount(blueWorkerName)).isEqualTo(expectedListeners);
        }
    }

    @Test
    @DisplayName("a malformed relay enabled value fails provision without echoing the rejected value")
    void rejectsInvalidConsumerSettings() throws Exception {
        String pollerApplicationName = "durable-invalid-poller";
        String relayApplicationName = "durable-invalid-relay";
        JsonObject malformedPoller = new JsonObject()
                .put(
                        "delayedJob",
                        new JsonObject()
                                .put(
                                        "poller",
                                        new JsonObject()
                                                .put(
                                                        "enabled",
                                                        new JsonObject().put("marker", INVALID_POLLER_VALUE_MARKER))))
                .put("inboxOutbox", new JsonObject().put("relay", new JsonObject().put("enabled", false)));
        JsonObject malformedRelay = consumerConfig(false, null, null)
                .getJsonObject("inboxOutbox")
                .getJsonObject("relay")
                .put("enabled", new JsonObject().put("marker", INVALID_RELAY_VALUE_MARKER));
        JsonObject relayConfig =
                consumerConfig(false, null, null).put("inboxOutbox", new JsonObject().put("relay", malformedRelay));

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given a malformed delayed switch and an independently disabled relay
            DurableProcesses.Child pollerChild =
                    processes.startRelay("api", pollerApplicationName, malformedPoller, "red", false, null);
            assertThat(pollerChild.statusLine())
                    .contains("ConfigurationException")
                    .contains("delayedJob.poller")
                    .contains("VALUE_NOT_ECHOED");
            pollerChild.awaitExit(Duration.ofSeconds(5));
            assertThat(pollerChild.outputContains(INVALID_POLLER_VALUE_MARKER)).isFalse();
            processes.awaitNoSessions(pollerApplicationName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.claimSelectCount(pollerApplicationName)).isZero();
            assertThat(processes.outboxClaimCount(pollerApplicationName)).isZero();
            assertThat(processes.outboxListenCount(pollerApplicationName)).isZero();
            assertThat(processes.databaseLogsContain(INVALID_POLLER_VALUE_MARKER))
                    .isFalse();

            // When the relay switch is malformed in a separate run with polling independently disabled
            DurableProcesses.Child relayChild =
                    processes.startRelay("api", relayApplicationName, relayConfig, "red", false, null);

            // Then provision names the actual relay path and the rejected object never reaches output or SQL logs
            assertThat(relayChild.statusLine())
                    .contains("ConfigurationException")
                    .contains("inboxOutbox.relay.enabled")
                    .contains("VALUE_NOT_ECHOED");
            relayChild.awaitExit(Duration.ofSeconds(5));
            assertThat(relayChild.outputContains(INVALID_RELAY_VALUE_MARKER)).isFalse();
            processes.awaitNoSessions(relayApplicationName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.claimSelectCount(relayApplicationName)).isZero();
            assertThat(processes.outboxClaimCount(relayApplicationName)).isZero();
            assertThat(processes.outboxListenCount(relayApplicationName)).isZero();
            assertThat(processes.databaseLogsContain(INVALID_RELAY_VALUE_MARKER))
                    .isFalse();
        }
    }

    @Test
    @DisplayName("disabled relay configuration retains publisher defaults, explicit attempts, and validation")
    void keepsPublisherLimitsWhenRelayIsOff() throws Exception {
        String configuredApiName = "durable-limits-seven";
        String defaultApiName = "durable-limits-default";
        String invalidApiName = "durable-limits-invalid";
        String defaultAggregate = "default-" + UUID.randomUUID();
        String explicitAggregate = "explicit-" + UUID.randomUUID();
        String freshAggregate = "fresh-" + UUID.randomUUID();
        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given a writer with maxAttempts=7 and no other relay overrides
            DurableProcesses.Child configuredApi =
                    processes.startRelay("api", configuredApiName, consumerConfig(false, null, 7), "red", true, 7);
            assertThat(configuredApi.statusLine()).startsWith("READY|api|");
            assertThat(configuredApi.deployments()).noneMatch(descriptor -> descriptor.startsWith("outbox-relay:"));
            assertThat(configuredApi.hasRelayDefaultsEvidence()).isTrue();

            // When it commits both business rows and outbox entries through one transaction
            configuredApi.publishPair(defaultAggregate, explicitAggregate, "red", "alpha", null, 3);

            // Then the publisher stores its configured default and each row's explicit value atomically
            assertThat(processes.businessRowCount(defaultAggregate)).isEqualTo(1);
            assertThat(processes.businessRowCount(explicitAggregate)).isEqualTo(1);
            assertThat(processes.outboxSnapshot(defaultAggregate).maxAttempts()).isEqualTo(7);
            assertThat(processes.outboxSnapshot(explicitAggregate).maxAttempts())
                    .isEqualTo(3);
            assertThat(processes.outboxSnapshot(defaultAggregate).state()).isEqualTo("PENDING");
            assertThat(processes.outboxSnapshot(explicitAggregate).state()).isEqualTo("PENDING");

            // And a fresh disabled writer with no maxAttempts override retains the literal FR-010 defaults
            DurableProcesses.Child defaultApi =
                    processes.startRelay("api", defaultApiName, consumerConfig(false, null, null), "red", true, 20);
            assertThat(defaultApi.statusLine()).startsWith("READY|api|");
            assertThat(defaultApi.hasRelayDefaultsEvidence()).isTrue();
            defaultApi.publish(freshAggregate, "red", "alpha", null);
            assertThat(processes.outboxSnapshot(freshAggregate).maxAttempts()).isEqualTo(20);

            // And maxAttempts=0 still fails through the existing inbox/outbox validation path
            JsonObject invalidConfig = consumerConfig(false, null, 0);
            DurableProcesses.Child invalid =
                    processes.startRelay("api", invalidApiName, invalidConfig, "red", false, null);
            assertThat(invalid.statusLine())
                    .contains("InboxOutboxConfigurationException")
                    .contains("inboxOutbox.relay.maxAttempts");
            invalid.awaitExit(Duration.ofSeconds(5));

            configuredApi.close();
            defaultApi.close();
            processes.awaitNoSessions(configuredApiName, SHUTDOWN_TIMEOUT);
            processes.awaitNoSessions(defaultApiName, SHUTDOWN_TIMEOUT);
            processes.awaitNoSessions(invalidApiName, SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            for (String applicationName : List.of(configuredApiName, defaultApiName, invalidApiName)) {
                assertThat(processes.outboxClaimCount(applicationName)).isZero();
                assertThat(processes.outboxListenCount(applicationName)).isZero();
            }
        }
    }

    private static JsonObject consumerConfig(Boolean relayEnabled, String strategy, Integer maxAttempts) {
        JsonObject relay = new JsonObject();
        if (relayEnabled != null) {
            relay.put("enabled", relayEnabled);
        }
        if (strategy != null) {
            relay.put("strategy", strategy).put("pollingIntervalMs", 100);
        }
        if (maxAttempts != null) {
            relay.put("maxAttempts", maxAttempts);
        }
        return new JsonObject()
                .put("delayedJob", new JsonObject().put("poller", new JsonObject().put("enabled", false)))
                .put("inboxOutbox", new JsonObject().put("relay", relay));
    }
}
