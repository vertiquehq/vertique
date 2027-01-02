// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.json.JsonObject;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Verifies persistent cron eligibility with the actual child-process scheduler and PostgreSQL protocols. */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 150, unit = TimeUnit.SECONDS)
@DisplayName("Persistent cron placement")
public class CronPlacementIT {

    private static final Duration STATE_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(8);
    private static final String JOB_EXECUTIONS = "job_executions";
    private static final String JOB_SCHEDULES = "job_schedules";
    private static final String CRON_OWNERS = "job_cron_owners";
    private static final String JOB_HISTORY = "flyway_durable_cron_job_history";
    private static final String OUTBOX_HISTORY = "flyway_durable_cron_outbox_history";

    static final PostgresContainer database = statementLoggingDatabase();

    private static PostgresContainer statementLoggingDatabase() {
        PostgresContainer postgres =
                new PostgresContainer("postgres:16-alpine").withDatabaseName("durable_cron_placement_it");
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
    @DisplayName("only eligible nodes arm cron timers and the cluster election keeps one completed sweep")
    void selectsBothModesIndependently() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String aName = "cron-api-a-" + suffix;
        String wName = "cron-worker-w-" + suffix;
        String xName = "cron-scheduler-x-" + suffix;
        String bName = "cron-api-b-" + suffix;
        JsonObject apiConfig = persistentCronConfig(null, false, false, false, true, baseDisabledJobs());
        JsonObject neitherConfig = persistentCronConfig(false, false, true, true, true, baseDisabledJobs());
        JsonObject clusterConfig = persistentCronConfig(false, null, false, false, true, baseDisabledJobs());
        JsonObject combinedConfig = persistentCronConfig(null, null, false, false, true, baseDisabledJobs());

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given four nodes with the same persistent jobs and independent local cron settings
            DurableProcesses.Child a = processes.startCron("api", aName, apiConfig, false);
            DurableProcesses.Child w = processes.startCron("worker", wName, neitherConfig, false);
            DurableProcesses.Child x = processes.startCron("api", xName, clusterConfig, false);
            DurableProcesses.Child b = processes.startCron("api", bName, combinedConfig, false);
            for (DurableProcesses.Child child : List.of(a, w, x, b)) {
                assertThat(child.statusLine()).startsWith("READY|");
                assertThat(child.cronStatus().registeredJobs()).isEqualTo(2);
                child.awaitFreshHeartbeat(STATE_TIMEOUT);
            }

            assertThat(a.deployments()).noneMatch(item -> item.startsWith("delayed-job-poller-"));
            assertThat(a.deployments()).noneMatch(item -> item.startsWith("outbox-relay:"));
            assertThat(w.deployments()).anyMatch(item -> item.startsWith("delayed-job-poller-default:"));
            assertThat(w.deployments()).anyMatch(item -> item.startsWith("outbox-relay:"));
            assertThat(a.hasCronTimer("pulse")).isTrue();
            assertThat(a.hasCronTimer("sweep")).isFalse();
            assertThat(w.cronStatus().activeTimers()).isEmpty();
            assertThat(x.hasCronTimer("pulse")).isFalse();
            assertThat(x.hasCronTimer("sweep")).isTrue();
            assertThat(b.hasCronTimer("pulse")).isTrue();
            assertThat(b.hasCronTimer("sweep")).isTrue();

            // When A and B write delayed jobs and outbox entries, W alone performs consumer work
            String aReceipt = "cron-receipt-a-" + suffix;
            String bReceipt = "cron-receipt-b-" + suffix;
            a.enqueue(aReceipt, "default");
            b.enqueue(bReceipt, "default");
            w.awaitReceipts(List.of(aReceipt, bReceipt), STATE_TIMEOUT);
            String aAggregate = "cron-a-" + suffix;
            String bAggregate = "cron-b-" + suffix;
            a.publish(aAggregate, "red", "alpha", null);
            b.publish(bAggregate, "red", "beta", null);
            processes.awaitOutboxState(aAggregate, "PUBLISHED", STATE_TIMEOUT);
            processes.awaitOutboxState(bAggregate, "PUBLISHED", STATE_TIMEOUT);
            assertThat(processes.businessRowCount(aAggregate)).isPositive();
            assertThat(processes.businessRowCount(bAggregate)).isPositive();
            processes.awaitClaimSelectCount(wName, 1, STATE_TIMEOUT);

            // Then all four have confirmed membership before the held real timer callbacks are released
            a.awaitHeldCronTimer(STATE_TIMEOUT);
            x.awaitHeldCronTimer(STATE_TIMEOUT);
            b.awaitHeldCronTimer(STATE_TIMEOUT);
            long aPlainInsertBaseline = processes.plainExecutionInsertCount(aName);
            long bPlainInsertBaseline = processes.plainExecutionInsertCount(bName);
            a.releaseCronTimers();
            x.releaseCronTimers();
            b.releaseCronTimers();
            Instant pulseAt = awaitCommonEffect(a, b, "pulse", STATE_TIMEOUT);
            Instant sweepAt = awaitCommonSweepEffect(b, x, STATE_TIMEOUT);
            assertSingleEffectAt(a, "pulse", pulseAt);
            assertSingleEffectAt(b, "pulse", pulseAt);
            assertThat(x.cronEffects("pulse")).isEmpty();
            assertThat(w.cronEffects("pulse")).isEmpty();
            assertThat(w.cronEffects("sweep")).isEmpty();
            List<DurableProcesses.Child> sweepWinners = List.of(b, x).stream()
                    .filter(child -> child.cronEffects("sweep").contains(sweepAt.toString()))
                    .toList();
            assertThat(sweepWinners).hasSize(1);
            assertSingleEffectAt(sweepWinners.getFirst(), "sweep", sweepAt);
            assertTimerRearmedBeforeEffect(a, "pulse", pulseAt);
            assertTimerRearmedBeforeEffect(b, "pulse", pulseAt);
            assertTimerRearmedAt(b, "sweep", sweepAt);
            assertTimerRearmedAt(x, "sweep", sweepAt);

            processes.awaitCronExecutionsAt("pulse", List.of(pulseAt), STATE_TIMEOUT);
            processes.awaitCronExecutionsAt("sweep", List.of(sweepAt), STATE_TIMEOUT);
            List<DurableProcesses.CronExecutionSnapshot> pulseExecutions = processes.cronExecutions("pulse").stream()
                    .filter(row -> pulseAt.equals(row.scheduledAt()))
                    .toList();
            List<DurableProcesses.CronExecutionSnapshot> sweepExecutions = processes.cronExecutions("sweep").stream()
                    .filter(row -> sweepAt.equals(row.scheduledAt()))
                    .toList();
            processes.awaitPlainExecutionInsertAfter(aName, aPlainInsertBaseline, STATE_TIMEOUT);
            processes.awaitPlainExecutionInsertAfter(bName, bPlainInsertBaseline, STATE_TIMEOUT);
            assertThat(pulseExecutions).hasSize(1).singleElement().satisfies(row -> {
                assertThat(row.state()).isEqualTo("SUCCEEDED");
                assertThat(Set.of(a.nodeId(), b.nodeId())).contains(row.lockedBy());
            });
            assertThat(sweepExecutions).hasSize(1).singleElement().satisfies(row -> {
                assertThat(row.state()).isEqualTo("SUCCEEDED");
                assertThat(Set.of(b.nodeId(), x.nodeId())).contains(row.lockedBy());
            });

            // Shutdown cancels the replacement timer IDs captured after each eligible tick.
            for (DurableProcesses.Child child : List.of(a, w, x, b)) {
                String stopping = child.cronStoppingSnapshot();
                child.close();
                assertCancelledSnapshot(child, stopping);
                processes.awaitNoSessions(child.applicationName(), SHUTDOWN_TIMEOUT);
            }
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.cronScheduleReadCount(aName)).isZero();
            assertThat(processes.cronScheduleReadCount(wName)).isZero();
            assertThat(processes.cronExecutionInsertCount(wName)).isZero();
            assertThat(processes.cronOwnerReservationCount(aName)).isZero();
            assertThat(processes.cronOwnerReservationCount(wName)).isZero();
            assertThat(processes.cronExecutionInsertCount(aName)).isPositive();
            assertThat(processes.cronExecutionInsertCount(bName) + processes.cronExecutionInsertCount(xName))
                    .isPositive();
            assertThat(processes.cronOwnerReservationCount(bName) + processes.cronOwnerReservationCount(xName))
                    .isPositive();
            assertThat(processes.cronExecutions("sweep"))
                    .noneMatch(row ->
                            row.lockedBy().equals(a.nodeId()) || row.lockedBy().equals(w.nodeId()));
            assertThat(processes.outboxClaimCount(aName)).isZero();
            assertThat(processes.outboxClaimCount(bName)).isZero();
            assertThat(processes.outboxClaimCount(wName)).isPositive();
            assertThat(processes.claimSelectCount(aName)).isZero();
            assertThat(processes.claimSelectCount(bName)).isZero();
            assertThat(processes.claimSelectCount(wName)).isPositive();
        }
    }

    @Test
    @DisplayName(
            "mode overrides, configuration-only jobs, disabled IDs, and direct registration use one effective selection")
    void usesResolvedModesForEveryRegistration() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String perInstanceName = "cron-effective-per-" + suffix;
        String clusterName = "cron-effective-cluster-" + suffix;
        JsonObject jobs = new JsonObject()
                .put("pulse", new JsonObject().put("mode", "SINGLE_INSTANCE"))
                .put("sweep", new JsonObject().put("mode", "EVERY_INSTANCE"))
                .put(
                        "configured",
                        new JsonObject()
                                .put("target", "service:durable.cron-tick-service.configured")
                                .put("cron", "* * * * * *"))
                .put("annotated-disabled", new JsonObject().put("enabled", false))
                .put(
                        "config-disabled",
                        new JsonObject()
                                .put("target", "service:durable.cron-tick-service.configDisabled")
                                .put("cron", "* * * * * *")
                                .put("enabled", false));
        JsonObject perInstance = persistentCronConfig(null, false, false, false, true, withMaintenanceDisabled(jobs));
        JsonObject cluster = persistentCronConfig(false, null, false, false, true, withMaintenanceDisabled(jobs));

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given identical persistent definitions whose effective modes include annotation overrides and direct
            // registration
            DurableProcesses.Child a = processes.startCron("api", perInstanceName, perInstance, true);
            DurableProcesses.Child x = processes.startCron("api", clusterName, cluster, true);
            assertThat(a.statusLine()).startsWith("READY|");
            assertThat(x.statusLine()).startsWith("READY|");
            assertThat(a.cronStatus().registeredJobs()).isEqualTo(4);
            assertThat(x.cronStatus().registeredJobs()).isEqualTo(4);
            a.awaitFreshHeartbeat(STATE_TIMEOUT);
            x.awaitFreshHeartbeat(STATE_TIMEOUT);

            // When both heartbeat members release the real timers, first observe one live direct tick.
            String aTimers = a.cronStatus().activeTimers();
            String xTimers = x.cronStatus().activeTimers();
            a.awaitHeldCronTimer(STATE_TIMEOUT);
            x.awaitHeldCronTimer(STATE_TIMEOUT);
            a.releaseCronTimers();
            x.releaseCronTimers();
            Instant directAt = awaitLiveEffect(a, "direct-every", STATE_TIMEOUT);
            awaitNominalTickSettled(directAt);

            // Then the per-instance-only child completes that tick while the cluster-only child does not.
            assertSingleEffectAt(a, "direct-every", directAt);
            assertThat(x.cronEffects("direct-every").stream()
                            .filter(directAt.toString()::equals)
                            .toList())
                    .isEmpty();
            assertThat(x.cronCompletions("direct-every").stream()
                            .filter(directAt.toString()::equals)
                            .toList())
                    .isEmpty();
            assertThat(aTimers)
                    .contains("sweep=", "configured=", "direct-every=")
                    .doesNotContain("pulse=");
            assertThat(xTimers).contains("pulse=").doesNotContain("sweep=", "configured=", "direct-every=");
            awaitEffects(a, Set.of("sweep", "configured"), STATE_TIMEOUT);
            awaitEffects(x, Set.of("pulse"), STATE_TIMEOUT);
            assertThat(a.cronEffects("pulse")).isEmpty();
            assertThat(x.cronEffects("sweep")).isEmpty();
            assertThat(x.cronEffects("configured")).isEmpty();

            for (DurableProcesses.Child child : List.of(a, x)) {
                String stopping = child.cronStoppingSnapshot();
                child.close();
                assertCancelledSnapshot(child, stopping);
                processes.awaitNoSessions(child.applicationName(), SHUTDOWN_TIMEOUT);
            }
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);

            String explicitName = "cron-effective-explicit-" + suffix;
            DurableProcesses.Child explicit = processes.startCron(
                    "api",
                    explicitName,
                    persistentCronConfig(true, true, false, false, true, withMaintenanceDisabled(jobs)),
                    true);
            assertThat(explicit.statusLine()).startsWith("READY|");
            explicit.awaitFreshHeartbeat(STATE_TIMEOUT);
            String explicitTimers = explicit.cronStatus().activeTimers();
            assertThat(explicitTimers).contains("pulse=", "sweep=");
            explicit.awaitHeldCronTimer(STATE_TIMEOUT);
            explicit.releaseCronTimers();
            awaitEffects(explicit, Set.of("pulse", "sweep"), STATE_TIMEOUT);
            Instant explicitPulseAt = awaitLiveEffect(explicit, "pulse", STATE_TIMEOUT);
            Instant explicitSweepAt = awaitLiveEffect(explicit, "sweep", STATE_TIMEOUT);
            assertSingleEffectAt(explicit, "pulse", explicitPulseAt);
            assertSingleEffectAt(explicit, "sweep", explicitSweepAt);
            String stopping = explicit.cronStoppingSnapshot();
            explicit.close();
            assertCancelledSnapshot(explicit, stopping);
            processes.awaitNoSessions(explicit.applicationName(), SHUTDOWN_TIMEOUT);
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
        }
    }

    @Test
    @DisplayName("malformed settings and independent registrations fail before timers arm")
    void checksSwitchesAndBindings() throws Exception {
        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given malformed values for the independent category switches
            for (String section : List.of("perInstanceJobs", "clusterJobs")) {
                String applicationName = "cron-invalid-" + section + "-"
                        + UUID.randomUUID().toString().substring(0, 8);
                JsonObject config = persistentCronConfig(false, false, false, false, false, baseDisabledJobs());
                String rejectedValue = "private-cron-value-" + section;
                config.getJsonObject("cron")
                        .put(section, new JsonObject().put("enabled", new JsonObject().put("marker", rejectedValue)));
                DurableProcesses.Child child = processes.startCron("api", applicationName, config, false);

                // When typed provision sees an object instead of a boolean
                assertThat(child.statusLine())
                        .contains("ConfigurationException")
                        .contains("cron." + section + ".enabled")
                        .contains("VALUE_NOT_ECHOED");
                assertThat(child.outputContains(rejectedValue)).isFalse();
                assertThat(child.outputContains("CRON_TIMER_SET|")).isFalse();
                child.awaitExit(Duration.ofSeconds(5));
                processes.awaitNoSessions(applicationName, SHUTDOWN_TIMEOUT);
            }

            // Then both disabled categories still validate every enabled registration before timer arming
            assertRejectedBeforeTimers(
                    processes,
                    "cron-invalid-expression",
                    persistentCronConfig(
                                    false,
                                    false,
                                    false,
                                    false,
                                    false,
                                    new JsonObject()
                                            .put("pulse", new JsonObject().put("cron", "not a cron expression")))
                            .put("durableCron", new JsonObject().put("enabled", true)));
            assertRejectedBeforeTimers(
                    processes,
                    "cron-no-coordinator",
                    persistentCronConfig(
                                    false,
                                    false,
                                    false,
                                    false,
                                    false,
                                    new JsonObject()
                                            .put(
                                                    "sweep",
                                                    new JsonObject()
                                                            .put("cron", "* * * * * *")
                                                            .put("mode", "SINGLE_INSTANCE")))
                            .put("job", new JsonObject().put("coordinator", new JsonObject().put("enabled", false))));
            assertRejectedBeforeTimers(
                    processes,
                    "cron-missing-selection",
                    persistentCronConfig(false, false, false, false, false, new JsonObject())
                            .put(
                                    "durableCron",
                                    new JsonObject().put("enabled", true).put("managedMissing", true)));
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
        }
    }

    @Test
    @DisplayName("only eligible cluster schedulers recover persisted missed fires")
    void restrictsRecoveryToEligibleHosts() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String aName = "cron-recovery-a-" + suffix;
        String xName = "cron-recovery-x-" + suffix;
        RecoverySchedule fireNowSchedule = recoverySchedule(1);
        RecoverySchedule fireAllSchedule = recoverySchedule(2);
        JsonObject fireNowJobs = recoveryJobs(fireNowSchedule.expression(), "FIRE_NOW");
        JsonObject fireAllJobs = recoveryJobs(fireAllSchedule.expression(), "FIRE_ALL");

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // Given the persisted daily schedule is seeded before the excluded host starts, with its live tick far away
            clearCronRows("sweep");
            seedCronSchedule("sweep", fireNowSchedule);
            DurableProcesses.Child a = processes.startCron(
                    "api", aName, persistentCronConfig(false, false, false, false, false, fireNowJobs), false);
            assertThat(a.statusLine()).startsWith("READY|");
            a.awaitFreshHeartbeat(STATE_TIMEOUT);

            // When X joins with cluster scheduling enabled
            DurableProcesses.Child x = processes.startCron(
                    "api", xName, persistentCronConfig(false, true, false, false, false, fireNowJobs), false);
            assertThat(x.statusLine()).startsWith("READY|");
            x.awaitFreshHeartbeat(STATE_TIMEOUT);
            awaitEligibleRecovery(processes, aName, a, x, 1, STATE_TIMEOUT);
            assertThat(x.cronEffects("sweep")).hasSize(1);
            assertThat(x.cronCompletions("sweep")).hasSize(1);
            Instant fireNowAt = Instant.parse(x.cronEffects("sweep").getFirst());
            processes.awaitCronExecutionsAt("sweep", List.of(fireNowAt), STATE_TIMEOUT);

            // Then A attempted no recovery or ownership operation, while X recovered exactly one completed fire
            assertThat(a.cronEffects("sweep")).isEmpty();
            assertThat(processes.cronScheduleReadCount(xName)).isPositive();
            assertThat(processes.cronExecutionInsertCount(xName)).isPositive();
            assertThat(processes.cronOwnerReservationCount(xName)).isPositive();
            assertThat(processes.cronExecutions("sweep").stream()
                            .filter(row -> fireNowAt.equals(row.scheduledAt()))
                            .toList())
                    .hasSize(1)
                    .allSatisfy(row -> assertThat(row.state()).isEqualTo("SUCCEEDED"));
            closeAndAwait(processes, List.of(a, x));
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.cronScheduleReadCount(aName))
                    .as("excluded A must not read persisted recovery state")
                    .isZero();
            assertThat(processes.cronExecutionInsertCount(aName)).isZero();
            assertThat(processes.cronOwnerReservationCount(aName)).isZero();

            // And repeating with two missed daily fires executes both in order on X and none on A
            clearCronRows("sweep");
            seedCronSchedule("sweep", fireAllSchedule);
            String aAllName = "cron-recovery-all-a-" + suffix;
            String xAllName = "cron-recovery-all-x-" + suffix;
            DurableProcesses.Child aAll = processes.startCron(
                    "api", aAllName, persistentCronConfig(false, false, false, false, false, fireAllJobs), false);
            assertThat(aAll.statusLine()).startsWith("READY|");
            aAll.awaitFreshHeartbeat(STATE_TIMEOUT);
            DurableProcesses.Child xAll = processes.startCron(
                    "api", xAllName, persistentCronConfig(false, true, false, false, false, fireAllJobs), false);
            assertThat(xAll.statusLine()).startsWith("READY|");
            xAll.awaitFreshHeartbeat(STATE_TIMEOUT);
            awaitEligibleRecovery(processes, aAllName, aAll, xAll, 2, STATE_TIMEOUT);
            assertThat(xAll.cronEffects("sweep")).hasSize(2);
            assertThat(xAll.cronCompletions("sweep")).hasSize(2);
            List<Instant> fireAllAt = xAll.cronEffects("sweep").stream()
                    .map(Instant::parse)
                    .limit(2)
                    .toList();
            assertThat(fireAllAt).hasSize(2).isSorted();
            processes.awaitCronExecutionsAt("sweep", fireAllAt, STATE_TIMEOUT);
            assertThat(aAll.cronEffects("sweep")).isEmpty();
            assertThat(processes.cronExecutions("sweep").stream()
                            .filter(row -> fireAllAt.contains(row.scheduledAt()))
                            .toList())
                    .hasSize(2)
                    .allSatisfy(row -> assertThat(row.state()).isEqualTo("SUCCEEDED"));
            closeAndAwait(processes, List.of(aAll, xAll));
            processes.awaitShutdownBarrier(SHUTDOWN_TIMEOUT);
            assertThat(processes.cronScheduleReadCount(aAllName))
                    .as("excluded A must not read persisted recovery state")
                    .isZero();
            assertThat(processes.cronExecutionInsertCount(aAllName)).isZero();
            assertThat(processes.cronOwnerReservationCount(aAllName)).isZero();
        }
    }

    private static JsonObject persistentCronConfig(
            Boolean perInstance, Boolean cluster, boolean poller, boolean relay, boolean holdTimers, JsonObject jobs) {
        JsonObject cron = new JsonObject().put("jobs", jobs);
        if (perInstance != null) {
            cron.put("perInstanceJobs", new JsonObject().put("enabled", perInstance));
        }
        if (cluster != null) {
            cron.put("clusterJobs", new JsonObject().put("enabled", cluster));
        }
        return new JsonObject()
                .put("delayedJob", new JsonObject().put("poller", new JsonObject().put("enabled", poller)))
                .put("inboxOutbox", new JsonObject().put("relay", new JsonObject().put("enabled", relay)))
                .put("durableCronHoldTimers", holdTimers)
                .put("durableCron", new JsonObject().put("enabled", true))
                .put("cron", cron);
    }

    private static JsonObject baseDisabledJobs() {
        return withMaintenanceDisabled(new JsonObject()
                .put("configured", new JsonObject().put("enabled", false))
                .put("annotated-disabled", new JsonObject().put("enabled", false))
                .put("config-disabled", new JsonObject().put("enabled", false)));
    }

    private static JsonObject withMaintenanceDisabled(JsonObject jobs) {
        return jobs.put("outbox-stale-lease-recovery", new JsonObject().put("enabled", false))
                .put("outbox-cleanup", new JsonObject().put("enabled", false));
    }

    private static Instant awaitCommonEffect(
            DurableProcesses.Child first, DurableProcesses.Child second, String jobId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Instant selected = null;
        while (System.nanoTime() < deadline) {
            Set<Instant> firstTimes = first.cronEffects(jobId).stream()
                    .map(Instant::parse)
                    .filter(instant -> first.timerFiredAt(jobId, instant))
                    .collect(Collectors.toSet());
            List<Instant> common = second.cronEffects(jobId).stream()
                    .map(Instant::parse)
                    .filter(firstTimes::contains)
                    .filter(instant -> second.timerFiredAt(jobId, instant))
                    .sorted()
                    .toList();
            if (selected == null && !common.isEmpty()) {
                selected = common.getFirst();
            }
            if (selected != null
                    && first.cronCompletions(jobId).contains(selected.toString())
                    && second.cronCompletions(jobId).contains(selected.toString())) {
                return selected;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Both eligible nodes did not complete the same nominal cron tick");
    }

    private static void assertSingleEffectAt(DurableProcesses.Child child, String jobId, Instant scheduledAt) {
        String nominal = scheduledAt.toString();
        assertThat(child.cronEffects(jobId).stream().filter(nominal::equals).toList())
                .hasSize(1);
        assertThat(child.cronCompletions(jobId).stream().filter(nominal::equals).toList())
                .hasSize(1);
    }

    private static Instant awaitLiveEffect(DurableProcesses.Child child, String jobId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Instant selected = null;
        while (System.nanoTime() < deadline) {
            List<Instant> live = child.cronEffects(jobId).stream()
                    .map(Instant::parse)
                    .filter(instant -> child.timerFiredAt(jobId, instant))
                    .sorted()
                    .toList();
            if (selected == null && !live.isEmpty()) {
                selected = live.getFirst();
            }
            if (selected != null && child.cronCompletions(jobId).contains(selected.toString())) {
                return selected;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("The released real timer did not produce a live nominal cron effect");
    }

    private static void awaitNominalTickSettled(Instant scheduledAt) throws InterruptedException {
        long settleAtMs = scheduledAt
                .truncatedTo(ChronoUnit.SECONDS)
                .plusSeconds(1)
                .plusMillis(300)
                .toEpochMilli();
        long remainingMs = settleAtMs - System.currentTimeMillis();
        if (remainingMs > 0) {
            Thread.sleep(remainingMs);
        }
    }

    private static void awaitEligibleRecovery(
            DurableProcesses processes,
            String excludedApplicationName,
            DurableProcesses.Child excluded,
            DurableProcesses.Child eligible,
            int expectedEffects,
            Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (processes.cronScheduleReadCount(excludedApplicationName) > 0
                    || !excluded.cronEffects("sweep").isEmpty()) {
                throw new AssertionError("Excluded host attempted persisted cron recovery");
            }
            if (eligible.cronEffects("sweep").size() >= expectedEffects
                    && eligible.cronCompletions("sweep").size() >= expectedEffects) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Eligible cluster scheduler did not recover the persisted missed fires");
    }

    private static Instant awaitCommonSweepEffect(
            DurableProcesses.Child first, DurableProcesses.Child second, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Instant selected = null;
        while (System.nanoTime() < deadline) {
            List<Instant> firstEffects =
                    first.cronEffects("sweep").stream().map(Instant::parse).toList();
            List<Instant> secondEffects =
                    second.cronEffects("sweep").stream().map(Instant::parse).toList();
            List<Instant> candidates = new ArrayList<>();
            candidates.addAll(firstEffects);
            candidates.addAll(secondEffects);
            if (selected == null) {
                for (Instant candidate : candidates) {
                    if (first.timerFiredAt("sweep", candidate) && second.timerFiredAt("sweep", candidate)) {
                        selected = candidate;
                        break;
                    }
                }
            }
            if (selected != null) {
                String nominal = selected.toString();
                boolean firstCompleted = first.cronEffects("sweep").contains(nominal)
                        && first.cronCompletions("sweep").contains(nominal);
                boolean secondCompleted = second.cronEffects("sweep").contains(nominal)
                        && second.cronCompletions("sweep").contains(nominal);
                if (firstCompleted || secondCompleted) {
                    return selected;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("No common nominal single-instance tick reached both eligible timers");
    }

    private static void assertTimerRearmedBeforeEffect(
            DurableProcesses.Child child, String jobId, Instant scheduledAt) {
        assertThat(child.timerRearmedAt(jobId, scheduledAt, true)).isTrue();
    }

    private static void assertTimerRearmedAt(DurableProcesses.Child child, String jobId, Instant scheduledAt) {
        assertThat(child.timerRearmedAt(jobId, scheduledAt, false)).isTrue();
    }

    private static void awaitEffects(DurableProcesses.Child child, Set<String> jobIds, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (jobIds.stream().allMatch(jobId -> !child.cronEffects(jobId).isEmpty())) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("The eligible local cron registrations did not all complete their effects");
    }

    private static void assertRejectedBeforeTimers(
            DurableProcesses processes, String applicationName, JsonObject config) throws Exception {
        DurableProcesses.Child child = processes.startCron("api", applicationName, config, false);
        assertThat(child.statusLine()).startsWith("STARTUP_FAILED|");
        assertThat(child.statusLine()).contains("CronRegistrationException");
        assertThat(child.outputContains("CRON_TIMER_SET|")).isFalse();
        child.awaitExit(Duration.ofSeconds(5));
        processes.awaitNoSessions(applicationName, SHUTDOWN_TIMEOUT);
    }

    private static void assertCancelledSnapshot(DurableProcesses.Child child, String snapshot) {
        if (snapshot.isBlank()) {
            return;
        }
        List<Long> timerIds = java.util.Arrays.stream(snapshot.split(","))
                .map(timer -> Long.parseLong(timer.substring(timer.indexOf('=') + 1)))
                .toList();
        for (Long timerId : timerIds) {
            assertThat(child.transcript().stream())
                    .anyMatch(line -> line.startsWith("CRON_TIMER_CANCELLED|" + timerId + "|true"));
        }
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

    private static JsonObject recoveryJobs(String expression, String misfirePolicy) {
        return withMaintenanceDisabled(new JsonObject()
                .put(
                        "sweep",
                        new JsonObject()
                                .put("cron", expression)
                                .put("mode", "SINGLE_INSTANCE")
                                .put("misfirePolicy", misfirePolicy)));
    }

    private static RecoverySchedule recoverySchedule(int missedCount) {
        Instant now = Instant.now();
        LocalTime time = now.atZone(ZoneOffset.UTC)
                .plusHours(12)
                .truncatedTo(ChronoUnit.MINUTES)
                .toLocalTime();
        LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();
        Instant nextTick = today.atTime(time).toInstant(ZoneOffset.UTC);
        if (!nextTick.isAfter(now)) {
            nextTick = nextTick.plusSeconds(86_400);
        }
        Instant previousTick = nextTick.minusSeconds(86_400);
        return new RecoverySchedule(
                "0 " + time.getMinute() + " " + time.getHour() + " * * *",
                previousTick.minusSeconds(missedCount * 86_400L),
                nextTick);
    }

    private static void seedCronSchedule(String jobId, RecoverySchedule schedule) throws Exception {
        try (Connection connection =
                        DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
                PreparedStatement insert = connection.prepareStatement("INSERT INTO " + JOB_SCHEDULES
                        + " (job_id, cron_expression, target, execution_mode, timezone, enabled, overlap_policy,"
                        + " tracked, last_fired_at, next_fire_at) VALUES (?, ?, ?, 'SINGLE_INSTANCE', 'UTC', TRUE,"
                        + " 'SKIP', TRUE, ?, ?)")) {
            insert.setString(1, jobId);
            insert.setString(2, schedule.expression());
            insert.setString(3, "service:durable.cron-tick-service.sweep");
            insert.setObject(4, schedule.lastFiredAt().atOffset(ZoneOffset.UTC));
            insert.setObject(5, schedule.nextTick().atOffset(ZoneOffset.UTC));
            insert.executeUpdate();
        }
    }

    private record RecoverySchedule(String expression, Instant lastFiredAt, Instant nextTick) {}

    private static void clearCronRows(String jobId) throws Exception {
        try (Connection connection =
                DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password())) {
            for (String table : List.of(CRON_OWNERS, JOB_EXECUTIONS, JOB_SCHEDULES)) {
                try (PreparedStatement delete =
                        connection.prepareStatement("DELETE FROM " + table + " WHERE job_id = ?")) {
                    delete.setString(1, jobId);
                    delete.executeUpdate();
                }
            }
        }
    }
}
