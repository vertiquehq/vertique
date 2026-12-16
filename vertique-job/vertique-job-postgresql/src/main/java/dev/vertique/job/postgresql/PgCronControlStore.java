// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.db.query.Condition.eq;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.IsolationLevel;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgLockMode;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.control.CronControlState;
import dev.vertique.job.control.CronControlStore;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>PostgreSQL {@link CronControlStore} over the {@code job_cron_controls} table. It takes its pool, exception
 * mapper, execution inserts and node identity from the {@link PgJobRepository} the worker uses, so admissions and
 * completions cannot target different databases.
 *
 * <p>Every operation runs in one {@code READ COMMITTED} transaction bounded by the caller's timeout, with
 * transaction-local {@code lock_timeout} and {@code statement_timeout} no longer than the remaining time and never
 * longer than a limit the connection already has.
 */
final class PgCronControlStore extends PgSqlRepository implements CronControlStore {

    private static final String COLUMNS =
            "paused, revision, resumed_at, request_id, expected_revision, admitted_revision, execution_id";

    // LEAST ignores NULL, so an unset (0) server limit yields the remaining time and a shorter limit is kept.
    private static final String SQL_TIMEOUTS = """
            SELECT set_config('lock_timeout', LEAST($1::bigint, NULLIF(l.setting::bigint, 0))::text, true),
                   set_config('statement_timeout', LEAST($1::bigint, NULLIF(s.setting::bigint, 0))::text, true)
            FROM pg_settings l, pg_settings s
            WHERE l.name = 'lock_timeout' AND s.name = 'statement_timeout'
            """;

    private final PgJobRepository executions;
    private final JobRepository worker;
    private final String sqlProvision;
    private final String sqlSelect;
    private final String sqlPause;
    private final String sqlResume;
    private final String sqlReceipt;

    /**
     * Creates the store.
     *
     * @param executions the worker's PostgreSQL repository
     * @param worker     the repository binding the scheduler completes and recovers executions through
     * @param schemas    the schema placement the worker's repository was built with
     */
    PgCronControlStore(PgJobRepository executions, JobRepository worker, DbSchemas schemas) {
        super(executions.pool(), (PgDbExceptionMapper) executions.exceptionMapper());
        this.executions = executions;
        this.worker = Objects.requireNonNull(worker, "worker must not be null");
        String table = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_cron_controls");
        this.sqlProvision = "INSERT INTO " + table + " (job_id) VALUES ($1) ON CONFLICT (job_id) DO NOTHING";
        this.sqlSelect = "SELECT " + COLUMNS + " FROM " + table;
        this.sqlPause = "UPDATE " + table + " SET paused = TRUE, revision = revision + 1 WHERE job_id = $1 RETURNING "
                + COLUMNS;
        // clock_timestamp(), not NOW(): NOW() is the transaction's start, which precedes the wait for the row lock.
        // GREATEST ignores NULL and keeps the boundary from moving backwards.
        this.sqlResume = "UPDATE " + table + " SET paused = FALSE, revision = revision + 1,"
                + " resumed_at = GREATEST(resumed_at, clock_timestamp()) WHERE job_id = $1 RETURNING " + COLUMNS;
        this.sqlReceipt = "UPDATE " + table + " SET revision = revision + 1, request_id = $2, expected_revision = $3,"
                + " admitted_revision = revision + 1, execution_id = $4 WHERE job_id = $1"
                + " RETURNING admitted_revision, clock_timestamp() AS admitted_at";
    }

    @Override
    public boolean isBoundTo(JobRepository worker, String nodeId) {
        return this.worker == worker && executions.nodeId().equals(nodeId);
    }

    @Override
    public Future<Void> provision(Collection<String> jobIds, Duration timeout) {
        if (jobIds.isEmpty()) {
            return Future.succeededFuture();
        }
        // Sorted, so nodes provisioning the same rows at the same time take them in one order.
        List<Tuple> batch = jobIds.stream().sorted().map(id -> Tuple.of(id)).toList();
        return inTransaction("cron control provision", timeout, conn -> this.<Void>query(sqlProvision)
                .on(conn)
                .batch(batch)
                .execute()
                .<Void>mapEmpty());
    }

    @Override
    public Future<CronControlState> find(String jobId, Duration timeout) {
        return inTransaction("cron control read", timeout, conn -> this.<CronControlState>query(sqlSelect)
                .on(conn)
                .where(eq("job_id", jobId))
                .mapping(PgCronControlStore::toState)
                .one()
                .compose(PgCronControlStore::requireRow));
    }

