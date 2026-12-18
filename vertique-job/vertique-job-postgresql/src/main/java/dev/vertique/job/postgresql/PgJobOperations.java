// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.util.UUIDV7;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.IsolationLevel;
import dev.vertique.db.RowMapper;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgLockMode;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.db.query.Condition;
import dev.vertique.job.JobAttribution;
import dev.vertique.job.JobExecutionStateTransitionEvent;
import dev.vertique.job.JobExecutionStateTransitionListener;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.exception.JobOperationConflictException;
import dev.vertique.job.operations.JobCancellation;
import dev.vertique.job.operations.JobConflictReason;
import dev.vertique.job.operations.JobOperations;
import dev.vertique.job.operations.JobRetry;
import dev.vertique.job.operations.JobRetryTarget;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;

/**
 * PostgreSQL-backed {@link JobOperations}: guarded cancellation of a running delayed attempt and
 * linked retry of a dead-lettered delayed execution.
 *
 * <p>Each command is one READ COMMITTED transaction. It locks the execution row by ID, decides on
 * the committed row it gets after any lock wait, and applies its writes on the same connection,
 * guarded by the locked scope, attempt and state. A decision that writes nothing (missing, conflict,
 * refusal, an already recorded result) is returned from the transaction as a value and turned into
 * its public outcome after the transaction has settled.
 *
 * <p>The cancellation event and the cooperative stop signal are attempted only after the commit is
 * confirmed. Neither is durable and neither can fail the command.
 */
@Slf4j
final class PgJobOperations extends PgSqlRepository implements JobOperations {

    private static final String CANCEL = "cancel";
    private static final String RETRY = "retry";

    private static final String CANCEL_ADDRESS_PREFIX = "job.cancel.";
    private static final String CANCEL_SIGNAL = "cancel";

    private final PgDbExceptionMapper failureMapper;
    private final Set<JobRetryTarget> targets;
    private final List<JobExecutionStateTransitionListener> listeners;
    private final Vertx vertx;
    private final @Nullable ContextHolder holder;

    private final String sqlLockForCancel;
    private final String sqlCancel;
    private final String sqlLockForRetry;
    private final String sqlInsertSuccessor;
    private final String sqlLinkSuccessor;

    PgJobOperations(
            Pool pool,
            PgDbExceptionMapper exceptionMapper,
            DbSchemas schemas,
            Set<JobRetryTarget> targets,
            Set<JobExecutionStateTransitionListener> listeners,
            Vertx vertx) {
        this(pool, exceptionMapper, schemas, targets, listeners, vertx, null);
    }

