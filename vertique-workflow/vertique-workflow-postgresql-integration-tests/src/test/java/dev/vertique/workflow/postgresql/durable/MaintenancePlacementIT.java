// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.core.util.UUIDV7;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.cron.CronExpression;
import io.vertx.core.json.JsonObject;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Verifies default maintenance schedules and their process-local cron eligibility against PostgreSQL. */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 150, unit = TimeUnit.SECONDS)
@DisplayName("Durable maintenance placement")
public class MaintenancePlacementIT {

    private static final Duration STATE_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(8);
    private static final String JOB_EXECUTIONS = "job_executions";
    private static final String JOB_SCHEDULES = "job_schedules";
    private static final String CRON_OWNERS = "job_cron_owners";
    private static final String JOB_HISTORY = "flyway_durable_maintenance_job_history";
    private static final String OUTBOX_HISTORY = "flyway_durable_maintenance_outbox_history";
    private static final String PULSE = "pulse";
    private static final String STALE_LEASE = "outbox-stale-lease-recovery";
    private static final String CLEANUP = "outbox-cleanup";
    private static final String STALE_CADENCE = "*/2 * * * * *";
    private static final String CLEANUP_CADENCE = "*/3 * * * * *";
    private static final ZoneId UTC = ZoneId.of("UTC");

    static final PostgresContainer database = statementLoggingDatabase();

