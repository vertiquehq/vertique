// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.DeferredExecutionOrigin;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.DispatchMetadata;
import dev.vertique.core.eventbus.Result;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.VerticleDeployer;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.TransactionalMessageContext;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.ServiceIdentityResolver;
import dev.vertique.security.SystemIdentities;
import dev.vertique.security.runtime.IdentitySnapshotReconstructionModule;
import dev.vertique.security.runtime.events.SecurityEventsModule;
import dev.vertique.services.ServiceContractContributor;
import dev.vertique.services.ServiceContractEntries;
import dev.vertique.services.ServiceRequestSender;
import dev.vertique.services.ServiceTargetResolver;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.engine.executor.WorkflowExecutor;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.registry.WorkflowContributor;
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
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.LoggerFactory;

/**
 * The application of the parcel effect proofs: the framework's own wiring for a workflow executor, an outbox relay,
 * the service handlers, the deferred identity resolver and one parcel service, all over one migrated database, plus
 * everything a proof needs around them.
 *
 * <p>The parcel service is {@link ParcelTrackingTarget}, application code with no framework support. This class owns
 * what that code runs on and never what it decides: the pool, the context holder, the grants of the relay's service
 * identity, the hooks the target calls around its update, and the tables the target reads and writes. Parcels live in
 * {@value #PARCELS} with the columns {@code reference}, {@code tenant}, {@code status} ({@value #OPEN} or
 * {@value #CLOSED}), {@code scans}, {@code changed_at} and {@code last_operation}. Deduplicated outcomes live in
 * {@value #DEDUP} with the columns {@code issuer}, {@code tenant}, {@code operation}, {@code operation_id},
 * {@code outcome} ({@value #APPLIED} for a committed change), {@code result} and {@code recorded_at}, keyed by the
 * first four.
 *
 * <p>The relay's service identity is configured the way an application configures one: a resolver bound for the exact
 * relay origin and operation, the same on every node. Every other origin resolves to the framework's default
 * identity, which no grant names.
 */
final class ParcelDeadlineEffectGraph {

    /** The stable id of the tracking operation, which the bounded rows target. */
    static final String TARGET = "parcel.track";

    /** The operation name of {@link #TARGET}, the event type of the rows that target it. */
    static final String OPERATION = "track";

    /** The kind of the origin of a relayed delivery. */
    static final String ORIGIN_KIND = "outbox-relay";

    /** The reason the configured identity carries, which names the issuer of the relay's requests. */
    static final String ISSUER = "parcel-track-relay";

    /** The id of the principal of every identity {@link SystemIdentities#internal} creates. */
    static final String ISSUER_PRINCIPAL = "system:internal";

    /** The tenant the issuer is granted for the operation. */
    static final String GRANTED_TENANT = "tenant-granted-6c1f";

    /** A second tenant the issuer is granted for the operation. */
    static final String OTHER_TENANT = "tenant-other-93d2";

    /** A tenant the issuer has no grant for. */
    static final String UNGRANTED_TENANT = "tenant-ungranted-b5e8";

    /** The most attempts the target makes at its update before it fails. */
    static final int MAX_EFFECT_ATTEMPTS = 3;

    /** The table of the parcels. */
    static final String PARCELS = "zz_parcel";

    /** The table of the deduplicated outcomes. */
    static final String DEDUP = "zz_parcel_dedup";

    /** The status of a parcel that accepts updates. */
    static final String OPEN = "OPEN";

    /** The status of a parcel whose business is closed. */
    static final String CLOSED = "CLOSED";

    /** The outcome of a committed change. */
    static final String APPLIED = "applied";

    /** The definition whose call carries a cutoff. */
    static final String BOUNDED_DEFINITION = "parcel-effect-bounded";

    /** The definition whose call carries no cutoff. */
    static final String ORDINARY_DEFINITION = "parcel-effect-ordinary";

    /** The time the reply of a call may take after its admission. */
    static final Duration BUDGET = Duration.ofSeconds(30);

    /** The time any wait on a database predicate may take. */
    private static final long WAIT_LIMIT_NANOS = Duration.ofSeconds(45).toNanos();

    private static final String RELAY = "outbox-relay";

    private ParcelDeadlineEffectGraph() {}

    // --- Messages and the workflow ---

