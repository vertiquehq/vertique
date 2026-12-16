// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.db.query.Condition.eq;
import static dev.vertique.db.query.Condition.in;

import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.IsolationLevel;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgLockMode;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.control.CronControlState;
import dev.vertique.job.control.CronControlStore;
import dev.vertique.job.postgresql.CronTriggerBridge.Claim;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import jakarta.annotation.Nullable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>PostgreSQL {@link CronControlStore} over the {@code job_schedules} table. A row with a non-null {@code revision}
 * is managed, and its {@code enabled} flag is the inverse of the paused state. It takes its pool, exception mapper,
 * execution inserts and node identity from the {@link PgJobRepository} the worker uses, so admissions and completions
 * cannot target different databases. Manual admission additionally needs a {@link CronTriggerBridge}; without one the
 * store supports pause and resume only.
 *
 * <p>Every operation runs in one {@code READ COMMITTED} transaction bounded by the caller's timeout, with
 * transaction-local {@code lock_timeout} and {@code statement_timeout} no longer than the remaining time and never
 * longer than a limit the connection already has. Admissions and changes lock the schedule row first.
 */
final class PgCronControlStore extends PgSqlRepository implements CronControlStore {

    private static final String COLUMNS = "enabled, revision, resumed_at";

    // LEAST ignores NULL, so an unset (0) server limit yields the remaining time and a shorter limit is kept.
    private static final String SQL_TIMEOUTS = """
            SELECT set_config('lock_timeout', LEAST($1::bigint, NULLIF(l.setting::bigint, 0))::text, true),
                   set_config('statement_timeout', LEAST($1::bigint, NULLIF(s.setting::bigint, 0))::text, true)
            FROM pg_settings l, pg_settings s
            WHERE l.name = 'lock_timeout' AND s.name = 'statement_timeout'
            """;

    private final PgJobRepository executions;
    private final JobRepository worker;
    private final @Nullable CronTriggerBridge trigger;
    private final String sqlProvision;
    private final String sqlSelect;
    private final String sqlPause;
    private final String sqlResume;
    private final String sqlAdvance;

    /**
     * Creates a store without manual-trigger support.
     *
     * @param executions the worker's PostgreSQL repository
     * @param worker     the repository binding the scheduler completes and recovers executions through
     * @param schemas    the schema placement the worker's repository was built with
     */
    PgCronControlStore(PgJobRepository executions, JobRepository worker, DbSchemas schemas) {
        this(executions, worker, schemas, null);
    }

    /**
     * Creates a store.
     *
     * @param executions the worker's PostgreSQL repository
     * @param worker     the repository binding the scheduler completes and recovers executions through
     * @param schemas    the schema placement the worker's repository was built with
     * @param trigger    the manual-trigger support, or {@code null} for a store that only pauses and resumes
     */
    PgCronControlStore(
            PgJobRepository executions, JobRepository worker, DbSchemas schemas, @Nullable CronTriggerBridge trigger) {
        super(executions.pool(), (PgDbExceptionMapper) executions.exceptionMapper());
        this.executions = executions;
        this.worker = Objects.requireNonNull(worker, "worker must not be null");
        this.trigger = trigger;
        String table = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_schedules");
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
        this.sqlAdvance = "UPDATE " + table + " SET revision = revision + 1, updated_at = NOW() WHERE job_id = $1"
                + " RETURNING clock_timestamp() AS admitted_at";
    }

    @Override
    public boolean isBoundTo(JobRepository worker, String nodeId) {
        return this.worker == worker && executions.nodeId().equals(nodeId);
    }

