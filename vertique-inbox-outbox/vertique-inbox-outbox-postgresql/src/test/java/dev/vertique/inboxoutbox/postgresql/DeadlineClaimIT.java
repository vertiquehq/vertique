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
import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.InboxOutboxCleanupConfig;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEntryState;
import dev.vertique.inboxoutbox.OutboxRecord;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.Permit;
import dev.vertique.inboxoutbox.RelayCapabilities;
import dev.vertique.inboxoutbox.ops.OutboxEntryNotFoundException;
import dev.vertique.inboxoutbox.ops.OutboxEntryStateException;
import dev.vertique.inboxoutbox.ops.OutboxTransition;
import dev.vertique.inboxoutbox.postgresql.maintenance.OutboxMaintenanceService;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration tests for the claim generation, the expiry sweep and the administrative retry guard of the reserved
 * deadline destination type, against a real PostgreSQL instance. Rows are written through
 * {@link DeadlineOutbox#publishBefore}; claims, settlements, the maintenance pass and the operator commands are the
 * real ones.
 *
 * <p>Every interleaving is pinned by state, never by timing: a claim is aged by moving {@code claimed_at} back, a
 * lock a pass must skip is a JDBC transaction, and an entry expires by a short budget followed by polling the
 * database clock under a bound. The stored timing columns of an entry are never rewritten, because a claim carries
 * them. The two scenarios that need a controlled handler and a running relay are in
 * {@link DeadlineClaimRelayChecks}.
 *
 * <p>Each test opens, resets and closes its own connection pool and event loop; the only shared state is the
 * database and its migrations.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class DeadlineClaimIT {

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("outbox_deadline_claim")
            .withMigration("classpath:db/migration/inbox-outbox");

    private static final DestinationType RESERVED = DeadlineOutbox.DESTINATION_TYPE;
    private static final String CHANNEL = "transactional_outbox_channel";
    private static final String SCOPE = "tenant-a";
    private static final String AMBIENT_SCOPE = "acme";
    private static final String TARGET = "parcel.track";
    private static final String BLOCKED_TARGET = "orders.blocked";
    private static final String OTHER_TARGET = "orders.other";
    private static final String NODE_A = "node-a";
    private static final String NODE_B = "node-b";
    private static final int RELAY_MAX_ATTEMPTS = 7;
    private static final int BATCH = 32;
    private static final long LEASE_MS = 120_000;
    private static final String INVALID_CONTROL = "Invalid outbox delivery control";
    private static final String JUNK_HANDLE = "not-a-handle";
    /** A canonical, lower-case time-ordered (version 7) UUID, which the engine never uses for a service reply wait. */
    private static final String WAIT_ID_V7_TEXT = "01890a5d-ac96-774b-bcce-b302099a8057";

    private static final UUID WAIT_ID_V7 = UUID.fromString(WAIT_ID_V7_TEXT);
    private static final Instant RETRY_AT = Instant.parse("2031-01-01T00:00:00Z");
    private static final Duration FAR = Duration.ofMinutes(10);
    private static final Duration LONG_BUDGET = Duration.ofMinutes(5);
    private static final Duration SHORT_BUDGET = Duration.ofMillis(1);
    private static final String EXPIRED_RESERVED =
            "destination_type = 'WF_DEADLINE_V1' AND expires_at <= clock_timestamp()";

    @Singleton
    @Component(modules = ContextRuntimeModule.class)
    interface ContextGraph {
        ContextHolder holder();

        DurableContextPropagator propagator();
    }

    // --- Tests ---

    @Test
    @DisplayName(
            "maintenance retires expired pending rows in expiry order, a bounded batch per pass, and never takes live work")
    void drainExpiredHeads() throws Exception {
        try (Env env = new Env()) {
            retiresAnExpiredHeadAheadOfAnOrdinaryRow(env);
            drainsABacklogInBoundedPasses(env);
        }
    }

    @Test
    @DisplayName("a settlement, a stop release and a check are fenced by the generation of the claim, not by its owner")
    void rejectObsoleteGeneration() throws Exception {
        try (Env env = new Env()) {
            rejectsWritesOfAnObsoleteGenerationOfTheSameOwner(env);
            settlesOnlyThroughTheCurrentGeneration(env);
            refusesAnotherOwnerAndSeesTheLoss(env);
            checksAtTheDatabaseClockAfterExpiry(env);
            keepsOrdinaryClaimsUnchanged(env);
        }
    }

    @Test
    @DisplayName(
            "a reserved entry with invalid control is refused by an operator retry, whatever its state or diagnostics")
    void rejectCorruptRetry() throws Exception {
        try (Env env = new Env()) {
            // Given: an ordinary dead letter, which an operator retry requeues and announces
            assertOnlyControlAnnounced(env, () -> {});

            // And: a discarded reserved entry whose reply handle is not a handle, which the table still accepts
            long discarded = env.publishReserved(null, LONG_BUDGET);
            Map<String, Object> original = env.row(discarded);
            String originalMetadata = env.fixture.string("SELECT metadata::text FROM outbox WHERE id = ?", discarded);
            env.corruptHandle(discarded, "DISCARDED");

            // When/Then: matching-state retry is refused without a write or a wake-up, before anything relies on
            // quarantine
            assertOnlyControlAnnounced(env, () -> {
                assertControlRefused(env, discarded, OutboxEntryState.DISCARDED, "retry of a discarded entry");
                env.exec(
                        "UPDATE outbox SET last_error = NULL, error_type = NULL, skip_reason = NULL WHERE id = ?",
                        discarded);
                assertControlRefused(env, discarded, OutboxEntryState.DISCARDED, "retry with the diagnostics cleared");
                assertArgumentChecksPrecedeControl(env, discarded);
            });

            // And: an expired entry with invalid control is quarantined by maintenance next to a valid expired entry
            long invalid = env.publishReserved(null, SHORT_BUDGET);
            long valid = env.publishReserved(null, SHORT_BUDGET);
            String invalidMetadata = env.fixture.string("SELECT metadata::text FROM outbox WHERE id = ?", invalid);
            env.corruptHandle(invalid, "PENDING");
            Map<String, Object> invalidBefore = env.row(invalid);
            Map<String, Object> validBefore = env.row(valid);
            env.awaitExpired(invalid, valid);
            await(env.maintenance.recoverStaleLeases());

            Map<String, Object> quarantined = env.row(invalid);
            assertEquals("DEAD_LETTER", quarantined.get("state"));
            assertEquals("INVALID_CONTROL", quarantined.get("skip_reason"));
            assertEquals(invalidBefore.get("attempt"), quarantined.get("attempt"), "a quarantine charges no attempt");
            assertNull(quarantined.get("claim_generation"));
            assertFalse(
                    String.valueOf(quarantined.get("last_error")).contains(JUNK_HANDLE),
                    "no raw control in a diagnostic");
            assertFalse(
                    String.valueOf(quarantined.get("error_type")).contains(JUNK_HANDLE),
                    "no raw control in a diagnostic");
            assertRetired(validBefore, env.row(valid), "EXPIRED");
            assertEquals(List.of(), env.claimIds(10, NODE_A, env.reserved()), "a quarantined entry is never claimed");

            // Then: retry is refused again, and after a discard, still without a write or a wake-up
            assertOnlyControlAnnounced(env, () -> {
                assertControlRefused(env, invalid, OutboxEntryState.DEAD_LETTER, "retry of a quarantined entry");
                await(env.operations.discard(invalid, OutboxEntryState.DEAD_LETTER));
                assertControlRefused(
                        env, invalid, OutboxEntryState.DISCARDED, "retry of a quarantined, discarded entry");
            });

            // When: an operator restores the original control of the unexpired entry, and retries it
            env.restoreControl(discarded, originalMetadata, original.get("skip_reason"));
            OutboxTransition requeued = await(env.operations.retry(discarded, OutboxEntryState.DISCARDED));

            // Then: it is requeued with its carrier and time bounds, and claims and checks like a fresh entry
            assertEquals(
                    new OutboxTransition(discarded, OutboxEntryState.DISCARDED, OutboxEntryState.PENDING, true),
                    requeued);
            Map<String, Object> repaired = env.row(discarded);
            for (String kept : List.of(
                    "carrier_id",
                    "admitted_at",
                    "deadline_at",
                    "expires_at",
                    "destination",
                    "destination_type",
                    "scope_key",
                    "payload",
                    "metadata",
                    "aggregate_id")) {
                assertEquals(original.get(kept), repaired.get(kept), kept + " is retained by a repaired retry");
            }
            assertNull(repaired.get("claim_generation"));
            OutboxRecord claimed = env.claimOne(NODE_A);
            DeadlineClaim claim = claimed.deadlineClaim();
            assertEquals(discarded, claimed.id());
            assertEquals(original.get("carrier_id"), claim.carrierId());
            assertEquals(Permit.SEND, env.permit(claim, true));

            // And: restoring an expired entry is valid control, so its retry is accepted and maintenance retires it
            env.restoreControl(invalid, invalidMetadata, null);
            await(env.operations.retry(invalid, OutboxEntryState.DISCARDED));
            Map<String, Object> retried = env.row(invalid);
            assertEquals(invalidBefore.get("expires_at"), retried.get("expires_at"));
            await(env.maintenance.recoverStaleLeases());
            assertRetired(retried, env.row(invalid), "EXPIRED");
        }
    }

    @Test
    void isolateInvalidClaimFromHealthySibling() throws Exception {
        try (Env env = new Env()) {
            long broken = env.publishReserved("broken", LONG_BUDGET);
            env.corruptHandle(broken, "PENDING");
            long healthy = env.publishReserved("healthy", LONG_BUDGET);
            assertEquals(
                    List.of(healthy),
                    env.claimIds(2, NODE_A, env.reserved()),
                    "a malformed reply handle must never reach the handler");
            Map<String, Object> row = env.row(broken);
            assertEquals("DEAD_LETTER", row.get("state"));
            assertEquals("INVALID_CONTROL", row.get("skip_reason"));
            assertEquals(0, row.get("attempt"));
            assertNull(row.get("claimed_by"));
            assertNull(row.get("claim_generation"));
            assertFalse(String.valueOf(row.get("last_error")).contains(JUNK_HANDLE));
            assertEquals("PROCESSING", env.row(healthy).get("state"));
        }
    }

    @Test
    @DisplayName(
            "a reply wait id that is canonical text but not version 4 is invalid control, next to valid version-4 replies")
    void isolateWaitIdOfAnotherVersion() throws Exception {
        try (Env env = new Env()) {
            // Given: the service reply controls the engine writes, a canonical instance id and a random version-4 wait
            // id
            long before = env.publishReserved("agg-before", LONG_BUDGET);
            long invalid = env.publishReserved("agg-v7", LONG_BUDGET);
            long after = env.publishReserved("agg-after", LONG_BUDGET);
            for (long control : List.of(before, after)) {
                assertEquals(4, waitIdOf(env, control).version(), "a service reply wait id is a version-4 id");
            }

            // And: one entry whose wait id is a canonical, lower-case version-7 id, which the table's own checks accept
            UUID instanceId = UUID.fromString(handleOf(env, invalid).substring(0, 36));
            assertEquals(WAIT_ID_V7_TEXT, WAIT_ID_V7.toString(), "the text is the canonical form");
            assertEquals(7, WAIT_ID_V7.version());
            String v7Handle = instanceId + ":" + WAIT_ID_V7_TEXT;
            env.corruptHandle(invalid, "PENDING", v7Handle);
            assertEquals(v7Handle, handleOf(env, invalid));
            Map<String, Object> invalidBefore = env.row(invalid);

            // When: a relay claims the reserved rows
            Map<Long, OutboxRecord> claimed = new LinkedHashMap<>();
            for (OutboxRecord record : env.claim(10, NODE_A, env.reserved())) {
                claimed.put(record.id(), record);
            }

            // Then: only the version-4 replies reach the handoff, each with a generation
            assertEquals(
                    Set.of(before, after),
                    claimed.keySet(),
                    "an entry of another wait id version never reaches the relay");
            for (long control : List.of(before, after)) {
                assertNotNull(claimed.get(control).deadlineClaim());
                assertEquals("PROCESSING", env.row(control).get("state"));
                assertEquals(NODE_A, env.row(control).get("claimed_by"));
                assertEquals(
                        claimed.get(control).deadlineClaim().generation(),
                        env.row(control).get("claim_generation"));
            }

            // And: the entry is quarantined without a charge, a claim or a raw control in its diagnostics
            Map<String, Object> row = env.row(invalid);
            assertEquals("DEAD_LETTER", row.get("state"));
            assertEquals("INVALID_CONTROL", row.get("skip_reason"));
            assertEquals(invalidBefore.get("attempt"), row.get("attempt"));
            assertEquals(0, row.get("attempt"));
            assertNull(row.get("claimed_by"));
            assertNull(row.get("claimed_at"));
            assertNull(row.get("claim_generation"));
            assertFalse(
                    String.valueOf(row.get("last_error")).contains(WAIT_ID_V7_TEXT), "no raw control in a diagnostic");
            assertFalse(
                    String.valueOf(row.get("error_type")).contains(WAIT_ID_V7_TEXT), "no raw control in a diagnostic");
            assertEquals(v7Handle, handleOf(env, invalid), "quarantine leaves the control as it was");

            // And: an operator retry is refused before and after a discard, without a write or a wake-up
            assertOnlyControlAnnounced(env, () -> {
                assertControlRefused(env, invalid, OutboxEntryState.DEAD_LETTER, "retry of a quarantined entry");
                await(env.operations.discard(invalid, OutboxEntryState.DEAD_LETTER));
                assertControlRefused(env, invalid, OutboxEntryState.DISCARDED, "retry of a discarded entry");
            });

            // And: the valid siblings survive intact, still hold their claims and still settle through them
            for (long control : List.of(before, after)) {
                DeadlineClaim claim = claimed.get(control).deadlineClaim();
                assertEquals("PROCESSING", env.row(control).get("state"));
                assertEquals(Permit.SEND, env.permit(claim, true));
                assertTrue(await(env.repository.markPublished(control, NODE_A, claim.generation())));
                assertEquals("PUBLISHED", env.row(control).get("state"));
            }
        }
    }

    @Test
    @DisplayName("a reserved entry settled as skipped or lost is observed without an attempt charge")
    void observeSkipAndLost() throws Exception {
        DeadlineClaimRelayChecks.observeSkipAndLost(db);
    }

    @Test
    @DisplayName("a broken reserved handler defers its entry without a charge while an ordinary one is charged")
    void deferBrokenHandler() throws Exception {
        DeadlineClaimRelayChecks.deferBrokenHandler(db);
    }

    // --- Expiry sweep ---

    /** The smallest case: one expired reserved head holds a later ordinary row of its aggregate behind it. */
    private static void retiresAnExpiredHeadAheadOfAnOrdinaryRow(Env env) throws Exception {
        long head = env.publishReserved("agg-small", SHORT_BUDGET);
        long sibling = env.publishOrdinary("agg-small", BLOCKED_TARGET);
        env.awaitExpired(head);
        Map<String, Object> before = env.row(head);
        assertEquals("PENDING", before.get("state"));
        assertEquals(
                List.of(),
                env.claimIds(10, "probe", env.serviceScope(BLOCKED_TARGET)),
                "the sibling waits for its head");

        await(env.maintenance.recoverStaleLeases());

        assertEquals(
                List.of(sibling),
                env.claimIds(10, "probe", env.serviceScope(BLOCKED_TARGET)),
                "an expired pending head no longer blocks the later ordinary row");
        assertRetired(before, env.row(head), "EXPIRED");
        env.fixture.reset();
    }

    /**
     * Sixty-five expired reserved rows: a stale claim, a live claim, an unresolved row, rows that are not available
     * for an hour, and the head of an aggregate that holds back two ordinary rows. Two rows are locked by another
     * transaction during the first pass.
     */
    private static void drainsABacklogInBoundedPasses(Env env) throws Exception {
        // Given: three claimed rows, published first so that they are claimed before any of them can expire
        List<Long> claimedRows = env.publishReserved(
                List.of("agg-s", "agg-l", "agg-u"),
                List.of(Duration.ofMillis(8000), Duration.ofMillis(3000), Duration.ofMillis(4000)));
        long stale = claimedRows.get(0);
        long live = claimedRows.get(1);
        long unresolved = claimedRows.get(2);
        UUID staleGeneration = null;
        UUID unresolvedGeneration = null;
        for (String owner : List.of("node-stale", "node-live", "node-unresolved")) {
            OutboxRecord claimed = env.claimNext(owner);
            if (claimed.id() == stale) {
                staleGeneration = claimed.deadlineClaim().generation();
            } else if (claimed.id() == unresolved) {
                unresolvedGeneration = claimed.deadlineClaim().generation();
            }
        }
        assertNotNull(staleGeneration);
        assertNotNull(unresolvedGeneration);
        assertTrue(await(env.repository.markUnresolvable(
                unresolved, "node-unresolved", unresolvedGeneration, Duration.ofHours(1))));
        env.exec("UPDATE outbox SET claimed_at = claimed_at - interval '1 hour' WHERE id = ?", stale);

        // And: sixty-one rows whose expiry order is the reverse of their id order, and the head, which expires last
        List<String> aggregates = new ArrayList<>();
        List<Duration> budgets = new ArrayList<>();
        for (int i = 0; i < 61; i++) {
            aggregates.add(null);
            budgets.add(Duration.ofMillis(2500 + (60 - i) * 80L));
        }
        aggregates.add("agg-backlog");
        budgets.add(Duration.ofMillis(7800));
        List<Long> backlog = env.publishReserved(aggregates, budgets);
        long head = backlog.get(61);
        List<Long> plain = backlog.subList(0, 61);
        for (int i = 0; i < plain.size(); i += 7) {
            env.exec(
                    "UPDATE outbox SET available_at = clock_timestamp() + interval '1 hour' WHERE id = ?",
                    plain.get(i));
        }
        List<Long> unexpired = env.publishReserved(List.of("agg-x1", "agg-x2"), List.of(LONG_BUDGET, LONG_BUDGET));
        long first = env.publishOrdinary("agg-backlog", BLOCKED_TARGET);
        long second = env.publishOrdinary("agg-backlog", BLOCKED_TARGET);
        long other = env.publishOrdinary("agg-other", OTHER_TARGET);
        List<Long> expiring = concat(claimedRows, backlog);
        env.awaitExpired(expiring.toArray(new Long[0]));

        // Then: the backlog is what the scenario describes, and the ordinary rows wait for their head
        assertEquals(65L, env.fixture.longValue("SELECT count(*) FROM outbox WHERE " + EXPIRED_RESERVED));
        assertEquals(
                63L,
                env.fixture.longValue("SELECT count(*) FROM outbox WHERE state = 'PENDING' AND " + EXPIRED_RESERVED));
        assertEquals(
                2L,
                env.fixture.longValue(
                        "SELECT count(*) FROM outbox WHERE state = 'PROCESSING' AND " + EXPIRED_RESERVED));
        List<Long> byExpiry =
                env.idList("SELECT id FROM outbox WHERE " + EXPIRED_RESERVED + " ORDER BY expires_at, id");
        List<Long> byId = env.idList("SELECT id FROM outbox WHERE " + EXPIRED_RESERVED + " ORDER BY id");
        assertNotEquals(byId, byExpiry, "expiry order must differ from id order for the sweep order to be proven");
        assertTrue(byExpiry.indexOf(head) >= 40, "the head of the blocked aggregate expires after the first pass");
        assertTrue(byExpiry.indexOf(stale) >= 40, "the stale claim expires after the first pass");
        assertEquals(List.of(), env.claimIds(10, "probe", env.serviceScope(BLOCKED_TARGET)));
        Map<Long, Map<String, Object>> beforeFirst = env.snapshot();

        // When: the first pass runs while another transaction holds the two earliest expiring rows
        List<Long> pending = env.idList(
                "SELECT id FROM outbox WHERE state = 'PENDING' AND " + EXPIRED_RESERVED + " ORDER BY expires_at, id");
        List<Long> locked = pending.subList(0, 2);
        try (Connection holder = env.fixture.begin()) {
            env.fixture.exec(
                    holder, "SELECT id FROM outbox WHERE id IN (?, ?) FOR UPDATE", locked.get(0), locked.get(1));
            await(env.maintenance.recoverStaleLeases());
            holder.rollback();
        }

        // Then: it retires exactly one batch of the earliest expiring unlocked rows, wherever their availability lies
        Set<Long> retired = env.idSet("SELECT id FROM outbox WHERE skip_reason = 'EXPIRED'");
        assertEquals(
                firstBatch(pending, locked), retired, "the first pass retires the earliest expiring unlocked rows");
        for (long id : retired) {
            assertRetired(beforeFirst.get(id), env.row(id), "EXPIRED");
        }
        for (long untouched :
                concat(locked, List.of(live, head, unexpired.get(0), unexpired.get(1), first, second, other))) {
            assertEquals(beforeFirst.get(untouched), env.row(untouched), "row " + untouched + " is left as it was");
        }
        assertEquals("PENDING", env.stateOf(stale), "the stale claim was requeued");
        assertEquals(0L, env.fixture.longValue("SELECT attempt FROM outbox WHERE id = ?", stale));
        assertEquals(
                List.of(), env.claimIds(10, "probe", env.serviceScope(BLOCKED_TARGET)), "the head is still pending");

        // When: the second pass runs
        List<Long> remaining = env.idList(
                "SELECT id FROM outbox WHERE state = 'PENDING' AND " + EXPIRED_RESERVED + " ORDER BY expires_at, id");
        Set<Long> secondBatch = firstBatch(remaining, List.of());
        await(env.maintenance.recoverStaleLeases());

        // Then: it retires the rest, never more than one batch, and every row but the live claim is retired
        Set<Long> retiredAfter = env.idSet("SELECT id FROM outbox WHERE skip_reason = 'EXPIRED'");
        Set<Long> delta = new HashSet<>(retiredAfter);
        delta.removeAll(retired);
        assertEquals(secondBatch, delta);
        assertTrue(delta.size() <= BATCH);
        assertEquals(64, retiredAfter.size());
        assertFalse(retiredAfter.contains(live));
        assertEquals(beforeFirst.get(live), env.row(live), "a live claim is never taken");
        assertEquals(
                0L, env.fixture.longValue("SELECT count(*) FROM outbox WHERE attempt <> 0"), "no attempt is charged");
        for (long id : delta) {
            assertRetired(beforeFirst.get(id), env.row(id), "EXPIRED");
        }

        // And: the aggregate is unblocked in order, one ordinary row at a time, and unexpired work is untouched
        assertEquals(List.of(first), env.claimIds(10, "probe", env.serviceScope(BLOCKED_TARGET)));
        assertTrue(await(env.repository.markPublished(first, "probe")));
        assertEquals(List.of(second), env.claimIds(10, "probe", env.serviceScope(BLOCKED_TARGET)));
        assertEquals(beforeFirst.get(other), env.row(other));
        assertEquals(
                unexpired,
                env.claimIds(10, "probe", env.reserved()).stream().sorted().toList(),
                "only unexpired reserved rows are claimable");

        // And: the retired rows are cleaned up by retention like any published row, and nothing else is
        env.exec(
                "UPDATE outbox SET published_at = clock_timestamp() - interval '30 days' WHERE skip_reason = 'EXPIRED'");
        await(env.maintenance.cleanup());
        assertEquals(
                new HashSet<>(List.of(live, unexpired.get(0), unexpired.get(1), first, second, other)),
                env.idSet("SELECT id FROM outbox"));

        // And: once its lease is recovered too, the live claim is retired without a charge, so the backlog resolves
        env.exec("UPDATE outbox SET claimed_at = claimed_at - interval '1 hour' WHERE id = ?", live);
        await(env.maintenance.recoverStaleLeases());
        await(env.maintenance.recoverStaleLeases());
        assertRetired(beforeFirst.get(live), env.row(live), "EXPIRED");
    }

    // --- Generation fencing ---

    /** A claim is lost to a lease recovery and the same owner claims again: the old claim's writes change nothing. */
    private static void rejectsWritesOfAnObsoleteGenerationOfTheSameOwner(Env env) throws Exception {
        // Given: an entry claimed, its lease recovered, and claimed again by the same owner
        env.fixture.reset();
        long id = env.publishReserved("agg-g", LONG_BUDGET);
        env.exec("UPDATE outbox SET attempt = 2 WHERE id = ?", id);
        OutboxRecord firstClaim = env.claimOne(NODE_A);
        UUID obsolete = firstClaim.deadlineClaim().generation();
        assertEquals(obsolete, env.row(id).get("claim_generation"));
        env.exec("UPDATE outbox SET claimed_at = claimed_at - interval '1 hour' WHERE id = ?", id);
        await(env.maintenance.recoverStaleLeases());
        assertEquals("PENDING", env.stateOf(id));
        assertEquals(Integer.valueOf(2), env.row(id).get("attempt"), "a recovered lease charges no attempt");
        OutboxRecord secondClaim = env.claimOne(NODE_A);
        UUID current = secondClaim.deadlineClaim().generation();
        assertNotEquals(obsolete, current);
        assertEquals(NODE_A, secondClaim.claimedBy());
        Map<String, Object> lease = env.row(id);
        assertEquals(current, lease.get("claim_generation"));

        // When/Then: every write of the obsolete generation, with the same owner, is refused and leaves the lease as it
        // was
        assertRefused(env, id, lease, fenced(env, id, NODE_A, obsolete));

        // And: so are the forms without a generation, which may not touch a reserved row at all
        assertRefused(env, id, lease, unfenced(env, id, NODE_A));

        // And: the control of a claim never shows in its text, and a claim projects the row it came from
        DeadlineClaim claim = secondClaim.deadlineClaim();
        String handle = secondClaim.metadata().delivery().reply().orElseThrow().handle();
        assertFalse(claim.toString().contains(current.toString()));
        assertFalse(claim.toString().contains(handle));
        assertEquals(id, claim.entryId());
        assertEquals(lease.get("carrier_id"), claim.carrierId());
        assertEquals(SCOPE, claim.scopeKey());
        assertEquals(TARGET, claim.target());
        assertEquals(instantOf(lease.get("deadline_at")), claim.deadline());
        assertEquals(instantOf(lease.get("expires_at")), claim.expiresAt());

        // And: a check of the current claim permits only unanswered work, the obsolete claim is lost, and none writes
        assertEquals(Permit.SEND, env.permit(claim, true));
        assertEquals(Permit.CLOSED, env.permit(claim, false));
        assertEquals(Permit.LOST, env.permit(firstClaim.deadlineClaim(), true));
        assertEquals(Permit.LOST, env.permit(firstClaim.deadlineClaim(), false));
        assertEquals(lease, env.row(id));

        // When: the current owner releases the entry as a stopping relay does
        assertTrue(await(env.repository.markUnresolvable(id, NODE_A, current, Duration.ZERO)));

        // Then: it is pending again with no charge and no claim, and the released claim can neither check nor write
        Map<String, Object> released = env.row(id);
        assertEquals("PENDING", released.get("state"));
        assertEquals(Integer.valueOf(2), released.get("attempt"));
        assertNull(released.get("claimed_by"));
        assertNull(released.get("claimed_at"));
        assertNull(released.get("claim_generation"));
        assertEquals(Permit.LOST, env.permit(claim, true));
        assertRefused(env, id, released, fenced(env, id, NODE_A, current));

        // And: when the same owner claims it once more, the released claim still has no effect on the new one
        OutboxRecord thirdClaim = env.claimOne(NODE_A);
        UUID latest = thirdClaim.deadlineClaim().generation();
        assertFalse(List.of(obsolete, current).contains(latest), "a generation is never reused");
        Map<String, Object> third = env.row(id);
        assertRefused(env, id, third, fenced(env, id, NODE_A, current));
        assertEquals(Permit.LOST, env.permit(claim, true));
        assertEquals(Permit.SEND, env.permit(thirdClaim.deadlineClaim(), true));
    }

    /** Each settlement of the current claim applies once, keeps the attempt count and releases the generation. */
    private static void settlesOnlyThroughTheCurrentGeneration(Env env) throws Exception {
        // Each case is written out so that the call and the expected row sit side by side.
        for (int kind = 0; kind < 6; kind++) {
            env.fixture.reset();
            long id = env.publishReserved("agg-s" + kind, LONG_BUDGET);
            env.exec("UPDATE outbox SET attempt = 2 WHERE id = ?", id);
            UUID generation = env.claimOne(NODE_A).deadlineClaim().generation();
            Map<String, Object> before = env.row(id);
            Future<Boolean> write;
            String state;
            String skipReason = null;
            switch (kind) {
                case 0 -> {
                    write = env.repository.markPublished(id, NODE_A, generation);
                    state = "PUBLISHED";
                }
                case 1 -> {
                    write = env.repository.markDeadLetter(id, NODE_A, generation, "boom", "java.io.IOException");
                    state = "DEAD_LETTER";
                }
                case 2 -> {
                    write = env.repository.markRetry(
                            id, NODE_A, generation, 3, RETRY_AT, "boom", "java.io.IOException");
                    state = "PENDING";
                }
                case 3 -> {
                    write = env.repository.markUnresolvable(id, NODE_A, generation, Duration.ofHours(1));
                    state = "PENDING";
                }
                case 4 -> {
                    write = env.repository.markSkipped(id, NODE_A, generation, Permit.CLOSED);
                    state = "PUBLISHED";
                    skipReason = "CLOSED";
                }
                default -> {
                    write = env.repository.markSkipped(id, NODE_A, generation, Permit.EXPIRED);
                    state = "PUBLISHED";
                    skipReason = "EXPIRED";
                }
            }
            assertTrue(await(write), "write " + kind + " of the current claim applies");
            Map<String, Object> after = env.row(id);
            assertEquals(state, after.get("state"), "state after write " + kind);
            assertEquals(skipReason, after.get("skip_reason"), "skip reason after write " + kind);
            assertNull(after.get("claim_generation"), "the generation is released by write " + kind);
            assertEquals(
                    kind == 2 ? Integer.valueOf(3) : Integer.valueOf(2),
                    after.get("attempt"),
                    "attempt after write " + kind);
            if (skipReason != null) {
                assertRetired(before, after, skipReason);
            }
            assertRefused(env, id, after, fenced(env, id, NODE_A, generation));
        }
    }

    /** A claim lost to another owner is refused whatever generation the old owner presents. */
    private static void refusesAnotherOwnerAndSeesTheLoss(Env env) throws Exception {
        env.fixture.reset();
        long id = env.publishReserved("agg-o", LONG_BUDGET);
        OutboxRecord ownerA = env.claimOne(NODE_A);
        env.exec("UPDATE outbox SET claimed_at = claimed_at - interval '1 hour' WHERE id = ?", id);
        await(env.maintenance.recoverStaleLeases());
        OutboxRecord ownerB = env.claimOne(NODE_B);
        UUID lost = ownerA.deadlineClaim().generation();
        UUID won = ownerB.deadlineClaim().generation();
        Map<String, Object> lease = env.row(id);
        assertEquals(NODE_B, lease.get("claimed_by"));

        assertRefused(env, id, lease, fenced(env, id, NODE_A, lost));
        assertRefused(env, id, lease, fenced(env, id, NODE_A, won));
        assertRefused(env, id, lease, fenced(env, id, NODE_B, lost));
        assertRefused(env, id, lease, fenced(env, id, NODE_B, UUID.randomUUID()));
        assertEquals(Permit.LOST, env.permit(ownerA.deadlineClaim(), true));
        assertEquals(Permit.SEND, env.permit(ownerB.deadlineClaim(), true));
        assertEquals(lease, env.row(id));
        assertTrue(await(env.repository.markPublished(id, NODE_B, won)), "the owner that holds the lease settles it");
    }

    /** At or after the expiry the check answers expired, by the database clock, and still writes nothing. */
    private static void checksAtTheDatabaseClockAfterExpiry(Env env) throws Exception {
        env.fixture.reset();
        long id = env.publishReserved("agg-e", Duration.ofMillis(3000));
        OutboxRecord claimed = env.claimOne(NODE_A);
        DeadlineClaim claim = claimed.deadlineClaim();
        assertEquals(Permit.SEND, env.permit(claim, true), "before the expiry an unanswered entry may be sent");
        env.awaitExpired(id);
        Map<String, Object> lease = env.row(id);

        assertEquals(Permit.EXPIRED, env.permit(claim, true));
        assertEquals(Permit.EXPIRED, env.permit(claim, false), "the expiry decides before the wait is looked at");
        assertEquals(lease, env.row(id), "a check does not write");

        UUID generation = claim.generation();
        assertTrue(await(env.repository.markSkipped(id, NODE_A, generation, Permit.EXPIRED)));
        assertRetired(lease, env.row(id), "EXPIRED");
        assertEquals(Permit.LOST, env.permit(claim, true), "a settled claim is lost");
    }

    /** An ordinary row has no deadline claim and keeps its owner-only settlement. */
    private static void keepsOrdinaryClaimsUnchanged(Env env) throws Exception {
        env.fixture.reset();
        long reserved = env.publishReserved("agg-c", LONG_BUDGET);
        long ordinary = env.publishOrdinary("agg-c2", OTHER_TARGET);
        RelayCapabilities both =
                new RelayCapabilities(Map.of(RESERVED, ClaimScope.all(), DestinationType.SERVICE, ClaimScope.all()));
        Map<Long, OutboxRecord> claimed = new LinkedHashMap<>();
        for (OutboxRecord record : env.claim(10, NODE_A, both)) {
            claimed.put(record.id(), record);
        }
        assertEquals(Set.of(reserved, ordinary), claimed.keySet());
        assertNotNull(claimed.get(reserved).deadlineClaim());
        assertNull(claimed.get(ordinary).deadlineClaim());
        assertNull(env.row(ordinary).get("claim_generation"));
        assertTrue(await(env.repository.markPublished(ordinary, NODE_A)));
        Map<String, Object> settled = env.row(ordinary);
        assertEquals("PUBLISHED", settled.get("state"));
        assertNull(settled.get("skip_reason"));
    }

    // --- Administrative retry ---

    /** An ordinary dead letter is retried after the refusals; its wake-up must be the only one sent. */
    private static void assertOnlyControlAnnounced(Env env, Steps refusals) throws Exception {
        long control = env.fixture.seed().insert();
        try (OutboxFixture.Listener listener = env.fixture.listen(CHANNEL)) {
            refusals.run();
            OutboxTransition done = await(env.operations.retry(control, OutboxEntryState.DEAD_LETTER));
            assertEquals(
                    new OutboxTransition(control, OutboxEntryState.DEAD_LETTER, OutboxEntryState.PENDING, true), done);
            Map<String, Object> row = env.row(control);
            assertEquals("PENDING", row.get("state"));
            assertEquals(Integer.valueOf(0), row.get("attempt"));
            assertNull(row.get("claimed_by"));
            assertEquals(List.of(Long.toString(control)), notificationsThrough(listener, control));
        }
    }

    private static void assertControlRefused(Env env, long id, OutboxEntryState expected, String label)
            throws Exception {
        Map<String, Object> before = env.row(id);
        try {
            await(env.operations.retry(id, expected));
        } catch (ExecutionException refused) {
            Throwable cause = refused.getCause();
            assertInstanceOf(ValidationException.class, cause, label);
            assertEquals(INVALID_CONTROL, cause.getMessage(), label);
            assertNull(cause.getCause(), label + " carries no raw cause");
            assertEquals(before, env.row(id), label + " wrote to the row");
            return;
        }
        throw new AssertionError(label + " was requeued although its delivery control is invalid");
    }

    /** Argument, existence and state checks come first, so none of them reports the control. */
    private static void assertArgumentChecksPrecedeControl(Env env, long id) throws Exception {
        Map<String, Object> before = env.row(id);
        assertInstanceOf(
                OutboxEntryStateException.class, failureOf(env.operations.retry(id, OutboxEntryState.DEAD_LETTER)));
        assertInstanceOf(
                OutboxEntryNotFoundException.class,
                failureOf(env.operations.retry(987_654_321L, OutboxEntryState.DISCARDED)));
        Throwable argument = failureOf(env.operations.retry(id, OutboxEntryState.PENDING));
        assertInstanceOf(ValidationException.class, argument);
        assertNotEquals(INVALID_CONTROL, argument.getMessage());
        assertEquals(before, env.row(id));
    }

    // --- Assertions and helpers ---

    private record Write(String label, Supplier<Future<Boolean>> call) {}

    private interface Steps {
        void run() throws Exception;
    }

    /** Every settlement and release with a generation, which the lease it names must be the one to accept. */
    private static List<Write> fenced(Env env, long id, String owner, UUID generation) {
        PgInboxOutboxRepository r = env.repository;
        return List.of(
                new Write("markPublished", () -> r.markPublished(id, owner, generation)),
                new Write("markRetry", () -> r.markRetry(id, owner, generation, 9, RETRY_AT, "stale", "StaleError")),
                new Write("markDeadLetter", () -> r.markDeadLetter(id, owner, generation, "stale", "StaleError")),
                new Write("markUnresolvable", () -> r.markUnresolvable(id, owner, generation, Duration.ofHours(1))),
                new Write("stop release", () -> r.markUnresolvable(id, owner, generation, Duration.ZERO)),
                new Write("markSkipped closed", () -> r.markSkipped(id, owner, generation, Permit.CLOSED)),
                new Write("markSkipped expired", () -> r.markSkipped(id, owner, generation, Permit.EXPIRED)));
    }

    /** The owner-only forms, which a reserved row excludes. */
    private static List<Write> unfenced(Env env, long id, String owner) {
        PgInboxOutboxRepository r = env.repository;
        return List.of(
                new Write("markPublished without generation", () -> r.markPublished(id, owner)),
                new Write(
                        "markRetry without generation",
                        () -> r.markRetry(id, owner, 9, RETRY_AT, "stale", "StaleError")),
                new Write(
                        "markDeadLetter without generation", () -> r.markDeadLetter(id, owner, "stale", "StaleError")),
                new Write("markUnresolvable without generation", () -> r.markUnresolvable(id, owner, Duration.ZERO)));
    }

    private static void assertRefused(Env env, long id, Map<String, Object> lease, List<Write> writes)
            throws Exception {
        for (Write write : writes) {
            assertFalse(await(write.call().get()), write.label() + " was applied to a lease it does not hold");
            assertEquals(lease, env.row(id), write.label() + " changed the lease it does not hold");
        }
    }

    /** A row settled without a send: published, with its reason, no claim, no charge and its timing and identity intact. */
    private static void assertRetired(Map<String, Object> before, Map<String, Object> after, String reason) {
        assertEquals("PUBLISHED", after.get("state"));
        assertEquals(reason, after.get("skip_reason"));
        assertNotNull(after.get("published_at"));
        assertEquals(before.get("attempt"), after.get("attempt"), "no attempt is charged");
        for (String cleared : List.of("claimed_at", "claimed_by", "claim_generation", "last_error", "error_type")) {
            assertNull(after.get(cleared), cleared);
        }
        for (String kept : List.of(
                "carrier_id",
                "admitted_at",
                "deadline_at",
                "expires_at",
                "destination",
                "destination_type",
                "scope_key",
                "payload",
                "metadata")) {
            assertEquals(before.get(kept), after.get(kept), kept);
        }
    }

    private static Set<Long> firstBatch(List<Long> ordered, List<Long> excluded) {
        Set<Long> batch = new HashSet<>();
        for (long id : ordered) {
            if (batch.size() < BATCH && !excluded.contains(id)) {
                batch.add(id);
            }
        }
        return batch;
    }

    private static List<Long> concat(List<Long> a, List<Long> b) {
        List<Long> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    private static Instant instantOf(Object timestamp) {
        return timestamp == null ? null : ((Timestamp) timestamp).toInstant();
    }

    private static String handleOf(Env env, long id) throws SQLException {
        return env.fixture.string("SELECT metadata->'delivery'->'reply'->>'handle' FROM outbox WHERE id = ?", id);
    }

    /** The wait id half of the stored reply handle. */
    private static UUID waitIdOf(Env env, long id) throws SQLException {
        return UUID.fromString(handleOf(env, id).substring(37));
    }

    private static String newHandle() {
        return UUID.randomUUID() + ":" + UUID.randomUUID();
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

    /** One test's event loop, pool, services and fixture; closing it releases all of them. */
    private static final class Env implements AutoCloseable {
        final Vertx vertx = Vertx.vertx();
        final ContextGraph graph = DaggerDeadlineClaimIT_ContextGraph.create();
        final OutboxFixture fixture;
        final PgInboxOutboxRepository repository;
        final DefaultOutboxService service;
        final PgOutboxOperations operations;
        final OutboxMaintenanceService maintenance;

        Env() throws SQLException {
            fixture = new OutboxFixture(db, vertx);
            PgDbExceptionMapper mapper = new PgDbExceptionMapper();
            repository = new PgInboxOutboxRepository(fixture.pool(), mapper);
            service = new DefaultOutboxService(
                    repository,
                    graph.propagator(),
                    new PgInboxOutboxExceptionMapper(),
                    OutboxRelayConfig.builder().maxAttempts(RELAY_MAX_ATTEMPTS).build());
            operations = new PgOutboxOperations(fixture.pool(), mapper, DbSchemas.empty());
            maintenance = new OutboxMaintenanceService(
                    repository,
                    repository,
                    OutboxRelayConfig.builder()
                            .batchSize(BATCH)
                            .leaseTimeoutMs(LEASE_MS)
                            .build(),
                    InboxOutboxCleanupConfig.builder().build());
            fixture.reset();
        }

        @Override
        public void close() throws Exception {
            fixture.close();
            await(vertx.close());
        }

        // --- Writes ---

        long publishReserved(String aggregate, Duration budget) throws Exception {
            return publishReserved(java.util.Collections.singletonList(aggregate), List.of(budget))
                    .get(0);
        }

        /** Publishes the entries in one transaction, in order, each admitted against a cutoff far ahead. */
        List<Long> publishReserved(List<String> aggregates, List<Duration> budgets) throws Exception {
            Instant cutoff = databaseNow().plus(FAR);
            return await(inTransaction(tx -> {
                Future<List<Long>> chain = Future.succeededFuture(new ArrayList<>());
                for (int i = 0; i < aggregates.size(); i++) {
                    OutboxEntry entry = reservedEntry(aggregates.get(i));
                    Duration budget = budgets.get(i);
                    chain = chain.compose(ids -> service.publishBefore(tx, entry, cutoff, budget)
                            .map(write -> {
                                ids.add(write.orElseThrow().entryId());
                                return ids;
                            }));
                }
                return chain;
            }));
        }

        long publishOrdinary(String aggregate, String target) throws Exception {
            OutboxEntry entry = OutboxEntry.builder()
                    .aggregateType("Order")
                    .aggregateId(aggregate)
                    .eventType("order.created")
                    .destinationType(DestinationType.SERVICE)
                    .destination(target)
                    .payload(Map.of("n", 1))
                    .scopeKey(SCOPE)
                    .build();
            return await(inTransaction(tx -> service.publish(tx, entry)));
        }

        private static OutboxEntry reservedEntry(String aggregate) {
            return OutboxEntry.builder()
                    .aggregateType("WorkflowInstance")
                    .aggregateId(aggregate == null ? UUID.randomUUID().toString() : aggregate)
                    .eventType("parcel.probe")
                    .destinationType(RESERVED)
                    .destination(TARGET)
                    .payload(Map.of("parcel", "p-1"))
                    .headers(Map.of("x-app", "1"))
                    .scopeKey(SCOPE)
                    .reply(new OutboxReplyControl(newHandle(), false))
                    .build();
        }

        /** Breaks the reply handle of a stored entry in a way the table's own checks accept, and sets its state. */
        void corruptHandle(long id, String state) throws SQLException {
            corruptHandle(id, state, JUNK_HANDLE);
        }

        /** As above, with the given handle text in place of the original one. */
        void corruptHandle(long id, String state, String handle) throws SQLException {
            exec(
                    "UPDATE outbox SET state = ?, metadata = jsonb_set(metadata, '{delivery,reply,handle}',"
                            + " to_jsonb(CAST(? AS text))) WHERE id = ?",
                    state,
                    handle,
                    id);
            if ("DISCARDED".equals(state)) {
                exec(
                        "UPDATE outbox SET attempt = 3, last_error = 'boom', error_type = 'java.io.IOException' WHERE id = ?",
                        id);
            }
        }

        /** An operator's repair: the original control and the original reason, from authoritative evidence. */
        void restoreControl(long id, String metadata, Object skipReason) throws SQLException {
            exec(
                    "UPDATE outbox SET metadata = CAST(? AS jsonb), skip_reason = ? WHERE id = ?",
                    metadata,
                    skipReason,
                    id);
        }

        // --- Claims and checks ---

        RelayCapabilities reserved() {
            return new RelayCapabilities(Map.of(RESERVED, ClaimScope.all()));
        }

        RelayCapabilities serviceScope(String target) {
            return new RelayCapabilities(
                    Map.of(DestinationType.SERVICE, ClaimScope.destinations(() -> Set.of(target))));
        }

        List<OutboxRecord> claim(int batch, String owner, RelayCapabilities capabilities) throws Exception {
            return await(repository.claimBatch(batch, owner, capabilities));
        }

        List<Long> claimIds(int batch, String owner, RelayCapabilities capabilities) throws Exception {
            List<Long> ids = new ArrayList<>();
            for (OutboxRecord record : claim(batch, owner, capabilities)) {
                ids.add(record.id());
            }
            return ids;
        }

        /** Claims the next reserved row in claim order, leaving any others pending. */
        OutboxRecord claimNext(String owner) throws Exception {
            List<OutboxRecord> claimed = claim(1, owner, reserved());
            assertEquals(1, claimed.size(), "a reserved row is claimable");
            assertNotNull(claimed.get(0).deadlineClaim(), "a reserved claim carries its deadline claim");
            return claimed.get(0);
        }

        OutboxRecord claimOne(String owner) throws Exception {
            List<OutboxRecord> claimed = claim(10, owner, reserved());
            assertEquals(1, claimed.size(), "exactly one reserved row is claimable");
            assertNotNull(claimed.get(0).deadlineClaim(), "a reserved claim carries its deadline claim");
            return claimed.get(0);
        }

        Permit permit(DeadlineClaim claim, boolean unanswered) throws Exception {
            return await(inTransaction(tx -> claim.check(tx, unanswered)));
        }

        // --- Database ---

        void exec(String sql, Object... params) throws SQLException {
            fixture.exec(sql, params);
        }

        Map<String, Object> row(long id) throws SQLException {
            return fixture.outboxRow(id);
        }

        String stateOf(long id) throws SQLException {
            return fixture.stateOf(id);
        }

        Map<Long, Map<String, Object>> snapshot() throws SQLException {
            Map<Long, Map<String, Object>> rows = new LinkedHashMap<>();
            for (long id : idList("SELECT id FROM outbox ORDER BY id")) {
                rows.put(id, row(id));
            }
            return rows;
        }

        List<Long> idList(String sql) throws SQLException {
            List<Long> ids = new ArrayList<>();
            try (Connection connection = fixture.connect();
                    PreparedStatement statement = connection.prepareStatement(sql);
                    ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ids.add(rows.getLong(1));
                }
            }
            return ids;
        }

        Set<Long> idSet(String sql) throws SQLException {
            return new HashSet<>(idList(sql));
        }

        Instant databaseNow() throws SQLException {
            try (Connection connection = fixture.connect();
                    PreparedStatement statement = connection.prepareStatement("SELECT clock_timestamp()");
                    ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getObject(1, OffsetDateTime.class).toInstant();
            }
        }

        /** Waits, polling the database clock under a bound, until every given entry's expiry is strictly behind it. */
        void awaitExpired(Long... ids) throws Exception {
            Instant latest = Instant.MIN;
            for (Long id : ids) {
                Instant expiry = instantOf(row(id).get("expires_at"));
                latest = expiry.isAfter(latest) ? expiry : latest;
            }
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!databaseNow().isAfter(latest)) {
                if (System.nanoTime() > limit) {
                    throw new AssertionError("the database clock did not pass " + latest);
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
        }

        /**
         * Runs the work in one transaction on a fresh duplicated context with an ambient scope bound, as a producer
         * in an application would. The ambient scope is captured as context and never selects the row's scope.
         */
        <T> Future<T> inTransaction(Function<SqlConnection, Future<T>> work) {
            Promise<T> result = Promise.promise();
            ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
            duplicate.runOnContext(ignored -> {
                ContextHolder.Scope ambient =
                        graph.holder().bind(ScopeContext.class, new ScopeContext(new ScopeKey(AMBIENT_SCOPE)));
                try {
                    Future<T> transaction = fixture.pool().<T>withTransaction(connection -> {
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
    }
}
