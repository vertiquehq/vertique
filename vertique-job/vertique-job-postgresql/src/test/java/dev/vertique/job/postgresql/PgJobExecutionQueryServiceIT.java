// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.pagination.Page;
import dev.vertique.core.pagination.PageRequest;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.exception.JobPayloadTooLargeException;
import dev.vertique.job.exception.JobStoreUnavailableException;
import dev.vertique.job.operations.JobRetryTarget;
import dev.vertique.job.query.JobDiagnostics;
import dev.vertique.job.query.JobExecutionDetail;
import dev.vertique.job.query.JobExecutionFilter;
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
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Integration tests for {@link PgJobExecutionQueryService} against a migrated PostgreSQL schema.
 *
 * <p>Verifies scope and field selection, keyset traversal under every order including ties and missing
 * timestamps, statistics and their statement timeout, the stored-scope lookup, detail eligibility, bounded
 * diagnostics and input, log listings by parent and recorded schedule listings.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class PgJobExecutionQueryServiceIT {

    static final PostgresContainer db =
            new PostgresContainer().withDatabaseName("job_query_test").withMigration("classpath:db/migration/job");

    private static final String HANDLER = "job.delayed.test";
    private static final String QUEUE = "default";

    static Pool pool;
    static PgJobExecutionQueryService service;

    /** Microsecond-precision reference time, so inserted and returned instants compare equal. */
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

    @BeforeAll
    static void setUp(Vertx vertx) {
        DbPoolConfig config = db.toPoolConfig();
        pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(4))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password()))
                .using(vertx)
                .build();
        service = new PgJobExecutionQueryService(
                pool, new PgDbExceptionMapper(), DbSchemas.empty(), Set.of(new JobRetryTarget(HANDLER, QUEUE)));
    }

    @AfterAll
    static void tearDown() {
        if (pool != null) {
            pool.close();
        }
    }

    @BeforeEach
    void clean() throws Exception {
        await(pool.query("TRUNCATE job_executions, job_logs, job_schedules").execute());
    }

    // --- Scope and field selection ---

    @Test
    @DisplayName("an omitted scope set is unrestricted, an empty one matches nothing and keys match exactly")
    void scopeSelection() throws Exception {
        UUID blue = insert(row().scope("blue"));
        UUID green = insert(row().scope("green"));
        UUID star = insert(row().scope("*"));
        var all = JobExecutionFilter.builder().build();

        assertEquals(Set.of(blue, green, star), ids(all));
        assertEquals(Set.of(), ids(all.withScopeKeys(Set.of())));
        assertEquals(Set.of(blue), ids(all.withScopeKey("blue")));
        assertEquals(Set.of(blue, green), ids(all.withScopeKeys(Set.of("blue", "green"))));
        assertEquals(Set.of(star), ids(all.withScopeKey("*")));
        assertEquals(Set.of(), ids(all.withScopeKey("BLUE")));
    }

    @Test
    @DisplayName("state, type, label and time predicates combine with AND")
    void combinedSelection() throws Exception {
        UUID match = insert(
                row().state(JobState.FAILED).queue("mail").jobId("welcome").completedAt(now));
        insert(row().state(JobState.SUCCEEDED).queue("mail").jobId("welcome").completedAt(now));
        insert(row().state(JobState.FAILED).queue("other").jobId("welcome").completedAt(now));
        insert(row().state(JobState.FAILED).queue("mail").jobId("other").completedAt(now));
        insert(row().state(JobState.FAILED).queue("mail").jobId("welcome"));
        insert(row().state(JobState.FAILED)
                .queue("mail")
                .jobId("welcome")
                .completedAt(now)
                .type(JobType.CRON));

        var filter = JobExecutionFilter.builder()
                .states(Set.of(JobState.FAILED, JobState.ABANDONED))
                .jobType(JobType.DELAYED)
                .jobId("welcome")
                .handler(HANDLER)
                .queue("mail")
                .completedFrom(now)
                .completedBefore(now.plus(1, ChronoUnit.MICROS))
                .build();

        assertEquals(Set.of(match), ids(filter));
    }

    @Test
    @DisplayName("creation bounds are half-open and the scheduled cutoff is inclusive")
    void timeBounds() throws Exception {
        UUID atStart = insert(row().createdAt(now).scheduledAt(now));
        insert(row().createdAt(now.plusSeconds(10)).scheduledAt(now));
        insert(row().createdAt(now).scheduledAt(now.plus(1, ChronoUnit.MICROS)));
        insert(row().createdAt(now));

        var filter = JobExecutionFilter.builder()
                .createdFrom(now)
                .createdBefore(now.plusSeconds(10))
                .scheduledThrough(now)
                .build();

        assertEquals(Set.of(atStart), ids(filter));
    }

    // --- Keyset traversal ---

    @ParameterizedTest
    @EnumSource(JobExecutionSort.class)
    @DisplayName("paging visits every execution once, in order, across ties and missing timestamps")
    void traversal(JobExecutionSort sort) throws Exception {
        for (int i = 0; i < 12; i++) {
            Fixture fixture = row().createdAt(now.minusSeconds(i / 3));
            if (i % 3 != 0) {
                fixture.scheduledAt(now.minusSeconds(i / 4)).completedAt(now.plusSeconds(i / 4));
            }
            insert(fixture);
        }
        List<JobExecutionSummary> everything = await(service.list(
                        JobExecutionFilter.builder().build(), JobExecutionSort.CREATED_AT_ASC, PageRequest.first(100)))
                .items();
        List<UUID> expected = everything.stream()
                .sorted(comparator(sort))
                .map(JobExecutionSummary::executionId)
                .toList();

        List<UUID> actual = new ArrayList<>();
        PageRequest request = PageRequest.first(5);
        while (true) {
            Page<JobExecutionSummary> page =
                    await(service.list(JobExecutionFilter.builder().build(), sort, request));
            assertNull(page.previousCursorToken());
            page.items().forEach(item -> actual.add(item.executionId()));
            if (page.nextCursorToken() == null) {
                break;
            }
            assertEquals(5, page.items().size());
            request = PageRequest.after(page.nextCursorToken(), 5);
        }

        assertEquals(expected, actual);
    }

    @Test
    @DisplayName("changing the limit between pages keeps the order without gaps or duplicates")
    void changedLimit() throws Exception {
        List<UUID> expected = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            UUID id = insert(row().createdAt(now.minusSeconds(100 - i)));
            expected.add(id);
        }
        JobExecutionFilter filter = JobExecutionFilter.builder().build();

        List<UUID> actual = new ArrayList<>();
        PageRequest request = PageRequest.first(2);
        for (int[] step : new int[][] {{2, 7}, {7, 1}, {1, 100}}) {
            Page<JobExecutionSummary> page = await(service.list(filter, JobExecutionSort.CREATED_AT_ASC, request));
            assertEquals(step[0], page.items().size());
            assertNull(page.previousCursorToken());
            page.items().forEach(item -> actual.add(item.executionId()));
            request = PageRequest.after(page.nextCursorToken(), step[1]);
        }
        Page<JobExecutionSummary> last = await(service.list(filter, JobExecutionSort.CREATED_AT_ASC, request));
        last.items().forEach(item -> actual.add(item.executionId()));

        assertEquals(2, last.items().size());
        assertNull(last.nextCursorToken());
        assertNull(last.previousCursorToken());
        assertEquals(expected, actual);
    }

    @Test
    @DisplayName("a page that holds the last matching execution has no next token")
    void exactLastPage() throws Exception {
        insert(row());
        insert(row());

        Page<JobExecutionSummary> page = await(service.list(
                JobExecutionFilter.builder().build(), JobExecutionSort.CREATED_AT_DESC, PageRequest.first(2)));

        assertEquals(2, page.items().size());
        assertNull(page.nextCursorToken());
    }

    // --- Statistics ---

    @Test
    @DisplayName("statistics count every state, split delayed backlog into due and future and find the oldest due")
    void statistics() throws Exception {
        Instant oldest = now.minusSeconds(7200);
        insert(row().scheduledAt(oldest));
        insert(row().scheduledAt(now.minusSeconds(3600)));
        insert(row().scheduledAt(now.plusSeconds(3600)));
        insert(row());
        insert(row().type(JobType.CRON).scheduledAt(now.minusSeconds(9000)));
        insert(row().state(JobState.DEAD_LETTER).scheduledAt(now.minusSeconds(9000)));
        insert(row().state(JobState.PROCESSING));
        insert(row().createdAt(now.minusSeconds(3 * 3600)));

        JobExecutionStats stats = await(service.stats(window()));

        assertEquals(JobState.values().length, stats.counts().size());
        assertEquals(5L, stats.counts().get(JobState.ENQUEUED));
        assertEquals(1L, stats.counts().get(JobState.PROCESSING));
        assertEquals(1L, stats.counts().get(JobState.DEAD_LETTER));
        assertEquals(0L, stats.counts().get(JobState.SUCCEEDED));
        assertEquals(2, stats.due());
        assertEquals(1, stats.future());
        assertEquals(oldest, stats.oldestDueAt());
    }

    @Test
    @DisplayName("statistics apply the same selection as the listing")
    void statisticsSelection() throws Exception {
        insert(row().scope("blue").scheduledAt(now.minusSeconds(60)));
        insert(row().scope("green").scheduledAt(now.minusSeconds(60)));
        insert(row().scope("blue").state(JobState.FAILED));

        JobExecutionStats stats = await(service.stats(window().toBuilder()
                .states(Set.of(JobState.ENQUEUED))
                .scopeKeys(Set.of("blue"))
                .build()));

        assertEquals(1L, stats.counts().get(JobState.ENQUEUED));
        assertEquals(0L, stats.counts().get(JobState.FAILED));
        assertEquals(1, stats.due());
    }

    @Test
    @DisplayName("statistics over an empty scope set are all zero with no oldest due time")
    void statisticsMatchingNothing() throws Exception {
        insert(row().scheduledAt(now.minusSeconds(60)));

        JobExecutionStats stats = await(service.stats(window().withScopeKeys(Set.of())));

        assertTrue(stats.counts().values().stream().allMatch(count -> count == 0L));
        assertEquals(0, stats.due());
        assertEquals(0, stats.future());
        assertNull(stats.oldestDueAt());
    }

    @Test
    @DisplayName("a blocked statistics query is stopped by its statement timeout and reported as unavailable")
    void statisticsTimeout() throws Exception {
        SqlConnection blocker = await(pool.getConnection());
        try {
            Transaction transaction = await(blocker.begin());
            await(blocker.query("LOCK TABLE job_executions IN ACCESS EXCLUSIVE MODE")
                    .execute());
            try {
                assertInstanceOf(JobStoreUnavailableException.class, failure(service.stats(window())));
            } finally {
                await(transaction.rollback());
            }
        } finally {
            await(blocker.close());
        }
    }

    @Test
    @DisplayName("the statistics statement timeout does not outlive its transaction")
    void statisticsTimeoutIsTransactionLocal(Vertx vertx) throws Exception {
        DbPoolConfig config = db.toPoolConfig();
        Pool single = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(1))
                .connectingTo(new PgConnectOptions()
                        .setHost(config.host())
                        .setPort(config.port())
                        .setDatabase(config.database())
                        .setUser(config.user())
                        .setPassword(config.password()))
                .using(vertx)
                .build();
        try {
            String before = statementTimeout(single);
            var isolated =
                    new PgJobExecutionQueryService(single, new PgDbExceptionMapper(), DbSchemas.empty(), Set.of());

            await(isolated.stats(window()));

            assertEquals(before, statementTimeout(single));
        } finally {
            await(single.close());
        }
    }

    // --- Item reads ---

    @Test
    @DisplayName("the stored scope is readable by ID, and a missing execution is not found")
    void scopeKey() throws Exception {
        UUID id = insert(row().scope("eu/shop"));

        assertEquals("eu/shop", await(service.getScopeKey(id)));
        assertInstanceOf(JobExecutionNotFoundException.class, failure(service.getScopeKey(UUID.randomUUID())));
    }

    @Test
    @DisplayName("detail returns the summary, the progress counters and the retry links")
    void detail() throws Exception {
        UUID source = UUID.randomUUID();
        UUID id = insert(row().scope("blue")
                .state(JobState.SUCCEEDED)
                .progress("{\"total\":10,\"succeeded\":7,\"failed\":3,\"status\":\"done\"}")
                .retryOf(source));

        JobExecutionDetail detail = await(service.getById(id));

        assertEquals(id, detail.summary().executionId());
        assertEquals("blue", detail.scopeKey());
        assertEquals(new JobProgressCounts(10, 7, 3), detail.progress());
        assertEquals(source, detail.retryOfExecutionId());
        assertNull(detail.retryExecutionId());
        assertFalse(detail.cancelEligible());
        assertFalse(detail.retryEligible());
    }

    @Test
    @DisplayName("progress counters are zero when no progress was stored")
    void detailWithoutProgress() throws Exception {
        UUID id = insert(row());

        assertEquals(new JobProgressCounts(0, 0, 0), await(service.getById(id)).progress());
    }

    @Test
    @DisplayName("only a delayed processing execution is eligible for cancellation")
    void cancelEligibility() throws Exception {
        UUID processing = insert(row().state(JobState.PROCESSING));
        UUID cron = insert(row().state(JobState.PROCESSING).type(JobType.CRON));
        UUID enqueued = insert(row());

        assertTrue(await(service.getById(processing)).cancelEligible());
        assertFalse(await(service.getById(cron)).cancelEligible());
        assertFalse(await(service.getById(enqueued)).cancelEligible());
    }

    @Test
    @DisplayName("a delayed dead letter of a configured target without metadata is eligible for retry")
    void retryEligible() throws Exception {
        UUID id = insert(row().state(JobState.DEAD_LETTER));

        assertTrue(await(service.getById(id)).retryEligible());
    }

    @Test
    @DisplayName("an unconfigured pair, another state, another type or a recorded successor is not eligible")
    void retryIneligibleRows() throws Exception {
        List<UUID> ineligible = List.of(
                insert(row().state(JobState.DEAD_LETTER).queue("unlisted")),
                insert(row().state(JobState.FAILED)),
                insert(row().state(JobState.DEAD_LETTER).type(JobType.CRON)),
                insert(row().state(JobState.DEAD_LETTER).retriedAs(UUID.randomUUID())));

        for (UUID id : ineligible) {
            assertFalse(await(service.getById(id)).retryEligible());
        }
    }

    @Test
    @DisplayName("metadata with a signed identity or over the transfer limit is not eligible for retry")
    void retryIneligibleMetadata() throws Exception {
        UUID signed = insert(row().state(JobState.DEAD_LETTER).metadata("{\"context\":{\"identity-snapshot\":{}}}"));
        UUID oversized = insert(row().state(JobState.DEAD_LETTER)
                .metadata("{\"context\":{\"correlation\":{\"pad\":\"" + "a".repeat(262_144) + "\"}}}"));

        assertFalse(await(service.getById(signed)).retryEligible());
        assertFalse(await(service.getById(oversized)).retryEligible());
    }

    @Test
    @DisplayName("every item read of a missing execution is not found")
    void missingItems() {
        UUID missing = UUID.randomUUID();

        assertInstanceOf(JobExecutionNotFoundException.class, failure(service.getById(missing)));
        assertInstanceOf(JobExecutionNotFoundException.class, failure(service.diagnostics(missing)));
        assertInstanceOf(JobExecutionNotFoundException.class, failure(service.payload(missing)));
        assertInstanceOf(
                JobExecutionNotFoundException.class, failure(service.logs(missing, Set.of(), PageRequest.first(10))));
    }

    // --- Diagnostics and input ---

    @Test
    @DisplayName("diagnostic text is cut at 4,096 code points, counting a supplementary character once")
    void diagnosticsTruncation() throws Exception {
        String emoji = "\uD83D\uDE00";
        UUID id = insert(row().lastError(emoji.repeat(4097)).progress("{\"status\":\"" + emoji.repeat(4096) + "\"}"));

        JobDiagnostics diagnostics = await(service.diagnostics(id));

        assertEquals(emoji.repeat(4096), diagnostics.errorMessage());
        assertTrue(diagnostics.errorMessageTruncated());
        assertEquals(emoji.repeat(4096), diagnostics.progressStatus());
        assertFalse(diagnostics.progressStatusTruncated());
    }

    @Test
    @DisplayName("absent diagnostic text is null and not truncated")
    void diagnosticsAbsent() throws Exception {
        UUID id = insert(row().scope("blue"));

        assertEquals(new JobDiagnostics(id, "blue", null, false, null, false), await(service.diagnostics(id)));
    }

    @Test
    @DisplayName("input is returned as stored JSON text, including a scalar payload")
    void inputText() throws Exception {
        UUID id = insert(row().scope("blue").payload("42").parameters("{\"a\": 1}"));
        UUID empty = insert(row());

        assertEquals(new JobInput(id, "blue", "42", "{\"a\": 1}"), await(service.payload(id)));
        assertEquals(new JobInput(empty, "default", null, null), await(service.payload(empty)));
    }

    @Test
    @DisplayName("input of exactly 1,048,576 bytes is returned and one byte more is refused")
    void inputBoundary() throws Exception {
        // A JSON string adds its two quotes, and the parameters object {} adds two bytes.
        UUID fits = insert(row().payload(jsonString(1_048_572)).parameters("{}"));
        UUID over = insert(row().payload(jsonString(1_048_573)).parameters("{}"));

        assertEquals(1_048_574, await(service.payload(fits)).payloadJson().length());
        assertInstanceOf(JobPayloadTooLargeException.class, failure(service.payload(over)));
    }

    @Test
    @DisplayName("the input limit counts UTF-8 bytes, not characters")
    void inputBytes() throws Exception {
        UUID over = insert(row().payload("\"" + "\u00e4".repeat(524_288) + "\""));

        assertInstanceOf(JobPayloadTooLargeException.class, failure(service.payload(over)));
    }

    // --- Logs ---

    @Test
    @DisplayName("an existing execution without log entries has an empty page")
    void logsEmpty() throws Exception {
        UUID id = insert(row());

        Page<JobLogItem> page = await(service.logs(id, Set.of(), PageRequest.first(10)));

        assertEquals(List.of(), page.items());
        assertNull(page.nextCursorToken());
    }

    @Test
    @DisplayName("log entries of the parent are paged newest first, with the parent's scope")
    void logsPaging() throws Exception {
        UUID id = insert(row().scope("blue"));
        UUID other = insert(row());
        log(id, "INFO", "one");
        log(other, "INFO", "not mine");
        log(id, "WARN", "two");
        log(id, "ERROR", "three");

        Page<JobLogItem> first = await(service.logs(id, Set.of(), PageRequest.first(2)));
        Page<JobLogItem> second = await(service.logs(id, Set.of(), PageRequest.after(first.nextCursorToken(), 2)));

        assertEquals(
                List.of("three", "two"),
                first.items().stream().map(JobLogItem::message).toList());
        assertEquals(
                List.of("one"), second.items().stream().map(JobLogItem::message).toList());
        assertTrue(first.items().stream()
                .allMatch(
                        item -> item.executionId().equals(id) && item.scopeKey().equals("blue")));
        assertNull(second.nextCursorToken());
        assertNull(second.previousCursorToken());
    }

    @Test
    @DisplayName("log entries are restricted to the selected levels")
    void logsLevels() throws Exception {
        UUID id = insert(row());
        log(id, "INFO", "one");
        log(id, "WARN", "two");
        log(id, "ERROR", "three");

        Page<JobLogItem> page =
                await(service.logs(id, Set.of(JobLogLevel.WARN, JobLogLevel.ERROR), PageRequest.first(10)));

        assertEquals(
                List.of("three", "two"),
                page.items().stream().map(JobLogItem::message).toList());
    }

    @Test
    @DisplayName("a log message is cut at 8,192 code points")
    void logsTruncation() throws Exception {
        UUID id = insert(row());
        log(id, "INFO", "a".repeat(8192));
        log(id, "INFO", "b".repeat(8193));

        List<JobLogItem> items =
                await(service.logs(id, Set.of(), PageRequest.first(10))).items();

        assertEquals("b".repeat(8192), items.get(0).message());
        assertTrue(items.get(0).messageTruncated());
        assertEquals("a".repeat(8192), items.get(1).message());
        assertFalse(items.get(1).messageTruncated());
    }

    // --- Schedules ---

    @Test
    @DisplayName("schedules are listed by job ID in the default scope, without any execution")
    void schedulesPaging() throws Exception {
        schedule("charlie", true, true);
        schedule("alpha", true, true);
        schedule("bravo", false, false);
        var all = JobScheduleFilter.builder().build();

        Page<JobScheduleSummary> first = await(service.schedules(all, PageRequest.first(2)));
        Page<JobScheduleSummary> second = await(service.schedules(all, PageRequest.after(first.nextCursorToken(), 2)));

        assertEquals(
                List.of("alpha", "bravo"),
                first.items().stream().map(JobScheduleSummary::jobId).toList());
        assertEquals(
                List.of("charlie"),
                second.items().stream().map(JobScheduleSummary::jobId).toList());
        assertTrue(first.items().stream().allMatch(item -> item.scopeKey().equals("default")));
        assertNull(second.nextCursorToken());
    }

    @Test
    @DisplayName("schedule filters combine, and only a scope selection containing default matches")
    void schedulesSelection() throws Exception {
        schedule("alpha", true, true);
        schedule("bravo", false, false);
        schedule("charlie", false, true);
        var all = JobScheduleFilter.builder().build();

        assertEquals(
                List.of("bravo", "charlie"),
                scheduleIds(all.toBuilder().enabled(false).build()));
        assertEquals(
                List.of("charlie"),
                scheduleIds(all.toBuilder().enabled(false).tracked(true).build()));
        assertEquals(
                List.of("alpha"), scheduleIds(all.toBuilder().jobId("alpha").build()));
        assertEquals(List.of("alpha", "bravo", "charlie"), scheduleIds(all.withScopeKeys(Set.of("default", "blue"))));
        assertEquals(List.of(), scheduleIds(all.withScopeKey("blue")));
    }

    // --- Helpers ---

    private JobExecutionFilter window() {
        return JobExecutionFilter.builder()
                .createdFrom(now.minusSeconds(3600))
                .createdBefore(now.plusSeconds(3600))
                .build();
    }

    private static Set<UUID> ids(JobExecutionFilter filter) throws Exception {
        return Set.copyOf(
                await(service.list(filter, JobExecutionSort.CREATED_AT_ASC, PageRequest.first(100))).items().stream()
                        .map(JobExecutionSummary::executionId)
                        .toList());
    }

    private static List<String> scheduleIds(JobScheduleFilter filter) throws Exception {
        return await(service.schedules(filter, PageRequest.first(100))).items().stream()
                .map(JobScheduleSummary::jobId)
                .toList();
    }

    /** The expected order, computed independently of SQL. PostgreSQL orders UUIDs like their canonical text. */
    private static Comparator<JobExecutionSummary> comparator(JobExecutionSort sort) {
        Function<JobExecutionSummary, Instant> time =
                switch (sort) {
                    case CREATED_AT_ASC, CREATED_AT_DESC -> JobExecutionSummary::createdAt;
                    case COMPLETED_AT_ASC, COMPLETED_AT_DESC -> JobExecutionSummary::completedAt;
                    case SCHEDULED_AT_ASC, SCHEDULED_AT_DESC -> JobExecutionSummary::scheduledAt;
                };
        boolean ascending = sort.name().endsWith("_ASC");
        Comparator<Instant> times = ascending ? Comparator.naturalOrder() : Comparator.reverseOrder();
        Comparator<String> ids = ascending ? Comparator.naturalOrder() : Comparator.reverseOrder();
        return Comparator.comparing(time, Comparator.nullsLast(times))
                .thenComparing(item -> item.executionId().toString(), ids);
    }

    private static String jsonString(int characters) {
        return "\"" + "a".repeat(characters) + "\"";
    }

    private static String statementTimeout(Pool target) throws Exception {
        return await(target.query("SHOW statement_timeout").execute())
                .iterator()
                .next()
                .getString(0);
    }

    private void log(UUID executionId, String level, String message) throws Exception {
        await(pool.preparedQuery("INSERT INTO job_logs (execution_id, level, message) VALUES ($1, $2, $3)")
                .execute(Tuple.of(executionId, level, message)));
    }

    private void schedule(String jobId, boolean enabled, boolean tracked) throws Exception {
        await(pool.preparedQuery("INSERT INTO job_schedules (job_id, cron_expression, enabled, tracked)"
                        + " VALUES ($1, '0 0 8 * * *', $2, $3)")
                .execute(Tuple.of(jobId, enabled, tracked)));
    }

    private Fixture row() {
        return new Fixture(now);
    }

    private static UUID insert(Fixture fixture) throws Exception {
        UUID id = UUID.randomUUID();
        Tuple values = Tuple.tuple()
                .addUUID(id)
                .addString(fixture.jobId)
                .addString(fixture.type.name())
                .addString(HANDLER)
                .addString(fixture.queue)
                .addString(fixture.state.name())
                .addString(fixture.payload)
                .addString(fixture.progress)
                .addString(fixture.parameters)
                .addString(fixture.metadata)
                .addValue(utc(fixture.scheduledAt))
                .addValue(utc(fixture.completedAt))
                .addString(fixture.lastError)
                .addString(fixture.scope)
                .addValue(utc(fixture.createdAt))
                .addValue(fixture.retryOf)
                .addValue(fixture.retriedAs);
        await(pool.preparedQuery("INSERT INTO job_executions (id, job_id, job_type, handler, queue, state, payload,"
                        + " progress, parameters, metadata, scheduled_at, completed_at, last_error, scope_key,"
                        + " created_at, updated_at, retry_of_execution_id, retry_execution_id)"
                        + " VALUES ($1, $2, $3, $4, $5, $6, $7::text::jsonb, $8::text::jsonb, $9::text::jsonb,"
                        + " $10::text::jsonb, $11, $12, $13, $14, $15, $15, $16, $17)")
                .execute(values));
        return id;
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private static Throwable failure(Future<?> future) {
        return assertThrows(ExecutionException.class, () -> await(future)).getCause();
    }

    /** The columns of one inserted execution, starting from an enqueued delayed execution in the default scope. */
    private static final class Fixture {
        private String jobId = "job";
        private JobType type = JobType.DELAYED;
        private String queue = QUEUE;
        private JobState state = JobState.ENQUEUED;
        private String scope = "default";
        private String payload;
        private String progress;
        private String parameters;
        private String metadata;
        private String lastError;
        private Instant createdAt;
        private Instant scheduledAt;
        private Instant completedAt;
        private UUID retryOf;
        private UUID retriedAs;

        private Fixture(Instant createdAt) {
            this.createdAt = createdAt;
        }

        Fixture jobId(String value) {
            jobId = value;
            return this;
        }

        Fixture type(JobType value) {
            type = value;
            return this;
        }

        Fixture queue(String value) {
            queue = value;
            return this;
        }

        Fixture state(JobState value) {
            state = value;
            return this;
        }

        Fixture scope(String value) {
            scope = value;
            return this;
        }

        Fixture payload(String value) {
            payload = value;
            return this;
        }

        Fixture progress(String value) {
            progress = value;
            return this;
        }

        Fixture parameters(String value) {
            parameters = value;
            return this;
        }

        Fixture metadata(String value) {
            metadata = value;
            return this;
        }

        Fixture lastError(String value) {
            lastError = value;
            return this;
        }

        Fixture createdAt(Instant value) {
            createdAt = value;
            return this;
        }

        Fixture scheduledAt(Instant value) {
            scheduledAt = value;
            return this;
        }

        Fixture completedAt(Instant value) {
            completedAt = value;
            return this;
        }

        Fixture retryOf(UUID value) {
            retryOf = value;
            return this;
        }

        Fixture retriedAs(UUID value) {
            retriedAs = value;
            return this;
        }
    }
}
