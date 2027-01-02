// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.json.JsonObject;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Owns child JVMs, the PostgreSQL statement-event observer, and bounded teardown barriers. */
final class DurableProcesses implements AutoCloseable {

    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(8);
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final String JOB_EXECUTIONS =
            PgTableNames.qualify(DbSchemas.empty(), "job", "job_executions").toLowerCase(Locale.ROOT);
    private static final String OUTBOX =
            PgTableNames.qualify(DbSchemas.empty(), "inbox-outbox", "outbox").toLowerCase(Locale.ROOT);
    private static final String JOB_SCHEDULES =
            PgTableNames.qualify(DbSchemas.empty(), "job", "job_schedules").toLowerCase(Locale.ROOT);
    private static final String CRON_OWNERS =
            PgTableNames.qualify(DbSchemas.empty(), "job", "job_cron_owners").toLowerCase(Locale.ROOT);
    private static final String JOB_HEARTBEATS = PgTableNames.qualify(DbSchemas.empty(), "job", "job_server_heartbeats")
            .toLowerCase(Locale.ROOT);
    private static final String WORKFLOW_INSTANCES = PgTableNames.qualify(
                    DbSchemas.empty(), "workflow", "workflow_instances")
            .toLowerCase(Locale.ROOT);
    private static final String WORKFLOW_COMMANDS = PgTableNames.qualify(
                    DbSchemas.empty(), "workflow", "workflow_commands")
            .toLowerCase(Locale.ROOT);
    private static final String WORKFLOW_COMMAND_QUEUES = PgTableNames.qualify(
                    DbSchemas.empty(), "workflow", "workflow_command_queues")
            .toLowerCase(Locale.ROOT);
    private static final String WORKFLOW_DEDUP = PgTableNames.qualify(DbSchemas.empty(), "workflow", "workflow_dedup")
            .toLowerCase(Locale.ROOT);
    private static final String WORKFLOW_DEFINITIONS = PgTableNames.qualify(
                    DbSchemas.empty(), "workflow", "workflow_definitions")
            .toLowerCase(Locale.ROOT);
    private static final String WORKFLOW_ACTIVATIONS = PgTableNames.qualify(
                    DbSchemas.empty(), "workflow", "workflow_definition_activations")
            .toLowerCase(Locale.ROOT);
    private static final String OBSERVER_APPLICATION_NAME = "durable-test-observer";

    private final PostgresContainer database;
    private final List<Child> children = new ArrayList<>();

    DurableProcesses(PostgresContainer database) {
        this.database = database;
    }

    Child start(String mode, String applicationName, JsonObject config, boolean assertDefaultSupplier)
            throws IOException, InterruptedException {
        return startInternal(mode, applicationName, config, assertDefaultSupplier, null, null, false, false, false);
    }

    Child startRelay(
            String mode,
            String applicationName,
            JsonObject config,
            String destination,
            boolean assertRelayDefaults,
            Integer expectedMaxAttempts)
            throws IOException, InterruptedException {
        return startInternal(
                mode,
                applicationName,
                config,
                false,
                destination,
                assertRelayDefaults ? expectedMaxAttempts : null,
                false,
                false,
                false);
    }

    Child startCron(String mode, String applicationName, JsonObject config, boolean directRegistration)
            throws IOException, InterruptedException {
        return startInternal(mode, applicationName, config, false, "red", null, directRegistration, false, false);
    }

    Child startFull(String mode, String applicationName, JsonObject config, String destination)
            throws IOException, InterruptedException {
        return startInternal(mode, applicationName, config, false, destination, null, false, true, false);
    }

    Child startB(String applicationName, JsonObject config, String destination)
            throws IOException, InterruptedException {
        return startInternal("api", applicationName, config, false, destination, null, false, false, true);
    }

