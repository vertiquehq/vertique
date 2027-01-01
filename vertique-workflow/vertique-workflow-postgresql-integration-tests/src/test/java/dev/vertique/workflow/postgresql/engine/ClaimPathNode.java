// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.AdmissionRig.await;

import dagger.Component;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.postgresql.CommitHintFixture;
import dev.vertique.inboxoutbox.postgresql.RelayHandle;
import dev.vertique.workflow.engine.spi.SignalWaitRecord;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.executor.PgWorkflowCommandRepository;
import dev.vertique.workflow.postgresql.repository.PgWorkflowSignalWaitRepository;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/**
 * One node of the claim-path experiment: the framework's own graph for a workflow executor, an outbox relay, the
 * service handlers and the parcel service of the handoff proofs, over the shared database, with a relay whose polling
 * interval is long and whose wake-ups the test controls.
 *
 * <p>The relay is deployed again once the graph has started, through a wrapper that lets the test wake it by the same
 * entry point a notification uses, on the relay's own context. Its notifications are suspended by ending the database
 * session of its listener, as a lost network connection would. Nothing here sends, claims or updates a row: a row is
 * written by the outbox's ordinary write, with an expiry, in an outer transaction of the test, and the relay claims it
 * the way it claims every row.
 *
 * <p>Two nodes that run at the same time need separate Vert.x instances, because each node's parcel service listens on
 * its Vert.x instance's event bus. Nothing sleeps for a fixed time: a test waits on a database predicate.
 */
final class ClaimPathNode implements AutoCloseable {

    /** The channel the relay listens on for announcements of new outbox rows. */
    static final String CHANNEL = "transactional_outbox_channel";

    /** The destination type of the bounded rows, which are ordinary service rows with an expiry. */
    static final String BOUNDED_TYPE = DestinationType.SERVICE.id();

    private static final String PARK_TRIGGER = "zz_claim_path_park";

