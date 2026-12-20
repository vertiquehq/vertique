// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.executor;

import static dev.vertique.workflow.postgresql.executor.ExecutorFixture.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.IsolationLevel;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityContexts;
import dev.vertique.security.SystemIdentities;
import dev.vertique.workflow.engine.ReplySignalsTestBridge;
import dev.vertique.workflow.engine.spi.ClaimedCommand;
import dev.vertique.workflow.engine.spi.CommandHead;
import dev.vertique.workflow.engine.spi.RecordedTimer;
import dev.vertique.workflow.engine.spi.SignalWaitRecord;
import dev.vertique.workflow.engine.spi.TimerCommandSpec;
import dev.vertique.workflow.engine.spi.TimerCommandSpec.FireTime;
import dev.vertique.workflow.engine.spi.WorkflowCommandRepository;
import dev.vertique.workflow.engine.spi.WorkflowTransactionRunner;
import dev.vertique.workflow.exception.WorkflowSignalNoMatchException;
import dev.vertique.workflow.ops.CorrelatedSignalReceipt;
import dev.vertique.workflow.ops.CorrelatedSignalReceipt.Outcome;
import dev.vertique.workflow.ops.RelayedSignals;
import dev.vertique.workflow.ops.ServiceFailure;
import dev.vertique.workflow.ops.ServiceFailure.Reason;
import dev.vertique.workflow.ops.SignalProvenance;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.plan.ReplySignals;
import dev.vertique.workflow.postgresql.executor.ExecutorFixture.CommandRow;
import dev.vertique.workflow.postgresql.executor.ExecutorFixture.Node;
import dev.vertique.workflow.postgresql.executor.ReplyStepFixture.Mode;
import dev.vertique.workflow.postgresql.executor.ReplyStepFixture.WaitRecord;
import dev.vertique.workflow.postgresql.repository.PgWorkflowSignalWaitRepository;
import dev.vertique.workflow.timer.TimerPurpose;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The first reply of a timed wait against the timeout of that wait, in the real PostgreSQL parcel path.
 *
 * <p>A reply that is recorded before the timeout is due must win even when its transaction commits after the due time
 * and even when the timeout was claimed first. The scenarios use the ordinary reply fixture with a persisted wait, the
 * real repositories, the instance execution lock and gates in the executor; they wait on those gates and on observed
 * database state, never for a fixed time. A reply recorded
 * "just before the due time" is recorded under a test-only {@code clock_timestamp()} in a schema this class owns and
 * puts in front of {@code pg_catalog} for that one transaction, so that the recording time sits exactly one
 * millisecond before the fire time of the timeout while the real clock is already past it.
 *
 * <p>Every scenario runs twice: once on the ordinary wait of the fixture, and once on the same wait after the reply
 * cutoff was stored through the repositories, with the timeout moved to it, as a bounded entry leaves them. The bounded
 * scenarios do not need a producer of bounded calls.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 480, unit = TimeUnit.SECONDS)
class DeadlineWaitIT {
    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("workflow_deadline_wait_it")
            .withMigration("classpath:db/migration/workflow");

    private static final String CLOCK_SCHEMA = "zz_deadline_wait_clock";
    private static final String CLOCK_SETTING = "zz.deadline_wait_clock";
    private static final String CLOCK_SEARCH_PATH =
            "SET LOCAL search_path TO " + CLOCK_SCHEMA + ", \"$user\", public, pg_catalog";
    private static final Duration WAIT = Duration.ofSeconds(20);

    /** The reply that arrives first, with the step the instance must reach and the state it must carry. */
    enum Answer {
        SUCCESS("after", "reserved-1", null),
        FAILURE("failure-route", "REPORTED:1", new ServiceFailure(Reason.REPORTED, 1)),
        REFUSED("failure-route", "REPLY_REFUSED:0", new ServiceFailure(Reason.REPLY_REFUSED, 0));

        private final String step;
        private final String marker;
        private final ServiceFailure failure;

        Answer(String step, String marker, @Nullable ServiceFailure failure) {
            this.step = step;
            this.marker = marker;
            this.failure = failure;
        }

        Future<CorrelatedSignalReceipt> record(Node node, WorkflowInstanceId id, UUID waitId, SqlClient tx) {
            RelayedSignals<SqlClient> relayed = ReplySignalsTestBridge.relayedSignals(node.engine);
            SignalProvenance provenance = SignalProvenance.outbox("inventory.reserve", 7L);
            return failure == null
                    ? relayed.signalWait(id, waitId, new ReplyStepFixture.Reserved("reserved-1"), provenance, tx)
                    : relayed.failWait(id, waitId, failure, provenance, tx);
        }
    }

    @Test
    void prioritizeTimelyAnswer() {
        for (Answer answer : Answer.values()) {
            for (boolean bounded : new boolean[] {false, true}) {
                timelyAnswerWins(answer, false, bounded);
                timelyAnswerWins(answer, true, bounded);
            }
        }
    }

