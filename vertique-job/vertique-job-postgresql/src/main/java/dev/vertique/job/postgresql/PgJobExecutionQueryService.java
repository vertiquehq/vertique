// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.db.query.Condition.and;
import static dev.vertique.db.query.Condition.eq;
import static dev.vertique.db.query.Condition.eqIfPresent;
import static dev.vertique.db.query.Condition.gteIfPresent;
import static dev.vertique.db.query.Condition.in;
import static dev.vertique.db.query.Condition.inIfPresent;
import static dev.vertique.db.query.Condition.ltIfPresent;
import static dev.vertique.db.query.Condition.omit;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.pagination.Page;
import dev.vertique.core.pagination.PageRequest;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.db.query.Condition;
import dev.vertique.db.query.OrderKey;
import dev.vertique.db.query.PageCursor;
import dev.vertique.db.query.PagedResult;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.exception.JobPayloadTooLargeException;
import dev.vertique.job.operations.JobRetryTarget;
import dev.vertique.job.query.JobDiagnostics;
import dev.vertique.job.query.JobExecutionDetail;
import dev.vertique.job.query.JobExecutionFilter;
import dev.vertique.job.query.JobExecutionQueryService;
import dev.vertique.job.query.JobExecutionSort;
import dev.vertique.job.query.JobExecutionStats;
import dev.vertique.job.query.JobExecutionSummary;
import dev.vertique.job.query.JobInput;
import dev.vertique.job.query.JobLogItem;
import dev.vertique.job.query.JobLogLevel;
import dev.vertique.job.query.JobProgressCounts;
import dev.vertique.job.query.JobScheduleFilter;
import dev.vertique.job.query.JobScheduleSummary;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * PostgreSQL implementation of {@link JobExecutionQueryService}.
 *
 * <p>Table placement is fixed at construction, using the same schema mapping as {@link PgJobRepository}. Every read
 * selects only the columns its result needs, applies its filter before paging or counting, and bounds application
 * content in the statement itself, so text over a limit is never transferred.
 *
 * <p>Failures leave this class as the semantic exceptions documented on {@link JobExecutionQueryService}.
 */