    /**
     * Creates the command service.
     *
     * @param pool            the PostgreSQL connection pool
     * @param exceptionMapper the PostgreSQL failure mapper
     * @param schemas         the schema placement shared with the migrations; never {@code null}
     * @param targets         the handler and queue pairs that may be replayed; snapshotted
     * @param listeners       the listeners notified after a committed cancellation; snapshotted
     * @param vertx           the Vert.x instance whose event bus carries the cancel signal
     * @param holder          the optional source of the command caller
     */
    PgJobOperations(
            Pool pool,
            PgDbExceptionMapper exceptionMapper,
            DbSchemas schemas,
            Set<JobRetryTarget> targets,
            Set<JobExecutionStateTransitionListener> listeners,
            Vertx vertx,
            @Nullable ContextHolder holder) {
        super(pool, exceptionMapper);
        this.failureMapper = exceptionMapper;
        this.targets = Set.copyOf(targets);
        this.listeners = List.copyOf(listeners);
        this.vertx = vertx;
        this.holder = holder;

        String executions = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_executions");

        // The locking reads carry no WHERE of their own: the ID is the only predicate, so a row in an
        // unexpected state or attempt is locked and reported as a conflict rather than as missing.
        this.sqlLockForCancel = "SELECT e.job_type, e.state, e.attempt, e.scope_key FROM " + executions + " e";

        this.sqlCancel = "UPDATE " + executions + " SET state = 'CANCELLED', completed_at = statement_timestamp(),"
                + " updated_at = statement_timestamp(), last_error = 'Cancelled via operator', error_type = NULL,"
                + " cancelled_by = $4::jsonb"
                + " WHERE id = $1 AND scope_key = $2 AND attempt = $3"
                + " AND job_type = 'DELAYED' AND state = 'PROCESSING'"
                + " RETURNING id, job_id, job_type, queue, state, attempt, max_attempts, error_type,"
                + " scheduled_at, created_at, started_at, completed_at, scope_key, metadata::text AS metadata_json";

        // The carrier is measured in the database and withheld when it is over the limit, so an
        // oversized value never reaches the driver.
        String carrierBytes = "octet_length(convert_to(e.metadata::text, 'UTF8'))";
        this.sqlLockForRetry = "SELECT e.job_type, e.state, e.attempt, e.scope_key, e.handler, e.queue,"
                + " e.retry_execution_id, e.idempotency_key IS NOT NULL AS keyed,"
                + " COALESCE(" + carrierBytes + " > " + JobReplayPolicy.MAX_CARRIER_BYTES + ", FALSE)"
                + " AS metadata_oversized,"
                + " CASE WHEN " + carrierBytes + " <= " + JobReplayPolicy.MAX_CARRIER_BYTES
                + " THEN e.metadata::text END AS metadata_json"
                + " FROM " + executions + " e";

        // Input and context are copied inside the database. The conflict target repeats the predicate
        // of the unfinished-key unique index, so only a held key yields no row; any other constraint
        // violation fails the statement.
        this.sqlInsertSuccessor = """
                INSERT INTO %1$s (
                    id, retry_of_execution_id, retry_execution_id,
                    job_id, job_type, handler, queue, priority, max_attempts,
                    scope_key, idempotency_key, payload, parameters, metadata, initiated_by,
                    state, attempt, scheduled_at, created_at, updated_at,
                    started_at, completed_at, locked_by, last_error, error_type, progress
                )
                SELECT $2::uuid, e.id, NULL,
                    e.job_id, e.job_type, e.handler, e.queue, e.priority, e.max_attempts,
                    e.scope_key, e.idempotency_key, e.payload, e.parameters, e.metadata, $5::jsonb,
                    'ENQUEUED', 0, statement_timestamp(), statement_timestamp(), statement_timestamp(),
                    NULL, NULL, NULL, NULL, NULL, NULL
                FROM %1$s e
                WHERE e.id = $1 AND e.scope_key = $3 AND e.attempt = $4
                    AND e.job_type = 'DELAYED' AND e.state = 'DEAD_LETTER' AND e.retry_execution_id IS NULL
                ON CONFLICT (handler, scope_key, idempotency_key)
                    WHERE idempotency_key IS NOT NULL AND state NOT IN ('SUCCEEDED', 'CANCELLED', 'DEAD_LETTER')
                DO NOTHING
                RETURNING id
                """.formatted(executions);

        this.sqlLinkSuccessor = "UPDATE " + executions + " SET retry_execution_id = $2, retried_by = $5::jsonb"
                + " WHERE id = $1 AND scope_key = $3 AND attempt = $4"
                + " AND job_type = 'DELAYED' AND state = 'DEAD_LETTER' AND retry_execution_id IS NULL";
    }

    // --- JobOperations ---

    /** {@inheritDoc} */
    @Override
    public Future<JobCancellation> cancel(UUID executionId, int expectedAttemptNumber) {
        ValidationException invalid = validate(executionId, expectedAttemptNumber);
        if (invalid != null) {
            return Future.failedFuture(invalid);
        }
        JobAttribution caller = JobAttribution.capture(JobAttribution.Kind.CANCEL, holder);
        return inTransaction(CANCEL, conn -> cancelLocked(conn, executionId, expectedAttemptNumber, caller))
                .compose(outcome -> switch (outcome) {
                    case Missing<CancelResult> missing -> Future.failedFuture(new JobExecutionNotFoundException());
                    case Refused<CancelResult> refused ->
                        Future.failedFuture(new JobOperationConflictException(refused.reason()));
                    case Settled<CancelResult> settled -> {
                        CancelResult result = settled.value();
                        if (result.committedRow() != null) {
                            afterCancellationCommitted(executionId, result.committedRow());
                        }
                        yield Future.succeededFuture(result.cancellation());
                    }
                });
    }

    /** {@inheritDoc} */
    @Override
    public Future<JobRetry> retry(UUID executionId, int expectedAttemptNumber) {
        ValidationException invalid = validate(executionId, expectedAttemptNumber);
        if (invalid != null) {
            return Future.failedFuture(invalid);
        }
        JobAttribution caller = JobAttribution.capture(JobAttribution.Kind.RETRY, holder);
        return inTransaction(RETRY, conn -> retryLocked(conn, executionId, expectedAttemptNumber, caller))
                .compose(outcome -> switch (outcome) {
                    case Missing<JobRetry> missing -> Future.failedFuture(new JobExecutionNotFoundException());
                    case Refused<JobRetry> refused ->
                        Future.failedFuture(new JobOperationConflictException(refused.reason()));
                    case Settled<JobRetry> settled -> Future.succeededFuture(settled.value());
                });
    }

    // --- Transactions ---

