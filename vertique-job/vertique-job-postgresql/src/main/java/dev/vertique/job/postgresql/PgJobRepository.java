// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.job.postgresql.JobExecutionMapper.COL_ID;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgLockMode;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.LogEntry;
import dev.vertique.job.ProgressSnapshot;
import io.vertx.core.Future;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.EncodeException;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import lombok.extern.slf4j.Slf4j;

/**
 * PostgreSQL-backed implementation of {@link JobRepository}.
 *
 * <p>All SQL operations use the Vert.x reactive PostgreSQL client via the {@link PgSqlRepository}
 * query builder. The {@code progress} JSONB column is serialized as a Vert.x {@link JsonObject},
 * which the pg-client driver handles natively, and {@code payload} as the JSON value the payload
 * serializes to.
 *
 * <p>The {@link #claimNextJob(String, int)} method runs inside a single transaction: it first
 * selects eligible rows with {@code FOR UPDATE SKIP LOCKED}, then immediately updates their state
 * to {@code PROCESSING} and records this node's identifier in {@code locked_by}. This guarantees
 * that no two callers claim the same execution and enables stale-execution attribution.
 *
 * <p>Bind this class through {@link JobPostgresqlModule} so that {@link JobRepository} resolves to
 * this implementation in the Dagger component.
 */
@Slf4j
@Singleton
public class PgJobRepository extends PgSqlRepository implements JobRepository {

    /** How many times a keyed save repeats its insert when the key's holder cannot be read back. */
    private static final int KEYED_SAVE_ATTEMPTS = 3;

    // --- SQL statements ---
    //
    // The statements are built once at construction because every table reference is qualified with
    // the schema mapped for the job instance (when there is one), so the text depends on the
    // configured placement rather than being a compile-time constant.

    private final String sqlInsert;
    private final String sqlSelectAllCols;
    private final String sqlClaimSelect;
    private final String sqlClaimUpdate;
    private final String sqlFindById;
    private final String sqlUpdateState;
    private final String sqlComplete;
    private final String sqlScheduleRetry;
    private final String sqlCompleteClaimed;
    private final String sqlScheduleRetryClaimed;
    private final String sqlHeartbeat;
    private final String sqlFindStale;
    private final String sqlInsertLog;
    private final String sqlTryInsert;
    private final String sqlInsertKeyed;
    private final String sqlFindUnfinishedByKey;
    private final String sqlServerHeartbeat;
    private final String sqlServerHeartbeatWithTimeout;
    private final String sqlFindDeadServers;
    private final String sqlFindByLockedBy;
    private final String sqlPurgeTerminal;

    /** How long one retention batch may run: the server's own shorter limit is kept. */
    private static final long PURGE_STATEMENT_TIMEOUT_MS =
            Duration.ofSeconds(60).toMillis();

    /** Ends a retention transaction its client abandoned between statements, which would keep its row locks. */
    private static final long PURGE_IDLE_TIMEOUT_MS = Duration.ofSeconds(10).toMillis();

    // Transaction-local (is_local = true), so nothing outlives the batch on the pooled connection. LEAST ignores
    // NULL, so an unset (0) server limit yields the new limit and a shorter server limit is kept.
    private static final String SQL_PURGE_LIMITS = """
            SELECT set_config('statement_timeout', LEAST($1::bigint, NULLIF(s.setting::bigint, 0))::text, true),
                   set_config('idle_in_transaction_session_timeout',
                       LEAST($2::bigint, NULLIF(i.setting::bigint, 0))::text, true)
            FROM pg_settings s, pg_settings i
            WHERE s.name = 'statement_timeout' AND i.name = 'idle_in_transaction_session_timeout'
            """;

    // --- Node identity ---

    /**
     * This node's identity, stamped as {@code locked_by} during job claim. The coordinator must
     * heartbeat under the same value for dead-node recovery to find this node's claims.
     */
    private final String nodeId;

    // A standalone queue may run without a coordinator. Once this worker starts heartbeating,
    // a missing marker must suspend its claims until the next successful heartbeat.
    private volatile boolean coordinated;

    /** The schema placement, shared with the {@link PgCronRepository} derived from this repository. */
    private final DbSchemas schemas;

    /** Runs the node recovery and removal transactions, which span heartbeats, cron owners and executions. */
    private final PgCronRepository cron;

    // --- Constructor ---

    /**
     * Creates a new PostgreSQL job repository that stamps the given node identity as
     * {@code locked_by} on the executions it claims and qualifies every table reference with the
     * schema mapped to the {@code job} instance, when {@code schemas} holds one. Without a mapping the
     * table names are not schema-qualified and resolve through the connection's default schema.
     *
     * <p>Pass the value the node's {@link dev.vertique.job.JobCoordinator} heartbeats under (the
     * {@link dev.vertique.job.JobNodeId} binding), so that a surviving node's coordinator finds this
     * node's claims when this node dies. {@link JobPostgresqlModule} does. The mapping is validated
     * here, before any query runs.
     *
     * @param pool          the PostgreSQL connection pool
     * @param exceptionMapper the PostgreSQL failure mapper for exception translation
     * @param schemas       the schema placement shared with the migrations; never {@code null}
     * @param nodeId        this node's identity; must not be {@code null} or blank
     * @throws IllegalArgumentException if the schema mapped for the job instance is not a valid
     *                                  single-segment PostgreSQL schema name, or if {@code nodeId}
     *                                  is {@code null} or blank
     */
    public PgJobRepository(Pool pool, PgDbExceptionMapper exceptionMapper, DbSchemas schemas, String nodeId) {
        super(pool, exceptionMapper);
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be null or blank");
        }
        this.nodeId = nodeId;
        this.schemas = schemas;

