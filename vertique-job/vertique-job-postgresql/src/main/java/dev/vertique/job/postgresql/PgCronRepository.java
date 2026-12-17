// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.db.query.Condition.eq;
import static dev.vertique.db.query.Condition.in;

import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.db.IsolationLevel;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgLockMode;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobExecution;
import dev.vertique.job.control.CronControlState;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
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
import java.util.function.Function;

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
 */
final class PgCronRepository extends PgSqlRepository implements CronRepository {

    private static final String COLUMNS = "enabled, revision, resumed_at";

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
    private final String sqlSelect;
    private final String sqlPause;
    private final String sqlResume;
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
        this.sqlFindSchedule = "SELECT job_id, cron_expression, handler, target, execution_mode, timezone,"
                + " overlap_policy, tracked, last_fired_at, next_fire_at, " + COLUMNS + " FROM " + table;
        // A new row starts active. An unmanaged row is promoted with the flag it has, and a managed row is not touched.
        this.sqlProvision = "INSERT INTO " + table + " AS s (job_id, cron_expression, handler, target, execution_mode,"
                + " timezone, enabled, overlap_policy, tracked, next_fire_at, revision)"
                + " VALUES ($1, $2, $3, $4, $5, $6, TRUE, $7, $8, $9, 0)"
                + " ON CONFLICT (job_id) DO UPDATE SET revision = 0, updated_at = NOW() WHERE s.revision IS NULL";
        this.sqlSelect = "SELECT " + COLUMNS + " FROM " + table;
        this.sqlPause = "UPDATE " + table + " SET enabled = FALSE, revision = revision + 1, updated_at = NOW()"
                + " WHERE job_id = $1 RETURNING " + COLUMNS;
        // clock_timestamp(), not NOW(): NOW() is the transaction's start, which precedes the wait for the row lock.
        // GREATEST ignores NULL and keeps the boundary from moving backwards.
        this.sqlResume = "UPDATE " + table + " SET enabled = TRUE, revision = revision + 1,"
                + " resumed_at = GREATEST(resumed_at, clock_timestamp()), updated_at = NOW()"
                + " WHERE job_id = $1 RETURNING " + COLUMNS;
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
    public Future<Optional<Schedule>> findSchedule(String jobId) {
        return this.<Schedule>query(sqlFindSchedule)
                .where(eq("job_id", jobId))
                .mapping(PgCronRepository::toSchedule)
                .one();
    }

    @Override
    public Future<Optional<Schedule>> findSchedule(String jobId, Duration timeout) {
        return inTransaction("cron schedule read", timeout, conn -> this.<Schedule>query(sqlFindSchedule)
                .on(conn)
                .where(eq("job_id", jobId))
                .mapping(PgCronRepository::toSchedule)
                .one());
    }

    @Override
    public Future<Optional<UUID>> electTick(JobExecution execution) {
        return executions.tryInsert(execution);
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
        return inTransaction("cron control provision", timeout, conn -> this.<Void>query(sqlProvision)
                .on(conn)
                .batch(batch)
                .execute()
                .compose(ignored -> verifyProvisioning(conn, schedules)));
    }

    // Already managed rows legitimately affect zero rows. Verify the complete selection instead.
    private Future<Void> verifyProvisioning(SqlConnection conn, Collection<CronJobSchedule> schedules) {
        List<String> ids =
                schedules.stream().map(CronJobSchedule::jobId).distinct().toList();
        return this.<Optional<CronControlState>>query(sqlSelect)
                .on(conn)
                .where(in("job_id", ids))
                .mapping(PgCronRepository::toState)
                .list()
                .compose(
                        states -> states.size() == ids.size() && states.stream().allMatch(Optional::isPresent)
                                ? Future.succeededFuture()
                                : Future.failedFuture(
                                        new ConfigurationException("Incomplete managed cron schedule initialization")));
    }

    @Override
    public Future<CronControlState> findControl(String jobId, Duration timeout) {
        return inTransaction("cron control read", timeout, conn -> this.<Optional<CronControlState>>query(sqlSelect)
                .on(conn)
                .where(eq("job_id", jobId))
                .mapping(PgCronRepository::toState)
                .one()
                .compose(PgCronRepository::requireManaged));
    }

