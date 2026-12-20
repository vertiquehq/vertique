// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.await;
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
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.DeadlineHandler;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineResult;
import dev.vertique.inboxoutbox.DeadlineWrite;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.InboxOutboxCleanupConfig;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEntryDisposition;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishObserver;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.Permit;
import dev.vertique.inboxoutbox.RelayStrategy;
import dev.vertique.inboxoutbox.postgresql.maintenance.OutboxMaintenanceService;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.sqlclient.SqlConnection;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Relay-level scenarios for the claim of a deadline entry, run against a real PostgreSQL instance, the real
 * {@link OutboxRelay}, the real {@link PgInboxOutboxRepository} and the real {@link OutboxMaintenanceService}.
 *
 * <p>Rows are written through {@link DeadlineOutbox#publishBefore}. The only scripted part is the destination
 * handler, which answers each row by its aggregate id: with a result, a failure, a thrown error, or a promise the
 * test completes later. Every interleaving is pinned by such a promise, by a database lock or trigger, or by a
 * count of relay cycles.
 *
 * <p>Each check follows the same order. It first waits for a signal that every outcome produces: the observer event
 * of each row. It then reads every row once, and asserts the ordinary controls before anything about the deadline
 * rows, so that a wrong charge on a deadline row is the first assertion to fail rather than a wait that never ends.
 * Retry backoff is set to ten minutes, so a row that was charged is not claimed a second time while it is read.
 */
final class DeadlineClaimRelayChecks {

    private static final DestinationType RESERVED = DeadlineOutbox.DESTINATION_TYPE;
    private static final String TARGET = "parcel.track";
    private static final String DEFERRAL_FUNCTION = "zz_relay_refuse_release";
    private static final String SKIP_FUNCTION = "zz_relay_refuse_skip";

    private static final DeadlineResult SKIP_CLOSED = new DeadlineResult.Skip(Permit.CLOSED);
    private static final DeadlineResult SKIP_EXPIRED = new DeadlineResult.Skip(Permit.EXPIRED);
    private static final DeadlineResult LOST = new DeadlineResult.Lost();

    private DeadlineClaimRelayChecks() {}

    // --- Entry points ---

    /**
     * Skips and losses are neither delivered nor charged: they settle once, with a fixed reason, and report to each
     * observer once per envelope. A stale or failed write reports {@code recorded=false} and leaves the row alone.
     * Ordinary rows and attempts of deadline rows keep their native behavior.
     */
    static void observeSkipAndLost(PostgresContainer db) throws Exception {
        settleSkipLostAndAttempts(db);
        failSkipWrite(db);
        overlapOnOneNode(db);
        competeAcrossRelays(db);
    }

    /**
     * A handler that throws, returns no future, fails its future or completes with {@code null} costs a deadline row
     * no attempt and no send: the row is deferred under its own claim, the slot returns once and the batch goes on.
     * A failed deferral leaves the row to lease recovery. A relay that stops releases what it claimed, and a handler
     * set that cannot serve the reserved type is refused.
     */
    static void deferBrokenHandler(PostgresContainer db) throws Exception {
        deferEveryBrokenVariant(db);
        returnTheSlotOnce(db);
        recoverFromFailedDeferral(db);
        releaseOnStop(db);
        refuseUnsuitableHandlers(db);
    }

    // --- Skips, losses and ordinary controls ---

    private static void settleSkipLostAndAttempts(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: ordinary rows first, then deadline rows that are attempted, skipped for both reasons, and lost
            rig.ordinary.script("ord-retry", Step.value(OutboxPublishResult.retryable("transient", new IOException())));
            rig.deadline.script("res-retry", Step.value(attempt(OutboxPublishResult.retryable("transient", null))));
            rig.deadline.script("res-permanent", Step.value(attempt(OutboxPublishResult.permanent("refused", null))));
            rig.deadline.script("skip-closed", Step.value(SKIP_CLOSED));
            rig.deadline.script("skip-expired", Step.value(SKIP_EXPIRED));
            rig.deadline.script("lost", Step.value(LOST));
            List<String> labels = List.of(
                    "ord-ok",
                    "ord-retry",
                    "res-ok",
                    "res-retry",
                    "res-permanent",
                    "skip-closed",
                    "skip-expired",
                    "lost");
            Map<String, Long> ids = new ConcurrentHashMap<>();
            for (String label : labels) {
                ids.put(label, label.startsWith("ord") ? rig.ordinary(label) : rig.reserved(label));
            }

            // When: one relay settles every row, and runs more cycles with nothing left to claim
            rig.deploy("relay-settle", 16);
            ids.values().forEach(id -> rig.awaitEvents(id, 1));
            rig.idleCycles(3);
            Map<String, Map<String, Object>> rows = rig.rows(ids);

            // Then: the ordinary controls keep their native outcomes
            assertSettled(rows.get("ord-ok"), "PUBLISHED", 0);
            assertNull(rows.get("ord-ok").get("skip_reason"));
            assertEquals("relay-settle", rows.get("ord-ok").get("claimed_by"));
            assertSettled(rows.get("ord-retry"), "PENDING", 1);
            assertNotNull(rows.get("ord-retry").get("last_error"));
            assertEvent(
                    rig.event(ids.get("ord-ok")), OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, true);
            assertEvent(
                    rig.event(ids.get("ord-retry")),
                    OutboxPublishOutcome.RETRYABLE_FAILURE,
                    OutboxEntryDisposition.RETRY_SCHEDULED,
                    true);

            // And: a skip costs no attempt, settles as published with its fixed reason and no error
            for (String label : List.of("skip-closed", "skip-expired")) {
                Map<String, Object> row = rows.get(label);
                assertEquals(0, intOf(row, "attempt"), label + " must not be charged an attempt");
                assertEquals("PUBLISHED", row.get("state"), label);
                assertEquals(label.equals("skip-closed") ? "CLOSED" : "EXPIRED", row.get("skip_reason"));
                assertNotNull(row.get("published_at"));
                assertClaimCleared(row);
                assertNull(row.get("last_error"), label + " must not record a failure");
                assertNull(row.get("error_type"), label);
                OutboxPublishCompletedEvent event = rig.event(ids.get(label)).event();
                assertEvent(
                        rig.event(ids.get(label)),
                        OutboxPublishOutcome.SUCCESS,
                        OutboxEntryDisposition.PUBLISHED,
                        true);
                assertEquals(0, event.attempt());
                assertNull(event.nextAttemptAt());
                assertNull(event.errorType());
                assertFalse(event.elapsed().isNegative());
            }

            // And: attempts of deadline rows are classified as ever, with the charge only a retry makes
            assertSettled(rows.get("res-ok"), "PUBLISHED", 0);
            assertNull(rows.get("res-ok").get("skip_reason"));
            assertSettled(rows.get("res-retry"), "PENDING", 1);
            assertSettled(rows.get("res-permanent"), "DEAD_LETTER", 0);
            assertEquals("transient", rows.get("ord-retry").get("last_error"));
            assertNotEquals("transient", rows.get("res-retry").get("last_error"));
            assertNotEquals("refused", rows.get("res-permanent").get("last_error"));
            assertEvent(
                    rig.event(ids.get("res-ok")), OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, true);
            assertEvent(
                    rig.event(ids.get("res-retry")),
                    OutboxPublishOutcome.RETRYABLE_FAILURE,
                    OutboxEntryDisposition.RETRY_SCHEDULED,
                    true);
            assertEvent(
                    rig.event(ids.get("res-permanent")),
                    OutboxPublishOutcome.PERMANENT_FAILURE,
                    OutboxEntryDisposition.DEAD_LETTERED,
                    true);

            assertClaimCleared(rows.get("res-ok"));
            assertClaimCleared(rows.get("res-permanent"));

            // And: a lost claim is not charged, not written and reports the proposed settlement as not recorded
            Map<String, Object> lost = rows.get("lost");
            assertEquals(0, intOf(lost, "attempt"), "a lost claim must not be charged an attempt");
            assertEquals("PROCESSING", lost.get("state"));
            assertEquals("relay-settle", lost.get("claimed_by"));
            assertEquals(rig.deadline.calls("lost").get(0).claim().generation(), lost.get("claim_generation"));
            assertNull(lost.get("skip_reason"));
            assertNull(lost.get("published_at"));
            assertEvent(
                    rig.event(ids.get("lost")), OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, false);

            // And: each built envelope was reported once and each row was handed over once
            ids.forEach((label, id) -> assertEquals(1, rig.events.of(id).size(), label + " reported more than once"));
            labels.forEach(
                    label -> assertEquals(1, rig.handler(label).calls(label).size(), label + " handed over twice"));

            // And: neither the claim nor its generation reaches an observer or any text of the claim
            for (String label : labels.subList(2, labels.size())) {
                rig.assertNoControlLeak(label, ids.get(label));
            }

            // And: lease recovery returns the lost row without a charge and a new claim has a new generation
            rig.deadline.script("lost", Step.value(attempt(OutboxPublishResult.success())));
            rig.expireLease(ids.get("lost"));
            rig.recover();
            rig.awaitEvents(ids.get("lost"), 2);
            Map<String, Object> recovered = rig.row(ids.get("lost"));
            assertEquals("PUBLISHED", recovered.get("state"));
            assertEquals(0, intOf(recovered, "attempt"));
            assertNull(recovered.get("skip_reason"));
            List<Call<DeadlineResult>> lostCalls = rig.deadline.calls("lost");
            assertNotEquals(
                    lostCalls.get(0).claim().generation(),
                    lostCalls.get(1).claim().generation());
        }
    }

    private static void failSkipWrite(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: a database that refuses to store a skip reason, a row that is skipped, and a healthy sibling
            rig.fixture.exec("CREATE OR REPLACE FUNCTION " + SKIP_FUNCTION + "() RETURNS trigger AS $$ BEGIN"
                    + " RAISE EXCEPTION 'injected skip failure'; END; $$ LANGUAGE plpgsql");
            rig.fixture.exec("CREATE TRIGGER " + SKIP_FUNCTION + " BEFORE UPDATE ON outbox FOR EACH ROW"
                    + " WHEN (NEW.skip_reason IS NOT NULL) EXECUTE FUNCTION " + SKIP_FUNCTION + "()");
            rig.deadline.script("refused", Step.value(SKIP_CLOSED));
            long refused = rig.reserved("refused");
            long sibling = rig.reserved("sibling");

            // When: the relay settles both
            rig.deploy("relay-refused", 1);
            rig.awaitEvents(refused, 1);
            rig.awaitEvents(sibling, 1);
            rig.idleCycles(2);
            Map<String, Object> row = rig.row(refused);

            // Then: the row is neither charged nor written, and the failed write is reported as not recorded
            assertEquals(0, intOf(row, "attempt"), "a failed skip write must not charge an attempt");
            assertEquals("PROCESSING", row.get("state"));
            assertEquals(rig.deadline.calls("refused").get(0).claim().generation(), row.get("claim_generation"));
            assertNull(row.get("skip_reason"));
            assertEvent(rig.event(refused), OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, false);

            // And: the sibling behind it was settled, so the failure returned its slot
            assertEquals("PUBLISHED", rig.row(sibling).get("state"));

            // When: the fault clears and lease recovery returns the row
            rig.fixture.exec("DROP TRIGGER " + SKIP_FUNCTION + " ON outbox");
            rig.deadline.script("refused", Step.value(SKIP_EXPIRED));
            rig.expireLease(refused);
            rig.recover();

            // Then: the next claim settles it with its own generation, once reported not recorded, once recorded
            rig.awaitEvents(refused, 2);
            Map<String, Object> settled = rig.row(refused);
            assertEquals("PUBLISHED", settled.get("state"));
            assertEquals("EXPIRED", settled.get("skip_reason"));
            assertEquals(0, intOf(settled, "attempt"));
            List<Call<DeadlineResult>> calls = rig.deadline.calls("refused");
            assertNotEquals(
                    calls.get(0).claim().generation(), calls.get(1).claim().generation());
            assertFalse(rig.events.of(refused).get(0).event().dispositionRecorded());
            assertTrue(rig.events.of(refused).get(1).event().dispositionRecorded());
        }
    }

    private static void overlapOnOneNode(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: a callback that stays parked after its lease was recovered and the row claimed again by the
            // same node, which has two slots
            Promise<DeadlineResult> first = rig.gate();
            Promise<DeadlineResult> second = rig.gate();
            rig.deadline.script("stale", Step.parked(first), Step.parked(second));
            long stale = rig.reserved("stale");
            rig.deploy("relay-same", 2);
            rig.awaitCalls(rig.deadline, "stale", 1);
            assertEquals(
                    rig.deadline.calls("stale").get(0).claim().generation(),
                    rig.row(stale).get("claim_generation"));
            rig.expireLease(stale);
            rig.recover();
            rig.awaitCalls(rig.deadline, "stale", 2);

            // Then: two callbacks overlap on one relay with equal owner and unequal generations
            List<Call<DeadlineResult>> calls = rig.deadline.calls("stale");
            assertNotEquals(
                    calls.get(0).claim().generation(), calls.get(1).claim().generation());
            Map<String, Object> current = rig.row(stale);
            assertEquals("relay-same", current.get("claimed_by"));
            assertEquals(calls.get(1).claim().generation(), current.get("claim_generation"));
            assertEquals(0, intOf(current, "attempt"));
            assertEquals(2, rig.deadline.active.get());

            // When: the old callback settles as a skip while a third row waits for a slot
            long third = rig.reserved("third");
            first.complete(SKIP_CLOSED);
            rig.awaitEvents(stale, 1);

            // Then: the stale write changes nothing and is reported as not recorded
            assertEquals(current, rig.row(stale), "a stale settlement must leave the new lease untouched");
            assertEvent(
                    rig.events.of(stale).get(0), OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, false);

            // And: its slot returned once, so the waiting row was delivered while the other callback is still parked
            rig.awaitEvents(third, 1);
            assertEquals("PUBLISHED", rig.row(third).get("state"));
            assertEquals(1, rig.deadline.active.get());
            assertEquals(2, rig.deadline.maxActive.get());

            // When: the current callback skips
            second.complete(SKIP_EXPIRED);
            rig.awaitEvents(stale, 2);

            // Then: it settles with its reason, and no slot is left held
            Map<String, Object> settled = rig.row(stale);
            assertEquals("PUBLISHED", settled.get("state"));
            assertEquals("EXPIRED", settled.get("skip_reason"));
            assertEquals(0, intOf(settled, "attempt"));
            assertClaimCleared(settled);
            assertTrue(rig.events.of(stale).get(1).event().dispositionRecorded());
            long last = rig.reserved("last");
            rig.awaitEvents(last, 1);
            assertEquals(0, rig.deadline.active.get());
            assertEquals(2, rig.events.of(stale).size());
        }
    }

    private static void competeAcrossRelays(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: a row held by one relay that has no free slot, and a peer
            Promise<DeadlineResult> first = rig.gate();
            Promise<DeadlineResult> second = rig.gate();
            rig.deadline.script("contested", Step.parked(first), Step.parked(second));
            long contested = rig.reserved("contested");
            rig.deploy("relay-a", 1);
            rig.awaitCalls(rig.deadline, "contested", 1);
            assertEquals("relay-a", rig.row(contested).get("claimed_by"));

            // When: its lease is recovered and the peer, the only relay with a free slot, claims the row
            rig.deploy("relay-b", 2);
            rig.expireLease(contested);
            rig.recover();
            rig.awaitCalls(rig.deadline, "contested", 2);
            List<Call<DeadlineResult>> calls = rig.deadline.calls("contested");
            Map<String, Object> current = rig.row(contested);
            assertEquals("relay-b", current.get("claimed_by"));
            assertEquals(calls.get(1).claim().generation(), current.get("claim_generation"));
            assertNotEquals(
                    calls.get(0).claim().generation(), calls.get(1).claim().generation());

            // And: the paused owner settles late
            first.complete(SKIP_CLOSED);
            rig.awaitEvents(contested, 1);

            // Then: it reports not recorded, and the peer's claim is untouched and settles normally
            assertEquals(current, rig.row(contested));
            assertEvent(
                    rig.events.of(contested).get(0),
                    OutboxPublishOutcome.SUCCESS,
                    OutboxEntryDisposition.PUBLISHED,
                    false);
            second.complete(SKIP_EXPIRED);
            rig.awaitEvents(contested, 2);
            assertEquals("EXPIRED", rig.row(contested).get("skip_reason"));
            assertEquals(0, intOf(rig.row(contested), "attempt"));

            // When: both relays compete for a backlog
            List<Long> race = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                race.add(rig.reserved("race-" + i));
            }
            race.forEach(id -> rig.awaitEvents(id, 1));
            rig.idleCycles(3);

            // Then: each row was handed over once, settled once and reported once
            for (int i = 0; i < 6; i++) {
                assertEquals(1, rig.deadline.calls("race-" + i).size(), "race-" + i + " was handed over twice");
                assertEquals("PUBLISHED", rig.row(race.get(i)).get("state"));
                assertEquals(1, rig.events.of(race.get(i)).size());
            }
        }
    }

    // --- Broken handlers, deferral, stop and handler refusal ---

    private static void deferEveryBrokenVariant(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: ordinary then deadline rows whose handler throws, returns no future, fails, or yields null,
            // each group followed by a healthy sibling, with fewer slots than rows
            Map<String, Long> ids = new ConcurrentHashMap<>();
            List<String> variants = List.of("throws", "no-future", "fails", "null-value");
            for (String variant : variants) {
                rig.ordinary.script("ord-" + variant, brokenOrdinary(variant));
                rig.deadline.script("res-" + variant, brokenDeadline(variant));
            }
            for (String variant : variants) {
                ids.put("ord-" + variant, rig.ordinary("ord-" + variant));
            }
            ids.put("ord-sibling", rig.ordinary("ord-sibling"));
            for (String variant : variants) {
                ids.put("res-" + variant, rig.reserved("res-" + variant));
            }
            ids.put("res-sibling", rig.reserved("res-sibling"));

            // When: a relay with three slots works through all of them
            rig.deploy("relay-broken", 3);
            ids.values().forEach(id -> rig.awaitEvents(id, 1));
            rig.idleCycles(3);
            Map<String, Map<String, Object>> rows = rig.rows(ids);

            // Then: an ordinary row is charged one retryable attempt, as before
            Map<String, String> errorTypes = Map.of(
                    "throws", IllegalStateException.class.getName(),
                    "no-future", NullPointerException.class.getName(),
                    "fails", IOException.class.getName(),
                    "null-value", NullPointerException.class.getName());
            for (String variant : variants) {
                Map<String, Object> row = rows.get("ord-" + variant);
                assertSettled(row, "PENDING", 1);
                assertNotNull(row.get("last_error"));
                OutboxPublishCompletedEvent event =
                        rig.event(ids.get("ord-" + variant)).event();
                assertEquals(OutboxPublishOutcome.RETRYABLE_FAILURE, event.outcome(), variant);
                assertEquals(OutboxEntryDisposition.RETRY_SCHEDULED, event.disposition(), variant);
                assertEquals(errorTypes.get(variant), event.errorType(), variant);
            }
            assertSettled(rows.get("ord-sibling"), "PUBLISHED", 0);

            // And: a deadline row keeps its attempt count and is deferred under its own claim without an outcome
            for (String variant : variants) {
                String label = "res-" + variant;
                Map<String, Object> row = rows.get(label);
                assertEquals(0, intOf(row, "attempt"), label + " must not be charged an attempt");
                assertEquals("PENDING", row.get("state"), label);
                assertClaimCleared(row);
                assertNull(row.get("last_error"), label + " must not record a failure");
                assertNull(row.get("error_type"), label);
                assertNull(row.get("skip_reason"), label);
                long seconds = rig.fixture.longValue(
                        "SELECT EXTRACT(EPOCH FROM (available_at - now()))::bigint FROM outbox WHERE id = ?",
                        ids.get(label));
                assertTrue(seconds > 30 && seconds <= 60, label + " deferred for " + seconds + " seconds");
                OutboxPublishCompletedEvent event = rig.event(ids.get(label)).event();
                assertEquals(OutboxPublishOutcome.UNRESOLVABLE, event.outcome(), label);
                assertEquals(OutboxEntryDisposition.DEFERRED, event.disposition(), label);
                assertTrue(event.dispositionRecorded(), label);
                assertNotNull(event.nextAttemptAt(), label);
                assertNull(event.errorType(), label);
                assertEquals(1, rig.deadline.calls(label).size(), label + " was sent again");
                assertEquals(1, rig.events.of(ids.get(label)).size(), label + " reported more than once");
            }

            // And: the healthy sibling after the broken rows was delivered, so every slot came back
            assertSettled(rows.get("res-sibling"), "PUBLISHED", 0);
            assertNull(rows.get("res-sibling").get("skip_reason"));
        }
    }

    private static void returnTheSlotOnce(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: one slot, four broken deadline rows, then two healthy rows that stay parked
            List<Long> broken = new ArrayList<>();
            for (String variant : List.of("throws", "no-future", "fails", "null-value")) {
                rig.deadline.script("res-" + variant, brokenDeadline(variant));
                broken.add(rig.reserved("res-" + variant));
            }
            Promise<DeadlineResult> firstGate = rig.gate();
            Promise<DeadlineResult> secondGate = rig.gate();
            rig.deadline.script("parked-1", Step.parked(firstGate));
            rig.deadline.script("parked-2", Step.parked(secondGate));
            long parked1 = rig.reserved("parked-1");
            long parked2 = rig.reserved("parked-2");

            // When: the relay works through the broken rows, one slot at a time
            rig.deploy("relay-slot", 1);
            broken.forEach(id -> rig.awaitEvents(id, 1));
            rig.awaitCalls(rig.deadline, "parked-1", 1);

            // Then: a row that released its slot more than once would let the second parked row in beside the first
            rig.until(
                    "the claim including the first parked entry to complete",
                    () -> rig.events.claimedEntries.get() >= broken.size() + 1);
            assertEquals(1, rig.events.largestBatch.get());
            assertEquals(broken.size() + 1, rig.events.claimedEntries.get());
            assertEquals(0, rig.deadline.calls("parked-2").size());
            assertEquals(1, rig.deadline.maxActive.get());

            // When: the first parked row finishes
            firstGate.complete(attempt(OutboxPublishResult.success()));
            rig.awaitCalls(rig.deadline, "parked-2", 1);

            // Then: exactly its slot was handed on
            assertEquals(1, rig.deadline.maxActive.get());
            secondGate.complete(attempt(OutboxPublishResult.success()));
            rig.awaitEvents(parked1, 1);
            rig.awaitEvents(parked2, 1);
        }
    }

    private static void recoverFromFailedDeferral(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: a database that refuses to release a claimed row, a deadline row with a broken handler, and a
            // sibling, with one slot
            rig.fixture.exec("CREATE OR REPLACE FUNCTION " + DEFERRAL_FUNCTION + "() RETURNS trigger AS $$ BEGIN"
                    + " RAISE EXCEPTION 'injected release failure'; END; $$ LANGUAGE plpgsql");
            rig.fixture.exec("CREATE TRIGGER " + DEFERRAL_FUNCTION + " BEFORE UPDATE ON outbox FOR EACH ROW"
                    + " WHEN (OLD.state = 'PROCESSING' AND NEW.state = 'PENDING') EXECUTE FUNCTION "
                    + DEFERRAL_FUNCTION + "()");
            rig.deadline.script("broken", brokenDeadline("fails"));
            long broken = rig.reserved("broken");
            long sibling = rig.reserved("sibling");

            // When: the relay defers the row and the deferral fails
            rig.deploy("relay-defer", 1);
            rig.awaitEvents(broken, 1);
            rig.awaitEvents(sibling, 1);
            Map<String, Object> row = rig.row(broken);

            // Then: the row keeps its claim and attempt count, the failure is reported as not recorded, and the
            // sibling was served, so the slot came back
            assertEquals(0, intOf(row, "attempt"));
            assertEquals("PROCESSING", row.get("state"));
            assertEquals(rig.deadline.calls("broken").get(0).claim().generation(), row.get("claim_generation"));
            assertEvent(rig.event(broken), OutboxPublishOutcome.UNRESOLVABLE, OutboxEntryDisposition.DEFERRED, false);
            assertEquals("PUBLISHED", rig.row(sibling).get("state"));

            // When: the fault clears and lease recovery returns the row
            rig.fixture.exec("DROP TRIGGER " + DEFERRAL_FUNCTION + " ON outbox");
            rig.expireLease(broken);
            rig.recover();

            // Then: it is delivered under a new generation and never charged
            rig.awaitEvents(broken, 2);
            Map<String, Object> delivered = rig.row(broken);
            assertEquals("PUBLISHED", delivered.get("state"));
            assertEquals(0, intOf(delivered, "attempt"));
            assertNull(delivered.get("skip_reason"));
            List<Call<DeadlineResult>> calls = rig.deadline.calls("broken");
            assertEquals(2, calls.size());
            assertNotEquals(
                    calls.get(0).claim().generation(), calls.get(1).claim().generation());
            assertTrue(rig.events.of(broken).get(1).event().dispositionRecorded());
        }
    }

    private static void releaseOnStop(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: a deadline row and an ordinary row, and a table lock that holds the first claim open
            long held = rig.reserved("held");
            long heldOrdinary = rig.ordinary("held-ordinary");
            Map<Long, Object> seeded = new ConcurrentHashMap<>();
            for (long id : List.of(held, heldOrdinary)) {
                seeded.put(id, rig.row(id).get("updated_at"));
            }
            try (Connection lock = rig.fixture.begin()) {
                rig.fixture.exec(lock, "LOCK TABLE outbox IN ACCESS EXCLUSIVE MODE");
                String deployment = rig.deploy("relay-stop", 4);
                rig.fixture.awaitLockWaiters(1);

                // When: the relay stops while its claim is in flight, and the claim then completes
                await(rig.vertx.undeploy(deployment));
                lock.commit();
            }

            // Then: both rows return to the pool at once with no charge, no claim and no delivery; a changed update
            // time tells the release from the state they started in
            for (long id : List.of(held, heldOrdinary)) {
                rig.until("release of entry " + id, () -> {
                    Map<String, Object> released = rig.row(id);
                    return "PENDING".equals(released.get("state"))
                            && !seeded.get(id).equals(released.get("updated_at"));
                });
                Map<String, Object> row = rig.row(id);
                assertEquals(0, intOf(row, "attempt"));
                assertClaimCleared(row);
                assertEquals(
                        1,
                        rig.fixture.longValue("SELECT count(*) FROM outbox WHERE id = ? AND available_at <= now()", id),
                        "a released row is available at once");
            }
            assertEquals(0, rig.deadline.calls("held").size());
            assertEquals(0, rig.ordinary.calls("held-ordinary").size());
            assertEquals(0, rig.events.byEntry.size());
        }
    }

    private static void refuseUnsuitableHandlers(PostgresContainer db) throws Exception {
        try (Rig rig = new Rig(db)) {
            // Given: a deadline row, and handlers that cannot serve the reserved type
            long row = rig.reserved("refused");
            OutboxDestinationHandler plain = new OutboxDestinationHandler() {
                @Override
                public DestinationType destinationType() {
                    return RESERVED;
                }

                @Override
                public ClaimScope claimScope() {
                    return ClaimScope.all();
                }

                @Override
                public Future<OutboxPublishResult> publish(OutboxEnvelope envelope) {
                    rig.plainCalls.incrementAndGet();
                    return Future.succeededFuture(OutboxPublishResult.success());
                }
            };

            // Then: two handlers of the reserved type are refused
            assertThrows(
                    IllegalStateException.class,
                    () -> OutboxRelay.buildHandlerMap(Set.of(new Controlled(), new Controlled())));

            // And: so is a handler of the reserved type that cannot take a claim, at the latest when the relay starts
            Throwable refusal = rig.refusal(Set.of(plain));
            assertNotNull(refusal, "a handler that is not a deadline handler must not serve the reserved type");
            assertEquals(0, rig.plainCalls.get());
            assertEquals("PENDING", rig.row(row).get("state"));
            assertNull(rig.row(row).get("claim_generation"));
        }
    }

    // --- Scripted handler answers ---

    private static Step<OutboxPublishResult> brokenOrdinary(String variant) {
        return switch (variant) {
            case "throws" -> Step.thrown(new IllegalStateException("handler failed"));
            case "no-future" -> Step.nullFuture();
            case "fails" -> Step.failure(new IOException("handler failed"));
            default -> Step.nullValue();
        };
    }

    private static Step<DeadlineResult> brokenDeadline(String variant) {
        return switch (variant) {
            case "throws" -> Step.thrown(new IllegalStateException("handler failed"));
            case "no-future" -> Step.nullFuture();
            case "fails" -> Step.failure(new IOException("handler failed"));
            default -> Step.nullValue();
        };
    }

    private static DeadlineResult attempt(OutboxPublishResult result) {
        return new DeadlineResult.Attempt(result);
    }

    // --- Assertions ---

    private static void assertSettled(Map<String, Object> row, String state, int attempt) {
        assertEquals(state, row.get("state"));
        assertEquals(attempt, intOf(row, "attempt"));
        if (state.equals("PENDING")) {
            assertClaimCleared(row);
        }
    }

    private static void assertClaimCleared(Map<String, Object> row) {
        assertNull(row.get("claimed_by"));
        assertNull(row.get("claimed_at"));
        assertNull(row.get("claim_generation"));
    }

    private static void assertEvent(
            Seen seen, OutboxPublishOutcome outcome, OutboxEntryDisposition disposition, boolean recorded) {
        OutboxPublishCompletedEvent event = seen.event();
        assertEquals(outcome, event.outcome());
        assertEquals(disposition, event.disposition());
        assertEquals(recorded, event.dispositionRecorded());
        assertEquals(seen.envelope().attempt(), event.attempt());
    }

    private static int intOf(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).intValue();
    }

    // --- Scripted handlers ---

    /** One answer of a scripted handler; it may return no future, throw, or return a future the test completes. */
    @FunctionalInterface
    interface Step<R> {

        Future<R> run();

        static <R> Step<R> value(R value) {
            return () -> Future.succeededFuture(value);
        }

        static <R> Step<R> nullValue() {
            return () -> Future.succeededFuture(null);
        }

        static <R> Step<R> failure(Throwable cause) {
            return () -> Future.failedFuture(cause);
        }

        static <R> Step<R> nullFuture() {
            return () -> null;
        }

        static <R> Step<R> thrown(RuntimeException error) {
            return () -> {
                throw error;
            };
        }

        static <R> Step<R> parked(Promise<R> gate) {
            return gate::future;
        }
    }

    /** One hand-over of an entry to a scripted handler. */
    record Call<R>(OutboxEnvelope envelope, DeadlineClaim claim) {}

    /** What an observer was told about one envelope. */
    record Seen(OutboxPublishCompletedEvent event, OutboxEnvelope envelope) {}

    /**
     * Answers each row by its aggregate id from a queue of steps, then with {@code fallback}; counts every hand-over
     * and the callbacks that are open at once.
     */
    static class Scripted<R> {
        private final Map<String, Queue<Step<R>>> script = new ConcurrentHashMap<>();
        private final Map<String, List<Call<R>>> calls = new ConcurrentHashMap<>();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();

        @SafeVarargs
        final void script(String label, Step<R>... steps) {
            script.put(label, new ArrayDeque<>(List.of(steps)));
        }

        List<Call<R>> calls(String label) {
            return calls.getOrDefault(label, List.of());
        }

        Future<R> serve(OutboxEnvelope envelope, DeadlineClaim claim, R fallback) {
            String label = envelope.aggregateId();
            int open = active.incrementAndGet();
            maxActive.accumulateAndGet(open, Math::max);
            calls.computeIfAbsent(label, key -> new CopyOnWriteArrayList<>()).add(new Call<>(envelope, claim));
            Future<R> result = null;
            try {
                Queue<Step<R>> queue = script.get(label);
                Step<R> step = queue == null ? null : queue.poll();
                result = step == null ? Future.succeededFuture(fallback) : step.run();
                return result;
            } finally {
                if (result == null) {
                    active.decrementAndGet();
                } else {
                    result.onComplete(ignored -> active.decrementAndGet());
                }
            }
        }
    }

    /** The scripted handler of the reserved type. */
    static final class Controlled extends Scripted<DeadlineResult> implements DeadlineHandler {

        @Override
        public ClaimScope claimScope() {
            return ClaimScope.all();
        }

        @Override
        public Future<DeadlineResult> publishClaimed(OutboxEnvelope envelope, DeadlineClaim claim) {
            return serve(envelope, claim, attempt(OutboxPublishResult.success()));
        }
    }

    /** The scripted handler of ordinary service rows. */
    static final class Ordinary extends Scripted<OutboxPublishResult> implements OutboxDestinationHandler {

        @Override
        public DestinationType destinationType() {
            return DestinationType.SERVICE;
        }

        @Override
        public ClaimScope claimScope() {
            return ClaimScope.all();
        }

        @Override
        public Future<OutboxPublishResult> publish(OutboxEnvelope envelope) {
            return serve(envelope, null, OutboxPublishResult.success());
        }
    }

    /** Keeps what the observers were told, and counts the claims that completed. */
    static final class Events implements OutboxPublishObserver {
        final Map<Long, List<Seen>> byEntry = new ConcurrentHashMap<>();
        final AtomicInteger claims = new AtomicInteger();
        final AtomicInteger claimedEntries = new AtomicInteger();
        final AtomicInteger largestBatch = new AtomicInteger();

        @Override
        public void onPublishCompleted(OutboxPublishCompletedEvent event, OutboxEnvelope envelope) {
            byEntry.computeIfAbsent(envelope.entryId(), key -> new CopyOnWriteArrayList<>())
                    .add(new Seen(event, envelope));
        }

        @Override
        public void onClaimCompleted(Duration duration, int claimed) {
            largestBatch.accumulateAndGet(claimed, Math::max);
            claimedEntries.addAndGet(claimed);
            claims.incrementAndGet();
        }

        List<Seen> of(long entryId) {
            return byEntry.getOrDefault(entryId, List.of());
        }
    }

    // --- Rig ---

    @Singleton
    @Component(modules = ContextRuntimeModule.class)
    interface ContextGraph {
        ContextHolder holder();

        DurableContextPropagator propagator();
    }

    @FunctionalInterface
    interface Condition {
        boolean test() throws Exception;
    }

    /**
     * One scenario's resources: a Vert.x instance, a fixture with its own pool, the real repository, writers and
     * maintenance service, the scripted handlers, and every relay it deployed. Closing it removes every trace.
     */
    static final class Rig implements AutoCloseable {
        final Vertx vertx = Vertx.vertx();
        final OutboxFixture fixture;
        final PgInboxOutboxRepository repository;
        final DefaultOutboxService service;
        final OutboxMaintenanceService maintenance;
        final ContextGraph graph = DaggerDeadlineClaimRelayChecks_ContextGraph.create();
        final Controlled deadline = new Controlled();
        final Ordinary ordinary = new Ordinary();
        final Events events = new Events();
        final AtomicInteger plainCalls = new AtomicInteger();
        private final List<String> deployments = new ArrayList<>();
        private final List<Promise<DeadlineResult>> gates = new ArrayList<>();
        private final Map<String, String> handles = new ConcurrentHashMap<>();

        Rig(PostgresContainer db) throws Exception {
            fixture = new OutboxFixture(db, vertx);
            fixture.reset();
            repository = new PgInboxOutboxRepository(fixture.pool(), new PgDbExceptionMapper(), DbSchemas.empty());
            service = new DefaultOutboxService(
                    repository,
                    graph.propagator(),
                    new PgInboxOutboxExceptionMapper(),
                    OutboxRelayConfig.builder().maxAttempts(5).build());
            maintenance = new OutboxMaintenanceService(
                    repository,
                    repository,
                    OutboxRelayConfig.builder().batchSize(32).build(),
                    InboxOutboxCleanupConfig.builder().build());
        }

        // --- Writing ---

        long reserved(String label) throws Exception {
            String handle = UUID.randomUUID() + ":" + UUID.randomUUID();
            handles.put(label, handle);
            OutboxEntry entry = draft(RESERVED, label)
                    .reply(new OutboxReplyControl(handle, false))
                    .build();
            Instant cutoff = Instant.ofEpochSecond(
                    fixture.longValue("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint") + 3600);
            DeadlineWrite write = await(
                            inTransaction(tx -> service.publishBefore(tx, entry, cutoff, Duration.ofMinutes(30))))
                    .orElseThrow();
            return write.entryId();
        }

        long ordinary(String label) throws Exception {
            OutboxEntry entry = draft(DestinationType.SERVICE, label).build();
            return await(inTransaction(tx -> service.publish(tx, entry)));
        }

        private static OutboxEntry.OutboxEntryBuilder draft(DestinationType type, String label) {
            return OutboxEntry.builder()
                    .aggregateType("WorkflowInstance")
                    .aggregateId(label)
                    .eventType("parcel.probe")
                    .destinationType(type)
                    .destination(TARGET)
                    .payload(Map.of("parcel", "p-1"))
                    .headers(Map.of("x-app", "1"))
                    .scopeKey("tenant-a");
        }

        /** Runs the work in one transaction on a fresh duplicated context with an ambient scope, as a producer would. */
        private <T> Future<T> inTransaction(Function<SqlConnection, Future<T>> work) {
            Promise<T> result = Promise.promise();
            ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
            duplicate.runOnContext(ignored -> {
                ContextHolder.Scope ambient =
                        graph.holder().bind(ScopeContext.class, new ScopeContext(new ScopeKey("acme")));
                try {
                    fixture.pool()
                            .<T>withTransaction(connection -> {
                                try {
                                    return work.apply(connection);
                                } catch (Throwable failure) {
                                    return Future.failedFuture(failure);
                                }
                            })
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

        // --- Relays ---

        /** Deploys a polling relay that serves both scripted handlers and reports to the shared observer. */
        String deploy(String nodeId, int batchSize) throws Exception {
            String deployment = await(vertx.deployVerticle(relay(nodeId, batchSize, Set.of(deadline, ordinary))));
            deployments.add(deployment);
            return deployment;
        }

        private OutboxRelay relay(String nodeId, int batchSize, Set<OutboxDestinationHandler> handlers) {
            Map<DestinationType, OutboxDestinationHandler> map = OutboxRelay.buildHandlerMap(handlers);
            OutboxRelayConfig config = OutboxRelayConfig.builder()
                    .pollingIntervalMs(20L)
                    .batchSize(batchSize)
                    .strategy(RelayStrategy.POLLING)
                    .maxAttempts(5)
                    .backoffBaseDelayMs(600_000L)
                    .backoffMaxDelayMs(600_000L)
                    .build();
            return new OutboxRelay(
                    config,
                    repository,
                    map,
                    OutboxRelay.deriveCapabilities(map),
                    fixture.connectOptions(),
                    nodeId,
                    List.of(events));
        }

        /** The failure of building, starting or deploying a relay for the handlers, or {@code null} when it ran. */
        Throwable refusal(Set<OutboxDestinationHandler> handlers) {
            try {
                String deployment = await(vertx.deployVerticle(relay("relay-refused", 1, handlers)));
                await(vertx.undeploy(deployment));
                return null;
            } catch (Throwable failure) {
                return failure;
            }
        }

        // --- Time and recovery ---

        /** Makes the lease of a claimed row old enough for lease recovery. */
        void expireLease(long id) throws Exception {
            fixture.exec("UPDATE outbox SET claimed_at = claimed_at - interval '1 hour' WHERE id = ?", id);
        }

        /** Runs lease recovery through the real maintenance service, with its sweep batch of 32. */
        void recover() throws Exception {
            await(maintenance.recoverStaleLeases());
        }

        // --- Waiting ---

        Promise<DeadlineResult> gate() {
            Promise<DeadlineResult> gate = Promise.promise();
            gates.add(gate);
            return gate;
        }

        void until(String what, Condition condition) throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < end) {
                if (condition.test()) {
                    return;
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            throw new AssertionError("timed out waiting for " + what);
        }

        void awaitEvents(long id, int count) {
            try {
                until(
                        count + " observer events of entry " + id,
                        () -> events.of(id).size() >= count);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        void awaitCalls(Scripted<?> handler, String label, int count) throws Exception {
            until(count + " hand-overs of " + label, () -> handler.calls(label).size() >= count);
        }

        /** Waits until the relays have completed three more claims, each of which saw nothing left to take. */
        void idleCycles(int cycles) throws Exception {
            int target = events.claims.get() + cycles;
            until(cycles + " more claim cycles", () -> events.claims.get() >= target);
        }

        // --- Reading ---

        Map<String, Object> row(long id) throws Exception {
            return fixture.outboxRow(id);
        }

        Map<String, Map<String, Object>> rows(Map<String, Long> ids) throws Exception {
            Map<String, Map<String, Object>> rows = new ConcurrentHashMap<>();
            for (Map.Entry<String, Long> entry : ids.entrySet()) {
                rows.put(entry.getKey(), row(entry.getValue()));
            }
            return rows;
        }

        Seen event(long id) {
            return events.of(id).get(0);
        }

        Scripted<?> handler(String label) {
            return label.startsWith("ord") ? ordinary : deadline;
        }

        /** The claim's generation reaches no observer and no text of the claim; its handle is not in the claim. */
        void assertNoControlLeak(String label, long id) {
            Call<DeadlineResult> call = deadline.calls(label).get(0);
            String generation = call.claim().generation().toString();
            Seen seen = event(id);
            for (String text : List.of(
                    call.claim().toString(),
                    seen.event().toString(),
                    seen.envelope().toString())) {
                assertFalse(text.contains(generation), label + " leaks its claim generation");
            }
            assertFalse(call.claim().toString().contains(handles.get(label)), label + " leaks its reply handle");
            assertFalse(seen.event().toString().contains(handles.get(label)), label + " leaks its reply handle");
        }

        @Override
        public void close() throws Exception {
            try {
                gates.forEach(gate -> gate.tryComplete(LOST));
                for (String deployment : deployments) {
                    try {
                        await(vertx.undeploy(deployment));
                    } catch (Exception ignored) {
                        // The relay may already be undeployed by the scenario.
                    }
                }
                fixture.exec("DROP TRIGGER IF EXISTS " + SKIP_FUNCTION + " ON outbox");
                fixture.exec("DROP TRIGGER IF EXISTS " + DEFERRAL_FUNCTION + " ON outbox");
                fixture.exec("DROP FUNCTION IF EXISTS " + SKIP_FUNCTION + "()");
                fixture.exec("DROP FUNCTION IF EXISTS " + DEFERRAL_FUNCTION + "()");
                fixture.reset();
            } finally {
                fixture.close();
                await(vertx.close());
            }
        }
    }
}
