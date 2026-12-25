// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.AdmissionRig.await;

import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.workflow.engine.executor.WorkflowExecutor;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.executor.PgWorkflowCommandRepository;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * One node of the recovery proofs: a real application graph of {@link RecoveryGraph} over the shared database, with
 * its executor and its relay running, one connection pool, and readers for the rows a visit writes.
 *
 * <p>The relay takes the batch size the node is built with, so that one slot makes every claim visible. The lease is
 * longer than any proof and the retry delay is an hour, so that only an explicit recovery or pull-forward brings a
 * row back. The node's database sessions carry an application name of their own, so that its listener can be told
 * from every other session. The scheduled stale-lease recovery, expiry sweep and cleanup are off; a proof calls the
 * repository's own operations when it needs them.
 *
 * <p>Nothing here sleeps for a fixed time. A test waits on a database predicate. Closing a node stops it and closes
 * its pool; it never touches the data.
 */
final class RecoveryNode implements AutoCloseable {

    /** The channel the relay listens on for announcements of new outbox rows. */
    static final String CHANNEL = "transactional_outbox_channel";

    final Pool pool;
    final RecoveryGraph.ComponentGraph graph;

    private final PgWorkflowCommandRepository commands;
    private final String applicationName = "recovery-" + UUID.randomUUID();
    private final VertiqueApplicationHandle<?> application;
    private final List<AutoCloseable> open = new ArrayList<>();
    private boolean executorRunning = true;
    private boolean relayRunning = true;
    private boolean closed;

    /**
     * Starts a node.
     *
     * @param batchSize     the claims the relay takes at once, which is its capacity
     * @param lockTimeoutMs the wait for the instance execution lock and, from it, for the row lock of a check
     */
    RecoveryNode(Vertx vertx, PostgresContainer db, int batchSize, long lockTimeoutMs) {
        this(vertx, db, batchSize, lockTimeoutMs, RecoveryGraph.Variant.none());
    }

    /**
     * Starts a node that also has what a proof adds: more definitions and their migrations.
     *
     * @param variant the additions of this node
     */
    RecoveryNode(Vertx vertx, PostgresContainer db, int batchSize, long lockTimeoutMs, RecoveryGraph.Variant variant) {
        PgConnectOptions options = AdmissionRig.options(db);
        options.addProperty("application_name", applicationName);
        this.pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
        RecoveryGraph.ComponentGraph built;
        VertiqueApplicationHandle<?> started = null;
        try {
            built = DaggerRecoveryGraph_ComponentGraph.builder()
                    .vertxModule(new VertxModule(vertx, config(batchSize, lockTimeoutMs)))
                    .variants(new RecoveryGraph.VariantModule(variant))
                    .infrastructure(new RelayGraph.Infrastructure(pool, options))
                    .build();
            started = await(RelayGraph.start(vertx, built));
        } catch (RuntimeException | Error failure) {
            try {
                if (started != null) await(started.shutdown());
            } catch (RuntimeException | Error suppressed) {
                failure.addSuppressed(suppressed);
            }
            try {
                await(pool.close());
            } catch (RuntimeException | Error suppressed) {
                failure.addSuppressed(suppressed);
            }
            throw failure;
        }
        this.graph = built;
        this.application = started;
        this.commands = new PgWorkflowCommandRepository(pool, new PgDbExceptionMapper());
    }