    private Child startInternal(
            String mode,
            String applicationName,
            JsonObject config,
            boolean assertDefaultSupplier,
            String destination,
            Integer expectedMaxAttempts,
            boolean directRegistration,
            boolean workflowGraph,
            boolean bGraph)
            throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String mainClass = bGraph ? DurableNode.ApplicationBMain.class.getName() : DurableNode.class.getName();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath, mainClass);
        builder.redirectErrorStream(true);
        var environment = builder.environment();
        environment.put("DURABLE_MODE", mode);
        environment.put("DURABLE_APPLICATION_NAME", applicationName);
        environment.put("DURABLE_CONFIG", config.encode());
        environment.put("DURABLE_ASSERT_DEFAULTS", Boolean.toString(assertDefaultSupplier));
        environment.put(
                "DURABLE_CRON_HOLD_TIMERS", Boolean.toString(config.getBoolean("durableCronHoldTimers", false)));
        if (workflowGraph) {
            environment.put("DURABLE_WORKFLOW_GRAPH", "true");
        }
        if (destination != null) {
            environment.put("DURABLE_RELAY_GRAPH", "true");
            environment.put("DURABLE_DESTINATION", destination);
            environment.put("DURABLE_CRON_DIRECT", Boolean.toString(directRegistration));
            environment.put("DURABLE_ASSERT_RELAY_DEFAULTS", Boolean.toString(expectedMaxAttempts != null));
            if (expectedMaxAttempts != null) {
                environment.put("DURABLE_EXPECT_RELAY_MAX_ATTEMPTS", Integer.toString(expectedMaxAttempts));
            }
        }

        Process process = builder.start();
        JsonObject databaseSettings = new JsonObject()
                .put("host", database.toPoolConfig().host())
                .put("port", database.toPoolConfig().port())
                .put("database", database.toPoolConfig().database())
                .put("user", database.toPoolConfig().user())
                .put("password", database.toPoolConfig().password());
        var input =
                new BufferedWriter(new java.io.OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        input.write("DURABLE_BOOTSTRAP|" + databaseSettings.encode());
        input.newLine();
        input.flush();
        Child child = new Child(applicationName, process, input);
        children.add(child);
        child.statusLine = child.awaitLine(
                line -> line.startsWith("READY|")
                        || line.startsWith("STARTUP_FAILED|")
                        || line.startsWith("PROCESS_FAILED|"),
                STARTUP_TIMEOUT);
        return child;
    }

    long claimSelectCount(String applicationName) {
        return statementObservations().stream()
                .filter(event -> event.applicationName().equals(applicationName))
                .filter(event -> event.operation().equals("CLAIM_SELECT"))
                .count();
    }

    void awaitClaimSelectCount(String applicationName, long expected, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (claimSelectCount(applicationName) >= expected) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Expected the enabled worker to submit the empty-queue claim SELECT");
    }

    void awaitShutdownBarrier(Duration timeout) throws SQLException, InterruptedException {
        String barrierId = "durable-shutdown-barrier-" + UUID.randomUUID();
        try (Connection connection = observerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT '" + barrierId + "'");
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            boolean observed = statementObservations().stream()
                    .anyMatch(event -> event.applicationName().equals(OBSERVER_APPLICATION_NAME)
                            && event.operation().equals("SHUTDOWN_BARRIER|" + barrierId));
            if (observed) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The PostgreSQL statement observer did not reach its shutdown barrier");
    }

    long outboxClaimCount(String applicationName) {
        return operationCount(applicationName, "OUTBOX_CLAIM");
    }

    long outboxListenCount(String applicationName) {
        return operationCount(applicationName, "OUTBOX_LISTEN");
    }

    long outboxReclaimCount(String applicationName) {
        return operationCount(applicationName, "OUTBOX_RECLAIM");
    }

    long jobRecoveryCount(String applicationName) {
        return operationCount(applicationName, "JOB_RECOVERY_MARK");
    }

    long cronScheduleReadCount(String applicationName) {
        return operationCount(applicationName, "CRON_SCHEDULE_READ");
    }

    long cronExecutionInsertCount(String applicationName) {
        return operationCount(applicationName, "CRON_EXECUTION_INSERT");
    }

    long plainExecutionInsertCount(String applicationName) {
        return operationCount(applicationName, "PLAIN_EXECUTION_INSERT");
    }

    void awaitPlainExecutionInsertAfter(String applicationName, long baseline, Duration timeout)
            throws InterruptedException {
        awaitOperationCount(applicationName, "PLAIN_EXECUTION_INSERT", baseline + 1, timeout);
    }

    long cronOwnerReservationCount(String applicationName) {
        return operationCount(applicationName, "CRON_OWNER_RESERVATION");
    }

    void setLastFiredAt(String jobId, java.time.Instant lastFiredAt) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement update = connection.prepareStatement(
                        "UPDATE " + JOB_SCHEDULES + " SET last_fired_at = ? WHERE job_id = ?")) {
            update.setObject(1, lastFiredAt.atOffset(java.time.ZoneOffset.UTC));
            update.setString(2, jobId);
            if (update.executeUpdate() != 1) {
                throw new AssertionError("Expected the persistent cron registration before seeding last_fired_at");
            }
        }
    }

    List<CronExecutionSnapshot> cronExecutions(String jobId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement("SELECT id, scheduled_at, state, locked_by FROM "
                        + JOB_EXECUTIONS + " WHERE job_id = ? ORDER BY scheduled_at, id")) {
            query.setString(1, jobId);
            try (ResultSet result = query.executeQuery()) {
                List<CronExecutionSnapshot> snapshots = new ArrayList<>();
                while (result.next()) {
                    java.sql.Timestamp scheduled = result.getTimestamp("scheduled_at");
                    snapshots.add(new CronExecutionSnapshot(
                            result.getObject("id").toString(),
                            scheduled == null ? null : scheduled.toInstant(),
                            result.getString("state"),
                            result.getString("locked_by")));
                }
                return List.copyOf(snapshots);
            }
        }
    }

    void awaitCronExecutionsAt(String jobId, List<java.time.Instant> scheduledAts, Duration timeout)
            throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            List<CronExecutionSnapshot> matching = cronExecutions(jobId).stream()
                    .filter(row -> scheduledAts.contains(row.scheduledAt()))
                    .toList();
            if (matching.size() == scheduledAts.size()
                    && matching.stream().noneMatch(row -> row.state().equals("RUNNING"))) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The selected cron tick rows did not reach a terminal state");
    }

    void awaitOutboxClaimCount(String applicationName, long expected, Duration timeout) throws InterruptedException {
        awaitOperationCount(applicationName, "OUTBOX_CLAIM", expected, timeout);
    }

    void awaitOutboxReclaimCount(String applicationName, long expected, Duration timeout) throws InterruptedException {
        awaitOperationCount(applicationName, "OUTBOX_RECLAIM", expected, timeout);
    }

    void awaitCronSuccessCount(String jobId, long expected, Duration timeout)
            throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (cronSuccessCount(jobId) >= expected) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The eligible maintenance cron did not complete successfully");
    }

    void awaitOutboxListenCount(String applicationName, long expected, Duration timeout) throws InterruptedException {
        awaitOperationCount(applicationName, "OUTBOX_LISTEN", expected, timeout);
    }

    long businessRowCount(String aggregateId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query =
                        connection.prepareStatement("SELECT count(*) FROM durable_business_rows WHERE id = ?")) {
            query.setString(1, aggregateId);
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    OutboxSnapshot outboxSnapshot(String aggregateId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT state, attempt, max_attempts, destination, scope_key, claimed_at, claimed_by, claim_token, available_at, published_at, last_error, error_type, clock_timestamp() AS database_now FROM "
                                + OUTBOX + " WHERE aggregate_id = ?")) {
            query.setString(1, aggregateId);
            try (ResultSet result = query.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return new OutboxSnapshot(
                        result.getString("state"),
                        result.getInt("attempt"),
                        result.getInt("max_attempts"),
                        result.getString("destination"),
                        result.getString("scope_key"),
                        instant(result, "claimed_at"),
                        result.getString("claimed_by"),
                        (UUID) result.getObject("claim_token"),
                        instant(result, "available_at"),
                        instant(result, "published_at"),
                        result.getString("last_error"),
                        result.getString("error_type"),
                        instant(result, "database_now"));
            }
        }
    }

    WorkflowInstanceSnapshot workflowInstanceSnapshot(String workflowId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT status, scope_key, definition_scope_key, definition_id, definition_version, plan_hash FROM "
                                + WORKFLOW_INSTANCES + " WHERE id = ?")) {
            query.setObject(1, UUID.fromString(workflowId));
            try (ResultSet result = query.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return new WorkflowInstanceSnapshot(
                        result.getString("status"),
                        result.getString("scope_key"),
                        result.getString("definition_scope_key"),
                        result.getString("definition_id"),
                        result.getLong("definition_version"),
                        result.getString("plan_hash"));
            }
        }
    }

    long workflowCommandRowCount(String workflowId) throws SQLException {
        return workflowRowCount(WORKFLOW_COMMANDS, workflowId);
    }

    long workflowCommandQueueRowCount(String workflowId) throws SQLException {
        return workflowRowCount(WORKFLOW_COMMAND_QUEUES, workflowId);
    }

    long workflowDedupRowCount(String workflowId) throws SQLException {
        return workflowRowCount(WORKFLOW_DEDUP, workflowId);
    }

    private long workflowRowCount(String table, String workflowId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query =
                        connection.prepareStatement("SELECT count(*) FROM " + table + " WHERE workflow_id = ?")) {
            query.setObject(1, UUID.fromString(workflowId));
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    WorkflowCommandSnapshot workflowStartCommand(String workflowId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT id, kind, state, claimed_by, attempts, deferral_count FROM " + WORKFLOW_COMMANDS
                                + " WHERE workflow_id = ? AND kind = 'START' ORDER BY seq LIMIT 1")) {
            query.setObject(1, UUID.fromString(workflowId));
            try (ResultSet result = query.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return new WorkflowCommandSnapshot(
                        result.getLong("id"),
                        result.getString("kind"),
                        result.getString("state"),
                        result.getString("claimed_by"),
                        result.getInt("attempts"),
                        result.getInt("deferral_count"));
            }
        }
    }

    WorkflowInstanceSnapshot awaitWorkflowState(String workflowId, String expectedState, Duration timeout)
            throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            WorkflowInstanceSnapshot snapshot = workflowInstanceSnapshot(workflowId);
            if (snapshot != null && snapshot.state().equals(expectedState)) {
                return snapshot;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The recorded workflow did not reach the expected state");
    }

    long workflowHeadReadCount(String applicationName) {
        return operationCount(applicationName, "WORKFLOW_HEAD_READ");
    }

    long workflowClaimLookupCount(String applicationName) {
        return operationCount(applicationName, "WORKFLOW_CLAIM_LOOKUP");
    }

    long workflowClaimUpdateCount(String applicationName) {
        return operationCount(applicationName, "WORKFLOW_CLAIM_UPDATE");
    }

    long workflowIntakeSampleCount(String applicationName) {
        return operationCount(applicationName, "WORKFLOW_INTAKE_SAMPLE");
    }

    long workflowDefinitionWriteCount(String applicationName) {
        return operationCount(applicationName, "WORKFLOW_DEFINITION_WRITE");
    }

    long workflowCommandCount(String applicationName) {
        return workflowHeadReadCount(applicationName)
                + workflowClaimLookupCount(applicationName)
                + workflowClaimUpdateCount(applicationName);
    }

    boolean activeWorkflowDocument(String definitionId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement("SELECT count(*) FROM " + WORKFLOW_DEFINITIONS
                        + " d JOIN " + WORKFLOW_ACTIVATIONS + " a ON a.target_scope_key = d.scope_key"
                        + " AND a.definition_id = d.definition_id AND a.definition_version = d.definition_version"
                        + " WHERE d.definition_id = ? AND d.kind = 'DOCUMENT' AND d.status = 'AVAILABLE'")) {
            query.setString(1, definitionId);
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1) == 1;
            }
        }
    }

    long workflowCodeDefinitionCount() throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT count(*) FROM " + WORKFLOW_DEFINITIONS + " WHERE kind = 'CODE'")) {
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    JobSnapshot jobSnapshot(String executionId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT state, queue, attempt, max_attempts, locked_by, error_type, last_error, scope_key, scheduled_at, started_at, completed_at, clock_timestamp() AS database_now FROM "
                                + JOB_EXECUTIONS + " WHERE id = ?")) {
            query.setObject(1, UUID.fromString(executionId));
            try (ResultSet result = query.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return new JobSnapshot(
                        result.getString("state"),
                        result.getString("queue"),
                        result.getInt("attempt"),
                        result.getInt("max_attempts"),
                        result.getString("locked_by"),
                        result.getString("error_type"),
                        result.getString("last_error"),
                        result.getString("scope_key"),
                        instant(result, "scheduled_at"),
                        instant(result, "started_at"),
                        instant(result, "completed_at"),
                        instant(result, "database_now"));
            }
        }
    }

    JobSnapshot awaitJobState(String executionId, String expectedState, int expectedAttempt, Duration timeout)
            throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JobSnapshot snapshot = jobSnapshot(executionId);
            if (snapshot != null && snapshot.state().equals(expectedState) && snapshot.attempt() == expectedAttempt) {
                return snapshot;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The delayed execution did not reach the expected state and attempt");
    }

    long cronSuccessCount(String jobId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement("SELECT count(*) FROM " + JOB_EXECUTIONS
                        + " WHERE job_type = 'CRON' AND job_id = ? AND state = 'SUCCEEDED'")) {
            query.setString(1, jobId);
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    boolean heartbeatPresent(String nodeId) throws SQLException {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT count(*) FROM " + JOB_HEARTBEATS + " WHERE server_id = ?")) {
            query.setString(1, nodeId);
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1) > 0;
            }
        }
    }

    void awaitHeartbeatRemoved(String nodeId, Duration timeout) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!heartbeatPresent(nodeId)) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The coordinator did not remove the dead worker heartbeat");
    }

    OutboxSnapshot awaitOutboxState(String aggregateId, String expectedState, Duration timeout)
            throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            OutboxSnapshot snapshot = outboxSnapshot(aggregateId);
            if (snapshot != null && snapshot.state().equals(expectedState)) {
                return snapshot;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The outbox entry did not reach the expected committed state");
    }

    OutboxSnapshot awaitOutboxState(String aggregateId, String expectedState, int expectedAttempt, Duration timeout)
            throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            OutboxSnapshot snapshot = outboxSnapshot(aggregateId);
            if (snapshot != null && snapshot.state().equals(expectedState) && snapshot.attempt() == expectedAttempt) {
                return snapshot;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("The outbox entry did not reach the expected state and attempt");
    }

    private long operationCount(String applicationName, String operation) {
        return statementObservations().stream()
                .filter(event -> event.applicationName().equals(applicationName))
                .filter(event -> event.operation().equals(operation))
                .count();
    }

    private void awaitOperationCount(String applicationName, String operation, long expected, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (operationCount(applicationName, operation) >= expected) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("The enabled outbox worker did not submit the expected operation");
    }

    record WorkflowInstanceSnapshot(
            String state,
            String scopeKey,
            String definitionScopeKey,
            String definitionId,
            long definitionVersion,
            String planHash) {}

    record WorkflowCommandSnapshot(long id, String kind, String state, String claimedBy, int attempts, int deferrals) {}

    record OutboxSnapshot(
            String state,
            int attempt,
            int maxAttempts,
            String destination,
            String scopeKey,
            Instant claimedAt,
            String claimedBy,
            UUID claimToken,
            Instant availableAt,
            Instant publishedAt,
            String lastError,
            String errorType,
            Instant databaseNow) {}

    record JobSnapshot(
            String state,
            String queue,
            int attempt,
            int maxAttempts,
            String lockedBy,
            String errorType,
            String lastError,
            String scopeKey,
            Instant scheduledAt,
            Instant startedAt,
            Instant completedAt,
            Instant databaseNow) {}

    private static Instant instant(ResultSet result, String column) throws SQLException {
        java.sql.Timestamp timestamp = result.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    record CronExecutionSnapshot(String id, java.time.Instant scheduledAt, String state, String lockedBy) {}

    void awaitJobSucceeded(String executionId, Duration timeout) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        try (Connection connection = observerConnection();
                PreparedStatement query =
                        connection.prepareStatement("SELECT state FROM job_executions WHERE id = ?")) {
            query.setObject(1, java.util.UUID.fromString(executionId));
            while (System.nanoTime() < deadline) {
                try (ResultSet result = query.executeQuery()) {
                    if (result.next() && result.getString(1).equals("SUCCEEDED")) {
                        return;
                    }
                }
                Thread.sleep(50);
            }
        }
        throw new AssertionError("The enabled worker did not commit the successful job state");
    }

    void awaitNoSessions(String applicationName, Duration timeout) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT count(*) FROM pg_stat_activity WHERE application_name = ?")) {
            query.setString(1, applicationName);
            while (System.nanoTime() < deadline) {
                try (ResultSet result = query.executeQuery()) {
                    if (result.next() && result.getInt(1) == 0) {
                        return;
                    }
                }
                Thread.sleep(50);
            }
        }
        throw new AssertionError("A child pool still had a PostgreSQL session after the shutdown barrier");
    }

    boolean databaseLogsContain(String value) {
        return database.getContainer().getLogs().contains(value);
    }

    @Override
    public void close() {
        Throwable failure = null;
        for (int index = children.size() - 1; index >= 0; index--) {
            try {
                children.get(index).close();
            } catch (RuntimeException | AssertionError closeFailure) {
                if (failure == null) {
                    failure = closeFailure;
                } else {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
        if (failure != null) {
            if (failure instanceof AssertionError assertionError) {
                throw assertionError;
            }
            throw (RuntimeException) failure;
        }
    }

    record CronStatus(boolean freshHeartbeat, int registeredJobs, String registeredDefinitions, String activeTimers) {}

    private Connection observerConnection() throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", database.username());
        properties.setProperty("password", database.password());
        properties.setProperty("ApplicationName", OBSERVER_APPLICATION_NAME);
        return DriverManager.getConnection(database.jdbcUrl(), properties);
    }

    private List<StatementObservation> statementObservations() {
        String serverLog = database.getContainer().getLogs();
        List<StatementObservation> observations = new ArrayList<>();
        String applicationName = null;
        StringBuilder statement = null;
        boolean collecting = false;

        for (String line : serverLog.split("\\R")) {
            String nextApplication = applicationName(line);
            if (nextApplication != null) {
                addStatementObservation(observations, applicationName, statement, collecting);
                applicationName = nextApplication;
                String body = statementBody(line);
                collecting = body != null;
                statement = collecting ? new StringBuilder(body) : null;
            } else if (collecting) {
                statement.append(' ').append(line.trim());
            }
        }
        addStatementObservation(observations, applicationName, statement, collecting);
        return List.copyOf(observations);
    }

    private static void addStatementObservation(
            List<StatementObservation> observations,
            String applicationName,
            StringBuilder statement,
            boolean collecting) {
        if (!collecting || applicationName == null) {
            return;
        }
        String sql = statement.toString();
        if (isWorkflowHeadRead(sql)) {
            observations.add(new StatementObservation(applicationName, "WORKFLOW_HEAD_READ"));
        } else if (isWorkflowClaimLookup(sql)) {
            observations.add(new StatementObservation(applicationName, "WORKFLOW_CLAIM_LOOKUP"));
        } else if (isWorkflowClaimUpdate(sql)) {
            observations.add(new StatementObservation(applicationName, "WORKFLOW_CLAIM_UPDATE"));
        } else if (isWorkflowIntakeSample(sql)) {
            observations.add(new StatementObservation(applicationName, "WORKFLOW_INTAKE_SAMPLE"));
        } else if (isWorkflowDefinitionWrite(sql)) {
            observations.add(new StatementObservation(applicationName, "WORKFLOW_DEFINITION_WRITE"));
        } else if (isClaimSelect(sql)) {
            observations.add(new StatementObservation(applicationName, "CLAIM_SELECT"));
        } else if (isCronScheduleRead(sql)) {
            observations.add(new StatementObservation(applicationName, "CRON_SCHEDULE_READ"));
        } else if (isCronExecutionInsert(sql)) {
            observations.add(new StatementObservation(applicationName, "CRON_EXECUTION_INSERT"));
            if (isPlainExecutionInsert(sql)) {
                observations.add(new StatementObservation(applicationName, "PLAIN_EXECUTION_INSERT"));
            }
        } else if (isCronOwnerReservation(sql)) {
            observations.add(new StatementObservation(applicationName, "CRON_OWNER_RESERVATION"));
        } else if (isOutboxClaim(sql)) {
            observations.add(new StatementObservation(applicationName, "OUTBOX_CLAIM"));
        } else if (isOutboxReclaim(sql)) {
            observations.add(new StatementObservation(applicationName, "OUTBOX_RECLAIM"));
        } else if (isJobRecoveryMark(sql)) {
            observations.add(new StatementObservation(applicationName, "JOB_RECOVERY_MARK"));
        } else if (isOutboxListen(sql)) {
            observations.add(new StatementObservation(applicationName, "OUTBOX_LISTEN"));
        } else {
            String barrierId = shutdownBarrierId(sql);
            if (barrierId != null) {
                observations.add(new StatementObservation(applicationName, "SHUTDOWN_BARRIER|" + barrierId));
            }
        }
    }

    private static String applicationName(String line) {
        int marker = line.indexOf(" app=");
        if (marker < 0) {
            return null;
        }
        int start = marker + " app=".length();
        int end = line.indexOf(' ', start);
        return end < 0 ? line.substring(start) : line.substring(start, end);
    }

    private static String statementBody(String line) {
        int statement = line.indexOf("statement: ");
        if (statement >= 0) {
            return line.substring(statement + "statement: ".length());
        }
        int execute = line.indexOf("execute ");
        if (execute >= 0) {
            int colon = line.indexOf(':', execute);
            if (colon >= 0) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    private static boolean isWorkflowHeadRead(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("select c.id, c.workflow_id, c.kind, i.definition_scope_key")
                && normalized.contains(" from (select c.* from " + WORKFLOW_COMMANDS + " c where c.state in (");
    }

    private static boolean isWorkflowClaimLookup(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("select c.state, c.attempts, c.kind, i.status as instance_status")
                && normalized.contains(" from " + WORKFLOW_COMMANDS + " c join " + WORKFLOW_INSTANCES + " i")
                && normalized.contains("where c.id = $1")
                && normalized.endsWith("for update of c");
    }

    private static boolean isWorkflowClaimUpdate(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith(
                "update " + WORKFLOW_COMMANDS + " set state = 'claimed', attempts = attempts + 1,");
    }

    private static boolean isWorkflowIntakeSample(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("select count(*) from (select 1 from " + WORKFLOW_COMMANDS
                + " c where c.state in ('pending','deferred') and c.available_at <= now()");
    }

    private static boolean isWorkflowDefinitionWrite(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return (normalized.startsWith("insert into " + WORKFLOW_DEFINITIONS)
                || normalized.startsWith("update " + WORKFLOW_DEFINITIONS)
                || normalized.startsWith("delete from " + WORKFLOW_DEFINITIONS)
                || normalized.startsWith("insert into " + WORKFLOW_ACTIVATIONS)
                || normalized.startsWith("update " + WORKFLOW_ACTIVATIONS)
                || normalized.startsWith("delete from " + WORKFLOW_ACTIVATIONS));
    }

    private static boolean isClaimSelect(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("select ")
                && normalized.contains(" from " + JOB_EXECUTIONS + " ")
                && normalized.contains(" where queue = $1 and state = 'enqueued' and scheduled_at <= now()");
    }

    private static boolean isCronScheduleRead(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("select ")
                && normalized.contains(" from " + JOB_SCHEDULES + " where \"job_id\" = $1");
    }

    private static boolean isCronExecutionInsert(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.contains("insert into " + JOB_EXECUTIONS + " ");
    }

    private static boolean isPlainExecutionInsert(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("insert into " + JOB_EXECUTIONS + " ")
                && !normalized.contains("on conflict (job_id, scheduled_at)");
    }

    private static boolean isCronOwnerReservation(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.contains("insert into " + CRON_OWNERS + " ");
    }

    private static boolean isOutboxClaim(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("with eligible as (")
                && normalized.contains("select o.id from " + OUTBOX + " o")
                && normalized.contains("update " + OUTBOX + " ")
                && normalized.contains("set state = 'processing'")
                && normalized.contains("returning outbox.*");
    }

    private static boolean isOutboxReclaim(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("update " + OUTBOX
                        + " set state = 'pending', claimed_at = null, claimed_by = null, claim_token = null")
                && normalized.contains("where state = 'processing'");
    }

    private static boolean isJobRecoveryMark(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("update " + JOB_EXECUTIONS + " set state = $2")
                && normalized.contains("where id = $1 and state = 'processing' and locked_by = $6 and attempt = $7");
    }

    private static boolean isOutboxListen(String sql) {
        String normalized =
                WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
        return normalized.equals("listen transactional_outbox_channel")
                || normalized.equals("listen transactional_outbox_channel;");
    }

    private static String shutdownBarrierId(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        String prefix = "select 'durable-shutdown-barrier-";
        if (normalized.startsWith(prefix) && normalized.endsWith("'")) {
            return normalized.substring("select '".length(), normalized.length() - 1);
        }
        return null;
    }

    private record StatementObservation(String applicationName, String operation) {}

    static final class Child implements AutoCloseable {
        private final String applicationName;
        private final Process process;
        private final BufferedWriter input;
        private final Thread outputReader;
        private final BlockingQueue<String> pendingLines = new LinkedBlockingQueue<>();
        private final BlockingQueue<String> deferredLines = new LinkedBlockingQueue<>();
        private final List<String> transcript = new CopyOnWriteArrayList<>();
        private volatile long cronReleaseAtMs;
        private String statusLine;

        private Child(String applicationName, Process process, BufferedWriter input) {
            this.applicationName = applicationName;
            this.process = process;
            this.input = input;
            this.outputReader = Thread.ofVirtual()
                    .name("durable-child-output-" + process.pid())
                    .start(this::readOutput);
        }

        String statusLine() {
            return statusLine;
        }

        long pid() {
            return Long.parseLong(statusLine.split("\\|", -1)[2]);
        }

        String nodeId() {
            return statusLine.split("\\|", -1)[3];
        }

        String applicationName() {
            return applicationName;
        }

        List<String> transcript() {
            return List.copyOf(transcript);
        }

        List<String> deployments() {
            String descriptors = statusLine.split("\\|", -1)[4];
            if (descriptors.isEmpty()) {
                return List.of();
            }
            return List.of(descriptors.split(","));
        }

        boolean hasDefaultSupplierEvidence() {
            String[] fields = statusLine.split("\\|", -1);
            return fields.length > 5 && fields[5].equals("DEFAULTS_OK");
        }

        boolean hasRelayDefaultsEvidence() {
            String[] fields = statusLine.split("\\|", -1);
            return fields.length > 6 && fields[6].equals("RELAY_DEFAULTS_OK");
        }

        CronStatus cronStatus() throws IOException, InterruptedException {
            send("CRON_STATUS");
            String line = awaitLine(value -> value.startsWith("CRON_STATUS|"), STARTUP_TIMEOUT);
            String[] fields = line.split("\\|", -1);
            return new CronStatus(Boolean.parseBoolean(fields[1]), Integer.parseInt(fields[2]), fields[3], fields[4]);
        }

        void awaitFreshHeartbeat(Duration timeout) throws IOException, InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                if (cronStatus().freshHeartbeat()) {
                    return;
                }
                Thread.sleep(100);
            }
            throw new AssertionError("The child coordinator never confirmed a fresh heartbeat");
        }

        void awaitHeldCronTimer(Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                if (transcript.stream().anyMatch(line -> line.startsWith("CRON_TIMER_HELD|"))) {
                    return;
                }
                Thread.sleep(25);
            }
            throw new AssertionError("The real cron timer was not held before the release barrier");
        }

        void releaseCronTimers() throws IOException, InterruptedException {
            send("CRON_RELEASE");
            String line = awaitLine(value -> value.startsWith("CRON_RELEASED|"), STARTUP_TIMEOUT);
            String[] fields = line.split("\\|", -1);
            if (Integer.parseInt(fields[1]) < 1) {
                throw new AssertionError("The forwarding timer spy did not hold a real cron timer callback");
            }
            cronReleaseAtMs = Long.parseLong(fields[2]);
        }

        String cronStoppingSnapshot() throws IOException, InterruptedException {
            send("CRON_STOPPING");
            return awaitLine(value -> value.startsWith("CRON_STOPPING|"), STARTUP_TIMEOUT)
                    .substring("CRON_STOPPING|".length());
        }

        List<String> cronEffects(String jobId) {
            String prefix = "CRON_EFFECT|" + jobId + "|";
            return transcript.stream()
                    .filter(line -> line.startsWith(prefix))
                    .map(line -> line.substring(prefix.length()))
                    .toList();
        }

        List<String> cronCompletions(String jobId) {
            String prefix = "CRON_COMPLETE|" + jobId + "|";
            return transcript.stream()
                    .filter(line -> line.startsWith(prefix))
                    .map(line -> line.substring(prefix.length()))
                    .toList();
        }

        void awaitCronEffects(String jobId, int expected, Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                if (cronEffects(jobId).size() >= expected) {
                    return;
                }
                Thread.sleep(50);
            }
            throw new AssertionError("The cron target did not complete the expected number of effects");
        }

        boolean hasCronTimer(String jobId) throws IOException, InterruptedException {
            return java.util.Arrays.stream(cronStatus().activeTimers().split(","))
                    .anyMatch(timer -> timer.startsWith(jobId + "="));
        }

        boolean timerFiredAt(String jobId, java.time.Instant scheduledAt) {
            return timerEvents(jobId, scheduledAt, "CRON_TIMER_FIRED|").stream()
                    .findAny()
                    .isPresent();
        }

        boolean timerRearmedAt(String jobId, java.time.Instant scheduledAt, boolean beforeEffect) {
            List<String> lines = transcript;
            for (TimerEvent fired : timerEvents(jobId, scheduledAt, "CRON_TIMER_FIRED|")) {
                for (int index = 0; index < lines.size(); index++) {
                    String[] fields = lines.get(index).split("\\|", -1);
                    if (fields.length < 4
                            || !fields[0].equals("CRON_TIMER_RETURNED")
                            || !fields[1].equals(fired.id())) {
                        continue;
                    }
                    if (!hasReplacementTimer(fields[3], jobId, fired.id())) {
                        continue;
                    }
                    if (!beforeEffect) {
                        return true;
                    }
                    int effectIndex = indexOfPrefix(lines, "CRON_EFFECT|" + jobId + "|" + scheduledAt);
                    if (effectIndex >= 0 && index < effectIndex) {
                        return true;
                    }
                }
            }
            return false;
        }

        private List<TimerEvent> timerEvents(String jobId, java.time.Instant scheduledAt, String marker) {
            List<TimerEvent> events = new ArrayList<>();
            for (String line : transcript) {
                String[] fields = line.split("\\|", -1);
                if (fields.length < 4 || !fields[0].equals(marker.substring(0, marker.length() - 1))) {
                    continue;
                }
                long id = Long.parseLong(fields[1]);
                long firedAtMs = Long.parseLong(fields[2]);
                if (!hasTimer(fields[3], jobId, id)) {
                    continue;
                }
                if (scheduledAt.getEpochSecond() * 1_000L <= cronReleaseAtMs) {
                    continue;
                }
                if (firedAtMs / 1_000L == scheduledAt.getEpochSecond()) {
                    events.add(new TimerEvent(Long.toString(id)));
                }
            }
            return events;
        }

        private static boolean hasTimer(String snapshot, String jobId, long id) {
            return java.util.Arrays.stream(snapshot.split(",")).anyMatch(timer -> timer.equals(jobId + "=" + id));
        }

        private static boolean hasReplacementTimer(String snapshot, String jobId, String previousId) {
            return java.util.Arrays.stream(snapshot.split(","))
                    .anyMatch(timer -> timer.startsWith(jobId + "=") && !timer.equals(jobId + "=" + previousId));
        }

        private static int indexOfPrefix(List<String> lines, String prefix) {
            for (int index = 0; index < lines.size(); index++) {
                if (lines.get(index).startsWith(prefix)) {
                    return index;
                }
            }
            return -1;
        }

        private record TimerEvent(String id) {}

        String publishPending(String aggregateId, String destination, String scopeKey)
                throws IOException, InterruptedException {
            send("PUBLISH_PENDING|" + aggregateId + "|" + destination + "|" + scopeKey);
            String result = awaitLine(
                    line -> line.startsWith("PUBLISH_PENDING|" + aggregateId + "|")
                            || line.startsWith("PUBLISH_FAILED|" + aggregateId),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("PUBLISH_PENDING|")) {
                throw new AssertionError("The API child did not stage the transactional outbox entry");
            }
            return result.split("\\|", -1)[2];
        }

        String rollbackPublish(String aggregateId) throws IOException, InterruptedException {
            send("ROLLBACK|" + aggregateId);
            String result = awaitLine(
                    line -> line.startsWith("PUBLISH_ROLLED_BACK|" + aggregateId)
                            || line.startsWith("PUBLISH_FAILED|" + aggregateId),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("PUBLISH_ROLLED_BACK|")) {
                throw new AssertionError("The API child did not roll back the staged outbox transaction");
            }
            return result;
        }

        String recordPending(String aggregateId, String destination, String scopeKey, String definitionId)
                throws IOException, InterruptedException {
            send("RECORD_PENDING|" + aggregateId + "|" + destination + "|" + scopeKey + "|" + definitionId);
            String result = awaitLine(
                    line -> line.startsWith("RECORD_PENDING|" + aggregateId + "|")
                            || line.startsWith("RECORD_FAILED|" + aggregateId),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("RECORD_PENDING|")) {
                throw new AssertionError("The API child did not stage the workflow, delayed, business and outbox rows");
            }
            return result;
        }

        String rollbackRecord(String aggregateId) throws IOException, InterruptedException {
            send("ROLLBACK|" + aggregateId);
            String result = awaitLine(
                    line -> line.startsWith("RECORD_ROLLED_BACK|" + aggregateId)
                            || line.startsWith("RECORD_FAILED|" + aggregateId),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("RECORD_ROLLED_BACK|")) {
                throw new AssertionError("The API child did not roll back the staged workflow transaction");
            }
            return result;
        }

        void commitRecord(String aggregateId) throws IOException, InterruptedException {
            send("COMMIT|" + aggregateId);
            String result = awaitLine(
                    line -> line.startsWith("RECORD_COMMITTED|" + aggregateId + "|")
                            || line.startsWith("RECORD_FAILED|" + aggregateId),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("RECORD_COMMITTED|")) {
                throw new AssertionError("The API child did not commit the staged workflow transaction");
            }
        }

        String startWorkflow(String definitionId, String idempotencyKey, String scopeKey, String orderId)
                throws IOException, InterruptedException {
            send("WORKFLOW_START|" + definitionId + "|" + idempotencyKey + "|" + scopeKey + "|" + orderId);
            String result = awaitLine(
                    line -> line.startsWith("WORKFLOW_STARTED|" + definitionId + "|")
                            || line.startsWith("WORKFLOW_START_FAILED|" + definitionId),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("WORKFLOW_STARTED|")) {
                throw new AssertionError("The API child did not record the workflow control");
            }
            return result.substring(result.lastIndexOf('|') + 1);
        }

        void signalWorkflow(String workflowId, String reservationId) throws IOException, InterruptedException {
            String dedupKey = "signal-" + reservationId;
            send("WORKFLOW_SIGNAL|" + workflowId + "|" + reservationId + "|" + dedupKey);
            String result = awaitLine(
                    line -> line.equals("WORKFLOW_SIGNALLED|" + workflowId)
                            || line.startsWith("WORKFLOW_SIGNAL_FAILED|" + workflowId + "|"),
                    STARTUP_TIMEOUT);
            if (!result.equals("WORKFLOW_SIGNALLED|" + workflowId)) {
                throw new AssertionError("The API child did not record the workflow signal");
            }
        }

        void publishPair(
                String firstAggregateId,
                String secondAggregateId,
                String destination,
                String scopeKey,
                Integer firstMaxAttempts,
                Integer secondMaxAttempts)
                throws IOException, InterruptedException {
            send("PUBLISH_PAIR|" + firstAggregateId + "|" + secondAggregateId + "|" + destination + "|" + scopeKey
                    + "|" + (firstMaxAttempts == null ? "-" : firstMaxAttempts) + "|"
                    + (secondMaxAttempts == null ? "-" : secondMaxAttempts));
            String first = awaitLine(
                    line -> line.startsWith("PUBLISH_COMMITTED|" + firstAggregateId + "|")
                            || line.startsWith("PUBLISH_FAILED|" + firstAggregateId),
                    STARTUP_TIMEOUT);
            String second = awaitLine(
                    line -> line.startsWith("PUBLISH_COMMITTED|" + secondAggregateId + "|")
                            || line.startsWith("PUBLISH_FAILED|" + secondAggregateId),
                    STARTUP_TIMEOUT);
            if (!first.startsWith("PUBLISH_COMMITTED|") || !second.startsWith("PUBLISH_COMMITTED|")) {
                throw new AssertionError("The API child did not commit both entries in one transaction");
            }
        }

        String publish(String aggregateId, String destination, String scopeKey, Integer maxAttempts)
                throws IOException, InterruptedException {
            send("PUBLISH|" + aggregateId + "|" + destination + "|" + scopeKey + "|"
                    + (maxAttempts == null ? "-" : maxAttempts));
            String result = awaitLine(
                    line -> line.startsWith("PUBLISH_COMMITTED|" + aggregateId + "|")
                            || line.startsWith("PUBLISH_FAILED|" + aggregateId),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("PUBLISH_COMMITTED|")) {
                throw new AssertionError("The API child did not commit the transactional outbox entry");
            }
            return result.split("\\|", -1)[2];
        }

        void commitPublish(String aggregateId) throws IOException, InterruptedException {
            send("COMMIT|" + aggregateId);
            String result = awaitLine(
                    line -> line.startsWith("PUBLISH_COMMITTED|" + aggregateId + "|")
                            || line.startsWith("PUBLISH_FAILED|" + aggregateId),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("PUBLISH_COMMITTED|")) {
                throw new AssertionError("The API child did not commit the staged business and outbox rows");
            }
        }

        void assertReceipt(String aggregateId) throws IOException, InterruptedException {
            assertReceiptState(aggregateId, true);
        }

        void assertNoReceipt(String aggregateId) throws IOException, InterruptedException {
            assertReceiptState(aggregateId, false);
        }

        private void assertReceiptState(String aggregateId, boolean expected) throws IOException, InterruptedException {
            send("CHECK_RECEIPT|" + aggregateId);
            String result = awaitLine(line -> line.startsWith("RECEIPT|" + aggregateId + "|"), STARTUP_TIMEOUT);
            if (!result.equals("RECEIPT|" + aggregateId + "|" + expected)) {
                throw new AssertionError("The child's real service handler receipt did not match the node attribution");
            }
        }

        String enqueue(String receiptId, String queue) throws IOException, InterruptedException {
            return enqueue(receiptId, queue, 1, "default");
        }

        String enqueue(String receiptId, String queue, int maxAttempts, String scopeKey)
                throws IOException, InterruptedException {
            send("ENQUEUE|" + receiptId + "|" + queue + "|" + maxAttempts + "|" + scopeKey);
            String result = awaitLine(
                    line -> line.startsWith("ENQUEUED|" + receiptId + "|") || line.startsWith("COMMAND_FAILED|"),
                    STARTUP_TIMEOUT);
            if (!result.startsWith("ENQUEUED|")) {
                throw new AssertionError("The API child did not commit the delayed job");
            }
            return result.split("\\|", -1)[2];
        }

        void awaitReceipt(String receiptId, Duration timeout) throws InterruptedException {
            awaitReceipts(List.of(receiptId), timeout);
        }

        void awaitReceipts(List<String> receiptIds, Duration timeout) throws InterruptedException {
            Set<String> remaining = new HashSet<>(receiptIds);
            List<String> deferred = new ArrayList<>();
            long deadline = System.nanoTime() + timeout.toNanos();
            try {
                while (!remaining.isEmpty() && System.nanoTime() < deadline) {
                    String line = pollLine(deadline);
                    if (line == null) {
                        break;
                    }
                    if (line.startsWith("RECEIVED|")) {
                        String receiptId = line.substring("RECEIVED|".length());
                        if (!remaining.remove(receiptId)) {
                            deferred.add(line);
                        }
                    } else if (line.startsWith("PROCESS_FAILED|") || line.startsWith("CLEANUP_FAILED")) {
                        throw new AssertionError("The worker process failed before it delivered every receipt");
                    } else {
                        deferred.add(line);
                    }
                }
            } finally {
                deferredLines.addAll(deferred);
            }
            if (!remaining.isEmpty()) {
                throw new AssertionError("The enabled worker did not report every synthetic receipt");
            }
        }

        boolean outputContains(String value) {
            return transcript.stream().anyMatch(line -> line.contains(value));
        }

        String awaitMarker(String prefix, Duration timeout) throws InterruptedException {
            return awaitLine(line -> line.startsWith(prefix), timeout);
        }

        List<String> markers(String prefix) {
            return transcript.stream().filter(line -> line.startsWith(prefix)).toList();
        }

        void releaseJob(String receiptId) throws IOException, InterruptedException {
            send("JOB_RELEASE|" + receiptId);
            String line = awaitLine(value -> value.startsWith("JOB_RELEASED|" + receiptId + "|"), STARTUP_TIMEOUT);
            if (!line.endsWith("|true")) {
                throw new AssertionError("The held delayed handler was not released");
            }
        }

        void releaseBilling(String id) throws IOException, InterruptedException {
            send("BILLING_RELEASE|" + id);
            String line = awaitLine(value -> value.startsWith("BILLING_RELEASED|" + id + "|"), STARTUP_TIMEOUT);
            if (!line.endsWith("|true")) {
                throw new AssertionError("The held billing handler was not released");
            }
        }

        boolean markDeadLetter(long entryId, String claimedBy, UUID token) throws IOException, InterruptedException {
            send("MARK_DEAD_LETTER|" + entryId + "|" + claimedBy + "|" + token);
            String line = awaitLine(value -> value.startsWith("DEAD_LETTER_RESULT|" + entryId + "|"), STARTUP_TIMEOUT);
            return Boolean.parseBoolean(line.substring(line.lastIndexOf('|') + 1));
        }

        void killForcibly() throws InterruptedException {
            if (!process.isAlive()) {
                return;
            }
            process.destroyForcibly();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                throw new AssertionError("The child process survived bounded forced termination");
            }
            outputReader.join(1_000);
        }

        void awaitExit(Duration timeout) throws InterruptedException {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                terminate();
                throw new AssertionError("The rejected child did not exit after startup failure");
            }
            outputReader.join(1_000);
            if (process.exitValue() != 0) {
                throw new AssertionError("The rejected child exited unexpectedly");
            }
        }

        private String awaitLine(Predicate<String> predicate, Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            List<String> deferred = new ArrayList<>();
            try {
                while (System.nanoTime() < deadline) {
                    String line = pollLine(deadline);
                    if (line == null) {
                        break;
                    }
                    if (predicate.test(line)) {
                        return line;
                    }
                    deferred.add(line);
                }
                throw new AssertionError("Child process did not emit the expected operation marker");
            } finally {
                deferredLines.addAll(deferred);
            }
        }

        private String pollLine(long deadline) throws InterruptedException {
            String deferred = deferredLines.poll();
            if (deferred != null) {
                return deferred;
            }
            return pendingLines.poll(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        }

        private void send(String command) throws IOException {
            input.write(command);
            input.newLine();
            input.flush();
        }

        private void readOutput() {
            try (BufferedReader output =
                    new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = output.readLine()) != null) {
                    transcript.add(line);
                    pendingLines.add(line);
                }
            } catch (IOException ignored) {
                transcript.add("OUTPUT_READ_FAILED");
            }
        }

        @Override
        public void close() {
            if (!process.isAlive()) {
                return;
            }
            try {
                if (statusLine != null && statusLine.startsWith("READY|")) {
                    if (transcript.stream().anyMatch(line -> line.startsWith("CRON_READY|"))) {
                        cronStoppingSnapshot();
                    }
                    send("STOP");
                    String stopped =
                            awaitLine(line -> line.equals("STOPPED") || line.equals("CLEANUP_FAILED"), STOP_TIMEOUT);
                    if (!stopped.equals("STOPPED")) {
                        terminate();
                        throw new IllegalStateException("The child reported a cleanup failure");
                    }
                }
                if (!process.waitFor(STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                    terminate();
                    throw new IllegalStateException("The child process did not stop within its bound");
                }
                if (process.exitValue() != 0) {
                    throw new IllegalStateException("The child process exited unexpectedly");
                }
                outputReader.join(1_000);
            } catch (IOException | InterruptedException failure) {
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                terminate();
                throw new IllegalStateException("Could not stop the child process cleanly");
            } catch (RuntimeException | AssertionError failure) {
                terminate();
                throw failure;
            }
        }

        private void terminate() {
            process.destroy();
            try {
                if (!process.waitFor(1, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(3, TimeUnit.SECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }
}
