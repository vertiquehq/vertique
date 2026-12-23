// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.await;
import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.failureOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dagger.Component;
import dev.vertique.context.ContextRuntimeModule;
import dev.vertique.context.DurableContextPropagator;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineWrite;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEntryState;
import dev.vertique.inboxoutbox.OutboxRecord;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.RelayCapabilities;
import dev.vertique.inboxoutbox.exception.InboxOutboxPersistenceException;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration tests for the opt-in expiry of an outbox entry of any destination type, against a real PostgreSQL
 * instance: the admission of a custom entry before its cutoff and its settlement as expired after it, the unchanged
 * ordinary entry, the write on a pool and on a connection without a transaction, the fence that keeps a claim without a fresh token from taking an expiring row, and the
 * administrative retry that keeps the expiry.
 *
 * <p>The fence scenario runs the claim and reaper statements of the last release, copied verbatim, because the point
 * is what a relay that predates the token does to a row it cannot know about. Every scenario reads the database
 * clock, never the clock of the test host.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class ExpiringWriteIT {
    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("outbox_expiring_write")
            .withMigration("classpath:db/migration/inbox-outbox");

    private static final DestinationType RESERVED = DestinationType.of("WF_DEADLINE_V1");
    private static final DestinationType ORDERS = DestinationType.of("ORDERS_V1");
    private static final String CHANNEL = "transactional_outbox_channel";
    private static final String SCOPE = "tenant-a";
    private static final String AMBIENT_SCOPE = "acme";
    private static final int RELAY_MAX_ATTEMPTS = 7;
    private static final String MAPPED = "messaging";
    private static final String UPGRADED = "upgraded";
    private static final long STALL = 4412;
    /** How far ahead of the write a cutoff lies when a scenario must cross it; the write must be parked well before. */
    private static final Duration CROSSING = Duration.ofSeconds(3);

    private static final String NODE = "node-a";
    private static final String OLD_RELAY = "old-relay";
    private static final String NEW_RELAY = "new-relay";

    /** A cutoff no scenario reaches. */
    private static final Duration FAR = Duration.ofMinutes(10);

    // The claim and reaper statements below are the ones the last release ships, unchanged: the claim is the prefix,
    // one predicate per destination type in play and the suffix, as the release builds it for a scope that admits every
    // row of a type. They name the table without a schema, so a scenario runs them with the schema on the search path.

    private static final String OLD_SQL_OUTBOX_CLAIM_PREFIX = "WITH eligible AS ("
            + "SELECT o.id FROM outbox o"
            + " WHERE o.state = 'PENDING'"
            + "   AND o.available_at <= NOW()"
            + "   AND (o.scheduled_at IS NULL OR o.scheduled_at <= NOW())"
            + "   AND (";

    private static final String OLD_SQL_OUTBOX_CLAIM_SUFFIX = ")"
            + "   AND ("
            + "       o.aggregate_id IS NULL"
            + "       OR o.id = ("
            + "           SELECT MIN(head.id) FROM outbox head"
            + "           WHERE head.aggregate_id = o.aggregate_id"
            + "             AND head.state IN ('PENDING', 'PROCESSING')"
            + "       )"
            + "   )"
            + " ORDER BY o.available_at ASC, o.id ASC"
            + " LIMIT $1"
            + " FOR UPDATE SKIP LOCKED"
            + ")"
            + " UPDATE outbox"
            + " SET state = 'PROCESSING', claimed_at = NOW(), claimed_by = $2, updated_at = NOW()"
            + " FROM eligible WHERE outbox.id = eligible.id"
            + " RETURNING outbox.*";

    private static final String OLD_SQL_RECLAIM_STALE =
            "UPDATE outbox SET state = 'PENDING', claimed_at = NULL, claimed_by = NULL, updated_at = NOW()"
                    + " WHERE state = 'PROCESSING' AND claimed_at < NOW() - ($1 * interval '1 millisecond')";

    static Vertx vertx;
    static OutboxFixture fixture;
    static ContextGraph graph;
    static DefaultOutboxService service;
    static PgInboxOutboxRepository repository;
    static PgOutboxOperations operations;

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
        graph = DaggerExpiringWriteIT_ContextGraph.create();
        repository = new PgInboxOutboxRepository(fixture.pool(), new PgDbExceptionMapper());
        service = serviceOn(fixture.pool(), DbSchemas.empty());
        operations = new PgOutboxOperations(fixture.pool(), new PgDbExceptionMapper(), DbSchemas.empty());
        fixture.exec("CREATE FUNCTION zz_stall() RETURNS trigger AS $$ BEGIN"
                + " PERFORM pg_advisory_lock(TG_ARGV[0]::bigint); PERFORM pg_advisory_unlock(TG_ARGV[0]::bigint);"
                + " RETURN NEW; END; $$ LANGUAGE plpgsql");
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

    // --- Tests ---
    @Test
    @DisplayName(
            "a custom entry with an expiry is admitted before its cutoff and stored already expired after it, through publish")
    void admitCustomEntry() throws Exception {
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            // Given/When: an entry that carries only an absolute expiry is published on a transaction
            Instant requested = databaseNow().plus(FAR);
            OutboxEntry byInstant = draft(ORDERS, "probe").expiresAt(requested).build();
            OutboxAdmission.Admitted first = admitted(byInstant);

            // Then: the row is the returned one, expires exactly then and is available from the admission time
            assertStoredExpiring(first, requested);
            assertEquals(List.of(Long.toString(first.entryId())), notificationsThrough(listener, first.entryId()));

            // Given/When: an entry that carries only a lifetime
            Duration lifetime = Duration.ofMinutes(5);
            OutboxAdmission.Admitted second =
                    admitted(draft(ORDERS, "probe").timeToLive(lifetime).build());

            // Then: it expires one lifetime after the admission time the write returned
            assertStoredExpiring(second, second.admittedAt().plus(lifetime));
            assertEquals(List.of(Long.toString(second.entryId())), notificationsThrough(listener, second.entryId()));

            // Given/When: both limits, the absolute one earlier
            Instant soon = databaseNow().plus(Duration.ofMinutes(1));
            OutboxAdmission.Admitted instantWins = admitted(draft(ORDERS, "probe")
                    .expiresAt(soon)
                    .timeToLive(Duration.ofHours(1))
                    .build());

            // Then: the absolute expiry is the effective one
            assertStoredExpiring(instantWins, soon);
            notificationsThrough(listener, instantWins.entryId());

            // Given/When: both limits, the lifetime earlier
            Instant late = databaseNow().plus(Duration.ofHours(1));
            OutboxAdmission.Admitted lifetimeWins = admitted(draft(ORDERS, "probe")
                    .expiresAt(late)
                    .timeToLive(Duration.ofMinutes(1))
                    .build());

            // Then: admission time plus the lifetime is the effective expiry
            assertStoredExpiring(lifetimeWins, lifetimeWins.admittedAt().plus(Duration.ofMinutes(1)));
            notificationsThrough(listener, lifetimeWins.entryId());

            // Given/When: limits with parts finer than the database stores
            Instant fine = databaseNow().plus(FAR);
            Instant requestedFine = fine.plusNanos(789);
            OutboxAdmission.Admitted truncated =
                    admitted(draft(ORDERS, "probe").expiresAt(requestedFine).build());

            // Then: the stored expiry is the requested one cut down to whole microseconds, never later than asked
            assertStoredExpiring(truncated, fine);
            assertFalse(truncated.expiresAt().isAfter(requestedFine), "never later than asked");
            notificationsThrough(listener, truncated.entryId());

            Duration fineLifetime = Duration.ofMinutes(5).plusNanos(1_999);
            OutboxAdmission.Admitted truncatedLifetime =
                    admitted(draft(ORDERS, "probe").timeToLive(fineLifetime).build());
            assertStoredExpiring(
                    truncatedLifetime,
                    truncatedLifetime.admittedAt().plus(Duration.ofMinutes(5)).plusNanos(1_000));
            assertFalse(
                    truncatedLifetime
                            .expiresAt()
                            .isAfter(truncatedLifetime.admittedAt().plus(fineLifetime)),
                    "never later than asked");
            notificationsThrough(listener, truncatedLifetime.entryId());

            // Given/When: an entry that is scheduled before its expiry
            Instant scheduled = databaseNow().plusSeconds(30);
            OutboxAdmission.Admitted delayed = admitted(draft(ORDERS, "probe")
                    .expiresAt(fine)
                    .scheduledAt(scheduled)
                    .build());

            // Then: it becomes available at the later of the admission time and its schedule
            Map<String, Object> delayedRow = fixture.outboxRow(delayed.entryId());
            assertEquals(scheduled, instantOf(delayedRow.get("scheduled_at")));
            assertEquals(scheduled, instantOf(delayedRow.get("available_at")), "available when scheduled");
            assertEquals(fine, instantOf(delayedRow.get("expires_at")));
            notificationsThrough(listener, delayed.entryId());

            // Given/When: an entry that asks to become available later through availableAt
            Instant later = databaseNow().plusSeconds(20);
            OutboxAdmission.Admitted held = admitted(
                    draft(ORDERS, "probe").expiresAt(fine).availableAt(later).build());

            // Then: the later availability is kept, as ordinary publication keeps it
            assertEquals(
                    later, instantOf(fixture.outboxRow(held.entryId()).get("available_at")), "available when asked");
            notificationsThrough(listener, held.entryId());

            // Given/When: an absolute expiry that had already passed when the entry is written
            Instant past = databaseNow().minusSeconds(1);
            OutboxAdmission.Expired byPastInstant =
                    expired(draft(ORDERS, "probe").expiresAt(past).build());

            // Then: the result names the row, which is stored settled as expired and never claimable
            assertStoredExpired(byPastInstant, past);

            // Given/When: both limits, the absolute one already passed and the lifetime far off
            Instant earlier = databaseNow().minusSeconds(2);
            OutboxAdmission.Expired byPastBoth = expired(draft(ORDERS, "probe")
                    .expiresAt(earlier)
                    .timeToLive(Duration.ofHours(1))
                    .build());

            // Then: the passed absolute expiry is the effective one and the row is settled the same way
            assertStoredExpired(byPastBoth, earlier);
            assertNotEquals(byPastInstant.entryId(), byPastBoth.entryId(), "each write stores its own row");

            // Given/When: an entry whose only limit is a lifetime that truncates to zero microseconds
            OutboxAdmission.Expired zeroLifetime = expired(
                    draft(ORDERS, "probe").timeToLive(Duration.ofNanos(500)).build());

            // Then: the expiry is the admission time itself, so the entry expires on arrival and is stored settled
            assertEquals(zeroLifetime.checkedAt(), zeroLifetime.expiresAt(), "expires at the check time");
            assertStoredExpired(zeroLifetime, zeroLifetime.checkedAt());

            // And: only the control row is announced besides the expired rows, which a relay that wakes finds settled
            long control = await(inTransaction(fixture.pool(), tx -> service.publish(tx, controlEntry())))
                    .entryId();
            List<String> announced = new ArrayList<>(notificationsThrough(listener, control));
            announced.remove(Long.toString(byPastInstant.entryId()));
            announced.remove(Long.toString(byPastBoth.entryId()));
            announced.remove(Long.toString(zeroLifetime.entryId()));
            assertEquals(List.of(Long.toString(control)), announced);

            // Given/When: an expiry outside the years the database stores, and a lifetime that overflows them
            fixture.reset();
            Map<String, OutboxEntry> refused = new LinkedHashMap<>();
            refused.put(
                    "expiry before year 1",
                    draft(ORDERS, "probe")
                            .expiresAt(Instant.parse("0000-12-31T23:59:59Z"))
                            .build());
            refused.put(
                    "expiry in year 10000",
                    draft(ORDERS, "probe")
                            .expiresAt(Instant.parse("+10000-01-01T00:00:00Z"))
                            .build());
            for (Map.Entry<String, OutboxEntry> candidate : refused.entrySet()) {
                fixture.reset();
                Handled<OutboxAdmission> handled = attempt(tx -> service.publish(tx, candidate.getValue()));

                // Then: it fails as an invalid argument, never as an expired result, and leaves no row or notification
                assertNotNull(handled.failure(), candidate.getKey() + " was not refused");
                assertInstanceOf(IllegalArgumentException.class, handled.failure(), candidate.getKey());
                assertOnlyControlsRemain(handled, listener, candidate.getKey());
            }
            fixture.reset();
            Future<OutboxAdmission> overflow = inTransaction(
                    fixture.pool(),
                    tx -> service.publish(
                            tx,
                            draft(ORDERS, "probe")
                                    .timeToLive(Duration.ofDays(150_000_000L))
                                    .build()));

            // Then: the future fails, never as an expired result, and no row remains
            assertNotNull(failureOf(overflow), "an overflowing lifetime must fail, not expire");
            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox"));
            notificationsThrough(
                    listener,
                    await(inTransaction(fixture.pool(), tx -> service.publish(tx, controlEntry())))
                            .entryId());

            // Given/When: an insert that is held up after it wrote its row, past the cutoff
            fixture.reset();
            settlesExpiredWhenInsertStallCrossesCutoff(listener);
        }
    }

    /** The insert parks on an advisory lock after writing its row; the cutoff passes; the row must come back settled. */
    private static void settlesExpiredWhenInsertStallCrossesCutoff(OutboxFixture.Listener listener) throws Exception {
        fixture.exec("CREATE TRIGGER zz_stall AFTER INSERT ON outbox FOR EACH ROW"
                + " WHEN (NEW.destination_type = 'ORDERS_V1') EXECUTE FUNCTION zz_stall('" + STALL + "')");
        try (Stall stall = new Stall()) {
            Instant cutoff = databaseNow().plus(CROSSING);
            OutboxEntry entry = draft(ORDERS, "probe").expiresAt(cutoff).build();
            Future<Handled<OutboxAdmission>> pending =
                    inTransaction(fixture.pool(), tx -> service.publish(tx, controlEntry())
                            .compose(before -> service.publish(tx, entry).compose(admission -> service.publish(
                                            tx, controlEntry())
                                    .map(after -> new Handled<>(admission, null, before.entryId(), after.entryId())))));
            fixture.awaitLockWaiters(1);
            assertTrue(databaseNow().isBefore(cutoff), "the insert must be parked before the cutoff");
            while (!databaseNow().isAfter(cutoff)) {
                TimeUnit.MILLISECONDS.sleep(10);
            }
            stall.release();

            // Then: the result is Expired, not an empty result or a missing row, and its row is the settled one
            Handled<OutboxAdmission> crossed = await(pending);
            OutboxAdmission.Expired expired = assertInstanceOf(
                    OutboxAdmission.Expired.class, crossed.value(), "the write took the expired outcome");
            assertStoredExpired(expired, cutoff);
            assertEquals(1L, fixture.longValue("SELECT count(*) FROM outbox WHERE destination_type = 'ORDERS_V1'"));
            assertEquals(3L, fixture.longValue("SELECT count(*) FROM outbox"), "the surrounding rows committed");

            // And: the surrounding rows were announced, in order
            List<String> announced = new ArrayList<>(notificationsThrough(listener, crossed.afterId()));
            announced.remove(Long.toString(expired.entryId()));
            assertEquals(List.of(Long.toString(crossed.beforeId()), Long.toString(crossed.afterId())), announced);
        } finally {
            fixture.exec("DROP TRIGGER IF EXISTS zz_stall ON outbox");
        }
    }

    /** A session that holds the advisory lock the stall trigger waits for, until released or closed. */
    private static final class Stall implements AutoCloseable {
        private final Connection connection;
        private boolean held = true;

        Stall() throws SQLException {
            connection = fixture.connect();
            fixture.exec(connection, "SELECT pg_advisory_lock(" + STALL + ")");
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

    @Test
    @DisplayName("an ordinary entry is stored unchanged and returns Admitted with its row id and no expiry")
    void publishOrdinaryEntry() throws Exception {
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            // Given/When: an entry with no expiry is published, and a row with the same values is stored directly
            OutboxEntry plain = draft(ORDERS, "plain").build();
            OutboxAdmission result = await(inTransaction(fixture.pool(), tx -> service.publish(tx, plain)));
            long direct = insertEquivalentRow(plain);

            // Then: it returns Admitted naming the stored row, at the row's creation time and without an expiry
            OutboxAdmission.Admitted published = assertInstanceOf(OutboxAdmission.Admitted.class, result);
            Map<String, Object> stored = fixture.outboxRow(published.entryId());
            assertNotNull(stored, "the returned id names the row");
            assertNull(published.expiresAt());
            assertEquals(instantOf(stored.get("created_at")), published.admittedAt());

            // And: it is stored with the columns of today's path, none of them carrying an expiry
            Map<String, Object> expected = fixture.outboxRow(direct);
            for (String column : List.of(
                    "destination_type",
                    "destination",
                    "event_type",
                    "state",
                    "attempt",
                    "max_attempts",
                    "scope_key",
                    "scheduled_at",
                    "claimed_at",
                    "claimed_by",
                    "published_at",
                    "last_error",
                    "error_type",
                    "expires_at",
                    "admitted_at",
                    "deadline_at",
                    "claim_token",
                    "skip_reason")) {
                assertEquals(expected.get(column), stored.get(column), column);
            }
            assertNull(stored.get("expires_at"));
            assertEquals(instantOf(stored.get("created_at")), instantOf(stored.get("available_at")));
            notificationsThrough(listener, published.entryId());
        }
    }

    @Test
    @DisplayName(
            "a pool writes an expiring entry in its own transaction, a connection without a transaction writes none, and a late schedule is refused")
    void writeOutsideCallerTransaction() throws Exception {
        try (OutboxFixture.Listener listener = fixture.listen(CHANNEL)) {
            Instant cutoff = databaseNow().plus(FAR);

            // Given/When: the control, an expiring entry on a caller's transaction
            OutboxAdmission.Admitted control =
                    admitted(draft(ORDERS, "control-expiring").expiresAt(cutoff).build());

            // Then: it is admitted, so each case below differs from it in the client alone
            assertStoredExpiring(control, cutoff);
            notificationsThrough(listener, control.entryId());

            // Given/When: the same entry is published on a pool, which has no caller transaction
            OutboxAdmission viaPool = await(onContext(() -> service.publish(
                    fixture.pool(), draft(ORDERS, "via-pool").expiresAt(cutoff).build())));

            // Then: it is admitted and its row is committed in the pool's own transaction, with its expiry
            OutboxAdmission.Admitted pooled = assertInstanceOf(OutboxAdmission.Admitted.class, viaPool);
            assertEquals(cutoff, pooled.expiresAt());
            Map<String, Object> pooledRow = fixture.outboxRow(pooled.entryId());
            assertNotNull(pooledRow, "the pool's write is committed");
            assertEquals("PENDING", pooledRow.get("state"));
            assertEquals(cutoff, instantOf(pooledRow.get("expires_at")));
            assertEquals(pooled.admittedAt(), instantOf(pooledRow.get("available_at")));
            notificationsThrough(listener, pooled.entryId());

            // And: an ordinary entry on the pool is stored as it always was
            OutboxAdmission ordinaryViaPool = await(onContext(() -> service.publish(
                    fixture.pool(), draft(ORDERS, "ordinary-pool").build())));
            OutboxAdmission.Admitted ordinaryPooled = assertInstanceOf(OutboxAdmission.Admitted.class, ordinaryViaPool);
            assertNull(ordinaryPooled.expiresAt());
            assertNotNull(fixture.outboxRow(ordinaryPooled.entryId()));
            notificationsThrough(listener, ordinaryPooled.entryId());

            // Given/When: an ordinary entry and an expiring entry on a connection with no open transaction
            OutboxAdmission ordinaryBare = await(onContext(() -> fixture.pool()
                    .withConnection(connection -> service.publish(
                            connection, draft(ORDERS, "ordinary-bare").build()))));
            Future<OutboxAdmission> expiringBare = onContext(() -> fixture.pool()
                    .withConnection(connection -> service.publish(
                            connection,
                            draft(ORDERS, "expiring-bare").expiresAt(cutoff).build())));

            // Then: the ordinary entry is inserted with autocommit as today
            OutboxAdmission.Admitted bare = assertInstanceOf(OutboxAdmission.Admitted.class, ordinaryBare);
            assertNotNull(fixture.outboxRow(bare.entryId()), "the ordinary entry is committed by autocommit");
            notificationsThrough(listener, bare.entryId());

            // And: the entry with expiry fails with a database error and no row of it is written
            Throwable failure = failureOf(expiringBare);
            assertNotNull(failure, "an expiring entry without a transaction must fail");
            assertInstanceOf(InboxOutboxPersistenceException.class, failure);
            assertEquals(0L, fixture.longValue("SELECT count(*) FROM outbox WHERE event_type = 'expiring-bare'"));

            // Given/When: a schedule before the expiry is the control for the late schedules that follow
            fixture.reset();
            Instant soon = databaseNow().plusSeconds(30);
            Handled<OutboxAdmission> scheduled = attempt(tx -> service.publish(
                    tx,
                    draft(ORDERS, "probe").expiresAt(cutoff).scheduledAt(soon).build()));

            // Then: it is admitted, with the caller's rows around it
            assertNull(scheduled.failure(), "the control must be admitted");
            assertInstanceOf(OutboxAdmission.Admitted.class, scheduled.value());
            assertEquals(1L, fixture.longValue("SELECT count(*) FROM outbox WHERE event_type = 'probe'"));
            assertEquals(
                    List.of(
                            Long.toString(scheduled.beforeId()),
                            Long.toString(scheduled.value().entryId()),
                            Long.toString(scheduled.afterId())),
                    notificationsThrough(listener, scheduled.afterId()));

            // Given/When: each late schedule goes through a transaction whose caller carries on after the failure
            Map<String, OutboxEntry> refused = new LinkedHashMap<>();
            refused.put(
                    "schedule at the expiry",
                    draft(ORDERS, "probe").expiresAt(cutoff).scheduledAt(cutoff).build());
            refused.put(
                    "schedule after the expiry",
                    draft(ORDERS, "probe")
                            .expiresAt(cutoff)
                            .scheduledAt(cutoff.plusSeconds(1))
                            .build());
            refused.put(
                    "schedule after the end of the lifetime",
                    draft(ORDERS, "probe")
                            .timeToLive(Duration.ofMinutes(1))
                            .scheduledAt(databaseNow().plus(Duration.ofMinutes(5)))
                            .build());
            for (Map.Entry<String, OutboxEntry> candidate : refused.entrySet()) {
                fixture.reset();
                Handled<OutboxAdmission> handled = attempt(tx -> service.publish(tx, candidate.getValue()));

                // Then: it fails as an invalid argument, never as an expired result, and leaves no row or notification
                assertNotNull(handled.failure(), candidate.getKey() + " was not refused");
                assertInstanceOf(IllegalArgumentException.class, handled.failure(), candidate.getKey());
                assertOnlyControlsRemain(handled, listener, candidate.getKey());
            }
        }
    }

    @Test
    @DisplayName(
            "a claim that stamps no fresh token never takes an expiring row, in fresh, mapped and upgraded schemas")
    void fenceUngatedClaim() throws Exception {
        fixture.exec("DROP SCHEMA IF EXISTS " + MAPPED + " CASCADE");
        fixture.exec("DROP SCHEMA IF EXISTS " + UPGRADED + " CASCADE");
        migrate(MAPPED, null);
        migrate(UPGRADED, "1");
        OutboxFixture mapped = new OutboxFixture(db, vertx, MAPPED);
        OutboxFixture upgraded = new OutboxFixture(db, vertx, UPGRADED);
        try {
            seedLegacyRows(upgraded);
            migrate(UPGRADED, null);
            assertFencedIn(new Place("public", fixture));
            assertFencedIn(new Place(MAPPED, mapped));
            assertFencedIn(new Place(UPGRADED, upgraded));
        } finally {
            mapped.close();
            upgraded.close();
            fixture.exec("DROP SCHEMA IF EXISTS " + MAPPED + " CASCADE");
            fixture.exec("DROP SCHEMA IF EXISTS " + UPGRADED + " CASCADE");
        }
    }

    @Test
    @DisplayName("an administrative retry of a dead-lettered or discarded reserved row keeps its carrier and expiry")
    void retryKeepsExpiry() throws Exception {
        // Given: two reserved rows admitted with an expiry, claimed and dead-lettered, one of them then discarded
        long dead = publishReserved(fixture, service, UUID.randomUUID().toString());
        long discarded = publishReserved(fixture, service, UUID.randomUUID().toString());
        RelayCapabilities reserved = new RelayCapabilities(Map.of(RESERVED, ClaimScope.all()));
        List<OutboxRecord> claimed = await(repository.claimBatch(10, NODE, reserved));
        assertEquals(2, claimed.size());
        for (OutboxRecord record : claimed) {
            assertTrue(await(repository.markDeadLetter(
                    record.id(), NODE, record.deadlineClaim().generation(), "boom", "java.io.IOException")));
        }
        await(operations.discard(discarded, OutboxEntryState.DEAD_LETTER));
        Map<Long, Map<String, Object>> before = new LinkedHashMap<>();
        before.put(dead, fixture.outboxRow(dead));
        before.put(discarded, fixture.outboxRow(discarded));
        assertEquals("DEAD_LETTER", before.get(dead).get("state"));
        assertEquals("DISCARDED", before.get(discarded).get("state"));

        // When: an operator retries each with the state it is in
        await(operations.retry(dead, OutboxEntryState.DEAD_LETTER));
        await(operations.retry(discarded, OutboxEntryState.DISCARDED));

        // Then: each is pending again with its carrier and exactly the expiry it had, neither removed nor extended
        for (Map.Entry<Long, Map<String, Object>> entry : before.entrySet()) {
            Map<String, Object> was = entry.getValue();
            Map<String, Object> now = fixture.outboxRow(entry.getKey());
            assertEquals("PENDING", now.get("state"));
            assertEquals(was.get("carrier_id"), now.get("carrier_id"));
            assertNotNull(was.get("expires_at"));
            assertEquals(instantOf(was.get("expires_at")), instantOf(now.get("expires_at")));
            assertEquals(instantOf(was.get("admitted_at")), instantOf(now.get("admitted_at")));
            assertEquals(instantOf(was.get("deadline_at")), instantOf(now.get("deadline_at")));
            assertNull(now.get("claim_token"));
            assertNull(now.get("claimed_by"));
        }

        // Given: two custom rows written by the expiring write, taken under a fresh token the way a gated relay would
        // (the in-tree relay cannot claim them yet), then dead-lettered, one of them then discarded
        long customDead =
                publishWithExpiryIn(fixture, service, UUID.randomUUID().toString());
        long customDiscarded =
                publishWithExpiryIn(fixture, service, UUID.randomUUID().toString());
        for (long id : List.of(customDead, customDiscarded)) {
            UUID token = UUID.randomUUID();
            fixture.exec(
                    "UPDATE outbox SET state = 'PROCESSING', claimed_at = NOW(), claimed_by = ?,"
                            + " claim_token = ? WHERE id = ?",
                    NODE,
                    token,
                    id);
            assertEquals("PROCESSING", fixture.outboxRow(id).get("state"), "the fence lets a fresh token through");
            assertTrue(await(repository.markDeadLetter(id, NODE, token, "boom", "java.io.IOException")));
        }
        await(operations.discard(customDiscarded, OutboxEntryState.DEAD_LETTER));
        Map<Long, Map<String, Object>> customBefore = new LinkedHashMap<>();
        customBefore.put(customDead, fixture.outboxRow(customDead));
        customBefore.put(customDiscarded, fixture.outboxRow(customDiscarded));
        assertEquals("DEAD_LETTER", customBefore.get(customDead).get("state"));
        assertEquals("DISCARDED", customBefore.get(customDiscarded).get("state"));

        // When: an operator retries each with the state it is in
        await(operations.retry(customDead, OutboxEntryState.DEAD_LETTER));
        await(operations.retry(customDiscarded, OutboxEntryState.DISCARDED));

        // Then: each is pending again with its carrier and exactly the expiry it had
        for (Map.Entry<Long, Map<String, Object>> entry : customBefore.entrySet()) {
            Map<String, Object> was = entry.getValue();
            Map<String, Object> now = fixture.outboxRow(entry.getKey());
            assertEquals("PENDING", now.get("state"));
            assertEquals(was.get("carrier_id"), now.get("carrier_id"));
            assertNotNull(was.get("expires_at"));
            assertEquals(instantOf(was.get("expires_at")), instantOf(now.get("expires_at")));
            assertNull(now.get("admitted_at"));
            assertNull(now.get("deadline_at"));
            assertNull(now.get("claim_token"));
            assertNull(now.get("claimed_by"));
        }
    }

    // --- Fence scenarios ---

    /** Where a fence scenario runs: the schema name the statements resolve through and the fixture that reaches it. */
    private record Place(String schema, OutboxFixture target) {
        DbSchemas schemas() {
            return "public".equals(schema) ? DbSchemas.empty() : new DbSchemas(Map.of("inbox-outbox", schema));
        }

        DefaultOutboxService service() {
            return serviceOn(target.pool(), schemas());
        }

        PgInboxOutboxRepository repository() {
            return new PgInboxOutboxRepository(target.pool(), new PgDbExceptionMapper(), schemas());
        }
    }

    private static void assertFencedIn(Place place) throws Exception {
        String label = place.schema();
        DefaultOutboxService placed = place.service();
        // Cases a and b: a reserved row; case e: a custom row written by the expiring write, last, so the cases that
        // need no new write stand on their own.
        assertOldClaimSkips(
                label + ": a reserved row admitted by the guarded write",
                place,
                List.of(ORDERS, RESERVED),
                aggregate -> publishReserved(place.target(), placed, aggregate));
        assertOldClaimSkipsAfterRequeue(label, place);
        assertOldClaimSkips(
                label + ": a custom row admitted by the expiring write",
                place,
                List.of(ORDERS),
                aggregate -> publishWithExpiryIn(place.target(), placed, aggregate));
    }

    /**
     * One aggregate holds an ordinary row, the expiring row and another ordinary row, in that order. The released
     * claim delivers the first, then leaves the expiring row and the row behind it alone.
     */
    private static void assertOldClaimSkips(String label, Place place, List<DestinationType> types, Writer row2)
            throws Exception {
        // Given: the rows in order on one aggregate
        clear(place);
        String aggregate = UUID.randomUUID().toString();
        long first = publishOrdinary(place, aggregate);
        long expiring = row2.write(aggregate);
        long third = publishOrdinary(place, aggregate);

        // When: the released relay claims, finishes the first row and claims again
        assertEquals(List.of(first), oldClaim(place, types), label + ": the first claim delivers the first row");
        place.target().exec("UPDATE outbox SET state = 'PUBLISHED', published_at = NOW() WHERE id = ?", first);
        List<Long> second = oldClaim(place, types);

        // Then: the expiring row is not claimed, nor is the row behind it, and nothing was sent unguarded
        assertEquals(List.of(), second, label + ": the released claim must leave the expiring row");
        assertPending(place, expiring, label);
        assertPending(place, third, label);
        assertNoUnguardedProcessing(place, label);
    }

    /** A claim that stamped a token, a lease that ran out and a reaper that kept the token: still no claim without one. */
    private static void assertOldClaimSkipsAfterRequeue(String label, Place place) throws Exception {
        // Given: a gated claim holds the expiring row under a fresh token, and the released reaper requeues it
        clear(place);
        DefaultOutboxService placed = place.service();
        String aggregate = UUID.randomUUID().toString();
        List<DestinationType> types = List.of(ORDERS, RESERVED);
        long first = publishOrdinary(place, aggregate);
        long expiring = publishReserved(place.target(), placed, aggregate);
        long third = publishOrdinary(place, aggregate);
        assertEquals(List.of(first), oldClaim(place, types));
        place.target().exec("UPDATE outbox SET state = 'PUBLISHED', published_at = NOW() WHERE id = ?", first);
        RelayCapabilities caps = new RelayCapabilities(Map.of(ORDERS, ClaimScope.all(), RESERVED, ClaimScope.all()));
        PgInboxOutboxRepository current = place.repository();
        List<OutboxRecord> gated = await(current.claimBatch(10, NEW_RELAY, caps));
        assertEquals(List.of(expiring), ids(gated), label + ": the current claim takes the reserved row");
        UUID firstToken = (UUID) place.target().outboxRow(expiring).get("claim_token");
        assertNotNull(firstToken, label + ": the current claim stamps a token");
        place.target().exec("UPDATE outbox SET claimed_at = NOW() - interval '1 hour' WHERE id = ?", expiring);
        await(run(place, OLD_SQL_RECLAIM_STALE, Tuple.of(1000L)));
        Map<String, Object> requeued = place.target().outboxRow(expiring);
        assertEquals("PENDING", requeued.get("state"), label + ": the reaper requeued the row");
        assertEquals(firstToken, requeued.get("claim_token"), label + ": the released reaper keeps the token");

        // When: the released claim tries the requeued row
        List<Long> claimedByOld = oldClaim(place, types);

        // Then: the row stays pending under its old token and nothing was sent unguarded
        assertEquals(List.of(), claimedByOld, label + ": the released claim must leave the requeued row");
        assertPending(place, expiring, label);
        assertEquals(firstToken, place.target().outboxRow(expiring).get("claim_token"));
        assertNoUnguardedProcessing(place, label);

        // When: the current claim stamps a new token
        List<OutboxRecord> again = await(current.claimBatch(10, NEW_RELAY, caps));

        // Then: it takes the row under a token distinct from the one before
        assertEquals(List.of(expiring), ids(again), label + ": the current claim still takes the reserved row");
        Map<String, Object> reclaimed = place.target().outboxRow(expiring);
        assertEquals("PROCESSING", reclaimed.get("state"));
        assertEquals(NEW_RELAY, reclaimed.get("claimed_by"));
        assertNotNull(reclaimed.get("claim_token"));
        assertNotEquals(firstToken, reclaimed.get("claim_token"), label + ": a fresh, distinct token");

        // When: the row is finished and the released claim looks again
        place.target().exec("UPDATE outbox SET state = 'PUBLISHED', published_at = NOW() WHERE id = ?", expiring);
        List<Long> behind = oldClaim(place, types);

        // Then: the ordinary row behind it, which carries no expiry, is still claimed without a token
        assertEquals(List.of(third), behind, label + ": an ordinary row is still claimed by the released claim");
        Map<String, Object> ordinary = place.target().outboxRow(third);
        assertEquals("PROCESSING", ordinary.get("state"));
        assertNull(ordinary.get("expires_at"));
        assertNull(ordinary.get("claim_token"));
    }

    private static List<Long> oldClaim(Place place, List<DestinationType> types) throws Exception {
        StringBuilder predicates = new StringBuilder();
        Tuple params = Tuple.tuple();
        params.addInteger(10);
        params.addString(OLD_RELAY);
        int index = 2;
        for (DestinationType type : types) {
            index++;
            params.addString(type.id());
            predicates.append(predicates.length() == 0 ? "" : " OR ").append("(o.destination_type = $" + index + ")");
        }
        List<Row> rows =
                await(run(place, OLD_SQL_OUTBOX_CLAIM_PREFIX + predicates + OLD_SQL_OUTBOX_CLAIM_SUFFIX, params));
        List<Long> claimed = new ArrayList<>();
        for (Row row : rows) {
            claimed.add(row.getLong("id"));
        }
        return claimed;
    }

    /** Runs a statement that names the table without a schema, with the place's schema on the search path. */
    private static Future<List<Row>> run(Place place, String sql, Tuple params) {
        return place.target().pool().withTransaction(connection -> connection
                .query("SET LOCAL search_path TO " + place.schema())
                .execute()
                .compose(ignored -> connection.preparedQuery(sql).execute(params))
                .map(rows -> {
                    List<Row> collected = new ArrayList<>();
                    for (Row row : rows) {
                        collected.add(row);
                    }
                    return collected;
                }));
    }

    private static void assertPending(Place place, long id, String label) throws SQLException {
        Map<String, Object> row = place.target().outboxRow(id);
        assertEquals("PENDING", row.get("state"), label + ": row " + id + " stays pending");
        assertNull(row.get("claimed_by"), label + ": row " + id + " is held by no relay");
    }

    /** No row with an expiry is held in PROCESSING by the relay that stamps no token. */
    private static void assertNoUnguardedProcessing(Place place, String label) throws SQLException {
        assertEquals(
                0L,
                place.target()
                        .longValue(
                                "SELECT count(*) FROM outbox WHERE expires_at IS NOT NULL"
                                        + " AND state = 'PROCESSING' AND claimed_by = ?",
                                OLD_RELAY),
                label + ": an expiring row was moved to PROCESSING without a fresh token");
    }

    private static void clear(Place place) throws SQLException {
        place.target().exec("DELETE FROM outbox WHERE destination_type IN ('ORDERS_V1', 'WF_DEADLINE_V1')");
    }

    private static long publishOrdinary(Place place, String aggregate) throws Exception {
        OutboxEntry entry = draft(ORDERS, "ordinary").aggregateId(aggregate).build();
        DefaultOutboxService placed = place.service();
        return await(inTransaction(place.target().pool(), tx -> placed.publish(tx, entry)))
                .entryId();
    }

    /** Writes the second row of a scenario's aggregate. */
    @FunctionalInterface
    private interface Writer {
        long write(String aggregate) throws Exception;
    }

    private static long publishReserved(OutboxFixture target, DefaultOutboxService placed, String aggregate)
            throws Exception {
        Instant cutoff = databaseNow().plus(FAR);
        OutboxEntry entry = draft(RESERVED, "reserved")
                .aggregateId(aggregate)
                .reply(new OutboxReplyControl(UUID.randomUUID() + ":" + UUID.randomUUID(), false))
                .build();
        DeadlineOutbox deadlines = placed;
        Optional<DeadlineWrite> write = await(
                inTransaction(target.pool(), tx -> deadlines.publishBefore(tx, entry, cutoff, Duration.ofMinutes(5))));
        return write.orElseThrow(() -> new AssertionError("the reserved row elapsed"))
                .entryId();
    }

    private static long publishWithExpiryIn(OutboxFixture target, DefaultOutboxService placed, String aggregate)
            throws Exception {
        OutboxEntry entry =
                draft(ORDERS, "expiring").aggregateId(aggregate).timeToLive(FAR).build();
        OutboxAdmission admission = await(inTransaction(target.pool(), tx -> placed.publish(tx, entry)));
        return assertInstanceOf(OutboxAdmission.Admitted.class, admission, "the expiring row elapsed")
                .entryId();
    }

    private static List<Long> ids(List<OutboxRecord> records) {
        List<Long> ids = new ArrayList<>();
        for (OutboxRecord record : records) {
            ids.add(record.id());
        }
        return ids;
    }

    private static void seedLegacyRows(OutboxFixture target) throws SQLException {
        for (OutboxEntryState state : OutboxEntryState.values()) {
            target.exec(
                    "INSERT INTO outbox (carrier_id, event_type, destination, destination_type, payload, state)"
                            + " VALUES (?, 'legacy.event', ?, 'SERVICE', '{}'::jsonb, ?)",
                    UUID.randomUUID(),
                    "legacy-" + state.name(),
                    state.name());
        }
    }

    // --- Admission helpers ---

    /** The outcome of work a caller handled before it committed: its value or failure, and the controls around it. */
    private record Handled<T>(T value, Throwable failure, long beforeId, long afterId) {}

    /**
     * Runs the work on a caller transaction that publishes an ordinary control entry first, recovers from any
     * failure of the work, publishes another control entry and commits, so a write wrongly kept stays stored and
     * announced and the caller's own writes show they survived.
     */
    private static <T> Handled<T> attempt(Function<SqlConnection, Future<T>> work) throws Exception {
        return await(inTransaction(fixture.pool(), tx -> service.publish(tx, controlEntry())
                .compose(before -> work.apply(tx).transform(outcome -> service.publish(tx, controlEntry())
                        .map(after -> new Handled<>(
                                outcome.succeeded() ? outcome.result() : null,
                                outcome.cause(),
                                before.entryId(),
                                after.entryId()))))));
    }

    /** Only the two control entries were committed, in order, and only they were announced. */
    private static void assertOnlyControlsRemain(Handled<?> handled, OutboxFixture.Listener listener, String label)
            throws SQLException {
        assertEquals(
                0L,
                fixture.longValue("SELECT count(*) FROM outbox WHERE event_type = 'probe'"),
                label + ": no row of the refused entry");
        assertEquals(2L, fixture.longValue("SELECT count(*) FROM outbox"), label + ": the caller's own rows remain");
        assertEquals(
                List.of(Long.toString(handled.beforeId()), Long.toString(handled.afterId())),
                notificationsThrough(listener, handled.afterId()),
                label + ": only the control entries were announced");
    }

    /** Publishes the entry on a transaction and returns the Admitted result, read between two database clock readings. */
    private static OutboxAdmission.Admitted admitted(OutboxEntry entry) throws Exception {
        Instant before = databaseNow();
        OutboxAdmission result = await(inTransaction(fixture.pool(), tx -> service.publish(tx, entry)));
        Instant after = databaseNow();
        OutboxAdmission.Admitted admission =
                assertInstanceOf(OutboxAdmission.Admitted.class, result, "the entry was admitted");
        assertFalse(admission.admittedAt().isBefore(before), "admitted after the first clock reading");
        assertFalse(admission.admittedAt().isAfter(after), "admitted before the last clock reading");
        return admission;
    }

    /** Publishes the entry on a transaction and returns the Expired result, read between two clock readings. */
    private static OutboxAdmission.Expired expired(OutboxEntry entry) throws Exception {
        Instant before = databaseNow();
        OutboxAdmission result = await(inTransaction(fixture.pool(), tx -> service.publish(tx, entry)));
        Instant after = databaseNow();
        OutboxAdmission.Expired expired = assertInstanceOf(OutboxAdmission.Expired.class, result, "the entry expired");
        assertFalse(expired.checkedAt().isBefore(before), "checked after the first clock reading");
        assertFalse(expired.checkedAt().isAfter(after), "checked before the last clock reading");
        return expired;
    }

    /** The row is the admitted one, expires when expected, is available from admission and is no reserved row. */
    private static void assertStoredExpiring(OutboxAdmission.Admitted admission, Instant expected) throws SQLException {
        assertEquals(expected, admission.expiresAt(), "the returned expiry");
        Map<String, Object> row = fixture.outboxRow(admission.entryId());
        assertNotNull(row, "the returned id names the row");
        assertEquals(expected, instantOf(row.get("expires_at")), "the stored expiry is the returned one");
        assertEquals(admission.admittedAt(), instantOf(row.get("available_at")), "available from the admission time");
        assertEquals("ORDERS_V1", row.get("destination_type"));
        assertEquals("PENDING", row.get("state"));
        assertNull(row.get("admitted_at"));
        assertNull(row.get("deadline_at"));
        assertNull(row.get("claim_token"));
        assertNull(row.get("skip_reason"));
        assertTrue(admission.admittedAt().isBefore(admission.expiresAt()));
    }

    /** The row is the expired one: published and skipped at the check time, with its expiry, never claimed. */
    private static void assertStoredExpired(OutboxAdmission.Expired expired, Instant expected) throws SQLException {
        assertEquals(expected, expired.expiresAt(), "the returned expiry");
        assertFalse(expired.checkedAt().isBefore(expected), "the cutoff had passed when it was checked");
        Map<String, Object> row = fixture.outboxRow(expired.entryId());
        assertNotNull(row, "the returned id names the row");
        assertEquals("ORDERS_V1", row.get("destination_type"));
        assertEquals("PUBLISHED", row.get("state"));
        assertEquals("EXPIRED", row.get("skip_reason"));
        assertEquals(expired.checkedAt(), instantOf(row.get("published_at")), "published at the check time");
        assertEquals(expected, instantOf(row.get("expires_at")), "the stored expiry is the returned one");
        assertEquals(0, ((Number) row.get("attempt")).intValue(), "no attempt was made");
        assertNull(row.get("claimed_at"));
        assertNull(row.get("claimed_by"));
        assertNull(row.get("claim_token"));
        assertNull(row.get("admitted_at"));
        assertNull(row.get("deadline_at"));
    }

    /** A row with the values of {@code entry}, inserted by plain SQL, as the path that ignores expiry would store it. */
    private static long insertEquivalentRow(OutboxEntry entry) throws SQLException {
        try (Connection connection = fixture.connect();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO outbox (carrier_id, event_type, destination, destination_type, payload,"
                                + " scope_key, max_attempts) VALUES (?, ?, ?, ?, '{}'::jsonb, ?, ?) RETURNING id")) {
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, entry.eventType());
            statement.setString(3, entry.destination());
            statement.setString(4, entry.destinationType().id());
            statement.setString(5, entry.scopeKey());
            statement.setInt(6, RELAY_MAX_ATTEMPTS);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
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

    /** Runs the work on a fresh duplicated context with an ambient scope bound, without beginning a transaction. */
    private static <T> Future<T> onContext(Supplier<Future<T>> work) {
        Promise<T> result = Promise.promise();
        ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        duplicate.runOnContext(ignored -> {
            ContextHolder.Scope ambient =
                    graph.holder().bind(ScopeContext.class, new ScopeContext(new ScopeKey(AMBIENT_SCOPE)));
            try {
                work.get()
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

    private static OutboxEntry.OutboxEntryBuilder draft(DestinationType type, String eventType) {
        return OutboxEntry.builder()
                .aggregateType("Parcel")
                .aggregateId(UUID.randomUUID().toString())
                .eventType(eventType)
                .destinationType(type)
                .destination("parcel.track")
                .payload(Map.of("parcel", "p-1"))
                .headers(Map.of("x-app", "1"))
                .scopeKey(SCOPE);
    }

    private static OutboxEntry controlEntry() {
        return draft(DestinationType.SERVICE, "control").build();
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
            return rows.getObject(1, OffsetDateTime.class).toInstant().truncatedTo(ChronoUnit.MICROS);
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

    /** Asserts that nothing is announced ahead of an ordinary row committed afterwards, which proves none was sent. */
    private static void assertNothingAnnounced(OutboxFixture.Listener listener) throws Exception {
        long control = await(inTransaction(fixture.pool(), tx -> service.publish(tx, controlEntry())))
                .entryId();
        assertEquals(List.of(Long.toString(control)), notificationsThrough(listener, control));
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