    private static JsonObject config(int batchSize, long lockTimeoutMs) {
        JsonObject config = RelayGraph.config(null);
        config.getJsonObject("workflow").getJsonObject("executor").put("enabled", true);
        config.getJsonObject("inboxOutbox")
                .getJsonObject("relay")
                .put("instances", 1)
                .put("batchSize", batchSize)
                .put("leaseTimeoutMs", 600_000L)
                .put("backoffBaseDelayMs", 3_600_000L)
                .put("backoffMaxDelayMs", 3_600_000L);
        config.getJsonObject("workflow").put("recording", new JsonObject().put("lockTimeoutMs", lockTimeoutMs));
        config.put("services", new JsonObject().put("sendTimeoutMs", 10_000L));
        // The proofs run lease recovery and the expiry sweep themselves, and no scheduled cleanup may remove a row,
        // so that no scheduled pass can settle or delete a row before the proof has looked at it.
        config.put(
                "cron",
                new JsonObject()
                        .put(
                                "jobs",
                                new JsonObject()
                                        .put("outbox-stale-lease-recovery", new JsonObject().put("enabled", false))
                                        .put("outbox-cleanup", new JsonObject().put("enabled", false))));
        return config;
    }

    // --- Controls ---

    /** The parcel service of this node, the real target of its relay. */
    DeadlineHandoffGraph.ParcelService service() {
        return graph.parcelService();
    }

    /** The reducers of this node's definitions and what they ran. */
    RecoveryGraph.Reducers reducers() {
        return graph.reducers();
    }

    /** Takes the executor down. It does nothing when the executor is not running. */
    void pauseExecutor() {
        if (!executorRunning) return;
        await(graph.deployer().undeploy(WorkflowExecutor.DEPLOYMENT_NAME));
        executorRunning = false;
    }

    /** Deploys the executor again. It does nothing when the executor is running. */
    void resumeExecutor() {
        if (executorRunning) return;
        await(graph.deployer().deploy(graph.executor().deployment()));
        executorRunning = true;
    }

    /** Takes the relay down, as a stop does. It does nothing when the relay is not running. */
    void pauseRelay() {
        if (!relayRunning) return;
        await(graph.deployer().undeploy(AdmissionRig.RELAY));
        relayRunning = false;
    }