    /**
     * One timely first reply against the timeout of its wait.
     *
     * @param answer     the reply
     * @param preclaimed whether an executor claims the due timeout before the reply is recorded, so that the timeout
     *                   segment already exists and has to meet the lock the recording holds
     * @param bounded    whether the wait carries a stored reply cutoff and its timeout fires at exactly that cutoff
     */
    private void timelyAnswerWins(Answer answer, boolean preclaimed, boolean bounded) {
        String label = (bounded ? "bounded " : "ordinary ")
                + answer
                + (preclaimed ? " after the timeout was claimed" : " held through the due time");
        Gate gate = new Gate();
        HeldRecording held = null;
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            try {
                installClock(f);
                Node node = f.node()
                        .commands(gate.commands())
                        .runner(gate.segments())
                        .build();
                WorkflowInstanceId id = f.startCall(node);
                node.startExecutor();
                node.awaitIdle(id);
                node.stopExecutor();
                WaitRecord wait = f.waitRecords(id).getFirst();
                assertThat(timeoutCommand(f, id).state())
                        .as(label + ": the timeout is scheduled")
                        .isEqualTo("PENDING");
                long openBefore = f.openSignals(id);
                Instant cutoff = null;
                if (bounded) {
                    cutoff = dueInstant(f);
                    bind(f, id, wait.waitId(), cutoff);
                    assertThat(timeoutCommand(f, id).fireAt().toInstant())
                            .as(label + ": precondition, the timeout fires at the cutoff")
                            .isEqualTo(cutoff);
                }

                if (preclaimed) {
                    if (!bounded) {
                        f.makeTimeoutDue(id);
                    }
                    OffsetDateTime fireAt = timeoutCommand(f, id).fireAt();
                    gate.holdSegments.set(true);
                    node.startExecutor();
                    get(gate.timerClaimed);
                    assertThat(timeoutCommand(f, id).state())
                            .as(label + ": the timeout is claimed before the reply exists")
                            .isEqualTo("CLAIMED");
                    held = hold(
                            f,
                            node,
                            id,
                            wait.waitId(),
                            answer,
                            fireAt.toInstant().minusMillis(1));
                    get(held.recorded());
                    gate.segmentsOpen.complete(null);
                    ExecutorFixture.awaitCondition(
                            "the claimed timeout segment to meet the held instance lock",
                            WAIT,
                            () -> gate.busySegments.get() >= 1);
                } else {
                    held = hold(f, node, id, wait.waitId(), answer, bounded ? cutoff.minusMillis(1) : null);
                    get(held.recorded());
                    if (!bounded) {
                        f.makeTimeoutDue(id);
                    }
                    node.startExecutor();
                    ExecutorFixture.awaitCondition(
                            "a claim of the due timeout to meet the held instance lock",
                            WAIT,
                            () -> gate.busyClaims.get() >= 1);
                }

                // While the recording is held, nothing of it is visible and the wait is still open
                assertThat(f.fixture.holdersOfX(id))
                        .as(label + ": the recording holds the instance lock")
                        .isNotEmpty();
                assertThat(count(f, id, "workflow_commands", "kind = 'SIGNAL'"))
                        .as(label + ": the held recording is not visible")
                        .isZero();
                assertThat(f.fixture.instanceOf(id).currentStepId())
                        .as(label + ": the instance still waits")
                        .isEqualTo(wait.stepId());

                // When the recording commits after the due time
                held.release().complete(null);
                assertThat(await(held.committed()).outcome()).as(label).isEqualTo(Outcome.RECORDED);
                node.awaitIdle(id);
                node.stopExecutor();

                // Then the earlier reply is the one outcome: applied once, the timeout cancelled and never taken
                CommandRow signal = f.fixture.commandsOf(id).stream()
                        .filter(row -> row.kind().equals("SIGNAL"))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError(label + ": no reply command"));
                OffsetDateTime fireAt = timeoutCommand(f, id).fireAt();
                assertThat(signal.recordedAt())
                        .as(label + ": the reply was recorded before the timeout was due")
                        .isBefore(fireAt);
                if (preclaimed || bounded) {
                    assertThat(Duration.between(signal.recordedAt(), fireAt))
                            .as(label + ": the reply was recorded one millisecond before the due time")
                            .isEqualTo(Duration.ofMillis(1));
                    assertThat(clockReads(f))
                            .as(label + ": the recording read the test clock")
                            .isPositive();
                }
                assertAnsweredOnce(f, id, answer, openBefore, label);
                assertDuplicatesChangeNothing(f, node, id, wait.waitId(), label);
            } finally {
                if (held != null) {
                    held.release().complete(null);
                }
                gate.segmentsOpen.complete(null);
                dropClock(f);
            }
        }
    }

    @Test
    void keepPastDue() {
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            Node node = f.node().build();
            WorkflowInstanceId id = f.startCall(node);
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            WaitRecord wait = f.waitRecords(id).getFirst();
            Pool observer = f.fixture.observer();
            PgWorkflowCommandRepository commands = new PgWorkflowCommandRepository(observer, new PgDbExceptionMapper());
            Instant due = dueInstant(f);
            TimerCommandSpec spec = new TimerCommandSpec(
                    id,
                    TimerPurpose.SIGNAL_TIMEOUT,
                    wait.stepId(),
                    null,
                    null,
                    null,
                    null,
                    new FireTime.At(due),
                    List.of(wait.signalName(), ReplySignals.failureNameFor(wait.signalName())));

            // Given an ordinary timer whose instant is already past when it is recorded
            RecordedTimer ordinary = await(observer.withTransaction(
                    tx -> commands.lockInstance(id, tx).compose(locked -> commands.recordTimer(spec, tx))));
            TimerRow ordinaryRow = timerRow(f, ordinary);
            // Then it keeps the recording-time clamp
            assertThat(ordinary.fireAt()).as("ordinary: the answer").isEqualTo(ordinaryRow.commandFireAt());
            assertThat(ordinaryRow.commandFireAt())
                    .as("ordinary: fire time is the recording time")
                    .isEqualTo(ordinaryRow.recordedAt());
            assertThat(ordinaryRow.commandFireAt())
                    .as("ordinary: later than the instant")
                    .isAfter(due);
            assertThat(ordinaryRow.commandAvailableAt())
                    .as("ordinary: availability")
                    .isEqualTo(ordinaryRow.recordedAt());

            bind(f, id, wait.waitId(), due);

            // When the bounded call records the same instant
            RecordedTimer bounded = await(observer.withTransaction(
                    tx -> commands.lockInstance(id, tx).compose(locked -> commands.recordReplyTimer(spec, due, tx))));
            TimerRow row = timerRow(f, bounded);

            // Then the exact earlier due time stands at every place it is kept, and recording is not backdated
            assertThat(bounded.fireAt()).as("bounded: the recorded timer").isEqualTo(due);
            assertThat(row.commandFireAt()).as("bounded: command fire time").isEqualTo(due);
            assertThat(row.commandAvailableAt())
                    .as("bounded: command availability")
                    .isEqualTo(due);
            assertThat(row.timerFireAt()).as("bounded: timer row fire time").isEqualTo(due);
            assertThat(row.recordedAt())
                    .as("bounded: the true recording time is kept")
                    .isAfter(due);
            assertThat(row.state()).as("bounded: the command").isEqualTo("PENDING");
            assertThat(row.status()).as("bounded: the timer row").isEqualTo("SCHEDULED");
            assertThat(row.eligibleNow()).as("bounded: immediately eligible").isTrue();
            assertThat(row.kind()).as("bounded: still a timeout").isEqualTo("TIMEOUT");

            // And a timer whose command failed is offered again with the exact due time, not a new clamp
            await(observer.preparedQuery("UPDATE workflow_commands SET state = 'FAILED' WHERE id = $1")
                    .execute(Tuple.of(bounded.commandId())));
            await(observer.preparedQuery("UPDATE workflow_timers SET status = 'FAILED' WHERE timer_id = $1")
                    .execute(Tuple.of(bounded.timerId())));
            int rearmed = await(observer.withTransaction(
                    tx -> commands.lockInstance(id, tx).compose(locked -> commands.rearmTimers(id, tx))));
            assertThat(rearmed).as("rearm: one timer offered again").isEqualTo(1);
            Row again = await(observer.preparedQuery("SELECT id, state, fire_at, available_at FROM workflow_commands "
                                    + "WHERE timer_id = $1 ORDER BY id DESC LIMIT 1")
                            .execute(Tuple.of(bounded.timerId())))
                    .iterator()
                    .next();
            assertThat(again.getLong("id")).as("rearm: a new command").isGreaterThan(bounded.commandId());
            assertThat(again.getString("state")).as("rearm: the new command").isEqualTo("PENDING");
            assertThat(again.getOffsetDateTime("fire_at").toInstant())
                    .as("rearm: fire time")
                    .isEqualTo(due);
            assertThat(again.getOffsetDateTime("available_at").toInstant())
                    .as("rearm: availability")
                    .isEqualTo(due);
            assertThat(timerRow(f, bounded).timerFireAt())
                    .as("rearm: timer row")
                    .isEqualTo(due);
        }
    }

    @Test
    void rejectLateFirstAnswer() {
        for (Answer answer : Answer.values()) {
            lateAnswerIsNoMatch(answer);
            lateAnswerAcrossLockWait(answer);
            answerJustBeforeTheCutoffIsRecorded(answer);
        }
        ordinaryWaitRecordsALateAnswer();
    }

    /**
     * An unanswered bounded wait, a first reply at the cutoff and later, before and after the timeout took the wait.
     * Every refused reply leaves no command, dedup claim, queue position or open count, even when the caller catches
     * the refusal and commits.
     */
    private void lateAnswerIsNoMatch(Answer answer) {
        String label = "late " + answer;
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            try {
                installClock(f);
                Node node = f.node().build();
                WorkflowInstanceId id = f.startCall(node);
                node.startExecutor();
                node.awaitIdle(id);
                node.stopExecutor();
                WaitRecord wait = f.waitRecords(id).getFirst();
                Instant cutoff = dueInstant(f);
                bind(f, id, wait.waitId(), cutoff);
                Footprint before = footprint(f, id);

                // At the cutoff exactly, the caller catches the refusal and commits its transaction anyway
                Object atCutoff = await(tryRecord(f, node, id, wait.waitId(), answer, cutoff));
                assertThat(atCutoff)
                        .as(label + ": a first reply at the cutoff is no match")
                        .isInstanceOf(WorkflowSignalNoMatchException.class);
                assertThat(clockReads(f))
                        .as(label + ": the recording read the test clock")
                        .isPositive();
                assertThat(footprint(f, id))
                        .as(label + ": nothing leaked at the cutoff")
                        .isEqualTo(before);

                // The entry is open, unanswered and its stored cutoff is the control the gate checks
                assertThat(lock(f, node, id, wait.waitId(), cutoff).unanswered())
                        .as(label + ": an open unanswered entry")
                        .isTrue();
                assertThat(lock(f, node, id, wait.waitId(), cutoff).advisoryLocks())
                        .as(label + ": the check holds the instance lock")
                        .isPositive();
                assertThat(catchThrowable(() -> lock(f, node, id, wait.waitId(), cutoff.plusMillis(1))))
                        .as(label + ": a mismatched cutoff is refused")
                        .isNotNull();

                // Later, by the real clock, before the timeout took the wait
                assertThat(await(tryRecord(f, node, id, wait.waitId(), answer, null)))
                        .as(label + ": a late first reply is no match")
                        .isInstanceOf(WorkflowSignalNoMatchException.class);
                assertThat(footprint(f, id))
                        .as(label + ": nothing leaked before the timeout")
                        .isEqualTo(before);
                assertThat(f.waitRecords(id))
                        .as(label + ": the wait is still open")
                        .hasSize(1);

                // The timeout alone takes the wait, once
                node.startExecutor();
                node.awaitIdle(id);
                node.stopExecutor();
                var instance = f.fixture.instanceOf(id);
                assertThat(instance.currentStepId())
                        .as(label + ": the timeout path")
                        .isEqualTo("timed-out");
                assertThat(instance.status())
                        .as(label + ": the timeout path ended")
                        .isEqualTo("COMPLETED");
                assertThat(timeoutTimerStatuses(f, id))
                        .as(label + ": the timeout fired")
                        .containsExactly("FIRED");
                assertThat(Collections.frequency(f.fixture.historyOf(id), "TIMEOUT"))
                        .as(label + ": the timeout is recorded once")
                        .isEqualTo(1);
                assertThat(f.waitRecords(id)).as(label + ": the wait is closed").isEmpty();
                Footprint after = footprint(f, id);
                assertThat(after.signals()).as(label + ": no reply command").isZero();
                assertThat(after.dedup()).as(label + ": no dedup claim").isZero();
                assertThat(after.open()).as(label + ": no open count").isEqualTo(before.open());

                // And after the timeout, the same reply, the opposite reply and the check all see a closed wait
                for (Answer other : Answer.values()) {
                    assertThat(await(tryRecord(f, node, id, wait.waitId(), other, null)))
                            .as(label + ": " + other + " after the timeout is no match")
                            .isInstanceOf(WorkflowSignalNoMatchException.class);
                }
                assertThat(footprint(f, id))
                        .as(label + ": nothing leaked after the timeout")
                        .isEqualTo(after);
                assertThat(lock(f, node, id, wait.waitId(), cutoff).unanswered())
                        .as(label + ": a closed entry is not unanswered")
                        .isFalse();
            } finally {
                dropClock(f);
            }
        }
    }

    /** The cutoff passes while the recording waits for the instance lock; the real lock wait decides, not a shim. */
    private void lateAnswerAcrossLockWait(Answer answer) {
        String label = "across a lock wait " + answer;
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            Node node = f.node().build();
            WorkflowInstanceId id = f.startCall(node);
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            WaitRecord wait = f.waitRecords(id).getFirst();
            Instant cutoff = f.fixture
                    .databaseNow()
                    .toInstant()
                    .truncatedTo(ChronoUnit.MICROS)
                    .plusSeconds(3);
            bind(f, id, wait.waitId(), cutoff);
            Footprint before = footprint(f, id);
            try (ExecutorFixture.HeldLock held = f.fixture.holdExecutionLock(id)) {
                Future<Object> attempt = tryRecord(f, node, id, wait.waitId(), answer, null);
                ExecutorFixture.awaitCondition(
                        "the recording to wait for the instance lock",
                        WAIT,
                        () -> f.fixture.ungrantedAdvisoryLocks() > 0);
                assertThat(f.fixture.databaseNow().toInstant())
                        .as(label + ": the cutoff is still ahead when the recording starts to wait")
                        .isBefore(cutoff);
                ExecutorFixture.awaitCondition(
                        "the database clock to pass the cutoff",
                        Duration.ofSeconds(10),
                        () -> f.fixture.databaseNow().toInstant().isAfter(cutoff));
                held.commit();
                assertThat(await(attempt))
                        .as(label + ": the first reply is no match once the cutoff passed during the wait")
                        .isInstanceOf(WorkflowSignalNoMatchException.class);
            }
            assertThat(footprint(f, id)).as(label + ": nothing leaked").isEqualTo(before);
            assertThat(f.waitRecords(id)).as(label + ": the wait is still open").hasSize(1);
        }
    }

    /**
     * One microsecond before the cutoff the first reply is recorded; every later repeat, in either name and before or
     * after it is applied, is a duplicate and changes nothing.
     */
    private void answerJustBeforeTheCutoffIsRecorded(Answer answer) {
        String label = "just before the cutoff " + answer;
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            try {
                installClock(f);
                Node node = f.node().build();
                WorkflowInstanceId id = f.startCall(node);
                node.startExecutor();
                node.awaitIdle(id);
                node.stopExecutor();
                WaitRecord wait = f.waitRecords(id).getFirst();
                Instant cutoff = dueInstant(f);
                bind(f, id, wait.waitId(), cutoff);
                long openBefore = f.openSignals(id);

                Object recorded = await(tryRecord(f, node, id, wait.waitId(), answer, cutoff.minusNanos(1_000)));
                assertThat(recorded).as(label).isInstanceOf(CorrelatedSignalReceipt.class);
                assertThat(((CorrelatedSignalReceipt) recorded).outcome())
                        .as(label)
                        .isEqualTo(Outcome.RECORDED);
                assertThat(clockReads(f))
                        .as(label + ": the recording read the test clock")
                        .isPositive();
                assertDuplicatesChangeNothing(f, node, id, wait.waitId(), label + " before it is applied");

                node.startExecutor();
                node.awaitIdle(id);
                node.stopExecutor();
                assertAnsweredOnce(f, id, answer, openBefore, label);
                assertDuplicatesChangeNothing(f, node, id, wait.waitId(), label + " after it is applied");
            } finally {
                dropClock(f);
            }
        }
    }

    /** An ordinary wait stores no cutoff and keeps taking a reply that arrives after its timeout was due. */
    private void ordinaryWaitRecordsALateAnswer() {
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            Node node = f.node().build();
            WorkflowInstanceId id = f.startCall(node);
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            WaitRecord wait = f.waitRecords(id).getFirst();
            PgWorkflowSignalWaitRepository waits =
                    new PgWorkflowSignalWaitRepository(f.fixture.observer(), new PgDbExceptionMapper());
            SignalWaitRecord stored = await(
                            f.fixture.observer().withTransaction(tx -> waits.findById(wait.waitId(), tx)))
                    .orElseThrow();
            assertThat(stored.replyExpiresAt())
                    .as("an ordinary wait stores no cutoff")
                    .isNull();
            f.makeTimeoutDue(id);
            assertThat(f.signalWait(node, id, wait.waitId(), new ReplyStepFixture.Reserved("reserved-1"))
                            .outcome())
                    .as("an ordinary wait records a reply after its timeout is due")
                    .isEqualTo(Outcome.RECORDED);
            assertThat(count(f, id, "workflow_commands", "kind = 'SIGNAL'")).isEqualTo(1);
        }
    }

    // --- Bounded wait set-up ---

    /** Now on the database clock, to the microsecond, a quarter of a second ago: past, with room for the checks. */
    private static Instant dueInstant(ReplyStepFixture f) {
        return f.fixture
                .databaseNow()
                .toInstant()
                .truncatedTo(ChronoUnit.MICROS)
                .minusMillis(250);
    }

    /**
     * Stores the reply cutoff on the wait through the signal wait repository and moves the timeout of the wait to the
     * cutoff, the two rows a bounded entry leaves; the executor must be stopped. The cutoff is read back as a
     * precondition.
     */
    private static void bind(ReplyStepFixture f, WorkflowInstanceId id, UUID waitId, Instant cutoff) {
        Pool observer = f.fixture.observer();
        storeCutoff(f, id, waitId, cutoff);
        Row command = await(observer.preparedQuery("UPDATE workflow_commands SET fire_at = $2, available_at = $2, "
                                + "target_json = target_json || jsonb_build_object('waitId', $3::text) "
                                + "WHERE workflow_id = $1 AND kind = 'TIMER' AND timer_kind = 'TIMEOUT' "
                                + "AND state = 'PENDING' RETURNING id")
                        .execute(Tuple.of(id.value(), cutoff.atOffset(ZoneOffset.UTC), waitId.toString())))
                .iterator()
                .next();
        await(observer.preparedQuery("UPDATE workflow_timers SET fire_at = $2 WHERE command_id = $1")
                .execute(Tuple.of(command.getLong("id"), cutoff.atOffset(ZoneOffset.UTC))));
    }

    private record Checked(boolean unanswered, long advisoryLocks) {}

    /** Asks the reply gate whether the entry is open and unanswered, and how many advisory locks the check holds. */
    private static Checked lock(ReplyStepFixture f, Node node, WorkflowInstanceId id, UUID waitId, Instant cutoff) {
        RelayedSignals<SqlClient> relayed = ReplySignalsTestBridge.relayedSignals(node.engine);
        return await(f.caller(() -> node.pool.withTransaction(tx -> relayed.lockUnanswered(id, waitId, cutoff, tx)
                .compose(unanswered -> tx.query("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' "
                                + "AND pid = pg_backend_pid() AND granted")
                        .execute()
                        .map(rows ->
                                new Checked(unanswered, rows.iterator().next().getLong(0)))))));
    }

    private record TimerRow(
            String kind,
            String state,
            String status,
            Instant commandFireAt,
            Instant commandAvailableAt,
            Instant timerFireAt,
            Instant recordedAt,
            boolean eligibleNow) {}

    private static TimerRow timerRow(ReplyStepFixture f, RecordedTimer timer) {
        Row row = await(f.fixture
                        .observer()
                        .preparedQuery("SELECT c.timer_kind, c.state, t.status, c.fire_at, c.available_at, "
                                + "t.fire_at AS timer_fire_at, c.recorded_at, c.available_at <= clock_timestamp() AS eligible "
                                + "FROM workflow_commands c JOIN workflow_timers t ON t.timer_id = c.timer_id "
                                + "WHERE c.id = $1")
                        .execute(Tuple.of(timer.commandId())))
                .iterator()
                .next();
        return new TimerRow(
                row.getString("timer_kind"),
                row.getString("state"),
                row.getString("status"),
                row.getOffsetDateTime("fire_at").toInstant(),
                row.getOffsetDateTime("available_at").toInstant(),
                row.getOffsetDateTime("timer_fire_at").toInstant(),
                row.getOffsetDateTime("recorded_at").toInstant(),
                row.getBoolean("eligible"));
    }

    /**
     * Records the reply in a transaction that catches any failure of the recording and commits, as a caller that
     * swallows the refusal would. Answers the receipt, or the failure that was caught.
     */
    private static Future<Object> tryRecord(
            ReplyStepFixture f, Node node, WorkflowInstanceId id, UUID waitId, Answer answer, @Nullable Instant clock) {
        return asOutboxReply(
                f,
                () -> node.pool.withTransaction(tx -> pinClock(tx, clock)
                        .compose(ignored -> answer.record(node, id, waitId, tx))
                        .<Object>map(receipt -> receipt)
                        .recover(error -> Future.succeededFuture((Object) error))));
    }

    private static <T> Future<T> asOutboxReply(ReplyStepFixture f, Supplier<Future<T>> work) {
        return f.caller(() -> {
            ContextHolder.Scope scope = f.fixture
                    .holder()
                    .bind(
                            SecurityContext.class,
                            SecurityContexts.unauthenticated(SystemIdentities.internal("outbox reply")));
            try {
                return work.get().eventually(() -> {
                    scope.close();
                    return Future.succeededFuture();
                });
            } catch (Throwable e) {
                scope.close();
                return Future.failedFuture(e);
            }
        });
    }

    // --- Observations ---

    private static void assertAnsweredOnce(
            ReplyStepFixture f, WorkflowInstanceId id, Answer answer, long openBefore, String label) {
        var instance = f.fixture.instanceOf(id);
        assertThat(instance.currentStepId()).as(label + ": the step").isEqualTo(answer.step);
        assertThat(String.valueOf(instance.stateJson()))
                .as(label + ": the state")
                .contains(answer.marker);
        assertThat(instance.status()).as(label + ": the status").isNotIn("COMPLETED", "FAILED", "CANCELLED");
        assertThat(f.waitRecords(id)).as(label + ": the wait is closed").isEmpty();
        List<CommandRow> signals = f.fixture.commandsOf(id).stream()
                .filter(row -> row.kind().equals("SIGNAL"))
                .toList();
        assertThat(signals).as(label + ": one reply command").hasSize(1);
        assertThat(signals.getFirst().state())
                .as(label + ": the reply command was applied")
                .isEqualTo("COMPLETE");
        assertThat(count(f, id, "workflow_dedup", "kind = 'correlated'"))
                .as(label + ": one dedup claim")
                .isEqualTo(1);
        assertThat(f.openSignals(id)).as(label + ": the open count returned").isEqualTo(openBefore);
        assertThat(timeoutTimerStatuses(f, id))
                .as(label + ": the paired timer is cancelled")
                .containsExactly("CANCELLED");
        List<String> history = f.fixture.historyOf(id);
        assertThat(history).as(label + ": the timeout never fired").doesNotContain("TIMEOUT");
        assertThat(Collections.frequency(history, "SIGNAL_RECEIVED"))
                .as(label + ": the reply was applied once")
                .isEqualTo(1);
    }

    /** The opposite reply and a repeat of the same one are duplicates, and neither touches any state. */
    private static void assertDuplicatesChangeNothing(
            ReplyStepFixture f, Node node, WorkflowInstanceId id, UUID waitId, String label) {
        Footprint before = footprint(f, id);
        assertThat(f.signalWait(node, id, waitId, new ReplyStepFixture.Reserved("reserved-1"))
                        .outcome())
                .as(label + ": a repeated success")
                .isEqualTo(Outcome.DUPLICATE);
        assertThat(f.failWait(node, id, waitId, new ServiceFailure(Reason.REPORTED, 1))
                        .outcome())
                .as(label + ": a repeated failure")
                .isEqualTo(Outcome.DUPLICATE);
        assertThat(footprint(f, id)).as(label + ": a duplicate leaves no trace").isEqualTo(before);
    }

    private record Footprint(String step, String state, long signals, long dedup, long open, long nextSeq) {}

    private static Footprint footprint(ReplyStepFixture f, WorkflowInstanceId id) {
        var instance = f.fixture.instanceOf(id);
        long nextSeq = await(f.fixture
                        .observer()
                        .preparedQuery("SELECT next_seq FROM workflow_command_queues WHERE workflow_id = $1")
                        .execute(Tuple.of(id.value())))
                .iterator()
                .next()
                .getLong(0);
        return new Footprint(
                instance.currentStepId(),
                String.valueOf(instance.stateJson()),
                count(f, id, "workflow_commands", "kind = 'SIGNAL'"),
                count(f, id, "workflow_dedup", "kind = 'correlated'"),
                f.openSignals(id),
                nextSeq);
    }

    private record TimeoutCommand(String state, OffsetDateTime fireAt) {}

    private static TimeoutCommand timeoutCommand(ReplyStepFixture f, WorkflowInstanceId id) {
        Row row = await(f.fixture
                        .observer()
                        .preparedQuery("SELECT state, fire_at FROM workflow_commands "
                                + "WHERE workflow_id = $1 AND kind = 'TIMER' AND timer_kind = 'TIMEOUT'")
                        .execute(Tuple.of(id.value())))
                .iterator()
                .next();
        return new TimeoutCommand(row.getString("state"), row.getOffsetDateTime("fire_at"));
    }

    private static List<String> timeoutTimerStatuses(ReplyStepFixture f, WorkflowInstanceId id) {
        return await(f.fixture
                        .observer()
                        .preparedQuery("SELECT t.status FROM workflow_timers t JOIN workflow_commands c "
                                + "ON c.timer_id = t.timer_id WHERE c.workflow_id = $1 AND c.kind = 'TIMER' "
                                + "AND c.timer_kind = 'TIMEOUT' ORDER BY t.timer_id")
                        .execute(Tuple.of(id.value())))
                .stream()
                .map(row -> row.getString("status"))
                .toList();
    }

    private static long count(ReplyStepFixture f, WorkflowInstanceId id, String table, String condition) {
        return await(f.fixture
                        .observer()
                        .preparedQuery("SELECT count(*) FROM " + table + " WHERE workflow_id = $1 AND " + condition)
                        .execute(Tuple.of(id.value())))
                .iterator()
                .next()
                .getLong(0);
    }

    // --- Held recording ---

    /** A reply recorded in a transaction that stays open until released. */
    private record HeldRecording(
            CompletableFuture<CorrelatedSignalReceipt> recorded,
            CompletableFuture<Void> release,
            Future<CorrelatedSignalReceipt> committed) {}

    /**
     * Records the reply in a transaction of the test, as the relay does, and keeps it uncommitted until released.
     *
     * @param clock when set, the instant {@code clock_timestamp()} answers inside this one transaction
     */
    private static HeldRecording hold(
            ReplyStepFixture f, Node node, WorkflowInstanceId id, UUID waitId, Answer answer, @Nullable Instant clock) {
        CompletableFuture<CorrelatedSignalReceipt> recorded = new CompletableFuture<>();
        CompletableFuture<Void> release = new CompletableFuture<>();
        Future<CorrelatedSignalReceipt> committed = asOutboxReply(f, () -> node.pool
                .withTransaction(tx -> pinClock(tx, clock)
                        .compose(ignored -> answer.record(node, id, waitId, tx))
                        .compose(receipt -> {
                            recorded.complete(receipt);
                            return Future.fromCompletionStage(release, Vertx.currentContext())
                                    .map(receipt);
                        }))
                .onFailure(recorded::completeExceptionally));
        return new HeldRecording(recorded, release, committed);
    }

    private static Future<Void> pinClock(SqlClient tx, @Nullable Instant clock) {
        if (clock == null) {
            return Future.succeededFuture();
        }
        return tx.query(CLOCK_SEARCH_PATH)
                .execute()
                .compose(ignored -> tx.query(
                                "SELECT pg_catalog.set_config('" + CLOCK_SETTING + "', '" + clock + "', true)")
                        .execute())
                .compose(ignored -> tx.query("SELECT 'clock_timestamp()'::regprocedure = '" + CLOCK_SCHEMA
                                + ".clock_timestamp()'::regprocedure AS bound")
                        .execute())
                .compose(rows -> rows.iterator().next().getBoolean("bound")
                        ? Future.<Void>succeededFuture()
                        : Future.<Void>failedFuture(new AssertionError("the test clock is not bound")));
    }

    private static void installClock(ReplyStepFixture f) {
        dropClock(f);
        for (String statement : List.of(
                "CREATE SCHEMA " + CLOCK_SCHEMA,
                "CREATE SEQUENCE " + CLOCK_SCHEMA + ".reads",
                "CREATE FUNCTION " + CLOCK_SCHEMA + ".clock_timestamp() RETURNS timestamptz LANGUAGE plpgsql VOLATILE"
                        + " AS $$ BEGIN PERFORM pg_catalog.nextval('" + CLOCK_SCHEMA + ".reads');"
                        + " RETURN coalesce(nullif(pg_catalog.current_setting('" + CLOCK_SETTING + "', true), '')"
                        + "::timestamptz, pg_catalog.clock_timestamp()); END; $$")) {
            await(f.fixture.observer().query(statement).execute());
        }
    }

    private static void dropClock(ReplyStepFixture f) {
        await(f.fixture
                .observer()
                .query("DROP SCHEMA IF EXISTS " + CLOCK_SCHEMA + " CASCADE")
                .execute());
    }

    /** How often the test clock was read; a sequence is not transactional, so the count survives a rollback. */
    private static long clockReads(ReplyStepFixture f) {
        return await(f.fixture
                        .observer()
                        .query("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM " + CLOCK_SCHEMA + ".reads")
                        .execute())
                .iterator()
                .next()
                .getLong(0);
    }

    private static <T> T get(CompletableFuture<T> stage) {
        try {
            return stage.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError("the stage failed: " + e.getCause(), e.getCause());
        } catch (TimeoutException e) {
            throw new AssertionError("the stage did not complete within " + WAIT, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }

    // --- Racing outcomes, earlier visits and exact timers ---

    /**
     * Two first outcomes of one bounded wait, recorded in distinct transactions. The first stays uncommitted and holds
     * the instance lock; the second is observed waiting for that lock. After the first commits, the second finds the
     * outcome and is a duplicate, in either order of success, failure and refused value, and also when its own clock
     * is already past the cutoff.
     */
    @Test
    void serializeRacingFirstOutcomes() {
        for (Answer first : Answer.values()) {
            for (Answer second : Answer.values()) {
                if (first != second) {
                    racingFirstOutcomes(first, second, false);
                    racingFirstOutcomes(first, second, true);
                }
            }
        }
    }

    private void racingFirstOutcomes(Answer first, Answer second, boolean afterCutoff) {
        String label = "racing " + first + " then " + second
                + (afterCutoff ? " seen after the cutoff" : " seen before the cutoff");
        HeldRecording held = null;
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            try {
                installClock(f);
                Node node = f.node().build();
                WorkflowInstanceId id = f.startCall(node);
                node.startExecutor();
                node.awaitIdle(id);
                node.stopExecutor();
                WaitRecord wait = f.waitRecords(id).getFirst();
                Instant cutoff = f.fixture
                        .databaseNow()
                        .toInstant()
                        .truncatedTo(ChronoUnit.MICROS)
                        .plus(Duration.ofMinutes(10));
                bind(f, id, wait.waitId(), cutoff);
                long openBefore = f.openSignals(id);

                // Given a first outcome that is recorded but not committed
                held = hold(f, node, id, wait.waitId(), first, null);
                get(held.recorded());
                assertThat(f.fixture.holdersOfX(id))
                        .as(label + ": the first recording holds the instance lock")
                        .isNotEmpty();

                // When a second first outcome of the same wait is recorded in another transaction
                Future<Object> contender =
                        tryRecord(f, node, id, wait.waitId(), second, afterCutoff ? cutoff.plusMillis(1) : null);
                ExecutorFixture.awaitCondition(
                        "the second outcome to wait for the instance lock",
                        WAIT,
                        () -> f.fixture.ungrantedAdvisoryLocks() >= 1);
                assertThat(contender.isComplete())
                        .as(label + ": the second outcome waits for the held recording")
                        .isFalse();
                assertThat(count(f, id, "workflow_commands", "kind = 'SIGNAL'"))
                        .as(label + ": nothing of the held recording is visible")
                        .isZero();
                assertThat(count(f, id, "workflow_dedup", "kind = 'correlated'"))
                        .as(label + ": no claim is visible")
                        .isZero();

                // Then the first is recorded and the second is a duplicate that changes nothing
                held.release().complete(null);
                assertThat(await(held.committed()).outcome()).as(label).isEqualTo(Outcome.RECORDED);
                Object result = await(contender);
                assertThat(result)
                        .as(label + ": the second outcome is a receipt, not a refusal")
                        .isInstanceOf(CorrelatedSignalReceipt.class);
                assertThat(((CorrelatedSignalReceipt) result).outcome())
                        .as(label + ": the second outcome")
                        .isEqualTo(Outcome.DUPLICATE);
                assertThat(count(f, id, "workflow_commands", "kind = 'SIGNAL'"))
                        .as(label + ": one reply command")
                        .isEqualTo(1);
                assertThat(count(f, id, "workflow_dedup", "kind = 'correlated'"))
                        .as(label + ": one dedup claim")
                        .isEqualTo(1);
                // A duplicate is resolved under the lock without inserting or sampling another command.
                if (afterCutoff) {
                    assertThat(clockReads(f))
                            .as(label + ": no second recording")
                            .isZero();
                }

                node.startExecutor();
                node.awaitIdle(id);
                node.stopExecutor();
                assertAnsweredOnce(f, id, first, openBefore, label);
                assertDuplicatesChangeNothing(f, node, id, wait.waitId(), label);
            } finally {
                if (held != null) {
                    held.release().complete(null);
                }
                dropClock(f);
            }
        }
    }

    /**
     * A call that is entered again is a new visit with a new handle. The handle of the earlier visit names the same
     * step and the same signal names, but it cannot address the visit that is open now, whatever the outcome, while the
     * handle of the open visit still records.
     */
    @Test
    void refuseHandleOfEarlierVisit() {
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED_LOOP)) {
            Node node = f.node().build();
            WorkflowInstanceId id = f.startCall(node);
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            WaitRecord earlier = f.waitRecords(id).getFirst();

            // Given a bounded first visit that times out and enters the same step again
            bind(f, id, earlier.waitId(), dueInstant(f));
            node.startExecutor();
            ExecutorFixture.awaitCondition("the step to be entered again", WAIT, () -> f.waitRecords(id).stream()
                    .anyMatch(w -> !w.waitId().equals(earlier.waitId())));
            node.awaitIdle(id);
            node.stopExecutor();
            WaitRecord later = f.waitRecords(id).getFirst();
            assertThat(later.stepId()).as("the same step").isEqualTo(earlier.stepId());
            assertThat(later.signalName()).as("the same signal names").isEqualTo(earlier.signalName());
            assertThat(later.waitId()).as("a new handle").isNotEqualTo(earlier.waitId());
            Instant cutoff = f.fixture
                    .databaseNow()
                    .toInstant()
                    .truncatedTo(ChronoUnit.MICROS)
                    .plus(Duration.ofMinutes(10));
            bind(f, id, later.waitId(), cutoff);
            Footprint before = footprint(f, id);
            assertThat(lock(f, node, id, later.waitId(), cutoff).unanswered())
                    .as("the open visit is unanswered")
                    .isTrue();

            // When the earlier handle answers, with the cutoff of the open visit still ahead
            assertThat(lock(f, node, id, earlier.waitId(), cutoff).unanswered())
                    .as("the earlier handle does not address the open visit")
                    .isFalse();
            for (Answer answer : Answer.values()) {
                assertThat(await(tryRecord(f, node, id, earlier.waitId(), answer, null)))
                        .as("earlier handle " + answer + " is no match")
                        .isInstanceOf(WorkflowSignalNoMatchException.class);
                // Then nothing is recorded and the open visit is untouched
                assertThat(footprint(f, id))
                        .as("earlier handle " + answer + " leaves no trace")
                        .isEqualTo(before);
                assertThat(f.waitRecords(id).getFirst())
                        .as("the open visit stays open")
                        .isEqualTo(later);
            }

            // And the handle of the open visit records and resumes the instance
            Object recorded = await(tryRecord(f, node, id, later.waitId(), Answer.SUCCESS, null));
            assertThat(recorded).isInstanceOf(CorrelatedSignalReceipt.class);
            assertThat(((CorrelatedSignalReceipt) recorded).outcome()).isEqualTo(Outcome.RECORDED);
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            assertThat(f.fixture.instanceOf(id).currentStepId()).isEqualTo("after");
            assertThat(String.valueOf(f.fixture.instanceOf(id).stateJson())).contains("reserved-1");
        }
    }

    @Test
    void rejectMismatchedTimerTargets() {
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            Node node = f.node().build();
            WorkflowInstanceId id = f.startCall(node);
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            WaitRecord wait = f.waitRecords(id).getFirst();
            Instant cutoff = dueInstant(f);
            storeCutoff(f, id, wait.waitId(), cutoff);
            TimerCommandSpec exact = timeoutSpec(id, wait, cutoff);
            TimerCommandSpec incomplete = new TimerCommandSpec(
                    id,
                    TimerPurpose.SIGNAL_TIMEOUT,
                    wait.stepId(),
                    null,
                    null,
                    null,
                    null,
                    exact.fireTime(),
                    List.of(wait.signalName()));
            TimerCommandSpec branched = new TimerCommandSpec(
                    id,
                    TimerPurpose.SIGNAL_TIMEOUT,
                    wait.stepId(),
                    null,
                    UUID.randomUUID(),
                    "fork",
                    "a",
                    exact.fireTime(),
                    exact.signalNames());
            Footprint before = footprint(f, id);
            long count = count(f, id, "workflow_commands", "kind = 'TIMER'");
            Throwable missingName = catchThrowable(() -> recordBoundedTimer(f, id, incomplete, cutoff));
            await(f.fixture
                    .observer()
                    .preparedQuery("UPDATE workflow_signal_waits SET fork_step_id = 'fork', "
                            + "branch_id = 'a' WHERE wait_id = $1")
                    .execute(Tuple.of(wait.waitId())));
            Throwable branch = catchThrowable(() -> recordBoundedTimer(f, id, branched, cutoff));
            assertThat(new Throwable[] {missingName, branch})
                    .as("a missing failure name and a branch address must both be refused")
                    .doesNotContainNull();
            assertThat(count(f, id, "workflow_commands", "kind = 'TIMER'")).isEqualTo(count);
            assertThat(footprint(f, id)).isEqualTo(before);
        }
    }

    /**
     * A bounded timer whose cutoff is still ahead keeps both its fire time and its availability at the cutoff when it is
     * offered again, stays out of reach of the executor until then, and belongs to the exact wait.
     */
    @Test
    void keepFutureDeadlineThroughRearm() {
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            Node node = f.node().build();
            WorkflowInstanceId id = f.startCall(node);
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            WaitRecord wait = f.waitRecords(id).getFirst();
            Pool observer = f.fixture.observer();
            PgWorkflowCommandRepository commands = new PgWorkflowCommandRepository(observer, new PgDbExceptionMapper());
            Instant cutoff = f.fixture
                    .databaseNow()
                    .toInstant()
                    .truncatedTo(ChronoUnit.MICROS)
                    .plus(Duration.ofHours(1));

            // Given the wait carries its cutoff and the ordinary timeout of the fixture is out of the way
            retireTimeout(f, id);
            storeCutoff(f, id, wait.waitId(), cutoff);
            long timeouts = count(f, id, "workflow_commands", "kind = 'TIMER' AND timer_kind = 'TIMEOUT'");

            // A timer for another instant than the stored cutoff is refused and records nothing
            Instant other = cutoff.plusMillis(1);
            assertThat(catchThrowable(() -> recordBoundedTimer(f, id, timeoutSpec(id, wait, other), other)))
                    .as("a timer at another instant than the stored cutoff is refused")
                    .isNotNull();
            assertThat(count(f, id, "workflow_commands", "kind = 'TIMER' AND timer_kind = 'TIMEOUT'"))
                    .as("the refused timer left no command")
                    .isEqualTo(timeouts);

            // When the bounded timer is recorded
            RecordedTimer timer = recordBoundedTimer(f, id, timeoutSpec(id, wait, cutoff), cutoff);
            TimerRow row = timerRow(f, timer);

            // Then it is not yet eligible and names the exact wait
            assertThat(timer.fireAt()).as("recorded: fire time").isEqualTo(cutoff);
            assertThat(row.commandFireAt()).as("recorded: command fire time").isEqualTo(cutoff);
            assertThat(row.commandAvailableAt())
                    .as("recorded: command availability")
                    .isEqualTo(cutoff);
            assertThat(row.timerFireAt()).as("recorded: timer row fire time").isEqualTo(cutoff);
            assertThat(row.eligibleNow())
                    .as("recorded: not eligible before the cutoff")
                    .isFalse();
            assertThat(targetWait(f, timer.commandId()))
                    .as("recorded: the exact wait")
                    .isEqualTo(wait.waitId().toString());

            // And when its command failed and is offered again
            await(observer.preparedQuery("UPDATE workflow_commands SET state = 'FAILED' WHERE id = $1")
                    .execute(Tuple.of(timer.commandId())));
            await(observer.preparedQuery("UPDATE workflow_timers SET status = 'FAILED' WHERE timer_id = $1")
                    .execute(Tuple.of(timer.timerId())));
            int rearmed = await(observer.withTransaction(
                    tx -> commands.lockInstance(id, tx).compose(locked -> commands.rearmTimers(id, tx))));
            assertThat(rearmed).as("rearm: one timer offered again").isEqualTo(1);
            Row again = latestCommandOf(f, timer);
            assertThat(again.getLong("id")).as("rearm: a new command").isGreaterThan(timer.commandId());
            assertThat(again.getString("state")).as("rearm: the new command").isEqualTo("PENDING");
            assertThat(again.getOffsetDateTime("fire_at").toInstant())
                    .as("rearm: fire time")
                    .isEqualTo(cutoff);
            assertThat(again.getOffsetDateTime("available_at").toInstant())
                    .as("rearm: availability stays at the cutoff")
                    .isEqualTo(cutoff);
            assertThat(again.getBoolean("eligible"))
                    .as("rearm: not eligible before the cutoff")
                    .isFalse();
            assertThat(again.getString("wait_id"))
                    .as("rearm: the exact wait")
                    .isEqualTo(wait.waitId().toString());
            assertThat(timerRow(f, timer).timerFireAt()).as("rearm: timer row").isEqualTo(cutoff);

            // Then an executor leaves it alone and the wait stays open
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            assertThat(latestCommandOf(f, timer).getString("state"))
                    .as("the executor did not take the timer early")
                    .isEqualTo("PENDING");
            assertThat(f.fixture.instanceOf(id).currentStepId())
                    .as("the instance still waits")
                    .isEqualTo(wait.stepId());
            assertThat(f.waitRecords(id)).as("the wait is still open").hasSize(1);
            assertThat(f.fixture.historyOf(id)).as("no timeout happened").doesNotContain("TIMEOUT");
        }
    }

    /**
     * A reply command recorded before the timeout is due holds the timeout back only when it is for the same wait. The
     * control with the exact wait shows the reply does hold it back; the same reply for another wait, with the same
     * signal name, does not. The names of success and failure are both honored. The stray reply is made unavailable to
     * the executor so that only the hold-back decides.
     */
    @Test
    void ignoreAnswerOfAnotherWaitBeforeTheTimeout() {
        for (boolean sameWait : new boolean[] {true, false}) {
            for (boolean failureName : new boolean[] {false, true}) {
                strayAnswerBeforeTimeout(sameWait, failureName);
            }
        }
    }

    private void strayAnswerBeforeTimeout(boolean sameWait, boolean failureName) {
        String label = (sameWait ? "same wait" : "another wait") + (failureName ? ", failure name" : ", success name");
        try (ReplyStepFixture f = ReplyStepFixture.open(db.toPoolConfig(), Mode.TIMED)) {
            Node node = f.node().build();
            WorkflowInstanceId id = f.startCall(node);
            node.startExecutor();
            node.awaitIdle(id);
            node.stopExecutor();
            WaitRecord wait = f.waitRecords(id).getFirst();
            Instant cutoff = dueInstant(f);

            // Given a bounded timer, due at once, of the exact wait
            retireTimeout(f, id);
            storeCutoff(f, id, wait.waitId(), cutoff);
            RecordedTimer timer = recordBoundedTimer(f, id, timeoutSpec(id, wait, cutoff), cutoff);
            assertThat(targetWait(f, timer.commandId()))
                    .as(label + ": the timer names the exact wait")
                    .isEqualTo(wait.waitId().toString());

            // And a reply recorded before the cutoff, with a name the wait accepts, that no executor can take yet
            String name = failureName ? ReplySignals.failureNameFor(wait.signalName()) : wait.signalName();
            long stray = recordStray(f, id, name, sameWait ? wait.waitId() : UUID.randomUUID(), cutoff);
            assertThat(commandState(f, stray))
                    .as(label + ": the reply is waiting")
                    .isEqualTo("PENDING");

            String heldBack = new CommandEligibilitySql(DbSchemas.empty()).heldBack("c");
            Row decision = await(f.fixture
                            .observer()
                            .preparedQuery("SELECT " + heldBack + " AS held FROM workflow_commands c WHERE c.id = $1")
                            .execute(Tuple.of(timer.commandId())))
                    .iterator()
                    .next();
            assertThat(decision.getBoolean("held"))
                    .as(label + ": timeout held back")
                    .isEqualTo(sameWait);

            node.startExecutor();
            if (sameWait) {
                // Then the reply for the wait holds the timeout back although the timeout is due
                node.awaitIdle(id);
                node.stopExecutor();
                TimerRow row = timerRow(f, timer);
                assertThat(row.eligibleNow())
                        .as(label + ": the timeout is due by the clock")
                        .isTrue();
                assertThat(row.state()).as(label + ": the timeout is held back").isEqualTo("PENDING");
                assertThat(row.status()).as(label + ": the timer row").isEqualTo("SCHEDULED");
                assertThat(f.fixture.instanceOf(id).currentStepId())
                        .as(label + ": the instance still waits")
                        .isEqualTo(wait.stepId());
                assertThat(f.waitRecords(id)).as(label + ": the wait is open").hasSize(1);
                assertThat(f.fixture.historyOf(id)).as(label + ": no timeout").doesNotContain("TIMEOUT");
            } else {
                // Then the reply of another wait does not, and the timeout alone takes the wait once
                ExecutorFixture.awaitCondition("the timeout of the wait to fire", WAIT, () -> "COMPLETED"
                        .equals(f.fixture.instanceOf(id).status()));
                node.stopExecutor();
                assertThat(f.fixture.instanceOf(id).currentStepId())
                        .as(label + ": the timeout path")
                        .isEqualTo("timed-out");
                assertThat(timerRow(f, timer).status())
                        .as(label + ": the timer fired")
                        .isEqualTo("FIRED");
                assertThat(Collections.frequency(f.fixture.historyOf(id), "TIMEOUT"))
                        .as(label + ": the timeout is recorded once")
                        .isEqualTo(1);
                assertThat(f.waitRecords(id)).as(label + ": the wait is closed").isEmpty();
            }
            assertThat(commandState(f, stray))
                    .as(label + ": the reply was never applied")
                    .isNotEqualTo("COMPLETE");
            assertThat(f.fixture.historyOf(id)).as(label + ": no reply applied").doesNotContain("SIGNAL_RECEIVED");
        }
    }

    /**
     * Stores the reply cutoff on the wait through the signal wait repository and leaves the timers alone; the executor
     * must be stopped. The cutoff is read back as a precondition.
     */
    private static void storeCutoff(ReplyStepFixture f, WorkflowInstanceId id, UUID waitId, Instant cutoff) {
        Pool observer = f.fixture.observer();
        PgWorkflowSignalWaitRepository waits = new PgWorkflowSignalWaitRepository(observer, new PgDbExceptionMapper());
        PgWorkflowCommandRepository commands = new PgWorkflowCommandRepository(observer, new PgDbExceptionMapper());
        await(observer.withTransaction(tx -> commands.lockInstance(id, tx)
                .compose(locked -> waits.findById(waitId, tx))
                .compose(found -> {
                    SignalWaitRecord w = found.orElseThrow();
                    return waits.write(
                            new SignalWaitRecord(
                                    w.waitId(),
                                    w.instanceId(),
                                    w.stepId(),
                                    w.forkStepId(),
                                    w.branchId(),
                                    w.scopeKey(),
                                    w.contractName(),
                                    w.definitionId(),
                                    w.signalName(),
                                    w.correlationKey(),
                                    w.createdAt(),
                                    cutoff),
                            tx);
                })));
        SignalWaitRecord stored = await(observer.withTransaction(tx -> waits.findById(waitId, tx)))
                .orElseThrow();
        assertThat(stored.replyExpiresAt())
                .as("precondition: the cutoff is stored on the wait")
                .isEqualTo(cutoff);
    }

    /** Settles the ordinary timeout the fixture scheduled with the wait, so that a bounded timer stands alone. */
    private static void retireTimeout(ReplyStepFixture f, WorkflowInstanceId id) {
        Pool observer = f.fixture.observer();
        await(observer.preparedQuery(
                        "UPDATE workflow_timers SET status = 'CANCELLED', cancelled_at = clock_timestamp() "
                                + "WHERE timer_id IN (SELECT timer_id FROM workflow_commands WHERE workflow_id = $1 "
                                + "AND kind = 'TIMER' AND timer_kind = 'TIMEOUT')")
                .execute(Tuple.of(id.value())));
        await(observer.preparedQuery("UPDATE workflow_commands SET state = 'COMPLETE', settled_at = clock_timestamp() "
                        + "WHERE workflow_id = $1 AND kind = 'TIMER' AND timer_kind = 'TIMEOUT'")
                .execute(Tuple.of(id.value())));
    }

    private static TimerCommandSpec timeoutSpec(WorkflowInstanceId id, WaitRecord wait, Instant at) {
        return new TimerCommandSpec(
                id,
                TimerPurpose.SIGNAL_TIMEOUT,
                wait.stepId(),
                null,
                null,
                null,
                null,
                new FireTime.At(at),
                List.of(wait.signalName(), ReplySignals.failureNameFor(wait.signalName())));
    }

    /** Records the timeout of a bounded wait through the bounded path, under the instance lock. */
    private static RecordedTimer recordBoundedTimer(
            ReplyStepFixture f, WorkflowInstanceId id, TimerCommandSpec spec, Instant expiresAt) {
        Pool observer = f.fixture.observer();
        PgWorkflowCommandRepository commands = new PgWorkflowCommandRepository(observer, new PgDbExceptionMapper());
        // The workflow segment would also associate the newly recorded timer with this wait.
        return await(observer.withTransaction(tx -> commands.lockInstance(id, tx)
                .compose(locked -> commands.recordReplyTimer(spec, expiresAt, tx))
                .compose(timer -> tx.preparedQuery("UPDATE workflow_instances SET wait_aux_id = $2 WHERE id = $1")
                        .execute(Tuple.of(id.value(), timer.timerId()))
                        .map(timer))));
    }

    /**
     * Records a reply command for a wait, as the guarded path would, then makes it as the test needs it: recorded just
     * before the timeout instant, so that it precedes the timeout, and available only in an hour, so that no executor
     * takes it while the timeout is judged.
     */
    private static long recordStray(
            ReplyStepFixture f, WorkflowInstanceId id, String name, UUID waitId, Instant timeoutAt) {
        Pool observer = f.fixture.observer();
        PgWorkflowCommandRepository commands = new PgWorkflowCommandRepository(observer, new PgDbExceptionMapper());
        long commandId = await(observer.withTransaction(tx -> commands.lockInstance(id, tx)
                .compose(locked -> commands.recordSignal(
                        id,
                        name,
                        null,
                        null,
                        waitId.toString(),
                        "stray-" + waitId,
                        "\"stray\"",
                        null,
                        null,
                        null,
                        tx))));
        await(observer.preparedQuery("UPDATE workflow_commands SET recorded_at = $2, "
                        + "available_at = clock_timestamp() + interval '1 hour' WHERE id = $1")
                .execute(Tuple.of(commandId, timeoutAt.minusMillis(1).atOffset(ZoneOffset.UTC))));
        return commandId;
    }

    private static String commandState(ReplyStepFixture f, long commandId) {
        return await(f.fixture
                        .observer()
                        .preparedQuery("SELECT state FROM workflow_commands WHERE id = $1")
                        .execute(Tuple.of(commandId)))
                .iterator()
                .next()
                .getString("state");
    }

    /** The wait a timeout command names as its target, as text, or {@code null}. */
    private static @Nullable String targetWait(ReplyStepFixture f, long commandId) {
        return await(f.fixture
                        .observer()
                        .preparedQuery("SELECT target_json->>'waitId' AS wait_id FROM workflow_commands WHERE id = $1")
                        .execute(Tuple.of(commandId)))
                .iterator()
                .next()
                .getString("wait_id");
    }

    /** The newest command of a timer, with whether it is eligible by the database clock and the wait it names. */
    private static Row latestCommandOf(ReplyStepFixture f, RecordedTimer timer) {
        return await(f.fixture
                        .observer()
                        .preparedQuery("SELECT id, state, fire_at, available_at, target_json->>'waitId' AS wait_id, "
                                + "available_at <= clock_timestamp() AS eligible FROM workflow_commands "
                                + "WHERE timer_id = $1 ORDER BY id DESC LIMIT 1")
                        .execute(Tuple.of(timer.timerId())))
                .iterator()
                .next();
    }

    // --- Executor gate ---

    /**
     * Observes and holds the executor around the due timeout: it reports the claim of a timer, counts the claims and
     * segment lock attempts that met a held instance lock, and can hold the start of every segment back.
     */
    private static final class Gate {
        final CompletableFuture<Void> timerClaimed = new CompletableFuture<>();
        final CompletableFuture<Void> segmentsOpen = new CompletableFuture<>();
        final AtomicBoolean holdSegments = new AtomicBoolean();
        final AtomicInteger busyClaims = new AtomicInteger();
        final AtomicInteger busySegments = new AtomicInteger();

        @SuppressWarnings("unchecked")
        UnaryOperator<WorkflowCommandRepository<SqlClient>> commands() {
            UnaryOperator<WorkflowCommandRepository<SqlClient>> claims =
                    ExecutorFixture.intercepting("claim", (call, member, arguments, real) -> {
                        Future<Optional<ClaimedCommand>> answer = (Future<Optional<ClaimedCommand>>) real.call();
                        if (!(arguments[0] instanceof CommandHead)) {
                            return answer;
                        }
                        return answer.onSuccess(claim -> {
                            if (claim.isEmpty()) {
                                busyClaims.incrementAndGet();
                            } else if (claim.get().isClaim()
                                    && claim.get().kind().equals("TIMER")) {
                                timerClaimed.complete(null);
                            }
                        });
                    });
            UnaryOperator<WorkflowCommandRepository<SqlClient>> locks =
                    ExecutorFixture.intercepting("tryLockInstance", (call, member, arguments, real) -> {
                        Future<Boolean> answer = (Future<Boolean>) real.call();
                        return answer.onSuccess(locked -> {
                            if (!locked) {
                                busySegments.incrementAndGet();
                            }
                        });
                    });
            return real -> locks.apply(claims.apply(real));
        }

        UnaryOperator<WorkflowTransactionRunner<SqlClient>> segments() {
            return real -> new WorkflowTransactionRunner<>() {
                @Override
                public <R> Future<R> inTransaction(
                        @Nullable IsolationLevel level, Function<SqlClient, Future<R>> work) {
                    return real.inTransaction(level, work);
                }

                @Override
                public <R> Future<R> inTransaction(
                        @Nullable IsolationLevel level, Duration deadline, Function<SqlClient, Future<R>> work) {
                    if (!holdSegments.get() || segmentsOpen.isDone()) {
                        return real.inTransaction(level, deadline, work);
                    }
                    return Future.fromCompletionStage(segmentsOpen, Vertx.currentContext())
                            .compose(ignored -> real.inTransaction(level, deadline, work));
                }
            };
        }
    }
}