    private Future<Outcome<CancelResult>> cancelLocked(
            SqlConnection conn, UUID id, int expectedAttempt, JobAttribution caller) {
        return lock(conn, sqlLockForCancel, id, LockedExecution::fromRow).compose(locked -> {
            if (locked.isEmpty()) {
                return done(new Missing<>());
            }
            LockedExecution row = locked.get();
            if (!row.isDelayedAttempt(expectedAttempt)) {
                return done(new Refused<CancelResult>(JobConflictReason.ATTEMPT_CONFLICT));
            }
            return switch (row.state()) {
                case CANCELLED ->
                    done(new Settled<CancelResult>(new CancelResult(
                            new JobCancellation(id, JobState.CANCELLED, expectedAttempt, false), null)));
                case PROCESSING ->
                    this.<Row>query(sqlCancel)
                            .on(conn)
                            .params(Tuple.of(id, row.scopeKey(), expectedAttempt, JobAttributionJson.encode(caller)))
                            .mapping(returned -> returned)
                            .returningOptional()
                            .compose(written -> written.isPresent()
                                    ? done(new Settled<CancelResult>(new CancelResult(
                                            new JobCancellation(id, JobState.CANCELLED, expectedAttempt, true),
                                            written.get())))
                                    : PgJobOperations.<CancelResult>unexpectedZeroRows("cancellation"));
                default -> done(new Refused<CancelResult>(JobConflictReason.ATTEMPT_CONFLICT));
            };
        });
    }

    private Future<Outcome<JobRetry>> retryLocked(
            SqlConnection conn, UUID id, int expectedAttempt, JobAttribution caller) {
        return lock(conn, sqlLockForRetry, id, RetrySource::fromRow).compose(locked -> {
            if (locked.isEmpty()) {
                return done(new Missing<>());
            }
            RetrySource source = locked.get();
            LockedExecution row = source.execution();
            if (!row.isDelayedAttempt(expectedAttempt) || row.state() != JobState.DEAD_LETTER) {
                return done(new Refused<JobRetry>(JobConflictReason.ATTEMPT_CONFLICT));
            }
            // A recorded successor is reported before, and regardless of, the current target set and carrier.
            if (source.successor() != null) {
                return done(new Settled<JobRetry>(new JobRetry(id, source.successor(), false)));
            }
            if (!JobReplayPolicy.eligible(
                    targets,
                    source.handler(),
                    source.queue(),
                    row.scopeKey(),
                    source.metadataJson(),
                    source.metadataOversized())) {
                return done(new Refused<JobRetry>(JobConflictReason.RETRY_UNAVAILABLE));
            }
            UUID successorId = UUIDV7.randomUUID();
            JsonObject attribution = JobAttributionJson.encode(caller);
            return this.<UUID>query(sqlInsertSuccessor)
                    .on(conn)
                    .params(Tuple.of(id, successorId, row.scopeKey(), expectedAttempt, attribution))
                    .mapping(inserted -> inserted.getUUID("id"))
                    .returningOptional()
                    .compose(inserted -> {
                        if (inserted.isEmpty()) {
                            // The source is locked and passed every guard, so only a held key can suppress
                            // the insert, and only for a source that has one.
                            return source.keyed()
                                    ? done(new Refused<JobRetry>(JobConflictReason.KEY_IN_USE))
                                    : PgJobOperations.<JobRetry>unexpectedZeroRows("successor insert");
                        }
                        return this.<Void>query(sqlLinkSuccessor)
                                .on(conn)
                                .params(Tuple.of(id, successorId, row.scopeKey(), expectedAttempt, attribution))
                                .execute()
                                .compose(count -> count == 1
                                        ? done(new Settled<JobRetry>(new JobRetry(id, successorId, true)))
                                        : PgJobOperations.<JobRetry>unexpectedZeroRows("successor link"));
                    });
        });
    }

    private <T> Future<Optional<T>> lock(SqlConnection conn, String sql, UUID id, RowMapper<T> mapper) {
        return this.<T>query(sql)
                .on(conn)
                .where(Condition.eq("e.id", id))
                .queryClause(PgLockMode.FOR_UPDATE)
                .mapping(mapper)
                .one();
    }

    /**
     * Runs one command in a READ COMMITTED transaction, whatever the deployment's default isolation
     * is, and maps a transaction failure to its public type. The returned future succeeds only once
     * the commit is confirmed.
     */
    private <R> Future<Outcome<R>> inTransaction(String operation, Function<SqlConnection, Future<Outcome<R>>> work) {
        long startNanos = System.nanoTime();
        return transaction()
                .isolationLevel(IsolationLevel.READ_COMMITTED)
                .execute("job " + operation, work)
                .onComplete(ar -> log.debug(
                        "Job operation {} finished: outcome={}, durationMs={}",
                        operation,
                        ar.succeeded() ? ar.result().label() : "store-failure",
                        (System.nanoTime() - startNanos) / 1_000_000))
                .recover(t -> Future.failedFuture(JobStoreFailures.translate(failureMapper, t, operation)));
    }

