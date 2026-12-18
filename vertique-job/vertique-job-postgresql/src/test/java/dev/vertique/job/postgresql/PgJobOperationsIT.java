// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.exception.ValidationException;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.JobAttribution;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobExecutionStateTransitionEvent;
import dev.vertique.job.JobExecutionStateTransitionListener;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.ProgressSnapshot;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.exception.JobOperationConflictException;
import dev.vertique.job.exception.JobStoreException;
import dev.vertique.job.exception.JobStoreUnavailableException;
import dev.vertique.job.operations.JobCancellation;
import dev.vertique.job.operations.JobConflictReason;
import dev.vertique.job.operations.JobRetry;
import dev.vertique.job.operations.JobRetryTarget;
import dev.vertique.job.query.JobExecutionDetail;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.PrincipalKey;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Integration tests for {@link PgJobOperations} against a real PostgreSQL instance: guarded
 * cancellation with its post-commit effects, and the linked retry of a dead-lettered execution.
 *
 * <p>Races are made deterministic by holding the competing write open on a second connection and
 * waiting until the database reports the command as blocked on a lock before settling it.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class PgJobOperationsIT {

    private static final String HANDLER = "job.delayed.operated";
    private static final long LOCK_WAIT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);

    static final PostgresContainer db =
            new PostgresContainer().withDatabaseName("job_operations_test").withMigration("classpath:db/migration/job");

    static Pool pool;
    static PgDbExceptionMapper mapper = new PgDbExceptionMapper();
    static PgJobRepository repository;

    private final List<JobExecutionStateTransitionEvent> events = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger signals = new AtomicInteger();
    private final AtomicInteger drains = new AtomicInteger();
    private final List<MessageConsumer<?>> consumers = new ArrayList<>();

    private String queue;
    private PgJobOperations operations;

    @BeforeAll
    static void setUpPool(Vertx vertx) {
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
        repository = new PgJobRepository(pool, mapper, DbSchemas.empty(), "operations-node");
    }

    @AfterAll
    static void tearDownPool() throws Exception {
        if (pool != null) {
            await(pool.close());
        }
    }

    @BeforeEach
    void setUp(Vertx vertx) {
        queue = "operations-" + UUID.randomUUID();
        operations = operations(vertx, Set.of(new JobRetryTarget(HANDLER, queue)), Set.of(events::add));
    }

    @AfterEach
    void tearDown() throws Exception {
        for (MessageConsumer<?> consumer : consumers) {
            await(consumer.unregister());
        }
        consumers.clear();
    }

    @Test
    void keyedReplayKeepsTheOriginalInitiatorOnDetailAndClaim() throws Exception {
        String key = UUID.randomUUID().toString();
        var original = attribution(JobAttribution.Kind.ENQUEUE, "first");
        UUID id = await(repository.save(execution(JobType.DELAYED, key).withInitiatedBy(original)));

        UUID replay = await(repository.save(
                execution(JobType.DELAYED, key).withInitiatedBy(attribution(JobAttribution.Kind.ENQUEUE, "second"))));

        assertEquals(id, replay);
        assertEquals(original, detail(id).initiatedBy());
        var claimed = await(repository.claimNextJob(queue, 1));
        assertEquals(List.of(id), claimed.stream().map(JobExecution::id).toList());
        assertEquals(original, claimed.getFirst().initiatedBy());

        var failed = await(repository.failAndScheduleRetry(
                id,
                "boom",
                "java.lang.RuntimeException",
                ProgressSnapshot.EMPTY,
                Instant.now().plusSeconds(30),
                1));
        assertEquals(original, failed.orElseThrow().initiatedBy());
        var automaticRetry = detail(id);
        assertEquals(original, automaticRetry.initiatedBy());
        assertNull(automaticRetry.retriedBy());
        assertNull(automaticRetry.cancelledBy());
    }

    @Test
    void onlyTheWinningCancellationStampsALegacyExecution(Vertx vertx) throws Exception {
        UUID id = processing(null);
        JobExecutionDetail legacy = detail(id);
        assertNull(legacy.initiatedBy());
        assertNull(legacy.retriedBy());
        assertNull(legacy.cancelledBy());

        assertTrue(await(asOperator(vertx, "first").cancel(id, 0)).changed());
        assertFalse(await(asOperator(vertx, "second").cancel(id, 0)).changed());

        var cancelled = detail(id);
        assertEquals(attribution(JobAttribution.Kind.CANCEL, "first"), cancelled.cancelledBy());
        assertNull(cancelled.initiatedBy());
        assertNull(cancelled.retriedBy());
    }

    @Test
    void retryChainRetainsEachWinningOperatorAndStartsNewActionHistory(Vertx vertx) throws Exception {
        var original = attribution(JobAttribution.Kind.ENQUEUE, "origin");
        UUID a = await(repository.save(execution(JobType.DELAYED, null).withInitiatedBy(original)));
        execute("UPDATE job_executions SET state = 'DEAD_LETTER' WHERE id = $1", Tuple.of(a));
        Object initialMetadata = row(a).getValue("metadata");
        var first = asOperator(vertx, "first");
        var second = asOperator(vertx, "second");

        UUID b = await(first.retry(a, 0)).retryExecutionId();
        assertEquals(b, await(second.retry(a, 0)).retryExecutionId());
        assertNull(detail(b).retriedBy());
        execute("UPDATE job_executions SET state = 'DEAD_LETTER' WHERE id = $1", Tuple.of(b));
        UUID c = await(second.retry(b, 0)).retryExecutionId();

        var source = detail(a);
        var middle = detail(b);
        var successor = detail(c);
        assertEquals(initialMetadata, row(b).getValue("metadata"));
        assertEquals(initialMetadata, row(c).getValue("metadata"));
        assertEquals(original, source.initiatedBy());
        assertEquals(attribution(JobAttribution.Kind.RETRY, "first"), source.retriedBy());
        assertEquals(source.retriedBy(), middle.initiatedBy());
        assertEquals(attribution(JobAttribution.Kind.RETRY, "second"), middle.retriedBy());
        assertEquals(middle.retriedBy(), successor.initiatedBy());
        assertNull(middle.cancelledBy());
        assertNull(successor.cancelledBy());
        assertNull(successor.retriedBy());
    }

    private static JobAttribution attribution(JobAttribution.Kind kind, String operator) {
        return new JobAttribution(
                kind,
                new PrincipalKey(PrincipalType.SERVICE, "gateway-" + operator),
                new PrincipalKey(PrincipalType.USER, operator));
    }

    private PgJobOperations asOperator(Vertx vertx, String operator) {
        var holder = mock(ContextHolder.class);
        var caller = mock(SecurityContext.class);
        var actor = new PrincipalRef(PrincipalType.SERVICE, "gateway-" + operator, Map.of());
        var subject = new PrincipalRef(PrincipalType.USER, operator, Map.of());
        when(caller.identity())
                .thenReturn(new SecurityIdentity(actor, Optional.of(subject), Optional.empty(), Optional.empty()));
        when(holder.current(SecurityContext.class)).thenReturn(Optional.of(caller));
        return new PgJobOperations(
                pool, mapper, DbSchemas.empty(), Set.of(new JobRetryTarget(HANDLER, queue)), Set.of(), vertx, holder);
    }

    private JobExecutionDetail detail(UUID id) throws Exception {
        var query = new PgJobExecutionQueryService(
                pool, mapper, DbSchemas.empty(), Set.of(new JobRetryTarget(HANDLER, queue)));
        return await(query.getById(id));
    }

    // --- Cancellation ---

    @Nested
    @DisplayName("cancel")
    class Cancel {

        @Test
        @DisplayName("records CANCELLED, keeps attempt, owner and progress, and clears the error type")
        void recordsCancellation() throws Exception {
            UUID id = processing(null);
            execute(
                    "UPDATE job_executions SET attempt = 2, error_type = 'Earlier', last_error = 'earlier',"
                            + " progress = '{\"total\": 9, \"succeeded\": 4, \"failed\": 1}' WHERE id = $1",
                    Tuple.of(id));

            JobCancellation result = await(operations.cancel(id, 2));

            assertEquals(new JobCancellation(id, JobState.CANCELLED, 2, true), result);
            Row row = row(id);
            assertEquals("CANCELLED", row.getString("state"));
            assertEquals(2, row.getInteger("attempt"));
            assertEquals("operations-node", row.getString("locked_by"));
            assertEquals("Cancelled via operator", row.getString("last_error"));
            assertNull(row.getString("error_type"));
            assertEquals(9L, row.getJsonObject("progress").getLong("total"));
            assertEquals(4L, row.getJsonObject("progress").getLong("succeeded"));
            assertNotNull(row.getOffsetDateTime("completed_at"));
            assertEquals(row.getOffsetDateTime("completed_at"), row.getOffsetDateTime("updated_at"));
        }

        @Test
        @DisplayName("delivers one event built from the committed row, including its scope and context")
        void deliversCommittedEvent() throws Exception {
            UUID id = processing(null);
            execute(
                    "UPDATE job_executions SET scope_key = 'red',"
                            + " metadata = '{\"context\": {\"correlation\": {\"id\": \"c-1\"}}}' WHERE id = $1",
                    Tuple.of(id));

            await(operations.cancel(id, 0));

            assertEquals(1, events.size());
            JobExecutionStateTransitionEvent event = events.get(0);
            Row row = row(id);
            assertEquals(id, event.executionId());
            assertEquals(row.getString("job_id"), event.jobId());
            assertEquals(JobType.DELAYED, event.jobType());
            assertEquals(queue, event.queue());
            assertEquals(JobState.CANCELLED, event.newState());
            assertEquals(0, event.attemptNumber());
            assertEquals(5, event.maxAttempts());
            assertNull(event.errorType());
            assertEquals(instant(row, "scheduled_at"), event.scheduledAt());
            assertEquals(instant(row, "created_at"), event.enqueuedAt());
            assertEquals(instant(row, "started_at"), event.startedAt());
            assertEquals(instant(row, "completed_at"), event.completedAt());
            assertEquals("red", event.scopeKey());
            assertEquals(
                    "c-1", event.metadata().body("correlation").orElseThrow().getString("id"));
        }

        @Test
        @DisplayName("publishes the existing cancel signal once, and a repeat neither signals nor notifies")
        void repeatIsUnchanged(Vertx vertx) throws Exception {
            UUID id = processing(null);
            listenForSignal(vertx, id);

            JobCancellation first = await(operations.cancel(id, 0));
            OffsetDateTime completedAt = row(id).getOffsetDateTime("completed_at");
            JobCancellation second = await(operations.cancel(id, 0));
            drainSignals(vertx, id);

            assertTrue(first.changed());
            assertEquals(new JobCancellation(id, JobState.CANCELLED, 0, false), second);
            assertEquals(completedAt, row(id).getOffsetDateTime("completed_at"));
            assertEquals(1, events.size());
            assertEquals(1, signals.get());
        }

        @Test
        @DisplayName("a throwing listener neither stops a later listener nor fails the command")
        void listenerFailureIsIsolated(Vertx vertx) throws Exception {
            UUID id = processing(null);
            Set<JobExecutionStateTransitionListener> listeners = new LinkedHashSet<>();
            listeners.add(event -> {
                throw new IllegalStateException("listener down");
            });
            listeners.add(events::add);

            JobCancellation result =
                    await(operations(vertx, Set.of(), listeners).cancel(id, 0));

            assertTrue(result.changed());
            assertEquals(1, events.size());
        }

        @Test
        @DisplayName("a failing signal publication leaves the committed cancellation and its event in place")
        void signalFailureIsIsolated() throws Exception {
            UUID id = processing(null);
            Vertx failing = mock(Vertx.class);
            when(failing.eventBus()).thenThrow(new IllegalStateException("bus down"));

            JobCancellation result =
                    await(operations(failing, Set.of(), Set.of(events::add)).cancel(id, 0));

            assertTrue(result.changed());
            assertEquals("CANCELLED", row(id).getString("state"));
            assertEquals(1, events.size());
        }

        @Test
        @DisplayName("releases the unfinished idempotency key at once")
        void releasesKey() throws Exception {
            String key = "key-" + UUID.randomUUID();
            UUID id = processing(key);

            await(operations.cancel(id, 0));

            JobExecution next = execution(JobType.DELAYED, key);
            assertEquals(next.id(), await(repository.save(next)));
        }

        @Test
        @DisplayName("a late worker completion matches nothing")
        void lateCompletionIsRejected() throws Exception {
            UUID id = processing(null);

            await(operations.cancel(id, 0));

            assertTrue(await(repository.completeExecution(id, JobState.SUCCEEDED, null, null, ProgressSnapshot.EMPTY))
                    .isEmpty());
            assertEquals("CANCELLED", row(id).getString("state"));
        }

        @ParameterizedTest(name = "a delayed execution in {0} conflicts")
        @EnumSource(
                value = JobState.class,
                names = {"ENQUEUED", "SUCCEEDED", "FAILED", "ABANDONED", "DEAD_LETTER"})
        void otherStatesConflict(JobState state) throws Exception {
            UUID id = stored(state, null);
            String before = snapshot(id);

            assertConflict(JobConflictReason.ATTEMPT_CONFLICT, operations.cancel(id, 0));

            assertEquals(before, snapshot(id));
            assertTrue(events.isEmpty());
        }

        @ParameterizedTest(name = "a cron execution in {0} conflicts")
        @EnumSource(
                value = JobState.class,
                names = {"PROCESSING", "CANCELLED"})
        void cronConflicts(JobState state) throws Exception {
            JobExecution cron = execution(JobType.CRON, null);
            UUID id = await(repository.save(cron));
            execute("UPDATE job_executions SET state = $2 WHERE id = $1", Tuple.of(id, state.name()));
            String before = snapshot(id);

            assertConflict(JobConflictReason.ATTEMPT_CONFLICT, operations.cancel(id, 0));

            assertEquals(before, snapshot(id));
            assertTrue(events.isEmpty());
        }

        @ParameterizedTest(name = "a {0} row at another attempt conflicts")
        @EnumSource(
                value = JobState.class,
                names = {"PROCESSING", "CANCELLED"})
        void otherAttemptConflicts(JobState state) throws Exception {
            UUID id = stored(state, null);
            execute("UPDATE job_executions SET attempt = 1 WHERE id = $1", Tuple.of(id));
            String before = snapshot(id);

            assertConflict(JobConflictReason.ATTEMPT_CONFLICT, operations.cancel(id, 0));

            assertEquals(before, snapshot(id));
            assertTrue(events.isEmpty());
        }

        @Test
        @DisplayName("an unknown execution is reported as missing")
        void missing() {
            assertInstanceOf(JobExecutionNotFoundException.class, failureOf(operations.cancel(UUID.randomUUID(), 0)));
        }

        @Test
        @DisplayName("invalid arguments fail the future")
        void invalidArguments() {
            assertInstanceOf(ValidationException.class, failureOf(operations.cancel(null, 0)));
            assertInstanceOf(ValidationException.class, failureOf(operations.cancel(UUID.randomUUID(), -1)));
        }
    }

    // --- Cancellation races ---

    @Nested
    @DisplayName("cancel against a competing transaction")
    class CancelRaces {

        @Test
        @DisplayName("loses to a completion that commits first")
        void losesToCompletion() throws Exception {
            UUID id = processing(null);
            Future<JobCancellation> command;
            try (Held held = hold(
                    "UPDATE job_executions SET state = 'SUCCEEDED', completed_at = NOW() WHERE id = $1",
                    Tuple.of(id))) {
                command = operations.cancel(id, 0);
                awaitLockWaiters(1);
                held.commit();
            }

            assertConflict(JobConflictReason.ATTEMPT_CONFLICT, command);
            assertEquals("SUCCEEDED", row(id).getString("state"));
            assertTrue(events.isEmpty());
        }

        @Test
        @DisplayName("loses to recovery that re-claims the row at the next attempt, and signals nobody")
        void losesToReclaim(Vertx vertx) throws Exception {
            UUID id = processing(null);
            listenForSignal(vertx, id);
            Future<JobCancellation> command;
            try (Held held = hold("UPDATE job_executions SET attempt = attempt + 1 WHERE id = $1", Tuple.of(id))) {
                command = operations.cancel(id, 0);
                awaitLockWaiters(1);
                held.commit();
            }

            assertConflict(JobConflictReason.ATTEMPT_CONFLICT, command);
            drainSignals(vertx, id);
            assertEquals("PROCESSING", row(id).getString("state"));
            assertEquals(0, signals.get());
            assertTrue(events.isEmpty());
        }

        @Test
        @DisplayName("proceeds when the competing write rolls back")
        void winsAfterRollback() throws Exception {
            UUID id = processing(null);
            Future<JobCancellation> command;
            try (Held held = hold("UPDATE job_executions SET state = 'SUCCEEDED' WHERE id = $1", Tuple.of(id))) {
                command = operations.cancel(id, 0);
                awaitLockWaiters(1);
                held.rollback();
            }

            assertTrue(await(command).changed());
            assertEquals("CANCELLED", row(id).getString("state"));
        }

        @Test
        @DisplayName("has no effect outside the database until the commit is confirmed")
        void noEffectBeforeCommit(Vertx vertx) throws Exception {
            UUID id = processing(null);
            listenForSignal(vertx, id);
            Future<JobCancellation> command;
            try (Held held = hold("SELECT 1 FROM job_executions WHERE id = $1 FOR UPDATE", Tuple.of(id))) {
                command = operations.cancel(id, 0);
                awaitLockWaiters(1);
                drainSignals(vertx, id);
                assertFalse(command.isComplete());
                assertTrue(events.isEmpty());
                assertEquals(0, signals.get());
                held.rollback();
            }

            assertTrue(await(command).changed());
            drainSignals(vertx, id);
            assertEquals(1, events.size());
            assertEquals(1, signals.get());
        }
    }

    // --- Retry ---

    @Nested
    @DisplayName("retry")
    class Retry {

        @Test
        @DisplayName("enqueues a fresh execution carrying the stored input and nothing of the failed run")
        void createsCleanSuccessor() throws Exception {
            String key = "key-" + UUID.randomUUID();
            UUID source = deadLetter(key);
            execute(
                    "UPDATE job_executions SET scope_key = 'eu', attempt = 2, max_attempts = 3, priority = 7,"
                            + " payload = '{\"to\": \"a@b\", \"n\": 1.50}', parameters = '{\"p\": [1, 2]}',"
                            + " metadata = '{\"context\": {\"correlation\": {\"id\": \"c-1\"},"
                            + " \"scope\": {\"scopeKey\": \"eu\"}}}',"
                            + " progress = '{\"total\": 3}', last_error = 'boom', error_type = 'E',"
                            + " started_at = NOW(), completed_at = NOW() WHERE id = $1",
                    Tuple.of(source));
            execute("INSERT INTO job_logs (execution_id, level, message) VALUES ($1, 'INFO', 'old')", Tuple.of(source));

            JobRetry result = await(operations.retry(source, 2));

            UUID child = result.retryExecutionId();
            assertEquals(new JobRetry(source, child, true), result);
            assertNotEquals(source, child);
            assertEquals(7, child.version());
            Row original = row(source);
            Row created = row(child);
            for (String copied : List.of(
                    "job_id",
                    "job_type",
                    "handler",
                    "queue",
                    "priority",
                    "max_attempts",
                    "scope_key",
                    "idempotency_key")) {
                assertEquals(original.getValue(copied), created.getValue(copied), copied);
            }
            assertTrue(scalar(
                    "SELECT c.payload::text = s.payload::text AND c.parameters::text = s.parameters::text"
                            + " AND c.metadata::text = s.metadata::text"
                            + " FROM job_executions c, job_executions s WHERE c.id = $1 AND s.id = $2",
                    Tuple.of(child, source),
                    Boolean.class));
            assertEquals("ENQUEUED", created.getString("state"));
            assertEquals(0, created.getInteger("attempt"));
            assertEquals(source, created.getUUID("retry_of_execution_id"));
            assertNull(created.getUUID("retry_execution_id"));
            OffsetDateTime createdAt = created.getOffsetDateTime("created_at");
            assertEquals(createdAt, created.getOffsetDateTime("scheduled_at"));
            assertEquals(createdAt, created.getOffsetDateTime("updated_at"));
            for (String cleared :
                    List.of("started_at", "completed_at", "locked_by", "last_error", "error_type", "progress")) {
                assertNull(created.getValue(cleared), cleared);
            }
            assertEquals(
                    0L, scalar("SELECT count(*) FROM job_logs WHERE execution_id = $1", Tuple.of(child), Long.class));
        }

        @Test
        @DisplayName("changes only the successor link and retry attribution on the source")
        void sourceKeepsItsHistoryAndAge() throws Exception {
            UUID source = deadLetter(null);
            execute(
                    "UPDATE job_executions SET completed_at = NOW() - interval '9 days',"
                            + " updated_at = NOW() - interval '8 days' WHERE id = $1",
                    Tuple.of(source));
            String before = snapshotWithoutRetryFields(source);

            JobRetry result = await(operations.retry(source, 0));

            assertEquals(before, snapshotWithoutRetryFields(source));
            assertEquals(
                    new JobAttribution(JobAttribution.Kind.RETRY, null, null),
                    detail(source).retriedBy());
            assertEquals(result.retryExecutionId(), row(source).getUUID("retry_execution_id"));
        }

        @Test
        @DisplayName("delivers no transition event for the source")
        void noEvent() throws Exception {
            UUID source = deadLetter(null);

            await(operations.retry(source, 0));

            assertTrue(events.isEmpty());
        }

        @ParameterizedTest(name = "copies the stored payload {0} unchanged")
        @ValueSource(strings = {"\"plain\"", "42", "true", "[1, \"two\", null]", "null"})
        void copiesScalarPayloads(String payload) throws Exception {
            UUID source = deadLetter(null);
            execute("UPDATE job_executions SET payload = ($2::text)::jsonb WHERE id = $1", Tuple.of(source, payload));

            UUID child = await(operations.retry(source, 0)).retryExecutionId();

            assertEquals(
                    payload,
                    scalar("SELECT payload::text FROM job_executions WHERE id = $1", Tuple.of(child), String.class));
        }

        @Test
        @DisplayName("keeps SQL null input and context absent on the successor")
        void copiesSqlNulls() throws Exception {
            UUID source = deadLetter(null);
            execute(
                    "UPDATE job_executions SET payload = NULL, parameters = NULL, metadata = NULL WHERE id = $1",
                    Tuple.of(source));

            UUID child = await(operations.retry(source, 0)).retryExecutionId();

            assertTrue(scalar(
                    "SELECT payload IS NULL AND parameters IS NULL AND metadata IS NULL"
                            + " FROM job_executions WHERE id = $1",
                    Tuple.of(child),
                    Boolean.class));
        }

        @Test
        @DisplayName("the normal claim picks up the successor")
        void successorIsClaimable() throws Exception {
            UUID source = deadLetter(null);

            UUID child = await(operations.retry(source, 0)).retryExecutionId();

            List<JobExecution> claimed = await(repository.claimNextJob(queue, 10));
            assertEquals(List.of(child), claimed.stream().map(JobExecution::id).toList());
        }

        @Test
        @DisplayName("a successor that dead-letters is retried under its own id")
        void chainedRetry() throws Exception {
            UUID source = deadLetter(null);
            UUID child = await(operations.retry(source, 0)).retryExecutionId();
            execute("UPDATE job_executions SET state = 'DEAD_LETTER' WHERE id = $1", Tuple.of(child));

            JobRetry second = await(operations.retry(child, 0));

            assertTrue(second.created());
            assertEquals(child, row(second.retryExecutionId()).getUUID("retry_of_execution_id"));
            assertEquals(child, row(source).getUUID("retry_execution_id"));
        }

        @Test
        @DisplayName("a repeat returns the recorded successor")
        void repeatReturnsLink() throws Exception {
            UUID source = deadLetter(null);
            UUID child = await(operations.retry(source, 0)).retryExecutionId();

            assertEquals(new JobRetry(source, child, false), await(operations.retry(source, 0)));
            assertEquals(2L, countInQueue());
        }

        @Test
        @DisplayName("a repeat returns the recorded successor after the target is withdrawn and the carrier changes")
        void repeatIgnoresCurrentEligibility(Vertx vertx) throws Exception {
            UUID source = deadLetter(null);
            UUID child = await(operations.retry(source, 0)).retryExecutionId();
            execute(
                    "UPDATE job_executions SET metadata = '{\"context\": {\"unknown\": {}}}' WHERE id = $1",
                    Tuple.of(source));

            JobRetry repeated = await(operations(vertx, Set.of(), Set.of()).retry(source, 0));

            assertEquals(new JobRetry(source, child, false), repeated);
        }

        @Test
        @DisplayName("a repeat returns the recorded successor after that successor was purged")
        void repeatAfterSuccessorPurge() throws Exception {
            UUID source = deadLetter(null);
            UUID child = await(operations.retry(source, 0)).retryExecutionId();
            execute("DELETE FROM job_executions WHERE id = $1", Tuple.of(child));

            assertEquals(new JobRetry(source, child, false), await(operations.retry(source, 0)));
            assertEquals(1L, countInQueue());
        }

        @Test
        @DisplayName("a recorded successor is not disclosed for another attempt")
        void linkRequiresMatchingAttempt() throws Exception {
            UUID source = deadLetter(null);
            await(operations.retry(source, 0));

            assertConflict(JobConflictReason.ATTEMPT_CONFLICT, operations.retry(source, 1));
        }

        @ParameterizedTest(name = "a delayed execution in {0} conflicts")
        @EnumSource(
                value = JobState.class,
                names = {"ENQUEUED", "PROCESSING", "SUCCEEDED", "FAILED", "ABANDONED", "CANCELLED"})
        void otherStatesConflict(JobState state) throws Exception {
            UUID id = stored(state, null);
            String before = snapshot(id);

            assertConflict(JobConflictReason.ATTEMPT_CONFLICT, operations.retry(id, 0));

            assertEquals(before, snapshot(id));
            assertEquals(1L, countInQueue());
        }

        @Test
        @DisplayName("a cron dead letter conflicts")
        void cronConflicts() throws Exception {
            UUID id = await(repository.save(execution(JobType.CRON, null)));
            execute("UPDATE job_executions SET state = 'DEAD_LETTER' WHERE id = $1", Tuple.of(id));

            assertConflict(JobConflictReason.ATTEMPT_CONFLICT, operations.retry(id, 0));

            assertEquals(1L, countInQueue());
        }

        @Test
        @DisplayName("an unknown execution is reported as missing")
        void missing() {
            assertInstanceOf(JobExecutionNotFoundException.class, failureOf(operations.retry(UUID.randomUUID(), 0)));
        }

        @Test
        @DisplayName("invalid arguments fail the future")
        void invalidArguments() {
            assertInstanceOf(ValidationException.class, failureOf(operations.retry(null, 0)));
            assertInstanceOf(ValidationException.class, failureOf(operations.retry(UUID.randomUUID(), -1)));
        }
    }

    // --- Replay admission ---

    @Nested
    @DisplayName("retry admission")
    class Admission {

        @Test
        @DisplayName("nothing is replayable without a contributed target")
        void noTargets(Vertx vertx) throws Exception {
            UUID source = deadLetter(null);

            assertRefused(operations(vertx, Set.of(), Set.of()), source);
        }

        @Test
        @DisplayName("a target for the same handler on another queue does not admit the row")
        void otherQueue(Vertx vertx) throws Exception {
            UUID source = deadLetter(null);

            assertRefused(operations(vertx, Set.of(new JobRetryTarget(HANDLER, "elsewhere")), Set.of()), source);
        }

        @ParameterizedTest(name = "refuses the stored carrier {0}")
        @ValueSource(
                strings = {
                    "{\"context\": {\"identity-snapshot\": {\"signature\": \"x\"}}}",
                    "{\"context\": {\"tenant\": {\"id\": \"t\"}}}",
                    "{\"context\": {\"scope\": {\"scopeKey\": \"somewhere-else\"}}}",
                    "{\"context\": {}, \"extra\": 1}",
                    "{\"context\": \"text\"}",
                    "{}",
                    "[]",
                    "null"
                })
        void refusedCarriers(String carrier) throws Exception {
            UUID source = deadLetter(null);
            execute("UPDATE job_executions SET metadata = ($2::text)::jsonb WHERE id = $1", Tuple.of(source, carrier));

            assertRefused(operations, source);
        }

        @Test
        @DisplayName("carrier text of exactly 262,144 bytes is admitted and copied exactly")
        void carrierAtLimit() throws Exception {
            UUID source = deadLetter(null);
            padCarrierTo(source, 262_144);

            UUID child = await(operations.retry(source, 0)).retryExecutionId();

            assertTrue(scalar(
                    "SELECT c.metadata::text = s.metadata::text FROM job_executions c, job_executions s"
                            + " WHERE c.id = $1 AND s.id = $2",
                    Tuple.of(child, source),
                    Boolean.class));
        }

        @Test
        @DisplayName("carrier text of 262,145 bytes is refused")
        void carrierOverLimit() throws Exception {
            UUID source = deadLetter(null);
            padCarrierTo(source, 262_145);

            assertRefused(operations, source);
        }

        private void assertRefused(PgJobOperations subject, UUID source) throws Exception {
            String before = snapshot(source);

            assertConflict(JobConflictReason.RETRY_UNAVAILABLE, subject.retry(source, 0));

            assertEquals(before, snapshot(source));
            assertEquals(1L, countInQueue());
        }

        /** Sets a correlation-only carrier whose text, as the database renders it, has exactly {@code bytes} bytes. */
        private void padCarrierTo(UUID id, int bytes) throws Exception {
            String template = "UPDATE job_executions SET metadata = jsonb_build_object('context',"
                    + " jsonb_build_object('correlation', jsonb_build_object('v', repeat('x', $2)))) WHERE id = $1";
            execute(template, Tuple.of(id, 0));
            int wrapper = scalar(
                    "SELECT octet_length(metadata::text) FROM job_executions WHERE id = $1",
                    Tuple.of(id),
                    Integer.class);
            execute(template, Tuple.of(id, bytes - wrapper));
            assertEquals(
                    bytes,
                    scalar(
                            "SELECT octet_length(metadata::text) FROM job_executions WHERE id = $1",
                            Tuple.of(id),
                            Integer.class));
        }
    }

    // --- Retry races and faults ---

    @Nested
    @DisplayName("retry against a competing transaction")
    class RetryRaces {

        @Test
        @DisplayName("two commands on one source create a single successor and both return it")
        void concurrentRetries(Vertx vertx) throws Exception {
            UUID source = deadLetter(null);
            Future<JobRetry> first;
            Future<JobRetry> second;
            try (Held held = hold("SELECT 1 FROM job_executions WHERE id = $1 FOR UPDATE", Tuple.of(source))) {
                first = asOperator(vertx, "first").retry(source, 0);
                second = asOperator(vertx, "second").retry(source, 0);
                awaitLockWaiters(2);
                held.rollback();
            }

            JobRetry a = await(first);
            JobRetry b = await(second);
            assertEquals(a.retryExecutionId(), b.retryExecutionId());
            assertTrue(a.created() ^ b.created());
            var winner = attribution(JobAttribution.Kind.RETRY, a.created() ? "first" : "second");
            assertEquals(winner, detail(source).retriedBy());
            assertEquals(winner, detail(a.retryExecutionId()).initiatedBy());
            assertEquals(2L, countInQueue());
        }

        @Test
        @DisplayName("a purge that commits first makes the source missing and nothing is created")
        void losesToPurge() throws Exception {
            UUID source = deadLetter(null);
            Future<JobRetry> command;
            try (Held held = hold("DELETE FROM job_executions WHERE id = $1", Tuple.of(source))) {
                command = operations.retry(source, 0);
                awaitLockWaiters(1);
                held.commit();
            }

            assertInstanceOf(JobExecutionNotFoundException.class, failureOf(command));
            assertEquals(0L, countInQueue());
        }

        @Test
        @DisplayName("a purge skips a source that a retry holds locked")
        void purgeSkipsLockedSource() throws Exception {
            UUID source = deadLetter(null);
            execute(
                    "UPDATE job_executions SET completed_at = NOW() - interval '400 days' WHERE id = $1",
                    Tuple.of(source));
            try (Held held = hold("SELECT 1 FROM job_executions WHERE id = $1 FOR UPDATE", Tuple.of(source))) {
                await(repository.purgeTerminalExecutions(java.time.Duration.ofDays(365), 1000));
                held.rollback();
            }

            assertTrue(await(operations.retry(source, 0)).created());
        }

        @Test
        @DisplayName("an unfinished holder of the key on another queue refuses the retry and stays private")
        void keyHeld() throws Exception {
            String key = "key-" + UUID.randomUUID();
            UUID source = deadLetter(key);
            UUID holder = await(repository.save(execution(JobType.DELAYED, key, queue + "-other")));
            String before = snapshot(source);
            String holderBefore = snapshot(holder);

            Throwable failure = failureOf(operations.retry(source, 0));

            assertEquals(
                    JobConflictReason.KEY_IN_USE,
                    assertInstanceOf(JobOperationConflictException.class, failure)
                            .reason());
            assertFalse(failure.getMessage().contains(holder.toString()));
            assertFalse(failure.getMessage().contains(key));
            assertEquals(before, snapshot(source));
            assertEquals(holderBefore, snapshot(holder));
        }

        @Test
        @DisplayName("an ordinary enqueue of the key that commits while the retry waits wins")
        void losesKeyToInFlightEnqueue() throws Exception {
            String key = "key-" + UUID.randomUUID();
            UUID source = deadLetter(key);
            Future<JobRetry> command;
            try (Held held = hold(
                    "INSERT INTO job_executions (id, job_id, job_type, handler, queue, state, idempotency_key)"
                            + " VALUES ($1, 'racer', 'DELAYED', $2, $3, 'ENQUEUED', $4)",
                    Tuple.of(UUID.randomUUID(), HANDLER, queue + "-other", key))) {
                command = operations.retry(source, 0);
                awaitLockWaiters(1);
                held.commit();
            }

            assertConflict(JobConflictReason.KEY_IN_USE, command);
            assertNull(row(source).getUUID("retry_execution_id"));
            assertEquals(1L, countInQueue());
        }

        @Test
        @DisplayName("an ordinary enqueue of the key that rolls back lets the waiting retry proceed")
        void winsKeyAfterEnqueueRollback() throws Exception {
            String key = "key-" + UUID.randomUUID();
            UUID source = deadLetter(key);
            Future<JobRetry> command;
            try (Held held = hold(
                    "INSERT INTO job_executions (id, job_id, job_type, handler, queue, state, idempotency_key)"
                            + " VALUES ($1, 'racer', 'DELAYED', $2, $3, 'ENQUEUED', $4)",
                    Tuple.of(UUID.randomUUID(), HANDLER, queue + "-other", key))) {
                command = operations.retry(source, 0);
                awaitLockWaiters(1);
                held.rollback();
            }

            assertTrue(await(command).created());
        }

        @Test
        @DisplayName("after the retry wins, an ordinary keyed enqueue returns the successor")
        void enqueueFindsSuccessor() throws Exception {
            String key = "key-" + UUID.randomUUID();
            UUID source = deadLetter(key);

            UUID child = await(operations.retry(source, 0)).retryExecutionId();

            assertEquals(child, await(repository.save(execution(JobType.DELAYED, key))));
        }

        @Test
        @DisplayName("a failing link write rolls back the successor, and a later retry succeeds")
        void noHalfRetry() throws Exception {
            UUID source = deadLetter(null);
            execute(
                    "CREATE OR REPLACE FUNCTION reject_retry_link() RETURNS trigger LANGUAGE plpgsql"
                            + " AS $$ BEGIN RAISE EXCEPTION 'link rejected'; END $$",
                    Tuple.tuple());
            execute(
                    "CREATE TRIGGER reject_retry_link BEFORE UPDATE OF retry_execution_id ON job_executions"
                            + " FOR EACH ROW WHEN (OLD.id = '" + source + "'::uuid)"
                            + " EXECUTE FUNCTION reject_retry_link()",
                    Tuple.tuple());
            try {
                JobStoreException failure =
                        assertInstanceOf(JobStoreException.class, failureOf(operations.retry(source, 0)));
                assertFalse(failure.retryable());
                assertFalse(failure.getMessage().contains("link rejected"));
                assertNotNull(failure.getCause());
                assertEquals(1L, countInQueue());
                assertNull(row(source).getUUID("retry_execution_id"));
            } finally {
                execute("DROP TRIGGER reject_retry_link ON job_executions", Tuple.tuple());
            }

            assertTrue(await(operations.retry(source, 0)).created());
        }

        @Test
        @DisplayName("a link write that matches no row is a failure and rolls back the successor")
        void zeroRowLinkIsFailure() throws Exception {
            UUID source = deadLetter(null);
            execute(
                    "CREATE OR REPLACE FUNCTION skip_retry_link() RETURNS trigger LANGUAGE plpgsql"
                            + " AS $$ BEGIN RETURN NULL; END $$",
                    Tuple.tuple());
            execute(
                    "CREATE TRIGGER skip_retry_link BEFORE UPDATE OF retry_execution_id ON job_executions"
                            + " FOR EACH ROW WHEN (OLD.id = '" + source + "'::uuid)"
                            + " EXECUTE FUNCTION skip_retry_link()",
                    Tuple.tuple());
            try {
                assertInstanceOf(JobStoreException.class, failureOf(operations.retry(source, 0)));
                assertEquals(1L, countInQueue());
            } finally {
                execute("DROP TRIGGER skip_retry_link ON job_executions", Tuple.tuple());
            }
        }

        @Test
        @DisplayName("losing the connection while waiting is a retryable unavailability, with nothing created")
        void connectionLoss() throws Exception {
            UUID source = deadLetter(null);
            Future<JobRetry> command;
            try (Held held = hold("SELECT 1 FROM job_executions WHERE id = $1 FOR UPDATE", Tuple.of(source))) {
                command = operations.retry(source, 0);
                awaitLockWaiters(1);
                execute(
                        "SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                                + " WHERE datname = current_database() AND wait_event_type = 'Lock'",
                        Tuple.tuple());
                JobStoreUnavailableException failure =
                        assertInstanceOf(JobStoreUnavailableException.class, failureOf(command));
                assertTrue(failure.retryable());
                held.rollback();
            }

            assertEquals(1L, countInQueue());
            assertNull(row(source).getUUID("retry_execution_id"));
        }
    }

    // --- Fixtures ---

    private static PgJobOperations operations(
            Vertx vertx, Set<JobRetryTarget> targets, Set<JobExecutionStateTransitionListener> listeners) {
        return new PgJobOperations(pool, mapper, DbSchemas.empty(), targets, listeners, vertx);
    }

    private JobExecution execution(JobType type, String key) {
        return execution(type, key, queue);
    }

    private JobExecution execution(JobType type, String key, String onQueue) {
        return new JobExecution(
                UUID.randomUUID(),
                "label-" + UUID.randomUUID(),
                type,
                HANDLER,
                onQueue,
                JobState.ENQUEUED,
                0,
                5,
                null,
                0,
                null,
                Instant.now().minusSeconds(5),
                null,
                null,
                null,
                null,
                null,
                ProgressSnapshot.EMPTY,
                null,
                null,
                null,
                "default",
                key);
    }

    /** Stores a delayed execution and claims it through the worker repository. */
    private UUID processing(String key) throws Exception {
        UUID id = await(repository.save(execution(JobType.DELAYED, key)));
        List<JobExecution> claimed = await(repository.claimNextJob(queue, 1));
        assertEquals(List.of(id), claimed.stream().map(JobExecution::id).toList());
        return id;
    }

    private UUID stored(JobState state, String key) throws Exception {
        UUID id = await(repository.save(execution(JobType.DELAYED, key)));
        execute("UPDATE job_executions SET state = $2 WHERE id = $1", Tuple.of(id, state.name()));
        return id;
    }

    private UUID deadLetter(String key) throws Exception {
        return stored(JobState.DEAD_LETTER, key);
    }

    private long countInQueue() throws Exception {
        return scalar("SELECT count(*) FROM job_executions WHERE queue = $1", Tuple.of(queue), Long.class);
    }

    private static Row row(UUID id) throws Exception {
        return await(pool.preparedQuery("SELECT * FROM job_executions WHERE id = $1")
                        .execute(Tuple.of(id)))
                .iterator()
                .next();
    }

    private static String snapshot(UUID id) throws Exception {
        return scalar("SELECT to_jsonb(e)::text FROM job_executions e WHERE id = $1", Tuple.of(id), String.class);
    }

    private static String snapshotWithoutRetryFields(UUID id) throws Exception {
        return scalar(
                "SELECT (to_jsonb(e) - 'retry_execution_id' - 'retried_by')::text FROM job_executions e WHERE id = $1",
                Tuple.of(id),
                String.class);
    }

    private static <T> T scalar(String sql, Tuple params, Class<T> type) throws Exception {
        return await(pool.preparedQuery(sql).execute(params)).iterator().next().get(type, 0);
    }

    private static void execute(String sql, Tuple params) throws Exception {
        await(pool.preparedQuery(sql).execute(params));
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.getOffsetDateTime(column);
        return value != null ? value.toInstant() : null;
    }

    private void listenForSignal(Vertx vertx, UUID id) throws Exception {
        MessageConsumer<Object> consumer = vertx.eventBus().consumer("job.cancel." + id);
        consumer.handler(message -> {
            if ("cancel".equals(message.body())) {
                signals.incrementAndGet();
            } else if ("drain".equals(message.body())) {
                drains.incrementAndGet();
            }
        });
        consumers.add(consumer);
        await(consumer.completion());
    }

    /**
     * Waits until the signal consumer has handled everything published to it so far. One consumer
     * receives the messages of its address in order, so seeing the marker means any earlier signal
     * was counted.
     */
    private void drainSignals(Vertx vertx, UUID id) throws Exception {
        int seen = drains.get();
        vertx.eventBus().publish("job.cancel." + id, "drain");
        long deadline = System.nanoTime() + LOCK_WAIT_TIMEOUT_NANOS;
        while (drains.get() == seen) {
            if (System.nanoTime() > deadline) {
                fail("the signal consumer did not handle the drain marker");
            }
            Thread.sleep(10);
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private static Throwable failureOf(Future<?> future) {
        try {
            future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (Exception e) {
            return fail(e);
        }
        return fail("expected the future to fail");
    }

    private static void assertConflict(JobConflictReason reason, Future<?> future) {
        JobOperationConflictException conflict =
                assertInstanceOf(JobOperationConflictException.class, failureOf(future));
        assertEquals(reason, conflict.reason());
    }

    /** Blocks until the database reports at least {@code count} backends waiting on a lock. */
    private static void awaitLockWaiters(int count) throws Exception {
        long deadline = System.nanoTime() + LOCK_WAIT_TIMEOUT_NANOS;
        while (scalar(
                        "SELECT count(*) FROM pg_stat_activity"
                                + " WHERE datname = current_database() AND wait_event_type = 'Lock'",
                        Tuple.tuple(),
                        Long.class)
                < count) {
            if (System.nanoTime() > deadline) {
                fail("no " + count + " command(s) reached the lock wait");
            }
            Thread.sleep(20);
        }
    }

    private static Held hold(String sql, Tuple params) throws Exception {
        SqlConnection connection = await(pool.getConnection());
        Transaction transaction = await(connection.begin());
        try {
            await(connection.preparedQuery(sql).execute(params));
        } catch (Exception e) {
            await(connection.close());
            throw e;
        }
        return new Held(connection, transaction);
    }

    /** A statement held open in its own transaction. Closing without a decision rolls it back. */
    private static final class Held implements AutoCloseable {
        private final SqlConnection connection;
        private final Transaction transaction;
        private boolean settled;

        private Held(SqlConnection connection, Transaction transaction) {
            this.connection = connection;
            this.transaction = transaction;
        }

        void commit() throws Exception {
            settled = true;
            await(transaction.commit());
        }

        void rollback() throws Exception {
            settled = true;
            await(transaction.rollback());
        }

        @Override
        public void close() throws Exception {
            try {
                if (!settled) {
                    await(transaction.rollback());
                }
            } finally {
                await(connection.close());
            }
        }
    }
}