    /** Deploys the relay again. It does nothing when the relay is running. */
    void resumeRelay() {
        if (relayRunning) return;
        VerticleDeployment relay = graph.deployments().stream()
                .filter(deployment -> AdmissionRig.RELAY.equals(deployment.name()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("The graph contributes no relay deployment"));
        await(graph.deployer().deploy(relay));
        relayRunning = true;
    }

    // --- Starting and driving ---

    /**
     * Starts one visit in its own transaction.
     *
     * @param definition the definition to run
     * @param reference  the label of the visit
     * @param cutoff     the cutoff D, or {@code null} for a call with no cutoff
     */
    WorkflowInstanceId start(String definition, String reference, Instant cutoff) {
        RecoveryGraph.Start start = new RecoveryGraph.Start(reference, cutoff == null ? "missing" : cutoff.toString());
        StartCommand command = new StartCommand(
                definition, RecoveryGraph.Contract.class.getName(), start, reference, null, null, null, null, null);
        return await(pool.withTransaction(tx -> graph.transactionalOperations().start(command, tx)));
    }

    /**
     * Starts one visit of an explicit version of the definition, in its own transaction.
     *
     * @param definition the definition to run
     * @param version    the version the visit is pinned to
     * @param reference  the label of the visit
     * @param cutoff     the cutoff D, or {@code null} for a call with no cutoff
     */
    WorkflowInstanceId startVersion(String definition, long version, String reference, Instant cutoff) {
        RecoveryGraph.Start start = new RecoveryGraph.Start(reference, cutoff == null ? "missing" : cutoff.toString());
        StartCommand command = new StartCommand(
                definition, RecoveryGraph.Contract.class.getName(), start, reference, null, null, version, null, null);
        return await(pool.withTransaction(tx -> graph.transactionalOperations().start(command, tx)));
    }

    /** Records the migration of an instance to a version of its definition, as an operator does. */
    void migrate(WorkflowInstanceId id, long version) {
        await(pool.withTransaction(tx -> graph.transactionalOperations().migrate(id, version, tx)));
    }

    /** Records a retry of a failed instance, as an operator does. */
    void retry(WorkflowInstanceId id) {
        await(pool.withTransaction(tx -> graph.transactionalOperations().retry(id, tx)));
    }

    /** Records the cancellation of an instance. */
    void cancel(WorkflowInstanceId id) {
        await(pool.withTransaction(tx -> graph.transactionalOperations().cancel(id, "recovery proof", tx)));
    }

    /** Makes a pending row due now, as an operator who shortens a retry delay would. */
    void makeAvailableNow(long entryId) {
        exec("UPDATE outbox SET available_at = NOW() WHERE id = $1 AND state = 'PENDING'", entryId);
    }

    // --- Reading ---

    /** Runs a query with {@code $1} arguments, or none, and returns every row. */
    List<Row> rows(String sql, Object... args) {
        List<Row> result = new ArrayList<>();
        var rows = args.length == 0
                ? await(pool.query(sql).execute())
                : await(pool.preparedQuery(sql).execute(Tuple.tuple(Arrays.asList(args))));
        rows.forEach(result::add);
        return result;
    }

    /** Runs a statement with {@code $1} arguments, or none, and ignores its result. */
    void exec(String sql, Object... args) {
        if (args.length == 0) {
            await(pool.query(sql).execute());
        } else {
            await(pool.preparedQuery(sql).execute(Tuple.tuple(Arrays.asList(args))));
        }
    }

    /** The first column of the single row of a count query. */
    long count(String sql, Object... args) {
        return rows(sql, args).getFirst().getLong(0);
    }

    /** The instance row. */
    Row instance(WorkflowInstanceId id) {
        List<Row> found = rows("SELECT * FROM workflow_instances WHERE id = $1", id.value());
        return found.isEmpty() ? null : found.getFirst();
    }

    /** The status of the instance, or {@code null} when it is not committed. */
    String status(WorkflowInstanceId id) {
        Row row = instance(id);
        return row == null ? null : row.getString("status");
    }

    /** The result the state of the instance holds, or {@code null} while the call has no end. */
    String result(WorkflowInstanceId id) {
        Row row = instance(id);
        if (row == null) return null;
        JsonObject state = AdmissionRig.json(row, "state_json");
        return state == null ? null : state.getString("result");
    }

    /** The outbox row of the visit, found by its workflow id header, or {@code null} when none is written. */
    Row outbox(WorkflowInstanceId id) {
        List<Row> found = rows(
                "SELECT * FROM outbox WHERE headers->>'x-workflow-id' = $1",
                id.value().toString());
        if (found.size() > 1) {
            throw new AssertionError("More than one outbox row carries the workflow id " + id.value());
        }
        return found.isEmpty() ? null : found.getFirst();
    }

    /** The state of the outbox row of the visit, or {@code null} when none is written. */
    String rowState(WorkflowInstanceId id) {
        Row row = outbox(id);
        return row == null ? null : row.getString("state");
    }

    /** The id of the outbox row of the visit. */
    long entryId(WorkflowInstanceId id) {
        return outbox(id).getLong("id");
    }

    /** Every outbox row of the visit, oldest first. */
    List<Row> outboxRows(WorkflowInstanceId id) {
        return rows(
                "SELECT * FROM outbox WHERE headers->>'x-workflow-id' = $1 ORDER BY id",
                id.value().toString());
    }

    /** The open reply waits of the instance. */
    List<Row> waits(WorkflowInstanceId id) {
        return rows("SELECT * FROM workflow_signal_waits WHERE instance_id = $1 ORDER BY created_at", id.value());
    }

    /** The timers of the instance, oldest first. */
    List<Row> timers(WorkflowInstanceId id) {
        return rows("SELECT * FROM workflow_timers WHERE workflow_id = $1 ORDER BY scheduled_at, timer_id", id.value());
    }

    /** The reply commands of the instance, oldest first. */
    List<Row> signals(WorkflowInstanceId id) {
        return rows(
                "SELECT * FROM workflow_commands WHERE workflow_id = $1 AND kind = 'SIGNAL' ORDER BY seq", id.value());
    }

    /** The number of rows in a state at this moment. */
    long processing() {
        return count("SELECT count(*) FROM outbox WHERE state = 'PROCESSING'");
    }

    /** The database clock now. */
    Instant now() {
        return AdmissionRig.instant(
                rows("SELECT pg_catalog.clock_timestamp() AS now").getFirst(), "now");
    }

    /** Waits until the database clock has reached the instant. */
    void untilDatabaseReaches(Instant instant) {
        AdmissionRig.until("the database clock to reach " + instant, () -> !now().isBefore(instant));
    }

    /** The backends of this node that hold the relay's listen session. */
    List<Integer> listeners() {
        return rows(
                        "SELECT pid FROM pg_stat_activity WHERE datname = current_database()"
                                + " AND application_name = $1 AND query = 'LISTEN " + CHANNEL + "'",
                        applicationName)
                .stream()
                .map(row -> row.getInteger("pid"))
                .toList();
    }

    /** Ends the database session of the relay's listener, as a lost network connection would. */
    void killListeners() {
        for (int pid : listeners()) {
            exec("SELECT pg_terminate_backend($1)", pid);
        }
    }

    // --- Locks the test holds ---

    /** A lock the test holds on a connection of its own, until it is released. */
    final class Gate implements AutoCloseable {
        private final SqlConnection connection;
        private final Transaction transaction;
        private final int pid;
        private boolean released;

        private Gate(java.util.function.Function<SqlConnection, io.vertx.core.Future<?>> acquire) {
            this.connection = await(pool.getConnection());
            open.add(this);
            this.pid = await(connection.query("SELECT pg_backend_pid() AS pid").execute())
                    .iterator()
                    .next()
                    .getInteger("pid");
            this.transaction = await(connection.begin());
            await(acquire.apply(connection));
        }

        /** The backend that holds the lock. */
        int pid() {
            return pid;
        }

        /** Gives the lock up. */
        void release() {
            if (released) return;
            released = true;
            try {
                await(transaction.rollback());
            } finally {
                await(connection.close());
            }
        }

        @Override
        public void close() {
            release();
        }
    }

    /** The execution lock of an instance, as the engine and the relay's permission check take it. */
    Gate instanceGate(WorkflowInstanceId id) {
        return new Gate(connection -> commands.lockInstance(id, connection));
    }

    /** The lock that keeps the relay from reading any wait, as its delivery check does before it sends or skips. */
    Gate waitTableGate() {
        return new Gate(connection -> connection
                .query("LOCK TABLE workflow_signal_waits IN ACCESS EXCLUSIVE MODE")
                .execute());
    }

    /** The lock that keeps every update of the outbox waiting while reads go on. */
    Gate outboxUpdateGate() {
        return new Gate(connection ->
                connection.query("LOCK TABLE outbox IN SHARE MODE").execute());
    }

    /** The number of sessions of other backends that wait for a lock on the outbox table. */
    long waitingForOutbox(Gate holder) {
        return count(
                "SELECT count(*) FROM pg_locks WHERE NOT granted AND locktype = 'relation'"
                        + " AND relation = 'outbox'::regclass AND pid <> $1",
                holder.pid());
    }

    /** The number of backends that wait for a lock the given backend holds. */
    long waitingBehind(Gate holder) {
        return count(
                "SELECT count(*) FROM pg_stat_activity w WHERE w.datname = current_database()"
                        + " AND $1 = ANY(pg_blocking_pids(w.pid))",
                holder.pid());
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        RuntimeException failure = null;
        for (int index = open.size() - 1; index >= 0; index--) {
            try {
                open.get(index).close();
            } catch (Exception e) {
                if (failure == null) failure = new IllegalStateException("A test lock was not released", e);
            }
        }
        try {
            await(application.shutdown());
        } finally {
            await(pool.close());
        }
        if (failure != null) throw failure;
    }

    /** The reply wait deadline helper: a duration after the database clock. */
    Instant ahead(Duration duration) {
        return now().plus(duration);
    }
}
