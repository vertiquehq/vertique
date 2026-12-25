// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.ElementsIntoSet;
import dagger.multibindings.IntoSet;
import dev.vertique.core.VertxModule;
import dev.vertique.inboxoutbox.ops.OutboxOperations;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.migration.WorkflowMigrationHandler;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Probe;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Tracking;
import dev.vertique.workflow.registry.WorkflowContributor;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The application graph of the recovery proofs: the framework's own wiring for a workflow executor, an outbox relay,
 * the service handlers and the parcel service of the handoff proofs, plus definitions whose first step is the
 * tracking call, once bounded by a cutoff with a long and with a short reply budget and once with no cutoff.
 *
 * <p>Every reducer of a definition writes down that it ran, and the reply reducer can be told to throw, so that a
 * proof can break the application of a recorded answer and repair it later. The graph installs no trigger and no
 * handler of its own.
 */
final class RecoveryGraph {

    /** The reference of the tracking operation the definitions call. */
    static final String TARGET = DeadlineHandoffGraph.TRACK;

    /** The step of the call, which is also the initial step. */
    static final String PROBE = "probe";

    /** The bounded definition whose reply budget is long enough that no proof reaches it. */
    static final String BOUNDED_LONG = "recovery-bounded-long";

    /** The bounded definition whose reply budget is short enough that a proof can wait it out. */
    static final String BOUNDED_SHORT = "recovery-bounded-short";

    /** The definition that makes the same call with no cutoff, an ordinary call. */
    static final String ORDINARY = "recovery-ordinary";

    /**
     * The reply budget of {@link #BOUNDED_LONG} and of {@link #ORDINARY}: far longer than any proof that does not wait
     * for the expiry takes, even on a slow node.
     */
    static final Duration LONG_BUDGET = Duration.ofMinutes(10);

    /** The reply budget of {@link #BOUNDED_SHORT}. */
    static final Duration SHORT_BUDGET = Duration.ofSeconds(5);

    /** The result a reply leaves. */
    static final String RECEIVED = "received";

    /** The result the timeout leaves. */
    static final String NO_REPLY = "noReply";

    /** The result prefix a failure leaves; the reason and the attempts follow, separated by colons. */
    static final String FAILED = "failed";

    /** The log entry of a reply reducer that ran to its end. */
    static final String RAN_REPLY = "reply";

    /** The log entry of a reply reducer that threw. */
    static final String RAN_REPLY_THREW = "reply-threw";

    /** The log entry of the timeout reducer. */
    static final String RAN_TIMEOUT = "timeout";

    /** The log entry of a timeout reducer that threw. */
    static final String RAN_TIMEOUT_THREW = "timeout-threw";

    private RecoveryGraph() {}

    /**
     * Start payload.
     *
     * @param reference the label of the visit
     * @param cutoff    the cutoff as UTC ISO text, or {@code "missing"} for a call with no cutoff
     */
    record Start(String reference, String cutoff) {}

    /**
     * State of the workflow. Only the result ever changes.
     *
     * @param reference the label of the visit
     * @param cutoff    the cutoff as UTC ISO text
     * @param result    {@code null} until the call ends, then the reply, the failure or the timeout route taken
     */
    record State(String reference, String cutoff, String result) {

        State with(String value) {
            return new State(reference, cutoff, value);
        }
    }

    /** Contract of the workflow; it takes no signals. */
    interface Contract {}

    /**
     * What the reducers did, by visit, and the switch that breaks the reply reducer. Reducers run on the executor, so
     * the log is safe for concurrent use.
     */
    @Singleton
    static final class Reducers {
        private final AtomicBoolean replyBroken = new AtomicBoolean();
        private final AtomicBoolean timeoutBroken = new AtomicBoolean();
        private final ConcurrentMap<String, List<String>> ran = new ConcurrentHashMap<>();

        @Inject
        Reducers() {}

        /** Makes every reply reducer throw until {@link #repairReply}. */
        void breakReply() {
            replyBroken.set(true);
        }

        /** Lets the reply reducers end normally again. */
        void repairReply() {
            replyBroken.set(false);
        }

        /** Makes every timeout reducer throw until {@link #repairTimeout}. */
        void breakTimeout() {
            timeoutBroken.set(true);
        }

        /** Lets the timeout reducers end normally again. */
        void repairTimeout() {
            timeoutBroken.set(false);
        }

        /** The reducers of a visit that ran, in order, each by its fixed name. */
        List<String> ran(String reference) {
            List<String> log = ran.get(reference);
            if (log == null) return List.of();
            synchronized (log) {
                return List.copyOf(log);
            }
        }

        private void record(String reference, String entry) {
            List<String> log = ran.computeIfAbsent(reference, ignored -> new ArrayList<>());
            synchronized (log) {
                log.add(entry);
            }
        }
    }

    /** The cutoff the start payload carries, or none. */
    static Instant cutoff(State state) {
        return "missing".equals(state.cutoff()) ? null : Instant.parse(state.cutoff());
    }

