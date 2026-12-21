// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.HandoffRegistrationGraph.await;
import static org.assertj.core.api.Assertions.assertThat;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DeadlineConsumer;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.postgresql.engine.HandoffRegistrationGraph.GuardService;
import dev.vertique.workflow.postgresql.engine.HandoffRegistrationGraph.Reply;
import dev.vertique.workflow.postgresql.engine.HandoffRegistrationGraph.Req;
import dev.vertique.workflow.postgresql.engine.HandoffRegistrationGraph.StackModule;
import dev.vertique.workflow.registry.WorkflowContributor;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import jakarta.inject.Singleton;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Proves, on the application's actual Dagger composition and startup, that a bounded plan is composed only with a
 * target whose actual handler takes exactly one deadline. The application is the registration fixture's stack, with
 * its {@code guard.*} operations that never take a deadline, its {@code ready.*} operations that do, and the
 * framework's own deadline-capable wiring, plus one definition whose only step is a bounded call to the target under
 * test.
 *
 * <p>A ready target starts. For an unready target the refusal identifies the definition, the step and the
 * one-deadline rule while keeping the target private. Regardless of other operations on the stack, the application
 * stays stopped and nothing is called or written. Every scenario runs even when an earlier one fails, so that one run reports each
 * outcome; the failures are reported together.
 */
final class AdmissionCompositionChecks {

    /** The definition of the plan, whose step makes one bounded call. */
    private static final String DEFINITION = "p7-compose-bounded";

    /** What the reserved scope lists on a stack that carries the ready operations. */
    private static final String RESERVED_SCOPE =
            "WF_DEADLINE_V1 -> destinations [ready.both, ready.direct, ready.split]";

    /**
     * One composition.
     *
     * @param label    names the scenario in the report
     * @param ready    whether the stack carries the operations whose actual handler takes a deadline
     * @param target   the target of the bounded call
     * @param composed whether the plan is composed, or refused at startup
     */
    private record Case(String label, boolean ready, String target, boolean composed) {}

    private static final List<Case> CASES = List.of(
            new Case("ready direct is composed", true, "ready.direct", true),
            new Case("ready split is composed", true, "ready.split", true),
            new Case("plain is refused on a stack with no ready target", false, "guard.plain", false),
            new Case("plain is refused beside ready targets", true, "guard.plain", false),
            new Case("contract-only deadline is refused beside ready targets", true, "guard.contractOnly", false),
            new Case("doubled deadline is refused beside ready targets", true, "guard.doubled", false));

    private AdmissionCompositionChecks() {}

    /**
     * Runs the composition scenarios.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated database
     * @throws Exception when a scenario cannot be set up
     */
    static void checkComposition(Vertx vertx, PostgresContainer db) throws Exception {
        List<String> failures = new ArrayList<>();
        try {
            for (Case scenario : CASES) {
                clear(db);
                try {
                    run(vertx, db, scenario);
                } catch (AssertionError failure) {
                    failures.add("[" + scenario.label() + "] " + failure.getMessage());
                } catch (Exception | Error unexpected) {
                    failures.forEach(earlier -> unexpected.addSuppressed(new AssertionError(earlier)));
                    throw unexpected;
                }
            }
        } finally {
            clear(db);
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(
                    failures.size() + " composition scenario(s) failed:\n\n" + String.join("\n\n", failures));
        }
    }

    /** Removes the rows and definitions an earlier scenario left; no application is alive when it runs. */
    private static void clear(PostgresContainer db) throws SQLException {
        try (Connection connection = ParcelFixture.connect(db);
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE TABLE outbox, workflow_instances, workflow_definitions CASCADE");
        }
    }

    private static void run(Vertx vertx, PostgresContainer db, Case scenario) {
        try (Composition app = new Composition(vertx, db, scenario)) {
            assertThat(app.graph.outcomeConsumer())
                    .as("the stack can authorize a deadline, so only the target can be the reason for a refusal")
                    .containsInstanceOf(DeadlineConsumer.class);

            Throwable failure = app.start();

            if (scenario.composed()) {
                composed(app, scenario, failure);
            } else {
                refused(app, scenario, failure);
            }
            assertThat(app.graph.guardService().calls.get())
                    .as("calls any service received")
                    .isZero();
            assertThat(app.count("SELECT count(*) FROM outbox"))
                    .as("outbox rows")
                    .isZero();
            assertThat(app.count("SELECT count(*) FROM workflow_instances"))
                    .as("workflow instances")
                    .isZero();
        }
    }

    private static void composed(Composition app, Case scenario, Throwable failure) {
        assertThat(failure)
                .as("a bounded plan for the ready target %s starts", scenario.target())
                .isNull();
        assertThat(ParcelFixture.describe(app.graph.destinationHandlers()))
                .as("the reserved scope lists the ready operations, so the target is among its claims")
                .contains(RESERVED_SCOPE);
        assertThat(app.count("SELECT count(*) FROM workflow_definitions WHERE definition_id = '" + DEFINITION + "'"))
                .as("the stored plan")
                .isOne();
    }

    private static void refused(Composition app, Case scenario, Throwable failure) {
        if (failure == null) {
            throw new AssertionError("A bounded plan for " + scenario.target() + ", which does not take exactly one"
                    + " deadline on its actual handler, was composed and the application started; startup must be"
                    + " refused before any work");
        }
        if (!isBoundedDeclarationFailure(failure)) {
            throw new AssertionError(
                    "Startup failed for a reason other than the bounded declaration: it must name the definition, the"
                            + " step and the rule that the handler takes exactly one DispatchDeadline",
                    failure);
        }
        if (namesTarget(failure, scenario.target())) {
            throw new AssertionError(
                    "The startup failure names the configured target; a new error text must not carry it", failure);
        }
        assertThat(app.started()).as("the refused application does not run").isFalse();
        assertThat(app.count("SELECT count(*) FROM workflow_definitions WHERE definition_id = '" + DEFINITION + "'"))
                .as("a refused plan is not stored")
                .isZero();
    }

