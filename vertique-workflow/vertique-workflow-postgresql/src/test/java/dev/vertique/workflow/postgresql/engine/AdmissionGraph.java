// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.core.VertxModule;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Probe;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Tracking;
import dev.vertique.workflow.registry.WorkflowContributor;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;

/**
 * The application graph of the admission proofs: the framework's own wiring for a workflow executor, an outbox relay,
 * the service handlers and the parcel service of the handoff proofs, plus three definitions whose first step is the
 * bounded tracking call, one per reply budget, and one definition that makes the same call without a cutoff.
 *
 * <p>The graph installs no trigger and no handler of its own. Every node of a test builds this same graph, so that
 * every node registers identical definitions.
 */
final class AdmissionGraph {

    /** The reference of the bounded call target the definitions dispatch to. */
    static final String TARGET = DeadlineHandoffGraph.TRACK;

    /** The step of the bounded call, which is also the initial step. */
    static final String PROBE = "probe";

    /** The step of the reply wait the bounded call opens. */
    static final String PROBE_REPLY = "probe.reply";

    /** The step that completes the instance when the cutoff has already passed at admission. */
    static final String CLOSED = "closed";

    /** The name of the reply signal of the call. */
    static final String REPLY_SIGNAL = "vertique.reply.ok.probe";

    /** The name of the failure signal of the call. */
    static final String FAILURE_SIGNAL = "vertique.reply.failed.probe";

    /** The definition with a reply budget of thirty seconds. */
    static final String DEFINITION_30_SECONDS = "p7-parcel-30s";

    /** The definition with a reply budget of one millisecond. */
    static final String DEFINITION_1_MILLISECOND = "p7-parcel-1ms";

    /** The definition with the largest reply budget a whole number of milliseconds can state. */
    static final String DEFINITION_MAXIMUM = "p7-parcel-max";

    /** The definition that makes the same call with no cutoff at all. */
    static final String DEFINITION_ORDINARY = "p7-parcel-ordinary";

    /** The reply budget of {@link #DEFINITION_30_SECONDS}. */
    static final Duration BUDGET_30_SECONDS = Duration.ofSeconds(30);

    /** The reply budget of {@link #DEFINITION_1_MILLISECOND}. */
    static final Duration BUDGET_1_MILLISECOND = Duration.ofMillis(1);

    /** The reply budget of {@link #DEFINITION_MAXIMUM}. */
    static final Duration BUDGET_MAXIMUM = Duration.ofMillis(Long.MAX_VALUE);

    /** The state a successful reply leaves. */
    static final String RECEIVED = "received";

    /** The state a failure reply leaves. */
    static final String UNAVAILABLE = "unavailable";

    /** The state the reply timeout leaves. */
    static final String NO_REPLY = "noReply";

    /** The cutoff text that makes the resolver throw. */
    static final String THROW = "throw";

    private AdmissionGraph() {}

    /**
     * Start payload.
     *
     * @param reference the label of the visit
     * @param cutoff    the cutoff as UTC ISO text, or {@code "missing"}; {@link #THROW} makes the resolver throw
     */
    record Start(String reference, String cutoff) {}

    /**
     * State of the workflow. Only the result ever changes.
     *
     * @param reference the label of the visit
     * @param cutoff    the cutoff as UTC ISO text or a resolver test value
     * @param result    {@code null} until the call ends, then the reply, the failure or the timeout route taken
     */
    record State(String reference, String cutoff, String result) {

        State with(String value) {
            return new State(reference, cutoff, value);
        }
    }

    /** Contract of the workflow; it takes no signals. */
    interface Contract {}

    /** The definition id that runs the given reply budget, or fails for a budget the graph does not register. */
    static String definitionFor(Duration budget) {
        if (BUDGET_30_SECONDS.equals(budget)) return DEFINITION_30_SECONDS;
        if (BUDGET_1_MILLISECOND.equals(budget)) return DEFINITION_1_MILLISECOND;
        if (BUDGET_MAXIMUM.equals(budget)) return DEFINITION_MAXIMUM;
        throw new IllegalArgumentException("No definition registers the reply budget " + budget);
    }

    /** The resolver of the cutoff: the same persisted text gives the same instant on every replay. */
    static Instant cutoff(State state) {
        String text = state.cutoff();
        if ("missing".equals(text)) return null;
        if (THROW.equals(text)) throw new IllegalStateException("callback error");
        return Instant.parse(text);
    }

    /**
     * Calls the parcel service with a cutoff and a reply budget. An elapsed cutoff completes at {@link #CLOSED} with
     * the state unchanged.
     */
    static final class Bounded implements WorkflowDefinition<State, Contract> {
        private final String definitionId;
        private final Duration budget;

        Bounded(String definitionId, Duration budget) {
            this.definitionId = definitionId;
            this.budget = budget;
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
            return 1L;
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), null))
                    .initialStep(PROBE);
            wf.call(PROBE, TARGET, state -> new Probe(state.reference()))
                    .before(AdmissionGraph::cutoff, CLOSED)
                    .onReply(Tracking.class, (state, reply) -> state.with(RECEIVED))
                    .toStepOnReply(RECEIVED)
                    .onFailure((state, failure) -> state.with(UNAVAILABLE))
                    .toStepOnFailure(UNAVAILABLE)
                    .timeoutAfter(budget)
                    .onTimeout(state -> state.with(NO_REPLY))
                    .toStepOnTimeout(NO_REPLY);
            wf.complete(RECEIVED);
            wf.complete(UNAVAILABLE);
            wf.complete(NO_REPLY);
            wf.complete(CLOSED);
        }
    }

    /** Makes the same call as {@link Bounded} with no cutoff, so that it is an ordinary call. */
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
            return DEFINITION_ORDINARY;
        }

        @Override
        public long definitionVersion() {
            return 1L;
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), null))
                    .initialStep(PROBE);
            wf.call(PROBE, TARGET, state -> new Probe(state.reference()))
                    .onReply(Tracking.class, (state, reply) -> state.with(RECEIVED))
                    .toStepOnReply(RECEIVED)
                    .onFailure((state, failure) -> state.with(UNAVAILABLE))
                    .toStepOnFailure(UNAVAILABLE)
                    .timeoutAfter(BUDGET_30_SECONDS)
                    .onTimeout(state -> state.with(NO_REPLY))
                    .toStepOnTimeout(NO_REPLY);
            wf.complete(RECEIVED);
            wf.complete(UNAVAILABLE);
            wf.complete(NO_REPLY);
        }
    }

    /** Registers the definitions of the proofs. */
    @Module
    static class AdmissionModule {
        @Provides
        @IntoSet
        static WorkflowContributor definitions() {
            return registry -> {
                registry.register(new Bounded(DEFINITION_30_SECONDS, BUDGET_30_SECONDS));
                registry.register(new Bounded(DEFINITION_1_MILLISECOND, BUDGET_1_MILLISECOND));
                registry.register(new Bounded(DEFINITION_MAXIMUM, BUDGET_MAXIMUM));
                registry.register(new Ordinary());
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
                AdmissionModule.class,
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
}