    private static <R> Future<Outcome<R>> done(Outcome<R> outcome) {
        return Future.succeededFuture(outcome);
    }

    /** Fails the transaction, so it rolls back, when a guarded write on a locked row matched nothing. */
    private static <R> Future<Outcome<R>> unexpectedZeroRows(String write) {
        return Future.failedFuture(new IllegalStateException("The " + write + " on a locked execution wrote no row"));
    }

    private static ValidationException validate(UUID executionId, int expectedAttemptNumber) {
        if (executionId == null) {
            return new ValidationException("executionId must not be null");
        }
        if (expectedAttemptNumber < 0) {
            return new ValidationException("expectedAttemptNumber must not be negative");
        }
        return null;
    }

    // --- Post-commit effects ---

    /** Attempts the transition event and the stop signal, each isolated from the other and from the result. */
    private void afterCancellationCommitted(UUID executionId, Row committed) {
        try {
            NotifyingJobRepository.dispatch(listeners, event(committed));
        } catch (Exception e) {
            log.warn(
                    "Cancellation of execution {} committed but its transition event could not be dispatched: {}",
                    executionId,
                    e.getClass().getName());
        }
        try {
            vertx.eventBus().publish(CANCEL_ADDRESS_PREFIX + executionId, CANCEL_SIGNAL);
        } catch (Exception e) {
            log.warn(
                    "Cancellation of execution {} committed but its stop signal could not be published: {}",
                    executionId,
                    e.getClass().getName());
        }
    }

    private static JobExecutionStateTransitionEvent event(Row row) {
        String metadata = row.getString("metadata_json");
        return new JobExecutionStateTransitionEvent(
                row.getUUID("id"),
                row.getString("job_id"),
                JobType.valueOf(row.getString("job_type")),
                row.getString("queue"),
                JobState.valueOf(row.getString("state")),
                row.getInteger("attempt"),
                row.getInteger("max_attempts"),
                row.getString("error_type"),
                instant(row.getOffsetDateTime("scheduled_at")),
                instant(row.getOffsetDateTime("created_at")),
                instant(row.getOffsetDateTime("started_at")),
                instant(row.getOffsetDateTime("completed_at")),
                DurableMetadata.fromCarrier(metadata != null ? new JsonObject(metadata) : null),
                row.getString("scope_key"));
    }

    private static Instant instant(OffsetDateTime value) {
        return value != null ? value.toInstant() : null;
    }

    // --- Locked rows and outcomes ---

    /** The guard columns of a locked execution. */
    private record LockedExecution(String jobType, JobState state, int attempt, String scopeKey) {

        static LockedExecution fromRow(Row row) {
            return new LockedExecution(
                    row.getString("job_type"),
                    JobState.valueOf(row.getString("state")),
                    row.getInteger("attempt"),
                    row.getString("scope_key"));
        }

        boolean isDelayedAttempt(int expectedAttempt) {
            return JobType.DELAYED.name().equals(jobType) && attempt == expectedAttempt;
        }
    }

    /** A locked execution with what replay admission needs. */
    private record RetrySource(
            LockedExecution execution,
            String handler,
            String queue,
            UUID successor,
            boolean keyed,
            boolean metadataOversized,
            String metadataJson) {

        static RetrySource fromRow(Row row) {
            return new RetrySource(
                    LockedExecution.fromRow(row),
                    row.getString("handler"),
                    row.getString("queue"),
                    row.getUUID("retry_execution_id"),
                    row.getBoolean("keyed"),
                    row.getBoolean("metadata_oversized"),
                    row.getString("metadata_json"));
        }
    }

    /** What a cancellation returns; {@code committedRow} is present only when this call changed the row. */
    private record CancelResult(JobCancellation cancellation, Row committedRow) {}

    /** The decision a command's transaction reached. */
    private sealed interface Outcome<R> permits Missing, Refused, Settled {
        String label();
    }

    private record Missing<R>() implements Outcome<R> {
        @Override
        public String label() {
            return "missing";
        }
    }

    private record Refused<R>(JobConflictReason reason) implements Outcome<R> {
        @Override
        public String label() {
            return reason.name();
        }
    }

    private record Settled<R>(R value) implements Outcome<R> {
        @Override
        public String label() {
            return "success";
        }
    }
}