    /**
     * A failure unrelated to the bounded declaration, such as a database or deployment error, must fail the test: one
     * message of the chain names the definition, the step and the one-DispatchDeadline rule of the handler.
     */
    private static boolean isBoundedDeclarationFailure(Throwable failure) {
        for (String message : chainMessages(failure)) {
            String lower = message.toLowerCase(Locale.ROOT);
            if (message.contains(DEFINITION)
                    && message.contains("probe")
                    && message.contains("DispatchDeadline")
                    && lower.contains("handler")
                    && lower.contains("exactly one")) {
                return true;
            }
        }
        return false;
    }

    /** Whether any message of the failure chain carries the configured target. */
    private static boolean namesTarget(Throwable failure, String target) {
        for (String message : chainMessages(failure)) {
            if (message.contains(target)) return true;
        }
        return false;
    }

    /** The messages of the failure, its causes and its suppressed failures, each once. */
    private static List<String> chainMessages(Throwable failure) {
        List<String> messages = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        pending.add(failure);
        while (!pending.isEmpty()) {
            Throwable next = pending.poll();
            if (!seen.add(next)) continue;
            if (next.getMessage() != null) messages.add(next.getMessage());
            if (next.getCause() != null) pending.add(next.getCause());
            pending.addAll(List.of(next.getSuppressed()));
        }
        return messages;
    }

    // --- The application ---

    /** The state of the plan. */
    record State(String reference, String cutoff) {}

    /** Start payload of the plan. */
    record Start(String reference, String cutoff) {}

    /** Contract of the plan; it takes no signals. */
    interface Contract {}

    /** The resolver of the cutoff. */
    static Instant cutoff(State state) {
        return Instant.parse(state.cutoff());
    }

    /** Makes one bounded call to its target and ends on every route. */
    static final class Bounded implements WorkflowDefinition<State, Contract> {
        private final String target;

        Bounded(String target) {
            this.target = target;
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
            return DEFINITION;
        }

        @Override
        public long definitionVersion() {
            return 1L;
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff()))
                    .initialStep("probe");
            wf.call("probe", target, state -> new Req(state.reference()))
                    .before(AdmissionCompositionChecks::cutoff, "closed")
                    .onReply(Reply.class, (state, reply) -> state)
                    .toStepOnReply("received")
                    .onFailure((state, failure) -> state)
                    .toStepOnFailure("unavailable")
                    .timeoutAfter(Duration.ofSeconds(30))
                    .onTimeout(state -> state)
                    .toStepOnTimeout("noReply");
            wf.complete("received");
            wf.complete("unavailable");
            wf.complete("noReply");
            wf.complete("closed");
        }
    }

    /** Registers the plan with the target under test. */
    @Module
    static final class PlanModule {
        private final String target;

        PlanModule(String target) {
            this.target = target;
        }

        @Provides
        @IntoSet
        WorkflowContributor definition() {
            return registry -> registry.register(new Bounded(target));
        }
    }

    /** The registration fixture's stack and the framework's wiring, with the plan. */
    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                RelayGraph.Shared.class,
                dev.vertique.workflow.di.WorkflowRecordingConfigModule.class,
                RelayGraph.Infrastructure.class,
                StackModule.class,
                PlanModule.class,
                dev.vertique.workflow.migration.WorkflowMigrationModule.class,
                dev.vertique.correlation.CorrelationContextModule.class
            })
    interface ComponentGraph extends RelayGraph.Graph {
        GuardService guardService();

        Optional<OutboxOutcomeConsumer> outcomeConsumer();

        Set<OutboxDestinationHandler> destinationHandlers();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            Builder stack(StackModule module);

            Builder plan(PlanModule module);

            ComponentGraph build();
        }
    }

    /** One application over the migrated database, built without starting it. */
    private static final class Composition implements AutoCloseable {
        private final Vertx vertx;
        private final Pool pool;
        final ComponentGraph graph;
        private VertiqueApplicationHandle<?> application;

        Composition(Vertx vertx, PostgresContainer db, Case scenario) {
            this.vertx = vertx;
            PgConnectOptions options = RelayGraph.options(db);
            pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
            try {
                graph = DaggerAdmissionCompositionChecks_ComponentGraph.builder()
                        .vertxModule(new VertxModule(vertx, RelayGraph.config(null)))
                        .infrastructure(new RelayGraph.Infrastructure(pool, options))
                        .stack(new StackModule(scenario.ready(), Set.of()))
                        .plan(new PlanModule(scenario.target()))
                        .build();
            } catch (RuntimeException | Error e) {
                await(pool.close());
                throw e;
            }
        }

        /**
         * Starts the application with its lifecycle, relay and executor.
         *
         * @return the failure that refused the start, or {@code null} when the application started
         */
        Throwable start() {
            try {
                application = RelayGraph.start(vertx, graph)
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(45, TimeUnit.SECONDS);
                return null;
            } catch (ExecutionException e) {
                return e.getCause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while starting", e);
            } catch (TimeoutException e) {
                throw new AssertionError("The application neither started nor refused within 45 seconds", e);
            } catch (RuntimeException e) {
                return e;
            }
        }

        boolean started() {
            return application != null;
        }

        long count(String sql) {
            return await(pool.query(sql).execute()).iterator().next().getLong(0);
        }

        @Override
        public void close() {
            try {
                if (application != null) await(application.shutdown());
            } finally {
                await(pool.close());
            }
        }
    }
}