final class PgJobExecutionQueryService extends PgSqlRepository implements JobExecutionQueryService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final String INVALID_CURSOR = "page cursor does not belong to this listing";
    private static final int MAX_DIAGNOSTIC_CODE_POINTS = 4_096;
    private static final int MAX_LOG_CODE_POINTS = 8_192;
    private static final int MAX_INPUT_BYTES = 1_048_576;
    private static final Duration MAX_STATS_WINDOW = Duration.ofHours(24);

    /**
     * Caps the current transaction's statement timeout at two seconds. A shorter positive timeout already in effect
     * is kept, and the setting ends with the transaction.
     */
    private static final String SQL_STATS_TIMEOUT = "SELECT set_config('statement_timeout',"
            + " LEAST(NULLIF(setting::bigint, 0), 2000)::text, true)"
            + " FROM pg_settings WHERE name = 'statement_timeout'";

    private static final String SUMMARY_COLUMNS = "e.id, e.scope_key, e.job_id, e.job_type, e.handler, e.queue,"
            + " e.state, e.attempt, e.max_attempts, e.priority, e.created_at, e.scheduled_at, e.started_at,"
            + " e.completed_at, e.error_type";

    private final PgDbExceptionMapper failureMapper;
    private final Set<JobRetryTarget> retryTargets;

    private final String sqlList;
    private final String sqlStats;
    private final String sqlScopeKey;
    private final String sqlDetail;
    private final String sqlDiagnostics;
    private final String sqlInput;
    private final String sqlLogs;
    private final String sqlSchedules;

    /**
     * Creates the service, qualifying every table reference with the schema mapped to the {@code job} instance when
     * {@code schemas} holds one.
     *
     * @param pool            the PostgreSQL connection pool
     * @param exceptionMapper the PostgreSQL failure mapper for exception translation
     * @param schemas         the schema placement shared with the migrations
     * @param retryTargets    the targets whose dead letters may be retried, used for
     *                        {@link JobExecutionDetail#retryEligible()}; copied at construction
     * @throws IllegalArgumentException if the schema mapped for the job instance is not a valid single-segment
     *                                  PostgreSQL identifier
     */
    PgJobExecutionQueryService(
            Pool pool, PgDbExceptionMapper exceptionMapper, DbSchemas schemas, Set<JobRetryTarget> retryTargets) {
        super(pool, exceptionMapper);
        this.failureMapper = exceptionMapper;
        this.retryTargets = Set.copyOf(retryTargets);

        String executions = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_executions");
        String logs = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_logs");
        String schedules = PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_schedules");

        this.sqlList = "SELECT " + SUMMARY_COLUMNS + " FROM " + executions + " e";

        String delayedEnqueued = "e.state = 'ENQUEUED' AND e.job_type = 'DELAYED'";
        String due = delayedEnqueued + " AND e.scheduled_at <= statement_timestamp()";
        StringBuilder stats = new StringBuilder("SELECT statement_timestamp() AS as_of");
        for (JobState state : JobState.values()) {
            stats.append(", count(*) FILTER (WHERE e.state = '")
                    .append(state.name())
                    .append("') AS count_")
                    .append(state.name().toLowerCase(java.util.Locale.ROOT));
        }
        stats.append(", count(*) FILTER (WHERE " + due + ") AS due")
                .append(", count(*) FILTER (WHERE " + delayedEnqueued
                        + " AND e.scheduled_at > statement_timestamp()) AS future")
                .append(", min(e.scheduled_at) FILTER (WHERE " + due + ") AS oldest_due_at")
                .append(" FROM " + executions + " e");
        this.sqlStats = stats.toString();

        this.sqlScopeKey = "SELECT e.scope_key FROM " + executions + " e";

        // Only a row that could still be retried reads its propagation metadata, and only up to the size the
        // eligibility check accepts.
        String candidate = "e.job_type = 'DELAYED' AND e.state = 'DEAD_LETTER' AND e.retry_execution_id IS NULL";
        this.sqlDetail = "SELECT " + SUMMARY_COLUMNS + ", e.updated_at,"
                + " COALESCE((e.progress->>'total')::bigint, 0) AS progress_total,"
                + " COALESCE((e.progress->>'succeeded')::bigint, 0) AS progress_succeeded,"
                + " COALESCE((e.progress->>'failed')::bigint, 0) AS progress_failed,"
                + " e.retry_of_execution_id, e.retry_execution_id,"
                + " CASE WHEN " + candidate + " THEN COALESCE(octet_length(convert_to(e.metadata::text, 'UTF8')) > "
                + JobReplayPolicy.MAX_CARRIER_BYTES
                + ", false) ELSE false END AS carrier_oversized,"
                + " CASE WHEN " + candidate + " AND octet_length(convert_to(e.metadata::text, 'UTF8')) <= "
                + JobReplayPolicy.MAX_CARRIER_BYTES
                + " THEN e.metadata::text END AS carrier"
                + " FROM " + executions + " e";

        this.sqlDiagnostics = "SELECT e.id, e.scope_key,"
                + " left(e.last_error, " + MAX_DIAGNOSTIC_CODE_POINTS + ") AS error_message,"
                + " COALESCE(char_length(e.last_error) > " + MAX_DIAGNOSTIC_CODE_POINTS + ", false) AS error_truncated,"
                + " left(e.progress->>'status', " + MAX_DIAGNOSTIC_CODE_POINTS + ") AS progress_status,"
                + " COALESCE(char_length(e.progress->>'status') > " + MAX_DIAGNOSTIC_CODE_POINTS
                + ", false) AS status_truncated"
                + " FROM " + executions + " e";

        // One statement measures the combined UTF-8 size and returns the text only when it fits, so large input
        // never leaves the database and no separate size check can race with the read.
        this.sqlInput = "SELECT e.id, e.scope_key, sized.fits,"
                + " CASE WHEN sized.fits THEN e.payload::text END AS payload_json,"
                + " CASE WHEN sized.fits THEN e.parameters::text END AS parameters_json"
                + " FROM " + executions + " e"
                + " CROSS JOIN LATERAL (SELECT COALESCE(octet_length(convert_to(e.payload::text, 'UTF8')), 0)::bigint"
                + " + COALESCE(octet_length(convert_to(e.parameters::text, 'UTF8')), 0) <= " + MAX_INPUT_BYTES
                + " AS fits) sized";

        this.sqlLogs = "SELECT id, logged_at, level, left(message, " + MAX_LOG_CODE_POINTS + ") AS message,"
                + " char_length(message) > " + MAX_LOG_CODE_POINTS + " AS message_truncated FROM " + logs;

        this.sqlSchedules = "SELECT job_id, cron_expression, timezone, execution_mode, overlap_policy, enabled,"
                + " tracked, last_fired_at, next_fire_at FROM " + schedules;
    }

    // --- JobExecutionQueryService ---

    @Override
    public Future<Page<JobExecutionSummary>> list(JobExecutionFilter filter, JobExecutionSort sort, PageRequest page) {
        if (filter == null || sort == null || page == null) {
            return invalid("filter, sort and page must not be null");
        }
        OrderKey primary = orderKey(sort);
        boolean nullable = primary.nullHandling().allowsNulls();
        PageCursor cursor;
        try {
            cursor = cursor(
                    page,
                    keyset -> keyset.size() == 2
                            && (keyset.get(0) instanceof OffsetDateTime || (nullable && keyset.get(0) == null))
                            && keyset.get(1) instanceof UUID);
        } catch (ValidationException e) {
            return Future.failedFuture(e);
        }
        return this.<JobExecutionSummary>pagedQuery(sqlList)
                .where(selection(filter))
                .mapping(PgJobExecutionQueryService::toSummary)
                .orderBy(primary, OrderKey.of("id", primary.direction()))
                .uniqueKey("id")
                .page(cursor)
                .map(PgJobExecutionQueryService::forwardOnly)
                .recover(t -> failed(t, "job execution list"));
    }

    @Override
    public Future<JobExecutionStats> stats(JobExecutionFilter filter) {
        if (filter == null) {
            return invalid("filter must not be null");
        }
        Instant from = filter.createdFrom();
        Instant before = filter.createdBefore();
        if (from == null || before == null) {
            return invalid("statistics require both createdFrom and createdBefore");
        }
        // The filter has already rejected an empty or reversed interval.
        if (Duration.between(from, before).compareTo(MAX_STATS_WINDOW) > 0) {
            return invalid("the statistics creation window must not exceed 24 hours");
        }
        return transaction()
                .readOnly()
                .execute(conn -> this.<Void>query(SQL_STATS_TIMEOUT)
                        .on(conn)
                        .execute()
                        .compose(ignored -> this.<JobExecutionStats>query(sqlStats)
                                .on(conn)
                                .where(selection(filter))
                                .mapping(PgJobExecutionQueryService::toStats)
                                .one()))
                .map(Optional::orElseThrow)
                .recover(t -> failed(t, "job execution stats"));
    }

    @Override
    public Future<String> getScopeKey(UUID executionId) {
        if (executionId == null) {
            return invalid("executionId must not be null");
        }
        return this.<String>query(sqlScopeKey)
                .where(eq("e.id", executionId))
                .mapping(row -> row.getString("scope_key"))
                .one()
                .recover(t -> failed(t, "job execution scope lookup"))
                .compose(PgJobExecutionQueryService::found);
    }

    @Override
    public Future<JobExecutionDetail> getById(UUID executionId) {
        if (executionId == null) {
            return invalid("executionId must not be null");
        }
        return this.<JobExecutionDetail>query(sqlDetail)
                .where(eq("e.id", executionId))
                .mapping(this::toDetail)
                .one()
                .recover(t -> failed(t, "job execution get"))
                .compose(PgJobExecutionQueryService::found);
    }

    @Override
    public Future<JobDiagnostics> diagnostics(UUID executionId) {
        if (executionId == null) {
            return invalid("executionId must not be null");
        }
        return this.<JobDiagnostics>query(sqlDiagnostics)
                .where(eq("e.id", executionId))
                .mapping(PgJobExecutionQueryService::toDiagnostics)
                .one()
                .recover(t -> failed(t, "job execution diagnostics"))
                .compose(PgJobExecutionQueryService::found);
    }

    @Override
    public Future<JobInput> payload(UUID executionId) {
        if (executionId == null) {
            return invalid("executionId must not be null");
        }
        return this.<InputRow>query(sqlInput)
                .where(eq("e.id", executionId))
                .mapping(PgJobExecutionQueryService::toInput)
                .one()
                .recover(t -> failed(t, "job execution payload"))
                .compose(PgJobExecutionQueryService::found)
                .compose(row -> row.fits()
                        ? Future.succeededFuture(row.input())
                        : Future.failedFuture(new JobPayloadTooLargeException()));
    }

    @Override
    public Future<Page<JobLogItem>> logs(UUID executionId, Set<JobLogLevel> levels, PageRequest page) {
        if (executionId == null || levels == null || page == null) {
            return invalid("executionId, levels and page must not be null");
        }
        var selected = new HashSet<>(levels);
        if (selected.contains(null)) {
            return invalid("levels must not contain null");
        }
        PageCursor cursor;
        try {
            cursor = cursor(page, keyset -> keyset.size() == 1 && keyset.get(0) instanceof Long);
        } catch (ValidationException e) {
            return Future.failedFuture(e);
        }
        Condition levelFilter = selected.isEmpty()
                ? omit()
                : in("level", selected.stream().map(Enum::name).toList());
        // Both statements read one snapshot, so a concurrent purge cannot turn a missing parent into an empty page.
        // A missing parent leaves the transaction as a value and fails the future afterwards.
        return transaction()
                .repeatableRead()
                .readOnly()
                .execute(conn -> this.<String>query(sqlScopeKey)
                        .on(conn)
                        .where(eq("e.id", executionId))
                        .mapping(row -> row.getString("scope_key"))
                        .one()
                        .compose(parent -> {
                            if (parent.isEmpty()) {
                                return Future.succeededFuture(Optional.<PagedResult<JobLogItem>>empty());
                            }
                            String scopeKey = parent.get();
                            return this.<JobLogItem>pagedQuery(sqlLogs)
                                    .on(conn)
                                    .where(eq("execution_id", executionId), levelFilter)
                                    .mapping(row -> toLogItem(row, executionId, scopeKey))
                                    .orderBy(OrderKey.desc("id"))
                                    .uniqueKey("id")
                                    .page(cursor)
                                    .map(Optional::of);
                        }))
                .recover(t -> failed(t, "job execution logs"))
                .compose(PgJobExecutionQueryService::found)
                .map(PgJobExecutionQueryService::forwardOnly);
    }

    @Override
    public Future<Page<JobScheduleSummary>> schedules(JobScheduleFilter filter, PageRequest page) {
        if (filter == null || page == null) {
            return invalid("filter and page must not be null");
        }
        PageCursor cursor;
        try {
            cursor = cursor(page, keyset -> keyset.size() == 1 && keyset.get(0) instanceof String);
        } catch (ValidationException e) {
            return Future.failedFuture(e);
        }
        Set<String> scopeKeys = filter.scopeKeys();
        if (scopeKeys != null && !scopeKeys.contains(ScopeKey.DEFAULT.value())) {
            return Future.succeededFuture(Page.empty());
        }
        return this.<JobScheduleSummary>pagedQuery(sqlSchedules)
                .where(
                        eqIfPresent("job_id", filter.jobId()),
                        eqIfPresent("enabled", filter.enabled()),
                        eqIfPresent("tracked", filter.tracked()))
                .mapping(PgJobExecutionQueryService::toSchedule)
                .orderBy(OrderKey.asc("job_id"))
                .uniqueKey("job_id")
                .page(cursor)
                .map(PgJobExecutionQueryService::forwardOnly)
                .recover(t -> failed(t, "job schedule list"));
    }

    // --- Selection and paging ---

    /** The one predicate an execution filter stands for, shared by the listing and the statistics. */
    private static Condition selection(JobExecutionFilter filter) {
        Set<JobState> states = filter.states();
        OffsetDateTime scheduledThrough = utc(filter.scheduledThrough());
        return and(
                inIfPresent("e.scope_key", filter.scopeKeys()),
                states.isEmpty()
                        ? omit()
                        : in("e.state", states.stream().map(Enum::name).toList()),
                eqIfPresent(
                        "e.job_type",
                        filter.jobType() == null ? null : filter.jobType().name()),
                eqIfPresent("e.job_id", filter.jobId()),
                eqIfPresent("e.queue", filter.queue()),
                eqIfPresent("e.handler", filter.handler()),
                gteIfPresent("e.created_at", utc(filter.createdFrom())),
                ltIfPresent("e.created_at", utc(filter.createdBefore())),
                gteIfPresent("e.completed_at", utc(filter.completedFrom())),
                ltIfPresent("e.completed_at", utc(filter.completedBefore())),
                scheduledThrough == null ? omit() : Condition.sql("e.scheduled_at <= {0}", scheduledThrough));
    }

    private static OrderKey orderKey(JobExecutionSort sort) {
        return switch (sort) {
            case CREATED_AT_DESC -> OrderKey.desc("created_at");
            case CREATED_AT_ASC -> OrderKey.asc("created_at");
            case COMPLETED_AT_DESC -> OrderKey.desc("completed_at").nullsLast();
            case COMPLETED_AT_ASC -> OrderKey.asc("completed_at").nullsLast();
            case SCHEDULED_AT_DESC -> OrderKey.desc("scheduled_at").nullsLast();
            case SCHEDULED_AT_ASC -> OrderKey.asc("scheduled_at").nullsLast();
        };
    }

    /**
     * Turns a page request into a cursor for this listing, before any store access. The request's limit is the page
     * size, whatever size the token was issued with.
     *
     * @param page        the request
     * @param keysetFits  whether a keyset has the arity, types and nullability of the listing
     * @return the cursor to read the page with
     * @throws ValidationException if the limit or the token is not acceptable; the message never contains the token
     */
    private static PageCursor cursor(PageRequest page, Predicate<List<Object>> keysetFits) {
        if (page.limit() > MAX_PAGE_SIZE) {
            throw new ValidationException("page size must be between 1 and " + MAX_PAGE_SIZE);
        }
        PageCursor cursor;
        try {
            cursor = PageCursor.from(page);
        } catch (ValidationException e) {
            throw new ValidationException(INVALID_CURSOR);
        }
        if (cursor.backward()) {
            throw new ValidationException("only forward pagination is supported");
        }
        if (page.cursor() != null && !keysetFits.test(cursor.keysetValues())) {
            throw new ValidationException(INVALID_CURSOR);
        }
        return cursor;
    }

    private static <T> Page<T> forwardOnly(PagedResult<T> result) {
        return result.hasPrevious() ? new PagedResult<>(result.items(), result.nextCursorToken(), null) : result;
    }

    // --- Outcomes ---

    private static <T> Future<T> invalid(String message) {
        return Future.failedFuture(new ValidationException(message));
    }

    private static <T> Future<T> found(Optional<T> value) {
        return value.map(Future::succeededFuture)
                .orElseGet(() -> Future.failedFuture(new JobExecutionNotFoundException()));
    }

    private <T> Future<T> failed(Throwable failure, String operation) {
        return Future.failedFuture(JobStoreFailures.translate(failureMapper, failure, operation));
    }

    // --- Row mapping ---

    private record InputRow(boolean fits, JobInput input) {}

    private static JobExecutionSummary toSummary(Row row) {
        return new JobExecutionSummary(
                row.getUUID("id"),
                row.getString("scope_key"),
                row.getString("job_id"),
                JobType.valueOf(row.getString("job_type")),
                row.getString("handler"),
                row.getString("queue"),
                JobState.valueOf(row.getString("state")),
                row.getInteger("attempt"),
                row.getInteger("max_attempts"),
                row.getInteger("priority"),
                row.getOffsetDateTime("created_at").toInstant(),
                instant(row.getOffsetDateTime("scheduled_at")),
                instant(row.getOffsetDateTime("started_at")),
                instant(row.getOffsetDateTime("completed_at")),
                row.getString("error_type"));
    }

    private JobExecutionDetail toDetail(Row row) {
        JobExecutionSummary summary = toSummary(row);
        UUID retryExecutionId = row.getUUID("retry_execution_id");
        boolean delayed = summary.jobType() == JobType.DELAYED;
        boolean retryEligible = delayed
                && summary.state() == JobState.DEAD_LETTER
                && retryExecutionId == null
                && JobReplayPolicy.eligible(
                        retryTargets,
                        summary.handler(),
                        summary.queue(),
                        summary.scopeKey(),
                        row.getString("carrier"),
                        row.getBoolean("carrier_oversized"));
        return new JobExecutionDetail(
                summary,
                row.getOffsetDateTime("updated_at").toInstant(),
                new JobProgressCounts(
                        row.getLong("progress_total"),
                        row.getLong("progress_succeeded"),
                        row.getLong("progress_failed")),
                row.getUUID("retry_of_execution_id"),
                retryExecutionId,
                delayed && summary.state() == JobState.PROCESSING,
                retryEligible);
    }

    private static JobExecutionStats toStats(Row row) {
        var counts = new EnumMap<JobState, Long>(JobState.class);
        for (JobState state : JobState.values()) {
            counts.put(state, row.getLong("count_" + state.name().toLowerCase(java.util.Locale.ROOT)));
        }
        return new JobExecutionStats(
                row.getOffsetDateTime("as_of").toInstant(),
                counts,
                row.getLong("due"),
                row.getLong("future"),
                instant(row.getOffsetDateTime("oldest_due_at")));
    }

    private static JobDiagnostics toDiagnostics(Row row) {
        return new JobDiagnostics(
                row.getUUID("id"),
                row.getString("scope_key"),
                row.getString("error_message"),
                row.getBoolean("error_truncated"),
                row.getString("progress_status"),
                row.getBoolean("status_truncated"));
    }

    private static InputRow toInput(Row row) {
        return new InputRow(
                row.getBoolean("fits"),
                new JobInput(
                        row.getUUID("id"),
                        row.getString("scope_key"),
                        row.getString("payload_json"),
                        row.getString("parameters_json")));
    }

    private static JobLogItem toLogItem(Row row, UUID executionId, String scopeKey) {
        return new JobLogItem(
                executionId,
                scopeKey,
                row.getLong("id"),
                row.getOffsetDateTime("logged_at").toInstant(),
                row.getString("level"),
                row.getString("message"),
                row.getBoolean("message_truncated"));
    }

    private static JobScheduleSummary toSchedule(Row row) {
        return new JobScheduleSummary(
                ScopeKey.DEFAULT.value(),
                row.getString("job_id"),
                row.getString("cron_expression"),
                row.getString("timezone"),
                row.getString("execution_mode"),
                row.getString("overlap_policy"),
                row.getBoolean("enabled"),
                row.getBoolean("tracked"),
                instant(row.getOffsetDateTime("last_fired_at")),
                instant(row.getOffsetDateTime("next_fire_at")));
    }

    private static @Nullable Instant instant(@Nullable OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static @Nullable OffsetDateTime utc(@Nullable Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }
}