    /** Calls the parcel service, bounded by a cutoff or not, and waits for its answer. */
    static final class Call implements WorkflowDefinition<State, Contract> {
        private final String definitionId;
        private final long version;
        private final Duration budget;
        private final boolean bounded;
        private final Reducers reducers;
        private final String elapsedStep;
        private final String receivedStep;
        private String bodyTag = "";

        Call(String definitionId, Duration budget, boolean bounded, Reducers reducers) {
            this(definitionId, 1L, budget, bounded, reducers, "closed", "received");
        }

        /**
         * A call of another version, or of another shape: the step the elapsed edge takes and the step a reply takes
         * are the structure a proof varies.
         */
        Call(
                String definitionId,
                long version,
                Duration budget,
                boolean bounded,
                Reducers reducers,
                String elapsedStep,
                String receivedStep) {
            this.definitionId = definitionId;
            this.version = version;
            this.budget = budget;
            this.bounded = bounded;
            this.reducers = reducers;
            this.elapsedStep = elapsedStep;
            this.receivedStep = receivedStep;
        }

        /** The same call whose reply reducer leaves another text: a change of body, not of structure. */
        Call withBody(String tag) {
            this.bodyTag = tag;
            return this;
        }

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
            return definitionId;
        }

        @Override
        public long definitionVersion() {
            return version;
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), null))
                    .initialStep(PROBE);
            var call = wf.call(PROBE, TARGET, state -> new Probe(state.reference()));
            var next = bounded ? call.before(RecoveryGraph::cutoff, elapsedStep) : call;
            next.onReply(Tracking.class, (state, reply) -> {
                        if (reducers.replyBroken.get()) {
                            reducers.record(state.reference(), RAN_REPLY_THREW);
                            throw new IllegalStateException("the reply reducer is broken");
                        }
                        reducers.record(state.reference(), RAN_REPLY);
                        return state.with(RECEIVED + bodyTag);
                    })
                    .toStepOnReply(receivedStep)
                    .onFailure((state, failure) -> {
                        String result = FAILED + ":" + failure.reason() + ":" + failure.attempts();
                        reducers.record(state.reference(), result);
                        return state.with(result);
                    })
                    .toStepOnFailure("failed")
                    .timeoutAfter(budget)
                    .onTimeout(state -> {
                        if (reducers.timeoutBroken.get()) {
                            reducers.record(state.reference(), RAN_TIMEOUT_THREW);
                            throw new IllegalStateException("the timeout reducer is broken");
                        }
                        reducers.record(state.reference(), RAN_TIMEOUT);
                        return state.with(NO_REPLY);
                    })
                    .toStepOnTimeout("noReply");
            wf.complete(receivedStep);
            wf.complete("failed");
            wf.complete("noReply");
            if (bounded) wf.complete(elapsedStep);
        }
    }

    /**
     * What a proof adds to the node: more definitions, and the migrations between their versions. A node with
     * {@link #none} has only the definitions of {@link RecoveryModule}.
     */
    interface Variant {

        /** The extra definitions, built over the node's reducer log. */
        List<WorkflowDefinition<?, ?>> definitions(Reducers reducers);

        /** The migrations of the extra definitions. */
        Set<WorkflowMigrationHandler<?, ?>> migrations();

        /** Adds nothing. */
        static Variant none() {
            return new Variant() {
                @Override
                public List<WorkflowDefinition<?, ?>> definitions(Reducers reducers) {
                    return List.of();
                }

                @Override
                public Set<WorkflowMigrationHandler<?, ?>> migrations() {
                    return Set.of();
                }
            };
        }
    }

    /** Registers what a {@link Variant} adds. */
    @Module
    static final class VariantModule {
        private final Variant variant;

        VariantModule(Variant variant) {
            this.variant = variant;
        }

        @Provides
        @IntoSet
        WorkflowContributor variantDefinitions(Reducers reducers) {
            return registry -> {
                for (WorkflowDefinition<?, ?> definition : variant.definitions(reducers)) {
                    registry.register(definition);
                }
            };
        }

        @Provides
        @ElementsIntoSet
        Set<WorkflowMigrationHandler<?, ?>> variantMigrations() {
            return variant.migrations();
        }
    }

    /** Registers the definitions of the proofs. */
    @Module
    static class RecoveryModule {
        @Provides
        @IntoSet
        static WorkflowContributor definitions(Reducers reducers) {
            return registry -> {
                registry.register(new Call(BOUNDED_LONG, LONG_BUDGET, true, reducers));
                registry.register(new Call(BOUNDED_SHORT, SHORT_BUDGET, true, reducers));
                registry.register(new Call(ORDINARY, LONG_BUDGET, false, reducers));
            };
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
                DeadlineHandoffGraph.ParcelModule.class,
                RecoveryModule.class,
                VariantModule.class,
                dev.vertique.workflow.migration.WorkflowMigrationModule.class,
                dev.vertique.correlation.CorrelationContextModule.class
            })
    interface ComponentGraph extends AdmissionRig.Graph {
        Reducers reducers();

        OutboxOperations outboxOperations();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder variants(VariantModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            ComponentGraph build();
        }
    }
}
