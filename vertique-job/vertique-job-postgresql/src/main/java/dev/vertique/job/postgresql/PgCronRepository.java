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
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgLockMode;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobExecution;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
 * heartbeats never touch it. An admission inserts its execution first and reserves the job second, in one transaction,
 * and rolls both back when the job is owned. Unmanaged elections and the owner operations run in the same kind of
 * bounded transaction with {@link #OWNERSHIP_TIMEOUT}.
 */
final class PgCronRepository extends PgSqlRepository implements CronRepository {

    /** Time allowed for the calls that take no timeout: unmanaged election, activation, release and revocation. */
    static final Duration OWNERSHIP_TIMEOUT = Duration.ofSeconds(2);

    private static final String CONTROL_COLUMNS = "enabled, revision, resumed_at";
    private static final String SCHEDULE_COLUMNS = "job_id, cron_expression, handler, target, execution_mode, timezone,"
            + " overlap_policy, tracked, last_fired_at, next_fire_at, " + CONTROL_COLUMNS;

    // LEAST ignores NULL, so an unset (0) server limit yields the remaining time and a shorter limit is kept.
    private static final String SQL_TIMEOUTS = """
            SELECT set_config('lock_timeout', LEAST($1::bigint, NULLIF(l.setting::bigint, 0))::text, true),
                   set_config('statement_timeout', LEAST($1::bigint, NULLIF(s.setting::bigint, 0))::text, true)
            FROM pg_settings l, pg_settings s
            WHERE l.name = 'lock_timeout' AND s.name = 'statement_timeout'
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
        this.sqlUpdateScheduleFireTimes = "UPDATE " + table
                + " SET last_fired_at = GREATEST(COALESCE(last_fired_at, $2), $2), next_fire_at = $3,"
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
        return admitting(
                "cron tick election",
                OWNERSHIP_TIMEOUT,
                TickOutcome.BUSY,
                (conn, deadline, busy) -> elect(conn, deadline, busy, execution));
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
    private Future<TickOutcome> elect(SqlConnection conn, long deadline, AtomicBoolean busy, JobExecution execution) {
        return executions
                .tryInsert(execution, conn)
                .compose(inserted -> inserted.isEmpty()
                        ? Future.succeededFuture(TickOutcome.LOST)
                        : reserve(conn, deadline, busy, execution).map(ignored -> TickOutcome.ELECTED));
    }

    private Future<Void> reserve(SqlConnection conn, long deadline, AtomicBoolean busy, JobExecution execution) {
        return limitWait(conn, deadline)
                .compose(ignored -> conn.preparedQuery(sqlReserve)
                        .execute(Tuple.of(execution.jobId(), execution.id(), execution.lockedBy())))
                .compose(rows -> {
                    if (rows.rowCount() == 1) {
                        return Future.succeededFuture();
                    }
                    // Failing the work is what rolls the inserted execution back.
                    busy.set(true);
                    return Future.failedFuture(new IllegalStateException("The job is owned by another execution"));
                });
    }

    /**
     * Runs one admission. Once {@code work} has found the job owned, the transaction cannot commit, so the call
     * answers {@code whenBusy} whatever the failure was translated to.
     */
    private <T> Future<T> admitting(String operation, Duration timeout, T whenBusy, AdmissionWork<T> work) {
        AtomicBoolean busy = new AtomicBoolean();
        return inTransaction(operation, timeout, (conn, deadline) -> work.run(conn, deadline, busy))
                .recover(failure -> busy.get() ? Future.succeededFuture(whenBusy) : Future.failedFuture(failure));
    }

    @FunctionalInterface
    private interface AdmissionWork<T> {
        Future<T> run(SqlConnection conn, long deadline, AtomicBoolean busy);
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
        return admitting("cron tick admission", timeout, TickOutcome.BUSY, (conn, deadline, busy) -> lock(
                        conn, execution.jobId())
                .compose(state -> {
                    boolean belowBoundary = state.resumedAt() != null && !tick.isAfter(state.resumedAt());
                    if (!state.enabled() || belowBoundary) {
                        return Future.succeededFuture(TickOutcome.REFUSED);
                    }
                    return limitWait(conn, deadline).compose(ignored -> elect(conn, deadline, busy, execution));
                }));
    }

    @Override
    public Future<ManualOutcome> admitManual(JobExecution execution, Duration timeout) {
        ManualOutcome whenBusy = new ManualOutcome.Busy();
        return admitting(
                "cron manual admission", timeout, whenBusy, (conn, deadline, busy) -> lock(conn, execution.jobId())
                        .compose(state -> {
                            if (!state.enabled()) {
                                return Future.<ManualOutcome>succeededFuture(new ManualOutcome.Paused());
                            }
                            // A keyed save can return another execution's id, and a tick would occupy a nominal slot.
                            if (execution.scheduledAt() != null || execution.idempotencyKey() != null) {
                                return Future.<ManualOutcome>failedFuture(new IllegalArgumentException(
                                        "A manual execution has no tick or idempotency key"));
                            }
                            if (execution.lockedBy() == null) {
                                return Future.<ManualOutcome>failedFuture(new IllegalArgumentException(
                                        "A single-instance execution needs lockedBy to identify its owner"));
                            }
                            return limitWait(conn, deadline)
                                    .compose(ignored -> executions.save(execution, conn))
                                    .compose(executionId -> reserve(conn, deadline, busy, execution)
                                            .map(ignored -> executionId))
                                    .compose(executionId -> limitWait(conn, deadline)
                                            .compose(ignored -> this.<Instant>query(SQL_NOW)
                                                    .on(conn)
                                                    .mapping(row -> row.getOffsetDateTime("admitted_at")
                                                            .toInstant())
                                                    .returning())
                                            .<ManualOutcome>map(at -> new ManualOutcome.Admitted(executionId, at)));
                        }));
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
            return Future.failedFuture(new java.util.concurrent.TimeoutException("Cron admission deadline expired"));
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
