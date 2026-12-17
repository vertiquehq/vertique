// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.db.query.Condition.eq;
import static dev.vertique.db.query.Condition.in;

import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.db.IsolationLevel;
import dev.vertique.db.exception.PessimisticLockingFailureException;
import dev.vertique.db.exception.QueryTimeoutException;
import dev.vertique.db.exception.TransactionDeadlineExceededException;
import dev.vertique.db.exception.TransientDataAccessException;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgLockMode;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobExecution;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.ConnectionPoolTooBusyException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * PostgreSQL {@link CronRepository} over the {@code job_schedules} table. A row with a non-null {@code revision} is
 * managed, and its {@code enabled} flag is the inverse of the paused state. It takes its pool, exception mapper,
 * schema placement and execution inserts from the {@link PgJobRepository} the worker uses, so admissions and
 * completions cannot target different databases.
 *
 * <p>Every managed control operation, and the timed schedule read, runs in one {@code READ COMMITTED} transaction
 * bounded by the caller's timeout, with transaction-local {@code lock_timeout} and {@code statement_timeout} no longer
 * than the remaining time and never longer than a limit the connection already has. Admissions and changes lock the
 * schedule row first.
 *
 * <p>Single-instance ownership lives in {@code job_cron_owners}, one row per owned job, where a {@code NULL}
 * {@code reserved_until} means running. The table has no foreign key, so execution state changes, retention and
 * heartbeat writes never touch it. An admission locks its node's heartbeat row {@code FOR KEY SHARE}, inserts its
 * execution and reserves the job, in one transaction, and rolls all of it back when the job is owned. A missing
 * heartbeat row, or one older than the timeout its writer published, refuses the admission as not ready before
 * anything is inserted. If the heartbeat expires during insertion or reservation, both writes roll back.
 * Recovering or removing a node locks the same row {@code FOR UPDATE} before it
 * touches owners or executions, so neither interleaves with an admission of that node. Unmanaged elections, the owner
 * operations and node recovery run in the same kind of bounded transaction with {@link #OWNERSHIP_TIMEOUT}.
 */
final class PgCronRepository extends PgSqlRepository implements CronRepository {

    /** Time allowed for the calls that take no timeout: unmanaged election, activation, release and revocation. */
    static final Duration OWNERSHIP_TIMEOUT = Duration.ofSeconds(2);

    private static final String CONTROL_COLUMNS = "enabled, revision, resumed_at";
    private static final String SCHEDULE_COLUMNS = "job_id, cron_expression, handler, target, execution_mode, timezone,"
            + " overlap_policy, tracked, last_fired_at, next_fire_at, " + CONTROL_COLUMNS;

    // LEAST ignores NULL, so an unset (0) server limit yields the new limit and a shorter limit is kept. The idle limit
    // ends a transaction its client abandoned between a statement and the commit, which would otherwise keep its owner
    // rows locked.
    private static final String SQL_TIMEOUTS = """
            SELECT set_config('lock_timeout', LEAST($1::bigint, NULLIF(l.setting::bigint, 0))::text, true),
                   set_config('statement_timeout', LEAST($1::bigint, NULLIF(s.setting::bigint, 0))::text, true),
                   set_config('idle_in_transaction_session_timeout',
                       LEAST(10000, NULLIF(i.setting::bigint, 0))::text, true)
            FROM pg_settings l, pg_settings s, pg_settings i
            WHERE l.name = 'lock_timeout' AND s.name = 'statement_timeout'
                AND i.name = 'idle_in_transaction_session_timeout'
            """;

    private final PgJobRepository executions;
    private final String sqlSaveSchedule;
    private final String sqlUpdateScheduleFireTimes;
    private final String sqlFindSchedule;
    private final String sqlProvision;
    private final String sqlSelectControl;
    private final String sqlPause;
    private final String sqlResume;
    private final String sqlReserve;
    private final String sqlActivate;
    private final String sqlRelease;
    private final String sqlRevoke;
    private final String lockOwnersForRead;
    private final String lockOwnersForCleanup;
    private final String sqlOwnedExecutions;
    private final String sqlReleaseFinished;
    private final String sqlHoldNode;
    private final String sqlHoldFreshNode;
    private final String sqlStillFresh;
    private final String sqlLockNode;
    private final String sqlLockNodeStale;
    private final String sqlDeleteNodeOwners;
    private final String sqlAbandonNodeExecutions;
    private final String sqlDeleteIdleNode;
    private static final String SQL_NOW = "SELECT clock_timestamp() AS admitted_at";

    /**
     * Creates a cron repository.
     *
     * @param executions the worker's PostgreSQL repository
     */
    PgCronRepository(PgJobRepository executions) {
        super(executions.pool(), (PgDbExceptionMapper) executions.exceptionMapper());
        this.executions = executions;
        String table = PgTableNames.qualify(executions.schemas(), JobMigrationsModule.INSTANCE_NAME, "job_schedules");
        this.sqlSaveSchedule = """
                INSERT INTO %s (job_id, cron_expression, handler, target, execution_mode, timezone,
                    enabled, overlap_policy, tracked, next_fire_at, created_at, updated_at)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, NOW(), NOW())
                ON CONFLICT (job_id) DO UPDATE SET
                    cron_expression = $2, handler = $3, target = $4, execution_mode = $5, timezone = $6,
                    enabled = CASE WHEN %1$s.revision IS NULL THEN $7 ELSE %1$s.enabled END,
                    overlap_policy = $8, tracked = $9,
                    next_fire_at = COALESCE($10, %1$s.next_fire_at), updated_at = NOW()
                """.formatted(table);
        // The right-hand sides read the row as it was. A late update for an older fire keeps last_fired_at and takes
        // the later of the two next fire times; GREATEST ignores NULL.
        this.sqlUpdateScheduleFireTimes = "UPDATE " + table
                + " SET last_fired_at = GREATEST(COALESCE(last_fired_at, $2), $2),"
                + " next_fire_at = CASE WHEN last_fired_at > $2 THEN GREATEST(next_fire_at, $3) ELSE $3 END,"
                + " updated_at = NOW() WHERE job_id = $1";
        this.sqlFindSchedule = "SELECT " + SCHEDULE_COLUMNS + " FROM " + table;
        // A new row starts active. An unmanaged row is promoted with the flag it has, and a managed row is not touched.
        this.sqlProvision = "INSERT INTO " + table + " AS s (job_id, cron_expression, handler, target, execution_mode,"
                + " timezone, enabled, overlap_policy, tracked, next_fire_at, revision)"
                + " VALUES ($1, $2, $3, $4, $5, $6, TRUE, $7, $8, $9, 0)"
                + " ON CONFLICT (job_id) DO UPDATE SET revision = 0, updated_at = NOW() WHERE s.revision IS NULL";
        this.sqlSelectControl = "SELECT " + CONTROL_COLUMNS + " FROM " + table;
        this.sqlPause = "UPDATE " + table + " SET enabled = FALSE, revision = revision + 1, updated_at = NOW()"
                + " WHERE job_id = $1 RETURNING " + SCHEDULE_COLUMNS;
        // clock_timestamp(), not NOW(): NOW() is the transaction's start, which precedes the wait for the row lock.
        // GREATEST ignores NULL and keeps the boundary from moving backwards.
        this.sqlResume = "UPDATE " + table + " SET enabled = TRUE, revision = revision + 1,"
                + " resumed_at = GREATEST(resumed_at, clock_timestamp()), updated_at = NOW()"
                + " WHERE job_id = $1 RETURNING " + SCHEDULE_COLUMNS;
        String owners =
                PgTableNames.qualify(executions.schemas(), JobMigrationsModule.INSTANCE_NAME, "job_cron_owners");
        // DO UPDATE locks the existing owner before it evaluates WHERE, so expiry is judged after any lock wait. A
        // running owner has a NULL reserved_until and never matches.
        this.sqlReserve = """
                INSERT INTO %s AS o (job_id, execution_id, node_id, reserved_until)
                VALUES ($1, $2, $3, clock_timestamp() + interval '60 seconds')
                ON CONFLICT (job_id) DO UPDATE SET execution_id = EXCLUDED.execution_id, node_id = EXCLUDED.node_id,
                    reserved_until = clock_timestamp() + interval '60 seconds'
                WHERE o.reserved_until IS NOT NULL AND o.reserved_until <= clock_timestamp()
                """.formatted(owners);
        // The row is locked before the clock is read. An UPDATE that compared reserved_until in its own scan would
        // evaluate it before waiting, and could activate an expired reservation once a locker that changed nothing
        // let go of the row.
        this.sqlActivate = """
                WITH held AS MATERIALIZED (
                    SELECT job_id, execution_id, reserved_until FROM %1$s
                    WHERE job_id = $1 AND execution_id = $2 FOR UPDATE)
                UPDATE %1$s o SET reserved_until = NULL FROM held
                WHERE o.job_id = held.job_id AND o.execution_id = held.execution_id
                    AND held.reserved_until > clock_timestamp()
                """.formatted(owners);
        this.sqlRelease = "DELETE FROM " + owners + " WHERE job_id = $1 AND execution_id = $2";
        this.sqlRevoke = sqlRelease + " AND reserved_until IS NOT NULL";
        this.lockOwnersForRead = "LOCK TABLE " + owners + " IN ACCESS SHARE MODE NOWAIT";
        this.lockOwnersForCleanup = "LOCK TABLE " + owners + " IN ROW EXCLUSIVE MODE NOWAIT";
        this.sqlOwnedExecutions = "SELECT execution_id FROM " + owners + " WHERE node_id = $1";
        // A held row is skipped, never waited for. The outer read shares the statement's snapshot with the delete and
        // so still sees the deleted rows: they are excluded by what the delete returned, and a skipped row stays in.
        this.sqlReleaseFinished = """
                WITH finished AS (
                    SELECT * FROM unnest($2::uuid[], $3::text[]) AS f(execution_id, job_id)),
                held AS MATERIALIZED (
                    SELECT o.job_id, o.execution_id FROM %1$s o
                    JOIN finished f ON o.job_id = f.job_id AND o.execution_id = f.execution_id
                    WHERE o.node_id = $1
                    FOR UPDATE OF o SKIP LOCKED),
                deleted AS (
                    DELETE FROM %1$s o USING held
                    WHERE o.job_id = held.job_id AND o.execution_id = held.execution_id AND o.node_id = $1
                    RETURNING o.execution_id)
                SELECT r.execution_id FROM %1$s r
                WHERE r.node_id = $1
                    AND NOT EXISTS (SELECT 1 FROM deleted d WHERE d.execution_id = r.execution_id)
                """.formatted(owners);
        String heartbeats =
                PgTableNames.qualify(executions.schemas(), JobMigrationsModule.INSTANCE_NAME, "job_server_heartbeats");
        String executionTable =
                PgTableNames.qualify(executions.schemas(), JobMigrationsModule.INSTANCE_NAME, "job_executions");
        // KEY SHARE conflicts with the FOR UPDATE of recovery and removal, and not with a heartbeat write.
        this.sqlHoldNode = "SELECT 1 FROM " + heartbeats + " WHERE server_id = $1 FOR KEY SHARE";
        this.sqlLockNode = "SELECT 1 FROM " + heartbeats + " WHERE server_id = $1 FOR UPDATE";
        // As in activation, the row is locked before the clock is read, so freshness is judged after any lock wait. A
        // legacy registration without a timeout cannot establish freshness for a new cron admission.
        this.sqlHoldFreshNode = """
                WITH held AS MATERIALIZED (
                    SELECT last_heartbeat, heartbeat_timeout_ms FROM %s WHERE server_id = $1 FOR KEY SHARE)
                SELECT 1 FROM held
                WHERE held.last_heartbeat >= clock_timestamp() - (held.heartbeat_timeout_ms * interval '1 millisecond')
                """.formatted(heartbeats);
        // KEY SHARE is still held. A fresh statement sees renewals committed during an insert or owner wait.
        this.sqlStillFresh = "SELECT 1 FROM " + heartbeats + " WHERE server_id = $1 AND "
                + "last_heartbeat >= clock_timestamp() - (heartbeat_timeout_ms * interval '1 millisecond')";
        // The same order for expiry, by the writer's timeout. $2 judges only a row without one.
        this.sqlLockNodeStale = """
                WITH held AS MATERIALIZED (
                    SELECT last_heartbeat, heartbeat_timeout_ms FROM %s WHERE server_id = $1 FOR UPDATE)
                SELECT COALESCE(heartbeat_timeout_ms, $2::bigint) FROM held
                WHERE held.last_heartbeat
                    < clock_timestamp() - (COALESCE(held.heartbeat_timeout_ms, $2::bigint) * interval '1 millisecond')
                """.formatted(heartbeats);
        this.sqlDeleteNodeOwners = "DELETE FROM " + owners + " WHERE node_id = $1";
        this.sqlAbandonNodeExecutions = "UPDATE " + executionTable
                + " SET state = 'ABANDONED', completed_at = NOW(), updated_at = NOW(), last_error = $2, error_type = $3"
                + " WHERE job_type = 'CRON' AND state = 'PROCESSING' AND locked_by = $1 RETURNING *";
        this.sqlDeleteIdleNode = "DELETE FROM " + heartbeats + " WHERE server_id = $1"
                + " AND NOT EXISTS (SELECT 1 FROM " + owners + " WHERE node_id = $1)"
                + " AND NOT EXISTS (SELECT 1 FROM " + executionTable
                + " WHERE locked_by = $1 AND state = 'PROCESSING')";
    }

    /**
     * {@inheritDoc}
     *
     * <p>Uses an UPSERT so that every application restart refreshes the schedule definition from
     * code (annotation + config). The database entry is not the source of truth for schedule
     * configuration. The one exception is a managed row (a non-null {@code revision}), whose
     * {@code enabled} flag holds the operator's pause state: the upsert leaves that flag as stored,
     * and never writes {@code revision} or {@code resumed_at}.
     */
    @Override
    public Future<Void> saveSchedule(CronJobSchedule schedule) {
        return this.<Void>query(sqlSaveSchedule)
                .params(Tuple.of(
                        schedule.jobId(),
                        schedule.cronExpression(),
                        schedule.handler(),
                        schedule.target(),
                        schedule.executionMode(),
                        schedule.timezone(),
                        schedule.enabled(),
                        schedule.overlapPolicy(),
                        schedule.tracked(),
                        toOffsetDateTime(schedule.nextFireAt())))
                .execute()
                .mapEmpty();
    }

    @Override
    public Future<Void> updateScheduleFireTimes(String jobId, Instant lastFiredAt, Instant nextFireAt) {
        return this.<Void>query(sqlUpdateScheduleFireTimes)
                .params(Tuple.of(jobId, toOffsetDateTime(lastFiredAt), toOffsetDateTime(nextFireAt)))
                .execute()
                .mapEmpty();
    }

    @Override
    public Future<Optional<CronJobSchedule>> findSchedule(String jobId) {
        return this.<CronJobSchedule>query(sqlFindSchedule)
                .where(eq("job_id", jobId))
                .mapping(PgCronRepository::toSchedule)
                .one();
    }

    @Override
    public Future<Optional<CronJobSchedule>> findSchedule(String jobId, Duration timeout) {
        return inTransaction(
                "cron schedule read", timeout, (conn, deadline) -> this.<CronJobSchedule>query(sqlFindSchedule)
                        .on(conn)
                        .where(eq("job_id", jobId))
                        .mapping(PgCronRepository::toSchedule)
                        .one());
    }

    @Override
    public Future<TickOutcome> electTick(JobExecution execution) {
        Future<Void> admissible = admissible(execution);
        if (admissible.failed()) {
            return Future.failedFuture(admissible.cause());
        }
        return admittingTick(
                "cron tick election",
                OWNERSHIP_TIMEOUT,
                (conn, deadline, refusal) -> elect(conn, deadline, refusal, execution));
    }

    @Override
    public Future<Boolean> activate(String jobId, UUID executionId) {
        return changeOwner("cron owner activation", sqlActivate, jobId, executionId)
                .map(changed -> changed == 1);
    }

    @Override
    public Future<Void> release(String jobId, UUID executionId) {
        return changeOwner("cron owner release", sqlRelease, jobId, executionId).mapEmpty();
    }

    @Override
    public Future<Void> revoke(String jobId, UUID executionId) {
        return changeOwner("cron owner revocation", sqlRevoke, jobId, executionId)
                .mapEmpty();
    }

    /**
     * Reads this worker's tokens after releasing exact finished matches. The heartbeat already committed
     * on this connection. Bound the second transaction independently so a table lock cannot consume
     * every heartbeat slot. SKIP LOCKED only protects against row locks.
     */
    Future<Set<UUID>> releaseFinished(SqlConnection conn, String node, Map<UUID, String> finished) {
        long deadline = System.nanoTime() + OWNERSHIP_TIMEOUT.toNanos();
        String lock = finished.isEmpty() ? lockOwnersForRead : lockOwnersForCleanup;
        return conn.begin().compose(tx -> limitWait(conn, deadline)
                .compose(ignored -> conn.query(lock).execute())
                .compose(ignored -> readOwners(conn, node, finished))
                .compose(tokens -> tx.commit().map(tokens), failure -> tx.rollback()
                        .compose(ignored -> Future.failedFuture(failure))));
    }

    private Future<Set<UUID>> readOwners(SqlConnection conn, String node, Map<UUID, String> finished) {
        String sql = finished.isEmpty() ? sqlOwnedExecutions : sqlReleaseFinished;
        Tuple params = finished.isEmpty() ? Tuple.of(node) : cleanupParameters(node, finished);
        return conn.preparedQuery(sql).execute(params).map(rows -> {
            Set<UUID> owned = new HashSet<>();
            rows.forEach(row -> owned.add(row.getUUID("execution_id")));
            return Set.copyOf(owned);
        });
    }

    private static Tuple cleanupParameters(String node, Map<UUID, String> finished) {
        UUID[] executionIds = new UUID[finished.size()];
        String[] jobIds = new String[finished.size()];
        int i = 0;
        for (Map.Entry<UUID, String> entry : finished.entrySet()) {
            executionIds[i] = entry.getKey();
            jobIds[i] = entry.getValue();
            i++;
        }
        Tuple params = Tuple.tuple();
        params.addValue(node);
        params.addArrayOfUUID(executionIds);
        params.addArrayOfString(jobIds);
        return params;
    }

    /**
     * Revokes every cron owner of a node whose heartbeat has expired and marks the node's {@code PROCESSING} cron
     * executions {@code ABANDONED}, in one transaction that holds the node's heartbeat row. Owners go by node,
     * whatever state their execution is in and whether or not it still exists. The heartbeat row is left in place.
     *
     * @param serverId         the node identity
     * @param heartbeatTimeout the age beyond which a heartbeat without a published timeout is expired, judged after
     *                         the row is locked; a row with a published timeout is judged by that
     * @return the committed {@code ABANDONED} snapshots of the executions this call changed, possibly none, or empty
     *         when the heartbeat row is missing or has not expired, in which case nothing is changed
     */
    Future<Optional<List<JobExecution>>> recoverOwners(
            String serverId, Duration heartbeatTimeout, Predicate<Duration> qualified) {
        return inTransaction("cron owner recovery", OWNERSHIP_TIMEOUT, (conn, deadline) -> conn.preparedQuery(
                        sqlLockNodeStale)
                .execute(Tuple.of(serverId, heartbeatTimeout.toMillis()))
                .compose(markers -> {
                    if (markers.size() == 0
                            || !qualified.test(
                                    Duration.ofMillis(markers.iterator().next().getLong(0)))) {
                        return Future.succeededFuture(Optional.<List<JobExecution>>empty());
                    }
                    return limitWait(conn, deadline)
                            .compose(ignored ->
                                    conn.preparedQuery(sqlDeleteNodeOwners).execute(Tuple.of(serverId)))
                            .compose(ignored -> limitWait(conn, deadline))
                            .compose(ignored -> conn.preparedQuery(sqlAbandonNodeExecutions)
                                    .execute(Tuple.of(serverId, "Node " + serverId + " crashed", "NodeCrashException")))
                            .map(rows -> {
                                List<JobExecution> changed = new ArrayList<>();
                                rows.forEach(row -> changed.add(JobExecutionMapper.fromRow(row)));
                                return Optional.of(List.copyOf(changed));
                            });
                }));
    }

    /**
     * Deletes a node's heartbeat row unless the node still owns a cron job or has a {@code PROCESSING} execution. The
     * row is locked first, and the check runs in a later statement, so it sees every admission that held the row.
     *
     * @param serverId         the node identity
     * @param heartbeatTimeout the age a heartbeat without a published timeout must have exceeded once locked (a row
     *                         with a published timeout must have exceeded that), or {@code null} to remove it whatever
     *                         its age
     * @return a future completed when the row was deleted or deliberately kept
     */
    Future<Void> removeNode(String serverId, @Nullable Duration heartbeatTimeout) {
        return inTransaction(
                "job server removal", OWNERSHIP_TIMEOUT, (conn, deadline) -> lockNode(conn, serverId, heartbeatTimeout)
                        .compose(locked -> !locked
                                ? Future.<Void>succeededFuture()
                                : limitWait(conn, deadline)
                                        .compose(ignored -> conn.preparedQuery(sqlDeleteIdleNode)
                                                .execute(Tuple.of(serverId)))
                                        .<Void>mapEmpty()));
    }

    // False when the row is missing or, with a timeout, has not expired. Not the query builder, which rejects FOR
    // UPDATE.
    private Future<Boolean> lockNode(SqlConnection conn, String serverId, @Nullable Duration heartbeatTimeout) {
        Future<? extends io.vertx.sqlclient.RowSet<Row>> locked = heartbeatTimeout == null
                ? conn.preparedQuery(sqlLockNode).execute(Tuple.of(serverId))
                : conn.preparedQuery(sqlLockNodeStale).execute(Tuple.of(serverId, heartbeatTimeout.toMillis()));
        return locked.map(rows -> rows.size() == 1);
    }

    /** Protects a coordinated claim or admission against concurrent membership removal until commit. */
    Future<Boolean> holdMembership(SqlConnection conn, String node) {
        return conn.preparedQuery(sqlHoldNode).execute(Tuple.of(node)).map(rows -> rows.size() == 1);
    }

    // Called immediately before the admission's insert. True when the node's heartbeat row is held, to the end of the
    // admission's transaction, and was fresh once held; false when it is missing or has expired. The row is never
    // created here: only the node's own heartbeat does.
    private Future<Boolean> holdFreshNode(SqlConnection conn, long deadline, JobExecution execution) {
        return limitWait(conn, deadline)
                .compose(ignored -> conn.preparedQuery(sqlHoldFreshNode).execute(Tuple.of(execution.lockedBy())))
                .compose(rows -> {
                    boolean ready = rows.size() == 1;
                    return ready ? limitWait(conn, deadline).map(true) : Future.succeededFuture(false);
                });
    }

    // Not the query builder: it rejects a base statement that contains FOR UPDATE, and activation locks in its CTE.
    private Future<Integer> changeOwner(String operation, String sql, String jobId, UUID executionId) {
        return inTransaction(operation, OWNERSHIP_TIMEOUT, (conn, deadline) -> conn.preparedQuery(sql)
                .execute(Tuple.of(jobId, executionId))
                .map(rows -> rows.rowCount()));
    }

    // Checked before a connection is taken, so a candidate that can never be stored reaches no database.
    private Future<Void> admissible(JobExecution execution) {
        return executions
                .checkInsertable(execution)
                .compose(ignored -> execution.lockedBy() != null
                        ? Future.succeededFuture()
                        : Future.failedFuture(new IllegalArgumentException(
                                "A single-instance execution needs lockedBy to identify its owner")));
    }

    // The insert comes first, so a tick that is already taken is LOST even while its winner owns the job.
    private Future<TickOutcome> elect(
            SqlConnection conn, long deadline, AtomicReference<TickOutcome> refusal, JobExecution execution) {
        return holdFreshNode(conn, deadline, execution)
                .compose(ready -> !ready
                        ? Future.succeededFuture(TickOutcome.NOT_READY)
                        : executions
                                .tryInsert(execution, conn)
                                .compose(inserted -> inserted.isEmpty()
                                        ? Future.succeededFuture(TickOutcome.LOST)
                                        : reserve(conn, deadline, refusal, execution)
                                                .map(ignored -> TickOutcome.ELECTED)));
    }

    private enum TickAdmission {
        WAITING,
        STARTED,
        EXPIRED,
        FINISHED
    }

    // Pool acquisition can outlast the caller's timer. Leave a tenth of the budget to report
    // a definite refusal. Once admission starts, only its transaction can establish the outcome.
    private Future<TickOutcome> admittingTick(String operation, Duration timeout, AdmissionWork<TickOutcome> work) {
        var context = Vertx.currentContext();
        if (context == null) {
            return Future.failedFuture(new IllegalStateException("Cron admission requires a Vert.x context"));
        }
        AtomicReference<TickAdmission> phase = new AtomicReference<>(TickAdmission.WAITING);
        Promise<TickOutcome> result = Promise.promise();
        long waitMs = Math.max(1L, timeout.minus(timeout.dividedBy(10)).toMillis());
        // Admission watchdog: prevent a late connection from starting work after a refusal.
        long timer = context.owner().setTimer(waitMs, id -> {
            if (phase.compareAndSet(TickAdmission.WAITING, TickAdmission.EXPIRED)) {
                result.tryComplete(TickOutcome.NOT_READY);
            }
        });
        try {
            admitting(operation, timeout, TickOutcome.BUSY, TickOutcome.NOT_READY, (conn, deadline, refusal) -> {
                        if (!phase.compareAndSet(TickAdmission.WAITING, TickAdmission.STARTED)) {
                            return Future.failedFuture(
                                    new TransactionDeadlineExceededException("Cron pool wait expired"));
                        }
                        return work.run(conn, deadline, refusal);
                    })
                    .onComplete(answer -> {
                        TickAdmission prior = phase.getAndSet(TickAdmission.FINISHED);
                        if (prior == TickAdmission.EXPIRED) {
                            // Only the watchdog may publish this refusal, even across contexts.
                            return;
                        }
                        context.owner().cancelTimer(timer);
                        if (answer.failed()
                                && prior == TickAdmission.WAITING
                                && (answer.cause() instanceof TransientDataAccessException
                                        || answer.cause() instanceof java.util.concurrent.TimeoutException
                                        || answer.cause().getCause() instanceof ConnectionPoolTooBusyException)) {
                            result.tryComplete(TickOutcome.NOT_READY);
                        } else if (answer.failed()) {
                            result.tryFail(answer.cause());
                        } else {
                            result.tryComplete(answer.result());
                        }
                    });
        } catch (RuntimeException failure) {
            context.owner().cancelTimer(timer);
            throw failure;
        }
        return result.future();
    }

    private Future<Void> reserve(
            SqlConnection conn, long deadline, AtomicReference<TickOutcome> refusal, JobExecution execution) {
        return limitWait(conn, deadline)
                .compose(ignored -> conn.preparedQuery(sqlReserve)
                        .execute(Tuple.of(execution.jobId(), execution.id(), execution.lockedBy())))
                .compose(rows -> {
                    if (rows.rowCount() == 0) {
                        refusal.set(TickOutcome.BUSY);
                        return Future.failedFuture(new IllegalStateException("The job is owned by another execution"));
                    }
                    return limitWait(conn, deadline)
                            .compose(ignored ->
                                    conn.preparedQuery(sqlStillFresh).execute(Tuple.of(execution.lockedBy())))
                            .compose(marker -> {
                                if (marker.size() == 1) {
                                    return Future.succeededFuture();
                                }
                                refusal.set(TickOutcome.NOT_READY);
                                return Future.failedFuture(
                                        new IllegalStateException("Heartbeat expired during admission"));
                            });
                });
    }

    /**
     * Both refusal paths fail the transaction work before any commit can be sent. Recover the reason
     * across exception translation. Any other failure, including a lost commit reply, stays a failure.
     */
    private <T> Future<T> admitting(
            String operation, Duration timeout, T whenBusy, T whenNotReady, AdmissionWork<T> work) {
        AtomicReference<TickOutcome> refusal = new AtomicReference<>();
        return inTransaction(operation, timeout, (conn, deadline) -> work.run(conn, deadline, refusal))
                .recover(failure -> refusal.get() == null
                        ? Future.failedFuture(failure)
                        : Future.succeededFuture(refusal.get() == TickOutcome.BUSY ? whenBusy : whenNotReady));
    }

    @FunctionalInterface
    private interface AdmissionWork<T> {
        Future<T> run(SqlConnection conn, long deadline, AtomicReference<TickOutcome> refusal);
    }

    @Override
    public Future<Void> provision(Collection<CronJobSchedule> schedules, Duration timeout) {
        if (schedules.isEmpty()) {
            return Future.succeededFuture();
        }
        // Sorted, so nodes provisioning the same rows at the same time take them in one order.
        List<Tuple> batch = schedules.stream()
                .sorted(Comparator.comparing(CronJobSchedule::jobId))
                .map(PgCronRepository::provisionParams)
                .toList();
        return inTransaction("cron control provision", timeout, (conn, deadline) -> this.<Void>query(sqlProvision)
                .on(conn)
                .batch(batch)
                .execute()
                .compose(ignored -> limitWait(conn, deadline))
                .compose(ignored -> verifyProvisioning(conn, schedules)));
    }

    // Already managed rows legitimately affect zero rows. Verify the complete selection instead.
    private Future<Void> verifyProvisioning(SqlConnection conn, Collection<CronJobSchedule> schedules) {
        List<String> ids =
                schedules.stream().map(CronJobSchedule::jobId).distinct().toList();
        return this.<AdmissionRow>query(sqlSelectControl)
                .on(conn)
                .where(in("job_id", ids))
                .mapping(PgCronRepository::toAdmissionRow)
                .list()
                .compose(
                        states -> states.size() == ids.size() && states.stream().allMatch(AdmissionRow::managed)
                                ? Future.succeededFuture()
                                : Future.failedFuture(
                                        new ConfigurationException("Incomplete managed cron schedule initialization")));
    }

    @Override
    public Future<ChangeOutcome> change(String jobId, long expectedRevision, boolean paused, Duration timeout) {
        return inTransaction("cron control change", timeout, (conn, deadline) -> lockSchedule(conn, jobId)
                .compose(schedule -> {
                    long revision = schedule.revision();
                    if (revision != expectedRevision) {
                        return Future.<ChangeOutcome>succeededFuture(new ChangeOutcome.Stale());
                    }
                    boolean alreadyPaused = !schedule.enabled();
                    if (alreadyPaused == paused) {
                        return Future.<ChangeOutcome>succeededFuture(new ChangeOutcome.Applied(schedule));
                    }
                    if (revision == Long.MAX_VALUE) {
                        return Future.<ChangeOutcome>succeededFuture(new ChangeOutcome.Stale());
                    }
                    return limitWait(conn, deadline)
                            .compose(ignored -> this.<CronJobSchedule>query(paused ? sqlPause : sqlResume)
                                    .on(conn)
                                    .params(Tuple.of(jobId))
                                    .mapping(PgCronRepository::toSchedule)
                                    .returning()
                                    .compose(updated -> requireManagedSchedule(Optional.of(updated))))
                            .<ChangeOutcome>map(ChangeOutcome.Applied::new);
                }));
    }

    @Override
    public Future<TickOutcome> admitManagedTick(JobExecution execution, Duration timeout) {
        Instant tick = Objects.requireNonNull(execution.scheduledAt(), "a nominal admission needs a tick");
        Future<Void> admissible = admissible(execution);
        if (admissible.failed()) {
            return Future.failedFuture(admissible.cause());
        }
        return admittingTick("cron tick admission", timeout, (conn, deadline, refusal) -> lock(conn, execution.jobId())
                .compose(state -> {
                    boolean belowBoundary = state.resumedAt() != null && !tick.isAfter(state.resumedAt());
                    if (!state.enabled() || belowBoundary) {
                        return Future.succeededFuture(TickOutcome.REFUSED);
                    }
                    return limitWait(conn, deadline).compose(ignored -> elect(conn, deadline, refusal, execution));
                }));
    }

    @Override
    public Future<ManualOutcome> admitManual(JobExecution execution, Duration timeout) {
        ManualOutcome whenBusy = new ManualOutcome.Busy();
        return admitting(
                "cron manual admission",
                timeout,
                whenBusy,
                new ManualOutcome.NotReady(),
                (conn, deadline, refusal) -> lock(conn, execution.jobId()).compose(state -> {
                    if (!state.enabled()) {
                        return Future.<ManualOutcome>succeededFuture(new ManualOutcome.Paused());
                    }
                    // A keyed save can return another execution's id, and a tick would occupy a nominal slot.
                    if (execution.scheduledAt() != null || execution.idempotencyKey() != null) {
                        return Future.<ManualOutcome>failedFuture(
                                new IllegalArgumentException("A manual execution has no tick or idempotency key"));
                    }
                    if (execution.lockedBy() == null) {
                        return Future.<ManualOutcome>failedFuture(new IllegalArgumentException(
                                "A single-instance execution needs lockedBy to identify its owner"));
                    }
                    return holdFreshNode(conn, deadline, execution)
                            .compose(ready -> ready
                                    ? insertManual(conn, deadline, refusal, execution)
                                    : Future.<ManualOutcome>succeededFuture(new ManualOutcome.NotReady()));
                }));
    }

    private Future<ManualOutcome> insertManual(
            SqlConnection conn, long deadline, AtomicReference<TickOutcome> refusal, JobExecution execution) {
        return executions
                .save(execution, conn)
                .compose(executionId ->
                        reserve(conn, deadline, refusal, execution).map(ignored -> executionId))
                .compose(executionId -> limitWait(conn, deadline)
                        .compose(ignored -> this.<Instant>query(SQL_NOW)
                                .on(conn)
                                .mapping(row ->
                                        row.getOffsetDateTime("admitted_at").toInstant())
                                .returning())
                        .<ManualOutcome>map(at -> new ManualOutcome.Admitted(executionId, at)));
    }

    private static OffsetDateTime toOffsetDateTime(Instant instant) {
        return instant != null ? instant.atOffset(ZoneOffset.UTC) : null;
    }

    private static CronJobSchedule toSchedule(Row row) {
        OffsetDateTime lastFiredAt = row.getOffsetDateTime("last_fired_at");
        OffsetDateTime nextFireAt = row.getOffsetDateTime("next_fire_at");
        String handler = row.getString("handler");
        String target = row.getString("target");
        // For legacy rows written before the target column was added, derive
        // the canonical eventbus: form from the handler address.
        String resolvedTarget = (target != null) ? target : ("eventbus:" + handler);
        Long revision = row.getLong("revision");
        return new CronJobSchedule(
                row.getString("job_id"),
                row.getString("cron_expression"),
                handler,
                resolvedTarget,
                row.getString("execution_mode"),
                row.getString("timezone"),
                row.getBoolean("enabled"),
                row.getString("overlap_policy"),
                row.getBoolean("tracked"),
                lastFiredAt != null ? lastFiredAt.toInstant() : null,
                nextFireAt != null ? nextFireAt.toInstant() : null,
                revision,
                revision == null ? null : resumeTime(row));
    }

    private static Tuple provisionParams(CronJobSchedule schedule) {
        Instant nextFireAt = schedule.nextFireAt();
        return Tuple.of(
                schedule.jobId(),
                schedule.cronExpression(),
                schedule.handler(),
                schedule.target(),
                schedule.executionMode(),
                schedule.timezone(),
                schedule.overlapPolicy(),
                schedule.tracked(),
                nextFireAt != null ? nextFireAt.atOffset(ZoneOffset.UTC) : null);
    }

    private Future<AdmissionRow> lock(SqlConnection conn, String jobId) {
        return this.<AdmissionRow>query(sqlSelectControl)
                .on(conn)
                .where(eq("job_id", jobId))
                .mapping(PgCronRepository::toAdmissionRow)
                .queryClause(PgLockMode.FOR_UPDATE)
                .one()
                .compose(PgCronRepository::requireManaged);
    }

    // A change returns the schedule it locked when nothing changes, so it locks the full row.
    private Future<CronJobSchedule> lockSchedule(SqlConnection conn, String jobId) {
        return this.<CronJobSchedule>query(sqlFindSchedule)
                .on(conn)
                .where(eq("job_id", jobId))
                .mapping(PgCronRepository::toSchedule)
                .queryClause(PgLockMode.FOR_UPDATE)
                .one()
                .compose(PgCronRepository::requireManagedSchedule);
    }

    // The call's one absolute deadline: it bounds acquisition and every server-side limit set for the work.
    private <T> Future<T> inTransaction(String operation, Duration timeout, TimedWork<T> work) {
        long deadline = System.nanoTime() + timeout.toNanos();
        return transaction()
                .isolationLevel(IsolationLevel.READ_COMMITTED)
                .deadline(timeout)
                .execute(operation, conn -> limitWait(conn, deadline).compose(ignored -> work.run(conn, deadline)))
                .recover(failure -> {
                    // The scheduler classifies timeouts without a dependency on database exceptions.
                    if (failure instanceof QueryTimeoutException
                            || failure instanceof TransactionDeadlineExceededException
                            // These transactions wait for locks and never use NOWAIT.
                            || (failure instanceof PessimisticLockingFailureException lock
                                    && "55P03".equals(lock.sqlState()))) {
                        return Future.failedFuture(
                                new java.util.concurrent.TimeoutException("Cron admission deadline expired")
                                        .initCause(failure));
                    }
                    return Future.failedFuture(failure);
                });
    }

    @FunctionalInterface
    private interface TimedWork<T> {
        Future<T> run(SqlConnection conn, long deadline);
    }

    // PostgreSQL restarts statement_timeout for each statement. A lock already consumed part
    // of our budget, so shorten both limits before waiting on a different resource.
    private Future<Void> limitWait(SqlConnection conn, long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return Future.failedFuture(new TransactionDeadlineExceededException("Cron admission deadline expired"));
        }
        long remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining));
        return this.<Void>query(SQL_TIMEOUTS)
                .on(conn)
                .params(Tuple.of(remainingMs))
                .execute()
                .mapEmpty();
    }

    private static Future<AdmissionRow> requireManaged(Optional<AdmissionRow> row) {
        if (row.isEmpty()) {
            return Future.failedFuture(missingRow());
        }
        return row.get().managed() ? Future.succeededFuture(row.get()) : Future.failedFuture(unmanagedRow());
    }

    private static Future<CronJobSchedule> requireManagedSchedule(Optional<CronJobSchedule> row) {
        if (row.isEmpty()) {
            return Future.failedFuture(missingRow());
        }
        return row.get().managed() ? Future.succeededFuture(row.get()) : Future.failedFuture(unmanagedRow());
    }

    private static IllegalStateException missingRow() {
        return new IllegalStateException("The cron schedule row is missing");
    }

    private static IllegalStateException unmanagedRow() {
        return new IllegalStateException("The cron schedule is not managed");
    }

    private static @Nullable Instant resumeTime(Row row) {
        OffsetDateTime resumedAt = row.getOffsetDateTime("resumed_at");
        return resumedAt != null ? resumedAt.toInstant() : null;
    }

    private static AdmissionRow toAdmissionRow(Row row) {
        return new AdmissionRow(row.getLong("revision") != null, row.getBoolean("enabled"), resumeTime(row));
    }

    // Admission needs only the gate and resume boundary. Keep definitions and history off the tick path.
    private record AdmissionRow(
            boolean managed, boolean enabled, @Nullable Instant resumedAt) {}
}
