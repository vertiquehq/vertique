// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.AdmissionRig.await;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.engine.WorkflowEngineHandle;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.plan.DefaultRaceSafetyTargetRegistry;
import dev.vertique.workflow.plan.RaceSafetyTargetContributor;
import dev.vertique.workflow.plan.WorkflowPlanValidator;
import dev.vertique.workflow.postgresql.repository.PgBranchTokenRepository;
import dev.vertique.workflow.postgresql.repository.PgJoinStateRepository;
import dev.vertique.workflow.postgresql.repository.PgWorkflowDedupRepository;
import dev.vertique.workflow.postgresql.repository.PgWorkflowHistoryRepository;
import dev.vertique.workflow.postgresql.repository.PgWorkflowInstanceRepository;
import dev.vertique.workflow.postgresql.tasks.PgTaskStore;
import dev.vertique.workflow.postgresql.timer.PgTimerStore;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.sideeffect.Admission;
import dev.vertique.workflow.sideeffect.DeadlineRecorder;
import dev.vertique.workflow.sideeffect.IntentKind;
import dev.vertique.workflow.sideeffect.RecorderResult;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectRecorder;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

/**
 * What the workflow driver does with a bounded call whose admission the recorder reports wrongly, and with a bounded
 * call whose generated reply wait overruns the step cap, over a migrated PostgreSQL database.
 *
 * <p>The decision checks put a test recorder that offers the deadline capability under the real driver, the real
 * executor and the real repositories. The recorder answers every bounded call with one scripted decision: no decision
 * at all, an expiry one microsecond after the cutoff, an expiry at the cutoff, or the elapsed result. A missing
 * decision and a late expiry must each fail the segment with the driver's own {@link IllegalStateException}, not with
 * an {@link NullPointerException} or any other failure, and must leave no wait, timer, outbox row, recorded side
 * effect, decision or advance. The database stores one fixed text for every such failure, so the cause is read from
 * the executor's debug log of the failed segment. The same recorder answering an expiry at the cutoff, or the elapsed
 * result, shows that the guards refuse nothing else.
 *
 * <p>The step cap checks use the production application graph and the production recorder, with the cap as the only
 * change to the configuration. A cap that covers the dispatch but not the wait the dispatch enters directly lets the
 * recorder write the admission, and the segment then fails with the stored step-limit reason. The outbox's id
 * sequence, which no rollback undoes, shows that the write was made, while the committed tables show that none of it
 * survived. A cap that covers both nodes admits the same visit.
 *
 * <p>A test runs one node at a time, and closes it before the database is cleaned for the next.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class DeadlineAdmissionFailureIT {

    static final PostgresContainer db =
            new PostgresContainer().withDatabaseName("workflow_deadline_admission_failure_it");

    /** The cutoff of every visit: far enough ahead that only the scripted decision can make it elapse. */
    private static final Instant CUTOFF = Instant.parse("2099-01-01T00:00:00Z");

    /** How long the executor may take to run a start to the end of its segment. */
    private static final Duration IDLE_TIMEOUT = Duration.ofSeconds(30);

    private static final String MISSING_DECISION = "The recorder returned no admission decision for step 'probe'";
    private static final String LATE_EXPIRY = "The admission of step 'probe' expires after its cutoff";

    /** What a failed admission must not leave in the history, and what only an advance writes. */
    private static final List<String> NOT_IN_A_FAILED_HISTORY =
            List.of("SIDE_EFFECT_RECORDED", "TIMER_SCHEDULED", "SIGNAL_RECEIVED", "DECISION");

    @BeforeEach
    void prepare() throws Exception {
        ParcelFixture.migrate(db);
        AdmissionRig.clean(db);
    }

    // --- The decision the recorder reports ---

    @Test
    @DisplayName("a recorder that reports no decision fails the step with the driver's refusal and leaves nothing")
    void missingDecisionFailsTheStep(Vertx vertx) {
        try (FailureLog log = new FailureLog();
                StubNode node = new StubNode(vertx, Decision.MISSING)) {
            WorkflowInstanceId id = node.run("P7-failure-missing");

            assertThat(node.recorder.bounded)
                    .as("bounded calls the recorder decided")
                    .hasValue(1);
            assertRolledBack(node.pool, id, "P7-failure-missing", "DETERMINISTIC_FAILURE: ");
            log.assertFailedWith(MISSING_DECISION);
        }
    }

    @Test
    @DisplayName("an expiry after the cutoff fails the step with the driver's refusal and leaves nothing")
    void expiryAfterTheCutoffFailsTheStep(Vertx vertx) {
        try (FailureLog log = new FailureLog();
                StubNode node = new StubNode(vertx, Decision.LATE)) {
            WorkflowInstanceId id = node.run("P7-failure-late");

            assertThat(node.recorder.bounded)
                    .as("bounded calls the recorder decided")
                    .hasValue(1);
            assertRolledBack(node.pool, id, "P7-failure-late", "DETERMINISTIC_FAILURE: ");
            log.assertFailedWith(LATE_EXPIRY);
        }
    }

    @Test
    @DisplayName("an expiry at the cutoff is admitted, with one wait and one timer due at the cutoff")
    void expiryAtTheCutoffIsAdmitted(Vertx vertx) {
        try (FailureLog log = new FailureLog();
                StubNode node = new StubNode(vertx, Decision.AT_CUTOFF)) {
            WorkflowInstanceId id = node.run("P7-failure-at-cutoff");

            assertThat(node.recorder.bounded)
                    .as("bounded calls the recorder decided")
                    .hasValue(1);
            assertThat(node.recorder.ordinary)
                    .as("ordinary calls the recorder recorded")
                    .hasValue(0);
            Row instance = instance(node.pool, id);
            assertThat(instance.getString("status")).isEqualTo("WAITING");
            assertThat(instance.getString("current_step_id")).isEqualTo(AdmissionGraph.PROBE_REPLY);
            assertThat(history(node.pool, id)).isEqualTo(ParcelFixture.HISTORY_BEFORE_REPLY);
            List<Row> waits = waits(node.pool, id);
            assertThat(waits).as("one wait").hasSize(1);
            assertThat(AdmissionRig.instant(waits.getFirst(), "reply_expires_at"))
                    .as("the wait is stored with the expiry the recorder admitted")
                    .isEqualTo(CUTOFF);
            List<Row> timers = timers(node.pool, id);
            assertThat(timers).as("one timer").hasSize(1);
            assertThat(AdmissionRig.instant(timers.getFirst(), "fire_at"))
                    .as("the timer fires at the admitted expiry")
                    .isEqualTo(CUTOFF);
            assertThat(log.failures()).as("no segment failed").isEmpty();
        }
    }

    @Test
    @DisplayName("the elapsed result completes the elapsed step and records nothing of an admission")
    void elapsedResultTakesTheElapsedStep(Vertx vertx) {
        try (FailureLog log = new FailureLog();
                StubNode node = new StubNode(vertx, Decision.ELAPSED)) {
            WorkflowInstanceId id = node.run("P7-failure-elapsed");

            assertThat(node.recorder.bounded)
                    .as("bounded calls the recorder decided")
                    .hasValue(1);
            Row instance = instance(node.pool, id);
            assertThat(instance.getString("status")).isEqualTo("COMPLETED");
            assertThat(instance.getString("current_step_id")).isEqualTo(AdmissionGraph.CLOSED);
            assertThat(history(node.pool, id))
                    .doesNotContain("SIDE_EFFECT_RECORDED", "TIMER_SCHEDULED", "SIGNAL_RECEIVED");
            assertThat(waits(node.pool, id)).as("no wait").isEmpty();
            assertThat(timers(node.pool, id)).as("no timer").isEmpty();
            assertThat(log.failures()).as("no segment failed").isEmpty();
        }
    }

    // --- The step cap ---

    @Test
    @DisplayName("a cap that the generated wait overruns fails the step after the write and rolls the write back")
    void overrunByTheGeneratedWaitRollsTheAdmissionBack(Vertx vertx) {
        try (FailureLog log = new FailureLog();
                RealNode node = new RealNode(vertx, 1)) {
            long idsBefore = outboxIds(node.pool);

            WorkflowInstanceId id = node.start("P7-failure-cap-1");

            assertRolledBack(node.pool, id, "P7-failure-cap-1", "STEP_LIMIT: ");
            assertThat(outboxIds(node.pool))
                    .as("the recorder wrote its outbox row, which no rollback gives back the id of")
                    .isGreaterThan(idsBefore);
            assertThat(startError(node.pool, id))
                    .as("the stored reason names the cap the segment exceeded")
                    .contains("more than 1 steps");
            assertThat(log.failures()).as("one segment failed").hasSize(1);
            assertThat(log.failures().getFirst())
                    .extracting(IThrowableProxy::getClassName)
                    .anyMatch(name -> name.endsWith(".StepLimitExceededException"));
            assertThat(node.graph.parcelService().calls("P7-failure-cap-1"))
                    .as("no call of the service")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("a cap that covers the dispatch and the generated wait admits the same visit")
    void capThatCoversTheGeneratedWaitAdmits(Vertx vertx) {
        try (FailureLog log = new FailureLog();
                RealNode node = new RealNode(vertx, 2)) {
            long idsBefore = outboxIds(node.pool);

            WorkflowInstanceId id = node.start("P7-failure-cap-2");
            AdmissionRig.until("the visit to wait for its reply", () -> "WAITING".equals(status(node.pool, id)));

            assertThat(outboxIds(node.pool)).as("an outbox id was taken").isGreaterThan(idsBefore);
            assertThat(count(
                            node.pool,
                            "SELECT count(*) AS n FROM outbox WHERE headers->>'x-workflow-id' = $1",
                            id.value().toString()))
                    .as("the admitted outbox row")
                    .isOne();
            assertThat(waits(node.pool, id)).as("one wait").hasSize(1);
            assertThat(timers(node.pool, id)).as("one timer").hasSize(1);
            assertThat(history(node.pool, id)).isEqualTo(ParcelFixture.HISTORY_BEFORE_REPLY);
            assertThat(log.failures()).as("no segment failed").isEmpty();
        }
    }

    // --- What a failure leaves ---

    /**
     * Asserts that the start of the visit failed with the stored reason and that nothing of an admission, and no
     * progress, is committed: no outbox row, wait, timer, timer command, recorded side effect, decision or baseline,
     * and no wait on the instance. The failure itself is the one legitimate record: one failed history entry, the
     * failed instance and the failed command.
     */
    private static void assertRolledBack(Pool pool, WorkflowInstanceId id, String reference, String reason) {
        awaitStartFailed(pool, id);
        Row instance = instance(pool, id);
        assertThat(instance.getString("status")).as("the instance is failed").isEqualTo("FAILED");
        assertThat(instance.getString("error_type"))
                .as("the failure is recorded")
                .isNotBlank();
        assertThat(instance.getString("wait_type"))
                .as("the instance waits for nothing")
                .isNull();
        assertThat(instance.getString("wait_key")).isNull();
        assertThat(startError(pool, id))
                .as("the command keeps the one stored text of the failure")
                .startsWith(reason);

        assertThat(count(
                        pool,
                        "SELECT count(*) AS n FROM outbox WHERE headers->>'x-workflow-id' = $1"
                                + " OR payload->>'reference' = $2",
                        id.value().toString(),
                        reference))
                .as("no outbox row")
                .isZero();
        assertThat(waits(pool, id)).as("no reply wait").isEmpty();
        assertThat(timers(pool, id)).as("no timer").isEmpty();
        assertThat(count(
                        pool,
                        "SELECT count(*) AS n FROM workflow_commands WHERE workflow_id = $1"
                                + " AND kind NOT IN ('START', 'RETRY')",
                        id.value()))
                .as("no timer or other command")
                .isZero();
        List<String> history = history(pool, id);
        assertThat(history)
                .as("nothing an advance or an admission records")
                .doesNotContainAnyElementsOf(NOT_IN_A_FAILED_HISTORY);
        assertThat(Collections.frequency(history, "FAILED"))
                .as("the failure is recorded once")
                .isOne();
    }

    /**
     * Waits for the start command to settle, as failed or as complete, and asserts that it failed. A start that an
     * admission check wrongly lets through completes instead, and is reported by its state, not by a timeout.
     */
    private static void awaitStartFailed(Pool pool, WorkflowInstanceId id) {
        AdmissionRig.until("the start command to settle", () -> {
            String state = startState(pool, id);
            return state.equals("FAILED") || state.equals("COMPLETE");
        });
        assertThat(startState(pool, id))
                .as("the start command must fail, not complete")
                .isEqualTo("FAILED");
    }

    // --- Reading ---

    private static List<Row> rows(Pool pool, String sql, Object... args) {
        List<Row> result = new ArrayList<>();
        var rows = args.length == 0
                ? await(pool.query(sql).execute())
                : await(pool.preparedQuery(sql).execute(Tuple.tuple(Arrays.asList(args))));
        rows.forEach(result::add);
        return result;
    }

    private static long count(Pool pool, String sql, Object... args) {
        return rows(pool, sql, args).getFirst().getLong("n");
    }

    private static List<Row> waits(Pool pool, WorkflowInstanceId id) {
        return rows(pool, "SELECT * FROM workflow_signal_waits WHERE instance_id = $1", id.value());
    }

    private static List<Row> timers(Pool pool, WorkflowInstanceId id) {
        return rows(pool, "SELECT * FROM workflow_timers WHERE workflow_id = $1", id.value());
    }

    private static Row instance(Pool pool, WorkflowInstanceId id) {
        return rows(pool, "SELECT * FROM workflow_instances WHERE id = $1", id.value())
                .getFirst();
    }

    private static String status(Pool pool, WorkflowInstanceId id) {
        List<Row> found = rows(pool, "SELECT status FROM workflow_instances WHERE id = $1", id.value());
        return found.isEmpty() ? null : found.getFirst().getString("status");
    }

    private static List<String> history(Pool pool, WorkflowInstanceId id) {
        return rows(
                        pool,
                        "SELECT entry_type FROM workflow_history WHERE workflow_id = $1 ORDER BY sequence",
                        id.value())
                .stream()
                .map(row -> row.getString("entry_type"))
                .toList();
    }

    private static String startState(Pool pool, WorkflowInstanceId id) {
        List<Row> found =
                rows(pool, "SELECT state FROM workflow_commands WHERE workflow_id = $1 AND kind = 'START'", id.value());
        return found.isEmpty() ? "" : found.getFirst().getString("state");
    }

    private static String startError(Pool pool, WorkflowInstanceId id) {
        return rows(
                        pool,
                        "SELECT last_error FROM workflow_commands WHERE workflow_id = $1 AND kind = 'START'",
                        id.value())
                .getFirst()
                .getString("last_error");
    }

    /** The count of ids the outbox has taken, which a rollback does not undo. */
    private static long outboxIds(Pool pool) {
        String sequence = rows(pool, "SELECT pg_catalog.pg_get_serial_sequence('outbox', 'id') AS name")
                .getFirst()
                .getString("name");
        return rows(pool, "SELECT CASE WHEN is_called THEN last_value ELSE 0 END AS n FROM " + sequence)
                .getFirst()
                .getLong("n");
    }

    // --- The nodes ---

    /** The one decision a test recorder gives every bounded call. */
    private enum Decision {
        /** A successful future that holds no decision at all. */
        MISSING,
        /** An admission that expires one microsecond after the cutoff. */
        LATE,
        /** An admission that expires at the cutoff. */
        AT_CUTOFF,
        /** The empty result, which means the cutoff had passed. */
        ELAPSED
    }

    /** A recorder that offers the deadline capability and records nothing but how often it was asked. */
    private static final class ScriptedRecorder implements DeadlineRecorder<SqlClient> {
        final AtomicInteger bounded = new AtomicInteger();
        final AtomicInteger ordinary = new AtomicInteger();
        private final Decision decision;

        ScriptedRecorder(Decision decision) {
            this.decision = decision;
        }

        @Override
        public IntentKind kind() {
            return IntentKind.SERVICE;
        }

        @Override
        public Future<RecorderResult> record(WorkflowSideEffectIntent intent, SqlClient tx) {
            ordinary.incrementAndGet();
            return Future.succeededFuture(RecorderResult.empty());
        }

        @Override
        public Future<Optional<Admission>> recordBefore(
                WorkflowSideEffectIntent intent, Instant deadline, Duration budget, SqlClient tx) {
            bounded.incrementAndGet();
            Instant admitted = deadline.minusSeconds(1);
            return Future.succeededFuture(
                    switch (decision) {
                        case MISSING -> null;
                        case LATE -> Optional.of(new Admission(1L, admitted, deadline.plusNanos(1_000)));
                        case AT_CUTOFF -> Optional.of(new Admission(1L, admitted, deadline));
                        case ELAPSED -> Optional.empty();
                    });
        }
    }

    /**
     * The production engine over the real repositories and the real executor, with the scripted recorder as the only
     * recorder of service calls. The executor runs only the starts this engine recorded.
     */
    private static final class StubNode implements AutoCloseable {
        final Pool pool;
        final ScriptedRecorder recorder;
        private final WorkflowEngineHandle engine;

        StubNode(Vertx vertx, Decision decision) {
            this.pool = RelayGraph.pool(vertx, db.toPoolConfig(), RelayGraph.options(db));
            this.recorder = new ScriptedRecorder(decision);
            PgDbExceptionMapper mapper = new PgDbExceptionMapper();
            DefaultWorkflowRegistry registry = new DefaultWorkflowRegistry(new WorkflowPlanValidator(
                    new DefaultRaceSafetyTargetRegistry(Set.<RaceSafetyTargetContributor>of())));
            registry.register(
                    new AdmissionGraph.Bounded(AdmissionGraph.DEFINITION_30_SECONDS, AdmissionGraph.BUDGET_30_SECONDS));
            this.engine = PgWorkflowEngineTestSupport.create(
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
        }

        /** Starts one visit and returns when the executor has nothing left to run for it. */
        WorkflowInstanceId run(String reference) {
            StartCommand command = new StartCommand(
                    AdmissionGraph.DEFINITION_30_SECONDS,
                    AdmissionGraph.Contract.class.getName(),
                    new AdmissionGraph.Start(reference, CUTOFF.toString()),
                    reference,
                    null,
                    null,
                    null,
                    null,
                    null);
            WorkflowInstanceId id = await(engine.start(command));
            await(engine.executionProbe().awaitIdle(id, IDLE_TIMEOUT));
            return id;
        }

        @Override
        public void close() {
            try {
                await(engine.executor().stop());
            } finally {
                await(pool.close());
            }
        }
    }

    /**
     * The production application graph of the admission proofs, with the executor on and the relay off, and with the
     * step cap of one segment as the only configuration the proofs vary.
     */
    private static final class RealNode implements AutoCloseable {
        final Pool pool;
        final AdmissionGraph.ComponentGraph graph;
        private final VertiqueApplicationHandle<?> application;

        RealNode(Vertx vertx, int stepCap) {
            var options = RelayGraph.options(db);
            this.pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
            JsonObject config = RelayGraph.config(null);
            config.getJsonObject("workflow")
                    .getJsonObject("executor")
                    .put("enabled", true)
                    .put("maxStepsPerSegment", stepCap);
            config.getJsonObject("workflow").put("recording", new JsonObject().put("lockTimeoutMs", 25_000L));
            config.put("services", new JsonObject().put("sendTimeoutMs", 10_000L));
            VertiqueApplicationHandle<AdmissionGraph.ComponentGraph> started = null;
            try {
                AdmissionGraph.ComponentGraph built = DaggerAdmissionGraph_ComponentGraph.builder()
                        .vertxModule(new VertxModule(vertx, config))
                        .infrastructure(new RelayGraph.Infrastructure(pool, options))
                        .build();
                started = await(RelayGraph.start(vertx, built));
                await(built.deployer().undeploy(AdmissionRig.RELAY));
                this.graph = built;
                this.application = started;
            } catch (RuntimeException | Error failure) {
                try {
                    if (started != null) await(started.shutdown());
                } finally {
                    await(pool.close());
                }
                throw failure;
            }
        }

        /** Starts one visit of the bounded call in its own transaction. */
        WorkflowInstanceId start(String reference) {
            StartCommand command = new StartCommand(
                    AdmissionGraph.DEFINITION_30_SECONDS,
                    AdmissionGraph.Contract.class.getName(),
                    new AdmissionGraph.Start(reference, CUTOFF.toString()),
                    reference,
                    null,
                    null,
                    null,
                    null,
                    null);
            return await(
                    pool.withTransaction(tx -> graph.transactionalOperations().start(command, tx)));
        }

        @Override
        public void close() {
            try {
                await(application.shutdown());
            } finally {
                await(pool.close());
            }
        }
    }

    // --- The cause of a failed segment ---

    /**
     * The failures the executor logged for its segments while the log is open. The database keeps one fixed text for
     * every failure of its kind, so this log is the only place the exception of a segment can be read.
     */
    private static final class FailureLog implements AutoCloseable {
        private static final String RUNNER = "dev.vertique.workflow.engine.executor.SegmentRunner";

        private final Logger logger = (Logger) LoggerFactory.getLogger(RUNNER);
        private final Level previous = logger.getLevel();
        private final ListAppender<ILoggingEvent> events = new ListAppender<>();

        FailureLog() {
            events.start();
            logger.addAppender(events);
            logger.setLevel(Level.DEBUG);
        }

        /** The exception chain, outermost first, of every segment that failed since the log was opened. */
        List<List<IThrowableProxy>> failures() {
            List<List<IThrowableProxy>> failures = new ArrayList<>();
            for (ILoggingEvent event : List.copyOf(events.list)) {
                if (event.getThrowableProxy() == null || !event.getMessage().startsWith("Segment failure of command")) {
                    continue;
                }
                List<IThrowableProxy> chain = new ArrayList<>();
                for (IThrowableProxy proxy = event.getThrowableProxy(); proxy != null; proxy = proxy.getCause()) {
                    chain.add(proxy);
                }
                failures.add(chain);
            }
            return failures;
        }

        /**
         * Asserts that exactly one segment failed, that the driver's own {@link IllegalStateException} with this
         * message is in its chain, and that no {@link NullPointerException} is.
         */
        void assertFailedWith(String message) {
            List<List<IThrowableProxy>> failures = failures();
            assertThat(failures).as("one segment failed").hasSize(1);
            List<IThrowableProxy> chain = failures.getFirst();
            assertThat(chain).as("the driver refuses the admission itself").anySatisfy(proxy -> {
                assertThat(proxy.getClassName()).isEqualTo(IllegalStateException.class.getName());
                assertThat(proxy.getMessage()).isEqualTo(message);
            });
            assertThat(chain)
                    .extracting(IThrowableProxy::getClassName)
                    .as("a dropped check must not surface as a failure of another kind")
                    .doesNotContain(NullPointerException.class.getName());
        }

        @Override
        public void close() {
            logger.detachAppender(events);
            logger.setLevel(previous);
            events.stop();
        }
    }
}