    @Override
    public Future<Void> provision(Collection<CronJobSchedule> schedules, boolean requireTrigger, Duration timeout) {
        CronTriggerBridge bridge = trigger;
        if (requireTrigger && bridge == null) {
            return Future.failedFuture(new ConfigurationException(
                    "Manual cron triggers require CronTriggerPostgresqlModule in the component"));
        }
        if (schedules.isEmpty() && !requireTrigger) {
            return Future.succeededFuture();
        }
        // Sorted, so nodes provisioning the same rows at the same time take them in one order.
        List<Tuple> batch = schedules.stream()
                .sorted(Comparator.comparing(CronJobSchedule::jobId))
                .map(PgCronControlStore::provisionParams)
                .toList();
        return inTransaction("cron control provision", timeout, conn -> {
            Future<Void> provisioned = batch.isEmpty()
                    ? Future.succeededFuture()
                    : this.<Void>query(sqlProvision)
                            .on(conn)
                            .batch(batch)
                            .execute()
                            .compose(ignored -> verifyProvisioning(conn, schedules));
            return requireTrigger ? provisioned.compose(ignored -> bridge.verifyAccess(conn)) : provisioned;
        });
    }

    // Already managed rows legitimately affect zero rows. Verify the complete selection instead.
    private Future<Void> verifyProvisioning(SqlConnection conn, Collection<CronJobSchedule> schedules) {
        List<String> ids =
                schedules.stream().map(CronJobSchedule::jobId).distinct().toList();
        return this.<Optional<CronControlState>>query(sqlSelect)
                .on(conn)
                .where(in("job_id", ids))
                .mapping(PgCronControlStore::toState)
                .list()
                .compose(
                        states -> states.size() == ids.size() && states.stream().allMatch(Optional::isPresent)
                                ? Future.succeededFuture()
                                : Future.failedFuture(
                                        new ConfigurationException("Incomplete managed cron schedule initialization")));
    }