    private static PostgresContainer statementLoggingDatabase() {
        PostgresContainer postgres =
                new PostgresContainer("postgres:16-alpine").withDatabaseName("durable_maintenance_placement_it");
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
    @DisplayName("per-instance pulse continues while eligible nodes elect one owner for each maintenance tick")
    void keepsEveryNodePulse() throws Exception {
        String suffix = suffix();
        try (DurableProcesses processes = new DurableProcesses(database)) {
            clearScenarioState();

            // Given A, B and W register the unchanged maintenance defaults with both cron modes enabled.
            DurableProcesses.Child defaultA = processes.startCron(
                    "api",
                    "maintenance-default-a-" + suffix,
                    config(null, null, false, true, null, null, null, null),
                    false);
            DurableProcesses.Child defaultB = processes.startCron(
                    "api",
                    "maintenance-default-b-" + suffix,
                    config(null, null, false, true, null, null, null, null),
                    false);
            DurableProcesses.Child defaultW = processes.startCron(
                    "worker",
                    "maintenance-default-w-" + suffix,
                    config(null, null, false, true, null, null, null, null),
                    false);
            List<DurableProcesses.Child> defaults = List.of(defaultA, defaultB, defaultW);
            awaitReady(defaults);
            for (DurableProcesses.Child child : defaults) {
                assertDefaultRegistrations(child.cronStatus());
                assertTimers(child.cronStatus(), true, true);
            }
            for (DurableProcesses.Child child : defaults) {
                child.awaitHeldCronTimer(STATE_TIMEOUT);
            }
            for (DurableProcesses.Child child : defaults) {
                child.releaseCronTimers();
            }
            closeAndAwait(processes, defaults);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            clearScenarioState();

            // When all three nodes use the same short maintenance cadences, their live timers advance together.
            DurableProcesses.Child a = processes.startCron(
                    "api",
                    "maintenance-live-a-" + suffix,
                    config(true, true, false, true, STALE_CADENCE, CLEANUP_CADENCE, null, null),
                    false);
            DurableProcesses.Child b = processes.startCron(
                    "api",
                    "maintenance-live-b-" + suffix,
                    config(true, true, false, true, STALE_CADENCE, CLEANUP_CADENCE, null, null),
                    false);
            DurableProcesses.Child w = processes.startCron(
                    "worker",
                    "maintenance-live-w-" + suffix,
                    config(true, true, false, true, STALE_CADENCE, CLEANUP_CADENCE, null, null),
                    false);
            List<DurableProcesses.Child> children = List.of(a, b, w);
            awaitReady(children);
            for (DurableProcesses.Child child : children) {
                assertShortRegistrations(child.cronStatus());
                assertTimers(child.cronStatus(), true, true);
                child.awaitHeldCronTimer(STATE_TIMEOUT);
            }
            for (DurableProcesses.Child child : children) {
                child.releaseCronTimers();
            }

            // Then every eligible node handles the same EVERY_INSTANCE pulse and one cron row records each singleton
            // tick.
            Instant pulseAt = awaitEffectFromEveryNode(children, PULSE, STATE_TIMEOUT);
            assertOneEffectAt(children, PULSE, pulseAt);
            DurableProcesses.CronExecutionSnapshot recovery =
                    awaitSuccessfulTick(processes, children, STALE_LEASE, STATE_TIMEOUT);
            DurableProcesses.CronExecutionSnapshot cleanup =
                    awaitSuccessfulTick(processes, children, CLEANUP, STATE_TIMEOUT);
            assertOnlyOneExecutionAt(processes, STALE_LEASE, recovery.scheduledAt());
            assertOnlyOneExecutionAt(processes, CLEANUP, cleanup.scheduledAt());
            assertThat(children.stream()
                            .mapToLong(child -> processes.cronOwnerReservationCount(child.applicationName()))
                            .sum())
                    .isPositive();

            closeAndAwait(processes, children);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            clearScenarioState();

            // And disabling pulse by ID on A leaves both maintenance timers eligible while B and W keep pulsing.
            JsonObject pulseDisabledConfig =
                    config(true, true, false, true, STALE_CADENCE, CLEANUP_CADENCE, null, null);
            pulseDisabledConfig
                    .getJsonObject("cron")
                    .getJsonObject("jobs")
                    .put(PULSE, new JsonObject().put("enabled", false));
            DurableProcesses.Child disabledA =
                    processes.startCron("api", "maintenance-pulse-disabled-a-" + suffix, pulseDisabledConfig, false);
            DurableProcesses.Child enabledB = processes.startCron(
                    "api",
                    "maintenance-pulse-disabled-b-" + suffix,
                    config(true, true, false, true, STALE_CADENCE, CLEANUP_CADENCE, null, null),
                    false);
            DurableProcesses.Child enabledW = processes.startCron(
                    "worker",
                    "maintenance-pulse-disabled-w-" + suffix,
                    config(true, true, false, true, STALE_CADENCE, CLEANUP_CADENCE, null, null),
                    false);
            List<DurableProcesses.Child> pulseDisabledNodes = List.of(disabledA, enabledB, enabledW);
            awaitReady(pulseDisabledNodes);
            assertShortRegistrations(disabledA.cronStatus(), false);
            assertTimers(disabledA.cronStatus(), false, true);
            assertShortRegistrations(enabledB.cronStatus());
            assertTimers(enabledB.cronStatus(), true, true);
            assertShortRegistrations(enabledW.cronStatus());
            assertTimers(enabledW.cronStatus(), true, true);
            for (DurableProcesses.Child child : pulseDisabledNodes) {
                child.awaitHeldCronTimer(STATE_TIMEOUT);
            }
            for (DurableProcesses.Child child : pulseDisabledNodes) {
                child.releaseCronTimers();
            }
            Instant enabledPulseAt = awaitEffectFromEveryNode(List.of(enabledB, enabledW), PULSE, STATE_TIMEOUT);
            assertOneEffectAt(List.of(enabledB, enabledW), PULSE, enabledPulseAt);
            assertThat(disabledA.cronEffects(PULSE)).isEmpty();
            DurableProcesses.CronExecutionSnapshot disabledPulseRecovery =
                    awaitSuccessfulTick(processes, pulseDisabledNodes, STALE_LEASE, STATE_TIMEOUT);
            DurableProcesses.CronExecutionSnapshot disabledPulseCleanup =
                    awaitSuccessfulTick(processes, pulseDisabledNodes, CLEANUP, STATE_TIMEOUT);
            assertOnlyOneExecutionAt(processes, STALE_LEASE, disabledPulseRecovery.scheduledAt());
            assertOnlyOneExecutionAt(processes, CLEANUP, disabledPulseCleanup.scheduledAt());
            closeAndAwait(processes, pulseDisabledNodes);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(disabledA.cronEffects(PULSE)).isEmpty();
            assertThat(processes.cronOwnerReservationCount(disabledA.applicationName()))
                    .isPositive();
        }
    }

    @Test
    @DisplayName("only cluster-eligible cron hosts reclaim stale leases and clean old published rows")
    void requiresAnEligibleMaintenanceHost() throws Exception {
        String suffix = suffix();
        try (DurableProcesses processes = new DurableProcesses(database)) {
            clearScenarioState();

            // Given A and W keep the real default registrations while both exclude cluster jobs.
            DurableProcesses.Child defaultA = processes.startCron(
                    "api",
                    "maintenance-default-api-" + suffix,
                    config(true, false, false, true, null, null, null, null),
                    false);
            DurableProcesses.Child defaultW = processes.startCron(
                    "worker",
                    "maintenance-default-worker-" + suffix,
                    config(true, false, true, true, null, null, 1, null),
                    false);
            List<DurableProcesses.Child> defaults = List.of(defaultA, defaultW);
            awaitReady(defaults);
            for (DurableProcesses.Child child : defaults) {
                assertDefaultRegistrations(child.cronStatus());
                assertTimers(child.cronStatus(), true, false);
                child.awaitHeldCronTimer(STATE_TIMEOUT);
            }
            for (DurableProcesses.Child child : defaults) {
                child.releaseCronTimers();
            }
            closeAndAwait(processes, defaults);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            clearScenarioState();
            String staleId = "maintenance-reclaim-" + suffix;
            String oldPublishedId = "maintenance-cleanup-" + suffix;
            seedStaleProcessing(staleId);
            seedOldPublished(oldPublishedId);
            DurableProcesses.OutboxSnapshot seededStale = processes.outboxSnapshot(staleId);
            DurableProcesses.OutboxSnapshot seededPublished = processes.outboxSnapshot(oldPublishedId);
            assertThat(seededStale.state()).isEqualTo("PROCESSING");
            assertThat(seededPublished.state()).isEqualTo("PUBLISHED");

            // When A and relay worker W see both shortened nominal times without cluster eligibility.
            String holdId = "maintenance-held-" + suffix;
            JsonObject holdMode = new JsonObject().put(holdId, "hold");
            DurableProcesses.Child a = processes.startCron(
                    "api",
                    "maintenance-excluded-api-" + suffix,
                    config(true, false, false, false, STALE_CADENCE, CLEANUP_CADENCE, null, null),
                    false);
            DurableProcesses.Child w = processes.startCron(
                    "worker",
                    "maintenance-excluded-worker-" + suffix,
                    config(true, false, true, false, STALE_CADENCE, CLEANUP_CADENCE, 1, holdMode),
                    false);
            List<DurableProcesses.Child> excluded = List.of(a, w);
            awaitReady(excluded);
            for (DurableProcesses.Child child : excluded) {
                assertShortRegistrations(child.cronStatus());
                assertTimers(child.cronStatus(), true, false);
            }
            Instant readyAt = Instant.now();
            Instant staleNominal = new CronExpression(STALE_CADENCE).computeNextFireTime(readyAt, UTC);
            Instant cleanupNominal = new CronExpression(CLEANUP_CADENCE).computeNextFireTime(readyAt, UTC);
            Instant latestNominal = staleNominal.isAfter(cleanupNominal) ? staleNominal : cleanupNominal;
            awaitNominalTime(latestNominal);
            Instant pulseAfterExcludedTicks = awaitEffectAfter(a, PULSE, latestNominal, STATE_TIMEOUT);
            assertThat(pulseAfterExcludedTicks).isAfter(latestNominal);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            DurableProcesses.OutboxSnapshot afterExcludedStale = processes.outboxSnapshot(staleId);
            DurableProcesses.OutboxSnapshot afterExcludedPublished = processes.outboxSnapshot(oldPublishedId);
            assertThat(afterExcludedStale.state()).isEqualTo("PROCESSING");
            assertThat(afterExcludedStale.attempt()).isEqualTo(seededStale.attempt());
            assertThat(afterExcludedStale.claimedAt()).isEqualTo(seededStale.claimedAt());
            assertThat(afterExcludedStale.claimedBy()).isEqualTo(seededStale.claimedBy());
            assertThat(afterExcludedStale.claimToken()).isEqualTo(seededStale.claimToken());
            assertThat(afterExcludedPublished.state()).isEqualTo("PUBLISHED");
            assertThat(afterExcludedPublished.publishedAt()).isEqualTo(seededPublished.publishedAt());
            assertThat(processes.cronExecutions(STALE_LEASE)).isEmpty();
            assertThat(processes.cronExecutions(CLEANUP)).isEmpty();
            for (DurableProcesses.Child child : excluded) {
                assertThat(processes.cronScheduleReadCount(child.applicationName()))
                        .isZero();
                assertThat(processes.cronOwnerReservationCount(child.applicationName()))
                        .isZero();
            }

            // And a real held billing delivery occupies W's only relay slot before X joins.
            a.publish(holdId, "red", "default", null);
            w.awaitMarker("BILLING_HELD_READY|" + holdId + "|", STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot heldDelivery = processes.outboxSnapshot(holdId);
            assertThat(heldDelivery).isNotNull();
            assertThat(heldDelivery.state()).isEqualTo("PROCESSING");

            assertThat(processes.outboxSnapshot(staleId).state()).isEqualTo("PROCESSING");
            assertThat(processes.outboxSnapshot(oldPublishedId).state()).isEqualTo("PUBLISHED");
            long heldWorkerClaims = processes.outboxClaimCount(w.applicationName());

            // X is the only cluster scheduler and has both consumer deployments excluded.
            DurableProcesses.Child x = processes.startCron(
                    "api",
                    "maintenance-elected-api-" + suffix,
                    config(false, true, false, false, STALE_CADENCE, CLEANUP_CADENCE, null, null),
                    false);
            x.awaitFreshHeartbeat(STATE_TIMEOUT);
            assertShortRegistrations(x.cronStatus());
            assertTimers(x.cronStatus(), false, true);

            // Then X alone runs both operations while W stays blocked on its unrelated delivery.
            DurableProcesses.CronExecutionSnapshot recovery =
                    awaitSuccessfulTick(processes, List.of(x), STALE_LEASE, STATE_TIMEOUT);
            DurableProcesses.CronExecutionSnapshot cleanup =
                    awaitSuccessfulTick(processes, List.of(x), CLEANUP, STATE_TIMEOUT);
            assertOnlyOneExecutionAt(processes, STALE_LEASE, recovery.scheduledAt());
            assertOnlyOneExecutionAt(processes, CLEANUP, cleanup.scheduledAt());
            awaitOutboxState(processes, staleId, "PENDING", STATE_TIMEOUT);
            awaitOutboxDeletion(processes, oldPublishedId, STATE_TIMEOUT);
            DurableProcesses.OutboxSnapshot pending = processes.outboxSnapshot(staleId);
            assertThat(pending.state()).isEqualTo("PENDING");
            assertThat(pending.attempt()).isZero();
            assertThat(pending.claimedAt()).isNull();
            assertThat(processes.outboxSnapshot(holdId).state()).isEqualTo("PROCESSING");
            assertThat(Duration.between(
                            heldDelivery.claimedAt(),
                            processes.outboxSnapshot(holdId).databaseNow()))
                    .isLessThan(Duration.ofSeconds(30));
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.outboxClaimCount(w.applicationName())).isEqualTo(heldWorkerClaims);
            assertThat(processes.outboxReclaimCount(x.applicationName())).isPositive();
            assertThat(processes.cronOwnerReservationCount(x.applicationName())).isPositive();
            assertThat(processes.outboxClaimCount(x.applicationName())).isZero();
            assertThat(processes.outboxListenCount(x.applicationName())).isZero();
            Instant latestXTick = recovery.scheduledAt().isAfter(cleanup.scheduledAt())
                    ? recovery.scheduledAt()
                    : cleanup.scheduledAt();
            assertThat(awaitEffectAfter(a, PULSE, latestXTick, STATE_TIMEOUT)).isAfter(latestXTick);

            // After the database state is observed, releasing W lets its actual relay claim and deliver the recovered
            // row.
            w.releaseBilling(holdId);
            w.awaitMarker("BILLING_SUCCEEDED|" + holdId + "|", STATE_TIMEOUT);
            w.awaitMarker("BILLING_SUCCEEDED|" + staleId + "|", STATE_TIMEOUT);
            awaitOutboxState(processes, staleId, "PUBLISHED", STATE_TIMEOUT);
            assertThat(processes.outboxSnapshot(staleId).state()).isEqualTo("PUBLISHED");

            closeAndAwait(processes, List.of(a, w, x));
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.cronOwnerReservationCount(a.applicationName())).isZero();
            assertThat(processes.cronOwnerReservationCount(w.applicationName())).isZero();
            assertThat(processes.cronOwnerReservationCount(x.applicationName())).isPositive();
            assertThat(processes.outboxClaimCount(w.applicationName())).isGreaterThan(heldWorkerClaims);
            assertThat(processes.outboxClaimCount(x.applicationName())).isZero();
            assertThat(processes.outboxListenCount(x.applicationName())).isZero();
            clearScenarioState();

            // And with fresh rows, W as the sole cluster participant performs both operations and delivers the
            // recovered row.
            String workerOnlyId = "maintenance-worker-reclaim-" + suffix;
            String workerCleanupId = "maintenance-worker-cleanup-" + suffix;
            seedStaleProcessing(workerOnlyId);
            seedOldPublished(workerCleanupId);
            DurableProcesses.Child perInstance = processes.startCron(
                    "api",
                    "maintenance-final-api-" + suffix,
                    config(true, false, false, false, STALE_CADENCE, CLEANUP_CADENCE, null, null),
                    false);
            perInstance.awaitFreshHeartbeat(STATE_TIMEOUT);
            DurableProcesses.Child clusterWorker = processes.startCron(
                    "worker",
                    "maintenance-final-worker-" + suffix,
                    config(false, true, true, false, STALE_CADENCE, CLEANUP_CADENCE, 1, null),
                    false);
            clusterWorker.awaitFreshHeartbeat(STATE_TIMEOUT);
            assertShortRegistrations(perInstance.cronStatus());
            assertTimers(perInstance.cronStatus(), true, false);
            assertShortRegistrations(clusterWorker.cronStatus());
            assertTimers(clusterWorker.cronStatus(), false, true);

            DurableProcesses.CronExecutionSnapshot workerRecovery =
                    awaitSuccessfulTick(processes, List.of(clusterWorker), STALE_LEASE, STATE_TIMEOUT);
            DurableProcesses.CronExecutionSnapshot workerCleanup =
                    awaitSuccessfulTick(processes, List.of(clusterWorker), CLEANUP, STATE_TIMEOUT);
            assertOnlyOneExecutionAt(processes, STALE_LEASE, workerRecovery.scheduledAt());
            assertOnlyOneExecutionAt(processes, CLEANUP, workerCleanup.scheduledAt());
            awaitOutboxState(processes, workerOnlyId, "PUBLISHED", STATE_TIMEOUT);
            awaitOutboxDeletion(processes, workerCleanupId, STATE_TIMEOUT);
            clusterWorker.awaitMarker("BILLING_SUCCEEDED|" + workerOnlyId + "|", STATE_TIMEOUT);
            assertThat(processes.outboxReclaimCount(clusterWorker.applicationName()))
                    .isPositive();
            assertThat(processes.cronOwnerReservationCount(clusterWorker.applicationName()))
                    .isPositive();
            assertThat(processes.cronOwnerReservationCount(perInstance.applicationName()))
                    .isZero();
            Instant latestWorkerTick = workerRecovery.scheduledAt().isAfter(workerCleanup.scheduledAt())
                    ? workerRecovery.scheduledAt()
                    : workerCleanup.scheduledAt();
            assertThat(awaitEffectAfter(perInstance, PULSE, latestWorkerTick, STATE_TIMEOUT))
                    .isAfter(latestWorkerTick);

            closeAndAwait(processes, List.of(perInstance, clusterWorker));
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.cronOwnerReservationCount(perInstance.applicationName()))
                    .isZero();
            assertThat(processes.cronOwnerReservationCount(clusterWorker.applicationName()))
                    .isPositive();
        }
    }

    private static JsonObject config(
            Boolean perInstance,
            Boolean cluster,
            boolean relay,
            boolean holdTimers,
            String staleCadence,
            String cleanupCadence,
            Integer batchSize,
            JsonObject billingModes) {
        JsonObject cron = new JsonObject().put("jobs", maintenanceJobs(staleCadence, cleanupCadence));
        if (perInstance != null) {
            cron.put("perInstanceJobs", new JsonObject().put("enabled", perInstance));
        }
        if (cluster != null) {
            cron.put("clusterJobs", new JsonObject().put("enabled", cluster));
        }
        JsonObject relayConfig = new JsonObject().put("enabled", relay);
        if (batchSize != null) {
            relayConfig.put("batchSize", batchSize);
        }
        JsonObject config = new JsonObject()
                .put("delayedJob", new JsonObject().put("poller", new JsonObject().put("enabled", false)))
                .put("inboxOutbox", new JsonObject().put("relay", relayConfig))
                .put("durableCronHoldTimers", holdTimers)
                .put("durableCron", new JsonObject().put("enabled", true))
                .put("cron", cron);
        if (billingModes != null) {
            config.put("durableTest", new JsonObject().put("billingModes", billingModes));
        }
        return config;
    }

    private static JsonObject maintenanceJobs(String staleCadence, String cleanupCadence) {
        JsonObject jobs = new JsonObject()
                .put("configured", new JsonObject().put("enabled", false))
                .put("annotated-disabled", new JsonObject().put("enabled", false))
                .put("config-disabled", new JsonObject().put("enabled", false))
                .put("sweep", new JsonObject().put("enabled", false));
        if (staleCadence != null) {
            jobs.put(STALE_LEASE, new JsonObject().put("cron", staleCadence));
        }
        if (cleanupCadence != null) {
            jobs.put(CLEANUP, new JsonObject().put("cron", cleanupCadence));
        }
        return jobs;
    }

    private static void assertDefaultRegistrations(DurableProcesses.CronStatus status) {
        assertThat(status.registeredJobs()).isEqualTo(3);
        assertRegistration(status, PULSE, "* * * * * *", "EVERY_INSTANCE", "SKIP");
        assertRegistration(status, STALE_LEASE, "*/30 * * * * *", "SINGLE_INSTANCE", "FIRE_NOW");
        assertRegistration(status, CLEANUP, "0 0 */6 * * *", "SINGLE_INSTANCE", "FIRE_NOW");
    }

    private static void assertShortRegistrations(DurableProcesses.CronStatus status) {
        assertShortRegistrations(status, true);
    }

    private static void assertShortRegistrations(DurableProcesses.CronStatus status, boolean pulseEnabled) {
        assertThat(status.registeredJobs()).isEqualTo(pulseEnabled ? 3 : 2);
        if (pulseEnabled) {
            assertRegistration(status, PULSE, "* * * * * *", "EVERY_INSTANCE", "SKIP");
        } else {
            assertThat(status.registeredDefinitions()).doesNotContain(PULSE + "~");
        }
        assertRegistration(status, STALE_LEASE, STALE_CADENCE, "SINGLE_INSTANCE", "FIRE_NOW");
        assertRegistration(status, CLEANUP, CLEANUP_CADENCE, "SINGLE_INSTANCE", "FIRE_NOW");
    }

    private static void assertRegistration(
            DurableProcesses.CronStatus status, String id, String expression, String mode, String misfirePolicy) {
        assertThat(status.registeredDefinitions())
                .contains(id + "~" + expression + "~" + mode + "~UTC~SKIP~" + misfirePolicy);
    }

    private static void assertTimers(DurableProcesses.CronStatus status, boolean pulse, boolean maintenance) {
        if (pulse) {
            assertThat(status.activeTimers()).contains(PULSE + "=");
        } else {
            assertThat(status.activeTimers()).doesNotContain(PULSE + "=");
        }
        if (maintenance) {
            assertThat(status.activeTimers()).contains(STALE_LEASE + "=", CLEANUP + "=");
        } else {
            assertThat(status.activeTimers()).doesNotContain(STALE_LEASE + "=", CLEANUP + "=");
        }
    }

    private static void awaitReady(List<DurableProcesses.Child> children) throws Exception {
        for (DurableProcesses.Child child : children) {
            assertThat(child.statusLine()).startsWith("READY|");
            child.awaitFreshHeartbeat(STATE_TIMEOUT);
        }
    }

    private static Instant awaitEffectFromEveryNode(
            List<DurableProcesses.Child> children, String jobId, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            List<Instant> candidates = children.getFirst().cronEffects(jobId).stream()
                    .map(Instant::parse)
                    .filter(scheduledAt -> children.getFirst().timerFiredAt(jobId, scheduledAt))
                    .sorted()
                    .toList();
            for (Instant scheduledAt : candidates) {
                boolean completedEverywhere = children.stream()
                        .allMatch(child -> child.timerFiredAt(jobId, scheduledAt)
                                && child.cronEffects(jobId).stream().anyMatch(scheduledAt.toString()::equals)
                                && child.cronCompletions(jobId).stream().anyMatch(scheduledAt.toString()::equals));
                if (completedEverywhere) {
                    return scheduledAt;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Every eligible node did not complete the same per-instance cron tick");
    }

    private static void assertOneEffectAt(List<DurableProcesses.Child> children, String jobId, Instant scheduledAt) {
        for (DurableProcesses.Child child : children) {
            assertThat(child.cronEffects(jobId).stream()
                            .filter(scheduledAt.toString()::equals)
                            .toList())
                    .hasSize(1);
            assertThat(child.cronCompletions(jobId).stream()
                            .filter(scheduledAt.toString()::equals)
                            .toList())
                    .hasSize(1);
        }
    }

    private static DurableProcesses.CronExecutionSnapshot awaitSuccessfulTick(
            DurableProcesses processes, List<DurableProcesses.Child> eligibleNodes, String jobId, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (DurableProcesses.CronExecutionSnapshot row : processes.cronExecutions(jobId)) {
                if (row.state().equals("SUCCEEDED")
                        && eligibleNodes.stream().allMatch(child -> child.timerFiredAt(jobId, row.scheduledAt()))) {
                    assertOwnerAmong(row, eligibleNodes);
                    return row;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("The eligible cron did not complete a live maintenance tick: " + jobId);
    }

    private static void assertOwnerAmong(
            DurableProcesses.CronExecutionSnapshot row, List<DurableProcesses.Child> eligibleNodes) {
        assertThat(eligibleNodes.stream().map(DurableProcesses.Child::nodeId).toList())
                .contains(row.lockedBy());
    }

    private static void assertOnlyOneExecutionAt(DurableProcesses processes, String jobId, Instant scheduledAt)
            throws Exception {
        List<DurableProcesses.CronExecutionSnapshot> rows = processes.cronExecutions(jobId).stream()
                .filter(row -> scheduledAt.equals(row.scheduledAt()))
                .toList();
        assertThat(rows).hasSize(1).allSatisfy(row -> assertThat(row.state()).isEqualTo("SUCCEEDED"));
    }

    private static Instant awaitEffectAfter(
            DurableProcesses.Child child, String jobId, Instant boundary, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (String value : child.cronEffects(jobId)) {
                Instant scheduledAt = Instant.parse(value);
                if (scheduledAt.isAfter(boundary) && child.timerFiredAt(jobId, scheduledAt)) {
                    return scheduledAt;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("The local pulse did not advance beyond the maintenance nominal time");
    }

    private static void awaitNominalTime(Instant scheduledAt) throws InterruptedException {
        long remainingMs =
                Duration.between(Instant.now(), scheduledAt.plusMillis(300)).toMillis();
        if (remainingMs > 0) {
            Thread.sleep(remainingMs);
        }
    }

    private static void seedStaleProcessing(String aggregateId) throws Exception {
        try (Connection connection =
                        DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO outbox (carrier_id, aggregate_type, aggregate_id, event_type, destination,"
                                + " destination_type, payload, expires_at, available_at, state, attempt, max_attempts,"
                                + " claimed_at, claimed_by, claim_token, scope_key, created_at, updated_at)"
                                + " VALUES (?, 'maintenance-proof', ?, 'maintenance.recovery', 'red.charge', 'SERVICE',"
                                + " ?::jsonb, now() + interval '1 hour', now() - interval '1 second', 'PROCESSING',"
                                + " 0, 20, now() - interval '31 seconds', 'stale-maintenance-proof', ?, 'default',"
                                + " now() - interval '1 minute', now() - interval '31 seconds')")) {
            insert.setObject(1, UUIDV7.randomUUID());
            insert.setString(2, aggregateId);
            insert.setString(3, "{\"ref\":\"" + aggregateId + "\"}");
            insert.setObject(4, UUID.randomUUID());
            insert.executeUpdate();
        }
    }

    private static void seedOldPublished(String aggregateId) throws Exception {
        try (Connection connection =
                        DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO outbox (carrier_id, aggregate_type, aggregate_id, event_type, destination,"
                                + " destination_type, payload, expires_at, available_at, state, attempt, max_attempts,"
                                + " published_at, scope_key, created_at, updated_at)"
                                + " VALUES (?, 'maintenance-proof', ?, 'maintenance.cleanup', 'red.charge', 'SERVICE',"
                                + " ?::jsonb, now() + interval '1 hour', now(), 'PUBLISHED', 0, 20,"
                                + " now() - interval '8 days', 'default', now() - interval '9 days',"
                                + " now() - interval '8 days')")) {
            insert.setObject(1, UUIDV7.randomUUID());
            insert.setString(2, aggregateId);
            insert.setString(3, "{\"ref\":\"" + aggregateId + "\"}");
            insert.executeUpdate();
        }
    }

    private static void awaitOutboxState(
            DurableProcesses processes, String aggregateId, String expectedState, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            DurableProcesses.OutboxSnapshot snapshot = processes.outboxSnapshot(aggregateId);
            if (snapshot != null && snapshot.state().equals(expectedState)) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("The outbox row did not reach its expected state: " + expectedState);
    }

    private static void awaitOutboxDeletion(DurableProcesses processes, String aggregateId, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (processes.outboxSnapshot(aggregateId) == null) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("The old published outbox row was not deleted");
    }

    private static void closeAndAwait(DurableProcesses processes, List<DurableProcesses.Child> children)
            throws Exception {
        for (DurableProcesses.Child child : children) {
            String stopping = child.cronStoppingSnapshot();
            child.close();
            assertCancelledSnapshot(child, stopping);
            processes.awaitNoSessions(child.applicationName(), SHUTDOWN_TIMEOUT);
        }
    }

    private static void assertCancelledSnapshot(DurableProcesses.Child child, String snapshot) {
        if (snapshot.isBlank()) {
            return;
        }
        List<String> transcript = child.transcript();
        for (String timer : snapshot.split(",")) {
            String[] parts = timer.split("=", 2);
            String jobId = parts[0];
            String timerId = parts[1];
            assertThat(timerCancelledOrRearmed(transcript, jobId, timerId, new HashSet<>()))
                    .as("the timer present at shutdown must be cancelled, including replacements rearmed in the gap")
                    .isTrue();
        }
    }

    private static boolean timerCancelledOrRearmed(
            List<String> transcript, String jobId, String timerId, Set<String> visited) {
        if (!visited.add(timerId)) {
            return false;
        }
        if (transcript.stream().anyMatch(line -> line.startsWith("CRON_TIMER_CANCELLED|" + timerId + "|true"))) {
            return true;
        }
        for (String line : transcript) {
            String[] fields = line.split("\\|", -1);
            if (fields.length < 4 || !fields[0].equals("CRON_TIMER_RETURNED") || !fields[1].equals(timerId)) {
                continue;
            }
            for (String activeTimer : fields[3].split(",")) {
                String[] replacement = activeTimer.split("=", 2);
                if (replacement.length == 2
                        && replacement[0].equals(jobId)
                        && timerCancelledOrRearmed(transcript, jobId, replacement[1], visited)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void clearScenarioState() throws Exception {
        try (Connection connection =
                        DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM outbox");
            statement.executeUpdate("DELETE FROM " + JOB_EXECUTIONS);
            statement.executeUpdate("DELETE FROM " + CRON_OWNERS);
            statement.executeUpdate("DELETE FROM " + JOB_SCHEDULES);
            statement.executeUpdate("DELETE FROM durable_business_rows");
        }
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
