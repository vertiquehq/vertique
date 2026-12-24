// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.correlation.CorrelationContextModule;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.VerticleDeployer;
import dev.vertique.workflow.di.WorkflowRecordingConfigModule;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.migration.WorkflowMigrationModule;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Probe;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Tracking;
import dev.vertique.workflow.registry.WorkflowContributor;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

/**
 * What a payload factory that throws leaves behind, for a call with a cutoff and for the same call without one, through
 * the real workflow executor over a migrated PostgreSQL database.
 *
 * <p>The factory throws a unique marker. The bounded call must fail its instance as a definition failure that names the
 * step and carries nothing the callback said: not the marker, not the class of the callback's exception, and not the
 * exception itself as a cause. The test reads the exception the executor logs at DEBUG, which is the exception of the
 * failed segment, and the stored error of the command and of the instance, each on its own. The ordinary call keeps its
 * existing message, marker included, so the repair must not change it.
 *
 * <p>The same node, with a valid payload, also shows what a reply timeout leaves behind when the timeout callback
 * throws: the call is admitted, the wait times out on the real executor and the failed timer command carries a fixed
 * error. The bounded timeout must disclose nothing the callback said; the ordinary one keeps the callback text in the
 * executor's DEBUG throwable.
 *
 * <p>The node has no relay and the tests read no console text: the executor logger gets an in-memory appender.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 300, unit = TimeUnit.SECONDS)
public class DeadlinePayloadFailureIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("workflow_deadline_payload_it");

    /** The text the factory throws; it must never appear in the failure of a bounded call. */
    private static final String MARKER = "payload-marker-" + UUID.randomUUID();

    private static final String BOUNDED = "p7-payload-bounded";
    private static final String ORDINARY = "p7-payload-ordinary";
    private static final String TIMEOUT_BOUNDED = "parcel-timeout-bounded";
    private static final String TIMEOUT_ORDINARY = "parcel-timeout-ordinary";
    private static final String PROBE = "probe";
    private static final String PROBE_REPLY = "probe.reply";
    private static final String ELAPSED = "elapsed";
    private static final String EXECUTOR_LOGGER = "dev.vertique.workflow.engine.executor.SegmentRunner";

    /** How often the factory ran; the failure must have reached it. */
    private static final AtomicInteger FACTORY_CALLS = new AtomicInteger();

    /** How often the timeout callback ran; the timeout must have reached it. */
    private static final AtomicInteger TIMEOUT_CALLS = new AtomicInteger();

    /** The reply budget of the timeout proofs: short, and far inside the cutoff of one hour. */
    private static final Duration REPLY_BUDGET = Duration.ofMillis(1500);

    @BeforeEach
    void prepare() throws SQLException {
        ParcelFixture.migrate(db);
        AdmissionRig.clean(db);
    }

    @Test
    void boundedFailureCarriesNothingOfTheCallback(Vertx vertx) {
        Observed seen = run(vertx, BOUNDED);

        assertAll(
                () -> assertThat(FACTORY_CALLS.get())
                        .as("the failure reached the payload factory")
                        .isPositive(),
                () -> assertThat(seen.thrown())
                        .as("the executor logs the throwable of the failed segment at DEBUG")
                        .isNotEmpty(),
                () -> assertThat(seen.definitionFailures())
                        .as("the failed segment ends as a definition failure")
                        .isNotEmpty(),
                () -> assertThat(seen.definitionFailures())
                        .as("the definition failure names the step")
                        .allSatisfy(failure -> assertThat(failure.getMessage()).contains(PROBE)),
                () -> assertThat(seen.definitionFailures())
                        .as("the definition failure retains no cause")
                        .allSatisfy(failure -> assertThat(failure.getCause()).isNull()),
                () -> assertThat(seen.definitionFailures())
                        .as("the definition failure retains no suppressed exception")
                        .allSatisfy(
                                failure -> assertThat(failure.getSuppressed()).isEmpty()),
                () -> assertThat(seen.thrown())
                        .as("no logged throwable discloses the marker or the callback's exception class")
                        .allSatisfy(failure -> assertThat(chainText(failure))
                                .doesNotContain(MARKER)
                                .doesNotContain(MarkerFailure.class.getSimpleName())
                                .doesNotContain(MarkerFailure.class.getName())),
                () -> assertThat(seen.thrown())
                        .as("no logged throwable has the callback's exception in its chain")
                        .allSatisfy(failure -> assertThat(chain(failure)).noneMatch(MarkerFailure.class::isInstance)),
                () -> assertThat(seen.commandErrors())
                        .as("the stored error of the command is set and discloses nothing")
                        .isNotEmpty()
                        .allSatisfy(text -> assertThat(text)
                                .isNotBlank()
                                .doesNotContain(MARKER)
                                .doesNotContain(MarkerFailure.class.getSimpleName())),
                () -> assertThat(seen.instanceErrors())
                        .as("the stored error of the instance is set and discloses nothing")
                        .isNotEmpty()
                        .allSatisfy(text -> assertThat(text)
                                .isNotBlank()
                                .doesNotContain(MARKER)
                                .doesNotContain(MarkerFailure.class.getSimpleName())),
                () -> assertThat(seen.outboxRows())
                        .as("no outbox row was written")
                        .isZero(),
                () -> assertThat(seen.openWaits())
                        .as("no reply wait was opened")
                        .isZero(),
                () -> assertThat(seen.timers()).as("no timer was scheduled").isZero(),
                () -> assertThat(seen.otherCommands())
                        .as("no command beyond the start was written")
                        .isZero(),
                () -> assertThat(seen.history())
                        .as("nothing of an admission or a decision was recorded in the history")
                        .doesNotContain("SIDE_EFFECT_RECORDED", "TIMER_SCHEDULED", "SIGNAL_RECEIVED", "DECISION"));
    }

    @Test
    void ordinaryFailureKeepsItsMessage(Vertx vertx) {
        Observed seen = run(vertx, ORDINARY);

        assertAll(
                () -> assertThat(FACTORY_CALLS.get())
                        .as("the failure reached the payload factory")
                        .isPositive(),
                () -> assertThat(seen.definitionFailures())
                        .as("the ordinary call keeps the message of its failure, with the step and the callback text")
                        .isNotEmpty()
                        .allSatisfy(failure -> assertThat(failure.getMessage()).contains(PROBE, MARKER)),
                () -> assertThat(seen.commandErrors())
                        .as("the stored error of the command is set")
                        .isNotEmpty()
                        .allSatisfy(text -> assertThat(text).isNotBlank()),
                () -> assertThat(seen.outboxRows())
                        .as("no outbox row was written")
                        .isZero());
    }

    @Test
    void boundedTimeoutCarriesNothingOfTheCallback(Vertx vertx) {
        Timed seen = runTimeout(vertx, TIMEOUT_BOUNDED);
        Instant cutoff = Instant.parse(seen.cutoff());

        assertAll(
                () -> assertThat(TIMEOUT_CALLS.get())
                        .as("the timeout reached the callback of the timeout")
                        .isPositive(),
                () -> assertThat(texts(seen.starts(), "state"))
                        .as("the start of the visit succeeded")
                        .containsExactly("COMPLETE"),
                () -> assertThat(texts(seen.starts(), "last_error"))
                        .as("the start left no error")
                        .isEmpty(),
                () -> assertThat(seen.outbox()).as("the call was admitted").hasSize(1),
                () -> assertThat(texts(seen.outbox(), "destination_type"))
                        .as("the admitted row is an ordinary service row with an expiry")
                        .containsExactly("SERVICE"),
                () -> assertThat(instants(seen.outbox(), "deadline_at"))
                        .as("the admitted row carries no reserved cutoff column")
                        .isEmpty(),
                () -> assertThat(instants(seen.outbox(), "admitted_at"))
                        .as("the admitted row carries no reserved admission column")
                        .isEmpty(),
                () -> assertThat(instants(seen.outbox(), "expires_at"))
                        .as("the reply budget, not the cutoff, ends the wait")
                        .hasSize(1)
                        .allSatisfy(expires -> assertThat(expires).isBefore(cutoff)),
                () -> assertThat(seen.history())
                        .as("the admission is in the history")
                        .contains("SIDE_EFFECT_RECORDED", "TIMER_SCHEDULED"),
                () -> assertThat(texts(seen.timers(), "timer_kind"))
                        .as("the timer command is the timeout of the wait")
                        .containsExactly("TIMEOUT"),
                () -> assertThat(texts(seen.timers(), "state"))
                        .as("the timer command failed")
                        .containsExactly("FAILED"),
                () -> assertThat(texts(seen.instances(), "status"))
                        .as("the instance failed")
                        .containsExactly("FAILED"),
                () -> assertThat(seen.definitionFailures())
                        .as("the failed timer segment ends as a definition failure")
                        .isNotEmpty(),
                () -> assertThat(seen.definitionFailures())
                        .as("the definition failure names the wait of the call")
                        .allSatisfy(failure -> assertThat(failure.getMessage()).contains(PROBE_REPLY)),
                () -> assertThat(seen.definitionFailures())
                        .as("the definition failure retains no cause")
                        .allSatisfy(failure -> assertThat(failure.getCause()).isNull()),
                () -> assertThat(seen.definitionFailures())
                        .as("the definition failure retains no suppressed exception")
                        .allSatisfy(
                                failure -> assertThat(failure.getSuppressed()).isEmpty()),
                () -> assertThat(seen.thrown())
                        .as("no logged throwable has the callback's exception in its chain")
                        .allSatisfy(failure -> assertThat(chain(failure)).noneMatch(MarkerFailure.class::isInstance)),
                () -> assertThat(seen.thrown())
                        .as("no logged throwable discloses the marker or the callback's exception class")
                        .allSatisfy(failure -> assertThat(chainText(failure))
                                .doesNotContain(MARKER)
                                .doesNotContain(MarkerFailure.class.getSimpleName())
                                .doesNotContain(MarkerFailure.class.getName())),
                () -> assertThat(texts(seen.timers(), "last_error"))
                        .as("the stored error of the timer command is set and discloses nothing")
                        .isNotEmpty()
                        .allSatisfy(text -> assertThat(text)
                                .isNotBlank()
                                .doesNotContain(MARKER)
                                .doesNotContain(MarkerFailure.class.getSimpleName())),
                () -> assertThat(seen.instanceErrors())
                        .as("the stored error of the instance is set and discloses nothing")
                        .isNotEmpty()
                        .allSatisfy(text -> assertThat(text)
                                .isNotBlank()
                                .doesNotContain(MARKER)
                                .doesNotContain(MarkerFailure.class.getSimpleName())),
                () -> assertThat(seen.historyText())
                        .as("no history entry discloses the marker or the callback's exception class")
                        .doesNotContain(MARKER)
                        .doesNotContain(MarkerFailure.class.getSimpleName()));
    }

    @Test
    void ordinaryTimeoutKeepsItsMessage(Vertx vertx) {
        Timed seen = runTimeout(vertx, TIMEOUT_ORDINARY);

        assertAll(
                () -> assertThat(TIMEOUT_CALLS.get())
                        .as("the timeout reached the callback of the timeout")
                        .isPositive(),
                () -> assertThat(texts(seen.starts(), "state"))
                        .as("the start of the visit succeeded")
                        .containsExactly("COMPLETE"),
                () -> assertThat(seen.outbox()).as("the call was dispatched").hasSize(1),
                () -> assertThat(instants(seen.outbox(), "deadline_at"))
                        .as("the ordinary row carries no cutoff")
                        .isEmpty(),
                () -> assertThat(texts(seen.timers(), "timer_kind"))
                        .as("the timer command is the timeout of the wait")
                        .containsExactly("TIMEOUT"),
                () -> assertThat(texts(seen.timers(), "state"))
                        .as("the timer command failed")
                        .containsExactly("FAILED"),
                () -> assertThat(texts(seen.instances(), "status"))
                        .as("the instance failed")
                        .containsExactly("FAILED"),
                () -> assertThat(seen.definitionFailures())
                        .as("the ordinary timeout keeps its message, with the step and the callback text")
                        .isNotEmpty()
                        .allSatisfy(failure -> assertThat(failure.getMessage()).contains(PROBE, MARKER)),
                () -> assertThat(texts(seen.timers(), "last_error"))
                        .as("the stored error of the timer command is set")
                        .isNotEmpty()
                        .allSatisfy(text -> assertThat(text).isNotBlank()));
    }

    // --- The run ---

    /** The throwing factory; it is the payload factory of both definitions. */
    private static Object payload(State state) {
        FACTORY_CALLS.incrementAndGet();
        throw new MarkerFailure();
    }

    /** The cutoff of the bounded call, well in the future so that the factory is reached. */
    private static Instant cutoff(State state) {
        return Instant.parse(state.cutoff());
    }

    /** The valid payload of the parcel operation, for the timeout proofs. */
    private static Probe probe(State state) {
        return new Probe(state.reference());
    }

    /** The callback of the timeout of both timeout definitions; it counts its call and throws the marker. */
    private static State timedOut(State state) {
        TIMEOUT_CALLS.incrementAndGet();
        throw new MarkerFailure();
    }

    private static Observed run(Vertx vertx, String definition) {
        return capture(vertx, definition, (node, id, cutoff, events) -> node.observe(id, events));
    }

    private static Timed runTimeout(Vertx vertx, String definition) {
        return capture(vertx, definition, Node::observeTimeout);
    }

    /** Reads what one run left behind, once the instance has failed. */
    @FunctionalInterface
    private interface Reader<T> {
        T read(Node node, WorkflowInstanceId id, String cutoff, List<ILoggingEvent> events);
    }

    private static <T> T capture(Vertx vertx, String definition, Reader<T> reader) {
        Logger logger = (Logger) LoggerFactory.getLogger(EXECUTOR_LOGGER);
        Level original = logger.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(captured);
        FACTORY_CALLS.set(0);
        TIMEOUT_CALLS.set(0);
        try (Node node = new Node(vertx, db)) {
            String cutoff = Instant.now()
                    .plus(Duration.ofHours(1))
                    .truncatedTo(ChronoUnit.MICROS)
                    .toString();
            WorkflowInstanceId id = node.start(definition, cutoff);
            node.awaitFailed(id);
            return reader.read(node, id, cutoff, snapshot(captured));
        } finally {
            logger.detachAppender(captured);
            captured.stop();
            logger.setLevel(original);
        }
    }

    private static List<ILoggingEvent> snapshot(ListAppender<ILoggingEvent> captured) {
        synchronized (captured) {
            return List.copyOf(captured.list);
        }
    }

    private static List<Throwable> chain(Throwable failure) {
        List<Throwable> found = new ArrayList<>();
        for (Throwable next = failure; next != null && !found.contains(next); next = next.getCause()) {
            found.add(next);
            found.addAll(List.of(next.getSuppressed()));
        }
        return found;
    }

    private static String chainText(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable link : chain(failure)) {
            text.append(link.getClass().getName())
                    .append(' ')
                    .append(link.getMessage())
                    .append(' ');
        }
        return text.toString();
    }

    /**
     * What one run left behind.
     *
     * @param thrown       the throwables the executor logged, each the actual exception of a failed segment
     * @param commandErrors the stored {@code last_error} of every command of the instance
     * @param instanceErrors the stored error type and message of the instance
     * @param outboxRows   the outbox rows of the whole database
     * @param openWaits    the reply waits of the instance
     * @param timers       the timers of the instance
     * @param otherCommands the commands of the instance that are neither its start nor a retry
     * @param history      the entry types of the history of the instance
     */
    private record Observed(
            List<Throwable> thrown,
            List<String> commandErrors,
            List<String> instanceErrors,
            long outboxRows,
            long openWaits,
            long timers,
            long otherCommands,
            List<String> history) {

        List<WorkflowDefinitionException> definitionFailures() {
            return thrown.stream()
                    .flatMap(failure -> chain(failure).stream())
                    .filter(WorkflowDefinitionException.class::isInstance)
                    .map(WorkflowDefinitionException.class::cast)
                    .toList();
        }
    }

    /** The non-null values of a column of the rows, as text. */
    private static List<String> texts(List<Row> rows, String column) {
        return rows.stream()
                .map(row -> row.getString(column))
                .filter(Objects::nonNull)
                .toList();
    }

    /** The non-null values of a timestamp column of the rows. */
    private static List<Instant> instants(List<Row> rows, String column) {
        return rows.stream()
                .map(row -> AdmissionRig.instant(row, column))
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * What one timeout run left behind, once the instance had failed.
     *
     * @param cutoff      the cutoff the visit was started with, as UTC ISO text
     * @param thrown      the throwables the executor logged, each the actual exception of a failed segment
     * @param starts      the start commands of the instance
     * @param timers      the timer commands of the instance
     * @param instances   the instance
     * @param outbox      the outbox rows of the whole database
     * @param history     the entry types of the history of the instance
     * @param historyText the payloads of the history of the instance, as text
     */
    private record Timed(
            String cutoff,
            List<Throwable> thrown,
            List<Row> starts,
            List<Row> timers,
            List<Row> instances,
            List<Row> outbox,
            List<String> history,
            String historyText) {

        List<WorkflowDefinitionException> definitionFailures() {
            return thrown.stream()
                    .flatMap(failure -> chain(failure).stream())
                    .filter(WorkflowDefinitionException.class::isInstance)
                    .map(WorkflowDefinitionException.class::cast)
                    .toList();
        }

        /** The stored error type and message of the instance. */
        List<String> instanceErrors() {
            List<String> errors = new ArrayList<>(texts(instances, "error_type"));
            errors.addAll(texts(instances, "error_message"));
            return errors;
        }
    }

    // --- The graph ---

    /** The failure of the payload factory; the marker is its message. */
    private static final class MarkerFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        MarkerFailure() {
            super(MARKER);
        }
    }

    /**
     * Start payload.
     *
     * @param reference the label of the visit
     * @param cutoff    the cutoff as UTC ISO text; only the bounded call reads it
     */
    record Start(String reference, String cutoff) {}

    /**
     * State of the workflow.
     *
     * @param reference the label of the visit
     * @param cutoff    the cutoff as UTC ISO text
     * @param result    {@code null} until the call ends
     */
    record State(String reference, String cutoff, String result) {

        State with(String value) {
            return new State(reference, cutoff, value);
        }
    }

    /** Contract of the workflow; it takes no signals. */
    interface Contract {}

    private abstract static class Base implements WorkflowDefinition<State, Contract> {
        private final String definitionId;

        Base(String definitionId) {
            this.definitionId = definitionId;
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
    }

    /** The call with a cutoff whose payload factory throws. */
    static final class Bounded extends Base {
        Bounded() {
            super(BOUNDED);
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), null))
                    .initialStep(PROBE);
            wf.call(PROBE, DeadlineHandoffGraph.TRACK, DeadlinePayloadFailureIT::payload)
                    .before(DeadlinePayloadFailureIT::cutoff, ELAPSED)
                    .onReply(Tracking.class, (state, reply) -> state.with("received"))
                    .toStepOnReply("received")
                    .onFailure((state, failure) -> state.with("unavailable"))
                    .toStepOnFailure("unavailable")
                    .timeoutAfter(Duration.ofSeconds(30))
                    .onTimeout(state -> state.with("noReply"))
                    .toStepOnTimeout("noReply");
            wf.complete("received");
            wf.complete("unavailable");
            wf.complete("noReply");
            wf.complete(ELAPSED);
        }
    }

    /** The same call with no cutoff, so that it is an ordinary call. */
    static final class Ordinary extends Base {
        Ordinary() {
            super(ORDINARY);
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), null))
                    .initialStep(PROBE);
            wf.call(PROBE, DeadlineHandoffGraph.TRACK, DeadlinePayloadFailureIT::payload)
                    .onReply(Tracking.class, (state, reply) -> state.with("received"))
                    .toStepOnReply("received")
                    .onFailure((state, failure) -> state.with("unavailable"))
                    .toStepOnFailure("unavailable")
                    .timeoutAfter(Duration.ofSeconds(30))
                    .onTimeout(state -> state.with("noReply"))
                    .toStepOnTimeout("noReply");
            wf.complete("received");
            wf.complete("unavailable");
            wf.complete("noReply");
        }
    }

    /** The call with a cutoff and a valid payload, whose timeout callback throws. */
    static final class TimeoutBounded extends Base {
        TimeoutBounded() {
            super(TIMEOUT_BOUNDED);
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), null))
                    .initialStep(PROBE);
            wf.call(PROBE, DeadlineHandoffGraph.TRACK, DeadlinePayloadFailureIT::probe)
                    .before(DeadlinePayloadFailureIT::cutoff, ELAPSED)
                    .onReply(Tracking.class, (state, reply) -> state.with("received"))
                    .toStepOnReply("received")
                    .onFailure((state, failure) -> state.with("unavailable"))
                    .toStepOnFailure("unavailable")
                    .timeoutAfter(REPLY_BUDGET)
                    .onTimeout(DeadlinePayloadFailureIT::timedOut)
                    .toStepOnTimeout("noReply");
            wf.complete("received");
            wf.complete("unavailable");
            wf.complete("noReply");
            wf.complete(ELAPSED);
        }
    }

    /** The same call with no cutoff, so that it is an ordinary call. */
    static final class TimeoutOrdinary extends Base {
        TimeoutOrdinary() {
            super(TIMEOUT_ORDINARY);
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), start.cutoff(), null))
                    .initialStep(PROBE);
            wf.call(PROBE, DeadlineHandoffGraph.TRACK, DeadlinePayloadFailureIT::probe)
                    .onReply(Tracking.class, (state, reply) -> state.with("received"))
                    .toStepOnReply("received")
                    .onFailure((state, failure) -> state.with("unavailable"))
                    .toStepOnFailure("unavailable")
                    .timeoutAfter(REPLY_BUDGET)
                    .onTimeout(DeadlinePayloadFailureIT::timedOut)
                    .toStepOnTimeout("noReply");
            wf.complete("received");
            wf.complete("unavailable");
            wf.complete("noReply");
        }
    }

    /** Registers the definitions. */
    @Module
    static class PayloadModule {
        @Provides
        @IntoSet
        static WorkflowContributor definitions() {
            return registry -> {
                registry.register(new Bounded());
                registry.register(new Ordinary());
                registry.register(new TimeoutBounded());
                registry.register(new TimeoutOrdinary());
            };
        }
    }

    /** The graph of the node: the framework's own wiring for an executor, the outbox and the parcel service. */
    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                RelayGraph.Shared.class,
                WorkflowRecordingConfigModule.class,
                RelayGraph.Infrastructure.class,
                DeadlineHandoffGraph.ParcelModule.class,
                PayloadModule.class,
                WorkflowMigrationModule.class,
                CorrelationContextModule.class
            })
    interface Graph extends RelayGraph.Graph {
        VerticleDeployer deployer();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            Graph build();
        }
    }

    /** One node: the executor runs, the relay is taken down, and one pool serves the graph and the readers. */
    private static final class Node implements AutoCloseable {
        private final Pool pool;
        private final Graph graph;
        private final VertiqueApplicationHandle<Graph> application;

        Node(Vertx vertx, PostgresContainer db) {
            PgConnectOptions options = RelayGraph.options(db);
            this.pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
            try {
                JsonObject config = RelayGraph.config(null);
                config.getJsonObject("workflow").getJsonObject("executor").put("enabled", true);
                config.getJsonObject("inboxOutbox")
                        .getJsonObject("relay")
                        .put("instances", 1)
                        .put("batchSize", 10)
                        .put("leaseTimeoutMs", 600_000L)
                        .put("backoffBaseDelayMs", 3_600_000L)
                        .put("backoffMaxDelayMs", 3_600_000L);
                config.getJsonObject("workflow").put("recording", new JsonObject().put("lockTimeoutMs", 25_000L));
                config.put("services", new JsonObject().put("sendTimeoutMs", 10_000L));
                Graph built = DaggerDeadlinePayloadFailureIT_Graph.builder()
                        .vertxModule(new VertxModule(vertx, config))
                        .infrastructure(new RelayGraph.Infrastructure(pool, options))
                        .build();
                this.application = AdmissionRig.await(RelayGraph.start(vertx, built));
                AdmissionRig.await(built.deployer().undeploy(AdmissionRig.RELAY));
                this.graph = built;
            } catch (RuntimeException | Error failure) {
                AdmissionRig.await(pool.close());
                throw failure;
            }
        }

        WorkflowInstanceId start(String definition, String cutoff) {
            Start payload = new Start("P7-payload", cutoff);
            StartCommand command = new StartCommand(
                    definition, Contract.class.getName(), payload, payload.reference(), null, null, null, null, null);
            return AdmissionRig.await(
                    pool.withTransaction(tx -> graph.transactionalOperations().start(command, tx)));
        }

        /** Waits until the instance is failed, which is after the executor logged the failure. */
        void awaitFailed(WorkflowInstanceId id) {
            long limit = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (!"FAILED".equals(scalar("SELECT status FROM workflow_instances WHERE id = $1", id))) {
                if (System.nanoTime() >= limit) {
                    throw new AssertionError("The instance " + id.value() + " did not fail in time");
                }
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while waiting for the failure", e);
                }
            }
        }

        Observed observe(WorkflowInstanceId id, List<ILoggingEvent> events) {
            List<Throwable> thrown = new ArrayList<>();
            for (ILoggingEvent event : events) {
                IThrowableProxy proxy = event.getThrowableProxy();
                if (proxy instanceof ThrowableProxy actual) {
                    thrown.add(actual.getThrowable());
                }
            }
            List<String> commandErrors = new ArrayList<>();
            for (Row row : rows("SELECT last_error FROM workflow_commands WHERE workflow_id = $1", id)) {
                String text = row.getString("last_error");
                if (text != null) commandErrors.add(text);
            }
            List<String> instanceErrors = new ArrayList<>();
            for (Row row : rows("SELECT error_type, error_message FROM workflow_instances WHERE id = $1", id)) {
                instanceErrors.add(row.getString("error_type"));
                instanceErrors.add(row.getString("error_message"));
            }
            List<String> history = new ArrayList<>();
            for (Row row :
                    rows("SELECT entry_type FROM workflow_history WHERE workflow_id = $1 ORDER BY sequence", id)) {
                history.add(row.getString("entry_type"));
            }
            return new Observed(
                    thrown,
                    commandErrors,
                    instanceErrors,
                    count("SELECT count(*) AS n FROM outbox"),
                    count("SELECT count(*) AS n FROM workflow_signal_waits WHERE instance_id = $1", id),
                    count("SELECT count(*) AS n FROM workflow_timers WHERE workflow_id = $1", id),
                    count(
                            "SELECT count(*) AS n FROM workflow_commands WHERE workflow_id = $1"
                                    + " AND kind NOT IN ('START', 'RETRY')",
                            id),
                    history);
        }

        /** Reads the commands, the instance, the outbox and the history of a timeout run. */
        Timed observeTimeout(WorkflowInstanceId id, String cutoff, List<ILoggingEvent> events) {
            List<Throwable> thrown = new ArrayList<>();
            for (ILoggingEvent event : events) {
                if (event.getThrowableProxy() instanceof ThrowableProxy actual) {
                    thrown.add(actual.getThrowable());
                }
            }
            String commands = "SELECT state, last_error, timer_kind FROM workflow_commands WHERE workflow_id = $1"
                    + " AND kind = ";
            List<Row> history = rows(
                    "SELECT entry_type, payload_json::text AS payload FROM workflow_history WHERE workflow_id = $1"
                            + " ORDER BY sequence",
                    id);
            return new Timed(
                    cutoff,
                    thrown,
                    rows(commands + "'START'", id),
                    rows(commands + "'TIMER'", id),
                    rows("SELECT status, error_type, error_message FROM workflow_instances WHERE id = $1", id),
                    rows("SELECT destination_type, admitted_at, expires_at, deadline_at FROM outbox"),
                    texts(history, "entry_type"),
                    String.join(" ", texts(history, "payload")));
        }

        private List<Row> rows(String sql, WorkflowInstanceId... id) {
            var result = id.length == 0
                    ? AdmissionRig.await(pool.query(sql).execute())
                    : AdmissionRig.await(pool.preparedQuery(sql).execute(Tuple.of(id[0].value())));
            List<Row> found = new ArrayList<>();
            result.forEach(found::add);
            return found;
        }

        private long count(String sql, WorkflowInstanceId... id) {
            return rows(sql, id).getFirst().getLong("n");
        }

        private String scalar(String sql, WorkflowInstanceId id) {
            List<Row> found = rows(sql, id);
            return found.isEmpty() ? null : found.getFirst().getString(0);
        }

        @Override
        public void close() {
            try {
                AdmissionRig.await(application.shutdown());
            } finally {
                AdmissionRig.await(pool.close());
            }
        }
    }
}
