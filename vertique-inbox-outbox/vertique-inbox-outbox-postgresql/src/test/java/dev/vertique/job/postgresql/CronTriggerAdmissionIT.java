// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.job.postgresql.CronTriggerTestSupport.SOURCE_PREFIX;
import static dev.vertique.job.postgresql.CronTriggerTestSupport.TIMEOUT;
import static dev.vertique.job.postgresql.CronTriggerTestSupport.manual;
import static dev.vertique.job.postgresql.CronTriggerTestSupport.schedule;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.control.CronControlState;
import dev.vertique.job.control.CronControlState.Receipt;
import dev.vertique.job.control.CronControlStore;
import dev.vertique.job.control.CronControlStore.ChangeOutcome;
import dev.vertique.job.control.CronControlStore.ManualOutcome;
import dev.vertique.job.postgresql.CronTriggerTestSupport.DefaultGraph;
import dev.vertique.job.postgresql.CronTriggerTestSupport.Held;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Manual admission against PostgreSQL through the shipped graph: the schedule row lock, the inbox reference that
 * retains each admission, and the single transaction that joins them. Races are made deterministic by holding the
 * schedule row on a second connection and waiting until the contenders are blocked.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class CronTriggerAdmissionIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("cron_trigger_admission");

    private static final String JOB = "a/b";

    private static Pool pool;
    private static Context context;
    private static DefaultGraph graph;
    private static CronControlStore store;

    @BeforeAll
    static void setUp(Vertx vertx) {
        CronTriggerTestSupport.migrateDefaultSchema(db);
        pool = CronTriggerTestSupport.pool(vertx, db);
        context = vertx.getOrCreateContext();
        graph = CronTriggerTestSupport.defaultGraph(pool, DbSchemas.empty());
        store = graph.store();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (pool != null) {
            CronTriggerTestSupport.await(pool.close());
        }
    }

    @BeforeEach
    void reset() throws Exception {
        sql("TRUNCATE TABLE job_executions, job_schedules, inbox CASCADE");
        provision(JOB);
    }

    // --- Graph ---

    @Test
    @DisplayName("the store from the graph is bound to the graph's worker repository and node identity")
    void boundToWorker() {
        JobRepository worker = graph.jobRepository();

        assertTrue(store.isBoundTo(worker, graph.nodeId()));
        assertFalse(store.isBoundTo(worker, graph.nodeId() + "-other"));
    }

    // --- Fresh admission ---

    @Test
    @DisplayName("a fresh request inserts one execution, advances the revision once and retains its id")
    void freshAdmission() throws Exception {
        UUID requestId = UUID.randomUUID();
        JobExecution candidate = manual(JOB).withLockedBy(graph.nodeId());

        ManualOutcome.Admitted admitted =
                assertInstanceOf(ManualOutcome.Admitted.class, admit(candidate, 0, requestId));

        assertEquals(new Receipt(requestId, 0, 1, candidate.id()), admitted.receipt());
        assertEquals(new CronControlState(false, 1, null), find());
        Row execution = CronTriggerTestSupport.await(
                pool.query("SELECT * FROM job_executions").execute().map(rows -> rows.iterator()
                        .next()));
        assertEquals(candidate.id(), execution.getUUID("id"));
        assertEquals(JOB, execution.getString("job_id"));
        assertEquals("CRON", execution.getString("job_type"));
        assertEquals("cron", execution.getString("queue"));
        assertEquals("PROCESSING", execution.getString("state"));
        assertEquals(graph.nodeId(), execution.getString("locked_by"));
        assertNull(execution.getOffsetDateTime("scheduled_at"));
        assertEquals(1, claims());
        assertEquals(SOURCE_PREFIX + "default", text("SELECT source FROM inbox"));
        assertEquals(candidate.id().toString(), text("SELECT result_id FROM inbox"));
    }

    @Test
    @DisplayName("the execution, the schedule revision and the inbox reference are written by one transaction")
    void oneTransaction() throws Exception {
        admitted(0, UUID.randomUUID());

        String execution = text("SELECT xmin::text FROM job_executions");
        assertEquals(execution, text("SELECT xmin::text FROM inbox"));
        assertEquals(execution, text("SELECT xmin::text FROM job_schedules"));
    }

    @Test
    @DisplayName("a manual run does not occupy a nominal slot")
    void manualLeavesTickFree() throws Exception {
        admitted(0, UUID.randomUUID());
        admitted(1, UUID.randomUUID());
        JobExecution nominal = CronTriggerTestSupport.execution(
                UUID.randomUUID(), JOB, Instant.now().truncatedTo(ChronoUnit.SECONDS));

        assertTrue(call(() -> store.admitTick(nominal, TIMEOUT)).isPresent());

        assertEquals(3, executions());
        assertEquals(2, find().revision());
        assertEquals(2, claims());
    }

    // --- Replay ---

    @Test
    @DisplayName("the identical request replays its admission and does not insert the new candidate")
    void replay() throws Exception {
        UUID requestId = UUID.randomUUID();
        Receipt original = admitted(0, requestId);

        assertEquals(original, replayed(manual(JOB), 0, requestId));

        assertEquals(1, executions());
        assertEquals(1, claims());
        assertEquals(1, find().revision());
    }

    @Test
    @DisplayName("a retained admission wins over a local refusal")
    void replayWithoutCandidate() throws Exception {
        UUID requestId = UUID.randomUUID();
        Receipt original = admitted(0, requestId);

        assertEquals(original, replayed(null, 0, requestId));
        assertEquals(1, executions());
    }

    @Test
    @DisplayName("a retained admission replays while the job is paused, with or without a candidate")
    void replayWhilePaused() throws Exception {
        UUID requestId = UUID.randomUUID();
        Receipt original = admitted(0, requestId);
        change(1, true);

        assertEquals(original, replayed(manual(JOB), 0, requestId));
        assertEquals(original, replayed(null, 0, requestId));
        assertEquals(new CronControlState(true, 2, null), find());
    }

    @Test
    @DisplayName("each request keeps its own answer after later admissions")
    void replayAfterSubsequentCommands() throws Exception {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        Receipt a = admitted(0, first);
        Receipt b = admitted(1, second);
        admitted(2, UUID.randomUUID());

        assertEquals(a, replayed(manual(JOB), 0, first));
        assertEquals(b, replayed(manual(JOB), 1, second));
        assertEquals(1, a.admittedRevision());
        assertEquals(2, b.admittedRevision());
        assertNotEquals(a.executionId(), b.executionId());
        assertEquals(3, executions());
        assertEquals(3, find().revision());
    }

    @Test
    @DisplayName("another node over the same database replays the admission")
    void replayOnAnotherNode() throws Exception {
        UUID requestId = UUID.randomUUID();
        Receipt original = admitted(0, requestId);
        CronControlStore other =
                CronTriggerTestSupport.defaultGraph(pool, DbSchemas.empty()).store();

        ManualOutcome.Replayed replayed = assertInstanceOf(
                ManualOutcome.Replayed.class, call(() -> other.admitManual(JOB, manual(JOB), 0, requestId, TIMEOUT)));

        assertEquals(original, replayed.receipt());
        assertEquals(1, executions());
    }

    @Test
    @DisplayName("the same request id with the current revision is a new request")
    void reusedRequestIdAtFreshRevision() throws Exception {
        UUID requestId = UUID.randomUUID();
        Receipt first = admitted(0, requestId);
        Receipt second = admitted(1, requestId);

        assertNotEquals(first.executionId(), second.executionId());
        assertEquals(first, replayed(null, 0, requestId));
        assertEquals(second, replayed(null, 1, requestId));
    }

    @Test
    @DisplayName("the same revision and request id identify separate requests on separate jobs")
    void jobIdIsPartOfTheKey() throws Exception {
        provision("other/job");
        UUID requestId = UUID.randomUUID();
        Receipt first = admitted(0, requestId);
        ManualOutcome.Admitted second = assertInstanceOf(
                ManualOutcome.Admitted.class,
                call(() -> store.admitManual("other/job", manual("other/job"), 0, requestId, TIMEOUT)));

        assertNotEquals(first.executionId(), second.receipt().executionId());
        assertEquals(first, replayed(null, 0, requestId));
        ManualOutcome.Replayed otherReplay = assertInstanceOf(
                ManualOutcome.Replayed.class, call(() -> store.admitManual("other/job", null, 0, requestId, TIMEOUT)));
        assertEquals(second.receipt(), otherReplay.receipt());
    }

    @Test
    @DisplayName("a 255-character job id with slashes and non-ASCII text fits the inbox key")
    void longJobId() throws Exception {
        String head = "työ/päivä/";
        String jobId = head + "ä".repeat(255 - head.length());
        assertEquals(255, jobId.length());
        provision(jobId);
        UUID requestId = UUID.randomUUID();
        ManualOutcome.Admitted admitted = assertInstanceOf(
                ManualOutcome.Admitted.class,
                call(() -> store.admitManual(jobId, manual(jobId), 0, requestId, TIMEOUT)));

        ManualOutcome.Replayed replayed = assertInstanceOf(
                ManualOutcome.Replayed.class, call(() -> store.admitManual(jobId, null, 0, requestId, TIMEOUT)));

        assertEquals(admitted.receipt(), replayed.receipt());
        assertTrue(number("SELECT MAX(length(message_id)) FROM inbox") <= 255);
    }

    // --- Retention ---

    @Test
    @DisplayName("purging the execution leaves the admission replayable")
    void executionPurge() throws Exception {
        UUID requestId = UUID.randomUUID();
        Receipt original = admitted(0, requestId);
        sql("DELETE FROM job_executions");

        assertEquals(original, replayed(manual(JOB), 0, requestId));
        assertEquals(0, executions());
    }

    @Test
    @DisplayName("removing the inbox row makes the original request stale while its execution still exists")
    void referenceExpiry() throws Exception {
        UUID requestId = UUID.randomUUID();
        admitted(0, requestId);
        sql("DELETE FROM inbox");

        assertInstanceOf(ManualOutcome.Stale.class, admit(manual(JOB), 0, requestId));

        assertEquals(0, claims());
        assertEquals(1, executions());
        assertEquals(1, find().revision());
    }

    @Test
    @DisplayName("removing one request's inbox row does not affect another request's answer")
    void referencesExpireIndependently() throws Exception {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        Receipt a = admitted(0, first);
        Receipt b = admitted(1, second);
        CronTriggerTestSupport.await(pool.preparedQuery("DELETE FROM inbox WHERE result_id = $1")
                .execute(Tuple.of(a.executionId().toString())));

        assertInstanceOf(ManualOutcome.Stale.class, admit(manual(JOB), 0, first));
        assertEquals(b, replayed(manual(JOB), 1, second));
        assertEquals(1, claims());
    }

    // --- Refusals leave no claim ---

    static Stream<Arguments> refusals() {
        return Stream.of(
                Arguments.of("behind, with a candidate", false, 0L, true, ManualOutcome.Stale.class),
                Arguments.of("behind, without a candidate", false, 0L, false, ManualOutcome.Stale.class),
                Arguments.of("ahead, with a candidate", false, 7L, true, ManualOutcome.Stale.class),
                Arguments.of("ahead, without a candidate", false, 7L, false, ManualOutcome.Stale.class),
                Arguments.of("paused and behind", true, 0L, true, ManualOutcome.Stale.class),
                Arguments.of("paused, with a candidate", true, 1L, true, ManualOutcome.Paused.class),
                Arguments.of("paused, without a candidate", true, 1L, false, ManualOutcome.Paused.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    void refusalLeavesNothing(
            String name, boolean paused, long expectedRevision, boolean withCandidate, Class<?> outcome)
            throws Exception {
        // Revision 1 in both shapes, so "behind" is 0 whether or not the job is paused
        if (paused) {
            change(0, true);
        } else {
            sql("UPDATE job_schedules SET revision = 1");
        }
        CronControlState before = find();

        assertInstanceOf(outcome, admit(withCandidate ? manual(JOB) : null, expectedRevision, UUID.randomUUID()));

        assertEquals(before, find());
        assertEquals(0, executions());
        assertEquals(0, claims());
    }

    @Test
    @DisplayName("a local refusal leaves no claim, so the identical request can be admitted later")
    void localRefusalThenAdmission() throws Exception {
        UUID requestId = UUID.randomUUID();

        assertInstanceOf(ManualOutcome.Refused.class, admit(null, 0, requestId));

        assertEquals(new CronControlState(false, 0, null), find());
        assertEquals(0, executions());
        assertEquals(0, claims());
        assertEquals(1, admitted(0, requestId).admittedRevision());
    }

    @Test
    @DisplayName("an exhausted revision is stale and leaves no claim")
    void exhaustedRevision() throws Exception {
        sql("UPDATE job_schedules SET revision = 9223372036854775807");

        assertInstanceOf(ManualOutcome.Stale.class, admit(manual(JOB), Long.MAX_VALUE, UUID.randomUUID()));

        assertEquals(Long.MAX_VALUE, find().revision());
        assertEquals(0, executions());
        assertEquals(0, claims());
    }

    @Test
    @DisplayName("a job without a schedule row fails closed and leaves no claim")
    void missingRow() throws Exception {
        assertThrows(
                ExecutionException.class,
                () -> call(() -> store.admitManual("unknown", manual("unknown"), 0, UUID.randomUUID(), TIMEOUT)));
        assertEquals(0, executions());
        assertEquals(0, claims());
    }

    @Test
    @DisplayName("an unmanaged schedule row fails closed and leaves no claim")
    void unmanagedRow() throws Exception {
        sql("UPDATE job_schedules SET revision = NULL");

        assertThrows(ExecutionException.class, () -> admit(manual(JOB), 0, UUID.randomUUID()));

        assertEquals(0, executions());
        assertEquals(0, claims());
    }

    // --- Unusable references ---

    @ParameterizedTest
    @ValueSource(strings = {"<null>", "", "not-a-uuid", "1-1-1-1-1"})
    @DisplayName("a null or malformed retained reference fails closed and is not replaced")
    void unusableReference(String stored) throws Exception {
        UUID requestId = UUID.randomUUID();
        admitted(0, requestId);
        String value = "<null>".equals(stored) ? null : stored;
        CronTriggerTestSupport.await(
                pool.preparedQuery("UPDATE inbox SET result_id = $1").execute(Tuple.of(value)));

        assertThrows(ExecutionException.class, () -> admit(manual(JOB), 0, requestId));
        assertThrows(ExecutionException.class, () -> admit(null, 0, requestId));

        assertEquals(value, text("SELECT result_id FROM inbox"));
        assertEquals(1, claims());
        assertEquals(1, executions());
        assertEquals(1, find().revision());
    }

    @Test
    @DisplayName("a retained reference whose admitted revision is ahead of the schedule fails closed")
    void impossibleRevision() throws Exception {
        UUID requestId = UUID.randomUUID();
        Receipt original = admitted(0, requestId);
        sql("UPDATE job_schedules SET revision = 0");

        assertThrows(ExecutionException.class, () -> admit(manual(JOB), 0, requestId));

        assertEquals(original.executionId().toString(), text("SELECT result_id FROM inbox"));
        assertEquals(1, claims());
        assertEquals(1, executions());
        assertEquals(0, find().revision());
    }

    // --- Races ---

    @Test
    @DisplayName("two concurrent submissions of one request admit once and replay once")
    void concurrentSameRequest() throws Exception {
        UUID requestId = UUID.randomUUID();
        Held held = CronTriggerTestSupport.holdSchedule(pool, JOB);
        Future<ManualOutcome> first;
        Future<ManualOutcome> second;
        try {
            first = start(manual(JOB), 0, requestId);
            second = start(manual(JOB), 0, requestId);
            CronTriggerTestSupport.awaitLockWaiters(pool, 2);
        } finally {
            held.commit();
        }

        List<ManualOutcome> outcomes =
                List.of(CronTriggerTestSupport.await(first), CronTriggerTestSupport.await(second));
        Receipt admitted = only(outcomes, ManualOutcome.Admitted.class).receipt();
        assertEquals(admitted, only(outcomes, ManualOutcome.Replayed.class).receipt());
        assertEquals(1, executions());
        assertEquals(1, claims());
        assertEquals(1, find().revision());
    }

    @Test
    @DisplayName("two concurrent requests at one revision admit once, and the loser retains no claim")
    void concurrentDistinctRequests() throws Exception {
        Held held = CronTriggerTestSupport.holdSchedule(pool, JOB);
        Future<ManualOutcome> first;
        Future<ManualOutcome> second;
        try {
            first = start(manual(JOB), 0, UUID.randomUUID());
            second = start(manual(JOB), 0, UUID.randomUUID());
            CronTriggerTestSupport.awaitLockWaiters(pool, 2);
        } finally {
            held.commit();
        }

        List<ManualOutcome> outcomes =
                List.of(CronTriggerTestSupport.await(first), CronTriggerTestSupport.await(second));
        Receipt admitted = only(outcomes, ManualOutcome.Admitted.class).receipt();
        only(outcomes, ManualOutcome.Stale.class);
        assertEquals(admitted.executionId().toString(), text("SELECT result_id FROM inbox"));
        assertEquals(1, executions());
        assertEquals(1, claims());
    }

    @Test
    @DisplayName("an admission waiting for the schedule row has not touched the inbox")
    void scheduleIsLockedBeforeInbox() throws Exception {
        Held held = CronTriggerTestSupport.holdSchedule(pool, JOB);
        Future<ManualOutcome> admission;
        try {
            admission = start(manual(JOB), 0, UUID.randomUUID());
            CronTriggerTestSupport.awaitLockWaiters(pool, 1);
            assertEquals(
                    0,
                    number("SELECT COUNT(*) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid"
                            + " WHERE a.datname = current_database() AND a.wait_event_type = 'Lock'"
                            + " AND l.relation = 'inbox'::regclass"));
        } finally {
            held.commit();
        }

        assertInstanceOf(ManualOutcome.Admitted.class, CronTriggerTestSupport.await(admission));
    }

    @Test
    @DisplayName("a request waiting on the row lock loses to a pause that commits first and leaves no claim")
    void pauseWinsAgainstWaitingRequest() throws Exception {
        Held held = CronTriggerTestSupport.holdSchedule(pool, JOB);
        Future<ManualOutcome> admission;
        try {
            admission = start(manual(JOB), 0, UUID.randomUUID());
            CronTriggerTestSupport.awaitLockWaiters(pool, 1);
            CronTriggerTestSupport.await(held.connection()
                    .query("UPDATE job_schedules SET enabled = FALSE, revision = revision + 1")
                    .execute());
        } finally {
            held.commit();
        }

        assertInstanceOf(ManualOutcome.Stale.class, CronTriggerTestSupport.await(admission));
        assertEquals(0, executions());
        assertEquals(0, claims());
    }

    // --- Rollback ---

    @Test
    @DisplayName("a failure storing the reference, after the execution insert, rolls back all three writes")
    void referenceUpdateFailureRollsBack() throws Exception {
        UUID requestId = UUID.randomUUID();
        // Sequences are not transactional, so this records that the fault fired with the execution already inserted
        sql("CREATE SEQUENCE fault_after_execution");
        sql("CREATE FUNCTION reject_reference() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " IF EXISTS (SELECT 1 FROM job_executions) THEN PERFORM nextval('fault_after_execution'); END IF;"
                + " RAISE EXCEPTION 'injected'; END $$");
        sql("CREATE TRIGGER reject_reference BEFORE UPDATE ON inbox FOR EACH ROW EXECUTE FUNCTION reject_reference()");
        try {
            assertThrows(ExecutionException.class, () -> admit(manual(JOB), 0, requestId));

            assertEquals(
                    1,
                    number("SELECT CASE WHEN is_called THEN 1 ELSE 0 END::bigint FROM fault_after_execution"),
                    "the reference must be stored after the execution insert, on the same transaction");
            assertEquals(new CronControlState(false, 0, null), find());
            assertEquals(0, executions());
            assertEquals(0, claims());
        } finally {
            sql("DROP TRIGGER reject_reference ON inbox");
            sql("DROP FUNCTION reject_reference()");
            sql("DROP SEQUENCE fault_after_execution");
        }

        assertEquals(1, admitted(0, requestId).admittedRevision());
    }

    @Test
    @DisplayName("a commit the database refuses leaves nothing behind, and the identical request can still win")
    void commitFailureRollsBack() throws Exception {
        UUID requestId = UUID.randomUUID();
        sql("CREATE FUNCTION reject_commit() RETURNS trigger LANGUAGE plpgsql"
                + " AS $$ BEGIN RAISE EXCEPTION 'injected'; END $$");
        sql("CREATE CONSTRAINT TRIGGER reject_commit AFTER INSERT ON job_executions"
                + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_commit()");
        try {
            assertThrows(ExecutionException.class, () -> admit(manual(JOB), 0, requestId));

            assertEquals(new CronControlState(false, 0, null), find());
            assertEquals(0, executions());
            assertEquals(0, claims());
        } finally {
            sql("DROP TRIGGER reject_commit ON job_executions");
            sql("DROP FUNCTION reject_commit()");
        }

        assertEquals(1, admitted(0, requestId).admittedRevision());
    }

    @Test
    @DisplayName("an admission blocked on the row lock past its timeout fails and leaves nothing behind")
    void lockTimeout() throws Exception {
        UUID requestId = UUID.randomUUID();
        Held held = CronTriggerTestSupport.holdSchedule(pool, JOB);
        try {
            assertThrows(
                    ExecutionException.class,
                    () -> call(() -> store.admitManual(JOB, manual(JOB), 0, requestId, Duration.ofMillis(500))));
        } finally {
            held.commit();
        }
        // The server may still be cancelling the abandoned statement
        CronTriggerTestSupport.awaitLockWaiters(pool, 0);

        assertEquals(new CronControlState(false, 0, null), find());
        assertEquals(0, executions());
        assertEquals(0, claims());
        assertEquals(1, admitted(0, requestId).admittedRevision());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a second lock wait must release the schedule within the original admission budget")
    void consecutiveLockWaits(boolean blockRevisionUpdate) throws Exception {
        // Either block the schedule and then the Inbox, or block the execution insert and then
        // the revision update. SHARE permits the initial SELECT FOR UPDATE.
        Held second = blockRevisionUpdate
                ? holdTable("LOCK TABLE job_schedules IN SHARE MODE")
                : holdTable("LOCK TABLE inbox IN ACCESS EXCLUSIVE MODE");
        try {
            Held first = blockRevisionUpdate
                    ? holdTable("LOCK TABLE job_executions IN ACCESS EXCLUSIVE MODE")
                    : CronTriggerTestSupport.holdSchedule(pool, JOB);
            Future<ManualOutcome> admission;
            long started = System.nanoTime();
            try {
                admission = CronTriggerTestSupport.start(
                        context,
                        () -> store.admitManual(JOB, manual(JOB), 0, UUID.randomUUID(), Duration.ofSeconds(2)));
                CronTriggerTestSupport.awaitLockWaiters(pool, 1);
                CronTriggerTestSupport.await(
                        first.connection().query("SELECT pg_sleep(1.1)").execute());
            } finally {
                first.commit();
            }
            CronTriggerTestSupport.awaitLockWaiters(pool, 1);
            assertThrows(ExecutionException.class, () -> CronTriggerTestSupport.await(admission));
            // The local deadline can fire while PostgreSQL is still running a blocked statement.
            CronTriggerTestSupport.holdSchedule(pool, JOB).commit();
            assertTrue(System.nanoTime() - started < Duration.ofMillis(2750).toNanos());
        } finally {
            second.commit();
        }
        assertEquals(0, executions());
        assertEquals(0, claims());
    }

    private static Held holdTable(String sql) throws Exception {
        var connection = CronTriggerTestSupport.await(pool.getConnection());
        Held held = new Held(connection, CronTriggerTestSupport.await(connection.begin()));
        CronTriggerTestSupport.await(connection.query(sql).execute());
        return held;
    }

    // --- Helpers ---

    private static void provision(String jobId) throws Exception {
        call(() -> store.provision(List.of(schedule(jobId)), true, TIMEOUT));
    }

    private static ManualOutcome admit(JobExecution candidate, long expectedRevision, UUID requestId) throws Exception {
        return call(() -> store.admitManual(JOB, candidate, expectedRevision, requestId, TIMEOUT));
    }

    private static Future<ManualOutcome> start(JobExecution candidate, long expectedRevision, UUID requestId) {
        return CronTriggerTestSupport.start(
                context, () -> store.admitManual(JOB, candidate, expectedRevision, requestId, TIMEOUT));
    }

    private static Receipt admitted(long expectedRevision, UUID requestId) throws Exception {
        return assertInstanceOf(ManualOutcome.Admitted.class, admit(manual(JOB), expectedRevision, requestId))
                .receipt();
    }

    private static Receipt replayed(JobExecution candidate, long expectedRevision, UUID requestId) throws Exception {
        return assertInstanceOf(ManualOutcome.Replayed.class, admit(candidate, expectedRevision, requestId))
                .receipt();
    }

    private static <T extends ManualOutcome> T only(List<ManualOutcome> outcomes, Class<T> type) {
        List<T> matching =
                outcomes.stream().filter(type::isInstance).map(type::cast).toList();
        assertEquals(1, matching.size(), () -> "expected one " + type.getSimpleName() + " in " + outcomes);
        return matching.get(0);
    }

    private static <T> T call(java.util.function.Supplier<Future<T>> operation) throws Exception {
        return CronTriggerTestSupport.call(context, operation);
    }

    private static CronControlState find() throws Exception {
        return call(() -> store.find(JOB, TIMEOUT));
    }

    private static void change(long expectedRevision, boolean paused) throws Exception {
        assertInstanceOf(ChangeOutcome.Applied.class, call(() -> store.change(JOB, expectedRevision, paused, TIMEOUT)));
    }

    private static long executions() throws Exception {
        return number("SELECT COUNT(*) FROM job_executions");
    }

    private static long claims() throws Exception {
        return number("SELECT COUNT(*) FROM inbox WHERE starts_with(source, '" + SOURCE_PREFIX + "')");
    }

    private static long number(String query) throws Exception {
        return CronTriggerTestSupport.number(pool, query);
    }

    private static String text(String query) throws Exception {
        return CronTriggerTestSupport.text(pool, query);
    }

    private static void sql(String statement) throws Exception {
        CronTriggerTestSupport.sql(pool, statement);
    }
}