        String executions = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_executions");
        String logs = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_logs");
        String jobSchedules = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_schedules");
        String heartbeats = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_server_heartbeats");

        this.sqlInsert = """
                INSERT INTO %s (
                    id, job_id, job_type, handler, queue, state, payload, progress, parameters,
                    metadata, attempt, max_attempts, priority, scheduled_at, locked_by,
                    last_error, error_type, scope_key, idempotency_key, initiated_by, created_at, updated_at
                ) VALUES ($1, $2, $3, $4, $5, $6, $7::jsonb, $8::jsonb, $9::jsonb, $10::jsonb,
                          $11, $12, $13, $14, $15, $16, $17, $18, $19, $20::jsonb, NOW(), NOW())
                RETURNING id
                """.formatted(executions);

        this.sqlSelectAllCols = """
                SELECT id, job_id, job_type, handler, queue, state, payload, progress, parameters,
                       metadata, attempt, max_attempts, priority, scheduled_at, started_at, completed_at,
                       locked_by, last_error, error_type, scope_key, idempotency_key, initiated_by, created_at, updated_at
                FROM %s
                """.formatted(executions);

        this.sqlClaimSelect = sqlSelectAllCols
                + "WHERE queue = $1 AND state = 'ENQUEUED' AND scheduled_at <= NOW() "
                + "ORDER BY priority DESC, scheduled_at ASC "
                + "LIMIT $2";

        this.sqlClaimUpdate = "UPDATE " + executions
                + " SET state = 'PROCESSING', started_at = NOW(), updated_at = NOW(), locked_by = $1 "
                + "WHERE id = ANY($2)";

        this.sqlFindById = sqlSelectAllCols + "WHERE id = $1";

        this.sqlUpdateState =
                "UPDATE " + executions + " SET state = $2, updated_at = NOW() WHERE id = $1 AND state = $3";

        // The WHERE clause validates source/target pairs against the JobState transition model so an
        // invalid transition (e.g. ABANDONED->ABANDONED) matches zero rows and returns empty rather than
        // emitting a spurious duplicate transition. PROCESSING accepts any terminal/abandoned target;
        // ABANDONED accepts only the late-completion / exhaustion targets (SUCCEEDED/FAILED/DEAD_LETTER) —
        // re-enqueue from ABANDONED goes through sqlScheduleRetry, not here.
        this.sqlComplete = "UPDATE " + executions + " SET state = $2, completed_at = NOW(), updated_at = NOW(), "
                + "last_error = $3, error_type = $4, progress = $5::jsonb "
                + "WHERE id = $1 AND ("
                + "(state = 'PROCESSING' AND $2 IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'ABANDONED', 'DEAD_LETTER')) "
                + "OR (state = 'ABANDONED' AND $2 IN ('SUCCEEDED', 'FAILED', 'DEAD_LETTER'))"
                + ") RETURNING *";

        this.sqlScheduleRetry = "UPDATE " + executions + " SET state = 'ENQUEUED', scheduled_at = $2, attempt = $3, "
                + "started_at = NULL, completed_at = NULL, locked_by = NULL, updated_at = NOW() "
                + "WHERE id = $1 AND state IN ('FAILED', 'ABANDONED')";

        // Dead-node recovery variants: the same writes, but only on a row still PROCESSING under the claim
        // recovery read: $6 / $4 is the dead node's identity and $7 / $5 the attempt number read. A row
        // another node has claimed again, or this node re-claimed at a later attempt, matches nothing. Both
        // statements of the retry transaction carry the predicate.
        this.sqlCompleteClaimed = "UPDATE " + executions + " SET state = $2, completed_at = NOW(), updated_at = NOW(), "
                + "last_error = $3, error_type = $4, progress = $5::jsonb "
                + "WHERE id = $1 AND state = 'PROCESSING' AND locked_by = $6 AND attempt = $7 "
                + "AND $2 IN ('SUCCEEDED', 'FAILED', 'CANCELLED', 'ABANDONED', 'DEAD_LETTER') RETURNING *";

        this.sqlScheduleRetryClaimed = "UPDATE " + executions
                + " SET state = 'ENQUEUED', scheduled_at = $2, attempt = $3, "
                + "started_at = NULL, completed_at = NULL, locked_by = NULL, updated_at = NOW() "
                + "WHERE id = $1 AND state IN ('FAILED', 'ABANDONED') AND locked_by = $4 AND attempt = $5";

        // A CRON execution is written only while it is PROCESSING: the periodic progress flush reads its snapshot
        // before the completion commits, and a late flush must not replace the terminal progress the completion
        // stored. Under READ COMMITTED a flush that waited on the completion's row lock re-evaluates this predicate
        // against the committed row and matches nothing. Other job types keep the unconditional write.
        this.sqlHeartbeat = "UPDATE " + executions + " SET updated_at = NOW(), progress = $2::jsonb"
                + " WHERE id = $1 AND (job_type <> 'CRON' OR state = 'PROCESSING')";

        this.sqlFindStale =
                sqlSelectAllCols + "WHERE state = 'PROCESSING' AND updated_at < NOW() - ($1 * interval '1 second')";

        this.sqlInsertLog =
                "INSERT INTO " + logs + " (execution_id, level, message, logged_at) VALUES ($1, $2, $3, $4)";

        this.sqlTryInsert = """
                INSERT INTO %s (
                    id, job_id, job_type, handler, queue, state, payload, progress, parameters,
                    metadata, attempt, max_attempts, priority, scheduled_at, locked_by,
                    last_error, error_type, scope_key, idempotency_key, initiated_by, created_at, updated_at
                ) VALUES ($1, $2, $3, $4, $5, $6, $7::jsonb, $8::jsonb, $9::jsonb, $10::jsonb,
                          $11, $12, $13, $14, $15, $16, $17, $18, $19, $20::jsonb, NOW(), NOW())
                ON CONFLICT (job_id, scheduled_at) WHERE job_type = 'CRON' AND state NOT IN ('DEAD_LETTER', 'CANCELLED')
                DO NOTHING
                RETURNING id
                """.formatted(executions);