    @Override
    public Future<CronControlState> find(String jobId, Duration timeout) {
        return inTransaction("cron control read", timeout, conn -> this.<Optional<CronControlState>>query(sqlSelect)
                .on(conn)
                .where(eq("job_id", jobId))
                .mapping(PgCronControlStore::toState)
                .one()
                .compose(PgCronControlStore::requireManaged));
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
                                    .mapping(PgCronControlStore::toState)
                                    .returning()
                                    .compose(updated -> requireManaged(Optional.of(updated))))
                            .<ChangeOutcome>map(updated -> new ChangeOutcome.Applied(updated, true));
                }));
    }

    @Override
    public Future<Optional<UUID>> admitTick(JobExecution execution, Duration timeout) {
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
    public Future<ManualOutcome> admitManual(
            String jobId, @Nullable JobExecution execution, long expectedRevision, UUID requestId, Duration timeout) {
        CronTriggerBridge bridge = trigger;
        if (bridge == null) {
            return Future.failedFuture(new IllegalStateException("Manual cron triggers are not installed"));
        }
        if (execution != null
                && (!jobId.equals(execution.jobId())
                        || execution.scheduledAt() != null
                        || execution.idempotencyKey() != null)) {
            return Future.failedFuture(new IllegalArgumentException(
                    "A manual execution belongs to the admitted job and has no tick or idempotency key"));
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        String messageId = messageId(jobId, expectedRevision, requestId);
        // Held outside the transaction: the transaction translates the failure that rolls a refused claim back.
        AtomicReference<ManualOutcome> refusal = new AtomicReference<>();
        AtomicReference<Instant> admittedAt = new AtomicReference<>();
        return this.<ManualOutcome>inTransaction("cron manual admission", timeout, conn -> lock(conn, jobId)
                        .compose(state -> limitWait(conn, deadline)
                                .compose(ignored -> bridge.processOnce(
                                        messageId,
                                        conn,
                                        () -> admitFresh(
                                                conn,
                                                jobId,
                                                execution,
                                                expectedRevision,
                                                state,
                                                refusal,
                                                admittedAt,
                                                deadline)))
                                .compose(claim -> outcome(claim, state, expectedRevision, requestId, admittedAt))))
                .recover(failure -> {
                    ManualOutcome refused = refusal.get();
                    return refused != null ? Future.succeededFuture(refused) : Future.failedFuture(failure);
                });
    }

    /**
     * Runs on a new claim, under the schedule row lock. A refusal is recorded and fails the returned future, so the
     * transaction rolls the claim back.
     */
    private Future<UUID> admitFresh(
            SqlConnection conn,
            String jobId,
            @Nullable JobExecution execution,
            long expectedRevision,
            CronControlState state,
            AtomicReference<ManualOutcome> refusal,
            AtomicReference<Instant> admittedAt,
            long deadline) {
        if (state.revision() != expectedRevision || state.revision() == Long.MAX_VALUE) {
            return refuse(refusal, new ManualOutcome.Stale());
        }
        if (state.paused()) {
            return refuse(refusal, new ManualOutcome.Paused());
        }
        if (execution == null) {
            return refuse(refusal, new ManualOutcome.Refused());
        }
        return limitWait(conn, deadline)
                .compose(ignored -> executions.save(execution, conn))
                .compose(executionId -> limitWait(conn, deadline)
                        .compose(ignored -> this.<Instant>query(sqlAdvance)
                                .on(conn)
                                .params(Tuple.of(jobId))
                                .mapping(row ->
                                        row.getOffsetDateTime("admitted_at").toInstant())
                                .returning())
                        .compose(at -> {
                            admittedAt.set(at);
                            // The Inbox service writes its reference after this callback completes.
                            return limitWait(conn, deadline).map(executionId);
                        }));
    }

    private static Future<UUID> refuse(AtomicReference<ManualOutcome> refusal, ManualOutcome outcome) {
        refusal.set(outcome);
        return Future.failedFuture(new IllegalStateException("The cron manual admission was refused"));
    }

    /** Maps a claim to its outcome before the commit, so an unusable claim fails the transaction. */
    private static Future<ManualOutcome> outcome(
            Claim claim,
            CronControlState state,
            long expectedRevision,
            UUID requestId,
            AtomicReference<Instant> admittedAt) {
        return switch (claim) {
            case Claim.Created created -> {
                Instant at = admittedAt.get();
                yield at == null
                        ? Future.failedFuture(new IllegalStateException("The cron manual admission did not complete"))
                        : Future.succeededFuture(new ManualOutcome.Admitted(
                                receipt(requestId, expectedRevision, created.executionId()), at));
            }
            case Claim.Recorded recorded -> {
                UUID executionId = canonicalUuid(recorded.resultId());
                // The admission advanced the revision past the one it named, so anything else cannot be its record.
                yield executionId == null || expectedRevision >= state.revision()
                        ? Future.failedFuture(new IllegalStateException("The recorded cron admission is not usable"))
                        : Future.succeededFuture(
                                new ManualOutcome.Replayed(receipt(requestId, expectedRevision, executionId)));
            }
        };
    }

    private static CronControlState.Receipt receipt(UUID requestId, long expectedRevision, UUID executionId) {
        return new CronControlState.Receipt(requestId, expectedRevision, expectedRevision + 1, executionId);
    }

    /** Returns the UUID whose canonical lowercase text is exactly {@code value}, or {@code null}. */
    private static @Nullable UUID canonicalUuid(@Nullable String value) {
        if (value == null) {
            return null;
        }
        try {
            UUID parsed = UUID.fromString(value);
            return parsed.toString().equals(value) ? parsed : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Returns the command key: the lowercase hex SHA-256 of the job id's UTF-8 bytes, a slash, the decimal expected
     * revision, a slash and the lowercase request UUID. Only the job id is hashed.
     */
    private static String messageId(String jobId, long expectedRevision, UUID requestId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(jobId.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest) + '/' + expectedRevision + '/' + requestId;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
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
                .mapping(PgCronControlStore::toState)
                .queryClause(PgLockMode.FOR_UPDATE)
                .one()
                .compose(PgCronControlStore::requireManaged);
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
