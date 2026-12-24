// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.VerticleDeployer;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.workflow.engine.executor.WorkflowExecutor;
import dev.vertique.workflow.ops.RelayedSignals;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * One node of the admission proofs: a real application graph over the shared database, with the framework's own
 * workflow executor, outbox relay and service handlers and the parcel service of the handoff proofs, one connection
 * pool, and readers and verifiers for the rows a bounded call writes.
 *
 * <p>A relay-only node starts with the executor disabled and uses the existing catalog. An offline submitter
 * starts the executor to register the definitions and stops it before returning. Nodes without a relay stop it
 * after startup. Hold the locks of any runnable rows during startup to prevent an early claim. Use {@link #pauseExecutor},
 * {@link #resumeExecutor}, {@link #pauseRelay} and {@link #resumeRelay} to change a running node.
 *
 * <p>Two nodes that run at the same time need separate Vert.x instances: the parcel service of every node listens on
 * the same event bus address of its Vert.x instance, and a call would reach either of them.
 *
 * <p>Closing a node stops it and closes its pool. It never touches the data: {@link #reset} clears the database and
 * must run while no node is alive. Test-only objects that a scenario creates in the default schema carry the prefix
 * {@code zz_}, and {@link #clean} removes them together with the data.
 *
 * <p>Nothing here sleeps for a fixed time. A test waits on a database predicate.
 */
final class AdmissionRig implements AutoCloseable {

    /** The name of the relay deployment. */
    static final String RELAY = "outbox-relay";

    /** The time any wait on a database predicate may take. */
    private static final long WAIT_LIMIT_NANOS = Duration.ofSeconds(45).toNanos();

    /** The operations a node's graph exposes to the proofs. */
    interface Graph extends RelayGraph.Graph {
        WorkflowExecutor executor();

        RelayedSignals<SqlClient> relayedSignals();

        OutboxRepository outboxRepository();

        DeadlineHandoffGraph.ParcelService parcelService();

        DeadlineHandoffGraph.Observed observed();

        VerticleDeployer deployer();

        Set<VerticleDeployment> deployments();

        Set<OutboxDestinationHandler> destinationHandlers();
    }

    /**
     * The identity of one admitted visit, read from its committed rows. Compare two of them to show that nothing was
     * rewritten.
     *
     * @param entryId    the id of the outbox row
     * @param waitId     the id of the reply wait
     * @param timerId    the id of the timeout timer
     * @param admittedAt the database time of the admission, A
     * @param deadline   the cutoff D
     * @param expiresAt  the due time of the reply, E
     */
    record Visit(long entryId, UUID waitId, UUID timerId, Instant admittedAt, Instant deadline, Instant expiresAt) {}

    final Pool pool;
    final PostgresContainer db;
    final AdmissionRig.Graph graph;

    private final VertiqueApplicationHandle<?> application;
    private volatile boolean executorRunning;
    private volatile boolean relayRunning;
    private boolean closed;

    /** Starts a node on the normal PostgreSQL clock. */
    AdmissionRig(Vertx vertx, PostgresContainer db, boolean executor, boolean relay) {
        this(vertx, db, executor, relay, options(db));
    }

    /**
     * Starts a node whose pool, and so whose every statement, uses the given connect options.
     *
     * @param executor whether the node runs the workflow executor
     * @param relay    whether the node runs the outbox relay once it is started
     * @param options  the connect options of the node's one pool, for instance with another search path
     */
    AdmissionRig(Vertx vertx, PostgresContainer db, boolean executor, boolean relay, PgConnectOptions options) {
        this.db = db;
        this.pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
        AdmissionGraph.ComponentGraph built;
        VertiqueApplicationHandle<?> started = null;
        try {
            built = DaggerAdmissionGraph_ComponentGraph.builder()
                    .vertxModule(new VertxModule(vertx, config(executor || !relay)))
                    .infrastructure(new RelayGraph.Infrastructure(pool, options))
                    .build();
            started = await(RelayGraph.start(vertx, built));
            if (!executor && !relay) {
                await(built.deployer().undeploy(WorkflowExecutor.DEPLOYMENT_NAME));
            }
            if (!relay) {
                await(built.deployer().undeploy(RELAY));
            }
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
        this.executorRunning = executor;
        this.relayRunning = relay;
    }

    /** The connect options of the database, to be adjusted by the caller and passed to a node. */
    static PgConnectOptions options(PostgresContainer db) {
        return RelayGraph.options(db);
    }

    private static JsonObject config(boolean enableExecutor) {
        JsonObject config = RelayGraph.config(null);
        // Relay-only recovery must never apply a pending reply during startup. An offline
        // submitter needs the executor to register its definitions before we stop it.
        config.getJsonObject("workflow").getJsonObject("executor").put("enabled", enableExecutor);
        config.getJsonObject("inboxOutbox")
                .getJsonObject("relay")
                .put("instances", 1)
                .put("batchSize", 10)
                .put("leaseTimeoutMs", 600_000L)
                .put("backoffBaseDelayMs", 3_600_000L)
                .put("backoffMaxDelayMs", 3_600_000L);
        config.getJsonObject("workflow").put("recording", new JsonObject().put("lockTimeoutMs", 25_000L));
        config.put("services", new JsonObject().put("sendTimeoutMs", 10_000L));
        return config;
    }

    // --- The database ---

    /**
     * Truncates the outbox, the workflow instances and the workflow definitions, which cascades to every table of the
     * workflow. Call it only while no node is alive: a live node holds definitions and claims in memory.
     */
    static void reset(PostgresContainer db) throws SQLException {
        try (Connection connection = ParcelFixture.connect(db);
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE TABLE outbox, workflow_instances, workflow_definitions CASCADE");
        }
    }

    /**
     * Drops what a scenario or a failed run left in the database, then {@link #reset resets} the data. Removed are the
     * schemas {@code zz_admission} and {@code zz_rollback}, every trigger, function, table, view and sequence of the
     * default schema whose name starts with {@code zz_}, and the commit barrier of the handoff proofs.
     */
    static void clean(PostgresContainer db) throws SQLException {
        try (Connection connection = ParcelFixture.connect(db);
                Statement statement = connection.createStatement()) {
            statement.execute("SET lock_timeout = '20s'");
            statement.execute("DROP SCHEMA IF EXISTS zz_admission CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS zz_rollback CASCADE");
            statement.execute("DROP TRIGGER IF EXISTS parcel_commit_barrier ON outbox");
            statement.execute("DROP FUNCTION IF EXISTS parcel_commit_barrier() CASCADE");
            statement.execute("DROP TABLE IF EXISTS parcel_commit_probe");
            statement.execute("""
                    DO $$
                    DECLARE r record;
                    BEGIN
                        FOR r IN SELECT t.tgname, n.nspname, c.relname
                                   FROM pg_trigger t
                                   JOIN pg_class c ON c.oid = t.tgrelid
                                   JOIN pg_namespace n ON n.oid = c.relnamespace
                                  WHERE n.nspname = 'public' AND NOT t.tgisinternal AND t.tgname LIKE 'zz\\_%' LOOP
                            EXECUTE format('DROP TRIGGER IF EXISTS %I ON %I.%I', r.tgname, r.nspname, r.relname);
                        END LOOP;
                        FOR r IN SELECT p.proname, pg_get_function_identity_arguments(p.oid) AS args
                                   FROM pg_proc p
                                   JOIN pg_namespace n ON n.oid = p.pronamespace
                                  WHERE n.nspname = 'public' AND p.proname LIKE 'zz\\_%' LOOP
                            EXECUTE format('DROP FUNCTION IF EXISTS public.%I(%s) CASCADE', r.proname, r.args);
                        END LOOP;
                        FOR r IN SELECT c.relname, c.relkind
                                   FROM pg_class c
                                   JOIN pg_namespace n ON n.oid = c.relnamespace
                                  WHERE n.nspname = 'public' AND c.relname LIKE 'zz\\_%'
                                    AND c.relkind IN ('r', 'v', 'S') LOOP
                            EXECUTE format('DROP %s IF EXISTS public.%I CASCADE',
                                CASE r.relkind WHEN 'S' THEN 'SEQUENCE' WHEN 'v' THEN 'VIEW' ELSE 'TABLE' END,
                                r.relname);
                        END LOOP;
                    END $$
                    """);
        }
        reset(db);
    }

    // --- Controls ---

    /** The parcel service of this node, the real target of its relay. */
    DeadlineHandoffGraph.ParcelService service() {
        return graph.parcelService();
    }

    /** Takes the executor of this node down. It does nothing when the executor is not running. */
    void pauseExecutor() {
        if (!executorRunning) return;
        await(graph.deployer().undeploy(WorkflowExecutor.DEPLOYMENT_NAME));
        executorRunning = false;
    }

    /** Deploys the executor of this node again. It does nothing when the executor is running. */
    void resumeExecutor() {
        if (executorRunning) return;
        await(graph.deployer().deploy(graph.executor().deployment()));
        executorRunning = true;
    }

    /** Takes the relay of this node down. It does nothing when the relay is not running. */
    void pauseRelay() {
        if (!relayRunning) return;
        await(graph.deployer().undeploy(RELAY));
        relayRunning = false;
    }

    /** Deploys the relay of this node again. It does nothing when the relay is running. */
    void resumeRelay() {
        if (relayRunning) return;
        VerticleDeployment relay = graph.deployments().stream()
                .filter(deployment -> RELAY.equals(deployment.name()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("The graph contributes no " + RELAY + " deployment"));
        await(graph.deployer().deploy(relay));
        relayRunning = true;
    }

    // --- Starting ---

    /**
     * Starts one visit of the bounded call in its own transaction, as a caller of the workflow does.
     *
     * @param reference the label of the visit; use the prefix {@code P7-} and a distinguishing label
     * @param deadline  the cutoff D, stored in the start payload and the state as UTC ISO text
     * @param budget    the reply budget; one of thirty seconds, one millisecond or {@link Long#MAX_VALUE} milliseconds
     */
    WorkflowInstanceId start(String reference, Instant deadline, Duration budget) {
        return startRaw(reference, deadline.toString(), budget);
    }

    /**
     * Starts one visit whose cutoff text is stored as given: {@code null} resolves to no cutoff, {@code "throw"} makes
     * the resolver throw, and any other text is parsed as an instant when the call is admitted.
     */
    WorkflowInstanceId startRaw(String reference, String cutoff, Duration budget) {
        return begin(
                AdmissionGraph.definitionFor(budget),
                new AdmissionGraph.Start(reference, cutoff == null ? "missing" : cutoff));
    }

    /** Starts one visit of the same call with no cutoff, an ordinary call with a reply budget of thirty seconds. */
    WorkflowInstanceId startOrdinary(String reference) {
        return begin(AdmissionGraph.DEFINITION_ORDINARY, new AdmissionGraph.Start(reference, "unused"));
    }

    private WorkflowInstanceId begin(String definition, AdmissionGraph.Start start) {
        StartCommand command = new StartCommand(
                definition,
                AdmissionGraph.Contract.class.getName(),
                start,
                start.reference(),
                null,
                null,
                null,
                null,
                null);
        WorkflowInstanceId id =
                await(pool.withTransaction(tx -> graph.transactionalOperations().start(command, tx)));
        return id;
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

    /** The instance row, or {@code null} when the start is not committed yet. */
    Row instance(WorkflowInstanceId id) {
        List<Row> found = rows("SELECT * FROM workflow_instances WHERE id = $1", id.value());
        return found.isEmpty() ? null : found.getFirst();
    }

    /** The status of the instance, or {@code null} when the start is not committed yet. */
    String status(WorkflowInstanceId id) {
        Row row = instance(id);
        return row == null ? null : row.getString("status");
    }

    /** The state of the instance, or {@code null} while it has no instance row or has not run its first segment. */
    JsonObject state(WorkflowInstanceId id) {
        Row row = instance(id);
        return row == null ? null : json(row, "state_json");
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

    /** The type names of the history entries of the instance, in sequence order. */
    List<String> history(WorkflowInstanceId id) {
        return rows("SELECT entry_type FROM workflow_history WHERE workflow_id = $1 ORDER BY sequence", id.value())
                .stream()
                .map(row -> row.getString("entry_type"))
                .toList();
    }

    /** The database clock now. It is qualified, so that a test clock earlier on the search path cannot answer. */
    Instant now() {
        return instant(rows("SELECT pg_catalog.clock_timestamp() AS now").getFirst(), "now");
    }

    static Instant instant(Row row, String column) {
        OffsetDateTime value = row.getOffsetDateTime(column);
        return value == null ? null : value.toInstant();
    }

    static JsonObject json(Row row, String column) {
        Object value = row.getValue(column);
        if (value == null) return null;
        return value instanceof JsonObject object ? object : new JsonObject(String.valueOf(value));
    }

    // --- Waiting ---

    static <T> T await(Future<T> future) {
        try {
            return future.toCompletionStage().toCompletableFuture().get(45, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Future failed", e);
        }
    }

    /** Polls a predicate on the database, never for a fixed time, and fails when it does not hold in time. */
    static void until(String label, BooleanSupplier predicate) {
        long deadline = System.nanoTime() + WAIT_LIMIT_NANOS;
        while (!predicate.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Timed out waiting for " + label);
            }
            pause();
        }
    }

    /**
     * Waits for a predicate on the database as {@link #until} does, and fails at once, with the stored error of the
     * instance and the state of its commands, when the instance is failed or its latest command is parked, dead or
     * failed before the predicate holds. The predicate is checked first, so a test that expects a failure states it as
     * the predicate.
     */
    void progress(WorkflowInstanceId id, String label, BooleanSupplier predicate) {
        long deadline = System.nanoTime() + WAIT_LIMIT_NANOS;
        while (!predicate.getAsBoolean()) {
            Row row = instance(id);
            boolean failed = row != null && "FAILED".equals(row.getString("status"));
            boolean stuck = !rows(
                            "SELECT 1 FROM (SELECT state FROM workflow_commands WHERE workflow_id = $1"
                                    + " ORDER BY seq DESC LIMIT 1) latest WHERE state IN ('PARKED', 'DEAD', 'FAILED')",
                            id.value())
                    .isEmpty();
            if (failed || stuck) {
                throw new AssertionError("Failed while waiting for " + label + ": " + describe(id));
            }
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Timed out waiting for " + label + ": " + describe(id));
            }
            pause();
        }
    }

    private String describe(WorkflowInstanceId id) {
        StringBuilder text = new StringBuilder("instance ").append(id.value());
        Row row = instance(id);
        if (row == null) {
            text.append(" has no row");
        } else {
            text.append(" status=")
                    .append(row.getString("status"))
                    .append(" step=")
                    .append(row.getString("current_step_id"))
                    .append(" error=")
                    .append(row.getString("error_type"))
                    .append(": ")
                    .append(row.getString("error_message"));
        }
        for (Row command : rows(
                "SELECT seq, kind, state, attempts, transient_count, last_error FROM workflow_commands"
                        + " WHERE workflow_id = $1 ORDER BY seq",
                id.value())) {
            text.append("; command ")
                    .append(command.getLong("seq"))
                    .append(' ')
                    .append(command.getString("kind"))
                    .append(' ')
                    .append(command.getString("state"))
                    .append(" attempts=")
                    .append(command.getInteger("attempts"))
                    .append(" transient=")
                    .append(command.getInteger("transient_count"))
                    .append(" lastError=")
                    .append(command.getString("last_error"));
        }
        return text.toString();
    }

    private static void pause() {
        try {
            Thread.sleep(25);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    // --- Verifying ---

    /**
     * Asserts the committed tuple of an admitted visit, read while the instance waits, and returns its identity. Call
     * {@link #progress} first. The checks: one ordinary service row with an expiry and the immediate reply handle of
     * the wait (the instance id, a colon and a version 4 UUID), no reserved admission or cutoff column, A, the time the
     * row first becomes available, before D, E equal to the shorter of D and A plus the budget as computed here without
     * overflow; exactly one wait entry with that id and key
     * and E stored as its cutoff; exactly one timeout timer and one timer command, both due at E, with the true
     * recording time kept; the instance waiting at the reply step with that timer; the native history in order; and
     * every history entry attributed.
     *
     * @param id       the instance
     * @param deadline the cutoff D the visit was started with
     * @param budget   the reply budget of the definition the visit ran
     */
    Visit assertAdmitted(WorkflowInstanceId id, Instant deadline, Duration budget) {
        String key = id.value().toString();
        Row instance = instance(id);
        assertThat(instance).as("the instance").isNotNull();
        assertThat(instance.getString("status"))
                .as("the instance waits for the reply")
                .isEqualTo("WAITING");

        // The outbox row
        Row entry = outbox(id);
        assertThat(entry).as("the outbox row of the visit").isNotNull();
        long entryId = entry.getLong("id");
        Instant admittedAt = instant(entry, "available_at");
        Instant expiresAt = instant(entry, "expires_at");
        assertThat(entry.getString("destination_type")).isEqualTo(DestinationType.SERVICE.id());
        assertThat(instant(entry, "admitted_at"))
                .as("an ordinary row has no admission time column")
                .isNull();
        assertThat(instant(entry, "deadline_at"))
                .as("an ordinary row has no cutoff column")
                .isNull();
        assertThat(entry.getString("destination")).isEqualTo(AdmissionGraph.TARGET);
        assertThat(entry.getString("event_type")).isEqualTo(DeadlineHandoffGraph.TRACK_OPERATION);
        assertThat(entry.getUUID("carrier_id")).as("the carrier of the row").isNotNull();
        JsonObject headers = json(entry, "headers");
        assertThat(headers).as("the headers of the row").isNotNull();
        assertThat(headers.getString("x-workflow-id")).isEqualTo(key);
        assertThat(headers.getString("x-workflow-step-id")).isEqualTo(AdmissionGraph.PROBE);
        assertThat(headers.getString("x-workflow-definition-id")).isEqualTo(instance.getString("definition_id"));
        assertThat(headers.getString("x-workflow-definition-scope"))
                .isEqualTo(instance.getString("definition_scope_key"));
        assertThat(headers.getString("x-workflow-scope")).isEqualTo(instance.getString("scope_key"));
        assertThat(admittedAt)
                .as("the admission time A, from which the row is available")
                .isNotNull();
        assertThat(admittedAt).as("A is before the cutoff D").isBefore(deadline);
        Duration remaining = Duration.between(admittedAt, deadline);
        Instant expected = budget.compareTo(remaining) >= 0 ? deadline : admittedAt.plus(budget);
        assertThat(expiresAt).as("E is the shorter of D and A plus the budget").isEqualTo(expected);

        // The reply handle names the wait
        JsonObject delivery = member(json(entry, "metadata"), "delivery");
        JsonObject reply = member(delivery, "reply");
        assertThat(reply).as("the reply control of the row").isNotNull();
        assertThat(reply.getBoolean("completesLater", false))
                .as("the reply is immediate")
                .isFalse();
        String handle = reply.getString("handle");
        assertThat(handle).as("the reply handle").startsWith(key + ":");
        UUID waitId = UUID.fromString(handle.substring(key.length() + 1));
        assertThat(waitId.version()).as("the wait id is a random UUID").isEqualTo(4);

        // The wait entry
        List<Row> waits = rows("SELECT * FROM workflow_signal_waits WHERE instance_id = $1", id.value());
        assertThat(waits).as("one wait entry").hasSize(1);
        Row wait = waits.getFirst();
        assertThat(wait.getUUID("wait_id")).as("the wait id of the handle").isEqualTo(waitId);
        assertThat(wait.getString("correlation_key")).as("the key of the wait").isEqualTo(waitId.toString());
        assertThat(wait.getString("step_id")).isEqualTo(AdmissionGraph.PROBE_REPLY);
        assertThat(wait.getString("signal_name")).isEqualTo(AdmissionGraph.REPLY_SIGNAL);
        assertThat(wait.getString("fork_step_id")).isEmpty();
        assertThat(wait.getString("branch_id")).isEmpty();
        assertThat(wait.getString("definition_id")).isEqualTo(instance.getString("definition_id"));
        assertThat(wait.getString("scope_key")).isEqualTo(instance.getString("scope_key"));
        assertThat(instant(wait, "reply_expires_at"))
                .as("the stored cutoff of the wait")
                .isEqualTo(expiresAt);

        // The timer and its command
        List<Row> timers = rows("SELECT * FROM workflow_timers WHERE workflow_id = $1", id.value());
        assertThat(timers).as("one timer").hasSize(1);
        Row timer = timers.getFirst();
        UUID timerId = timer.getUUID("timer_id");
        assertThat(timer.getString("status")).isEqualTo("SCHEDULED");
        assertThat(timer.getString("purpose")).isEqualTo("SIGNAL_TIMEOUT");
        assertThat(timer.getString("step_id")).isEqualTo(AdmissionGraph.PROBE_REPLY);
        assertThat(instant(timer, "fire_at")).as("the timer fires at E").isEqualTo(expiresAt);
        List<Row> timerCommands =
                rows("SELECT * FROM workflow_commands WHERE workflow_id = $1 AND kind = 'TIMER'", id.value());
        assertThat(timerCommands).as("one timer command").hasSize(1);
        Row command = timerCommands.getFirst();
        assertThat(command.getString("timer_kind")).isEqualTo("TIMEOUT");
        assertThat(command.getUUID("timer_id")).isEqualTo(timerId);
        assertThat(timer.getLong("command_id")).as("the command of the timer").isEqualTo(command.getLong("id"));
        assertThat(instant(command, "fire_at")).as("the command fires at E").isEqualTo(expiresAt);
        assertThat(instant(command, "available_at"))
                .as("the command is available at E")
                .isEqualTo(expiresAt);
        assertThat(instant(command, "recorded_at"))
                .as("the command keeps its true recording time")
                .isAfterOrEqualTo(admittedAt);

        // The instance
        assertThat(instance.getString("current_step_id")).isEqualTo(AdmissionGraph.PROBE_REPLY);
        assertThat(instance.getString("wait_type")).isEqualTo("SIGNAL");
        assertThat(instance.getString("wait_key")).isEqualTo(AdmissionGraph.REPLY_SIGNAL);
        assertThat(instance.getUUID("wait_aux_id")).as("the timer of the wait").isEqualTo(timerId);

        // The history and its attribution
        assertThat(history(id)).as("the history of an admitted visit").isEqualTo(ParcelFixture.HISTORY_BEFORE_REPLY);
        List<Row> starts =
                rows("SELECT id, actor FROM workflow_commands WHERE workflow_id = $1 AND kind = 'START'", id.value());
        assertThat(starts).as("the start command").hasSize(1);
        JsonObject starter = json(starts.getFirst(), "actor");
        JsonObject attributed = starter == null ? new JsonObject().put("kind", "NONE") : starter;
        assertThat(headers.getString("x-workflow-actor-kind"))
                .as("the actor kind the row carries")
                .isEqualTo(attributed.getString("kind"));
        String actorKey =
                switch (attributed.getString("kind")) {
                    case "USER", "SERVICE" -> "x-workflow-actor-id";
                    case "SYSTEM" -> "x-workflow-actor-reason";
                    default -> null;
                };
        if (actorKey != null) {
            assertThat(headers.getString(actorKey))
                    .as("the actor the row carries")
                    .isEqualTo(attributed.getString("value"));
        }
        List<Row> recorded = rows(
                "SELECT sequence FROM workflow_history WHERE workflow_id = $1 AND entry_type = 'SIDE_EFFECT_RECORDED'",
                id.value());
        assertThat(recorded).as("one recorded side effect").hasSize(1);
        assertThat(headers.getString("x-workflow-step-sequence"))
                .as("the history sequence the row was recorded at")
                .isEqualTo(Long.toString(recorded.getFirst().getLong("sequence")));
        for (Row item : rows("SELECT * FROM workflow_history WHERE workflow_id = $1 ORDER BY sequence", id.value())) {
            String type = item.getString("entry_type");
            assertThat(json(item, "actor")).as("the actor of " + type).isNotNull();
            assertThat(item.getString("definition_id"))
                    .as("the definition of " + type)
                    .isEqualTo(instance.getString("definition_id"));
            if (type.equals("COMMAND_RECEIVED") || type.equals("COMMAND_COMPLETED")) {
                assertThat(item.getLong("command_id"))
                        .as("the command of " + type)
                        .isEqualTo(starts.getFirst().getLong("id"));
                assertThat(json(item, "actor")).as("the actor of " + type).isEqualTo(attributed);
            }
        }
        return new Visit(entryId, waitId, timerId, admittedAt, deadline, expiresAt);
    }

    /**
     * Asserts that an elapsed visit completed at the elapsed step with its result still unset and left nothing of a
     * dispatch but its one settled row: no dispatch or timer history, no timer or timer command, no wait and no call
     * of the service, and a row stored as already expired that no relay claimed. It does not compare the state with the start payload; compare {@link #state} where that matters. Call
     * {@link #progress} first.
     */
    void assertElapsed(WorkflowInstanceId id) {
        String key = id.value().toString();
        Row instance = instance(id);
        assertThat(instance).as("the instance").isNotNull();
        assertThat(instance.getString("status")).as("the instance completed").isEqualTo("COMPLETED");
        assertThat(instance.getString("current_step_id")).isEqualTo(AdmissionGraph.CLOSED);
        assertThat(instance.getString("wait_type")).isNull();
        assertThat(instance.getString("wait_key")).isNull();
        assertThat(instance.getUUID("wait_aux_id")).isNull();

        JsonObject state = json(instance, "state_json");
        assertThat(state).as("the state").isNotNull();
        assertThat(state.getString("reference"))
                .as("the state keeps its reference")
                .isNotBlank();
        assertThat(state.getString("result")).as("the state is unchanged").isNull();
        assertThat(state.fieldNames())
                .as("the state has its own fields only")
                .isSubsetOf("reference", "cutoff", "result");

        List<String> history = history(id);
        assertThat(history)
                .as("the history of an elapsed visit")
                .contains("COMPLETED")
                .doesNotContain("SIDE_EFFECT_RECORDED", "TIMER_SCHEDULED", "TIMER_CANCELLED", "SIGNAL_RECEIVED");
        assertThat(Collections.frequency(history, "COMPLETED"))
                .as("completed once")
                .isOne();

        assertThat(rows("SELECT id FROM outbox WHERE headers->>'x-workflow-id' = $1", key))
                .as("one outbox row")
                .hasSize(1);
        assertExpiredRow(id);
        assertThat(rows("SELECT 1 FROM workflow_signal_waits WHERE instance_id = $1", id.value()))
                .as("no wait")
                .isEmpty();
        assertThat(rows("SELECT 1 FROM workflow_timers WHERE workflow_id = $1", id.value()))
                .as("no timer")
                .isEmpty();
        assertThat(rows("SELECT kind FROM workflow_commands WHERE workflow_id = $1 AND kind = 'TIMER'", id.value()))
                .as("no timer command")
                .isEmpty();
        assertThat(service().calls(state.getString("reference")))
                .as("no call of the service")
                .isEmpty();

        // One elapsed decision and one completion in the start command, with the state untouched
        assertThat(history)
                .as("the elapsed visit takes its decision, completes once and writes nothing else, in this order")
                .isEqualTo(List.of(
                        "COMMAND_RECEIVED",
                        "START",
                        "STATE_BASELINE",
                        "DECISION",
                        "DECISION",
                        "COMPLETED",
                        "COMMAND_COMPLETED"));
        List<Row> startCommands =
                rows("SELECT id FROM workflow_commands WHERE workflow_id = $1 AND kind = 'START'", id.value());
        assertThat(startCommands).as("the start command").hasSize(1);
        long startId = startCommands.getFirst().getLong("id");
        List<Row> logged = rows(
                "SELECT entry_type, command_id, step_id, outcome, state_version_before, state_version_after,"
                        + " patch_json, payload_json FROM workflow_history WHERE workflow_id = $1"
                        + " AND entry_type IN ('STATE_BASELINE', 'DECISION') ORDER BY sequence",
                id.value());
        assertThat(logged.stream().map(row -> row.getString("entry_type")).toList())
                .as("the baseline and the two decisions")
                .containsExactly("STATE_BASELINE", "DECISION", "DECISION");
        assertThat(logged.stream().skip(1).map(row -> row.getString("step_id") + ":" + row.getString("outcome")))
                .as("one elapsed decision at the call, then one completion at the elapsed step")
                .containsExactly(AdmissionGraph.PROBE + ":elapsed", AdmissionGraph.CLOSED + ":completed");
        for (Row decision : logged.subList(1, logged.size())) {
            String outcome = decision.getString("outcome");
            assertThat(decision.getLong("command_id"))
                    .as("the command of the " + outcome + " decision")
                    .isEqualTo(startId);
            assertThat(decision.getLong("state_version_after"))
                    .as("the " + outcome + " decision leaves the state version")
                    .isEqualTo(decision.getLong("state_version_before"));
            assertThat(String.valueOf(decision.getValue("patch_json")))
                    .as("the " + outcome + " decision leaves an empty patch")
                    .isEqualTo("[]");
        }
        assertThat(json(logged.getFirst(), "payload_json").getJsonObject("state"))
                .as("the state the start logged is the state the instance keeps")
                .isEqualTo(state);
    }

    /**
     * Asserts that the one outbox row of the visit was stored already settled by the write: published with the reason
     * {@code EXPIRED} at a time that is not before its expiry, never claimed and never charged, an ordinary service row
     * with no reserved column, and returns it.
     */
    Row assertExpiredRow(WorkflowInstanceId id) {
        Row entry = outbox(id);
        assertThat(entry).as("the settled row of the elapsed visit").isNotNull();
        assertThat(entry.getString("destination_type")).isEqualTo(DestinationType.SERVICE.id());
        assertThat(entry.getString("state")).as("the row is settled").isEqualTo("PUBLISHED");
        assertThat(entry.getString("skip_reason")).as("the row is expired").isEqualTo("EXPIRED");
        Instant expiresAt = instant(entry, "expires_at");
        assertThat(expiresAt).as("the row keeps its expiry").isNotNull();
        assertThat(instant(entry, "published_at"))
                .as("the row is settled at A, which is not before its expiry")
                .isNotNull()
                .isAfterOrEqualTo(expiresAt);
        assertThat(entry.getInteger("attempt")).as("no attempt is charged").isZero();
        assertThat(entry.getString("claimed_by")).as("no relay claimed it").isNull();
        assertThat(entry.getUUID("claim_token"))
                .as("no claim token was stamped")
                .isNull();
        assertThat(entry.getString("last_error")).as("no failure is recorded").isNull();
        assertThat(instant(entry, "admitted_at"))
                .as("an ordinary row has no admission time column")
                .isNull();
        assertThat(instant(entry, "deadline_at"))
                .as("an ordinary row has no cutoff column")
                .isNull();
        return entry;
    }

    private static JsonObject member(JsonObject parent, String name) {
        if (parent == null) return null;
        Object value = parent.getValue(name);
        return value instanceof JsonObject object ? object : null;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            await(application.shutdown());
        } finally {
            await(pool.close());
        }
    }
}
