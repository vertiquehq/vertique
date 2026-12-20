// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.engine.WorkflowEngineHandle;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowView;
import dev.vertique.workflow.plan.DefaultRaceSafetyTargetRegistry;
import dev.vertique.workflow.plan.RaceSafetyTargetContributor;
import dev.vertique.workflow.plan.ServiceDispatchNode;
import dev.vertique.workflow.plan.WorkflowNode;
import dev.vertique.workflow.plan.WorkflowPlanValidator;
import dev.vertique.workflow.postgresql.repository.PgBranchTokenRepository;
import dev.vertique.workflow.postgresql.repository.PgJoinStateRepository;
import dev.vertique.workflow.postgresql.repository.PgWorkflowDedupRepository;
import dev.vertique.workflow.postgresql.repository.PgWorkflowHistoryRepository;
import dev.vertique.workflow.postgresql.repository.PgWorkflowInstanceRepository;
import dev.vertique.workflow.postgresql.tasks.PgTaskStore;
import dev.vertique.workflow.postgresql.timer.PgTimerStore;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.RegisteredDefinitionClass;
import dev.vertique.workflow.registry.RuntimeWorkflow;
import dev.vertique.workflow.registry.WorkflowRegistry;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import dev.vertique.workflow.sideeffect.IntentKind;
import dev.vertique.workflow.sideeffect.RecorderResult;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectRecorder;
import dev.vertique.workflow.state.WorkflowEntryType;
import dev.vertique.workflow.state.WorkflowHistoryEntry;
import dev.vertique.workflow.state.WorkflowStatus;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Verifies that a stack whose recorder only knows the ordinary service call refuses a bounded call before anything is
 * recorded.
 *
 * <p>The engine here is wired with a recorder that counts every service intent it is offered and has no way to bound a
 * call. Direct and dynamic entry must fail before recording, including a jump into the synthetic reply wait.
 * A bounded branch is invalid at registration. Ordinary calls remain legal in all three placements.
 *
 * <p>Registration is the first guard and the engine is the second. A second engine, over a registry that serves one
 * valid ordinary fork with the bounded dispatch of the parcel graph in place of its first branch call, proves that the
 * engine itself refuses a bounded branch entry that registration did not stop.
 *
 * <p>The class allows 60 seconds per test: each test starts an instance, lets the executor of a real database run it to
 * idle, and then reads the rows it left.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class DeadlineGuardIT {

    private static final Duration IDLE_TIMEOUT = Duration.ofSeconds(20);
    private static final long CUTOFF_SECONDS =
            Instant.parse("2030-01-02T12:00:00Z").getEpochSecond();

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("workflow_deadline_guard_test")
            .withMigration("classpath:db/migration/workflow");

    static Pool pool;
    static WorkflowEngineHandle engine;

    /** An engine whose registry hands the engine a bounded dispatch where the registered plan holds an ordinary one. */
    static WorkflowEngineHandle runtimeEngine;

    static BoundedDispatchRegistry boundedRegistry;

    /** The only recorder of service intents: the ordinary kind, counting what it is offered. */
    static final OrdinaryRecorder recorder = new OrdinaryRecorder();

    record Start(String reference) {}

    record Parcel(String reference, long cutoffSeconds, String phase) {}

    record Tracking(String code) {}

    interface Contract {}

    /** A recorder of the ordinary service call: it has no operation that takes a deadline or a budget. */
    static final class OrdinaryRecorder implements WorkflowSideEffectRecorder<SqlClient> {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public IntentKind kind() {
            return IntentKind.SERVICE;
        }

        @Override
        public Future<RecorderResult> record(WorkflowSideEffectIntent intent, SqlClient tx) {
            calls.incrementAndGet();
            return Future.succeededFuture(RecorderResult.empty());
        }
    }

    /** A definition over the parcel state; each subclass declares one graph under its own id. */
    abstract static class Graph implements WorkflowDefinition<Parcel, Contract> {
        private final String id;
        private final String initialStep;

        Graph(String id, String initialStep) {
            this.id = id;
            this.initialStep = initialStep;
        }

        abstract void body(WorkflowBuilder<Parcel> wf);

        @Override
        public Class<Contract> contract() {
            return Contract.class;
        }

        @Override
        public Class<Parcel> stateType() {
            return Parcel.class;
        }

        @Override
        public String definitionId() {
            return id;
        }

        @Override
        public long definitionVersion() {
            return 1L;
        }

        @Override
        public void define(WorkflowBuilder<Parcel> wf) {
            wf.init(Start.class, start -> new Parcel(start.reference(), CUTOFF_SECONDS, "new"))
                    .initialStep(initialStep);
            body(wf);
        }
    }

    private static WorkflowBuilder<Parcel>.SignalWaitWithNextStep replies(WorkflowBuilder<Parcel>.CallBuilder call) {
        return call.onReply(
                        Tracking.class,
                        (state, tracking) -> new Parcel(state.reference(), state.cutoffSeconds(), "tracked"))
                .toStepOnReply("received")
                .onFailure((state, failure) -> new Parcel(state.reference(), state.cutoffSeconds(), "failed"))
                .toStepOnFailure("unavailable");
    }

    private static void finish(WorkflowBuilder<Parcel>.SignalWaitWithNextStep tail) {
        tail.timeoutAfter(Duration.ofSeconds(30))
                .onTimeout(state -> new Parcel(state.reference(), state.cutoffSeconds(), "timed-out"))
                .toStepOnTimeout("noReply");
    }

    private static void boundedCall(WorkflowBuilder<Parcel> wf) {
        finish(replies(wf.call("probe", "parcel.track", state -> state.reference())
                .before(state -> Instant.ofEpochSecond(state.cutoffSeconds()), "closed")));
    }

    private static void terminals(WorkflowBuilder<Parcel> wf) {
        wf.complete("received");
        wf.complete("unavailable");
        wf.complete("noReply");
        wf.complete("closed");
    }

    private static void ordinaryCall(WorkflowBuilder<Parcel> wf) {
        finish(replies(wf.call("probe", "parcel.track", state -> state.reference())));
    }

    private static void branchOver(WorkflowBuilder<Parcel> wf) {
        wf.fork("fork").branch("a", "probe").branch("b", "side").join("join");
        wf.complete("side");
        terminals(wf);
        wf.join("join").allRequired((state, results) -> state).toStep("joined").endJoin();
        wf.complete("joined");
    }

    /** The bounded call is the initial step. */
    static final class Direct extends Graph {
        Direct() {
            super("deadline-direct", "probe");
        }

        @Override
        void body(WorkflowBuilder<Parcel> wf) {
            boundedCall(wf);
            terminals(wf);
        }
    }

    /** An opaque decision picks the bounded call at run time. */
    static final class Dynamic extends Graph {
        Dynamic() {
            super("deadline-dynamic", "route");
        }

        @Override
        void body(WorkflowBuilder<Parcel> wf) {
            wf.decide("route", state -> "probe");
            boundedCall(wf);
            terminals(wf);
        }
    }

    /** An opaque decision enters the reply wait of the bounded call without its dispatch. */
    static final class OpaqueReplyEntry extends Graph {
        OpaqueReplyEntry() {
            super("deadline-opaque-reply", "route");
        }

        @Override
        void body(WorkflowBuilder<Parcel> wf) {
            wf.decide("route", state -> "probe.reply");
            boundedCall(wf);
            terminals(wf);
        }
    }

    /** The first branch starts with a bounded call. */
    static final class Branch extends Graph {
        Branch() {
            super("deadline-branch", "fork");
        }

        @Override
        void body(WorkflowBuilder<Parcel> wf) {
            boundedCall(wf);
            branchOver(wf);
        }
    }

    /** The same shape as {@link Direct} with an ordinary call. */
    static final class Ordinary extends Graph {
        Ordinary() {
            super("deadline-ordinary", "probe");
        }

        @Override
        void body(WorkflowBuilder<Parcel> wf) {
            ordinaryCall(wf);
            terminals(wf);
        }
    }

    /** The same shape as {@link Dynamic} with an ordinary call. */
    static final class OrdinaryDynamic extends Graph {
        OrdinaryDynamic() {
            super("deadline-ordinary-dynamic", "route");
        }

        @Override
        void body(WorkflowBuilder<Parcel> wf) {
            wf.decide("route", state -> "probe");
            ordinaryCall(wf);
            terminals(wf);
        }
    }

    /** The same shape as {@link Branch} with an ordinary call. */
    static final class OrdinaryBranch extends Graph {
        OrdinaryBranch() {
            super("deadline-ordinary-branch", "fork");
        }

        @Override
        void body(WorkflowBuilder<Parcel> wf) {
            ordinaryCall(wf);
            branchOver(wf);
        }
    }

    /** The same shape as {@link OrdinaryBranch}, valid, under the id whose first branch call the registry bounds. */
    static final class RuntimeBranch extends Graph {
        RuntimeBranch() {
            super("deadline-runtime-branch", "fork");
        }

        @Override
        void body(WorkflowBuilder<Parcel> wf) {
            ordinaryCall(wf);
            branchOver(wf);
        }
    }

    /**
     * Serves the plan of one registered definition with its ordinary call replaced, in the node lookup the engine
     * reads, by a bounded dispatch that carries a deadline compiled from the parcel graph. Every other definition, and
     * every other lookup, is the delegate's own. It counts the lookups of the call step it answered with the bounded
     * dispatch, which shows that the engine met it.
     */
    static final class BoundedDispatchRegistry implements WorkflowRegistry {
        private final DefaultWorkflowRegistry delegate;
        private final String boundedDefinitionId;
        private final String callStepId;
        private final ServiceDispatchNode.Deadline deadline;
        private final AtomicInteger served = new AtomicInteger();

        BoundedDispatchRegistry(
                DefaultWorkflowRegistry delegate,
                String boundedDefinitionId,
                String callStepId,
                ServiceDispatchNode.Deadline deadline) {
            this.delegate = delegate;
            this.boundedDefinitionId = boundedDefinitionId;
            this.callStepId = callStepId;
            this.deadline = deadline;
        }

        /** How many times the engine read the call step from the plan and was given the bounded dispatch. */
        int served() {
            return served.get();
        }

        void forgetServed() {
            served.set(0);
        }

        private RuntimeWorkflow serve(RuntimeWorkflow runtime) {
            if (!boundedDefinitionId.equals(runtime.plan().definitionId())) {
                return runtime;
            }
            ServiceDispatchNode ordinary =
                    (ServiceDispatchNode) runtime.nodeById().get(callStepId);
            Map<String, WorkflowNode> nodes = new HashMap<>(runtime.nodeById());
            nodes.put(
                    callStepId,
                    new ServiceDispatchNode(
                            ordinary.stepId(),
                            ordinary.targetId(),
                            ordinary.payloadCallbackId(),
                            ordinary.compensationStepId(),
                            ordinary.nextStepId(),
                            deadline));
            Map<String, WorkflowNode> lookup = new AbstractMap<>() {
                @Override
                public WorkflowNode get(Object key) {
                    if (callStepId.equals(key)) {
                        served.incrementAndGet();
                    }
                    return nodes.get(key);
                }

                @Override
                public boolean containsKey(Object key) {
                    return nodes.containsKey(key);
                }

                @Override
                public Set<Entry<String, WorkflowNode>> entrySet() {
                    return nodes.entrySet();
                }
            };
            return new RuntimeWorkflow(
                    runtime.plan(),
                    runtime.contractName(),
                    runtime.definitionScopeKey(),
                    runtime.stateType(),
                    runtime.startPayloadType(),
                    runtime.initialState(),
                    runtime.signalPayloadTypes(),
                    runtime.callbacks(),
                    lookup,
                    runtime.compensationByForwardStepId());
        }

        @Override
        public void register(WorkflowDefinition<?, ?> def) {
            delegate.register(def);
        }

        @Override
        public RuntimeWorkflow resolve(DefinitionKey key) {
            return serve(delegate.resolve(key));
        }

        @Override
        public Optional<RuntimeWorkflow> find(DefinitionKey key) {
            return delegate.find(key).map(this::serve);
        }

        @Override
        public Future<RuntimeWorkflow> load(DefinitionKey key) {
            return delegate.load(key).map(this::serve);
        }

        @Override
        public Optional<RegisteredDefinitionClass> definitionClass(Class<?> definitionClass) {
            return delegate.definitionClass(definitionClass);
        }

        @Override
        public Collection<RuntimeWorkflow> codeDefinitions() {
            return delegate.codeDefinitions();
        }
    }

    private static final Graph DIRECT = new Direct();
    private static final Graph DYNAMIC = new Dynamic();
    private static final Graph OPAQUE_REPLY_ENTRY = new OpaqueReplyEntry();
    private static final Graph BRANCH = new Branch();
    private static final Graph ORDINARY = new Ordinary();
    private static final Graph ORDINARY_DYNAMIC = new OrdinaryDynamic();
    private static final Graph ORDINARY_BRANCH = new OrdinaryBranch();
    private static final Graph RUNTIME_BRANCH = new RuntimeBranch();

    private static WorkflowDefinitionException branchRefusal;

    @BeforeAll
    static void setUp(Vertx vertx, VertxTestContext ctx) {
        DbPoolConfig config = db.toPoolConfig();
        pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(10))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password()))
                .using(vertx)
                .build();

        PgDbExceptionMapper mapper = new PgDbExceptionMapper();
        WorkflowPlanValidator validator =
                new WorkflowPlanValidator(new DefaultRaceSafetyTargetRegistry(Set.<RaceSafetyTargetContributor>of()));
        DefaultWorkflowRegistry registry = new DefaultWorkflowRegistry(validator);
        for (Graph graph : List.of(DIRECT, ORDINARY, DYNAMIC, OPAQUE_REPLY_ENTRY, ORDINARY_DYNAMIC, ORDINARY_BRANCH)) {
            registry.register(graph);
        }
        branchRefusal = null;
        try {
            registry.register(BRANCH);
        } catch (WorkflowDefinitionException refused) {
            branchRefusal = refused;
        }

        engine = PgWorkflowEngineTestSupport.create(
                pool,
                registry,
                new PgWorkflowInstanceRepository(pool, mapper),
                new PgWorkflowHistoryRepository(pool, mapper),
                new PgWorkflowDedupRepository(pool, mapper),
                Set.<WorkflowSideEffectRecorder<SqlClient>>of(recorder),
                Set.of(IntentKind.WORKFLOW_EVENT),
                new PgTimerStore(mapper),
                new PgTaskStore(pool, mapper),
                Clock.systemUTC(),
                new PgBranchTokenRepository(pool, mapper),
                new PgJoinStateRepository(pool, mapper));

        // The second engine: the registered plan of RUNTIME_BRANCH is a valid ordinary fork, and the registry serves it
        // with the bounded dispatch the parcel graph compiles for its own first step. ORDINARY_BRANCH is registered
        // unchanged, so the same wiring is shown to record an ordinary branch call.
        DefinitionKey direct = new DefinitionKey(WorkflowScopes.DEFAULT, DIRECT.definitionId(), 1L);
        ServiceDispatchNode boundedCall =
                (ServiceDispatchNode) registry.resolve(direct).nodeById().get("probe");
        assertThat(boundedCall.deadline())
                .as("deadline compiled for the direct bounded call")
                .isNotNull();
        DefaultWorkflowRegistry runtimeRegistry = new DefaultWorkflowRegistry(validator);
        runtimeRegistry.register(RUNTIME_BRANCH);
        runtimeRegistry.register(ORDINARY_BRANCH);
        boundedRegistry = new BoundedDispatchRegistry(
                runtimeRegistry, RUNTIME_BRANCH.definitionId(), "probe", boundedCall.deadline());
        runtimeEngine = PgWorkflowEngineTestSupport.create(
                pool,
                boundedRegistry,
                new PgWorkflowInstanceRepository(pool, mapper),
                new PgWorkflowHistoryRepository(pool, mapper),
                new PgWorkflowDedupRepository(pool, mapper),
                Set.<WorkflowSideEffectRecorder<SqlClient>>of(recorder),
                Set.of(IntentKind.WORKFLOW_EVENT),
                new PgTimerStore(mapper),
                new PgTaskStore(pool, mapper),
                Clock.systemUTC(),
                new PgBranchTokenRepository(pool, mapper),
                new PgJoinStateRepository(pool, mapper));
        ctx.completeNow();
    }

    @BeforeEach
    void clearRowsAndCounts(VertxTestContext ctx) {
        WorkflowTestTables.truncating(
                        pool,
                        "TRUNCATE TABLE workflow_branch_tokens, workflow_join_states, workflow_signal_waits,"
                                + " workflow_timers, workflow_history, workflow_dedup, workflow_instances"
                                + " RESTART IDENTITY CASCADE")
                .execute()
                .onSuccess(rows -> {
                    recorder.calls.set(0);
                    boundedRegistry.forgetServed();
                    ctx.completeNow();
                })
                .onFailure(ctx::failNow);
    }

    @AfterAll
    static void tearDown(VertxTestContext ctx) {
        if (pool == null) {
            ctx.completeNow();
        } else {
            pool.close().onSuccess(ignored -> ctx.completeNow()).onFailure(ctx::failNow);
        }
    }

    /** What a run left behind. */
    private record Observed(WorkflowView view, long waits, long timers) {
        List<WorkflowEntryType> history() {
            return view.recentHistory().stream()
                    .map(WorkflowHistoryEntry::entryType)
                    .toList();
        }
    }

    private static Future<Long> count(String table) {
        return pool.query("SELECT count(*) AS n FROM " + table)
                .execute()
                .map(rows -> rows.iterator().next().getLong("n"));
    }

    /** Starts one instance of the graph, waits until its executor has nothing left to run, and reads what remains. */
    private static Future<Observed> run(Graph graph) {
        return run(engine, graph);
    }

    private static Future<Observed> run(WorkflowEngineHandle target, Graph graph) {
        StartCommand command = new StartCommand(
                graph.definitionId(),
                Contract.class.getName(),
                new Start("P7"),
                UUID.randomUUID().toString(),
                null,
                null,
                null,
                null,
                null);
        return target.start(command)
                .compose(id ->
                        target.executionProbe().awaitIdle(id, IDLE_TIMEOUT).map(idle -> id))
                .compose(id -> target.query(id))
                .compose(view -> count("workflow_signal_waits")
                        .compose(waits -> count("workflow_timers").map(timers -> new Observed(view, waits, timers))));
    }

    /** The recorder was not offered anything and no wait or timer was opened, in the order a failing run reveals. */
    private static void assertNothingRecorded(Observed seen) {
        assertThat(recorder.calls)
                .as("service intents offered to the ordinary recorder")
                .hasValue(0);
        assertThat(seen.waits()).as("open reply waits").isZero();
        assertThat(seen.timers()).as("timers").isZero();
        assertThat(seen.history()).as("history").doesNotContain(WorkflowEntryType.SIDE_EFFECT_RECORDED);
    }

    private static void assertInstanceFailed(Observed seen) {
        assertThat(seen.view().instance().status()).isEqualTo(WorkflowStatus.FAILED);
        assertThat(seen.view().instance().errorType()).isNotBlank();
    }

    @Test
    @DisplayName("an ordinary-only stack refuses a bounded call entered directly, before recording")
    void rejectIncapableStack(VertxTestContext ctx) {
        run(DIRECT)
                .onSuccess(seen -> ctx.verify(() -> {
                    assertNothingRecorded(seen);
                    assertInstanceFailed(seen);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @Test
    @DisplayName("an ordinary-only stack refuses a bounded call chosen by an opaque decision, before recording")
    void rejectIncapableStackAtDynamicEntry(VertxTestContext ctx) {
        run(DYNAMIC)
                .onSuccess(seen -> ctx.verify(() -> {
                    assertNothingRecorded(seen);
                    assertInstanceFailed(seen);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @Test
    @DisplayName("a bounded branch is rejected at registration, before recording")
    void rejectIncapableStackAtBranchEntry(VertxTestContext ctx) {
        assertThat(branchRefusal).as("bounded branch must fail registration").isNotNull();
        assertThat(branchRefusal).hasMessageContaining("probe").hasMessageMatching("(?is).*branch.*");
        assertThat(recorder.calls).hasValue(0);
        count("workflow_signal_waits")
                .compose(waits -> count("workflow_timers").map(timers -> List.of(waits, timers)))
                .onSuccess(counts -> ctx.verify(() -> {
                    assertThat(counts).containsExactly(0L, 0L);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @Test
    @DisplayName("the engine refuses a bounded branch entry that registration did not stop, before recording")
    void rejectBoundedBranchEntryAtRuntime(VertxTestContext ctx) {
        run(runtimeEngine, RUNTIME_BRANCH)
                .onSuccess(seen -> ctx.verify(() -> {
                    assertThat(boundedRegistry.served())
                            .as("reads of the bounded call step by the engine")
                            .isPositive();
                    assertNothingRecorded(seen);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @Test
    @DisplayName("an ordinary branch call on the engine of the bounded registry is recorded once")
    void ordinaryBranchOnTheBoundedRegistryIsStillRecorded(VertxTestContext ctx) {
        run(runtimeEngine, ORDINARY_BRANCH)
                .onSuccess(seen -> ctx.verify(() -> {
                    assertThat(boundedRegistry.served())
                            .as("reads of the bounded call step by the engine")
                            .isZero();
                    assertThat(recorder.calls)
                            .as("service intents offered to the ordinary recorder")
                            .hasValue(1);
                    assertThat(seen.waits()).as("open reply waits").isEqualTo(1L);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @Test
    @DisplayName("a decision cannot enter the reply wait of a bounded call without its dispatch")
    void rejectOpaqueEntryIntoTheReplyWait(VertxTestContext ctx) {
        run(OPAQUE_REPLY_ENTRY)
                .onSuccess(seen -> ctx.verify(() -> {
                    assertNothingRecorded(seen);
                    assertInstanceFailed(seen);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @Test
    @DisplayName("an ordinary call chosen by an opaque decision is recorded once, as before")
    void ordinaryDecisionEntryIsStillRecorded(VertxTestContext ctx) {
        run(ORDINARY_DYNAMIC)
                .onSuccess(seen -> ctx.verify(() -> {
                    assertThat(recorder.calls)
                            .as("service intents offered to the ordinary recorder")
                            .hasValue(1);
                    assertThat(seen.waits()).as("open reply waits").isEqualTo(1L);
                    assertThat(seen.history()).contains(WorkflowEntryType.SIDE_EFFECT_RECORDED);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @Test
    @DisplayName("an ordinary branch call is recorded once")
    void ordinaryBranchEntryIsStillRecorded(VertxTestContext ctx) {
        run(ORDINARY_BRANCH)
                .onSuccess(seen -> ctx.verify(() -> {
                    assertThat(recorder.calls)
                            .as("service intents offered to the ordinary recorder")
                            .hasValue(1);
                    assertThat(seen.waits()).as("open reply waits").isEqualTo(1L);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }

    @Test
    @DisplayName("an ordinary call on the same stack is recorded once and waits for its reply as before")
    void ordinaryCallIsStillRecorded(VertxTestContext ctx) {
        run(ORDINARY)
                .onSuccess(seen -> ctx.verify(() -> {
                    assertThat(recorder.calls)
                            .as("service intents offered to the ordinary recorder")
                            .hasValue(1);
                    assertThat(seen.waits()).as("open reply waits").isEqualTo(1L);
                    assertThat(seen.timers()).as("timers").isEqualTo(1L);
                    assertThat(seen.history()).contains(WorkflowEntryType.SIDE_EFFECT_RECORDED);
                    assertThat(seen.view().instance().status()).isEqualTo(WorkflowStatus.WAITING);
                    ctx.completeNow();
                }))
                .onFailure(ctx::failNow);
    }
}