    /** The graph of one node. */
    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                RelayGraph.Shared.class,
                dev.vertique.workflow.di.WorkflowRecordingConfigModule.class,
                RelayGraph.Infrastructure.class,
                DeadlineHandoffGraph.ParcelModule.class,
                dev.vertique.workflow.migration.WorkflowMigrationModule.class,
                dev.vertique.correlation.CorrelationContextModule.class
            })
    interface ComponentGraph extends AdmissionRig.Graph {

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            ComponentGraph build();
        }
    }

    /**
     * What a node varies.
     *
     * @param pollingIntervalMs the relay's polling interval, which is also the delay of its first poll
     * @param batchSize         the claims the relay takes at once, which is its capacity
     * @param executor          whether the node runs the workflow executor, which a writer needs
     * @param parkStaging       whether the node installs the trigger that parks the staging rows of the workflow
     */
    record Settings(long pollingIntervalMs, int batchSize, boolean executor, boolean parkStaging) {}

    /**
     * A visit ready for a bounded row: its instance waits for the reply of its staging call.
     *
     * @param reference the label of the visit
     * @param instance  the workflow instance that waits
     * @param waitId    the id of its wait
     */
    record Seed(String reference, WorkflowInstanceId instance, UUID waitId) {}

    /**
     * What the outbox stored for a bounded row.
     *
     * @param entryId   the id of the row
     * @param expiresAt the expiry of the row
     */
    record Stored(long entryId, Instant expiresAt) {}

    /**
     * A bounded row an outer transaction wrote.
     *
     * @param seed  the visit the row belongs to
     * @param write what the outbox stored for it
     */
    record Written(Seed seed, Stored write) {}

    final Pool pool;
    final ComponentGraph graph;
    final RelayHandle relay = new RelayHandle();

    private final String applicationName = "claim-path-" + UUID.randomUUID();
    private final VertiqueApplicationHandle<?> application;
    private final PgWorkflowCommandRepository commands;
    private final PgWorkflowSignalWaitRepository waits;
    private final Vertx vertx;
    private final boolean parkStaging;
    private final ConcurrentMap<String, Instant> entered = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Promise<DeadlineHandoffGraph.Tracking>> held = new ConcurrentHashMap<>();
    private Instant relayStartedAt;
    private boolean closed;

    ClaimPathNode(Vertx vertx, PostgresContainer db, Settings settings) {
        this.vertx = vertx;
        this.parkStaging = settings.parkStaging();
        PgConnectOptions options = AdmissionRig.options(db);
        options.addProperty("application_name", applicationName);
        this.pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
        ComponentGraph built;
        VertiqueApplicationHandle<?> started = null;
        try {
            built = DaggerClaimPathNode_ComponentGraph.builder()
                    .vertxModule(new VertxModule(vertx, config(settings)))
                    .infrastructure(new RelayGraph.Infrastructure(pool, options))
                    .build();
            started = await(RelayGraph.start(vertx, built));
            if (settings.parkStaging()) {
                await(pool.query("""
                        CREATE OR REPLACE FUNCTION %1$s() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            IF NEW.destination = '%2$s' THEN NEW.available_at := NOW() + interval '1 day'; END IF;
                            RETURN NEW;
                        END $$
                        """.formatted(PARK_TRIGGER, DeadlineHandoffGraph.STAGE))
                        .execute());
                await(pool.query("DROP TRIGGER IF EXISTS " + PARK_TRIGGER + " ON outbox")
                        .execute());
                await(pool.query("CREATE TRIGGER " + PARK_TRIGGER
                                + " BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION " + PARK_TRIGGER + "()")
                        .execute());
            }
            redeployRelay(built);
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
        this.waits = new PgWorkflowSignalWaitRepository(pool, new PgDbExceptionMapper());
    }

    private static JsonObject config(Settings settings) {
        JsonObject config = RelayGraph.config(null);
        config.getJsonObject("workflow").getJsonObject("executor").put("enabled", settings.executor());
        config.getJsonObject("inboxOutbox")
                .getJsonObject("relay")
                .put("instances", 1)
                .put("pollingIntervalMs", settings.pollingIntervalMs())
                .put("batchSize", settings.batchSize())
                .put("leaseTimeoutMs", 600_000L)
                .put("backoffBaseDelayMs", 3_600_000L)
                .put("backoffMaxDelayMs", 3_600_000L);
        config.getJsonObject("workflow").put("recording", new JsonObject().put("lockTimeoutMs", 25_000L));
        config.put("services", new JsonObject().put("sendTimeoutMs", 10_000L));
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

    /** Deploys the relay again through the wrapper that lets the test wake it. */
    private void redeployRelay(ComponentGraph built) {
        VerticleDeployment original = built.deployments().stream()
                .filter(deployment -> AdmissionRig.RELAY.equals(deployment.name()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("The graph contributes no relay deployment"));
        await(built.deployer().undeploy(AdmissionRig.RELAY));
        await(built.deployer()
                .deploy(new VerticleDeployment(
                        original.name(),
                        relay.capturing(original.supplier()),
                        original.options(),
                        original.phase(),
                        original.priority())));
        until("the relay's listener", () -> !listeners().isEmpty());
        relayStartedAt = databaseNow();
    }

    // --- The relay ---

    /** The database time the relay was started, which is when its first poll was scheduled from. */
    Instant relayStartedAt() {
        return relayStartedAt;
    }

    /** Wakes the relay as a notification does. */
    void wake() {
        relay.wake();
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

    /** Suspends the relay's notifications: ends its listener's session and waits until none is left. */
    void suspendNotifications() {
        for (int pid : listeners()) {
            exec("SELECT pg_terminate_backend($1)", pid);
        }
        until("the listener to be gone", () -> listeners().isEmpty());
    }

    // --- Scripting the target ---

    /**
     * Scripts the target for a visit: each call's entry is stamped with the database clock, and the call is held
     * until {@link #release} when {@code hold} is set.
     */
    void script(String reference, boolean hold) {
        Promise<DeadlineHandoffGraph.Tracking> gate = hold ? Promise.promise() : null;
        if (gate != null) held.put(reference, gate);
        graph.parcelService().script(reference, number -> pool.query("SELECT clock_timestamp() AS now")
                .execute()
                .compose(result -> {
                    entered.putIfAbsent(
                            reference,
                            result.iterator().next().getOffsetDateTime("now").toInstant());
                    return gate == null
                            ? Future.succeededFuture(new DeadlineHandoffGraph.Tracking(reference))
                            : gate.future();
                }));
    }

    /** Lets a held call of a visit answer. */
    void release(String reference) {
        Promise<DeadlineHandoffGraph.Tracking> gate = held.get(reference);
        if (gate != null) gate.tryComplete(new DeadlineHandoffGraph.Tracking(reference));
    }

    /** The database time the first call of a visit entered the target, or {@code null} when none did. */
    Instant enteredAt(String reference) {
        return entered.get(reference);
    }

    /** The number of calls of a visit that reached this node's target. */
    int calls(String reference) {
        return graph.parcelService().calls(reference).size();
    }

    /** The number of distinct effects of a visit at this node's target. */
    long effects(String reference) {
        return graph.parcelService().appliedEffects(reference);
    }

    // --- Writing ---

    /** Starts a visit whose staging row is parked and whose wait stays open, and waits until the wait exists. */
    Seed seed(String reference) {
        var command = new StartCommand(
                DeadlineHandoffGraph.DEFINITION,
                DeadlineHandoffGraph.Contract.class.getName(),
                new DeadlineHandoffGraph.Probe(reference),
                reference,
                null,
                null,
                null,
                null,
                null);
        WorkflowInstanceId instance =
                await(pool.withTransaction(tx -> graph.transactionalOperations().start(command, tx)));
        UUID[] wait = new UUID[1];
        until("the wait of " + reference, () -> {
            var found = rows("SELECT wait_id FROM workflow_signal_waits WHERE instance_id = $1", instance.value());
            if (found.isEmpty()) return false;
            wait[0] = found.getFirst().getUUID("wait_id");
            return true;
        });
        return new Seed(reference, instance, wait[0]);
    }

    /**
     * Writes the bounded row of a visit in an open outer transaction, as an expiring service row with the reply handle
     * of its wait, and records the row in the transaction. The commit is the caller's.
     *
     * @param write  the open outer transaction
     * @param seed   the visit
     * @param budget the reply budget; the expiry of the row is the earlier of this and one hour
     */
    Written writeBounded(CommitHintFixture.Write write, Seed seed, Duration budget) {
        OutboxEntry entry = OutboxEntry.builder()
                .aggregateType("Parcel")
                .aggregateId(seed.reference())
                .eventType(DeadlineHandoffGraph.TRACK_OPERATION)
                .destinationType(DestinationType.SERVICE)
                .destination(DeadlineHandoffGraph.TRACK)
                .payload(new DeadlineHandoffGraph.Probe(seed.reference()))
                .reply(new OutboxReplyControl(seed.instance().value() + ":" + seed.waitId(), false))
                .expiresAt(databaseNow().plus(Duration.ofHours(1)))
                .timeToLive(budget)
                .build();
        Stored written = await(inAmbientScope(() -> commands.lockInstance(seed.instance(), write.connection())
                .compose(locked -> graph.outboxService().publish(write.connection(), entry))
                .map(ClaimPathNode::stored)
                .compose(admitted -> waits.findById(seed.waitId(), write.connection())
                        .compose(found -> {
                            SignalWaitRecord wait = found.orElseThrow();
                            return waits.write(
                                            new SignalWaitRecord(
                                                    wait.waitId(),
                                                    wait.instanceId(),
                                                    wait.stepId(),
                                                    wait.forkStepId(),
                                                    wait.branchId(),
                                                    wait.scopeKey(),
                                                    wait.contractName(),
                                                    wait.definitionId(),
                                                    wait.signalName(),
                                                    wait.correlationKey(),
                                                    wait.createdAt(),
                                                    admitted.expiresAt()),
                                            write.connection())
                                    .map(ignored -> admitted);
                        }))));
        write.record(written.entryId());
        return new Written(seed, written);
    }

    /** The id and the expiry of the row an admission names, whether the row was stored open or already expired. */
    private static Stored stored(OutboxAdmission admission) {
        return switch (admission) {
            case OutboxAdmission.Admitted admitted -> new Stored(admitted.entryId(), admitted.expiresAt());
            case OutboxAdmission.Expired expired -> new Stored(expired.entryId(), expired.expiresAt());
        };
    }

    private <T> Future<T> inAmbientScope(Supplier<Future<T>> work) {
        Promise<T> result = Promise.promise();
        ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        duplicate.runOnContext(ignored -> {
            ContextHolder.Scope ambient =
                    graph.contextHolder().bind(ScopeContext.class, new ScopeContext(ScopeKey.DEFAULT));
            try {
                work.get()
                        .eventually(() -> {
                            ambient.close();
                            return Future.succeededFuture();
                        })
                        .onComplete(result);
            } catch (RuntimeException failure) {
                ambient.close();
                result.tryFail(failure);
            }
        });
        return result.future();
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
        rows(sql, args);
    }

    /** The outbox row, or {@code null} when it does not exist. */
    Row row(long entryId) {
        List<Row> found = rows("SELECT * FROM outbox WHERE id = $1", entryId);
        return found.isEmpty() ? null : found.getFirst();
    }

    /** The state of an outbox row, or {@code null} when it does not exist. */
    String state(long entryId) {
        Row row = row(entryId);
        return row == null ? null : row.getString("state");
    }

    /** The database clock now. */
    Instant databaseNow() {
        return AdmissionRig.instant(
                rows("SELECT pg_catalog.clock_timestamp() AS now").getFirst(), "now");
    }

    /** Waits until the database clock has reached the instant. */
    void untilDatabaseReaches(Instant instant) {
        until("the database clock to reach " + instant, () -> !databaseNow().isBefore(instant));
    }

    /** The bounded rows that are neither settled nor deliberately not due: what a drain still owes. */
    long unclassified() {
        return rows(
                        "SELECT count(*) AS n FROM outbox WHERE destination_type = $1 AND expires_at IS NOT NULL"
                                + " AND NOT (state = 'PUBLISHED' OR (state = 'PENDING' AND available_at > now()))",
                        BOUNDED_TYPE)
                .getFirst()
                .getLong("n");
    }

    /**
     * Drains the node with an ordinary wake-up and waits until every bounded row is settled or deliberately not due.
     * It runs only after a case has made its observations.
     */
    void drain() {
        wake();
        until("the node to drain its bounded rows", () -> {
            if (unclassified() == 0) return true;
            wake();
            return false;
        });
    }

    static void until(String label, java.util.function.BooleanSupplier predicate) {
        AdmissionRig.until(label, predicate);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            await(application.shutdown());
        } finally {
            try {
                if (parkStaging) {
                    await(pool.query("DROP TRIGGER IF EXISTS " + PARK_TRIGGER + " ON outbox")
                            .execute());
                    await(pool.query("DROP FUNCTION IF EXISTS " + PARK_TRIGGER + "()")
                            .execute());
                }
            } finally {
                await(pool.close());
            }
        }
    }
}
