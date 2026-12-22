// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.await;
import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.failureOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dagger.Component;
import dev.vertique.context.ContextRuntimeModule;
import dev.vertique.context.DurableContextPropagator;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineWrite;
import dev.vertique.inboxoutbox.DelayedJobControl;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxDeliveryMetadata;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEntryState;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import jakarta.inject.Singleton;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration tests for the outbox write that is guarded by a cutoff, against a real PostgreSQL instance: an entry
 * of the reserved destination type is stored only when the database clock, read after every wait the insert can hit,
 * is still before the cutoff, and the stored times are the ones the write returns.
 *
 * <p>Each interleaving is pinned by a barrier, never by timing. A JDBC transaction that holds a table lock stops the
 * write before it reads the clock. A test-only {@code AFTER INSERT} trigger parks the insert statement on a session
 * advisory lock the test holds, so the row exists while the statement waits. The tests read the database clock, never
 * the test host's, and cross the cutoff by polling that clock under a bound.
 *
 * <p>The class timeout is above the usual 20 seconds because two scenarios wait for the real database clock to pass a
 * cutoff a few seconds ahead, and the schema scenarios run migrations.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class DeadlineWriteIT {
    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("outbox_deadline_write")
            .withMigration("classpath:db/migration/inbox-outbox");

    private static final DestinationType RESERVED = DestinationType.of("WF_DEADLINE_V1");
    private static final String CHANNEL = "transactional_outbox_channel";
    private static final String SCOPE = "tenant-a";
    private static final String AMBIENT_SCOPE = "acme";
    private static final int RELAY_MAX_ATTEMPTS = 7;
    private static final JsonObject PAYLOAD = new JsonObject().put("parcel", "p-1");
    private static final JsonObject HEADERS = new JsonObject().put("x-app", "1");
    private static final long STALL = 4411;
    private static final String MAPPED = "messaging";
    private static final String UPGRADED = "upgraded";
    /** How far ahead of the write a cutoff lies when a scenario must cross it; the write must be parked well before. */
    private static final Duration CROSSING = Duration.ofSeconds(3);

    /** Puts the test-only clock schema ahead of {@code pg_catalog} for the current transaction alone. */
    private static final String FIXED_CLOCK_SEARCH_PATH =
            "SET LOCAL search_path TO zz_clock, \"$user\", public, pg_catalog";

    /** A cutoff no scenario reaches. */
    private static final Duration FAR = Duration.ofMinutes(10);

    static Vertx vertx;
    static OutboxFixture fixture;
    static ContextGraph graph;
    static PgInboxOutboxRepository repository;
    static DefaultOutboxService service;
    static DeadlineOutbox deadlines;

    @Singleton
    @Component(modules = ContextRuntimeModule.class)
    interface ContextGraph {
        ContextHolder holder();

        DurableContextPropagator propagator();
    }

    @BeforeAll
    static void setUp() throws Exception {
        vertx = Vertx.vertx();
        fixture = new OutboxFixture(db, vertx);
        graph = DaggerDeadlineWriteIT_ContextGraph.create();
        repository = new PgInboxOutboxRepository(fixture.pool(), new PgDbExceptionMapper());
        service = serviceOn(fixture.pool(), DbSchemas.empty());
        deadlines = service;
        fixture.exec("CREATE FUNCTION zz_stall() RETURNS trigger AS $$ BEGIN"
                + " PERFORM pg_advisory_lock(TG_ARGV[0]::bigint); PERFORM pg_advisory_unlock(TG_ARGV[0]::bigint);"
                + " RETURN NEW; END; $$ LANGUAGE plpgsql");
        fixture.exec("CREATE FUNCTION zz_refuse() RETURNS trigger AS $$ BEGIN"
                + " RAISE EXCEPTION 'injected failure'; END; $$ LANGUAGE plpgsql");
    }

    @AfterAll
    static void tearDown() throws Exception {
        fixture.close();
        await(vertx.close());
    }

    @BeforeEach
    void truncate() throws SQLException {
        fixture.reset();
    }

    @AfterEach
    void dropTestTriggers() throws SQLException {
        fixture.exec("DROP TRIGGER IF EXISTS zz_stall ON outbox");
        fixture.exec("DROP TRIGGER IF EXISTS zz_refuse ON outbox");
    }

    // --- Tests ---

    @Test
    @DisplayName("an ordinary entry keeps its row, timing defaults, reply control, scope and notification")
    void preserveOrdinary() throws Exception {
        // Given: a listener, a plain SERVICE entry with an immediate reply control, and the database clock before
        OutboxEntry ordinary = entry(DestinationType.SERVICE, newHandle());
        Instant before = databaseNow();
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            // When: it is published and committed through the ordinary service
            long id = await(inTransaction(fixture.pool(), tx -> service.publish(tx, ordinary)))
                    .entryId();
            Instant after = databaseNow();

            // Then: one row holds the entry, with the defaults of an ordinary row and the relay's attempt limit
            assertEquals(1L, fixture.longValue("SELECT count(*) FROM outbox"));
            assertEntryColumns(fixture, id, ordinary);
            Map<String, Object> row = fixture.outboxRow(id);
            Instant created = instantOf(row.get("created_at"));
            assertEquals(created, instantOf(row.get("available_at")), "available as soon as the transaction began");
            assertEquals(created, instantOf(row.get("updated_at")));
            assertFalse(created.isBefore(before), "the transaction began after the first clock reading");
            assertFalse(created.isAfter(after), "the transaction began before the last clock reading");
            for (String absent : List.of("admitted_at", "deadline_at", "expires_at", "claim_token", "skip_reason")) {
                assertNull(row.get(absent), "an ordinary row carries no " + absent);
            }

            // And: committing announced the row once
            assertEquals(List.of(Long.toString(id)), notificationsThrough(listener, id));
        }
    }

    @Test
    @DisplayName("the reserved destination type is refused by ordinary publication and by plain insertion")
    void rejectOrdinaryPublication() throws Exception {
        // Given: a listener and an entry of the reserved type that carries a valid immediate reply control
        String handle = newHandle();
        OutboxEntry reserved = entry(RESERVED, handle);
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            // When: it goes through ordinary publication, through the repository insert and as plain SQL
            failureOf(inTransaction(fixture.pool(), tx -> service.publish(tx, reserved)));
            failureOf(inTransaction(
                    fixture.pool(), tx -> repository.insert(reserved, metadataWith(handle), UUID.randomUUID(), tx)));
            assertThrows(
                    SQLException.class,
                    () -> fixture.exec(
                            "INSERT INTO outbox (carrier_id, event_type, destination, destination_type, payload,"
                                    + " metadata) VALUES (?, 'probe', 'parcel.track', 'WF_DEADLINE_V1',"
                                    + " '{}'::jsonb, ?::jsonb)",
                            UUID.randomUUID(),
                            metadataJson(handle, false)));

            // Then: nothing was written, and the next committed row is the first one announced
            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"));
            long control = await(inTransaction(fixture.pool(), tx -> service.publish(tx, controlEntry())))
                    .entryId();
            assertEquals(List.of(Long.toString(control)), notificationsThrough(listener, control));
        }
    }

    @Test
    @DisplayName("a guarded write samples the admission time after every wait and caps the expiry exactly")
    void insertAfterContention() throws Exception {
        capsExpiryExactly();
        admitsAfterTableLockReleasedBeforeCutoff();
        admitsAfterInsertStallReleasedBeforeCutoff();
        storesEveryColumnAndMetadata();
        takesElapsedAtOrAfterCutoffWithoutARow();
        refusesInvalidWrites();
        databaseRefusesInconsistentTiming(fixture);
        admitsInMappedAndUpgradedSchemas();
    }

    @Test
    @DisplayName("a guarded write that reaches the cutoff inside the insert rolls back its row and notification")
    void rollbackProvisionalRow() throws Exception {
        takesElapsedWhenTableLockCrossesCutoff();
        rollsBackProvisionalRowWhenInsertStallCrossesCutoff();
        failsClosedOnDatabaseError();
    }

    @Test
    @DisplayName("a guarded write compares a fixed clock strictly with the cutoff at both readings")
    void comparesCutoffStrictly() throws Exception {
        Instant cutoff = Instant.parse("2030-01-02T12:00:00Z");
        Instant fractional = cutoff.plusNanos(123_456_000);
        Instant afterStall = cutoff.minusSeconds(40).minusNanos(123_457_000);
        List<FixedClock> samples = List.of(
                new FixedClock(
                        "equal at the provisional reading", cutoff, cutoff, cutoff.minusSeconds(1), null, null, 0),
                new FixedClock("equal at the final reading", cutoff, cutoff.minusMillis(1), cutoff, null, null, 1),
                new FixedClock(
                        "budget ends exactly at the cutoff",
                        cutoff,
                        cutoff.minusSeconds(31),
                        cutoff.minusSeconds(30),
                        cutoff.minusSeconds(30),
                        cutoff,
                        1),
                new FixedClock(
                        "budget ends exactly at a cutoff with microseconds",
                        fractional,
                        fractional.minusSeconds(31),
                        fractional.minusSeconds(30),
                        fractional.minusSeconds(30),
                        fractional,
                        1),
                new FixedClock(
                        "one microsecond before the cutoff",
                        cutoff,
                        cutoff.minusNanos(2_000),
                        cutoff.minusNanos(1_000),
                        cutoff.minusNanos(1_000),
                        cutoff,
                        1),
                new FixedClock(
                        "microseconds kept when the budget ends before the cutoff",
                        cutoff,
                        cutoff.minusSeconds(60),
                        afterStall,
                        afterStall,
                        afterStall.plusSeconds(30),
                        1));
        try {
            for (FixedClock sample : samples) {
                assertFixedClock(sample);
            }
        } finally {
            dropFixedClock();
        }
    }

    @Test
    @DisplayName("a guarded write whose final reading is before its provisional one fails closed")
    void failsClosedOnBackwardsClock() throws Exception {
        Instant cutoff = Instant.parse("2030-01-02T12:00:00Z");
        Instant first = cutoff.minusSeconds(10);
        for (Instant second : List.of(first.minusSeconds(10), first.minusNanos(1_000))) {
            assertBackwardsClockFailsClosed(cutoff, first, second);
        }
    }

    @Test
    @DisplayName("a guarded write whose private row is gone at finalization fails closed")
    void failsClosedOnMissingPrivateRow() throws Exception {
        fixture.reset();
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            // Given: a test-only trigger that counts its firing and deletes the row the insert just wrote
            fixture.exec("CREATE SEQUENCE zz_vanished");
            fixture.exec("CREATE FUNCTION zz_vanish() RETURNS trigger AS $$ BEGIN"
                    + " PERFORM nextval('zz_vanished'); DELETE FROM outbox WHERE id = NEW.id; RETURN NEW; END; $$"
                    + " LANGUAGE plpgsql");
            fixture.exec("CREATE TRIGGER zz_vanish AFTER INSERT ON outbox FOR EACH ROW"
                    + " WHEN (NEW.destination_type = 'WF_DEADLINE_V1') EXECUTE FUNCTION zz_vanish()");
            Instant cutoff = databaseNow().plus(FAR);

            // When: a guarded write follows an ordinary one in the same transaction
            Future<Optional<DeadlineWrite>> write =
                    inTransaction(fixture.pool(), tx -> service.publish(tx, controlEntry())
                            .compose(first -> deadlines.publishBefore(
                                    tx, entry(RESERVED, newHandle()), cutoff, Duration.ofSeconds(30))));

            // Then: it fails, never the elapsed outcome, after the insert reached the trigger exactly once
            assertRefused("a missing private row", write);
            assertEquals(1L, sequenceValue("zz_vanished"), "the insert reached the trigger once");
            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"), "the transaction rolled back");
            assertNothingAnnouncedBeforeControl(listener);
        } finally {
            fixture.exec("DROP TRIGGER IF EXISTS zz_vanish ON outbox");
            fixture.exec("DROP FUNCTION IF EXISTS zz_vanish()");
            fixture.exec("DROP SEQUENCE IF EXISTS zz_vanished");
        }
    }

    @Test
    @DisplayName("a guarded write refuses a malformed reply handle without a row or notification, even when handled")
    void rejectMalformedReplyHandle() throws Exception {
        Instant cutoff = databaseNow().plus(FAR);

        // Given/When: the valid control goes through a caller transaction that handles any failure and commits
        fixture.reset();
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            HandledWrite control = writeHandlingFailure(newHandle(), cutoff);

            // Then: it is admitted, stored as one reserved row and announced once, ahead of the entry after it
            assertNull(control.failure(), "the valid control must be admitted");
            DeadlineWrite admitted = control.write().orElseThrow(() -> new AssertionError("the control elapsed"));
            assertEquals(
                    1L,
                    fixture.longValue("SELECT count(*) FROM outbox WHERE destination_type = 'WF_DEADLINE_V1'"),
                    "the control stored one reserved row");
            assertEquals(
                    List.of(Long.toString(admitted.entryId()), Long.toString(control.controlId())),
                    notificationsThrough(listener, control.controlId()));
        }

        // When: each malformed, nonblank handle goes through the same caller transaction
        for (Map.Entry<String, String> malformed : malformedReplyHandles().entrySet()) {
            String label = malformed.getKey();
            fixture.reset();
            try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
                HandledWrite handled = writeHandlingFailure(malformed.getValue(), cutoff);

                // Then: the write failed as an invalid argument that shows neither the handle nor a parser cause
                Throwable failure = handled.failure();
                assertNotNull(failure, label + ": the malformed handle was admitted");
                assertEquals(IllegalArgumentException.class, failure.getClass(), label);
                assertNull(failure.getCause(), label + ": no cause");
                assertEquals(0, failure.getSuppressed().length, label + ": nothing suppressed");
                assertDoesNotShow(label, failure, malformed.getValue());

                // And: the transaction committed only the control entry, with no reserved row or notification
                assertEquals(
                        0L,
                        fixture.longValue("SELECT count(*) FROM outbox WHERE destination_type = 'WF_DEADLINE_V1'"),
                        label + ": no reserved row");
                assertEquals(1L, fixture.longValue("SELECT count(*) FROM outbox"), label + ": only the control row");
                assertEquals(
                        List.of(Long.toString(handled.controlId())),
                        notificationsThrough(listener, handled.controlId()),
                        label + ": only the control entry was announced");
            }
        }
    }

    // --- Admission scenarios ---

    /** The write waits on the table lock for far longer than its budget; the admission time follows the release. */
    private static void admitsAfterTableLockReleasedBeforeCutoff() throws Exception {
        fixture.reset();
        OutboxEntry entry = entry(RESERVED, newHandle());
        Instant cutoff = databaseNow().plus(FAR);
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL);
                Connection holder = fixture.begin()) {
            fixture.exec(holder, "LOCK TABLE outbox IN SHARE MODE");
            Future<Optional<DeadlineWrite>> pending =
                    guardedWrite(fixture.pool(), deadlines, entry, cutoff, Duration.ofMillis(1));
            fixture.awaitLockWaiters(1);
            Instant blockedAt = databaseNow();
            awaitDatabaseClockPast(blockedAt.plusMillis(25));
            Instant released = databaseNow();
            holder.commit();

            DeadlineWrite write = await(pending).orElseThrow();

            assertFalse(write.admittedAt().isBefore(released), "admission time was read after the lock was released");
            assertTrue(write.admittedAt().isBefore(cutoff));
            assertEquals(write.admittedAt().plusMillis(1), write.expiresAt(), "a 1 ms budget from the admission time");
            assertReservedColumns(fixture, write, cutoff);
            assertEntryColumns(fixture, write.entryId(), entry);
            assertEquals(1L, fixture.longValue("SELECT count(*) FROM outbox"));
            assertEquals(List.of(Long.toString(write.entryId())), notificationsThrough(listener, write.entryId()));
        }
    }

    /** The insert statement parks after it wrote its row; the final admission time follows the release. */
    private static void admitsAfterInsertStallReleasedBeforeCutoff() throws Exception {
        fixture.reset();
        OutboxEntry entry = entry(RESERVED, newHandle());
        Instant cutoff = databaseNow().plus(FAR);
        installStall();
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL);
                Stall stall = new Stall()) {
            Future<Optional<DeadlineWrite>> pending =
                    guardedWrite(fixture.pool(), deadlines, entry, cutoff, Duration.ofMillis(1));
            fixture.awaitLockWaiters(1);
            Instant blockedAt = databaseNow();
            awaitDatabaseClockPast(blockedAt.plusMillis(25));
            Instant released = databaseNow();
            stall.release();

            DeadlineWrite write = await(pending).orElseThrow();

            assertFalse(
                    write.admittedAt().isBefore(released),
                    "admission time was read again after the insert stopped waiting");
            assertTrue(write.admittedAt().isBefore(cutoff));
            assertEquals(write.admittedAt().plusMillis(1), write.expiresAt(), "the budget starts at the final reading");
            assertReservedColumns(fixture, write, cutoff);
            assertEquals(1L, fixture.longValue("SELECT count(*) FROM outbox"));
            assertEquals(List.of(Long.toString(write.entryId())), notificationsThrough(listener, write.entryId()));
        } finally {
            dropStall();
        }
    }

    /** The expiry is the earlier of the cutoff and the admission time plus the budget, exactly. */
    private static void capsExpiryExactly() throws Exception {
        fixture.reset();
        assertExpiry(FAR, Duration.ofSeconds(5), false);
        assertExpiry(FAR, Duration.ofMillis(1_234), false);
        assertExpiry(Duration.ofDays(400), Duration.ofDays(2), false);
        assertExpiry(Duration.ofMinutes(1), Duration.ofHours(1), true);
        assertExpiry(Duration.ofMinutes(1), Duration.ofMillis(Long.MAX_VALUE), true);
        assertEquals(5L, fixture.longValue("SELECT count(*) FROM outbox"));
    }

    private static void assertExpiry(Duration untilCutoff, Duration budget, boolean cappedByCutoff) throws Exception {
        Instant cutoff = databaseNow().plus(untilCutoff);
        OutboxEntry entry = entry(RESERVED, newHandle());
        DeadlineWrite write = await(guardedWrite(fixture.pool(), deadlines, entry, cutoff, budget))
                .orElseThrow(() -> new AssertionError("admitted before a cutoff that is " + untilCutoff + " away"));
        String label = "cutoff in " + untilCutoff + ", budget " + budget;
        assertTrue(write.admittedAt().isBefore(cutoff), label);
        Instant expected = cappedByCutoff ? cutoff : write.admittedAt().plus(budget);
        assertEquals(expected, write.expiresAt(), label);
        assertReservedColumns(fixture, write, cutoff);
    }

    /** One admitted row, column by column, and the identity and context an ordinary row gets. */
    private static void storesEveryColumnAndMetadata() throws Exception {
        fixture.reset();
        OutboxEntry first = entry(RESERVED, newHandle());
        OutboxEntry second = entry(RESERVED, newHandle());
        Instant cutoff = databaseNow().plus(FAR);

        DeadlineWrite one = await(guardedWrite(fixture.pool(), deadlines, first, cutoff, Duration.ofSeconds(30)))
                .orElseThrow();
        DeadlineWrite two = await(guardedWrite(fixture.pool(), deadlines, second, cutoff, Duration.ofSeconds(30)))
                .orElseThrow();

        assertEntryColumns(fixture, one.entryId(), first);
        assertEntryColumns(fixture, two.entryId(), second);
        assertReservedColumns(fixture, one, cutoff);
        assertReservedColumns(fixture, two, cutoff);
        assertNotEquals(one.entryId(), two.entryId());
        assertNotEquals(
                fixture.outboxRow(one.entryId()).get("carrier_id"),
                fixture.outboxRow(two.entryId()).get("carrier_id"),
                "each row gets its own carrier");
    }

    /** A cutoff that has already passed admits nothing: no row and no notification. */
    private static void takesElapsedAtOrAfterCutoffWithoutARow() throws Exception {
        fixture.reset();
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            Instant cutoff = databaseNow().minusSeconds(1);

            Optional<DeadlineWrite> write = await(guardedWrite(
                    fixture.pool(), deadlines, entry(RESERVED, newHandle()), cutoff, Duration.ofSeconds(30)));

            assertEquals(Optional.empty(), write);
            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"));
            assertNothingAnnouncedBeforeControl(listener);
        }
    }

    /** Each invalid call is refused and leaves neither a row nor a notification. */
    private static void refusesInvalidWrites() throws Exception {
        fixture.reset();
        String handle = newHandle();
        Instant cutoff = databaseNow().plus(FAR);
        Duration budget = Duration.ofSeconds(30);
        OutboxEntry valid = entry(RESERVED, handle);
        Map<String, Function<SqlConnection, Future<Optional<DeadlineWrite>>>> refused = new LinkedHashMap<>();
        refused.put(
                "ordinary destination type",
                tx -> deadlines.publishBefore(tx, entry(DestinationType.SERVICE, handle), cutoff, budget));
        refused.put("zero budget", tx -> deadlines.publishBefore(tx, valid, cutoff, Duration.ZERO));
        refused.put("negative budget", tx -> deadlines.publishBefore(tx, valid, cutoff, Duration.ofMillis(-1)));
        refused.put(
                "fractional millisecond",
                tx -> deadlines.publishBefore(tx, valid, cutoff, Duration.ofNanos(1_500_000)));
        refused.put(
                "overflowing budget",
                tx -> deadlines.publishBefore(tx, valid, cutoff, Duration.ofSeconds(Long.MAX_VALUE)));
        refused.put("sub-microsecond deadline", tx -> deadlines.publishBefore(tx, valid, cutoff.plusNanos(1), budget));
        refused.put(
                "year above 9999",
                tx -> deadlines.publishBefore(tx, valid, Instant.parse("+10000-01-01T00:00:00Z"), budget));
        refused.put(
                "year below 1",
                tx -> deadlines.publishBefore(tx, valid, Instant.parse("0000-01-01T00:00:00Z"), budget));
        refused.put("missing budget", tx -> deadlines.publishBefore(tx, valid, cutoff, null));
        refused.put("missing cutoff", tx -> deadlines.publishBefore(tx, valid, null, budget));
        refused.put(
                "no reply control",
                tx -> deadlines.publishBefore(tx, draft(RESERVED).build(), cutoff, budget));
        refused.put(
                "reply completing later",
                tx -> deadlines.publishBefore(
                        tx,
                        draft(RESERVED)
                                .reply(new OutboxReplyControl(handle, true))
                                .build(),
                        cutoff,
                        budget));
        refused.put(
                "blank reply handle",
                tx -> deadlines.publishBefore(
                        tx,
                        draft(RESERVED).reply(new OutboxReplyControl("", false)).build(),
                        cutoff,
                        budget));
        OutboxReplyControl immediate = new OutboxReplyControl(handle, false);
        refused.put(
                "scheduled entry",
                tx -> deadlines.publishBefore(
                        tx, draft(RESERVED).reply(immediate).scheduledAt(cutoff).build(), cutoff, budget));
        refused.put(
                "deferred availability",
                tx -> deadlines.publishBefore(
                        tx, draft(RESERVED).reply(immediate).availableAt(cutoff).build(), cutoff, budget));
        refused.put(
                "delayed job control",
                tx -> deadlines.publishBefore(
                        tx,
                        draft(RESERVED)
                                .reply(immediate)
                                .delayedJob(new DelayedJobControl("default", 0, 3))
                                .build(),
                        cutoff,
                        budget));
        refused.put(
                "invalid scope",
                tx -> deadlines.publishBefore(
                        tx,
                        draft(RESERVED)
                                .reply(new OutboxReplyControl(handle, false))
                                .scopeKey("")
                                .build(),
                        cutoff,
                        budget));
        refused.put(
                "header with the reserved framework prefix",
                tx -> deadlines.publishBefore(
                        tx,
                        draft(RESERVED)
                                .reply(new OutboxReplyControl(handle, false))
                                .headers(Map.of("vertique-x", "1"))
                                .build(),
                        cutoff,
                        budget));
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            for (Map.Entry<String, Function<SqlConnection, Future<Optional<DeadlineWrite>>>> invalid :
                    refused.entrySet()) {
                assertRefused(invalid.getKey(), inTransaction(fixture.pool(), invalid.getValue()));
            }

            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"));
            assertNothingAnnouncedBeforeControl(listener);
        }
    }

    /** The table itself accepts exactly the consistent timing and refuses every other shape. */
    private static void databaseRefusesInconsistentTiming(OutboxFixture target) throws Exception {
        target.reset();
        String handle = newHandle();
        String reply = metadataJson(handle, false);
        Instant admitted = databaseNow();
        Instant expires = admitted.plusSeconds(5);
        Instant cutoff = admitted.plusSeconds(60);

        // Accepted: a reserved row with admission before expiry and expiry no later than the cutoff, equality included
        insertRaw(target, "WF_DEADLINE_V1", admitted, expires, cutoff, reply);
        insertRaw(target, "WF_DEADLINE_V1", admitted, cutoff, cutoff, reply);
        assertEquals(2L, target.longValue("SELECT count(*) FROM outbox"));

        // Refused: the times are out of order, missing or not finite
        assertRefusedRow(target, "expiry equal to admission", "WF_DEADLINE_V1", admitted, admitted, cutoff, reply);
        assertRefusedRow(target, "expiry before admission", "WF_DEADLINE_V1", expires, admitted, cutoff, reply);
        assertRefusedRow(
                target, "expiry after the cutoff", "WF_DEADLINE_V1", admitted, cutoff.plusSeconds(1), cutoff, reply);
        assertRefusedRow(target, "admission at the cutoff", "WF_DEADLINE_V1", cutoff, cutoff, cutoff, reply);
        assertRefusedRow(target, "no admission time", "WF_DEADLINE_V1", null, expires, cutoff, reply);
        assertRefusedRow(target, "no expiry", "WF_DEADLINE_V1", admitted, null, cutoff, reply);
        assertRefusedRow(target, "no cutoff", "WF_DEADLINE_V1", admitted, expires, null, reply);
        assertRefusedRow(target, "no times at all", "WF_DEADLINE_V1", null, null, null, reply);
        assertRefusedRow(target, "infinite cutoff", "WF_DEADLINE_V1", admitted, expires, "infinity", reply);
        assertRefusedRow(target, "infinite expiry", "WF_DEADLINE_V1", admitted, "infinity", "infinity", reply);

        assertRefusedRow(target, "missing reply", "WF_DEADLINE_V1", admitted, expires, cutoff, "{}");
        assertRefusedRow(
                target, "deferred reply", "WF_DEADLINE_V1", admitted, expires, cutoff, metadataJson(handle, true));
        assertRefusedRow(
                target, "blank handle", "WF_DEADLINE_V1", admitted, expires, cutoff, metadataJson("  ", false));

        // Accepted: an ordinary row may carry a finite expiry
        insertRaw(target, "SERVICE", null, expires, null, reply);
        assertEquals(3L, target.longValue("SELECT count(*) FROM outbox"), "an ordinary row may expire");

        // Refused: an ordinary row carries no admission or cutoff, and its expiry must be finite
        assertRefusedRow(target, "ordinary with admission", "SERVICE", admitted, null, null, reply);
        assertRefusedRow(target, "ordinary with infinite expiry", "SERVICE", null, "infinity", null, reply);
        assertRefusedRow(target, "ordinary with cutoff", "SERVICE", null, null, cutoff, reply);
        assertRefusedRow(target, "ordinary with all three", "SERVICE", admitted, expires, cutoff, reply);

        assertEquals(3L, target.longValue("SELECT count(*) FROM outbox"), "only the three consistent rows exist");
        insertRaw(target, "SERVICE", null, null, null, "{}");
        assertEquals(4L, target.longValue("SELECT count(*) FROM outbox"), "an ordinary row needs no timing");
    }

    /** A fresh schema, an upgraded schema and a mapped placement all take the guarded write and keep old rows. */
    private static void admitsInMappedAndUpgradedSchemas() throws Exception {
        fixture.reset();
        migrate(MAPPED, null);
        migrate(UPGRADED, "1");
        OutboxFixture mapped = new OutboxFixture(db, vertx, MAPPED);
        OutboxFixture upgraded = new OutboxFixture(db, vertx, UPGRADED);
        try {
            int legacy = seedLegacyRows(upgraded);
            long fileBefore = upgraded.longValue("SELECT relfilenode FROM pg_class WHERE oid = 'outbox'::regclass");
            migrate(UPGRADED, null);

            assertEquals(
                    fileBefore,
                    upgraded.longValue("SELECT relfilenode FROM pg_class WHERE oid = 'outbox'::regclass"),
                    "the upgrade rewrites no row");

            assertEquals(
                    (long) legacy,
                    upgraded.longValue("SELECT count(*) FROM outbox WHERE scope_key = 'default'"),
                    "rows written before the upgrade keep the default scope");
            assertEquals(
                    (long) legacy,
                    upgraded.longValue("SELECT count(*) FROM outbox WHERE admitted_at IS NULL AND expires_at IS NULL"
                            + " AND deadline_at IS NULL AND claim_token IS NULL AND skip_reason IS NULL"),
                    "rows written before the upgrade carry no deadline columns");
            assertEquals(
                    (long) legacy,
                    upgraded.longValue("SELECT count(DISTINCT state) FROM outbox"),
                    "rows written before the upgrade keep their state");
            for (String schema : List.of(MAPPED, UPGRADED)) {
                assertDeadlineColumns(schema);
            }
            assertAdmitsIn(mapped, MAPPED, 0);
            assertAdmitsIn(upgraded, UPGRADED, legacy);
            databaseRefusesInconsistentTiming(mapped);
            databaseRefusesInconsistentTiming(upgraded);

            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"), "nothing reached the default schema");
        } finally {
            mapped.close();
            upgraded.close();
        }
    }

    private static void assertAdmitsIn(OutboxFixture target, String schema, long existingRows) throws Exception {
        DeadlineOutbox scoped = serviceOn(target.pool(), new DbSchemas(Map.of("inbox-outbox", schema)));
        OutboxEntry entry = entry(RESERVED, newHandle());
        Instant cutoff = databaseNow().plus(FAR);

        DeadlineWrite write = await(guardedWrite(target.pool(), scoped, entry, cutoff, Duration.ofSeconds(30)))
                .orElseThrow();

        assertEquals(existingRows + 1, target.longValue("SELECT count(*) FROM outbox"), schema);
        assertReservedColumns(target, write, cutoff);
        assertEntryColumns(target, write.entryId(), entry);
    }

    private static int seedLegacyRows(OutboxFixture target) throws SQLException {
        int rows = 0;
        for (OutboxEntryState state : OutboxEntryState.values()) {
            target.exec(
                    "INSERT INTO outbox (carrier_id, event_type, destination, destination_type, payload, state)"
                            + " VALUES (?, 'legacy.event', ?, 'SERVICE', '{}'::jsonb, ?)",
                    UUID.randomUUID(),
                    "legacy-" + state.name(),
                    state.name());
            rows++;
        }
        return rows;
    }

    private static void assertDeadlineColumns(String schema) throws SQLException {
        Map<String, String> columns = new TreeMap<>();
        try (Connection connection = fixture.connect();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT column_name, data_type, character_maximum_length, is_nullable"
                                + " FROM information_schema.columns WHERE table_schema = ? AND table_name = 'outbox'"
                                + " AND column_name IN ('admitted_at', 'deadline_at', 'expires_at',"
                                + " 'claim_token', 'skip_reason')")) {
            statement.setString(1, schema);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    int length = rows.getInt("character_maximum_length");
                    boolean unbounded = rows.wasNull();
                    columns.put(
                            rows.getString("column_name"),
                            rows.getString("data_type") + (unbounded ? "" : "(" + length + ")") + " nullable="
                                    + rows.getString("is_nullable"));
                }
            }
        }
        assertEquals(
                Map.of(
                        "admitted_at", "timestamp with time zone nullable=YES",
                        "claim_token", "uuid nullable=YES",
                        "deadline_at", "timestamp with time zone nullable=YES",
                        "expires_at", "timestamp with time zone nullable=YES",
                        "skip_reason", "character varying(24) nullable=YES"),
                columns,
                schema);
    }

    // --- Rollback scenarios ---

    /** The cutoff passes while the write waits for the table lock: it is refused before any row exists. */
    private static void takesElapsedWhenTableLockCrossesCutoff() throws Exception {
        fixture.reset();
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL);
                Connection holder = fixture.begin()) {
            fixture.exec(holder, "LOCK TABLE outbox IN SHARE MODE");
            Instant cutoff = databaseNow().plus(CROSSING);
            Future<Crossing> pending = inTransaction(fixture.pool(), tx -> deadlines
                    .publishBefore(tx, entry(RESERVED, newHandle()), cutoff, Duration.ofSeconds(30))
                    .compose(write -> service.publish(tx, controlEntry())
                            .map(control -> new Crossing(write, List.of(control.entryId())))));
            fixture.awaitLockWaiters(1);
            assertTrue(databaseNow().isBefore(cutoff), "the write must be parked before the cutoff");
            awaitDatabaseClockPast(cutoff);
            holder.commit();

            assertNothingLeftByCrossing(await(pending), listener);
        }
    }

    /** The cutoff passes while the insert statement waits after writing its row: the row and its wake-up are undone. */
    private static void rollsBackProvisionalRowWhenInsertStallCrossesCutoff() throws Exception {
        fixture.reset();
        installStall();
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL);
                Stall stall = new Stall()) {
            Instant cutoff = databaseNow().plus(CROSSING);
            Future<Crossing> pending = inTransaction(
                    fixture.pool(), tx -> service.publish(tx, controlEntry()).compose(first -> deadlines
                            .publishBefore(tx, entry(RESERVED, newHandle()), cutoff, Duration.ofSeconds(30))
                            .compose(write -> service.publish(tx, controlEntry())
                                    .map(second -> new Crossing(write, List.of(first.entryId(), second.entryId()))))));
            fixture.awaitLockWaiters(1);
            assertTrue(databaseNow().isBefore(cutoff), "the insert must be parked before the cutoff");
            awaitDatabaseClockPast(cutoff);
            stall.release();

            assertNothingLeftByCrossing(await(pending), listener);
        } finally {
            dropStall();
        }
    }

    /** Only the write is undone: the rows the transaction wrote around it commit and are announced in order. */
    private static void assertNothingLeftByCrossing(Crossing crossing, OutboxFixture.Listener listener)
            throws Exception {
        assertEquals(
                0L,
                fixture.longValue("SELECT count(*) FROM outbox WHERE destination_type = 'WF_DEADLINE_V1'"),
                "no reserved row survives");
        assertEquals(crossing.committed(), ids(fixture), "the surrounding rows committed");
        List<Long> committed = crossing.committed();
        assertEquals(
                committed.stream().map(String::valueOf).toList(),
                notificationsThrough(listener, committed.get(committed.size() - 1)),
                "only the surrounding rows were announced");
        assertEquals(Optional.empty(), crossing.write(), "the write took the elapsed outcome");
    }

    /** A database error inside the write is a failure of the whole transaction, never the elapsed outcome. */
    private static void failsClosedOnDatabaseError() throws Exception {
        fixture.reset();
        fixture.exec("CREATE TRIGGER zz_refuse AFTER INSERT ON outbox FOR EACH ROW"
                + " WHEN (NEW.destination_type = 'WF_DEADLINE_V1') EXECUTE FUNCTION zz_refuse()");
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            Instant cutoff = databaseNow().plus(FAR);

            assertRefused("an error inside the insert", inTransaction(fixture.pool(), tx -> service.publish(
                            tx, controlEntry())
                    .compose(first -> deadlines.publishBefore(
                            tx, entry(RESERVED, newHandle()), cutoff, Duration.ofSeconds(30)))));

            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"), "the transaction rolled back");
            assertNothingAnnouncedBeforeControl(listener);
        }
    }

    private record Crossing(Optional<DeadlineWrite> write, List<Long> committed) {}

    // --- Fixed-clock scenarios ---

    /**
     * One deterministic run of the guarded write. The statement reads {@code first} as its provisional sample and,
     * once the insert has fired the test trigger, {@code second} as its final one. Both admission times are
     * {@code null} when the write must take the elapsed outcome; {@code advances} is how often the insert must have
     * reached the trigger.
     */
    private record FixedClock(
            String label,
            Instant cutoff,
            Instant first,
            Instant second,
            Instant admittedAt,
            Instant expiresAt,
            long advances) {}

    /** The sampled time, function binding and outcome from one fixed-clock transaction. */
    private record FixedRun(Instant effective, boolean fixedClockBound, Optional<DeadlineWrite> write) {}

    /**
     * Equality at the real predicate: a test-only schema holds a volatile {@code clock_timestamp()} that sorts before
     * {@code pg_catalog} on the search path this one transaction sets locally, so the unqualified call in the write
     * reads the fixed value. A test-only trigger moves the value after the insert, between the two readings.
     */
    private static void assertFixedClock(FixedClock clock) throws Exception {
        fixture.reset();
        installFixedClock(clock.second());
        OutboxEntry entry = entry(RESERVED, newHandle());
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            FixedRun run = await(inTransaction(fixture.pool(), tx -> tx.query(FIXED_CLOCK_SEARCH_PATH)
                    .execute()
                    .compose(ignored -> tx.query(
                                    "SELECT pg_catalog.set_config('zz.clock', '" + clock.first() + "', true)")
                            .execute())
                    .compose(ignored -> tx.query("SELECT clock_timestamp(), 'clock_timestamp()'::regprocedure"
                                    + " = 'zz_clock.clock_timestamp()'::regprocedure")
                            .execute())
                    .compose(rows -> deadlines
                            .publishBefore(tx, entry, clock.cutoff(), Duration.ofSeconds(30))
                            .map(write -> new FixedRun(
                                    rows.iterator().next().getOffsetDateTime(0).toInstant(),
                                    rows.iterator().next().getBoolean(1),
                                    write)))));

            String label = clock.label();
            assertEquals(clock.first(), run.effective(), label + ": the unqualified call reads the fixed clock");
            assertTrue(run.fixedClockBound(), label + ": the transaction must resolve the test clock");
            assertEquals(
                    clock.advances(),
                    fixture.longValue("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM zz_clock.advances"),
                    label + ": the insert reached the trigger as often as expected");
            assertEquals(
                    2 + clock.advances(),
                    fixture.longValue("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM zz_clock.reads"),
                    label + ": the check, the provisional sample and the final sample read the fixed clock");
            if (clock.admittedAt() == null) {
                assertEquals(Optional.empty(), run.write(), label);
                assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"), label + ": no row");
                assertNothingAnnouncedBeforeControl(listener);
            } else {
                DeadlineWrite write = run.write().orElseThrow(() -> new AssertionError(label + ": not admitted"));
                assertEquals(clock.admittedAt(), write.admittedAt(), label);
                assertEquals(clock.expiresAt(), write.expiresAt(), label);
                assertReservedColumns(fixture, write, clock.cutoff());
                assertEntryColumns(fixture, write.entryId(), entry);
                assertEquals(1L, fixture.longValue("SELECT count(*) FROM outbox"), label);
                assertEquals(List.of(Long.toString(write.entryId())), notificationsThrough(listener, write.entryId()));
            }
        } finally {
            dropFixedClock();
        }
    }

    /** Both readings are before the cutoff, so only the backwards step can refuse; nothing of the transaction stays. */
    private static void assertBackwardsClockFailsClosed(Instant cutoff, Instant first, Instant second)
            throws Exception {
        fixture.reset();
        installFixedClock(second);
        String label = "final reading " + Duration.between(second, first) + " before the provisional one";
        AtomicBoolean fixedClockBound = new AtomicBoolean();
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            Future<Optional<DeadlineWrite>> write = inTransaction(fixture.pool(), tx -> service.publish(
                            tx, controlEntry())
                    .compose(control -> tx.query(FIXED_CLOCK_SEARCH_PATH).execute())
                    .compose(ignored -> tx.query("SELECT pg_catalog.set_config('zz.clock', '" + first + "', true)")
                            .execute())
                    .compose(ignored -> tx.query("SELECT clock_timestamp(), 'clock_timestamp()'::regprocedure"
                                    + " = 'zz_clock.clock_timestamp()'::regprocedure")
                            .execute())
                    .compose(rows -> {
                        Row row = rows.iterator().next();
                        fixedClockBound.set(row.getBoolean(1)
                                && first.equals(row.getOffsetDateTime(0).toInstant()));
                        return deadlines.publishBefore(
                                tx, entry(RESERVED, newHandle()), cutoff, Duration.ofSeconds(30));
                    }));

            assertRefused(label, write);
            assertTrue(fixedClockBound.get(), label + ": the transaction must read the test clock");
            assertEquals(1L, sequenceValue("zz_clock.advances"), label + ": the insert reached the trigger once");
            assertEquals(3L, sequenceValue("zz_clock.reads"), label + ": the check and both samples read the clock");
            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"), label + ": the transaction rolled back");
            assertNothingAnnouncedBeforeControl(listener);
        } finally {
            dropFixedClock();
        }
    }

    /** How often a test-only sequence was advanced; sequences are not transactional, so a rollback keeps the count. */
    private static long sequenceValue(String sequence) throws SQLException {
        return fixture.longValue("SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM " + sequence);
    }

    private static void installFixedClock(Instant second) throws SQLException {
        dropFixedClock();
        fixture.exec("CREATE SCHEMA zz_clock");
        fixture.exec("CREATE SEQUENCE zz_clock.reads");
        fixture.exec("CREATE SEQUENCE zz_clock.advances");
        fixture.exec("CREATE FUNCTION zz_clock.clock_timestamp() RETURNS timestamptz LANGUAGE plpgsql VOLATILE AS $$"
                + " BEGIN PERFORM pg_catalog.nextval('zz_clock.reads');"
                + " RETURN coalesce(nullif(pg_catalog.current_setting('zz.clock', true), '')::timestamptz,"
                + " pg_catalog.clock_timestamp()); END; $$");
        fixture.exec("CREATE FUNCTION zz_clock.advance() RETURNS trigger LANGUAGE plpgsql AS $$"
                + " BEGIN PERFORM pg_catalog.nextval('zz_clock.advances');"
                + " PERFORM pg_catalog.set_config('zz.clock', TG_ARGV[0], true); RETURN NEW; END; $$");
        fixture.exec("CREATE TRIGGER zz_clock_advance AFTER INSERT ON outbox FOR EACH ROW"
                + " WHEN (NEW.destination_type = 'WF_DEADLINE_V1') EXECUTE FUNCTION zz_clock.advance('" + second
                + "')");
    }

    private static void dropFixedClock() throws SQLException {
        fixture.exec("DROP TRIGGER IF EXISTS zz_clock_advance ON outbox");
        fixture.exec("DROP SCHEMA IF EXISTS zz_clock CASCADE");
    }

    // --- Helpers ---

    private static DefaultOutboxService serviceOn(Pool pool, DbSchemas schemas) {
        return new DefaultOutboxService(
                new PgInboxOutboxRepository(pool, new PgDbExceptionMapper(), schemas),
                graph.propagator(),
                new PgInboxOutboxExceptionMapper(),
                OutboxRelayConfig.builder().maxAttempts(RELAY_MAX_ATTEMPTS).build());
    }

    /**
     * Runs the work in one transaction on a fresh duplicated context with an ambient scope bound, as a producer in
     * an application would. The ambient scope is captured into the row's context; it never selects the row's scope.
     */
    private static <T> Future<T> inTransaction(Pool pool, Function<SqlConnection, Future<T>> work) {
        Promise<T> result = Promise.promise();
        ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        duplicate.runOnContext(ignored -> {
            ContextHolder.Scope ambient =
                    graph.holder().bind(ScopeContext.class, new ScopeContext(new ScopeKey(AMBIENT_SCOPE)));
            try {
                Future<T> transaction = pool.<T>withTransaction(connection -> {
                    try {
                        return work.apply(connection);
                    } catch (Throwable failure) {
                        return Future.failedFuture(failure);
                    }
                });
                transaction
                        .eventually(() -> {
                            ambient.close();
                            return Future.succeededFuture();
                        })
                        .onComplete(result);
            } catch (Throwable failure) {
                ambient.close();
                result.tryFail(failure);
            }
        });
        return result.future();
    }

    private static OutboxEntry entry(DestinationType type, String handle) {
        return draft(type).reply(new OutboxReplyControl(handle, false)).build();
    }

    private static OutboxEntry controlEntry() {
        return entry(DestinationType.SERVICE, newHandle());
    }

    private static OutboxEntry.OutboxEntryBuilder draft(DestinationType type) {
        return OutboxEntry.builder()
                .aggregateType("WorkflowInstance")
                .aggregateId(UUID.randomUUID().toString())
                .eventType("parcel.probe")
                .destinationType(type)
                .destination("parcel.track")
                .payload(Map.of("parcel", "p-1"))
                .headers(Map.of("x-app", "1"))
                .scopeKey(SCOPE);
    }

    private static String newHandle() {
        return UUID.randomUUID() + ":" + UUID.randomUUID();
    }

    private static OutboxMetadata metadataWith(String handle) {
        return new OutboxMetadata(
                DurableMetadata.empty(),
                new OutboxDeliveryMetadata(
                        Optional.empty(), Optional.empty(), Optional.of(new OutboxReplyControl(handle, false))));
    }

    private static String metadataJson(String handle, boolean completesLater) {
        return new JsonObject()
                .put("context", new JsonObject())
                .put(
                        "delivery",
                        new JsonObject()
                                .put(
                                        "reply",
                                        new JsonObject().put("handle", handle).put("completesLater", completesLater)))
                .encode();
    }

    /** Every column an ordinary and a reserved entry share, as published, and the metadata the service captured. */
    private static void assertEntryColumns(OutboxFixture target, long id, OutboxEntry entry) throws SQLException {
        Map<String, Object> row = target.outboxRow(id);
        assertEquals(entry.destinationType().id(), row.get("destination_type"));
        assertEquals(entry.destination(), row.get("destination"));
        assertEquals(entry.eventType(), row.get("event_type"));
        assertEquals(entry.aggregateType(), row.get("aggregate_type"));
        assertEquals(entry.aggregateId(), row.get("aggregate_id"));
        assertEquals(entry.scopeKey(), row.get("scope_key"));
        assertEquals("PENDING", row.get("state"));
        assertEquals(Integer.valueOf(0), row.get("attempt"));
        assertEquals(Integer.valueOf(RELAY_MAX_ATTEMPTS), row.get("max_attempts"));
        for (String empty :
                List.of("scheduled_at", "claimed_at", "claimed_by", "published_at", "last_error", "error_type")) {
            assertNull(row.get(empty), empty);
        }
        assertEquals(PAYLOAD, new JsonObject(target.string("SELECT payload::text FROM outbox WHERE id = ?", id)));
        assertEquals(HEADERS, new JsonObject(target.string("SELECT headers::text FROM outbox WHERE id = ?", id)));
        assertEquals(4, ((UUID) row.get("carrier_id")).version(), "a random carrier identity");
        OutboxMetadata metadata = OutboxMetadata.fromJson(
                new JsonObject(target.string("SELECT metadata::text FROM outbox WHERE id = ?", id)));
        assertEquals(Optional.of(entry.reply()), metadata.delivery().reply());
        assertEquals(Optional.empty(), metadata.delivery().delayedJob());
        assertEquals(
                Optional.of(new JsonObject().put("scopeKey", AMBIENT_SCOPE)),
                metadata.context().body("scope"),
                "the ambient scope is captured as context and does not select the row's scope");
    }

    private static Instant instantOf(Object timestamp) {
        return timestamp == null ? null : ((Timestamp) timestamp).toInstant();
    }

    /** The database clock at microsecond precision; no scenario reads the clock of the test host. */
    private static Instant databaseNow() throws SQLException {
        try (Connection connection = fixture.connect();
                PreparedStatement statement = connection.prepareStatement("SELECT clock_timestamp()");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getObject(1, OffsetDateTime.class).toInstant();
        }
    }

    /**
     * Collects notifications until the one for the given row has arrived, within a bound. Notifications arrive in
     * commit order, so anything announced before that row is in the result.
     */
    private static List<String> notificationsThrough(OutboxFixture.Listener listener, long lastId) throws SQLException {
        String last = Long.toString(lastId);
        List<String> seen = new ArrayList<>();
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!seen.contains(last) && System.nanoTime() < limit) {
            seen.addAll(listener.poll(200));
        }
        return seen;
    }

    private static List<Long> ids(OutboxFixture target) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (Connection connection = target.connect();
                PreparedStatement statement = connection.prepareStatement("SELECT id FROM outbox ORDER BY id");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                ids.add(rows.getLong(1));
            }
        }
        return ids;
    }

    /** The outcome of a guarded write whose failure the caller handled before it committed a later control entry. */
    private record HandledWrite(Optional<DeadlineWrite> write, Throwable failure, long controlId) {}

    /**
     * Runs the guarded write on a caller transaction that recovers from its failure, publishes an ordinary control
     * entry and commits, so a write the service wrongly admits stays stored and announced.
     */
    private static HandledWrite writeHandlingFailure(String handle, Instant cutoff) throws Exception {
        OutboxEntry entry = entry(RESERVED, handle);
        return await(inTransaction(fixture.pool(), tx -> {
            Future<Optional<DeadlineWrite>> write = deadlines.publishBefore(tx, entry, cutoff, Duration.ofSeconds(30));
            return write.transform(outcome -> {
                Optional<DeadlineWrite> written = outcome.succeeded() ? outcome.result() : Optional.empty();
                return service.publish(tx, controlEntry())
                        .map(control -> new HandledWrite(written, outcome.cause(), control.entryId()));
            });
        }));
    }

    /**
     * Nonblank handles that are not an instance id and a random version-4 wait id in lower-case canonical text,
     * separated by one colon. The first ones are the right length and make the UUID parser throw.
     */
    private static Map<String, String> malformedReplyHandles() {
        String instance = UUID.randomUUID().toString();
        String wait = UUID.randomUUID().toString();
        String upperCase = "3F2A9C1E-5B7D-4E8A-9C3B-1D2E4F6A8B0C";
        Map<String, String> malformed = new LinkedHashMap<>();
        malformed.put("no uuid on either side", "z".repeat(36) + ":" + "z".repeat(36));
        malformed.put("non-hex wait id", instance + ":gggggggg-gggg-4ggg-8ggg-gggggggggggg");
        malformed.put("non-hex instance id", "gggggggg-gggg-4ggg-8ggg-gggggggggggg:" + wait);
        malformed.put("wait id of version 1", instance + ":123e4567-e89b-12d3-a456-426614174000");
        malformed.put("wait id of version 7", instance + ":0190e5a0-7b1c-7a3e-8b2d-1f2e3d4c5b6a");
        malformed.put("nil wait id", instance + ":00000000-0000-0000-0000-000000000000");
        malformed.put("wait id of version 4 with another variant", instance + ":123e4567-e89b-42d3-0456-426614174000");
        malformed.put("upper-case wait id", instance + ":" + upperCase);
        malformed.put("upper-case instance id", upperCase + ":" + wait);
        malformed.put("another separator", instance + "-" + wait);
        malformed.put("no separator", instance + wait);
        malformed.put("leading space", " " + instance + ":" + wait);
        malformed.put("trailing space", instance + ":" + wait + " ");
        malformed.put("suffix after the wait id", instance + ":" + wait + ":1");
        malformed.put("signal key in place of a wait id", instance + ":order-approved");
        malformed.put("instance id alone", instance);
        return malformed;
    }

    /** The failure text, in any letter case, repeats neither the handle nor any part of it. */
    private static void assertDoesNotShow(String label, Throwable failure, String handle) {
        String shown = failure.toString().toLowerCase(Locale.ROOT);
        List<String> raw = new ArrayList<>(List.of(handle.strip()));
        for (String part : handle.strip().split(":")) {
            if (part.strip().length() >= 6) {
                raw.add(part.strip());
            }
        }
        for (String value : raw) {
            assertFalse(shown.contains(value.toLowerCase(Locale.ROOT)), label + ": the failure repeats the handle");
        }
    }

    private static Future<Optional<DeadlineWrite>> guardedWrite(
            Pool pool, DeadlineOutbox outbox, OutboxEntry entry, Instant cutoff, Duration budget) {
        return inTransaction(pool, tx -> outbox.publishBefore(tx, entry, cutoff, budget));
    }

    /** Waits, polling the database clock under a bound, until it is strictly after the moment. */
    private static void awaitDatabaseClockPast(Instant moment) throws Exception {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!databaseNow().isAfter(moment)) {
            if (System.nanoTime() > limit) {
                throw new AssertionError("the database clock did not pass " + moment);
            }
            TimeUnit.MILLISECONDS.sleep(10);
        }
    }

    /** Asserts that no notification precedes the one of a row committed afterwards, which proves none was sent. */
    private static void assertNothingAnnouncedBeforeControl(OutboxFixture.Listener listener) throws Exception {
        long control = await(inTransaction(fixture.pool(), tx -> service.publish(tx, controlEntry())))
                .entryId();
        assertEquals(List.of(Long.toString(control)), notificationsThrough(listener, control));
    }

    private static void assertRefused(String label, Future<?> write) throws Exception {
        try {
            await(write);
        } catch (ExecutionException refused) {
            return;
        }
        throw new AssertionError(label + " was not refused");
    }

    /** The stored times are the returned times, and the row is a fresh reserved row with the cutoff it was given. */
    private static void assertReservedColumns(OutboxFixture target, DeadlineWrite write, Instant cutoff)
            throws SQLException {
        Map<String, Object> row = target.outboxRow(write.entryId());
        assertEquals(write.admittedAt(), instantOf(row.get("admitted_at")));
        assertEquals(write.expiresAt(), instantOf(row.get("expires_at")));
        assertEquals(cutoff, instantOf(row.get("deadline_at")));
        assertEquals(write.admittedAt(), instantOf(row.get("available_at")), "available from the admission time");
        assertNull(row.get("claim_token"));
        assertNull(row.get("skip_reason"));
        assertTrue(write.admittedAt().isBefore(write.expiresAt()));
        assertFalse(write.expiresAt().isAfter(cutoff));
    }

    private static void installStall() throws SQLException {
        fixture.exec("CREATE TRIGGER zz_stall AFTER INSERT ON outbox FOR EACH ROW"
                + " WHEN (NEW.destination_type = 'WF_DEADLINE_V1') EXECUTE FUNCTION zz_stall('" + STALL + "')");
    }

    private static void dropStall() throws SQLException {
        fixture.exec("DROP TRIGGER IF EXISTS zz_stall ON outbox");
    }

    /** A session that holds the advisory lock the stall trigger waits for, until released or closed. */
    private static final class Stall implements AutoCloseable {
        private final Connection connection;
        private boolean held = true;

        Stall() throws SQLException {
            connection = fixture.connect();
            try {
                fixture.exec(connection, "SELECT pg_advisory_lock(" + STALL + ")");
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.close();
                } catch (SQLException suppressed) {
                    failure.addSuppressed(suppressed);
                }
                throw failure;
            }
        }

        void release() throws SQLException {
            if (held) {
                held = false;
                try (connection) {
                    fixture.exec(connection, "SELECT pg_advisory_unlock(" + STALL + ")");
                }
            }
        }

        @Override
        public void close() throws SQLException {
            release();
        }
    }

    private static void insertRaw(
            OutboxFixture target, String type, Object admittedAt, Object expiresAt, Object deadlineAt, String metadata)
            throws SQLException {
        target.exec(
                "INSERT INTO outbox (carrier_id, event_type, destination, destination_type, payload, metadata,"
                        + " admitted_at, expires_at, deadline_at) VALUES (?, 'probe', 'parcel.track', ?,"
                        + " '{}'::jsonb, ?::jsonb, ?::timestamptz, ?::timestamptz, ?::timestamptz)",
                UUID.randomUUID(),
                type,
                metadata,
                text(admittedAt),
                text(expiresAt),
                text(deadlineAt));
    }

    private static void assertRefusedRow(
            OutboxFixture target,
            String label,
            String type,
            Object admittedAt,
            Object expiresAt,
            Object deadlineAt,
            String metadata) {
        assertThrows(
                SQLException.class, () -> insertRaw(target, type, admittedAt, expiresAt, deadlineAt, metadata), label);
    }

    private static String text(Object moment) {
        return moment == null ? null : moment.toString();
    }

    private static void migrate(String schema, String targetVersion) {
        FluentConfiguration configuration = Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations("classpath:db/migration/inbox-outbox")
                .schemas(schema)
                .defaultSchema(schema);
        if (targetVersion != null) {
            configuration.target(MigrationVersion.fromVersion(targetVersion));
        }
        configuration.load().migrate();
    }
}