        // The conflict target repeats the predicate of idx_job_executions_idempotency_key. DO NOTHING (not DO UPDATE)
        // leaves the existing row untouched, including updated_at, which stale-execution detection reads.
        this.sqlInsertKeyed = """
                INSERT INTO %s (
                    id, job_id, job_type, handler, queue, state, payload, progress, parameters,
                    metadata, attempt, max_attempts, priority, scheduled_at, locked_by,
                    last_error, error_type, scope_key, idempotency_key, initiated_by, created_at, updated_at
                ) VALUES ($1, $2, $3, $4, $5, $6, $7::jsonb, $8::jsonb, $9::jsonb, $10::jsonb,
                          $11, $12, $13, $14, $15, $16, $17, $18, $19, $20::jsonb, NOW(), NOW())
                ON CONFLICT (handler, scope_key, idempotency_key)
                    WHERE idempotency_key IS NOT NULL AND state NOT IN ('SUCCEEDED', 'CANCELLED', 'DEAD_LETTER')
                DO NOTHING
                RETURNING id
                """.formatted(executions);

        this.sqlFindUnfinishedByKey = "SELECT id FROM " + executions
                + " WHERE handler = $1 AND scope_key = $2 AND idempotency_key = $3"
                + " AND state NOT IN ('SUCCEEDED', 'CANCELLED', 'DEAD_LETTER')";

        // The update leaves heartbeat_timeout_ms alone: a write without a timeout must not erase a published one.
        this.sqlServerHeartbeat = "INSERT INTO " + heartbeats + " (server_id, last_heartbeat, started_at) "
                + "VALUES ($1, clock_timestamp(), clock_timestamp()) "
                + "ON CONFLICT (server_id) DO UPDATE SET last_heartbeat = clock_timestamp()";

        this.sqlServerHeartbeatWithTimeout = "INSERT INTO " + heartbeats
                + " (server_id, last_heartbeat, started_at, heartbeat_timeout_ms) "
                + "VALUES ($1, clock_timestamp(), clock_timestamp(), $2) "
                + "ON CONFLICT (server_id) DO UPDATE SET last_heartbeat = clock_timestamp(),"
                + " heartbeat_timeout_ms = EXCLUDED.heartbeat_timeout_ms";

        // A row expires by the timeout its writer published. $1 judges only a row without one.
        this.sqlFindDeadServers = "SELECT server_id FROM " + heartbeats
                + " WHERE last_heartbeat < clock_timestamp()"
                + " - (COALESCE(heartbeat_timeout_ms, $1::bigint) * interval '1 millisecond')";

        this.sqlFindByLockedBy = sqlSelectAllCols + "WHERE locked_by = $1 AND state = 'PROCESSING'";

        // One bounded batch of finished executions older than $1 seconds, oldest first, by the age the partial
        // index idx_job_executions_retention is built on. SUCCEEDED, CANCELLED and DEAD_LETTER have no outgoing
        // transition. FAILED and ABANDONED can be re-enqueued, except on a CRON execution: the cron dispatcher
        // writes both through completeExecution and re-fires on the next tick as a new row, so nothing moves
        // them again. ENQUEUED and PROCESSING are live and never match. A CRON row without a scheduled_at is a
        // manual run: it occupies no tick and ages out like any finished row. A nominal CRON row is kept while
        // its tick is after last_fired_at: a misfire recovery that reads the schedule now could fire that tick,
        // and idx_job_executions_cron_dedup is what stops it from running twice. The rule covers only such fresh
        // recovery snapshots; ticks a FIRE_ALL recovery queued from an earlier read are not protected by it.
        // job_logs rows go with their execution through ON DELETE CASCADE.
        this.sqlPurgeTerminal = "WITH batch AS (SELECT e.id FROM " + executions + " e"
                + " WHERE (e.state IN ('SUCCEEDED', 'CANCELLED', 'DEAD_LETTER')"
                + "        OR (e.job_type = 'CRON' AND e.state IN ('FAILED', 'ABANDONED')))"
                + "   AND COALESCE(e.completed_at, e.updated_at) < NOW() - ($1 * interval '1 second')"
                + "   AND (e.job_type <> 'CRON' OR e.scheduled_at IS NULL OR NOT EXISTS (SELECT 1 FROM "
                + jobSchedules + " s"
                + "        WHERE s.job_id = e.job_id"
                + "          AND (s.last_fired_at IS NULL OR s.last_fired_at < e.scheduled_at)))"
                + " ORDER BY COALESCE(e.completed_at, e.updated_at)"
                + " LIMIT $2"
                + " FOR UPDATE OF e SKIP LOCKED)"
                + " DELETE FROM " + executions + " USING batch WHERE " + executions + ".id = batch.id";

