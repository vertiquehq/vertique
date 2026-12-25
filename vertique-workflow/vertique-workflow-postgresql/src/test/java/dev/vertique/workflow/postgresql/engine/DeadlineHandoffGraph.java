// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishObserver;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.TransactionalMessageContext;
import dev.vertique.services.ServiceContractContributor;
import dev.vertique.services.ServiceContractEntries;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.registry.WorkflowContributor;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * An application with the framework's own graph for a workflow executor, an outbox relay, the service handlers and a
 * parcel service whose tracking operation can take a delivery deadline, all over one migrated database.
 *
 * <p>The graph registers no handler of its own: the relay delivers through the handler set the framework composes. The
 * workflow's ordinary call goes to a staging operation whose row is parked by a database trigger, so that it never
 * answers the wait. Tests write the expiring row themselves, an ordinary SERVICE entry with an expiry published
 * through the outbox service, and store its cutoff on the wait, as a bounded call would leave them.
 */
final class DeadlineHandoffGraph implements AutoCloseable {

    /** The definition that waits for the reply of its staging call. */
    static final String DEFINITION = "parcel-handoff";

    /** The ordinary operation the workflow calls; its row is parked and never delivered. */
    static final String STAGE = "parcel.stage";

    /** The operation that can take a delivery deadline; the bounded rows target it. */
    static final String TRACK = "parcel.track";

    /** The operation name of {@link #TRACK}, the event type of the ordinary rows that target it. */
    static final String TRACK_OPERATION = "track";

    /** The operation that cannot take a delivery deadline; an expiring row with a reply handle must never reach it. */
    static final String UNTRACKED = "parcel.untracked";

    /** The operation name of {@link #UNTRACKED}. */
    static final String UNTRACKED_OPERATION = "untracked";

    private static final String PARK_TRIGGER = "deadline_handoff_park";

    /**
     * Request of both operations.
     *
     * @param reference the label of the visit
     */
    record Probe(String reference) {}

    /**
     * Reply of both operations.
     *
     * @param reference the label of the visit
     */
    record Tracking(String reference) {}

    /**
     * State of the workflow.
     *
     * @param reference the label of the visit
     * @param result    the reply or the route the workflow took
     */
    record State(String reference, String result) {}

    /** Contract of the workflow; it takes no signals. */
    interface Contract {}

    /** The service the graph deploys. */
    interface Parcel {
        Future<Tracking> stage(Probe request);

        Future<Tracking> track(Probe request, TransactionalMessageContext context, DispatchDeadline deadline);

        Future<Tracking> untracked(Probe request, TransactionalMessageContext context);
    }

    /**
     * What the graph varies between tests.
     *
     * @param instances      the number of relay instances
     * @param batchSize      the claims one relay takes at once, which is its capacity
     * @param lockTimeoutMs  the wait for the instance execution lock and, from it, for the row lock of a check
     * @param leaseTimeoutMs the lease of a claim; longer than any test, so that only an explicit reclaim recovers
     * @param backoffMs      the first retry delay and its cap, long enough that only an explicit pull-forward retries
     */
    record Settings(int instances, int batchSize, long lockTimeoutMs, long leaseTimeoutMs, long backoffMs) {

        /** One relay with room for several claims, a generous lock wait, a long lease and a long retry delay. */
        static Settings standard() {
            return new Settings(1, 10, 25_000L, 600_000L, 3_600_000L);
        }

        Settings withInstances(int value) {
            return new Settings(value, batchSize, lockTimeoutMs, leaseTimeoutMs, backoffMs);
        }

        Settings withBatchSize(int value) {
            return new Settings(instances, value, lockTimeoutMs, leaseTimeoutMs, backoffMs);
        }

        Settings withLockTimeoutMs(long value) {
            return new Settings(instances, batchSize, value, leaseTimeoutMs, backoffMs);
        }
    }

    /**
     * The parcel service. Every call is recorded before it is answered, with the entry it came from and the deadline
     * it carried, if any. A test scripts the answer of a visit by its label: by default the call succeeds at once.
     */
    @Singleton
    static final class ParcelService implements Parcel {

        /**
         * One entry into the tracking operation.
         *
         * @param reference the label of the visit
         * @param messageId the id of the outbox row the call came from
         * @param deadline  the deadline value the call carried, or {@code null}
         */
        record Call(String reference, long messageId, DispatchDeadline deadline) {

