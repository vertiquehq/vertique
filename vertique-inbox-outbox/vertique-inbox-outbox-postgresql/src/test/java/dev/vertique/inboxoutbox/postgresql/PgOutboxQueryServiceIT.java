// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.BASE;
import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.await;
import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.failureOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.query.PageCursor;
import dev.vertique.db.query.PagedResult;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxEntryState;
import dev.vertique.inboxoutbox.exception.InboxOutboxPersistenceException;
import dev.vertique.inboxoutbox.query.OutboxEntryDetail;
import dev.vertique.inboxoutbox.query.OutboxEntryPayload;
import dev.vertique.inboxoutbox.query.OutboxEntrySummary;
import dev.vertique.inboxoutbox.query.OutboxPayloadTooLargeException;
import dev.vertique.inboxoutbox.query.OutboxQuery;
import dev.vertique.inboxoutbox.query.OutboxQueryConfig;
import dev.vertique.inboxoutbox.query.OutboxSort;
import dev.vertique.security.scope.ScopeGrants;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration tests for {@link PgOutboxQueryService} against a real PostgreSQL instance: the listing with every
 * filter, order and page boundary, the detail read in every state, and the size-guarded payload read.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PgOutboxQueryServiceIT {

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("outbox_query_service")
            .withMigration("classpath:db/migration/inbox-outbox");

    private static final PageCursor ALL = PageCursor.first(OutboxQueryServiceLimits.MAX);

    static Vertx vertx;
    static OutboxFixture fixture;
    static PgOutboxQueryService service;
    static RecordingPool recording;
    static PgOutboxQueryService recordedService;

    @BeforeAll
    static void setUp() {
        vertx = Vertx.vertx();
        fixture = new OutboxFixture(db, vertx);
        service = new PgOutboxQueryService(
                fixture.pool(), new PgDbExceptionMapper(), DbSchemas.empty(), OutboxQueryConfig.defaults());
        recording = new RecordingPool(fixture.pool());
        recordedService = new PgOutboxQueryService(
                recording.pool(), new PgDbExceptionMapper(), DbSchemas.empty(), OutboxQueryConfig.defaults());
    }

    @AfterAll
    static void tearDown() throws Exception {
        fixture.close();
        await(vertx.close());
    }

    @BeforeEach
    void truncate() throws SQLException {
        fixture.reset();
        recording.clear();
    }

    /** Page-size bounds as the service documents them, kept in one place for the tests. */
    private static final class OutboxQueryServiceLimits {
        static final int MAX = 200;

        private OutboxQueryServiceLimits() {}
    }

    private static List<OutboxEntryState> listable() {
        return java.util.Arrays.stream(OutboxEntryState.values())
                .filter(state -> state != OutboxEntryState.PUBLISHED)
                .toList();
    }

    private static List<Long> listIds(OutboxQuery query) throws Exception {
        return idsOf(await(service.list(query, ALL)));
    }

    private static List<Long> idsOf(PagedResult<OutboxEntrySummary> page) {
        return page.items().stream().map(OutboxEntrySummary::entryId).toList();
    }

    private static OutboxQuery.OutboxQueryBuilder deadLetters() {
        return OutboxQuery.builder().states(java.util.Set.of(OutboxEntryState.DEAD_LETTER));
    }

    @Test
    @DisplayName("All five fields and both half-open UTC windows narrow the same listing")
    void combinedFieldsAndUtcWindows() throws Exception {
        Instant createdFrom = BASE.plusSeconds(10);
        Instant createdBefore = BASE.plusSeconds(20);
        Instant updatedFrom = BASE.plusSeconds(30);
        Instant updatedBefore = BASE.plusSeconds(40);
        long start = atTimes(createdFrom, updatedFrom).insert();
        long last = atTimes(createdBefore.minusNanos(1_000), updatedBefore.minusNanos(1_000))
                .insert();
        atTimes(createdFrom.minusNanos(1_000), updatedFrom).insert();
        atTimes(createdBefore, updatedFrom).insert();
        atTimes(createdFrom, updatedFrom.minusNanos(1_000)).insert();
        atTimes(createdFrom, updatedBefore).insert();
        atTimes(createdFrom, updatedFrom).destinationType("KAFKA").insert();
        atTimes(createdFrom, updatedFrom).destination("other.target").insert();
        atTimes(createdFrom, updatedFrom).eventType("order.cancelled").insert();
        atTimes(createdFrom, updatedFrom).aggregate("OrderLine", "order-1").insert();
        atTimes(createdFrom, updatedFrom).aggregate("Order", "order-2").insert();
        var query = deadLetters()
                .destinationType(DestinationType.SERVICE)
                .destination("orders.target")
                .eventType("order.created")
                .aggregateType("Order")
                .aggregateId("order-1")
                .createdFrom(createdFrom)
                .createdBefore(createdBefore)
                .updatedFrom(updatedFrom)
                .updatedBefore(updatedBefore)
                .sort(OutboxSort.CREATED_AT_ASC)
                .build();

        var statement = assertRecordedListing(query, List.of(start, last));

        var parameters = statement.bindings().getFirst();
        assertEquals(9, parameters.size());
        assertEquals("SERVICE", parameters.getValue(0));
        assertEquals("orders.target", parameters.getValue(1));
        assertEquals("order.created", parameters.getValue(2));
        assertEquals("Order", parameters.getValue(3));
        assertEquals("order-1", parameters.getValue(4));
        assertEquals(createdFrom.atOffset(ZoneOffset.UTC), parameters.getValue(5));
        assertEquals(createdBefore.atOffset(ZoneOffset.UTC), parameters.getValue(6));
        assertEquals(updatedFrom.atOffset(ZoneOffset.UTC), parameters.getValue(7));
        assertEquals(updatedBefore.atOffset(ZoneOffset.UTC), parameters.getValue(8));
    }

    private static OutboxFixture.Seed atTimes(Instant created, Instant updated) {
        return fixture.seed().created(created).updated(updated);
    }

    @Test
    @DisplayName(
            "Empty grants return nothing, while all and omitted grants preserve order and state without a scope bind")
    void explicitAndOmittedVisibility() throws Exception {
        long acme = fixture.seed().scopeKey("acme").insert();
        fixture.seed().scopeKey("acme").state("PENDING").insert();
        long beta = fixture.seed().scopeKey("beta").insert();
        var query = deadLetters().sort(OutboxSort.CREATED_AT_ASC).build();

        assertEquals(
                List.of(),
                listIds(query.toBuilder().visibleTo(ScopeGrants.none()).build()));
        for (var unrestricted :
                List.of(query.toBuilder().visibleTo(ScopeGrants.all()).build(), query)) {
            var statement = assertRecordedListing(unrestricted, List.of(acme, beta));
            String sql = statement.sql().toLowerCase(Locale.ROOT);
            int where = sql.indexOf(" where ");
            assertTrue(where > 0, sql);
            assertFalse(sql.substring(where).contains("scope_key"), sql);
            assertEquals(0, statement.bindings().getFirst().size());
        }
    }

    @Test
    @DisplayName("One and one thousand keys use the same prepared statement and one text array")
    void oneScopeArray() throws Exception {
        long acme = fixture.seed().scopeKey("acme").insert();
        fixture.seed().scopeKey("excluded").insert();
        long last = fixture.seed().scopeKey("scope-999").insert();
        var query = deadLetters().sort(OutboxSort.CREATED_AT_ASC).build();
        var single = Set.of("acme");
        var thousand = new HashSet<>(single);
        for (int i = 1; i < 1000; i++) {
            thousand.add("scope-" + i);
        }

        var one = assertRecordedListing(
                query.toBuilder().visibleTo(ScopeGrants.of(single)).build(), List.of(acme));
        var many = assertRecordedListing(
                query.toBuilder().visibleTo(ScopeGrants.of(thousand)).build(), List.of(acme, last));

        assertEquals(one.sql(), many.sql());
        assertScopeArray(one, single);
        assertScopeArray(many, thousand);
    }

    @Test
    @DisplayName("Denied grants bind nothing and add FALSE while finite grants bind one array before paging")
    void recordsDeniedAndFiniteVisibility() throws Exception {
        long acme = fixture.seed().scopeKey("acme").insert();
        long excluded = fixture.seed().scopeKey("excluded").insert();
        long last = fixture.seed().scopeKey("scope-999").insert();
        var query = deadLetters().sort(OutboxSort.CREATED_AT_ASC).build();
        var single = Set.of("acme");

        var denied = assertRecordedListing(
                query.toBuilder().visibleTo(ScopeGrants.none()).build(), List.of());
        var finite = assertRecordedListing(
                query.toBuilder().visibleTo(ScopeGrants.of(single)).build(), List.of(acme));

        String sql = denied.sql().toLowerCase(Locale.ROOT);
        int where = sql.indexOf(" where ");
        int order = sql.indexOf(" order by ");
        assertTrue(where > 0 && order > where, sql);
        assertTrue(sql.substring(where, order).contains("false"), sql);
        assertEquals(0, denied.bindings().getFirst().size());
        assertScopeArray(finite, single);
        for (var unrestricted :
                List.of(query, query.toBuilder().visibleTo(ScopeGrants.all()).build())) {
            var statement = assertRecordedListing(unrestricted, List.of(acme, excluded, last));
            assertEquals(0, statement.bindings().getFirst().size());
        }
    }

    private static RecordingPool.Statement assertRecordedListing(OutboxQuery query, List<Long> expected)
            throws Exception {
        recording.clear();
        assertEquals(expected, idsOf(await(recordedService.list(query, ALL))));
        assertEquals(1, recording.statements().size());
        var statement = recording.statements().getFirst();
        assertEquals(1, statement.bindings().size());
        return statement;
    }

    private static void assertScopeArray(RecordingPool.Statement statement, Set<String> expected) {
        String sql = statement.sql().toLowerCase(Locale.ROOT);
        int where = sql.indexOf(" where ");
        int order = sql.indexOf(" order by ");
        assertTrue(where > 0 && order > where, sql);
        assertTrue(sql.substring(where, order).contains("scope_key = any($1)"), sql);
        var parameters = statement.bindings().getFirst();
        assertEquals(1, parameters.size());
        var keys = assertInstanceOf(String[].class, parameters.getValue(0));
        assertEquals(expected, Set.of(keys));
    }

    // --- Listing: states ---

    @Test
    @DisplayName("Literal equality and IN return only the chosen states and project the scope without content")
    void returnsExactLiteralStateSelections() throws Exception {
        long discarded = fixture.seed().state("DISCARDED").insert();
        long pending = fixture.seed().state("PENDING").insert();
        long dead = fixture.seed().state("DEAD_LETTER").insert();
        fixture.seed().state("PUBLISHED").insert();

        var one = assertRecordedListing(OutboxQuery.inStates(OutboxEntryState.DISCARDED), List.of(discarded));
        var two = assertRecordedListing(
                OutboxQuery.inStates(OutboxEntryState.PENDING, OutboxEntryState.DEAD_LETTER), List.of(dead, pending));

        assertTrue(one.sql().contains("state = 'DISCARDED'"), one.sql());
        assertTrue(two.sql().contains("state IN ('PENDING', 'DEAD_LETTER')"), two.sql());
        for (var statement : List.of(one, two)) {
            assertEquals(0, statement.bindings().getFirst().size());
            var columns = statement.results().getFirst().columnsNames();
            assertTrue(columns.contains("scope_key"));
            for (String column : Projections.NEVER_SELECTED) {
                assertFalse(columns.contains(column), "returned column " + column);
            }
        }
    }

    @Nested
    @DisplayName("list: visible to the caller's scopes")
    class VisibleScopes {

        @Test
        @DisplayName("only entries whose scope key is one of the caller's scopes are listed")
        void onlyTheCallersScopes() throws Exception {
            long a = fixture.seed().scopeKey("scope-a").insert();
            long b = fixture.seed().scopeKey("scope-b").insert();
            fixture.seed().scopeKey("scope-c").insert();
            long standard = fixture.seed().scopeKey("default").insert();

            List<Long> ids = listIds(deadLetters()
                    .visibleTo(ScopeGrants.of(Set.of("scope-a", "scope-b", "default")))
                    .build());

            assertEquals(java.util.Set.of(a, b, standard), new java.util.HashSet<>(ids));
        }

        @Test
        @DisplayName("the scope filter combines with the other filters and with paging")
        void combinesWithPaging() throws Exception {
            long first = fixture.seed().scopeKey("scope-a").destination("x").insert();
            fixture.seed().scopeKey("scope-b").destination("x").insert();
            long second = fixture.seed().scopeKey("scope-a").destination("x").insert();
            fixture.seed().scopeKey("scope-a").destination("y").insert();
            OutboxQuery query = deadLetters()
                    .destination("x")
                    .visibleTo(ScopeGrants.of(Set.of("scope-a")))
                    .sort(OutboxSort.CREATED_AT_ASC)
                    .build();

            PagedResult<OutboxEntrySummary> page = await(service.list(query, PageCursor.first(1)));
            PagedResult<OutboxEntrySummary> next =
                    await(service.list(query, PageCursor.fromToken(page.nextCursorToken())));

            assertEquals(List.of(first), idsOf(page));
            assertEquals(List.of(second), idsOf(next));
        }
    }

    @Nested
    @DisplayName("list: scope selection on the query")
    class ScopeSelection {

        private long acme;
        private long upper;
        private long globex;
        private long standard;

        @BeforeEach
        void seedScopes() throws SQLException {
            acme = fixture.seed().scopeKey("acme").destination("x").insert();
            upper = fixture.seed().scopeKey("ACME").destination("x").insert();
            globex = fixture.seed().scopeKey("globex").destination("x").insert();
            standard = fixture.seed().scopeKey("default").destination("x").insert();
        }

        private OutboxQuery all() {
            return deadLetters().build();
        }

        private Set<Long> visible(OutboxQuery query) throws Exception {
            return new HashSet<>(listIds(query));
        }

        @Test
        @DisplayName("one key lists only the entries of that exact, case-sensitive scope")
        void oneExactScope() throws Exception {
            OutboxQuery query = all();

            assertEquals(Set.of(acme), visible(query.withScopeKey("acme")));
            assertEquals(Set.of(upper), visible(query.withScopeKey("ACME")));
            assertEquals(Set.of(acme, upper, globex, standard), visible(query));
        }

        @Test
        @DisplayName("several keys page through their entries once each, with the other criteria kept")
        void severalScopesPaged() throws Exception {
            fixture.seed().scopeKey("acme").destination("y").insert();
            OutboxQuery query = deadLetters()
                    .destination("x")
                    .sort(OutboxSort.CREATED_AT_ASC)
                    .build()
                    .withScopeKeys(Set.of("acme", "globex"));

            List<Long> ids = new ArrayList<>();
            PagedResult<OutboxEntrySummary> page = await(service.list(query, PageCursor.first(1)));
            ids.addAll(idsOf(page));
            while (page.nextCursorToken() != null) {
                assertTrue(ids.size() < 10, "paging does not end");
                page = await(service.list(query, PageCursor.fromToken(page.nextCursorToken())));
                ids.addAll(idsOf(page));
            }

            assertEquals(List.of(acme, globex), ids);
            assertEquals("x", query.destination());
            assertEquals(OutboxSort.CREATED_AT_ASC, query.sort());
        }

        @Test
        @DisplayName("null lists every scope and an empty set lists nothing")
        void nullAndEmpty() throws Exception {
            OutboxQuery query = all();

            assertEquals(Set.of(acme, upper, globex, standard), visible(query.withScopeKeys(null)));
            assertEquals(Set.of(acme, upper, globex, standard), visible(query.withScopeKey(null)));
            assertEquals(Set.of(), visible(query.withScopeKeys(Set.of())));
        }

        @Test
        @DisplayName("a selection does not limit detail or payload reads by id")
        void identifierReadsAreUnscoped() throws Exception {
            assertEquals(List.of(acme), listIds(all().withScopeKey("acme")));

            assertEquals("globex", await(service.getById(globex)).orElseThrow().scopeKey());
            assertEquals(globex, await(service.getPayload(globex)).orElseThrow().entryId());
        }
    }

    @Nested
    @DisplayName("list: state filter")
    class StateFilter {

        @Test
        @DisplayName("a large pending backlog is listed newest first in a bounded page")
        void largePendingBacklog() throws Exception {
            fixture.exec("INSERT INTO outbox (carrier_id, aggregate_type, aggregate_id, event_type, destination,"
                    + " destination_type, payload, headers, metadata, available_at, state, attempt, max_attempts,"
                    + " created_at, updated_at, scope_key)"
                    + " SELECT gen_random_uuid(), 'Order', 'o-' || n, 'order.created', 'orders.target', 'SERVICE',"
                    + " '{}'::jsonb, '{}'::jsonb, '{}'::jsonb, now(), 'PENDING', 0, 20,"
                    + " timestamptz '2026-01-01' + n * interval '1 second',"
                    + " timestamptz '2026-01-01' + n * interval '1 second', 'default'"
                    + " FROM generate_series(1, 20000) AS n");
            long newest = fixture.longValue("SELECT max(id) FROM outbox");

            List<OutboxEntrySummary> page = await(
                            service.list(OutboxQuery.inStates(OutboxEntryState.PENDING), PageCursor.first(50)))
                    .items();

            assertEquals(50, page.size());
            assertEquals(newest, page.get(0).entryId());
            for (int i = 1; i < page.size(); i++) {
                assertEquals(newest - i, page.get(i).entryId());
            }
        }

        @Test
        @DisplayName("a single state lists exactly the entries in that state, for each of the four listable states")
        void singleState() throws Exception {
            for (OutboxEntryState state : OutboxEntryState.values()) {
                fixture.seed().state(state.name()).insert();
            }

            for (OutboxEntryState state : listable()) {
                List<OutboxEntrySummary> items =
                        await(service.list(OutboxQuery.inStates(state), ALL)).items();

                assertEquals(1, items.size(), state.name());
                assertEquals(state, items.get(0).state());
            }
        }

        @Test
        @DisplayName("several states list the union, and nothing in a state that was not asked for")
        void severalStates() throws Exception {
            long pending = fixture.seed().state("PENDING").insert();
            fixture.seed().state("PROCESSING").insert();
            fixture.seed().state("PUBLISHED").insert();
            long dead = fixture.seed().state("DEAD_LETTER").insert();
            long discarded = fixture.seed().state("DISCARDED").insert();

            List<Long> ids = listIds(OutboxQuery.inStates(
                    OutboxEntryState.DISCARDED, OutboxEntryState.PENDING, OutboxEntryState.DEAD_LETTER));

            assertEquals(java.util.Set.of(pending, dead, discarded), java.util.Set.copyOf(ids));
            assertEquals(3, ids.size());
        }

        @Test
        @DisplayName("every listable state at once lists every entry except the published one")
        void everyState() throws Exception {
            for (OutboxEntryState state : OutboxEntryState.values()) {
                fixture.seed().state(state.name()).insert();
            }

            List<OutboxEntrySummary> items = await(
                            service.list(OutboxQuery.inStates(listable().toArray(OutboxEntryState[]::new)), ALL))
                    .items();

            assertEquals(4, items.size());
            assertEquals(
                    java.util.Set.copyOf(listable()),
                    items.stream().map(OutboxEntrySummary::state).collect(java.util.stream.Collectors.toSet()));
        }

        @Test
        @DisplayName("a summary carries every listed column and none of the content")
        void summaryColumns() throws Exception {
            long id = fixture.seed().insert();

            List<OutboxEntrySummary> items =
                    await(service.list(deadLetters().build(), ALL)).items();

            assertEquals(
                    List.of(new OutboxEntrySummary(
                            id,
                            OutboxEntryState.DEAD_LETTER,
                            DestinationType.SERVICE,
                            "orders.target",
                            "order.created",
                            "Order",
                            "order-1",
                            "scope-a",
                            5,
                            7,
                            "java.io.IOException",
                            BASE,
                            BASE.plusSeconds(100))),
                    items);
        }

        @Test
        @DisplayName("nullable columns read as null")
        void nullableColumns() throws Exception {
            fixture.seed().aggregate(null, null).errorType(null).insert();

            OutboxEntrySummary summary =
                    await(service.list(deadLetters().build(), ALL)).items().get(0);

            assertNull(summary.aggregateType());
            assertNull(summary.aggregateId());
            assertNull(summary.errorType());
        }

        @Test
        @DisplayName("an empty table lists an empty page with no neighbours")
        void emptyTable() throws Exception {
            PagedResult<OutboxEntrySummary> page =
                    await(service.list(deadLetters().build(), ALL));

            assertTrue(page.items().isEmpty());
            assertFalse(page.hasMore());
            assertFalse(page.hasPrevious());
        }
    }

    // --- Listing: other filters ---

    @Nested
    @DisplayName("list: filters")
    class Filters {

        @Test
        @DisplayName("destination type matches built-in and custom types")
        void destinationType() throws Exception {
            long service = fixture.seed().destinationType("SERVICE").insert();
            long kafka = fixture.seed().destinationType("KAFKA").insert();
            long custom = fixture.seed().destinationType("CUSTOM_X").insert();

            assertEquals(
                    List.of(service),
                    listIds(deadLetters()
                            .destinationType(DestinationType.SERVICE)
                            .build()));
            assertEquals(
                    List.of(kafka),
                    listIds(deadLetters().destinationType(DestinationType.KAFKA).build()));
            assertEquals(
                    List.of(custom),
                    listIds(deadLetters()
                            .destinationType(DestinationType.of("CUSTOM_X"))
                            .build()));
            assertEquals(
                    List.of(),
                    listIds(deadLetters()
                            .destinationType(DestinationType.DELAYED_JOB)
                            .build()));
        }

        @Test
        @DisplayName("destination matches the whole value, case-sensitively, and treats % and _ literally")
        void destination() throws Exception {
            long literal = fixture.seed().destination("a%b").insert();
            fixture.seed().destination("axb").insert();
            long underscore = fixture.seed().destination("a_b").insert();
            fixture.seed().destination("A%B").insert();
            fixture.seed().destination("a%b2").insert();
            fixture.seed().destination("xa%b").insert();

            assertEquals(
                    List.of(literal), listIds(deadLetters().destination("a%b").build()));
            assertEquals(
                    List.of(underscore),
                    listIds(deadLetters().destination("a_b").build()));
            assertEquals(List.of(), listIds(deadLetters().destination("a").build()));
        }

        @Test
        @DisplayName("event type matches the whole value")
        void eventType() throws Exception {
            long created = fixture.seed().eventType("order.created").insert();
            fixture.seed().eventType("order.created.v2").insert();
            fixture.seed().eventType("order.cancelled").insert();

            assertEquals(
                    List.of(created),
                    listIds(deadLetters().eventType("order.created").build()));
        }

        @Test
        @DisplayName("aggregate type matches the whole value and never matches an entry without an aggregate")
        void aggregateType() throws Exception {
            long order = fixture.seed().aggregate("Order", "o-1").insert();
            fixture.seed().aggregate("OrderLine", "o-1").insert();
            fixture.seed().aggregate(null, null).insert();

            assertEquals(
                    List.of(order), listIds(deadLetters().aggregateType("Order").build()));
        }

        @Test
        @DisplayName("aggregate id matches the whole value and never matches an entry without an aggregate")
        void aggregateId() throws Exception {
            long first = fixture.seed().aggregate("Order", "o-1").insert();
            fixture.seed().aggregate("Order", "o-10").insert();
            fixture.seed().aggregate(null, null).insert();

            assertEquals(
                    List.of(first), listIds(deadLetters().aggregateId("o-1").build()));
        }

        @Test
        @DisplayName("filters combine with AND, and with the state filter")
        void combined() throws Exception {
            long match = fixture.seed()
                    .destination("d1")
                    .eventType("e1")
                    .aggregate("T", "a1")
                    .insert();
            fixture.seed()
                    .destination("d1")
                    .eventType("e2")
                    .aggregate("T", "a1")
                    .insert();
            fixture.seed()
                    .destination("d2")
                    .eventType("e1")
                    .aggregate("T", "a1")
                    .insert();
            fixture.seed()
                    .destination("d1")
                    .eventType("e1")
                    .aggregate("T", "a2")
                    .insert();
            fixture.seed()
                    .state("PENDING")
                    .destination("d1")
                    .eventType("e1")
                    .aggregate("T", "a1")
                    .insert();

            assertEquals(
                    List.of(match),
                    listIds(deadLetters()
                            .destinationType(DestinationType.SERVICE)
                            .destination("d1")
                            .eventType("e1")
                            .aggregateType("T")
                            .aggregateId("a1")
                            .build()));
        }

        @Test
        @DisplayName("text filters that contain quotes are bound as values and match only themselves")
        void quotesAreValues() throws Exception {
            long quoted = fixture.seed().destination("it's \"x\"").insert();
            fixture.seed().destination("other").insert();

            assertEquals(
                    List.of(quoted),
                    listIds(deadLetters().destination("it's \"x\"").build()));
            assertEquals(
                    List.of(), listIds(deadLetters().destination("x' OR '1'='1").build()));
        }
    }

    // --- Listing: time ranges ---

    @Nested
    @DisplayName("list: time ranges")
    class TimeRanges {

        private long[] seedCreatedAtZeroTenTwenty() throws SQLException {
            return new long[] {
                fixture.seed().created(BASE).insert(),
                fixture.seed().created(BASE.plusSeconds(10)).insert(),
                fixture.seed().created(BASE.plusSeconds(20)).insert()
            };
        }

        private long[] seedUpdatedAtZeroTenTwenty() throws SQLException {
            return new long[] {
                fixture.seed().updated(BASE).insert(),
                fixture.seed().updated(BASE.plusSeconds(10)).insert(),
                fixture.seed().updated(BASE.plusSeconds(20)).insert()
            };
        }

        private List<Long> asc(OutboxQuery.OutboxQueryBuilder builder, OutboxSort sort) throws Exception {
            return listIds(builder.sort(sort).build());
        }

        @Test
        @DisplayName("created range: the start is inclusive and the end is exclusive")
        void createdRange() throws Exception {
            long[] ids = seedCreatedAtZeroTenTwenty();

            assertEquals(
                    List.of(ids[1], ids[2]),
                    asc(deadLetters().createdFrom(BASE.plusSeconds(10)), OutboxSort.CREATED_AT_ASC));
            assertEquals(
                    List.of(ids[0], ids[1]),
                    asc(deadLetters().createdBefore(BASE.plusSeconds(20)), OutboxSort.CREATED_AT_ASC));
            assertEquals(
                    List.of(ids[1]),
                    asc(
                            deadLetters().createdFrom(BASE.plusSeconds(10)).createdBefore(BASE.plusSeconds(20)),
                            OutboxSort.CREATED_AT_ASC));
            assertEquals(
                    List.of(ids[0]),
                    asc(
                            deadLetters().createdFrom(BASE).createdBefore(BASE.plusSeconds(10)),
                            OutboxSort.CREATED_AT_ASC));
            assertEquals(List.of(), asc(deadLetters().createdFrom(BASE.plusSeconds(21)), OutboxSort.CREATED_AT_ASC));
        }

        @Test
        @DisplayName("updated range: the start is inclusive and the end is exclusive")
        void updatedRange() throws Exception {
            long[] ids = seedUpdatedAtZeroTenTwenty();

            assertEquals(
                    List.of(ids[1], ids[2]),
                    asc(deadLetters().updatedFrom(BASE.plusSeconds(10)), OutboxSort.UPDATED_AT_ASC));
            assertEquals(
                    List.of(ids[0], ids[1]),
                    asc(deadLetters().updatedBefore(BASE.plusSeconds(20)), OutboxSort.UPDATED_AT_ASC));
            assertEquals(
                    List.of(ids[1]),
                    asc(
                            deadLetters().updatedFrom(BASE.plusSeconds(10)).updatedBefore(BASE.plusSeconds(20)),
                            OutboxSort.UPDATED_AT_ASC));
            assertEquals(List.of(), asc(deadLetters().updatedFrom(BASE.plusSeconds(21)), OutboxSort.UPDATED_AT_ASC));
        }

        @Test
        @DisplayName("the created range reads created_at and the updated range reads updated_at")
        void rangesReadTheirOwnColumn() throws Exception {
            long early =
                    fixture.seed().created(BASE).updated(BASE.plusSeconds(100)).insert();
            long late =
                    fixture.seed().created(BASE.plusSeconds(100)).updated(BASE).insert();

            assertEquals(
                    List.of(late),
                    listIds(deadLetters().createdFrom(BASE.plusSeconds(50)).build()));
            assertEquals(
                    List.of(early),
                    listIds(deadLetters().updatedFrom(BASE.plusSeconds(50)).build()));
            assertEquals(
                    List.of(early),
                    listIds(deadLetters().createdBefore(BASE.plusSeconds(50)).build()));
            assertEquals(
                    List.of(late),
                    listIds(deadLetters().updatedBefore(BASE.plusSeconds(50)).build()));
        }

        @Test
        @DisplayName("an instant with microsecond precision is compared exactly")
        void microsecondPrecision() throws Exception {
            Instant exact = BASE.plusNanos(123_456_000);
            long id = fixture.seed().updated(exact).insert();

            assertEquals(List.of(id), listIds(deadLetters().updatedFrom(exact).build()));
            assertEquals(List.of(), listIds(deadLetters().updatedBefore(exact).build()));
            assertEquals(
                    List.of(),
                    listIds(deadLetters().updatedFrom(exact.plusNanos(1_000)).build()));
        }
    }

    // --- Listing: order and paging ---

    @Nested
    @DisplayName("list: order and paging")
    class OrderAndPaging {

        @Test
        @DisplayName("all four orders sort by their timestamp and break ties by id in the same direction")
        void allOrders() throws Exception {
            // ids 1..4; created: 30, 10, 20, 10; updated: 5, 15, 15, 25
            long one = fixture.seed()
                    .created(BASE.plusSeconds(30))
                    .updated(BASE.plusSeconds(5))
                    .insert();
            long two = fixture.seed()
                    .created(BASE.plusSeconds(10))
                    .updated(BASE.plusSeconds(15))
                    .insert();
            long three = fixture.seed()
                    .created(BASE.plusSeconds(20))
                    .updated(BASE.plusSeconds(15))
                    .insert();
            long four = fixture.seed()
                    .created(BASE.plusSeconds(10))
                    .updated(BASE.plusSeconds(25))
                    .insert();

            assertEquals(
                    List.of(one, three, four, two),
                    listIds(deadLetters().sort(OutboxSort.CREATED_AT_DESC).build()));
            assertEquals(
                    List.of(two, four, three, one),
                    listIds(deadLetters().sort(OutboxSort.CREATED_AT_ASC).build()));
            assertEquals(
                    List.of(four, three, two, one),
                    listIds(deadLetters().sort(OutboxSort.UPDATED_AT_DESC).build()));
            assertEquals(
                    List.of(one, two, three, four),
                    listIds(deadLetters().sort(OutboxSort.UPDATED_AT_ASC).build()));
        }

        @Test
        @DisplayName("without a sort the listing is most recently updated first")
        void defaultOrder() throws Exception {
            long old = fixture.seed().updated(BASE.plusSeconds(1)).insert();
            long recent = fixture.seed().updated(BASE.plusSeconds(2)).insert();

            assertEquals(List.of(recent, old), listIds(deadLetters().build()));
        }

        @Test
        @DisplayName("forward paging over entries that share one timestamp visits each entry once, in every order")
        void forwardPagingOverTies() throws Exception {
            List<Long> ids = new ArrayList<>();
            for (int i = 0; i < 7; i++) {
                ids.add(fixture.seed().insert());
            }
            List<Long> ascending = ids;
            List<Long> descending = new ArrayList<>(ids).reversed();

            for (OutboxSort sort : OutboxSort.values()) {
                List<Long> expected = sort.ascending() ? ascending : descending;
                OutboxQuery query = deadLetters().sort(sort).build();

                PagedResult<OutboxEntrySummary> first = await(service.list(query, PageCursor.first(3)));
                assertEquals(expected.subList(0, 3), idsOf(first), sort.name());
                assertTrue(first.hasMore(), sort.name());
                assertFalse(first.hasPrevious(), sort.name());

                PagedResult<OutboxEntrySummary> second =
                        await(service.list(query, PageCursor.fromToken(first.nextCursorToken())));
                assertEquals(expected.subList(3, 6), idsOf(second), sort.name());
                assertTrue(second.hasMore(), sort.name());
                assertTrue(second.hasPrevious(), sort.name());

                PagedResult<OutboxEntrySummary> third =
                        await(service.list(query, PageCursor.fromToken(second.nextCursorToken())));
                assertEquals(expected.subList(6, 7), idsOf(third), sort.name());
                assertFalse(third.hasMore(), sort.name());
                assertTrue(third.hasPrevious(), sort.name());
            }
        }

        @Test
        @DisplayName("backward paging returns the preceding page in listing order, in every order")
        void backwardPagingOverTies() throws Exception {
            List<Long> ids = new ArrayList<>();
            for (int i = 0; i < 7; i++) {
                ids.add(fixture.seed().insert());
            }
            List<Long> descending = new ArrayList<>(ids).reversed();

            for (OutboxSort sort : OutboxSort.values()) {
                List<Long> expected = sort.ascending() ? ids : descending;
                OutboxQuery query = deadLetters().sort(sort).build();
                PagedResult<OutboxEntrySummary> first = await(service.list(query, PageCursor.first(3)));
                PagedResult<OutboxEntrySummary> second =
                        await(service.list(query, PageCursor.fromToken(first.nextCursorToken())));
                PagedResult<OutboxEntrySummary> third =
                        await(service.list(query, PageCursor.fromToken(second.nextCursorToken())));

                PagedResult<OutboxEntrySummary> backToSecond =
                        await(service.list(query, PageCursor.fromToken(third.previousCursorToken())));
                assertEquals(expected.subList(3, 6), idsOf(backToSecond), sort.name());
                assertTrue(backToSecond.hasMore(), sort.name());
                assertTrue(backToSecond.hasPrevious(), sort.name());

                PagedResult<OutboxEntrySummary> backToFirst =
                        await(service.list(query, PageCursor.fromToken(backToSecond.previousCursorToken())));
                assertEquals(expected.subList(0, 3), idsOf(backToFirst), sort.name());
                assertTrue(backToFirst.hasMore(), sort.name());
                assertFalse(backToFirst.hasPrevious(), sort.name());
            }
        }

        @Test
        @DisplayName("paging with distinct and tied timestamps mixed keeps one total order across page boundaries")
        void pagingOverMixedTimestamps() throws Exception {
            // updated: 1, 2, 2, 2, 3, 3, 4 (ids ascending)
            long[] seconds = {1, 2, 2, 2, 3, 3, 4};
            List<Long> ids = new ArrayList<>();
            for (long second : seconds) {
                ids.add(fixture.seed().updated(BASE.plusSeconds(second)).insert());
            }
            OutboxQuery query = deadLetters().sort(OutboxSort.UPDATED_AT_DESC).build();
            List<Long> visited = new ArrayList<>();

            PagedResult<OutboxEntrySummary> page = await(service.list(query, PageCursor.first(2)));
            visited.addAll(idsOf(page));
            while (page.hasMore()) {
                page = await(service.list(query, PageCursor.fromToken(page.nextCursorToken())));
                visited.addAll(idsOf(page));
            }

            assertEquals(ids.reversed(), visited);
        }

        @Test
        @DisplayName("a result that exactly fills the last page reports no further page")
        void exactFit() throws Exception {
            for (int i = 0; i < 6; i++) {
                fixture.seed().insert();
            }
            OutboxQuery query = deadLetters().build();

            PagedResult<OutboxEntrySummary> first = await(service.list(query, PageCursor.first(3)));
            PagedResult<OutboxEntrySummary> second =
                    await(service.list(query, PageCursor.fromToken(first.nextCursorToken())));

            assertEquals(3, second.size());
            assertFalse(second.hasMore());
        }

        @Test
        @DisplayName("page sizes 1 and 200 are accepted")
        void pageSizeBounds() throws Exception {
            fixture.seed().insert();
            fixture.seed().insert();

            PagedResult<OutboxEntrySummary> one =
                    await(service.list(deadLetters().build(), PageCursor.first(1)));
            PagedResult<OutboxEntrySummary> max =
                    await(service.list(deadLetters().build(), PageCursor.first(200)));

            assertEquals(1, one.size());
            assertTrue(one.hasMore());
            assertEquals(2, max.size());
        }

        @Test
        @DisplayName("a page size above 200 is rejected without touching the database")
        void pageSizeTooLarge() throws Exception {
            fixture.seed().insert();

            Throwable failure = failureOf(recordedService.list(deadLetters().build(), PageCursor.first(201)));

            assertEquals(
                    "page size must be between 1 and 200",
                    assertInstanceOf(ValidationException.class, failure).getMessage());
            assertTrue(recording.statements().isEmpty());
        }

        @Test
        @DisplayName("a backward cursor with a page size above 200 is rejected as well")
        void backwardPageSizeTooLarge() {
            PageCursor cursor = PageCursor.of(List.of(Instant.now(), 5L), 500, true);

            Throwable failure = failureOf(service.list(deadLetters().build(), cursor));

            assertInstanceOf(ValidationException.class, failure);
        }

        @Test
        @DisplayName("an absent query or cursor is rejected")
        void nullArguments() {
            Throwable noQuery = failureOf(service.list(null, ALL));
            Throwable noCursor = failureOf(service.list(deadLetters().build(), null));
            Throwable neither = failureOf(service.list(null, null));

            for (Throwable failure : List.of(noQuery, noCursor, neither)) {
                assertEquals(
                        "query and cursor must not be null",
                        assertInstanceOf(ValidationException.class, failure).getMessage());
            }
        }
    }

    // --- Projections ---

    @Nested
    @DisplayName("list: cursors")
    class Cursors {

        private static final String FOREIGN = "cursor does not belong to an outbox listing";
        private final OffsetDateTime at = BASE.atOffset(ZoneOffset.UTC);

        private void assertRejected(List<Object> keyset, boolean backward) {
            recording.clear();

            Throwable failure =
                    failureOf(recordedService.list(deadLetters().build(), PageCursor.of(keyset, 10, backward)));

            assertEquals(
                    FOREIGN,
                    assertInstanceOf(ValidationException.class, failure).getMessage());
            assertTrue(recording.statements().isEmpty(), "no statement ran for " + keyset);
        }

        @Test
        @DisplayName("a keyset that is not exactly a timestamp and an id is rejected before any statement runs")
        void foreignKeysetsAreRejected() {
            List<List<Object>> foreign = List.of(
                    List.of(5L),
                    List.of(at),
                    List.of(at, 5L, 1L),
                    List.of(at, 5L, at),
                    List.of("2026-01-01T00:00:00Z", 5L),
                    List.of(5L, 5L),
                    List.of(at, "5"),
                    List.of(at, 5),
                    List.of(at, at),
                    List.of(BASE, 5L),
                    java.util.Arrays.asList(null, 5L),
                    java.util.Arrays.asList(at, null));

            for (List<Object> keyset : foreign) {
                assertRejected(keyset, false);
                assertRejected(keyset, true);
            }
        }

        @Test
        @DisplayName("a keyset of a timestamp and an id is accepted and runs a statement")
        void matchingKeysetIsAccepted() throws Exception {
            long id = fixture.seed().updated(BASE.minusSeconds(10)).insert();
            recording.clear();

            PagedResult<OutboxEntrySummary> page =
                    await(recordedService.list(deadLetters().build(), PageCursor.of(List.of(at, 1_000L), 10, false)));

            assertEquals(List.of(id), idsOf(page));
            assertEquals(1, recording.statements().size());
        }

        @Test
        @DisplayName("tokens from a created_at and an updated_at listing carry such a keyset and keep paging")
        void realTokensStillWork() throws Exception {
            for (int i = 0; i < 5; i++) {
                fixture.seed().insert();
            }

            for (OutboxSort sort : List.of(OutboxSort.CREATED_AT_DESC, OutboxSort.UPDATED_AT_ASC)) {
                OutboxQuery query = deadLetters().sort(sort).build();
                PagedResult<OutboxEntrySummary> first = await(recordedService.list(query, PageCursor.first(2)));
                PageCursor next = PageCursor.fromToken(first.nextCursorToken());
                recording.clear();

                PagedResult<OutboxEntrySummary> second = await(recordedService.list(query, next));
                PageCursor back = PageCursor.fromToken(second.previousCursorToken());
                PagedResult<OutboxEntrySummary> again = await(recordedService.list(query, back));

                assertEquals(2, next.keysetValues().size(), sort.name());
                assertInstanceOf(OffsetDateTime.class, next.keysetValues().get(0), sort.name());
                assertInstanceOf(Long.class, next.keysetValues().get(1), sort.name());
                assertEquals(2, second.size(), sort.name());
                assertEquals(idsOf(first), idsOf(again), sort.name());
                assertEquals(2, recording.statements().size(), sort.name());
            }
        }
    }

    @Nested
    @DisplayName("list: states without a listing index")
    class UnindexedStates {

        private record Row(long id, Instant created, Instant updated) {}

        private List<Row> seed(OutboxEntryState state) throws SQLException {
            // created: 3, 1, 2, 1, 3, 2 and updated: 6, 6, 5, 4, 4, 5 seconds, so every sort has ties
            long[] created = {3, 1, 2, 1, 3, 2};
            long[] updated = {6, 6, 5, 4, 4, 5};
            List<Row> rows = new ArrayList<>();
            for (int i = 0; i < created.length; i++) {
                Instant c = BASE.plusSeconds(created[i]);
                Instant u = BASE.plusSeconds(updated[i]);
                rows.add(new Row(
                        fixture.seed().state(state.name()).created(c).updated(u).insert(), c, u));
            }
            return rows;
        }

        private static List<Long> expected(List<Row> rows, OutboxSort sort) {
            java.util.Comparator<Row> byTime = sort.column().equals("created_at")
                    ? java.util.Comparator.comparing(Row::created)
                    : java.util.Comparator.comparing(Row::updated);
            java.util.Comparator<Row> order = byTime.thenComparingLong(Row::id);
            return rows.stream()
                    .sorted(sort.ascending() ? order : order.reversed())
                    .map(Row::id)
                    .toList();
        }

        @Test
        @DisplayName("pending and processing entries list correctly in every order, alone and together")
        void listsCorrectlyInEveryOrder() throws Exception {
            List<Row> pending = seed(OutboxEntryState.PENDING);
            List<Row> processing = seed(OutboxEntryState.PROCESSING);
            seed(OutboxEntryState.PUBLISHED);
            List<Row> dead = seed(OutboxEntryState.DEAD_LETTER);
            List<Row> all = new ArrayList<>(pending);
            all.addAll(processing);
            all.addAll(dead);

            for (OutboxSort sort : OutboxSort.values()) {
                assertEquals(
                        expected(pending, sort),
                        listIds(OutboxQuery.builder()
                                .states(java.util.Set.of(OutboxEntryState.PENDING))
                                .sort(sort)
                                .build()),
                        "PENDING " + sort);
                assertEquals(
                        expected(processing, sort),
                        listIds(OutboxQuery.builder()
                                .states(java.util.Set.of(OutboxEntryState.PROCESSING))
                                .sort(sort)
                                .build()),
                        "PROCESSING " + sort);
                assertEquals(
                        expected(all, sort),
                        listIds(OutboxQuery.builder()
                                .states(java.util.Set.of(
                                        OutboxEntryState.PENDING,
                                        OutboxEntryState.PROCESSING,
                                        OutboxEntryState.DEAD_LETTER))
                                .sort(sort)
                                .build()),
                        "PENDING+PROCESSING+DEAD_LETTER " + sort);
            }
        }

        @Test
        @DisplayName("paging through pending entries visits each once, forward and back")
        void pagesThroughPending() throws Exception {
            List<Row> pending = seed(OutboxEntryState.PENDING);
            seed(OutboxEntryState.PUBLISHED);
            OutboxQuery query = OutboxQuery.builder()
                    .states(java.util.Set.of(OutboxEntryState.PENDING))
                    .sort(OutboxSort.CREATED_AT_ASC)
                    .build();
            List<Long> expected = expected(pending, OutboxSort.CREATED_AT_ASC);

            PagedResult<OutboxEntrySummary> first = await(service.list(query, PageCursor.first(4)));
            PagedResult<OutboxEntrySummary> second =
                    await(service.list(query, PageCursor.fromToken(first.nextCursorToken())));
            PagedResult<OutboxEntrySummary> back =
                    await(service.list(query, PageCursor.fromToken(second.previousCursorToken())));

            assertEquals(expected.subList(0, 4), idsOf(first));
            assertEquals(expected.subList(4, 6), idsOf(second));
            assertFalse(second.hasMore());
            assertEquals(idsOf(first), idsOf(back));
        }
    }

    @Nested
    @DisplayName("statements never select content")
    class Projections {

        private static final List<String> NEVER_SELECTED =
                List.of("payload", "headers", "metadata", "carrier_id", "last_error");

        private void assertNoneReferenced(String sql) {
            for (String column : NEVER_SELECTED) {
                assertFalse(sql.contains(column), "must not reference " + column + ": " + sql);
            }
        }

        @Test
        @DisplayName(
                "the list and detail statements reference no payload, headers, metadata, carrier or last error column")
        void listAndDetail() throws Exception {
            long id = fixture.seed().insert();

            await(recordedService.list(deadLetters().aggregateId("order-1").build(), ALL));
            await(recordedService.getById(id));

            List<RecordingPool.Statement> statements = recording.statements();
            assertEquals(2, statements.size());
            for (RecordingPool.Statement statement : statements) {
                assertNoneReferenced(statement.sql());
                assertFalse(statement.results().isEmpty());
                for (var rows : statement.results()) {
                    for (String column : rows.columnsNames()) {
                        assertFalse(NEVER_SELECTED.contains(column), "returned column " + column);
                    }
                }
            }
        }

        @Test
        @DisplayName("filter values are bound parameters, never part of the statement text")
        void filtersAreBound() throws Exception {
            fixture.seed().insert();

            await(recordedService.list(
                    deadLetters()
                            .destination("distinct-destination-value")
                            .eventType("distinct-event-value")
                            .aggregateType("distinct-type-value")
                            .aggregateId("distinct-id-value")
                            .build(),
                    ALL));

            String sql = recording.statements().get(0).sql();
            assertFalse(sql.contains("distinct-"), sql);
        }

        @Test
        @DisplayName("the state filter is a literal predicate so a partial index can serve it")
        void stateIsLiteral() throws Exception {
            await(recordedService.list(OutboxQuery.inStates(OutboxEntryState.DISCARDED), ALL));
            await(recordedService.list(
                    OutboxQuery.inStates(OutboxEntryState.DEAD_LETTER, OutboxEntryState.PENDING), ALL));

            List<RecordingPool.Statement> statements = recording.statements();
            assertTrue(
                    statements.get(0).sql().contains("state = 'DISCARDED'"),
                    statements.get(0).sql());
            assertTrue(
                    statements.get(1).sql().contains("state IN ('PENDING', 'DEAD_LETTER')"),
                    statements.get(1).sql());
        }
    }

    // --- Detail ---

    @Nested
    @DisplayName("getById")
    class Detail {

        @Test
        @DisplayName(
                "reads the entry in every state with the scheduling and failure columns, and the lease only while processing")
        void everyState() throws Exception {
            for (OutboxEntryState state : OutboxEntryState.values()) {
                Instant publishedAt = state == OutboxEntryState.PUBLISHED ? BASE.plusSeconds(50) : null;
                long id = fixture.seed()
                        .state(state.name())
                        .published(publishedAt)
                        .insert();

                Optional<OutboxEntryDetail> detail = await(service.getById(id));

                assertEquals(
                        Optional.of(new OutboxEntryDetail(
                                id,
                                state,
                                DestinationType.SERVICE,
                                "orders.target",
                                "order.created",
                                "Order",
                                "order-1",
                                "scope-a",
                                5,
                                7,
                                "java.io.IOException",
                                BASE,
                                BASE.plusSeconds(100),
                                BASE.plusSeconds(7),
                                BASE.plusSeconds(5),
                                publishedAt,
                                state == OutboxEntryState.PROCESSING ? BASE.plusSeconds(6) : null,
                                state == OutboxEntryState.PROCESSING ? "node-1" : null)),
                        detail,
                        state.name());
            }
        }

        @Test
        @DisplayName("a published entry, which cannot be listed, is still read by id and by payload")
        void publishedEntryIsReadableById() throws Exception {
            long id = fixture.seed()
                    .state("PUBLISHED")
                    .published(BASE.plusSeconds(50))
                    .insert();

            OutboxEntryDetail detail = await(service.getById(id)).orElseThrow();
            OutboxEntryPayload payload = await(service.getPayload(id)).orElseThrow();

            assertEquals(OutboxEntryState.PUBLISHED, detail.state());
            assertEquals(BASE.plusSeconds(50), detail.publishedAt());
            assertEquals(id, payload.entryId());
            assertEquals(Map.of("traceparent", "abc", "tenant", "t-1"), payload.headers());
        }

        @Test
        @DisplayName("absent optional columns read as null")
        void nulls() throws Exception {
            long id = fixture.seed()
                    .state("PENDING")
                    .aggregate(null, null)
                    .scheduledNull()
                    .unclaimed()
                    .lastError(null)
                    .errorType(null)
                    .attempts(0, 20)
                    .insert();

            OutboxEntryDetail detail = await(service.getById(id)).orElseThrow();

            assertNull(detail.aggregateType());
            assertNull(detail.aggregateId());
            assertNull(detail.scheduledAt());
            assertNull(detail.publishedAt());
            assertNull(detail.claimedAt());
            assertNull(detail.claimedBy());
            assertNull(detail.errorType());
            assertEquals(0, detail.attempt());
            assertEquals(20, detail.maxAttempts());
        }

        @Test
        @DisplayName("an unknown id reads as empty")
        void unknown() throws Exception {
            assertEquals(Optional.empty(), await(service.getById(999_999)));
        }

        @Test
        @DisplayName("a non-positive id is rejected")
        void nonPositive() {
            assertEquals(
                    "entryId must be positive",
                    assertInstanceOf(ValidationException.class, failureOf(service.getById(0)))
                            .getMessage());
            assertEquals(
                    "entryId must be positive",
                    assertInstanceOf(ValidationException.class, failureOf(service.getById(-5)))
                            .getMessage());
        }
    }

    // --- Payload ---

    @Nested
    @DisplayName("getPayload")
    class Payload {

        private PgOutboxQueryService withLimit(int maxPayloadBytes, RecordingPool pool) {
            return new PgOutboxQueryService(
                    pool == null ? fixture.pool() : pool.pool(),
                    new PgDbExceptionMapper(),
                    DbSchemas.empty(),
                    new OutboxQueryConfig(maxPayloadBytes));
        }

        private long storedBytes(long id) throws SQLException {
            return fixture.longValue(
                    "SELECT octet_length(payload::text) + COALESCE(octet_length(headers::text), 0)"
                            + " FROM outbox WHERE id = ?",
                    id);
        }

        @Test
        @DisplayName("returns the stored payload JSON and the application headers, in every state")
        void everyState() throws Exception {
            for (OutboxEntryState state : OutboxEntryState.values()) {
                long id = fixture.seed().state(state.name()).insert();

                OutboxEntryPayload payload = await(service.getPayload(id)).orElseThrow();

                assertEquals(id, payload.entryId(), state.name());
                assertEquals(
                        fixture.string("SELECT payload::text FROM outbox WHERE id = ?", id), payload.payloadJson());
                assertEquals(
                        new JsonObject("{\"orderId\": 1, \"note\": \"café\"}"), new JsonObject(payload.payloadJson()));
                assertEquals(Map.of("traceparent", "abc", "tenant", "t-1"), payload.headers(), state.name());
            }
        }

        @Test
        @DisplayName("an entry without headers has an empty header map")
        void noHeaders() throws Exception {
            long id = fixture.seed().headers(null).insert();

            OutboxEntryPayload payload = await(service.getPayload(id)).orElseThrow();

            assertTrue(payload.headers().isEmpty());
            assertEquals(new JsonObject("{\"orderId\": 1, \"note\": \"café\"}"), new JsonObject(payload.payloadJson()));
        }

        @Test
        @DisplayName("header values that are not strings are rendered as text and a JSON null header is left out")
        void nonStringHeaders() throws Exception {
            long id = fixture.seed()
                    .headers("{\"a\": \"x\", \"n\": 5, \"b\": true, \"z\": null}")
                    .insert();

            OutboxEntryPayload payload = await(service.getPayload(id)).orElseThrow();

            assertEquals(Map.of("a", "x", "n", "5", "b", "true"), payload.headers());
        }

        @Test
        @DisplayName("a payload that is not a JSON object is returned as stored")
        void scalarPayload() throws Exception {
            long id = fixture.seed().payload("[1, 2, 3]").insert();

            assertEquals(
                    "[1, 2, 3]", await(service.getPayload(id)).orElseThrow().payloadJson());
        }

        @Test
        @DisplayName("content whose size equals the limit is returned, and one byte more is refused")
        void limitBoundary() throws Exception {
            long id = fixture.seed()
                    .payload("{\"v\": \"" + "x".repeat(200) + "\"}")
                    .insert();
            int size = (int) storedBytes(id);

            OutboxEntryPayload atLimit =
                    await(withLimit(size, null).getPayload(id)).orElseThrow();
            Throwable over = failureOf(withLimit(size - 1, null).getPayload(id));

            assertEquals(id, atLimit.entryId());
            assertInstanceOf(OutboxPayloadTooLargeException.class, over);
            assertEquals("The outbox entry content exceeds the configured limit", over.getMessage());
        }

        @Test
        @DisplayName("the limit counts the UTF-8 bytes of payload plus headers, not characters")
        void limitCountsUtf8BytesOfBoth() throws Exception {
            String payloadJson = "{\"v\": \"é€😀\"}";
            String headersJson = "{\"h\": \"é\"}";
            long id = fixture.seed().payload(payloadJson).headers(headersJson).insert();
            String canonicalPayload = fixture.string("SELECT payload::text FROM outbox WHERE id = ?", id);
            String canonicalHeaders = fixture.string("SELECT headers::text FROM outbox WHERE id = ?", id);
            int utf8Bytes = canonicalPayload.getBytes(StandardCharsets.UTF_8).length
                    + canonicalHeaders.getBytes(StandardCharsets.UTF_8).length;
            int chars = canonicalPayload.length() + canonicalHeaders.length();

            assertEquals(utf8Bytes, storedBytes(id));
            assertTrue(utf8Bytes > chars, "the fixture must hold multi-byte characters");
            assertEquals(
                    id,
                    await(withLimit(utf8Bytes, null).getPayload(id))
                            .orElseThrow()
                            .entryId());
            assertInstanceOf(
                    OutboxPayloadTooLargeException.class,
                    failureOf(withLimit(utf8Bytes - 1, null).getPayload(id)));
            // the headers alone push the content over a limit the payload alone would fit
            assertInstanceOf(
                    OutboxPayloadTooLargeException.class,
                    failureOf(withLimit(canonicalPayload.getBytes(StandardCharsets.UTF_8).length + 1, null)
                            .getPayload(id)));
        }

        @Test
        @DisplayName("an oversized entry's content never leaves the database")
        void oversizedValueIsNotTransferred() throws Exception {
            long id = fixture.seed()
                    .payload("{\"v\": \"" + "x".repeat(50_000) + "\"}")
                    .lastError("boom: quoted payload fragment")
                    .insert();
            RecordingPool pool = new RecordingPool(fixture.pool());

            Throwable failure = failureOf(withLimit(1024, pool).getPayload(id));

            assertInstanceOf(OutboxPayloadTooLargeException.class, failure);
            assertEquals(1, pool.statements().size());
            var rows = pool.statements().get(0).results();
            assertEquals(1, rows.size());
            var row = rows.get(0).iterator().next();
            assertTrue(row.getLong("content_bytes") > 50_000);
            assertNull(row.getString("payload_text"), "the payload text was not sent");
            assertNull(row.getString("headers_text"), "the headers text was not sent");
            assertNull(row.getString("last_error_text"), "the last error text was not sent");
            assertNull(row.getBoolean("last_error_truncated"), "the truncation flag was not sent");
        }

        @Test
        @DisplayName("an entry within the limit has its content sent")
        void contentWithinLimitIsTransferred() throws Exception {
            long id = fixture.seed().insert();
            RecordingPool pool = new RecordingPool(fixture.pool());

            await(withLimit(1024, pool).getPayload(id));

            var row = pool.statements().get(0).results().get(0).iterator().next();
            assertEquals(storedBytes(id), row.getLong("content_bytes"));
            assertEquals(
                    fixture.string("SELECT payload::text FROM outbox WHERE id = ?", id), row.getString("payload_text"));
            assertEquals(
                    fixture.string("SELECT headers::text FROM outbox WHERE id = ?", id), row.getString("headers_text"));
            assertEquals("boom: gateway refused", row.getString("last_error_text"));
            assertEquals(Boolean.FALSE, row.getBoolean("last_error_truncated"));
        }

        @Test
        @DisplayName("the default limit of 1 MiB admits an entry just under it and refuses one over it")
        void defaultLimit() throws Exception {
            long fits = fixture.seed()
                    .payload("{\"v\": \"" + "x".repeat(1_000_000) + "\"}")
                    .headers(null)
                    .insert();
            long tooBig = fixture.seed()
                    .payload("{\"v\": \"" + "x".repeat(1_100_000) + "\"}")
                    .headers(null)
                    .insert();

            assertTrue(await(service.getPayload(fits)).isPresent());
            assertInstanceOf(OutboxPayloadTooLargeException.class, failureOf(service.getPayload(tooBig)));
        }

        @Test
        @DisplayName("an unknown id reads as empty, even when the limit is tiny")
        void unknown() throws Exception {
            assertEquals(Optional.empty(), await(service.getPayload(999_999)));
            assertEquals(Optional.empty(), await(withLimit(1, null).getPayload(999_999)));
        }

        @Test
        @DisplayName("a non-positive id is rejected")
        void nonPositive() {
            assertEquals(
                    "entryId must be positive",
                    assertInstanceOf(ValidationException.class, failureOf(service.getPayload(0)))
                            .getMessage());
            assertEquals(
                    "entryId must be positive",
                    assertInstanceOf(ValidationException.class, failureOf(service.getPayload(-1)))
                            .getMessage());
        }

        @Test
        @DisplayName("a last error of exactly 4096 characters is returned whole and not flagged")
        void lastErrorAtLimit() throws Exception {
            long id = fixture.seed().lastError("e".repeat(4096)).insert();

            OutboxEntryPayload payload = await(service.getPayload(id)).orElseThrow();

            assertEquals("e".repeat(4096), payload.lastError());
            assertFalse(payload.lastErrorTruncated());
        }

        @Test
        @DisplayName("a longer last error is cut at 4096 characters and flagged, however long it is")
        void lastErrorTruncated() throws Exception {
            long justOver = fixture.seed().lastError("e".repeat(4097)).insert();
            long huge = fixture.seed().lastError("x".repeat(100_000)).insert();

            OutboxEntryPayload over = await(service.getPayload(justOver)).orElseThrow();
            OutboxEntryPayload large = await(service.getPayload(huge)).orElseThrow();

            assertEquals("e".repeat(4096), over.lastError());
            assertTrue(over.lastErrorTruncated());
            assertEquals("x".repeat(4096), large.lastError());
            assertTrue(large.lastErrorTruncated());
        }

        @Test
        @DisplayName("the cut counts characters, not bytes")
        void lastErrorCutCountsCharacters() throws Exception {
            long id = fixture.seed().lastError("é€".repeat(3000)).insert();

            OutboxEntryPayload payload = await(service.getPayload(id)).orElseThrow();

            assertEquals(4096, payload.lastError().length());
            assertEquals("é€".repeat(2048), payload.lastError());
            assertTrue(payload.lastErrorTruncated());
        }

        @Test
        @DisplayName("a last error of supplementary characters is cut at 4096 characters, counted as code points")
        void lastErrorWithSupplementaryCharacters() throws Exception {
            long id = fixture.seed().lastError("\uD83D\uDE00".repeat(5000)).insert();
            long fits = fixture.seed().lastError("\uD83D\uDE00".repeat(3000)).insert();

            OutboxEntryPayload cut = await(service.getPayload(id)).orElseThrow();
            OutboxEntryPayload whole = await(service.getPayload(fits)).orElseThrow();

            assertEquals(4096, cut.lastError().codePointCount(0, cut.lastError().length()));
            assertTrue(cut.lastErrorTruncated());
            assertEquals(
                    3000, whole.lastError().codePointCount(0, whole.lastError().length()));
            assertFalse(whole.lastErrorTruncated());
        }

        @Test
        @DisplayName("an entry without a last error returns it as null, not truncated")
        void noLastError() throws Exception {
            long id = fixture.seed().lastError(null).insert();

            OutboxEntryPayload payload = await(service.getPayload(id)).orElseThrow();

            assertNull(payload.lastError());
            assertFalse(payload.lastErrorTruncated());
        }

        @Test
        @DisplayName("the payload read returns the last error beside the payload and headers")
        void returnsLastError() throws Exception {
            long id = fixture.seed().insert();

            OutboxEntryPayload payload = await(service.getPayload(id)).orElseThrow();

            assertEquals("boom: gateway refused", payload.lastError());
            assertFalse(payload.lastErrorTruncated());
            assertEquals(Map.of("traceparent", "abc", "tenant", "t-1"), payload.headers());
        }

        @Test
        @DisplayName("the payload statement references neither metadata, scope nor carrier")
        void projection() throws Exception {
            long id = fixture.seed().insert();

            await(recordedService.getPayload(id));

            String sql = recording.statements().get(0).sql();
            for (String column : List.of("metadata", "scope_key", "carrier_id", "claimed_by")) {
                assertFalse(sql.contains(column), "must not reference " + column + ": " + sql);
            }
        }
    }

    // --- Failures ---

    private static PgOutboxQueryService brokenService(Pool pool) {
        return new PgOutboxQueryService(
                pool,
                new PgDbExceptionMapper(),
                new DbSchemas(Map.of("inbox-outbox", "no_such_schema")),
                OutboxQueryConfig.defaults());
    }

    @Test
    @DisplayName("A missing table fails a scoped listing after one attempt without exposing SQL or grants")
    void failsScopedReadWithoutRetry() {
        var broken = brokenService(recording.pool());
        var keys = Set.of("acme");
        var query = deadLetters().visibleTo(ScopeGrants.of(keys)).build();

        Throwable failure = failureOf(broken.list(query, ALL));

        assertOpaque(failure, "outbox entry list");
        assertFalse(failure.getMessage().contains("acme"));
        assertEquals(1, recording.statements().size());
        var attempt = recording.statements().getFirst();
        assertTrue(attempt.sql().contains("\"no_such_schema\".\"outbox\""), attempt.sql());
        assertEquals(1, attempt.bindings().size());
        assertScopeArray(attempt, keys);
    }

    private static void assertOpaque(Throwable failure, String operation) {
        InboxOutboxPersistenceException persistence = assertInstanceOf(InboxOutboxPersistenceException.class, failure);
        assertFalse(persistence.retryable());
        String message = persistence.getMessage();
        assertTrue(message.contains("'" + operation + "'"), message);
        for (String leaked : List.of("SELECT", "FROM", "no_such_schema", "outbox\"", "does not exist", "WHERE", "$1")) {
            assertFalse(message.contains(leaked), "message leaks '" + leaked + "': " + message);
        }
    }

    @Nested
    @DisplayName("database failures")
    class Failures {

        @Test
        @DisplayName("list, getById and getPayload report a missing table as a persistence exception without SQL text")
        void persistenceFailure() {
            PgOutboxQueryService broken = brokenService(fixture.pool());

            assertOpaque(failureOf(broken.list(deadLetters().build(), ALL)), "outbox entry list");
            assertOpaque(failureOf(broken.getById(1)), "outbox entry get");
            assertOpaque(failureOf(broken.getPayload(1)), "outbox entry payload");
        }
    }
}