    /**
     * Request of the tracking operation.
     *
     * @param reference the parcel
     * @param tenant    the tenant the caller claims for the parcel, or blank when it claims none
     */
    record Track(String reference, String tenant) {}

    /**
     * Reply of the tracking operation.
     *
     * @param reference the parcel
     * @param outcome   the stored result of the change
     */
    record Receipt(String reference, String outcome) {}

    /**
     * Start payload.
     *
     * @param reference the parcel
     * @param cutoff    the cutoff as UTC ISO text
     * @param tenant    the tenant the call claims for the parcel, or blank
     */
    record Start(String reference, String cutoff, String tenant) {}

    /**
     * State of the workflow.
     *
     * @param reference the parcel
     * @param cutoff    the cutoff as UTC ISO text
     * @param tenant    the tenant the call claims for the parcel, or blank
     * @param result    {@code null} until the call ends, then the stored result or the route taken
     */
    record State(String reference, String cutoff, String tenant, String result) {
        State with(String value) {
            return new State(reference, cutoff, tenant, value);
        }
    }

    /** Contract of the workflow; it takes no signals. */
    interface Contract {}

    /** The service the graph deploys. */
    interface Parcel {
        Future<Receipt> track(
                Track request,
                TransactionalMessageContext context,
                DispatchDeadline deadline,
                SecurityContext security);
    }

    private static Instant cutoff(State state) {
        return Instant.parse(state.cutoff());
    }

    /** Calls the parcel service with a cutoff and waits for its reply. */
    static final class Bounded implements WorkflowDefinition<State, Contract> {
        @Override
        public Class<Contract> contract() {
            return Contract.class;
        }

        @Override
        public Class<State> stateType() {
            return State.class;
        }

        @Override
        public String definitionId() {
            return BOUNDED_DEFINITION;
        }