    @Override
    public Future<ChangeOutcome> change(String jobId, long expectedRevision, boolean paused, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        return inTransaction(
                "cron control change", timeout, conn -> lock(conn, jobId).compose(state -> {
                    if (state.revision() != expectedRevision) {
                        return Future.<ChangeOutcome>succeededFuture(new ChangeOutcome.Stale());
                    }
                    if (state.paused() == paused) {
                        return Future.<ChangeOutcome>succeededFuture(new ChangeOutcome.Applied(state, false));
                    }
                    if (state.revision() == Long.MAX_VALUE) {
                        return Future.<ChangeOutcome>succeededFuture(new ChangeOutcome.Stale());
                    }
                    return limitWait(conn, deadline)
                            .compose(ignored -> this.<Optional<CronControlState>>query(paused ? sqlPause : sqlResume)
                                    .on(conn)
                                    .params(Tuple.of(jobId))
                                    .mapping(PgCronRepository::toState)
                                    .returning()
                                    .compose(updated -> requireManaged(Optional.of(updated))))
                            .<ChangeOutcome>map(updated -> new ChangeOutcome.Applied(updated, true));
                }));
    }

    @Override
    public Future<Optional<UUID>> admitManagedTick(JobExecution execution, Duration timeout) {
        Instant tick = Objects.requireNonNull(execution.scheduledAt(), "a nominal admission needs a tick");
        long deadline = System.nanoTime() + timeout.toNanos();
        return inTransaction("cron tick admission", timeout, conn -> lock(conn, execution.jobId())
                .compose(state -> {
                    boolean belowBoundary = state.resumedAt() != null && !tick.isAfter(state.resumedAt());
                    if (state.paused() || belowBoundary) {
                        return Future.succeededFuture(Optional.<UUID>empty());
                    }
                    return limitWait(conn, deadline).compose(ignored -> executions.tryInsert(execution, conn));
                }));
    }

    @Override
    public Future<ManualOutcome> admitManual(JobExecution execution, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        return inTransaction("cron manual admission", timeout, conn -> lock(conn, execution.jobId())
                .compose(state -> {
                    if (state.paused()) {
                        return Future.<ManualOutcome>succeededFuture(new ManualOutcome.Paused());
                    }
                    // A keyed save can return another execution's id, and a tick would occupy a nominal slot.
                    if (execution.scheduledAt() != null || execution.idempotencyKey() != null) {
                        return Future.<ManualOutcome>failedFuture(
                                new IllegalArgumentException("A manual execution has no tick or idempotency key"));
                    }
                    return limitWait(conn, deadline)
                            .compose(ignored -> executions.save(execution, conn))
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

    private static Schedule toSchedule(Row row) {
        OffsetDateTime lastFiredAt = row.getOffsetDateTime("last_fired_at");
        OffsetDateTime nextFireAt = row.getOffsetDateTime("next_fire_at");
        String handler = row.getString("handler");
        String target = row.getString("target");
        // For legacy rows written before the target column was added, derive
        // the canonical eventbus: form from the handler address.
        String resolvedTarget = (target != null) ? target : ("eventbus:" + handler);
        return new Schedule(
                new CronJobSchedule(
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
                        nextFireAt != null ? nextFireAt.toInstant() : null),
                toState(row));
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

    private Future<CronControlState> lock(SqlConnection conn, String jobId) {
        return this.<Optional<CronControlState>>query(sqlSelect)
                .on(conn)
                .where(eq("job_id", jobId))
                .mapping(PgCronRepository::toState)
                .queryClause(PgLockMode.FOR_UPDATE)
                .one()
                .compose(PgCronRepository::requireManaged);
    }

    private <T> Future<T> inTransaction(String operation, Duration timeout, Function<SqlConnection, Future<T>> work) {
        long deadline = System.nanoTime() + timeout.toNanos();
        return transaction()
                .isolationLevel(IsolationLevel.READ_COMMITTED)
                .deadline(timeout)
                .execute(operation, conn -> limitWait(conn, deadline).compose(ignored -> work.apply(conn)));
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

    private static Future<CronControlState> requireManaged(Optional<Optional<CronControlState>> row) {
        if (row.isEmpty()) {
            return Future.failedFuture(new IllegalStateException("The cron schedule row is missing"));
        }
        return row.get()
                .map(Future::succeededFuture)
                .orElseGet(() -> Future.failedFuture(new IllegalStateException("The cron schedule is not managed")));
    }

    /** Maps a schedule row to its control state, or to empty when the row is unmanaged. */
    private static Optional<CronControlState> toState(Row row) {
        Long revision = row.getLong("revision");
        if (revision == null) {
            return Optional.empty();
        }
        OffsetDateTime resumedAt = row.getOffsetDateTime("resumed_at");
        return Optional.of(new CronControlState(
                !row.getBoolean("enabled"), revision, resumedAt != null ? resumedAt.toInstant() : null));
    }
}