        // Last: it reads the pool, exception mapper and schema placement of this repository.
        this.cron = new PgCronRepository(this);
    }

    /** The same cron store handles worker recovery and the scheduler's ownership operations. */
    PgCronRepository cronRepository() {
        return cron;
    }

    /**
     * Returns the node identity this repository stamps as {@code locked_by} on the executions it
     * claims.
     *
     * @return the node identity
     */
    String nodeId() {
        return nodeId;
    }

    /**
     * Returns the schema placement this repository qualifies its table references with.
     *
     * @return the schema placement
     */
    DbSchemas schemas() {
        return schemas;
    }

    // --- JobRepository ---

    /**
     * {@inheritDoc}
     *
     * <p>The returned {@link UUID} is the database-assigned execution ID from the {@code RETURNING
     * id} clause.
     */
    @Override
    public Future<UUID> save(JobExecution execution) {
        // Tracked EVERY_INSTANCE fires have no owner. Serialize their processing row with idle
        // removal so shutdown cannot leave an invisible orphan if this save answers after stop.
        if (coordinated
                && execution.jobType() == JobType.CRON
                && execution.state() == JobState.PROCESSING
                && nodeId.equals(execution.lockedBy())) {
            return transaction().execute(conn -> cron.holdMembership(conn, nodeId)
                    .compose(held -> held
                            ? save(execution, conn)
                            : Future.failedFuture(new IllegalStateException("Cron worker membership is missing"))));
        }
        if (execution.idempotencyKey() != null) {
            return saveKeyed(execution, null);
        }
        return withInsertParams(execution, params -> this.<UUID>query(sqlInsert)
                .params(params)
                .mapping(row -> row.getUUID(COL_ID))
                .returning());
    }

    /**
     * Persists a new job execution record using the provided {@link SqlClient}, enabling
     * participation in an existing transaction.
     *
     * @param execution the execution to save
     * @param client    the SQL client (connection or transaction) to execute against
     * @return a future of the saved execution ID
     */
    public Future<UUID> save(JobExecution execution, SqlClient client) {
        if (execution.idempotencyKey() != null) {
            return saveKeyed(execution, client);
        }
        return withInsertParams(execution, params -> this.<UUID>query(sqlInsert)
                .on(client)
                .params(params)
                .mapping(row -> row.getUUID(COL_ID))
                .returning());
    }

    /**
     * Stores an execution that holds an idempotency key, or finds the unfinished execution that already holds it.
     *
     * <p>The insert is {@code ON CONFLICT DO NOTHING}, so a held key never raises a unique violation and never
     * aborts the caller's transaction. When the insert stores nothing, a second statement reads the holder. The
     * holder can finish between the two statements, and under a snapshot older than a concurrent commit the
     * holder can be invisible to the read, so a read that finds nothing repeats the insert, at most
     * {@link #KEYED_SAVE_ATTEMPTS} times in all.
     *
     * @param execution the execution to store; its idempotency key is not {@code null}
     * @param client    the client to run on, or {@code null} for the pool
     * @return a future of the stored execution's ID, or of the unfinished holder's ID
     */
    private Future<UUID> saveKeyed(JobExecution execution, SqlClient client) {
        return withInsertParams(execution, params -> insertKeyed(execution, params, client, 1));
    }

    private Future<UUID> insertKeyed(JobExecution execution, Tuple params, SqlClient client, int attempt) {
        var insert = this.<UUID>query(sqlInsertKeyed);
        if (client != null) {
            insert = insert.on(client);
        }
        return insert.params(params)
                .mapping(row -> row.getUUID(COL_ID))
                .returningOptional()
                .compose(stored -> {
                    if (stored.isPresent()) {
                        return Future.succeededFuture(stored.get());
                    }
                    var find = this.<UUID>query(sqlFindUnfinishedByKey);
                    if (client != null) {
                        find = find.on(client);
                    }
                    return find.params(Tuple.of(execution.handler(), execution.scopeKey(), execution.idempotencyKey()))
                            .mapping(row -> row.getUUID(COL_ID))
                            .one()
                            .compose(holder -> {
                                if (holder.isPresent()) {
                                    return Future.succeededFuture(holder.get());
                                }
                                if (attempt >= KEYED_SAVE_ATTEMPTS) {
                                    return Future.<UUID>failedFuture(new IllegalStateException(
                                            "The execution holding the idempotency key could not be read back"));
                                }
                                return insertKeyed(execution, params, client, attempt + 1);
                            });
                });
    }

    /**
     * {@inheritDoc}
     *
     * <p>The claim runs in a single transaction: eligible rows are selected with
     * {@code FOR UPDATE SKIP LOCKED}, then immediately transitioned to {@code PROCESSING}. The
     * {@code locked_by} column is set to this node's {@link #nodeId} (hostname + random suffix)
     * so that stale-job detection can identify which node owns each in-flight execution.
     */
    @Override
    public Future<List<JobExecution>> claimNextJob(String queue, int batchSize) {
        return transaction().execute(conn -> {
            // Step 1: SELECT eligible rows with SKIP LOCKED via framework query builder
            return this.<JobExecution>query(sqlClaimSelect)
                    .on(conn)
                    .params(Tuple.of(queue, batchSize))
                    .mapping(JobExecutionMapper::fromRow)
                    .queryClause(PgLockMode.FOR_UPDATE_SKIP_LOCKED)
                    .list()
                    .compose(claimed -> {
                        // Lock membership only for a nonempty batch. A concurrent cleanup that won
                        // the lock leaves the jobs enqueued until this worker heartbeats again.
                        return coordinated && !claimed.isEmpty()
                                ? cron.holdMembership(conn, nodeId)
                                        .map(held -> held ? claimed : List.<JobExecution>of())
                                : Future.succeededFuture(claimed);
                    })
                    .compose(claimed -> {
                        if (claimed.isEmpty()) {
                            return Future.succeededFuture(claimed);
                        }
                        // Step 2: UPDATE claimed rows to PROCESSING, recording the node owner
                        UUID[] ids = claimed.stream().map(JobExecution::id).toArray(UUID[]::new);
                        Tuple claimTuple = Tuple.tuple();
                        claimTuple.addValue(nodeId);
                        claimTuple.addArrayOfUUID(ids);
                        return this.<Void>query(sqlClaimUpdate)
                                .on(conn)
                                .params(claimTuple)
                                .execute()
                                .map(v -> claimed.stream()
                                        .map(e ->
                                                e.withState(JobState.PROCESSING).withLockedBy(nodeId))
                                        .toList());
                    });
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>A {@code CRON} execution that is no longer {@code PROCESSING} is left as it is, so a progress
     * flush that lost the race with the completion cannot replace the terminal progress; that call still
     * succeeds. Other job types are always written.
     */
    @Override
    public Future<Void> heartbeat(UUID executionId, ProgressSnapshot progress) {
        return this.<Void>query(sqlHeartbeat)
                .params(Tuple.of(executionId, toJsonObject(progress)))
                .execute()
                .mapEmpty();
    }

    /** {@inheritDoc} */
    @Override
    public Future<List<JobExecution>> findStale(Duration heartbeatTimeout) {
        return this.<JobExecution>query(sqlFindStale)
                .params(Tuple.of(heartbeatTimeout.toSeconds()))
                .mapping(JobExecutionMapper::fromRow)
                .list();
    }

    /** {@inheritDoc} */
    @Override
    public Future<Optional<JobExecution>> findById(UUID executionId) {
        return this.<JobExecution>query(sqlFindById)
                .params(Tuple.of(executionId))
                .mapping(JobExecutionMapper::fromRow)
                .one();
    }

    /** {@inheritDoc} */
    @Override
    public Future<Void> updateState(UUID executionId, JobState fromState, JobState toState) {
        return this.<Void>query(sqlUpdateState)
                .params(Tuple.of(executionId, toState.name(), fromState.name()))
                .execute()
                .compose(count -> {
                    if (count == 0) {
                        return Future.failedFuture(new IllegalStateException("State transition failed: execution "
                                + executionId + " was not in state " + fromState));
                    }
                    return Future.succeededFuture();
                });
    }

    /**
     * {@inheritDoc}
     *
     * <p>The {@code RETURNING *} clause allows detection of whether any row was actually
     * transitioned: an empty result set means the execution was already in a terminal state
     * (idempotent no-op), while a non-empty result returns the persisted {@link JobExecution}.
     */
    @Override
    public Future<Optional<JobExecution>> completeExecution(
            UUID executionId, JobState newState, String errorMessage, String errorType, ProgressSnapshot progress) {
        return this.<JobExecution>query(sqlComplete)
                .params(Tuple.of(executionId, newState.name(), errorMessage, errorType, toJsonObject(progress)))
                .mapping(JobExecutionMapper::fromRow)
                .returningOptional();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Uses a statement that also requires {@code state = 'PROCESSING'}, {@code locked_by = lockedBy} and
     * {@code attempt = claimedAttempt}; it matches no row, and returns {@link Optional#empty()}, for an
     * execution that has been claimed again since recovery read it.
     */
    @Override
    public Future<Optional<JobExecution>> completeClaimedExecution(
            UUID executionId,
            String lockedBy,
            int claimedAttempt,
            JobState newState,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress) {
        java.util.Objects.requireNonNull(lockedBy, "lockedBy must not be null");
        return this.<JobExecution>query(sqlCompleteClaimed)
                .params(Tuple.of(
                        executionId,
                        newState.name(),
                        errorMessage,
                        errorType,
                        toJsonObject(progress),
                        lockedBy,
                        claimedAttempt))
                .mapping(JobExecutionMapper::fromRow)
                .returningOptional();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Fails with {@link IllegalStateException} when no row is updated, which happens when the
     * execution is not in a retryable state ({@code FAILED} or {@code ABANDONED}). This surfaces a
     * programming error early rather than silently no-oping.
     */
    @Override
    public Future<Void> scheduleRetry(UUID executionId, Instant nextScheduledAt, int newAttempt) {
        return this.<Void>query(sqlScheduleRetry)
                .params(Tuple.of(executionId, toOffsetDateTime(nextScheduledAt), newAttempt))
                .execute()
                .compose(count -> {
                    if (count == 0) {
                        return Future.failedFuture(new IllegalStateException("Retry scheduling failed: execution "
                                + executionId + " was not in a retryable state (FAILED or ABANDONED)"));
                    }
                    return Future.succeededFuture();
                });
    }

    /**
     * {@inheritDoc}
     *
     * <p>Delegates to {@link #markAndScheduleRetry} with {@link JobState#FAILED} as the recorded mark.
     */
    @Override
    public Future<Optional<JobExecution>> failAndScheduleRetry(
            UUID executionId,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress,
            Instant nextScheduledAt,
            int nextAttempt) {
        return markAndScheduleRetry(
                executionId, null, 0, JobState.FAILED, errorMessage, errorType, progress, nextScheduledAt, nextAttempt);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Delegates to {@link #markAndScheduleRetry} with {@link JobState#ABANDONED} as the recorded mark.
     */
    @Override
    public Future<Optional<JobExecution>> abandonAndScheduleRetry(
            UUID executionId,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress,
            Instant nextScheduledAt,
            int nextAttempt) {
        return markAndScheduleRetry(
                executionId,
                null,
                0,
                JobState.ABANDONED,
                errorMessage,
                errorType,
                progress,
                nextScheduledAt,
                nextAttempt);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Delegates to {@link #markAndScheduleRetry} with {@link JobState#ABANDONED} as the recorded mark and
     * the claim owner and attempt as the fence on both writes.
     */
    @Override
    public Future<Optional<JobExecution>> abandonClaimedAndScheduleRetry(
            UUID executionId,
            String lockedBy,
            int claimedAttempt,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress,
            Instant nextScheduledAt,
            int nextAttempt) {
        return markAndScheduleRetry(
                executionId,
                java.util.Objects.requireNonNull(lockedBy, "lockedBy must not be null"),
                claimedAttempt,
                JobState.ABANDONED,
                errorMessage,
                errorType,
                progress,
                nextScheduledAt,
                nextAttempt);
    }

    /**
     * Atomic "mark then re-enqueue" shared by {@link #failAndScheduleRetry} and
     * {@link #abandonAndScheduleRetry}. Runs the two writes in a single transaction so the row is never
     * left stranded in the intermediate {@code markState}: step 1 records {@code markState} via the
     * {@code sqlComplete} guard ({@code RETURNING *} the snapshot for audit) — valid only from a
     * {@code PROCESSING} row (an already-{@code ABANDONED} row passed to {@code abandonAndScheduleRetry}
     * is rejected by the state-pair guard and yields empty); step 2 re-enqueues the same row
     * ({@code markState} → {@code ENQUEUED}). If step 1 transitioned no row the result is empty; if step 2
     * unexpectedly updates no row the transaction rolls back so neither write persists.
     *
     * @param lockedBy  when not {@code null}, the claim owner both writes are fenced by: the row must still be
     *                  {@code PROCESSING} under it at {@code claimedAttempt}, so an execution claimed again is
     *                  left alone
     * @param claimedAttempt the attempt number the fence also requires; ignored when {@code lockedBy} is
     *                  {@code null}
     * @param markState the durable attempt-outcome mark to record ({@code FAILED} or {@code ABANDONED})
     */
    private Future<Optional<JobExecution>> markAndScheduleRetry(
            UUID executionId,
            String lockedBy,
            int claimedAttempt,
            JobState markState,
            String errorMessage,
            String errorType,
            ProgressSnapshot progress,
            Instant nextScheduledAt,
            int nextAttempt) {
        boolean fenced = lockedBy != null;
        Tuple markParams = Tuple.of(executionId, markState.name(), errorMessage, errorType, toJsonObject(progress));
        Tuple retryParams = Tuple.of(executionId, toOffsetDateTime(nextScheduledAt), nextAttempt);
        if (fenced) {
            markParams.addValue(lockedBy).addValue(claimedAttempt);
            retryParams.addValue(lockedBy).addValue(claimedAttempt);
        }
        return transaction().execute(conn -> this.<JobExecution>query(fenced ? sqlCompleteClaimed : sqlComplete)
                .on(conn)
                .params(markParams)
                .mapping(JobExecutionMapper::fromRow)
                .returningOptional()
                .compose(markSnapshot -> {
                    if (markSnapshot.isEmpty()) {
                        return Future.succeededFuture(Optional.<JobExecution>empty());
                    }
                    return this.<Void>query(fenced ? sqlScheduleRetryClaimed : sqlScheduleRetry)
                            .on(conn)
                            .params(retryParams)
                            .execute()
                            .compose(count -> {
                                if (count == 0) {
                                    return Future.failedFuture(new IllegalStateException(
                                            "markAndScheduleRetry: re-enqueue updated no rows for execution "
                                                    + executionId + " (transaction rolled back)"));
                                }
                                // Return the markState snapshot from step 1 — the committed row is ENQUEUED.
                                return Future.succeededFuture(markSnapshot);
                            });
                }));
    }

    /** {@inheritDoc} */
    @Override
    public Future<Void> saveLogs(UUID executionId, List<LogEntry> entries) {
        if (entries.isEmpty()) {
            return Future.succeededFuture();
        }
        List<Tuple> batch = entries.stream()
                .map(e -> Tuple.of(executionId, e.level(), e.message(), toOffsetDateTime(e.loggedAt())))
                .toList();
        return this.<Void>query(sqlInsertLog).batch(batch).execute().mapEmpty();
    }

    /**
     * Checks that an execution's values can be stored, without reaching the database.
     *
     * @param execution the execution to check
     * @return a completed future, failed with {@link IllegalArgumentException} if a JSONB value cannot be serialized
     */
    Future<Void> checkInsertable(JobExecution execution) {
        return withInsertParams(execution, params -> Future.succeededFuture());
    }

    /**
     * Inserts a nominal cron execution unless its tick is already taken, on the given client, so it commits or
     * rolls back with the caller's transaction.
     *
     * <p>Uses {@code ON CONFLICT (job_id, scheduled_at) WHERE ... DO NOTHING RETURNING id}: the first node to
     * INSERT gets the id, subsequent nodes receive {@link Optional#empty()}.
     *
     * @param execution the nominal cron execution to insert
     * @param client    the pool, or the connection of the caller's transaction
     * @return a future of the inserted execution id, or empty when the tick is already taken
     */
    Future<Optional<UUID>> tryInsert(JobExecution execution, SqlClient client) {
        return withInsertParams(execution, params -> this.<UUID>query(sqlTryInsert)
                .on(client)
                .params(params)
                .mapping(row -> row.getUUID(JobExecutionMapper.COL_ID))
                .returningOptional());
    }

    // --- Node heartbeat ---

    /**
     * {@inheritDoc}
     *
     * <p>Publishes no timeout: a new row has none, and an existing row keeps the one it has.
     */
    @Override
    public Future<Void> serverHeartbeat(String serverId) {
        noteHeartbeat(serverId);
        return this.<Void>query(sqlServerHeartbeat)
                .params(Tuple.of(serverId))
                .execute()
                .mapEmpty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Stores {@code heartbeatTimeout}, in whole milliseconds, with the heartbeat. A value shorter than one
     * millisecond fails the future with {@link IllegalArgumentException}.
     */
    @Override
    public Future<Void> serverHeartbeat(String serverId, Duration heartbeatTimeout) {
        long timeoutMs = heartbeatTimeout.toMillis();
        if (timeoutMs <= 0) {
            return Future.failedFuture(new IllegalArgumentException("heartbeatTimeout must be at least 1 ms"));
        }
        noteHeartbeat(serverId);
        return this.<Void>query(sqlServerHeartbeatWithTimeout)
                .params(Tuple.of(serverId, timeoutMs))
                .execute()
                .mapEmpty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Commits the heartbeat first. A bounded transaction on the same connection then releases
     * finished owners by node, job and execution id and returns the node's remaining tokens. A failed
     * cleanup keeps the heartbeat committed and returns {@link Optional#empty()}.
     */
    @Override
    public Future<Optional<Set<UUID>>> serverHeartbeat(
            String serverId, Duration heartbeatTimeout, Map<UUID, String> finished) {
        long timeoutMs = heartbeatTimeout.toMillis();
        if (timeoutMs <= 0) {
            return Future.failedFuture(new IllegalArgumentException("heartbeatTimeout must be at least 1 ms"));
        }
        // Copied before the connection wait: the caller may change its map meanwhile.
        Map<UUID, String> candidates = Map.copyOf(finished);
        noteHeartbeat(serverId);
        return pool.withConnection(conn -> this.<Void>query(sqlServerHeartbeatWithTimeout)
                        .on(conn)
                        .params(Tuple.of(serverId, timeoutMs))
                        .execute()
                        .compose(marked -> Future.<Void>succeededFuture()
                                .compose(ignored -> cron.releaseFinished(conn, serverId, candidates))
                                .map(Optional::of)
                                .recover(failure -> {
                                    // Only the type: a driver message can quote stored values.
                                    log.warn(
                                            "Cron owner cleanup failed after the heartbeat was recorded ({})",
                                            failure.getClass().getName());
                                    return Future.succeededFuture(Optional.<Set<UUID>>empty());
                                })))
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "job serverHeartbeat")));
    }

    private void noteHeartbeat(String serverId) {
        if (nodeId.equals(serverId)) {
            coordinated = true;
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>A row is judged by the timeout its writer published; {@code heartbeatTimeout} applies only to a row without
     * one.
     */
    @Override
    public Future<List<String>> findDeadServers(Duration heartbeatTimeout) {
        return this.<String>query(sqlFindDeadServers)
                .params(Tuple.of(heartbeatTimeout.toMillis()))
                .mapping(row -> row.getString("server_id"))
                .list();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The heartbeat row is locked {@code FOR UPDATE}, its expiry is rechecked after the lock, and the cron owners
     * and {@code PROCESSING} cron executions of the node change in the same short transaction. Expiry is judged by the
     * timeout the row's writer published; {@code heartbeatTimeout} applies only to a row without one.
     */
    @Override
    public Future<Optional<List<JobExecution>>> recoverCronOwners(
            String serverId, Duration heartbeatTimeout, Predicate<Duration> qualified) {
        return cron.recoverOwners(serverId, heartbeatTimeout, qualified);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Under the row's lock, rechecks that the heartbeat has expired and that no cron owner and no
     * {@code PROCESSING} execution names the server; otherwise the row is kept. Expiry is judged by the timeout the
     * row's writer published; {@code heartbeatTimeout} applies only to a row without one.
     */
    @Override
    public Future<Void> removeServerIfIdle(String serverId, Duration heartbeatTimeout) {
        return cron.removeNode(serverId, Objects.requireNonNull(heartbeatTimeout, "heartbeatTimeout must not be null"));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Under the row's lock, the row is deleted only if no cron owner and no {@code PROCESSING} execution names the
     * server, whatever the heartbeat's age. A kept row expires and is handled by dead-node recovery.
     */
    @Override
    public Future<Void> removeServer(String serverId) {
        return cron.removeNode(serverId, null);
    }

    /** {@inheritDoc} */
    @Override
    public Future<List<JobExecution>> findByLockedBy(String serverId) {
        return this.<JobExecution>query(sqlFindByLockedBy)
                .params(Tuple.of(serverId))
                .mapping(JobExecutionMapper::fromRow)
                .list();
    }

    // --- Retention ---

    /** The batch delete statement, for the plan test. */
    String purgeStatement() {
        return sqlPurgeTerminal;
    }

    /**
     * Deletes one bounded batch of finished executions, together with their logs.
     *
     * <p>Only {@link JobState#SUCCEEDED}, {@link JobState#CANCELLED} and {@link JobState#DEAD_LETTER}
     * executions qualify, plus {@link JobState#FAILED} and {@link JobState#ABANDONED} executions of
     * type {@code CRON}, which are never re-enqueued. A delayed job in any other state can still run
     * or retry and is never deleted. An execution qualifies only once it has been finished for at
     * least {@code retention}: the age is {@code completed_at}, or {@code updated_at} for a state
     * change that did not set it. A {@code CRON} execution is also kept while its fire time is after
     * the schedule's {@code last_fired_at}, because that is the range a misfire recovery reading the
     * schedule afresh can fire, and the row is what keeps such a fire from running twice. This does not
     * cover ticks a {@code FIRE_ALL} recovery already queued from an earlier read. A {@code CRON} execution
     * without a fire time (a manual run) is not held back by that rule. Rows another transaction
     * holds are skipped. The scan follows {@code idx_job_executions_retention}.
     *
     * <p>The batch runs in one transaction whose {@code statement_timeout} is at most 60 seconds and whose
     * {@code idle_in_transaction_session_timeout} is at most 10 seconds, both local to that transaction. A
     * shorter limit the server or connection already sets is kept.
     *
     * <p>The batch limits executions, not their logs: the logs of each deleted execution go with it.
     *
     * @param retention how long an execution must have been finished before it is deleted
     * @param batchSize the most executions to delete in this call
     * @return the number of executions deleted; fewer than {@code batchSize} means no more qualified
     *         that no other transaction held when the batch ran
     */
    public Future<Integer> purgeTerminalExecutions(Duration retention, int batchSize) {
        // Not the query builder: it rejects a base statement that contains FOR UPDATE, and this one locks inside
        // the batch subquery. The transaction carries the local limits and translates a failure itself.
        return transaction().execute("job purgeTerminalExecutions", conn -> conn.preparedQuery(SQL_PURGE_LIMITS)
                .execute(Tuple.of(PURGE_STATEMENT_TIMEOUT_MS, PURGE_IDLE_TIMEOUT_MS))
                .compose(ignored -> conn.preparedQuery(sqlPurgeTerminal)
                        .execute(Tuple.of(retention.toSeconds(), batchSize))
                        .map(rs -> rs.rowCount())));
    }

    // --- Internal helpers ---

    /**
     * Runs an insert with the parameter tuple of {@code execution}, so an execution that cannot be
     * stored fails the returned future instead of throwing past the caller's recovery.
     *
     * @param <T>       the insert's result type
     * @param execution the execution to build parameters for
     * @param insert    the insert to run with the parameters; its future is returned unchanged
     * @return the insert's future, or a future failed with {@link IllegalArgumentException} if a
     *         JSONB value cannot be serialized
     */
    private <T> Future<T> withInsertParams(JobExecution execution, Function<Tuple, Future<T>> insert) {
        Tuple params;
        try {
            params = buildInsertTuple(execution);
        } catch (IllegalArgumentException e) {
            return Future.failedFuture(e);
        }
        return insert.apply(params);
    }

    /**
     * Builds the INSERT parameter tuple from a {@link JobExecution}. Serializes {@code progress} and
     * {@code parameters} to {@link JsonObject} and {@code payload} to its JSON value for JSONB columns.
     *
     * @param execution the execution to build parameters for
     * @return the parameter tuple
     */
    private Tuple buildInsertTuple(JobExecution execution) {
        return Tuple.of(
                execution.id(),
                execution.jobId(),
                execution.jobType().name(),
                execution.handler(),
                execution.queue(),
                execution.state().name(),
                payloadToJsonValue(execution.payload()),
                toJsonObject(execution.progress()),
                toJsonObject(execution.parameters()),
                execution.metadata().toCarrier(),
                execution.attemptNumber(),
                execution.maxAttempts(),
                execution.priority(),
                toOffsetDateTime(execution.scheduledAt()),
                execution.lockedBy(),
                execution.errorMessage(),
                execution.errorType(),
                execution.scopeKey(),
                execution.idempotencyKey(),
                JobAttributionJson.encode(execution.initiatedBy()));
    }

    /**
     * Converts an {@link Instant} to an {@link OffsetDateTime} at UTC for use in TIMESTAMPTZ
     * parameters. The Vert.x pg-client requires {@link OffsetDateTime} for timestamp-with-timezone
     * columns. Returns {@code null} when {@code instant} is {@code null}.
     *
     * @param instant the instant to convert, or {@code null}
     * @return the UTC {@link OffsetDateTime}, or {@code null}
     */
    private static OffsetDateTime toOffsetDateTime(Instant instant) {
        return instant != null ? instant.atOffset(ZoneOffset.UTC) : null;
    }

    /**
     * Converts a job payload to the JSON value the {@code payload} column stores: a
     * {@link JsonObject}, a {@link io.vertx.core.json.JsonArray}, a string, a number or a boolean.
     *
     * <p>The driver reads the column through the same process codec. A value that codec writes but
     * cannot read back, such as a number over its digit limit, would fail every claim of the batch
     * that selects it, so it is rejected here rather than stored.
     *
     * @param payload the payload to convert, or {@code null}
     * @return the JSON value, or {@code null}
     * @throws IllegalArgumentException if the payload cannot be serialized, serializes to JSON
     *                                  {@code null}, or cannot be read back. The message names only
     *                                  the type: Jackson's own message quotes the value, and this
     *                                  one reaches error columns and logs
     */
    private static Object payloadToJsonValue(Object payload) {
        if (payload == null) {
            return null;
        }
        Object value;
        try {
            value = payload instanceof JsonObject ? payload : Json.CODEC.fromValue(payload, Object.class);
            Json.decodeValue(Json.encodeToBuffer(value));
        } catch (IllegalArgumentException | EncodeException | DecodeException e) {
            throw unserializablePayload(payload);
        }
        if (value == null) {
            throw unserializablePayload(payload);
        }
        return value;
    }

    private static IllegalArgumentException unserializablePayload(Object payload) {
        return new IllegalArgumentException(
                "Job payload of type " + payload.getClass().getName() + " does not serialize to a JSON value");
    }

    /** PostgreSQL jsonb rejects NUL even when escaped. A status message must not prevent completion. */
    private static JsonObject toJsonObject(ProgressSnapshot progress) {
        JsonObject json = toJsonObject((Object) progress);
        if (progress != null && progress.status() != null && progress.status().indexOf('\0') >= 0) {
            json.put("status", progress.status().replace("\0", ""));
        }
        return json;
    }

    /**
     * Converts an arbitrary object to a {@link JsonObject} suitable for JSONB columns. Returns
     * {@code null} when {@code value} is {@code null}.
     *
     * <p>If the value is already a {@link JsonObject} it is returned as-is. Otherwise
     * {@link JsonObject#mapFrom(Object)} is used.
     *
     * @param value the value to convert, or {@code null}
     * @return the {@link JsonObject} representation, or {@code null}
     */
    private static JsonObject toJsonObject(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof JsonObject jo) {
            return jo;
        }
        return JsonObject.mapFrom(value);
    }
}