            /** The key an idempotent target would deduplicate by: the operation id, or the row when none came. */
            String operationKey() {
                return deadline == null
                        ? "row-" + messageId
                        : deadline.operationId().toString();
            }
        }

        private final List<Call> calls = new CopyOnWriteArrayList<>();
        private final Set<String> applied = ConcurrentHashMap.newKeySet();
        private final ConcurrentMap<String, Integer> effects = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, Function<Integer, Future<Tracking>>> scripts = new ConcurrentHashMap<>();

        @Inject
        ParcelService() {}

        /** Answers the n-th call of a visit with the script's result instead of a success. */
        void script(String reference, Function<Integer, Future<Tracking>> script) {
            scripts.put(reference, script);
        }

        /** Holds every call of a visit until the returned promise completes. */
        Promise<Tracking> hold(String reference) {
            Promise<Tracking> held = Promise.promise();
            scripts.put(reference, ignored -> held.future());
            return held;
        }

        /** The calls of a visit, in the order they entered. */
        List<Call> calls(String reference) {
            return calls.stream()
                    .filter(call -> call.reference().equals(reference))
                    .toList();
        }

        /** The calls of a visit that an idempotent target would apply: one per operation key. */
        long appliedEffects(String reference) {
            return effects.getOrDefault(reference, 0);
        }

        @Override
        public Future<Tracking> stage(Probe request) {
            return Future.failedFuture("The staging call is parked and never delivered");
        }

        @Override
        public Future<Tracking> track(Probe request, TransactionalMessageContext context, DispatchDeadline deadline) {
            int number;
            synchronized (this) {
                Call call = new Call(request.reference(), context.messageId(), deadline);
                if (applied.add(call.operationKey())) {
                    effects.merge(call.reference(), 1, Integer::sum);
                }
                calls.add(call);
                number = calls(request.reference()).size();
            }
            Function<Integer, Future<Tracking>> script = scripts.get(request.reference());
            return script == null ? Future.succeededFuture(new Tracking(request.reference())) : script.apply(number);
        }

        @Override
        public Future<Tracking> untracked(Probe request, TransactionalMessageContext context) {
            synchronized (this) {
                calls.add(new Call(request.reference(), context.messageId(), null));
            }
            return Future.succeededFuture(new Tracking(request.reference()));
        }
    }

    /** Records every completed attempt the relay reports, as an application's observer would. */
    @Singleton
    static final class Observed implements OutboxPublishObserver {
        private final List<OutboxPublishCompletedEvent> events = new CopyOnWriteArrayList<>();

        @Inject
        Observed() {}

        @Override
        public void onPublishCompleted(OutboxPublishCompletedEvent event, OutboxEnvelope envelope) {
            events.add(event);
        }

        /** The events of one outbox row, in the order they were reported. */
        List<OutboxPublishCompletedEvent> forEntry(long entryId) {
            return events.stream()
                    .filter(event -> event.entryId().equals(Long.toString(entryId)))
                    .toList();
        }
    }

    /** Waits for the reply of its staging call; the wait is where every bounded row of a test attaches. */
    static final class ParcelDefinition implements WorkflowDefinition<State, Contract> {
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
            return DEFINITION;
        }

