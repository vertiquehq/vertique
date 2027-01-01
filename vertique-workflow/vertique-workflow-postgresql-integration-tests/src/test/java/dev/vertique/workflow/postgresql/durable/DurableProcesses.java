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
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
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
    private static final String OBSERVER_APPLICATION_NAME = "durable-test-observer";

    private final PostgresContainer database;
    private final List<Child> children = new ArrayList<>();

    DurableProcesses(PostgresContainer database) {
        this.database = database;
    }

    Child start(String mode, String applicationName, JsonObject config, boolean assertDefaultSupplier)
            throws IOException, InterruptedException {
        return startInternal(mode, applicationName, config, assertDefaultSupplier, null, null);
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
                mode, applicationName, config, false, destination, assertRelayDefaults ? expectedMaxAttempts : null);
    }

    private Child startInternal(
            String mode,
            String applicationName,
            JsonObject config,
            boolean assertDefaultSupplier,
            String destination,
            Integer expectedMaxAttempts)
            throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath, DurableNode.class.getName());
        builder.redirectErrorStream(true);
        var environment = builder.environment();
        environment.put("DURABLE_MODE", mode);
        environment.put("DURABLE_APPLICATION_NAME", applicationName);
        environment.put("DURABLE_CONFIG", config.encode());
        environment.put("DURABLE_DB_HOST", database.toPoolConfig().host());
        environment.put(
                "DURABLE_DB_PORT", Integer.toString(database.toPoolConfig().port()));
        environment.put("DURABLE_DB_NAME", database.toPoolConfig().database());
        environment.put("DURABLE_DB_USER", database.toPoolConfig().user());
        environment.put("DURABLE_DB_PASSWORD", database.toPoolConfig().password());
        environment.put("DURABLE_ASSERT_DEFAULTS", Boolean.toString(assertDefaultSupplier));
        if (destination != null) {
            environment.put("DURABLE_RELAY_GRAPH", "true");
            environment.put("DURABLE_DESTINATION", destination);
            environment.put("DURABLE_ASSERT_RELAY_DEFAULTS", Boolean.toString(expectedMaxAttempts != null));
            if (expectedMaxAttempts != null) {
                environment.put("DURABLE_EXPECT_RELAY_MAX_ATTEMPTS", Integer.toString(expectedMaxAttempts));
            }
        }

        Child child = new Child(applicationName, builder.start());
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

    void awaitOutboxClaimCount(String applicationName, long expected, Duration timeout) throws InterruptedException {
        awaitOperationCount(applicationName, "OUTBOX_CLAIM", expected, timeout);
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
                PreparedStatement query =
                        connection.prepareStatement("SELECT state, max_attempts, destination, scope_key FROM " + OUTBOX
                                + " WHERE aggregate_id = ?")) {
            query.setString(1, aggregateId);
            try (ResultSet result = query.executeQuery()) {
                if (!result.next()) {
                    return null;
                }
                return new OutboxSnapshot(
                        result.getString("state"),
                        result.getInt("max_attempts"),
                        result.getString("destination"),
                        result.getString("scope_key"));
            }
        }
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

    record OutboxSnapshot(String state, int maxAttempts, String destination, String scopeKey) {}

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
        if (isClaimSelect(sql)) {
            observations.add(new StatementObservation(applicationName, "CLAIM_SELECT"));
        } else if (isOutboxClaim(sql)) {
            observations.add(new StatementObservation(applicationName, "OUTBOX_CLAIM"));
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

    private static boolean isClaimSelect(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("select ")
                && normalized.contains(" from " + JOB_EXECUTIONS + " ")
                && normalized.contains(" where queue = $1 and state = 'enqueued' and scheduled_at <= now()");
    }

    private static boolean isOutboxClaim(String sql) {
        String normalized = WHITESPACE.matcher(sql.toLowerCase(Locale.ROOT)).replaceAll(" ");
        return normalized.startsWith("with eligible as (")
                && normalized.contains("select o.id from " + OUTBOX + " o")
                && normalized.contains("update " + OUTBOX + " ")
                && normalized.contains("set state = 'processing'")
                && normalized.contains("returning outbox.*");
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
        private String statusLine;

        private Child(String applicationName, Process process) {
            this.applicationName = applicationName;
            this.process = process;
            this.input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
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
            send("ENQUEUE|" + receiptId + "|" + queue);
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
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!remaining.isEmpty() && System.nanoTime() < deadline) {
                String line = pollLine(deadline);
                if (line == null) {
                    break;
                }
                if (line.startsWith("RECEIVED|")) {
                    remaining.remove(line.substring("RECEIVED|".length()));
                } else if (line.startsWith("PROCESS_FAILED|") || line.startsWith("CLEANUP_FAILED")) {
                    throw new AssertionError("The worker process failed before it delivered every receipt");
                }
            }
            if (!remaining.isEmpty()) {
                throw new AssertionError("The enabled worker did not report every synthetic receipt");
            }
        }

        boolean outputContains(String value) {
            return transcript.stream().anyMatch(line -> line.contains(value));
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