        @Override
        public long definitionVersion() {
            return 1L;
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), start.tenant(), null))
                    .initialStep("probe");
            wf.call("probe", TARGET, state -> new Track(state.reference(), state.tenant()))
                    .before(ParcelDeadlineEffectGraph::cutoff, "closed")
                    .onReply(Receipt.class, (state, reply) -> state.with(reply.outcome()))
                    .toStepOnReply("received")
                    .onFailure((state, failure) -> state.with("unavailable"))
                    .toStepOnFailure("unavailable")
                    .timeoutAfter(BUDGET)
                    .onTimeout(state -> state.with("noReply"))
                    .toStepOnTimeout("noReply");
            wf.complete("received");
            wf.complete("unavailable");
            wf.complete("noReply");
            wf.complete("closed");
        }
    }

    /** Makes the same call with no cutoff, so that it is an ordinary call. */
    static final class Ordinary implements WorkflowDefinition<State, Contract> {
        @Override
        public Class<Contract> contract() {
            return Contract.class;
        }

        @Override
        public Class<State> stateType() {
            return State.class;
        }

        @Override
        public String definitionId() {
            return ORDINARY_DEFINITION;
        }

        @Override
        public long definitionVersion() {
            return 1L;
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), start.tenant(), null))
                    .initialStep("probe");
            wf.call("probe", TARGET, state -> new Track(state.reference(), state.tenant()))
                    .onReply(Receipt.class, (state, reply) -> state.with(reply.outcome()))
                    .toStepOnReply("received")
                    .onFailure((state, failure) -> state.with("unavailable"))
                    .toStepOnFailure("unavailable")
                    .timeoutAfter(BUDGET)
                    .onTimeout(state -> state.with("noReply"))
                    .toStepOnTimeout("noReply");
            wf.complete("received");
            wf.complete("unavailable");
            wf.complete("noReply");
        }
    }

    // --- What the target runs on ---

    /**
     * What the issuer is granted, by issuer, tenant and operation.
     *
     * @param grants the operations granted per tenant, per issuer
     */
    record Grants(Map<String, Map<String, Set<String>>> grants) {

        /** The configuration of the proofs: the issuer may track for two tenants and for no other. */
        static Grants standard() {
            return new Grants(
                    Map.of(ISSUER, Map.of(GRANTED_TENANT, Set.of(OPERATION), OTHER_TENANT, Set.of(OPERATION))));
        }

        /** Whether the issuer is granted the operation for the tenant. */
        boolean permits(String issuer, String tenant, String operation) {
            return grants.getOrDefault(issuer, Map.of())
                    .getOrDefault(tenant, Set.of())
                    .contains(operation);
        }
    }

    /** A failure of the update that the target may retry. */
    static final class TransientFault extends RuntimeException {
        TransientFault() {
            super("The update failed transiently");
        }
    }

    /**
     * Hooks a proof sets and the target calls. {@code beforeEffect} is called before every attempt at the update,
     * outside its transaction, and {@code duringEffect} inside the transaction of the attempt, after the update
     * statement and before the commit. Attempts count from one.
     */
    static final class Hooks {
        private final ConcurrentMap<String, Promise<Void>> held = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, Promise<Void>> arrivals = new ConcurrentHashMap<>();
        private final Set<String> faults = ConcurrentHashMap.newKeySet();

        /** Holds the given attempt of a parcel before its update until {@link #release}. */
        void pauseAt(String reference, int attempt) {
            held.put(key(reference, attempt), Promise.promise());
        }

        /** Lets a held attempt go on. */
        void release(String reference, int attempt) {
            Promise<Void> promise = held.get(key(reference, attempt));
            if (promise != null) promise.tryComplete();
        }

        /** Makes the given attempt fail transiently inside its transaction, so that it changes nothing. */
        void failTransientlyAt(String reference, int attempt) {
            faults.add(key(reference, attempt));
        }

        /** Completes when the given attempt has reached its hook. */
        Future<Void> arrived(String reference, int attempt) {
            return arrival(key(reference, attempt)).future();
        }

        /**
         * Called by the target before an attempt at the update.
         *
         * @return a future that completes when the attempt may go on, on the context the target runs on
         */
        Future<Void> beforeEffect(String reference, int attempt) {
            String key = key(reference, attempt);
            arrival(key).tryComplete();
            Promise<Void> hold = held.get(key);
            if (hold == null) return Future.succeededFuture();
            if (Vertx.currentContext() instanceof ContextInternal context) {
                Promise<Void> onContext = context.promise();
                hold.future().onComplete(onContext);
                return onContext.future();
            }
            return hold.future();
        }

        /**
         * Called by the target inside the transaction of an attempt, after its update statement.
         *
         * @throws TransientFault when a proof scripted the attempt to fail
         */
        void duringEffect(String reference, int attempt) {
            if (faults.remove(key(reference, attempt))) throw new TransientFault();
        }

        private Promise<Void> arrival(String key) {
            return arrivals.computeIfAbsent(key, ignored -> Promise.promise());
        }

        private static String key(String reference, int attempt) {
            return reference + "#" + attempt;
        }
    }

    /**
     * Everything the target runs on.
     *
     * @param pool      the pool of the application's database
     * @param holder    the holder of the ambient context of the dispatch; read it before the first asynchronous step
     * @param grants    what the relay's identity is granted
     * @param hooks     the hooks to call around the update
     * @param operation the configured operation, which is also the event type the relay's origin carries
     * @param issuer    the reason the configured relay identity carries
     */
    record Environment(Pool pool, ContextHolder holder, Grants grants, Hooks hooks, String operation, String issuer) {}

    /**
     * One request to the service, built the way the relay builds it, with each part a proof may leave out or alter.
     *
     * @param reference     the parcel
     * @param requestTenant the tenant the request claims, or blank
     * @param originKind    the kind of the deferred origin, or {@code null} for none
     * @param originRef     the reference of the deferred origin
     * @param control       whether the typed bounds are present
     * @param operationId   the operation id of the typed bounds
     * @param deadline      the cutoff of the typed bounds
     * @param expiresAt     the expiry of the typed bounds
     * @param messageId     the id of the message context
     * @param headers       the headers of the message context
     */
    record Forgery(
            String reference,
            String requestTenant,
            String originKind,
            String originRef,
            boolean control,
            UUID operationId,
            Instant deadline,
            Instant expiresAt,
            long messageId,
            Map<String, String> headers) {

        /** A request that is what the relay sends for a bounded row. */
        static Forgery authorized(
                String reference, UUID operationId, Instant deadline, Instant expiresAt, long messageId) {
            return new Forgery(
                    reference, "", ORIGIN_KIND, OPERATION, true, operationId, deadline, expiresAt, messageId, Map.of());
        }

        Forgery withRequestTenant(String value) {
            return new Forgery(
                    reference,
                    value,
                    originKind,
                    originRef,
                    control,
                    operationId,
                    deadline,
                    expiresAt,
                    messageId,
                    headers);
        }

        Forgery withOrigin(String kind, String reference) {
            return new Forgery(
                    this.reference,
                    requestTenant,
                    kind,
                    reference,
                    control,
                    operationId,
                    deadline,
                    expiresAt,
                    messageId,
                    headers);
        }

        Forgery withoutControl() {
            return new Forgery(
                    reference,
                    requestTenant,
                    originKind,
                    originRef,
                    false,
                    operationId,
                    deadline,
                    expiresAt,
                    messageId,
                    headers);
        }

        Forgery withHeaders(Map<String, String> value) {
            return new Forgery(
                    reference,
                    requestTenant,
                    originKind,
                    originRef,
                    control,
                    operationId,
                    deadline,
                    expiresAt,
                    messageId,
                    value);
        }
    }

    // --- The graph ---

    /** Configures the application of one node. */
    @Module
    static final class ParcelModule {
        private final Hooks hooks;

        ParcelModule(Hooks hooks) {
            this.hooks = hooks;
        }

        @Provides
        @Singleton
        Environment environment(Pool pool, ContextHolder holder) {
            return new Environment(pool, holder, Grants.standard(), hooks, OPERATION, ISSUER);
        }

        @Provides
        @Singleton
        static ParcelTrackingTarget target(Environment environment) {
            return new ParcelTrackingTarget(environment);
        }

        @Provides
        @IntoSet
        static WorkflowContributor definitions() {
            return registry -> {
                registry.register(new Bounded());
                registry.register(new Ordinary());
            };
        }

        /** The stable identity of the exact relay origin and operation; any other origin gets the default one. */
        @Provides
        @Singleton
        static ServiceIdentityResolver resolver() {
            return origin -> ORIGIN_KIND.equals(origin.kind()) && OPERATION.equals(origin.reference())
                    ? SystemIdentities.internal(ISSUER)
                    : SystemIdentities.scheduledJob(origin.reference());
        }

        @Provides
        @IntoSet
        static ServiceContractContributor parcel(ParcelTrackingTarget target) {
            return config -> List.of(ServiceContractEntries.deployable()
                    .contract(Parcel.class)
                    .serviceInstance(target)
                    .name("parcel")
                    .operation(OPERATION)
                    .method(method(
                            OPERATION,
                            Track.class,
                            TransactionalMessageContext.class,
                            DispatchDeadline.class,
                            SecurityContext.class))
                    .payloadType(Track.class)
                    .returnType(Receipt.class)
                    .param("payload", ParamSource.PAYLOAD, Track.class)
                    .param("context", ParamSource.DISPATCH_CONTEXT, TransactionalMessageContext.class)
                    .param("deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .param("security", ParamSource.DISPATCH_CONTEXT, SecurityContext.class)
                    .done()
                    .deploymentOptions(config, "services", "parcel")
                    .build());
        }

        private static Method method(String name, Class<?>... parameters) {
            try {
                return Parcel.class.getMethod(name, parameters);
            } catch (NoSuchMethodException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    /** The graph of one node. */
    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                RelayGraph.Shared.class,
                dev.vertique.workflow.di.WorkflowRecordingConfigModule.class,
                RelayGraph.Infrastructure.class,
                ParcelModule.class,
                IdentitySnapshotReconstructionModule.class,
                SecurityEventsModule.class,
                dev.vertique.workflow.migration.WorkflowMigrationModule.class,
                dev.vertique.correlation.CorrelationContextModule.class
            })
    interface ComponentGraph extends RelayGraph.Graph {
        WorkflowExecutor executor();

        VerticleDeployer deployer();

        Set<VerticleDeployment> deployments();

        ServiceRequestSender sender();

        ServiceTargetResolver resolver();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            Builder parcelModule(ParcelModule module);

            ComponentGraph build();
        }
    }

    // --- Rows read back ---

    /**
     * A parcel as stored.
     *
     * @param tenant    its tenant
     * @param status    {@value #OPEN} or {@value #CLOSED}
     * @param scans     the number of committed changes
     * @param changedAt the database time of the last change, or {@code null}
     * @param lastOp    the operation id of the last change, or {@code null}
     */
    record ParcelRow(String tenant, String status, int scans, Instant changedAt, String lastOp) {}

    /**
     * A deduplicated outcome as stored.
     *
     * @param issuer      the issuer it is keyed by
     * @param tenant      the tenant it is keyed by
     * @param operation   the operation it is keyed by
     * @param operationId the operation id it is keyed by
     * @param outcome     {@value #APPLIED} for a committed change
     * @param result      the stored result
     */
    record DedupRow(
            String issuer, String tenant, String operation, String operationId, String outcome, String result) {}

    /**
     * One admitted visit.
     *
     * @param reference the parcel
     * @param instance  the workflow instance that waits
     * @param entryId   the id of the outbox row
     * @param carrier   the durable carrier of the row, which is the operation id of the call
     * @param admitted  the database time of the admission
     * @param deadline  the cutoff D
     * @param expiresAt the expiry E
     */
    record Visit(
            String reference,
            WorkflowInstanceId instance,
            long entryId,
            UUID carrier,
            Instant admitted,
            Instant deadline,
            Instant expiresAt) {}

    // --- A node ---

    /**
     * One node of the application over the shared database: a real graph with its own pool, hooks and, when it owns it,
     * its own Vert.x instance. Two nodes alive at the same time need two Vert.x instances.
     */
    static final class Node implements AutoCloseable {

        final Vertx vertx;
        final Pool pool;
        final ComponentGraph graph;
        final Hooks hooks = new Hooks();

        private final boolean ownsVertx;
        private final VertiqueApplicationHandle<?> application;
        private volatile boolean dropReplies;
        private volatile boolean relayRunning;
        private boolean closed;

        /**
         * Starts a node.
         *
         * @param vertx         the Vert.x instance of the node
         * @param ownsVertx     whether closing the node closes the Vert.x instance
         * @param db            the migrated database
         * @param executor      whether the node runs the workflow executor
         * @param relay         whether the node runs the outbox relay
         * @param sendTimeoutMs the time the relay waits for the reply of the service
         */
        Node(
                Vertx vertx,
                boolean ownsVertx,
                PostgresContainer db,
                boolean executor,
                boolean relay,
                long sendTimeoutMs) {
            this.vertx = vertx;
            this.ownsVertx = ownsVertx;
            PgConnectOptions options = RelayGraph.options(db);
            this.pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
            VertiqueApplicationHandle<?> started = null;
            ComponentGraph built;
            try {
                JsonObject config = RelayGraph.config(null);
                config.getJsonObject("workflow").getJsonObject("executor").put("enabled", executor || !relay);
                config.getJsonObject("inboxOutbox")
                        .getJsonObject("relay")
                        .put("instances", 1)
                        .put("batchSize", 10)
                        .put("leaseTimeoutMs", 600_000L)
                        .put("backoffBaseDelayMs", 3_600_000L)
                        .put("backoffMaxDelayMs", 3_600_000L);
                config.getJsonObject("workflow").put("recording", new JsonObject().put("lockTimeoutMs", 25_000L));
                config.put("services", new JsonObject().put("sendTimeoutMs", sendTimeoutMs));
                built = DaggerParcelDeadlineEffectGraph_ComponentGraph.builder()
                        .vertxModule(new VertxModule(vertx, config))
                        .infrastructure(new RelayGraph.Infrastructure(pool, options))
                        .parcelModule(new ParcelModule(hooks))
                        .build();
                started = await(RelayGraph.start(vertx, built));
                if (!executor && !relay) await(built.deployer().undeploy(WorkflowExecutor.DEPLOYMENT_NAME));
                if (!relay) await(built.deployer().undeploy(RELAY));
                await(pool.query("CREATE TABLE IF NOT EXISTS " + PARCELS + " (reference text PRIMARY KEY,"
                                + " tenant text NOT NULL, status text NOT NULL, scans int NOT NULL DEFAULT 0,"
                                + " changed_at timestamptz, last_operation text)")
                        .execute());
                await(pool.query("CREATE TABLE IF NOT EXISTS " + DEDUP + " (issuer text NOT NULL,"
                                + " tenant text NOT NULL, operation text NOT NULL, operation_id text NOT NULL,"
                                + " outcome text NOT NULL, result text NOT NULL,"
                                + " recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),"
                                + " PRIMARY KEY (issuer, tenant, operation, operation_id))")
                        .execute());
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
            this.relayRunning = relay;
            vertx.eventBus().<Object>addOutboundInterceptor(delivery -> {
                if (dropReplies && delivery.body() instanceof Result<?>) return;
                delivery.next();
            });
        }

        // --- Faults of the transport ---

        /** Loses every reply the service of this node sends while set, as a dropped acknowledgement is lost. */
        void dropReplies(boolean value) {
            dropReplies = value;
        }

        /** Takes the relay of this node down. */
        void pauseRelay() {
            if (!relayRunning) return;
            await(graph.deployer().undeploy(RELAY));
            relayRunning = false;
        }

        // --- Starting visits ---

        /**
         * Writes an open parcel of the tenant, starts a bounded call for it and waits until the call is admitted.
         * Set the hooks of the parcel before this call: the target can be reached as soon as it returns.
         *
         * @param reference     the parcel
         * @param tenant        the tenant of the parcel
         * @param within        the time from now to the cutoff
         * @param requestTenant the tenant the call claims, or blank
         */
        Visit begin(String reference, String tenant, Duration within, String requestTenant) {
            insertParcel(reference, tenant, OPEN, 0);
            Instant deadline = now().plus(within);
            WorkflowInstanceId id = start(
                    BOUNDED_DEFINITION,
                    new Start(reference, deadline.toString(), requestTenant == null ? "" : requestTenant),
                    reference);
            progress(id, "the admission of " + reference, () -> outbox(id) != null);
            Row entry = outbox(id);
            return new Visit(
                    reference,
                    id,
                    entry.getLong("id"),
                    entry.getUUID("carrier_id"),
                    instant(entry, "admitted_at"),
                    instant(entry, "deadline_at"),
                    instant(entry, "expires_at"));
        }

        /**
         * Writes an open parcel of the tenant and starts an ordinary call for it, which carries no cutoff.
         *
         * @return the workflow instance
         */
        WorkflowInstanceId beginOrdinary(String reference, String tenant) {
            insertParcel(reference, tenant, OPEN, 0);
            WorkflowInstanceId id = start(ORDINARY_DEFINITION, new Start(reference, "unused", ""), reference);
            progress(id, "the dispatch of " + reference, () -> outbox(id) != null);
            return id;
        }

        private WorkflowInstanceId start(String definition, Start payload, String reference) {
            StartCommand command = new StartCommand(
                    definition, Contract.class.getName(), payload, reference, null, null, null, null, null);
            return await(
                    pool.withTransaction(tx -> graph.transactionalOperations().start(command, tx)));
        }

        /**
         * Writes an ordinary row for the service the way an application does, with the given headers, in its own
         * transaction.
         *
         * @return the id of the row
         */
        long publishOrdinary(String reference, Map<String, String> headers) {
            OutboxEntry entry = OutboxEntry.builder()
                    .aggregateType("Parcel")
                    .aggregateId(reference)
                    .eventType(OPERATION)
                    .destinationType(DestinationType.SERVICE)
                    .destination(TARGET)
                    .payload(new Track(reference, ""))
                    .headers(headers)
                    .build();
            return await(inAmbientScope(() ->
                            pool.withTransaction(tx -> graph.outboxService().publish(tx, entry))))
                    .entryId();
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

        // --- Sending requests to the service ---

        /** Sends the request through the event bus to the service, as the relay does, and returns its reply. */
        Result<?> send(Forgery forgery) {
            Map<String, Object> context = new HashMap<>();
            context.put(
                    TransactionalMessageContext.class.getName(),
                    new TransactionalMessageContext(
                            forgery.messageId(), OPERATION, "Parcel", forgery.reference(), forgery.headers()));
            if (forgery.originKind() != null) {
                context.put(
                        DeferredExecutionOrigin.class.getName(),
                        DeferredExecutionOrigin.of(forgery.originKind(), forgery.originRef()));
            }
            if (forgery.control()) {
                context.put(
                        DispatchDeadline.class.getName(),
                        new DispatchDeadline(forgery.deadline(), forgery.expiresAt(), forgery.operationId()));
            }
            DispatchEnvelope<Track> envelope = DispatchEnvelope.of(
                    new Track(forgery.reference(), forgery.requestTenant()), DispatchMetadata.of(context));
            return await(graph.sender().send(graph.resolver().resolve(TARGET), envelope, 10_000));
        }

        // --- Parcels and outcomes ---

        /** Writes a parcel. */
        void insertParcel(String reference, String tenant, String status, int scans) {
            exec(
                    "INSERT INTO " + PARCELS + " (reference, tenant, status, scans, changed_at, last_operation)"
                            + " VALUES ($1, $2, $3, $4, CASE WHEN $4 > 0 THEN timestamptz '2000-01-01 00:00:00+00' END,"
                            + " CASE WHEN $4 > 0 THEN 'seeded' END)",
                    reference,
                    tenant,
                    status,
                    scans);
        }

        /** Closes the business of a parcel. */
        void closeParcel(String reference) {
            exec("UPDATE " + PARCELS + " SET status = '" + CLOSED + "' WHERE reference = $1", reference);
        }

        /** Writes a stored outcome, as an earlier effect would have left it. */
        void insertDedup(String tenant, String operationId, String outcome, String result) {
            exec(
                    "INSERT INTO " + DEDUP + " (issuer, tenant, operation, operation_id, outcome, result)"
                            + " VALUES ($1, $2, $3, $4, $5, $6)",
                    ISSUER,
                    tenant,
                    OPERATION,
                    operationId,
                    outcome,
                    result);
        }

        /** The parcel as stored. */
        ParcelRow parcel(String reference) {
            Row row = rows("SELECT * FROM " + PARCELS + " WHERE reference = $1", reference)
                    .getFirst();
            return new ParcelRow(
                    row.getString("tenant"),
                    row.getString("status"),
                    row.getInteger("scans"),
                    instant(row, "changed_at"),
                    row.getString("last_operation"));
        }

        /** The stored outcomes of one operation id. */
        List<DedupRow> dedup(String operationId) {
            return rows("SELECT * FROM " + DEDUP + " WHERE operation_id = $1", operationId).stream()
                    .map(row -> new DedupRow(
                            row.getString("issuer"),
                            row.getString("tenant"),
                            row.getString("operation"),
                            row.getString("operation_id"),
                            row.getString("outcome"),
                            row.getString("result")))
                    .toList();
        }

        /** Every stored outcome. */
        int dedupCount() {
            return rows("SELECT count(*) AS n FROM " + DEDUP)
                    .getFirst()
                    .getLong("n")
                    .intValue();
        }

        // --- The outbox and the workflow ---

        /** The outbox row of the visit, found by its workflow id header, or {@code null}. */
        Row outbox(WorkflowInstanceId id) {
            List<Row> found = rows(
                    "SELECT * FROM outbox WHERE headers->>'x-workflow-id' = $1",
                    id.value().toString());
            return found.isEmpty() ? null : found.getFirst();
        }

        Row row(long entryId) {
            return rows("SELECT * FROM outbox WHERE id = $1", entryId).getFirst();
        }

        /**
         * Whether the relay is done with the row for now: it was claimed, delivered and settled, either published or
         * returned for a later attempt.
         */
        boolean settled(long entryId) {
            Row row = row(entryId);
            String state = row.getString("state");
            return !"PROCESSING".equals(state) && ("PUBLISHED".equals(state) || row.getInteger("attempt") >= 1);
        }

        /** Whether the row was claimed strictly before its expiry, read on the database. */
        boolean claimedBeforeExpiry(Visit visit) {
            Row row = rows(
                            "SELECT claimed_at IS NULL OR claimed_at < expires_at AS timely FROM outbox WHERE id = $1",
                            visit.entryId())
                    .getFirst();
            return Boolean.TRUE.equals(row.getBoolean("timely"));
        }

        /** Makes a pending row due now, as an operator who shortens a retry delay would. */
        void makeAvailableNow(long entryId) {
            exec("UPDATE outbox SET available_at = NOW() WHERE id = $1 AND state = 'PENDING'", entryId);
        }

        String status(WorkflowInstanceId id) {
            List<Row> found = rows("SELECT status FROM workflow_instances WHERE id = $1", id.value());
            return found.isEmpty() ? null : found.getFirst().getString("status");
        }

        /** The result in the state of the instance. */
        String result(WorkflowInstanceId id) {
            Row row = rows("SELECT state_json FROM workflow_instances WHERE id = $1", id.value())
                    .getFirst();
            Object state = row.getValue("state_json");
            JsonObject json = state instanceof JsonObject object ? object : new JsonObject(String.valueOf(state));
            return json.getString("result");
        }

        /** The number of replies the instance has received. */
        int replies(WorkflowInstanceId id) {
            return rows(
                            "SELECT count(*) AS n FROM workflow_commands WHERE workflow_id = $1 AND kind = 'SIGNAL'",
                            id.value())
                    .getFirst()
                    .getLong("n")
                    .intValue();
        }

        // --- Time and waiting ---

        /** The database clock now. */
        Instant now() {
            return instant(rows("SELECT pg_catalog.clock_timestamp() AS now").getFirst(), "now");
        }

        /** Waits until the database clock has reached the instant. */
        void untilReaches(Instant instant) {
            until("the database clock to reach " + instant, () -> !now().isBefore(instant));
        }

        /** Waits until the target has reached the hook of the attempt. */
        void awaitArrival(String reference, int attempt) {
            try {
                hooks.arrived(reference, attempt)
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError("The target of " + reference + " never reached attempt " + attempt, e);
            }
        }

        /**
         * Polls a database predicate and fails at once, with the stored error of the instance, when the instance fails
         * before the predicate holds.
         */
        void progress(WorkflowInstanceId id, String label, BooleanSupplier predicate) {
            long deadline = System.nanoTime() + WAIT_LIMIT_NANOS;
            while (!predicate.getAsBoolean()) {
                List<Row> found = rows(
                        "SELECT status, error_type, error_message FROM workflow_instances WHERE id = $1", id.value());
                if (!found.isEmpty() && "FAILED".equals(found.getFirst().getString("status"))) {
                    throw new AssertionError("Failed while waiting for " + label + ": "
                            + found.getFirst().getString("error_type") + ": "
                            + found.getFirst().getString("error_message"));
                }
                if (System.nanoTime() >= deadline) throw new AssertionError("Timed out waiting for " + label);
                pause();
            }
        }

        /** Polls a database predicate, never for a fixed time, and fails when it does not hold in time. */
        void until(String label, BooleanSupplier predicate) {
            long deadline = System.nanoTime() + WAIT_LIMIT_NANOS;
            while (!predicate.getAsBoolean()) {
                if (System.nanoTime() >= deadline) throw new AssertionError("Timed out waiting for " + label);
                pause();
            }
        }

        private static void pause() {
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }

        // --- Reading the database ---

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

        static Instant instant(Row row, String column) {
            OffsetDateTime value = row.getOffsetDateTime(column);
            return value == null ? null : value.toInstant();
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                await(application.shutdown());
            } finally {
                try {
                    await(pool.close());
                } finally {
                    if (ownsVertx) await(vertx.close());
                }
            }
        }
    }

    static <T> T await(Future<T> future) {
        try {
            return future.toCompletionStage().toCompletableFuture().get(45, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Future failed", e);
        }
    }

    // --- Diagnostics ---

    /** Collects what every logger reports at information level or above while it is open, including the messages of the failures it carries. */
    static final class LogCapture implements AutoCloseable {
        private final ch.qos.logback.classic.Logger root =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        LogCapture() {
            appender.start();
            root.addAppender(appender);
        }

        /** Every message and failure message reported so far. */
        List<String> texts() {
            List<String> texts = new ArrayList<>();
            for (ILoggingEvent event : new ArrayList<>(appender.list)) {
                if (event.getLevel().toInt() < ch.qos.logback.classic.Level.INFO_INT) continue;
                texts.add(event.getFormattedMessage());
                texts.add(String.valueOf(event.getMDCPropertyMap()));
                for (IThrowableProxy failure = event.getThrowableProxy();
                        failure != null;
                        failure = failure.getCause()) {
                    texts.add(failure.getMessage());
                }
            }
            return texts;
        }

        @Override
        public void close() {
            root.detachAppender(appender);
            appender.stop();
        }
    }
}