    @Override
    public Future<ChangeOutcome> change(String jobId, long expectedRevision, boolean paused, Duration timeout) {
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
                    return this.<CronControlState>query(paused ? sqlPause : sqlResume)
                            .on(conn)
                            .params(Tuple.of(jobId))
                            .mapping(PgCronControlStore::toState)
                            .returning()
                            .<ChangeOutcome>map(updated -> new ChangeOutcome.Applied(updated, true));
                }));
    }

    @Override
    public Future<Optional<UUID>> admitTick(JobExecution execution, Duration timeout) {
        Instant tick = Objects.requireNonNull(execution.scheduledAt(), "a nominal admission needs a tick");
        return inTransaction("cron tick admission", timeout, conn -> lock(conn, execution.jobId())
                .compose(state -> {
                    boolean belowBoundary = state.resumedAt() != null && !tick.isAfter(state.resumedAt());
                    if (state.paused() || belowBoundary) {
                        return Future.succeededFuture(Optional.<UUID>empty());
                    }
                    return executions.tryInsert(execution, conn);
                }));
    }

    @Override
    public Future<ManualOutcome> admitManual(
            JobExecution execution, long expectedRevision, UUID requestId, Duration timeout) {
        String jobId = execution.jobId();
        return inTransaction(
                "cron manual admission", timeout, conn -> lock(conn, jobId).compose(state -> {
                    if (state.matches(expectedRevision, requestId)) {
                        return Future.<ManualOutcome>succeededFuture(new ManualOutcome.Replayed(state.receipt()));
                    }
                    if (state.revision() != expectedRevision || state.revision() == Long.MAX_VALUE) {
                        return Future.<ManualOutcome>succeededFuture(new ManualOutcome.Stale());
                    }
                    if (state.paused()) {
                        return Future.<ManualOutcome>succeededFuture(new ManualOutcome.Paused());
                    }
                    return executions.save(execution, conn).compose(executionId -> this.<ManualOutcome>query(sqlReceipt)
                            .on(conn)
                            .params(Tuple.of(jobId, requestId, expectedRevision, executionId))
                            .mapping(row -> new ManualOutcome.Admitted(
                                    new CronControlState.Receipt(
                                            requestId, expectedRevision, row.getLong("admitted_revision"), executionId),
                                    row.getOffsetDateTime("admitted_at").toInstant()))
                            .returning());
                }));
    }

    private Future<CronControlState> lock(SqlConnection conn, String jobId) {
        return this.<CronControlState>query(sqlSelect)
                .on(conn)
                .where(eq("job_id", jobId))
                .mapping(PgCronControlStore::toState)
                .queryClause(PgLockMode.FOR_UPDATE)
                .one()
                .compose(PgCronControlStore::requireRow);
    }

    private <T> Future<T> inTransaction(String operation, Duration timeout, Function<SqlConnection, Future<T>> work) {
        long startNanos = System.nanoTime();
        return transaction()
                .isolationLevel(IsolationLevel.READ_COMMITTED)
                .deadline(timeout)
                .execute(operation, conn -> {
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    long remainingMs = Math.max(1L, timeout.toMillis() - elapsedMs);
                    return this.<Void>query(SQL_TIMEOUTS)
                            .on(conn)
                            .params(Tuple.of(remainingMs))
                            .execute()
                            .compose(ignored -> work.apply(conn));
                });
    }

    private static Future<CronControlState> requireRow(Optional<CronControlState> row) {
        return row.map(Future::succeededFuture)
                .orElseGet(() -> Future.failedFuture(new IllegalStateException("The cron control row is missing")));
    }

    private static CronControlState toState(Row row) {
        OffsetDateTime resumedAt = row.getOffsetDateTime("resumed_at");
        UUID requestId = row.getUUID("request_id");
        CronControlState.Receipt receipt = requestId == null
                ? null
                : new CronControlState.Receipt(
                        requestId,
                        row.getLong("expected_revision"),
                        row.getLong("admitted_revision"),
                        row.getUUID("execution_id"));
        return new CronControlState(
                row.getBoolean("paused"),
                row.getLong("revision"),
                resumedAt != null ? resumedAt.toInstant() : null,
                receipt);
    }
}