        @Override
        public long definitionVersion() {
            return 1;
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Probe.class, probe -> new State(probe.reference(), null)).initialStep("probe");
            wf.call("probe", STAGE, state -> new Probe(state.reference()))
                    .onReply(Tracking.class, (state, reply) -> new State(state.reference(), reply.reference()))
                    .toStepOnReply("done")
                    .onFailure((state, failure) ->
                            new State(state.reference(), failure.reason() + ":" + failure.attempts()))
                    .toStepOnFailure("failed")
                    .timeoutAfter(Duration.ofHours(1))
                    .onTimeout(state -> new State(state.reference(), "timeout"))
                    .toStepOnTimeout("timed");
            wf.complete("done");
            wf.complete("failed");
            wf.complete("timed");
        }
    }

    @Module
    static class ParcelModule {
        @Provides
        @IntoSet
        static WorkflowContributor workflow() {
            return registry -> registry.register(new ParcelDefinition());
        }

        @Provides
        @IntoSet
        static OutboxPublishObserver observer(Observed observed) {
            return observed;
        }

        @Provides
        @IntoSet
        static ServiceContractContributor parcel(ParcelService service) {
            return config -> List.of(ServiceContractEntries.deployable()
                    .contract(Parcel.class)
                    .serviceInstance(service)
                    .name("parcel")
                    .operation("stage")
                    .method(method("stage", Probe.class))
                    .payloadType(Probe.class)
                    .returnType(Tracking.class)
                    .param("payload", ParamSource.PAYLOAD, Probe.class)
                    .done()
                    .operation("track")
                    .method(method("track", Probe.class, TransactionalMessageContext.class, DispatchDeadline.class))
                    .payloadType(Probe.class)
                    .returnType(Tracking.class)
                    .param("payload", ParamSource.PAYLOAD, Probe.class)
                    .param("context", ParamSource.DISPATCH_CONTEXT, TransactionalMessageContext.class)
                    .param("deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .done()
                    .operation("untracked")
                    .method(method("untracked", Probe.class, TransactionalMessageContext.class))
                    .payloadType(Probe.class)
                    .returnType(Tracking.class)
                    .param("payload", ParamSource.PAYLOAD, Probe.class)
                    .param("context", ParamSource.DISPATCH_CONTEXT, TransactionalMessageContext.class)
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

    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                RelayGraph.Shared.class,
                dev.vertique.workflow.di.WorkflowRecordingConfigModule.class,
                RelayGraph.Infrastructure.class,
                ParcelModule.class,
                dev.vertique.workflow.migration.WorkflowMigrationModule.class,
                dev.vertique.correlation.CorrelationContextModule.class
            })
    interface ComponentGraph extends RelayGraph.Graph {
        OutboxRepository outboxRepository();

        ParcelService parcelService();

        Observed observed();

        Set<OutboxDestinationHandler> destinationHandlers();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            ComponentGraph build();
        }
    }

    final Vertx vertx;
    final Pool pool;
    final ComponentGraph graph;
    final VertiqueApplicationHandle<?> application;

    DeadlineHandoffGraph(Vertx vertx, PostgresContainer db, Settings settings) {
        this.vertx = vertx;
        PgConnectOptions options = RelayGraph.options(db);
        pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
        JsonObject config = RelayGraph.config(null);
        config.getJsonObject("inboxOutbox")
                .getJsonObject("relay")
                .put("instances", settings.instances())
                .put("batchSize", settings.batchSize())
                .put("leaseTimeoutMs", settings.leaseTimeoutMs())
                .put("backoffBaseDelayMs", settings.backoffMs())
                .put("backoffMaxDelayMs", settings.backoffMs());
        config.getJsonObject("workflow")
                .put("recording", new JsonObject().put("lockTimeoutMs", settings.lockTimeoutMs()));
        config.put("services", new JsonObject().put("sendTimeoutMs", 10_000L));
        graph = DaggerDeadlineHandoffGraph_ComponentGraph.builder()
                .vertxModule(new VertxModule(vertx, config))
                .infrastructure(new RelayGraph.Infrastructure(pool, options))
                .build();
        try {
            application = await(RelayGraph.start(vertx, graph));
            await(pool.query("""
                    CREATE OR REPLACE FUNCTION %1$s() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF NEW.destination = '%2$s' THEN NEW.available_at := NOW() + interval '1 day'; END IF;
                        RETURN NEW;
                    END $$
                    """.formatted(PARK_TRIGGER, STAGE)).execute());
            await(pool.query("DROP TRIGGER IF EXISTS " + PARK_TRIGGER + " ON outbox")
                    .execute());
            await(pool.query("CREATE TRIGGER " + PARK_TRIGGER
                            + " BEFORE INSERT ON outbox FOR EACH ROW EXECUTE FUNCTION " + PARK_TRIGGER + "()")
                    .execute());
        } catch (RuntimeException | Error e) {
            await(pool.close());
            throw e;
        }
    }

    /** Starts one instance of the workflow; its staging row is parked and its wait stays open. */
    WorkflowInstanceId start(String reference) {
        var command = new StartCommand(
                DEFINITION, Contract.class.getName(), new Probe(reference), reference, null, null, null, null, null);
        return await(pool.withTransaction(tx -> graph.transactionalOperations().start(command, tx)));
    }

    static <T> T await(Future<T> future) {
        try {
            return future.toCompletionStage().toCompletableFuture().get(45, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Future failed", e);
        }
    }

    @Override
    public void close() {
        try {
            try {
                await(pool.query("DROP TRIGGER IF EXISTS " + PARK_TRIGGER + " ON outbox")
                        .execute());
                await(pool.query("DROP FUNCTION IF EXISTS " + PARK_TRIGGER + "()")
                        .execute());
            } finally {
                await(application.shutdown());
            }
        } finally {
            await(pool.close());
        }
    }
}
