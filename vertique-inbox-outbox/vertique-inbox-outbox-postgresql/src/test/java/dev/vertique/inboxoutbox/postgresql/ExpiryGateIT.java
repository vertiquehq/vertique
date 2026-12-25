// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.ClaimStatus;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.InboxOutboxCleanupConfig;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEntryDisposition;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxOutcome;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishObserver;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.inboxoutbox.OutboxRecord;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.RelayCapabilities;
import dev.vertique.inboxoutbox.RelayStrategy;
import dev.vertique.inboxoutbox.SkipReason;
import dev.vertique.inboxoutbox.postgresql.maintenance.OutboxMaintenanceService;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.AdditionalAnswers;
import org.slf4j.LoggerFactory;

/**
 * Integration tests for the gate the relay runs before it hands a claimed entry to a handler, against a real
 * PostgreSQL instance, the real {@link OutboxRelay}, the real {@link PgInboxOutboxRepository} and the real
 * {@link OutboxMaintenanceService}.
 *
 * <p>The only scripted parts are the destination handlers and the outcome consumer, which answer each row by its
 * aggregate id or its reply handle, and decorators of the repository that fail one call. Rows are seeded and read
 * back with plain JDBC, with their expiry set from the database clock, so no scenario depends on the clock of the
 * test host. Every interleaving is pinned by state, by a promise or by a count of relay cycles, never by timing. Retry
 * backoff is ten minutes, so an entry that was charged is not claimed a second time while it is read.
 *
 * <p>An entry with a reply handle goes through {@link ReplyHandler}, which reproduces the wait check of the service
 * handler exactly, so the reply scenarios run against today's behaviour and against the relay's own gate alike.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class ExpiryGateIT {

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("outbox_expiry_gate")
            .withMigration("classpath:db/migration/inbox-outbox");

    private static final String NODE = "n1";
    private static final long LEASE_MS = 120_000;
    private static final DestinationType ORDERS = DestinationType.of("ORDERS_V1");
    private static final DestinationType UNHANDLED = DestinationType.of("UNHANDLED_V1");
    private static final String GATE_FAILURE = "Delivery permission check failed";
    private static final String NO_CONSUMER = "No outcome consumer";
    private static final long BACKOFF_SECONDS = 600;

    /** Fragments of the values a failed gate must never store or print: the handle, the wait id and the message. */
    private static final List<String> SECRETS = List.of("s3cr3t", "w41t", "m3ss4ge");

    // --- Scenarios ---

    @Test
    @DisplayName("a row claimed at or after its expiry is skipped without a handler call and without a charge")
    void expireWithoutHandle() throws Exception {
        try (Env env = new Env(true)) {
            // Given: a custom-destination row whose expiry has passed, one whose expiry lies ahead, and no
            // maintenance, so nothing but the relay can settle the first
            long expired = env.row("expired").type(ORDERS).expiresIn(-5).insert();
            long open = env.row("open").type(ORDERS).expiresIn(3600).insert();

            // When: a relay claims both
            env.deploy(env.repository, 4);
            env.awaitNotices(expired, 1);
            env.awaitNotices(open, 1);
            env.idle(2);

            // Then: the handler was not called for the expired row
            assertEquals(0, env.custom.calls("expired").size(), "an expired row must not reach the handler");

            // And: the row is published with its reason, an attempt unchanged and no failure
            assertSkipped(env.row(expired), "EXPIRED");

            // And: observers saw one SUCCESS notice with the reason, after the skip had committed
            assertEquals(1, env.events.of(expired).size());
            Notice notice = env.events.of(expired).get(0);
            assertNotice(
                    notice, OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, true, SkipReason.EXPIRED);
            assertEquals(0, notice.event().attempt());
            assertEquals("PUBLISHED", notice.rowAtNotice().get("state"));
            assertEquals("EXPIRED", notice.rowAtNotice().get("skip_reason"));

            // And: the row whose expiry lies ahead is delivered as any other
            assertEquals(1, env.custom.calls("open").size());
            Map<String, Object> delivered = env.row(open);
            assertEquals("PUBLISHED", delivered.get("state"));
            assertNull(delivered.get("skip_reason"));
            assertEquals(0, intOf(delivered, "attempt"));
            assertNotice(
                    env.events.of(open).get(0),
                    OutboxPublishOutcome.SUCCESS,
                    OutboxEntryDisposition.PUBLISHED,
                    true,
                    null);
        }

        // And: the repository's claim check tells a current, an expired and a lost claim apart
        assertClaimStatuses();
    }

    @Test
    @DisplayName("a failed permission check charges one retryable attempt with the fixed text and sends nothing")
    void chargeFailedGate() throws Exception {
        try (Env env = new Env(true)) {
            // Given: reply rows whose consumer throws, returns no future, fails its future and yields no value, one
            // of them with an expiry, and an expiring row whose claim check fails; a relay with capacity one
            Map<String, Env.Wait> variants = new java.util.LinkedHashMap<>();
            variants.put("throws", Env.Wait.THROWS);
            variants.put("no-future", Env.Wait.NULL_FUTURE);
            variants.put("fails", Env.Wait.FAILS);
            variants.put("no-value", Env.Wait.NULL_VALUE);
            variants.put("bounded", Env.Wait.THROWS);
            Map<String, Long> ids = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Env.Wait> variant : variants.entrySet()) {
                String label = variant.getKey();
                RowSpec spec = env.row(label).type(DestinationType.SERVICE).reply();
                ids.put(label, (label.equals("bounded") ? spec.expiresIn(3600) : spec).insert());
                env.consumer.mode(spec.handle(), variant.getValue());
            }
            long claimFails =
                    env.row("claim-fails").type(ORDERS).expiresIn(3600).insert();
            ids.put("claim-fails", claimFails);
            OutboxRepository store = env.decorated();
            doAnswer(call -> Future.failedFuture(new IllegalStateException("claim check m3ss4ge")))
                    .when(store)
                    .checkClaim(anyLong(), anyString(), any());

            // When: the relay claims one row at a time until none is left
            env.deploy(store, 1);
            ids.values().forEach(id -> env.awaitNotices(id, 1));
            env.idle(2);

            // Then: nothing was sent
            assertEquals(0, env.service.sends(), "a failed permission check must not send");

            // And: each row is one retryable attempt with ordinary backoff and the fixed text, and no wait, handle
            // or message of the failure is stored, logged or reported
            Map<String, String> causes = Map.of(
                    "throws", IllegalStateException.class.getName(),
                    "bounded", IllegalStateException.class.getName(),
                    "fails", IOException.class.getName(),
                    "claim-fails", IllegalStateException.class.getName());
            for (Map.Entry<String, Long> entry : ids.entrySet()) {
                String label = entry.getKey();
                Map<String, Object> row = env.row(entry.getValue());
                assertEquals("PENDING", row.get("state"), label);
                assertEquals(1, intOf(row, "attempt"), label + " is charged one attempt");
                assertEquals(GATE_FAILURE, row.get("last_error"), label);
                assertNotNull(row.get("error_type"), label);
                if (causes.containsKey(label)) {
                    assertEquals(causes.get(label), row.get("error_type"), label);
                }
                assertTrue(env.secondsUntil("available_at", entry.getValue()) > BACKOFF_SECONDS / 2, label);
                assertClaimCleared(row);
                assertNoSecret(label + " row", diagnosticColumns(row));
                assertEquals(1, env.events.of(entry.getValue()).size(), label);
                Notice notice = env.events.of(entry.getValue()).get(0);
                assertNotice(
                        notice,
                        OutboxPublishOutcome.RETRYABLE_FAILURE,
                        OutboxEntryDisposition.RETRY_SCHEDULED,
                        true,
                        null);
                assertEquals(0, notice.event().attempt(), label);
                assertEquals(row.get("error_type"), notice.event().errorType(), label);
                assertNoSecret(label + " notice", notice.event().toString());
            }
            assertEquals(0, env.custom.calls("claim-fails").size(), "a failed claim check must not send");
            env.assertNoSecretLogged();

            // And: the gate failed, so no outcome was reported to the consumer
            assertEquals(List.of(), env.consumer.outcomes());
        }
    }

    @Test
    @DisplayName("expired pending rows of a custom destination are drained a batch at a time without blocking work")
    void drainExpiredHeads() throws Exception {
        try (Env env = new Env(false)) {
            // Given: 65 expired rows in expiry order: plain rows, rows available only later, an unresolved reply
            // operation, the head of an aggregate that a later ordinary row waits behind, a stale claim and a live
            // claim
            List<Long> pending = new ArrayList<>();
            for (int k = 0; k < 63; k++) {
                long expiry = -100_000 + 10L * k;
                RowSpec spec = env.row("drain-" + k).type(ORDERS).expiresIn(expiry);
                if (k >= 10 && k < 20) {
                    spec.availableIn(3600);
                }
                if (k == 40) {
                    spec = env.row("unresolved")
                            .type(DestinationType.SERVICE)
                            .reply()
                            .expiresIn(expiry);
                    spec.availableIn(60);
                }
                if (k == 50) {
                    spec = env.row("head").type(ORDERS).aggregate("blocked").expiresIn(expiry);
                }
                pending.add(spec.insert());
            }
            long head = pending.get(50);
            long sibling =
                    env.row("sibling-1").type(ORDERS).aggregate("blocked").insert();
            long sibling2 =
                    env.row("sibling-2").type(ORDERS).aggregate("blocked").insert();
            long stale =
                    env.row("stale").type(ORDERS).expiresIn(-1).claimedStale().insert();
            long live = env.row("live").type(ORDERS).expiresIn(-1).claimedNow().insert();
            Map<String, Object> liveBefore = env.row(live);
            long oldPublished =
                    env.row("old-published").type(ORDERS).publishedDaysAgo(400).insert();

            // When: a pass retires expired rows with no relay running, at most one batch of 32
            int first = await(env.repository.sweepExpired(32));

            // Then: it retired the 32 with the earliest expiry, whatever their availability, and nothing else
            assertEquals(32, first);
            assertEquals(ids(pending, 0, 32), env.expiredIds());
            assertNothingChargedOnExpired(env);

            // And: the aggregate stays blocked, the claims are untouched and nothing is charged
            assertEquals("PENDING", env.row(head).get("state"));
            assertEquals("PENDING", env.row(sibling).get("state"));
            assertEquals(liveBefore, env.row(live));
            assertEquals("PROCESSING", env.row(stale).get("state"));

            // When: the maintenance pass recovers stale leases and retires one more batch
            await(env.maintenance.recoverStaleLeases());

            // Then: the rest of the pending rows and the recovered stale one are retired, at most 32 in this pass
            List<Long> retired = env.expiredIds();
            assertEquals(32 + 32, retired.size());
            assertTrue(retired.containsAll(ids(pending, 0, 63)), "every pending expired row is retired");
            assertTrue(retired.contains(stale), "the recovered stale claim is retired");
            assertNothingChargedOnExpired(env);

            // And: the live claim was never taken, and the aggregate is unblocked
            assertEquals(liveBefore, env.row(live));
            assertEquals("PUBLISHED", env.row(head).get("state"));
            assertEquals("PENDING", env.row(sibling).get("state"));
            assertEquals(0, intOf(env.row(sibling), "attempt"));

            // When: a relay claims what is left, and cleanup runs
            env.deploy(env.repository, 4);
            env.awaitNotices(sibling, 1);
            env.awaitNotices(sibling2, 1);
            env.idle(2);
            await(env.maintenance.cleanup());

            // Then: the ordinary rows of the aggregate are delivered in order and nothing expired is delivered
            assertEquals(List.of("sibling-1", "sibling-2"), env.custom.order());
            assertEquals("PUBLISHED", env.row(sibling).get("state"));
            assertEquals("PUBLISHED", env.row(sibling2).get("state"));

            // And: cleanup still removes the old published row and nothing that is not due
            assertFalse(env.fixture.outboxExists(oldPublished), "cleanup removes the old published row");
            assertTrue(env.fixture.outboxExists(head));
            assertTrue(env.fixture.outboxExists(live));
        }
    }

    @Test
    @DisplayName(
            "a sweep retires the earliest expiring rows first, whatever their id order, and leaves rows another transaction holds")
    void sweepInExpiryOrder() throws Exception {
        try (Env env = new Env(false)) {
            // Given: 40 expired rows whose expiry order is the reverse of their id order
            List<Long> byId = new ArrayList<>();
            for (int k = 0; k < 40; k++) {
                byId.add(env.row("reverse-" + k)
                        .type(ORDERS)
                        .expiresIn(-100_000 + 10L * (39 - k))
                        .insert());
            }
            List<Long> byExpiry = new ArrayList<>(byId);
            Collections.reverse(byExpiry);

            // And: another transaction holds the two rows that expire first
            try (Connection holder = env.fixture.begin()) {
                env.fixture.exec(
                        holder,
                        "SELECT id FROM outbox WHERE id IN (?, ?) FOR UPDATE",
                        byExpiry.get(0),
                        byExpiry.get(1));

                // When: a pass retires at most one batch
                int retired = await(env.repository.sweepExpired(32));
                holder.rollback();

                // Then: it retired the 32 earliest expiring rows it could take, skipping the two that were held
                assertEquals(32, retired);
                List<Long> expected = new ArrayList<>(byExpiry.subList(2, 34));
                Collections.sort(expected);
                assertEquals(expected, env.expiredIds());
                assertNothingChargedOnExpired(env);
            }

            // When: the next pass runs
            assertEquals(8, await(env.repository.sweepExpired(32)));

            // Then: the rows that were held and the rest are retired, and no row expired twice
            assertEquals(byId, env.expiredIds());
        }
    }

    @Test
    @DisplayName("a row's target is reached only after the gate permits it; a failed gate reaches no handler")
    void prepareOnlyAfterPermit() throws Exception {
        try (Env env = new Env(true)) {
            // Given: an expired row, a reply row whose wait is closed, and a reply row with three attempts whose
            // consumer fails
            long expired = env.row("expired").type(ORDERS).expiresIn(-5).insert();
            RowSpec closedSpec = env.row("closed").type(DestinationType.SERVICE).reply();
            long closed = closedSpec.insert();
            env.consumer.mode(closedSpec.handle(), Env.Wait.CLOSED);
            RowSpec failingSpec =
                    env.row("failing").type(DestinationType.SERVICE).reply().maxAttempts(3);
            long failing = failingSpec.insert();
            env.consumer.mode(failingSpec.handle(), Env.Wait.THROWS);

            // When: a relay claims them
            env.deploy(env.repository, 3);
            env.awaitNotices(expired, 1);
            env.awaitNotices(closed, 1);
            env.awaitNotices(failing, 1);
            env.idle(2);

            // Then: no row reached a handler, so nothing was resolved, decoded or sent for any of them
            assertEquals(0, env.custom.calls("expired").size(), "an expired row must not reach the handler");
            assertEquals(0, env.service.calls("closed").size(), "a closed wait must not reach the handler");
            assertEquals(0, env.service.calls("failing").size(), "a failed gate must not reach the handler");
            assertEquals(0, env.service.sends());

            // And: the expired and the closed row skip without a charge
            assertSkipped(env.row(expired), "EXPIRED");
            assertSkipped(env.row(closed), "CLOSED");

            // And: the failed gate at attempt 0 of 3 charges one retryable attempt and reports no outcome
            Map<String, Object> charged = env.row(failing);
            assertEquals("PENDING", charged.get("state"));
            assertEquals(1, intOf(charged, "attempt"));
            assertEquals(3, intOf(charged, "max_attempts"));
            assertEquals(GATE_FAILURE, charged.get("last_error"));
            assertEquals(List.of(), env.consumer.outcomes());
            assertNotice(
                    env.events.of(failing).get(0),
                    OutboxPublishOutcome.RETRYABLE_FAILURE,
                    OutboxEntryDisposition.RETRY_SCHEDULED,
                    true,
                    null);
        }
    }

    @Test
    @DisplayName(
            "a closed wait settles as a skip with its reason, and a skip that is lost or fails is reported as such")
    void skipClosedWait() throws Exception {
        try (Env env = new Env(true)) {
            // Given: three reply rows whose wait is closed, a store whose skip of the second changes no row and
            // whose skip of the third fails
            long recorded = 0;
            long lost = 0;
            long failed = 0;
            for (String label : List.of("recorded", "lost", "failed")) {
                RowSpec spec = env.row(label).type(DestinationType.SERVICE).reply();
                long id = spec.insert();
                env.consumer.mode(spec.handle(), Env.Wait.CLOSED);
                switch (label) {
                    case "recorded" -> recorded = id;
                    case "lost" -> lost = id;
                    default -> failed = id;
                }
            }
            long lostId = lost;
            long failedId = failed;
            // And: a fourth reply row whose wait is closed and whose expiry has also passed
            RowSpec both = env.row("both").type(DestinationType.SERVICE).reply().expiresIn(-5);
            long bothId = both.insert();
            env.consumer.mode(both.handle(), Env.Wait.CLOSED);
            OutboxRepository store = env.decorated();
            doAnswer(call -> {
                        long id = call.getArgument(0);
                        if (id == lostId) {
                            return Future.succeededFuture(false);
                        }
                        if (id == failedId) {
                            return Future.failedFuture(new IllegalStateException("skip write failed"));
                        }
                        UUID token = call.getArgument(2);
                        SkipReason reason = call.getArgument(3);
                        return env.repository.markSkipped(id, call.getArgument(1), token, reason);
                    })
                    .when(store)
                    .markSkipped(anyLong(), anyString(), any(), any(SkipReason.class));

            // When: a relay claims them
            env.deploy(store, 3);
            env.awaitNotices(recorded, 1);
            env.awaitNotices(failed, 1);
            env.awaitNotices(bothId, 1);
            env.idle(3);

            // Then: a closed wait outranks an expired row: the reason is CLOSED, not EXPIRED, and nothing is sent
            assertSkipped(env.row(bothId), "CLOSED");
            assertEquals(1, env.events.of(bothId).size());
            assertNotice(
                    env.events.of(bothId).get(0),
                    OutboxPublishOutcome.SUCCESS,
                    OutboxEntryDisposition.PUBLISHED,
                    true,
                    SkipReason.CLOSED);
            assertEquals(0, env.service.calls("both").size());

            // And: the confirmed skip is published with its reason and no charge, and notified once
            assertSkipped(env.row(recorded), "CLOSED");
            assertEquals(1, env.events.of(recorded).size());
            assertNotice(
                    env.events.of(recorded).get(0),
                    OutboxPublishOutcome.SUCCESS,
                    OutboxEntryDisposition.PUBLISHED,
                    true,
                    SkipReason.CLOSED);

            // And: a skip that updates no row notifies nobody and writes nothing
            assertEquals(List.of(), env.events.of(lost), "a lost skip must not notify an observer");
            assertEquals("PROCESSING", env.row(lost).get("state"));

            // And: a skip whose write fails is notified once as not recorded, with its reason, and leaves the row
            // claimed for lease recovery
            assertEquals(1, env.events.of(failed).size());
            assertNotice(
                    env.events.of(failed).get(0),
                    OutboxPublishOutcome.SUCCESS,
                    OutboxEntryDisposition.PUBLISHED,
                    false,
                    SkipReason.CLOSED);
            Map<String, Object> unsettled = env.row(failed);
            assertEquals("PROCESSING", unsettled.get("state"));
            assertEquals(0, intOf(unsettled, "attempt"));
        }

        // And: a claim stolen while the wait is asked about is left alone, and a skip whose notice cannot be built
        // is still written and tells nobody
        assertStolenClaimIsLeftAlone();
        assertSkipWithoutNotice();
    }

    @Test
    @DisplayName("a broken handler is charged one retryable attempt as today, gated or not, and the relay carries on")
    void chargeBrokenHandler() throws Exception {
        try (Env env = new Env(true)) {
            // Given: for each way a handler can break, an ordinary row and a row with an expiry, followed by a
            // healthy sibling; a relay that claims three at a time
            Map<String, Long> ids = new java.util.LinkedHashMap<>();
            for (String variant : List.of("throws", "no-future", "fails", "no-value")) {
                for (String kind : List.of("ordinary", "gated")) {
                    String label = kind + "-" + variant;
                    RowSpec spec = env.row(label).type(ORDERS);
                    ids.put(label, (kind.equals("gated") ? spec.expiresIn(3600) : spec).insert());
                    env.custom.script(label, brokenStep(variant));
                }
            }
            long sibling = env.row("sibling").type(ORDERS).insert();

            // When: the relay works through them, and a later row arrives after the failures were settled
            env.deploy(env.repository, 3);
            ids.values().forEach(id -> env.awaitNotices(id, 1));
            env.awaitNotices(sibling, 1);
            long late = env.row("late").type(ORDERS).insert();
            env.awaitNotices(late, 1);
            env.idle(2);

            // Then: each broken call is one retryable attempt with ordinary backoff, and the gate adds nothing to it
            for (String variant : List.of("throws", "no-future", "fails", "no-value")) {
                Map<String, Object> ordinary = env.row(ids.get("ordinary-" + variant));
                Map<String, Object> gated = env.row(ids.get("gated-" + variant));
                for (Map<String, Object> row : List.of(ordinary, gated)) {
                    assertEquals("PENDING", row.get("state"), variant);
                    assertEquals(1, intOf(row, "attempt"), variant);
                    assertNotNull(row.get("last_error"), variant);
                    assertNotEquals(GATE_FAILURE, row.get("last_error"), variant);
                    assertClaimCleared(row);
                }
                assertEquals(ordinary.get("last_error"), gated.get("last_error"), variant);
                assertEquals(ordinary.get("error_type"), gated.get("error_type"), variant);
            }
            for (Map.Entry<String, Long> entry : ids.entrySet()) {
                String label = entry.getKey();
                assertEquals(1, env.custom.calls(label).size(), label + " is attempted once");
                assertTrue(env.secondsUntil("available_at", entry.getValue()) > BACKOFF_SECONDS / 2, label);
                assertEquals(1, env.events.of(entry.getValue()).size(), label);
                assertNotice(
                        env.events.of(entry.getValue()).get(0),
                        OutboxPublishOutcome.RETRYABLE_FAILURE,
                        OutboxEntryDisposition.RETRY_SCHEDULED,
                        true,
                        null);
            }

            // And: the siblings behind the failures are delivered, and no slot was leaked or released twice
            for (long id : List.of(sibling, late)) {
                assertEquals("PUBLISHED", env.row(id).get("state"));
                assertNull(env.row(id).get("skip_reason"));
                assertNotice(
                        env.events.of(id).get(0),
                        OutboxPublishOutcome.SUCCESS,
                        OutboxEntryDisposition.PUBLISHED,
                        true,
                        null);
            }
            assertTrue(env.events.largestBatch.get() <= 3, "the relay never claims more than its free slots");
            assertTrue(env.custom.maxActive.get() <= 3);
        }
        failTheSettlement();
    }

    @Test
    @DisplayName("a custom destination with a scoped handler and an ordinary service row are delivered as today")
    void gateCustomDestination() throws Exception {
        try (Env env = new Env(true, ClaimScope.destinations(() -> Set.of("orders.east")))) {
            // Given: custom rows with an expiry, inside and outside the handler's scope, and an ordinary service
            // row with neither expiry nor reply handle
            long east = env.row("east")
                    .type(ORDERS)
                    .destination("orders.east")
                    .expiresIn(3600)
                    .insert();
            long west = env.row("west")
                    .type(ORDERS)
                    .destination("orders.west")
                    .expiresIn(3600)
                    .insert();
            long control = env.row("control").type(DestinationType.SERVICE).insert();

            // When: a relay claims what it can serve
            env.deploy(env.repository, 4);
            env.awaitNotices(east, 1);
            env.awaitNotices(control, 1);
            env.idle(3);

            // Then: the custom row is delivered by its handler as an ordinary row, with its expiry kept
            assertEquals(1, env.custom.calls("east").size());
            assertEquals("orders.east", env.custom.calls("east").get(0).destination());
            Map<String, Object> delivered = env.row(east);
            assertEquals("PUBLISHED", delivered.get("state"));
            assertNull(delivered.get("skip_reason"));
            assertEquals(0, intOf(delivered, "attempt"));
            assertNotice(
                    env.events.of(east).get(0),
                    OutboxPublishOutcome.SUCCESS,
                    OutboxEntryDisposition.PUBLISHED,
                    true,
                    null);

            // And: the row outside the scope is left alone
            assertEquals(0, env.custom.calls("west").size());
            assertEquals("PENDING", env.row(west).get("state"));
            assertEquals(List.of(), env.events.of(west));

            // And: the ordinary service row takes its own handler as today
            assertEquals(1, env.service.sends());
            assertEquals("PUBLISHED", env.row(control).get("state"));
            assertNull(env.row(control).get("skip_reason"));
            assertNotice(
                    env.events.of(control).get(0),
                    OutboxPublishOutcome.SUCCESS,
                    OutboxEntryDisposition.PUBLISHED,
                    true,
                    null);
        }
    }

    @Test
    @DisplayName("a reply row with no consumer bound is deferred unsent, and so is a row with no registered handler")
    void holdReplyRowWithoutConsumer() throws Exception {
        try (Env env = new Env(false)) {
            // Given: no outcome consumer, a reply row, a reply row with an expiry ahead, and a row whose type has
            // no handler on this relay
            long reply = env.row("reply").type(DestinationType.SERVICE).reply().insert();
            long bounded = env.row("bounded")
                    .type(DestinationType.SERVICE)
                    .reply()
                    .expiresIn(3600)
                    .insert();
            long unhandled = env.row("unhandled").type(UNHANDLED).insert();

            // When: a relay claims them
            env.deploy(env.repository, 3, Set.of(UNHANDLED));
            for (long id : List.of(reply, bounded, unhandled)) {
                env.awaitNotices(id, 1);
            }
            env.idle(2);

            // Then: nothing was sent
            assertEquals(0, env.service.sends(), "a reply row without a consumer must not be sent");

            // And: each row is deferred with today's backoff, charged nothing and told to observers once
            for (long id : List.of(reply, bounded, unhandled)) {
                Map<String, Object> row = env.row(id);
                assertEquals("PENDING", row.get("state"), "row " + id);
                assertEquals(0, intOf(row, "attempt"), "row " + id);
                assertNull(row.get("last_error"), "row " + id);
                assertNull(row.get("skip_reason"), "row " + id);
                assertClaimCleared(row);
                long wait = env.secondsUntil("available_at", id);
                assertTrue(wait > 30 && wait <= 61, "deferred for about a minute, was " + wait + "s");
                assertEquals(1, env.events.of(id).size(), "row " + id);
                Notice notice = env.events.of(id).get(0);
                assertNotice(notice, OutboxPublishOutcome.UNRESOLVABLE, OutboxEntryDisposition.DEFERRED, true, null);
                assertEquals(0, notice.event().attempt());
                assertNotNull(notice.event().nextAttemptAt());
            }
        }
    }

    // --- Scenario helpers ---

    /** A settlement that fails leaves the row claimed for lease recovery and frees its slot. */
    private static void failTheSettlement() throws Exception {
        try (Env env = new Env(true)) {
            // Given: an ordinary and a gated row whose handler breaks and whose retry cannot be written, and a
            // healthy sibling behind them, with capacity one
            long ordinary = env.row("ordinary-x").type(ORDERS).insert();
            long gated = env.row("gated-x").type(ORDERS).expiresIn(3600).insert();
            env.custom.script("ordinary-x", brokenStep("throws"));
            env.custom.script("gated-x", brokenStep("fails"));
            long sibling = env.row("sibling-x").type(ORDERS).insert();
            OutboxRepository store = env.decorated();
            doAnswer(call -> {
                        long id = call.getArgument(0);
                        if (id == ordinary || id == gated) {
                            return Future.failedFuture(new IOException("settlement unavailable"));
                        }
                        return env.repository.markRetry(
                                id,
                                call.getArgument(1),
                                call.getArgument(2),
                                call.getArgument(3),
                                call.getArgument(4),
                                call.getArgument(5),
                                call.getArgument(6));
                    })
                    .when(store)
                    .markRetry(anyLong(), anyString(), any(), anyInt(), any(), any(), any());

            // When: the relay works through them
            String deployment = env.deploy(store, 1);
            env.awaitNotices(ordinary, 1);
            env.awaitNotices(gated, 1);
            env.awaitNotices(sibling, 1);

            // Then: each failed settlement was told to observers as not recorded, without a skip reason
            for (long id : List.of(ordinary, gated)) {
                assertNotice(
                        env.events.of(id).get(0),
                        OutboxPublishOutcome.RETRYABLE_FAILURE,
                        OutboxEntryDisposition.RETRY_SCHEDULED,
                        false,
                        null);
                assertEquals("PROCESSING", env.row(id).get("state"));
                assertEquals(0, intOf(env.row(id), "attempt"));
            }

            // And: the slot was freed, so the sibling behind them was delivered
            assertEquals("PUBLISHED", env.row(sibling).get("state"));

            // When: the relay stops and lease recovery runs
            await(env.vertx.undeploy(deployment));
            env.ageClaim(ordinary);
            env.ageClaim(gated);
            await(env.repository.reclaimStale(Duration.ofMinutes(30)));

            // Then: both rows are pending again and nothing was charged
            for (long id : List.of(ordinary, gated)) {
                Map<String, Object> row = env.row(id);
                assertEquals("PENDING", row.get("state"));
                assertEquals(0, intOf(row, "attempt"));
                assertClaimCleared(row);
            }
        }
    }

    /** A claim that is stolen while the gate waits is not written to, reported, or sent, and frees its slot. */
    private static void assertStolenClaimIsLeftAlone() throws Exception {
        try (Env env = new Env(true)) {
            // Given: a reply row whose wait answer is held, with an ordinary row behind it and capacity one
            RowSpec spec = env.row("stolen").type(DestinationType.SERVICE).reply();
            long stolen = spec.insert();
            Promise<Boolean> answer = env.consumer.hold(spec.handle());
            long later = env.row("later").type(ORDERS).insert();
            env.deploy(env.repository, 1);
            env.until("the wait to be asked about", () -> env.consumer.asked(spec.handle()));

            // When: another node takes the claim over while the gate waits, and the wait then answers open
            UUID foreign = UUID.randomUUID();
            env.fixture.exec("UPDATE outbox SET claim_token = ? WHERE id = ?", foreign, stolen);
            assertEquals(0, env.custom.calls("later").size(), "the slot is held while the gate waits");
            answer.complete(true);

            // Then: the slot is freed, so the row behind it is delivered
            env.until(
                    "the later row to be delivered",
                    () -> env.custom.calls("later").size() == 1);
            env.awaitNotices(later, 1);

            // And: the stolen row was neither sent nor written to: it keeps the foreign token and its state
            assertEquals(0, env.service.calls("stolen").size());
            Map<String, Object> row = env.row(stolen);
            assertEquals("PROCESSING", row.get("state"));
            assertEquals(foreign.toString(), String.valueOf(row.get("claim_token")));
            assertEquals(NODE, row.get("claimed_by"));
            assertEquals(0, intOf(row, "attempt"));
            assertNull(row.get("last_error"));
            assertNull(row.get("error_type"));
            assertNull(row.get("skip_reason"));
            assertNull(row.get("published_at"));

            // And: nobody was told about it
            assertEquals(List.of(), env.events.of(stolen));
            assertEquals(List.of(), env.consumer.outcomes());
        }
    }

    /** A skip is written even when the envelope of its observer notice cannot be built, and then notifies nobody. */
    private static void assertSkipWithoutNotice() throws Exception {
        try (Env env = new Env(true)) {
            // Given: an expired row whose record can no longer give its metadata once the skip has been written
            long expired = env.row("expired-n").type(ORDERS).expiresIn(-5).insert();
            long sibling = env.row("sibling-n").type(ORDERS).insert();
            AtomicBoolean skipWritten = new AtomicBoolean();
            AtomicInteger refused = new AtomicInteger();
            OutboxRepository store = env.decorated();
            doAnswer(call -> {
                        Future<List<OutboxRecord>> claimed = env.repository.claimBatch(
                                call.getArgument(0), call.getArgument(1), call.getArgument(2));
                        return claimed.map(records -> records.stream()
                                .map(record ->
                                        record.id() == expired ? unbuildable(record, skipWritten, refused) : record)
                                .toList());
                    })
                    .when(store)
                    .claimBatch(anyInt(), anyString(), any());
            doAnswer(call -> env.repository
                            .markSkipped(
                                    call.getArgument(0),
                                    call.getArgument(1),
                                    call.getArgument(2),
                                    call.<SkipReason>getArgument(3))
                            .onSuccess(written -> skipWritten.set(true)))
                    .when(store)
                    .markSkipped(anyLong(), anyString(), any(), any(SkipReason.class));

            // When: a relay claims it
            env.deploy(store, 4);
            env.awaitNotices(sibling, 1);
            env.until("the skip to be written", () -> "PUBLISHED"
                    .equals(env.row(expired).get("state")));
            env.idle(3);

            // Then: the skip is written with its reason and no charge
            assertSkipped(env.row(expired), "EXPIRED");

            // And: the notice was tried and could not be built, so nobody was notified and the handler was not called
            assertTrue(refused.get() > 0, "the notice envelope was attempted");
            assertEquals(List.of(), env.events.of(expired));
            assertEquals(0, env.custom.calls("expired-n").size());
        }
    }

    /** A copy of the record that answers like it until the skip is written, then cannot give its metadata. */
    private static OutboxRecord unbuildable(OutboxRecord record, AtomicBoolean skipWritten, AtomicInteger refused) {
        OutboxRecord copy = mock(OutboxRecord.class, AdditionalAnswers.delegatesTo(record));
        doAnswer(call -> {
                    if (skipWritten.get()) {
                        refused.incrementAndGet();
                        throw new IllegalStateException("metadata unreadable");
                    }
                    return record.metadata();
                })
                .when(copy)
                .metadata();
        return copy;
    }

    /** The claim check separates a current claim, an expired one and a lost one, whatever else is true of the row. */
    private static void assertClaimStatuses() throws Exception {
        try (Env env = new Env(true)) {
            // Given: rows claimed by another node, whose claim the test knows
            long fresh =
                    env.row("fresh").type(ORDERS).expiresIn(3600).claimedNow().insert();
            long open = env.row("no-expiry").type(ORDERS).claimedNow().insert();
            long expired =
                    env.row("expired-c").type(ORDERS).expiresIn(-5).claimedNow().insert();
            long expiredElsewhere = env.row("expired-other")
                    .type(ORDERS)
                    .expiresIn(-5)
                    .claimedNow()
                    .insert();
            long settled =
                    env.row("settled").type(ORDERS).expiresIn(3600).claimedNow().insert();
            env.fixture.exec("UPDATE outbox SET state = 'PENDING' WHERE id = ?", settled);

            // Then: a current claim of an unexpired row, or of a row with no expiry, is current
            assertEquals(ClaimStatus.CURRENT, check(env, fresh, "live-node", tokenOf(env, fresh)));
            assertEquals(ClaimStatus.CURRENT, check(env, open, "live-node", tokenOf(env, open)));

            // And: an owned claim of an expired row is expired
            assertEquals(ClaimStatus.EXPIRED, check(env, expired, "live-node", tokenOf(env, expired)));

            // And: a wrong owner or a wrong token is lost, even when the row is expired
            assertEquals(ClaimStatus.LOST, check(env, fresh, "other-node", tokenOf(env, fresh)));
            assertEquals(ClaimStatus.LOST, check(env, fresh, "live-node", UUID.randomUUID()));
            assertEquals(ClaimStatus.LOST, check(env, expiredElsewhere, "other-node", tokenOf(env, expiredElsewhere)));
            assertEquals(ClaimStatus.LOST, check(env, expired, "live-node", UUID.randomUUID()));

            // And: a row that is not processing is lost, though owner and token still match
            assertEquals(ClaimStatus.LOST, check(env, settled, "live-node", tokenOf(env, settled)));

            // And: a missing row is lost
            assertEquals(ClaimStatus.LOST, check(env, 987_654_321L, "live-node", UUID.randomUUID()));
        }
    }

    private static ClaimStatus check(Env env, long id, String owner, UUID token) throws Exception {
        return await(env.repository.checkClaim(id, owner, token));
    }

    private static UUID tokenOf(Env env, long id) throws Exception {
        return UUID.fromString(String.valueOf(env.row(id).get("claim_token")));
    }

    private static Step<OutboxPublishResult> brokenStep(String variant) {
        return switch (variant) {
            case "throws" ->
                () -> {
                    throw new IllegalStateException("handler failed");
                };
            case "no-future" -> () -> null;
            case "fails" -> () -> Future.failedFuture(new IOException("handler failed"));
            default -> () -> Future.succeededFuture(null);
        };
    }

    private static List<Long> ids(List<Long> all, int from, int to) {
        return new ArrayList<>(all.subList(from, to));
    }

    private static void assertNothingChargedOnExpired(Env env) throws Exception {
        assertEquals(
                0,
                env.fixture.longValue(
                        "SELECT count(*) FROM outbox WHERE skip_reason = 'EXPIRED' AND (attempt <> 0 OR last_error IS NOT NULL"
                                + " OR error_type IS NOT NULL OR claim_token IS NOT NULL OR state <> 'PUBLISHED')"),
                "an expired row is neither charged nor marked as failed");
    }

    private static void assertSkipped(Map<String, Object> row, String reason) {
        assertEquals("PUBLISHED", row.get("state"));
        assertEquals(reason, row.get("skip_reason"));
        assertEquals(0, intOf(row, "attempt"), "a skip charges no attempt");
        assertNotNull(row.get("published_at"));
        assertNull(row.get("last_error"));
        assertNull(row.get("error_type"));
        assertNull(row.get("claim_token"));
    }

    private static void assertClaimCleared(Map<String, Object> row) {
        assertNull(row.get("claimed_by"));
        assertNull(row.get("claimed_at"));
        assertNull(row.get("claim_token"));
    }

    private static void assertNotice(
            Notice notice,
            OutboxPublishOutcome outcome,
            OutboxEntryDisposition disposition,
            boolean recorded,
            SkipReason reason) {
        OutboxPublishCompletedEvent event = notice.event();
        assertEquals(outcome, event.outcome());
        assertEquals(disposition, event.disposition());
        assertEquals(recorded, event.dispositionRecorded());
        assertEquals(reason, event.skipReason());
    }

    private static void assertNoSecret(String where, String text) {
        for (String secret : SECRETS) {
            assertFalse(text.contains(secret), where + " must not contain " + secret + ": " + text);
        }
    }

    /** Every column that can carry a failure, that is, every one except the delivery document the handle lives in. */
    private static String diagnosticColumns(Map<String, Object> row) {
        StringBuilder text = new StringBuilder();
        row.forEach((column, value) -> {
            if (!column.equals("metadata") && !column.equals("payload") && !column.equals("headers")) {
                text.append(column).append('=').append(value).append(' ');
            }
        });
        return text.toString();
    }

    private static int intOf(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).intValue();
    }

    // --- Rig ---

    /** One answer of a scripted handler; it may return no future, throw, or return a future. */
    @FunctionalInterface
    private interface Step<R> {
        Future<R> run();
    }

    @FunctionalInterface
    private interface Condition {
        boolean test() throws Exception;
    }

    /** What an observer was told about one entry, and the row as it read when the notice arrived. */
    private record Notice(
            OutboxPublishCompletedEvent event, OutboxEnvelope envelope, Map<String, Object> rowAtNotice) {}

    /** The handler of a custom destination type: records every call by aggregate id and answers from a script. */
    private static final class CustomHandler implements OutboxDestinationHandler {
        private final ClaimScope scope;
        private final Map<String, List<OutboxEnvelope>> calls = new ConcurrentHashMap<>();
        private final Map<String, Queue<Step<OutboxPublishResult>>> script = new ConcurrentHashMap<>();
        private final List<String> order = new CopyOnWriteArrayList<>();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();

        CustomHandler(ClaimScope scope) {
            this.scope = scope;
        }

        void script(String label, Step<OutboxPublishResult> step) {
            script.put(label, new ArrayDeque<>(List.of(step)));
        }

        List<OutboxEnvelope> calls(String label) {
            return calls.getOrDefault(label, List.of());
        }

        List<String> order() {
            return List.copyOf(order);
        }

        @Override
        public DestinationType destinationType() {
            return ORDERS;
        }

        @Override
        public ClaimScope claimScope() {
            return scope;
        }

        @Override
        public Future<OutboxPublishResult> publish(OutboxEnvelope envelope) {
            String label = envelope.eventType();
            calls.computeIfAbsent(label, key -> new CopyOnWriteArrayList<>()).add(envelope);
            order.add(label);
            int open = active.incrementAndGet();
            maxActive.accumulateAndGet(open, Math::max);
            Future<OutboxPublishResult> result = null;
            try {
                Queue<Step<OutboxPublishResult>> queue = script.get(label);
                Step<OutboxPublishResult> step = queue == null ? null : queue.poll();
                result = step == null ? Future.succeededFuture(OutboxPublishResult.success()) : step.run();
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

    /**
     * Stands in for the service handler: it reproduces the wait check of its reply branch exactly. With no consumer
     * bound it is unresolvable; otherwise it asks the consumer whether the wait is open, sends when it is, succeeds
     * without sending when it is not, and turns a failed or thrown check into a retryable failure that carries the
     * cause message. A row with no reply handle is sent. It records every call and every send.
     */
    private static final class ReplyHandler implements OutboxDestinationHandler {
        private final Optional<OutboxOutcomeConsumer> consumer;
        private final Map<String, List<OutboxEnvelope>> calls = new ConcurrentHashMap<>();
        private final AtomicInteger sends = new AtomicInteger();

        ReplyHandler(Optional<OutboxOutcomeConsumer> consumer) {
            this.consumer = consumer;
        }

        List<OutboxEnvelope> calls(String label) {
            return calls.getOrDefault(label, List.of());
        }

        int sends() {
            return sends.get();
        }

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
            calls.computeIfAbsent(envelope.eventType(), key -> new CopyOnWriteArrayList<>())
                    .add(envelope);
            String handle = envelope.metadata()
                    .delivery()
                    .reply()
                    .map(OutboxReplyControl::handle)
                    .orElse(null);
            if (handle == null) {
                return deliver();
            }
            if (consumer.isEmpty()) {
                return Future.succeededFuture(OutboxPublishResult.unresolvable(NO_CONSUMER));
            }
            try {
                return consumer.orElseThrow()
                        .awaits(handle)
                        .compose(open -> open ? deliver() : Future.succeededFuture(OutboxPublishResult.success()))
                        .recover(e -> Future.succeededFuture(OutboxPublishResult.retryable(e.getMessage(), e)));
            } catch (RuntimeException e) {
                return Future.succeededFuture(OutboxPublishResult.retryable(e.getMessage(), e));
            }
        }

        private Future<OutboxPublishResult> deliver() {
            sends.incrementAndGet();
            return Future.succeededFuture(OutboxPublishResult.success());
        }
    }

    /** Answers {@code awaits} for each reply handle from a mode the test sets; open unless told otherwise. */
    private static final class Consumer implements OutboxOutcomeConsumer {
        private final Map<String, Env.Wait> modes = new ConcurrentHashMap<>();
        private final Map<String, Promise<Boolean>> held = new ConcurrentHashMap<>();
        private final Set<String> asked = ConcurrentHashMap.newKeySet();
        private final List<OutboxOutcome> outcomes = new CopyOnWriteArrayList<>();

        void mode(String handle, Env.Wait mode) {
            modes.put(handle, mode);
        }

        /** Holds the answer for a handle on a promise the scenario completes when it chooses. */
        Promise<Boolean> hold(String handle) {
            Promise<Boolean> promise = Promise.promise();
            held.put(handle, promise);
            modes.put(handle, Env.Wait.HELD);
            return promise;
        }

        /** Whether the relay has asked about the handle. */
        boolean asked(String handle) {
            return asked.contains(handle);
        }

        List<OutboxOutcome> outcomes() {
            return List.copyOf(outcomes);
        }

        @Override
        public Future<Boolean> awaits(String handle) {
            asked.add(handle);
            return switch (modes.getOrDefault(handle, Env.Wait.OPEN)) {
                case OPEN -> Future.succeededFuture(true);
                case CLOSED -> Future.succeededFuture(false);
                case THROWS -> throw new IllegalStateException("callback m3ss4ge for " + handle);
                case NULL_FUTURE -> null;
                case FAILS -> Future.failedFuture(new IOException("callback m3ss4ge for " + handle));
                case NULL_VALUE -> Future.succeededFuture(null);
                case HELD -> held.get(handle).future();
            };
        }

        @Override
        public Future<Void> onOutcome(OutboxOutcome outcome) {
            outcomes.add(outcome);
            return Future.succeededFuture();
        }
    }

    /** Keeps what the observer was told, by entry, and counts the claim cycles. */
    private static final class Events implements OutboxPublishObserver {
        private final OutboxFixture fixture;
        private final Map<Long, List<Notice>> byEntry = new ConcurrentHashMap<>();
        final AtomicInteger claims = new AtomicInteger();
        final AtomicInteger largestBatch = new AtomicInteger();

        Events(OutboxFixture fixture) {
            this.fixture = fixture;
        }

        @Override
        public void onPublishCompleted(OutboxPublishCompletedEvent event, OutboxEnvelope envelope) {
            Map<String, Object> row = null;
            try {
                row = fixture.outboxRow(envelope.entryId());
            } catch (Exception ignored) {
                // The notice is kept without the row; the scenario that needs it fails on the missing row.
            }
            byEntry.computeIfAbsent(envelope.entryId(), key -> new CopyOnWriteArrayList<>())
                    .add(new Notice(event, envelope, row == null ? Map.of() : row));
        }

        @Override
        public void onClaimCompleted(Duration duration, int claimed) {
            largestBatch.accumulateAndGet(claimed, Math::max);
            claims.incrementAndGet();
        }

        List<Notice> of(long entryId) {
            return byEntry.getOrDefault(entryId, List.of());
        }
    }

    /** One scenario's resources: a Vert.x instance, a fixture with its own pool, the real repository and relays. */
    private static final class Env implements AutoCloseable {

        /** How the consumer answers for one reply handle. */
        enum Wait {
            OPEN,
            CLOSED,
            THROWS,
            NULL_FUTURE,
            FAILS,
            NULL_VALUE,
            HELD
        }

        final Vertx vertx = Vertx.vertx();
        final OutboxFixture fixture;
        final PgInboxOutboxRepository repository;
        final OutboxMaintenanceService maintenance;
        final Consumer consumer = new Consumer();
        final CustomHandler custom;
        final ReplyHandler service;
        final Events events;
        private final boolean consumerBound;
        private final List<String> deployments = new ArrayList<>();
        private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
        private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);

        Env(boolean consumerBound) throws Exception {
            this(consumerBound, ClaimScope.all());
        }

        Env(boolean consumerBound, ClaimScope customScope) throws Exception {
            this.consumerBound = consumerBound;
            fixture = new OutboxFixture(db, vertx);
            fixture.reset();
            repository = new PgInboxOutboxRepository(fixture.pool(), new PgDbExceptionMapper(), DbSchemas.empty());
            maintenance = new OutboxMaintenanceService(
                    repository,
                    repository,
                    OutboxRelayConfig.builder()
                            .batchSize(32)
                            .leaseTimeoutMs(600_000L)
                            .build(),
                    InboxOutboxCleanupConfig.builder().build());
            custom = new CustomHandler(customScope);
            service = new ReplyHandler(consumerBound ? Optional.of(consumer) : Optional.empty());
            events = new Events(fixture);
            logs.start();
            root.addAppender(logs);
        }

        // --- Writing ---

        RowSpec row(String label) {
            return new RowSpec(this, label);
        }

        /** A decorator of the real repository, for a scenario to fail one call of. */
        OutboxRepository decorated() {
            return mock(OutboxRepository.class, AdditionalAnswers.delegatesTo(repository));
        }

        // --- Relays ---

        String deploy(OutboxRepository store, int batchSize) throws Exception {
            return deploy(store, batchSize, Set.of());
        }

        /** Deploys a polling relay over the store that serves both handlers and also claims {@code extraTypes}. */
        String deploy(OutboxRepository store, int batchSize, Set<DestinationType> extraTypes) throws Exception {
            Map<DestinationType, OutboxDestinationHandler> map = OutboxRelay.buildHandlerMap(Set.of(custom, service));
            Map<DestinationType, ClaimScope> scopes =
                    new HashMap<>(OutboxRelay.deriveCapabilities(map).byType());
            extraTypes.forEach(type -> scopes.put(type, ClaimScope.all()));
            OutboxRelayConfig config = OutboxRelayConfig.builder()
                    .pollingIntervalMs(20L)
                    .batchSize(batchSize)
                    .strategy(RelayStrategy.POLLING)
                    .maxAttempts(5)
                    .backoffBaseDelayMs(BACKOFF_SECONDS * 1000)
                    .backoffMaxDelayMs(BACKOFF_SECONDS * 1000)
                    .build();
            OutboxRelay relay = new OutboxRelay(
                    config,
                    store,
                    map,
                    new RelayCapabilities(scopes),
                    fixture.connectOptions(),
                    NODE,
                    List.of(events),
                    consumerBound ? Optional.of(consumer) : Optional.empty());
            String deployment = await(vertx.deployVerticle(relay));
            deployments.add(deployment);
            return deployment;
        }

        // --- Time and reading ---

        /** Makes the lease of a claimed row old enough for lease recovery. */
        void ageClaim(long id) throws Exception {
            fixture.exec(
                    "UPDATE outbox SET claimed_at = claimed_at - (? * interval '1 millisecond') WHERE id = ?",
                    LEASE_MS * 30,
                    id);
        }

        Map<String, Object> row(long id) throws Exception {
            return fixture.outboxRow(id);
        }

        /** Whole seconds from the database clock to a timestamp column of a row; negative when it lies behind. */
        long secondsUntil(String column, long id) throws Exception {
            return fixture.longValue(
                    "SELECT floor(extract(epoch FROM (" + column + " - clock_timestamp())))::bigint FROM outbox"
                            + " WHERE id = ?",
                    id);
        }

        /** The ids of every row settled as expired, in id order. */
        List<Long> expiredIds() throws Exception {
            List<Long> ids = new ArrayList<>();
            try (Connection connection = fixture.connect();
                    PreparedStatement statement = connection.prepareStatement(
                            "SELECT id FROM outbox WHERE skip_reason = 'EXPIRED' ORDER BY id");
                    ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ids.add(rows.getLong(1));
                }
            }
            return ids;
        }

        // --- Waiting ---

        void awaitNotices(long id, int count) {
            try {
                until(count + " notices of entry " + id, () -> events.of(id).size() >= count);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        /** Waits until the relays have completed more claims, each of which saw what is left. */
        void idle(int cycles) throws Exception {
            int target = events.claims.get() + cycles;
            until(cycles + " more claim cycles", () -> events.claims.get() >= target);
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

        /** No log line of the scenario, nor any exception it carries, holds a fragment of a handle or a message. */
        void assertNoSecretLogged() {
            for (ILoggingEvent line : List.copyOf(logs.list)) {
                assertNoSecret("log line", line.getFormattedMessage());
                for (IThrowableProxy proxy = line.getThrowableProxy(); proxy != null; proxy = proxy.getCause()) {
                    assertNoSecret("logged exception", String.valueOf(proxy.getMessage()));
                }
            }
        }

        @Override
        public void close() throws Exception {
            try {
                root.detachAppender(logs);
                logs.stop();
                for (String deployment : deployments) {
                    try {
                        await(vertx.undeploy(deployment));
                    } catch (Exception ignored) {
                        // The relay may already be undeployed by the scenario.
                    }
                }
                fixture.reset();
            } finally {
                fixture.close();
                await(vertx.close());
            }
        }
    }

    /** One row to seed: a due pending row unless the scenario says otherwise. */
    private static final class RowSpec {
        private final Env env;
        private final String label;
        private DestinationType type = DestinationType.SERVICE;
        private String destination = "orders.target";
        private String aggregate;
        private String handle;
        private Long expiresIn;
        private Long availableIn;
        private int maxAttempts = 5;
        private String claimedBy;
        private Instant claimedAt;
        private Long publishedDaysAgo;

        RowSpec(Env env, String label) {
            this.env = env;
            this.label = label;
        }

        RowSpec type(DestinationType value) {
            this.type = value;
            return this;
        }

        RowSpec destination(String value) {
            this.destination = value;
            return this;
        }

        RowSpec aggregate(String value) {
            this.aggregate = value;
            return this;
        }

        /** Gives the row a reply handle that carries the fragments a failed check must never print. */
        RowSpec reply() {
            this.handle = "hdl-" + label + "-s3cr3t:wait-" + label + "-w41t";
            return this;
        }

        String handle() {
            return handle;
        }

        /** Sets the expiry that many seconds from the database clock; negative is already behind it. */
        RowSpec expiresIn(long seconds) {
            this.expiresIn = seconds;
            return this;
        }

        RowSpec availableIn(long seconds) {
            this.availableIn = seconds;
            return this;
        }

        RowSpec maxAttempts(int value) {
            this.maxAttempts = value;
            return this;
        }

        /** A claim that is long past its lease. */
        RowSpec claimedStale() {
            this.claimedBy = "gone-node";
            this.claimedAt = Instant.now().minus(Duration.ofHours(1));
            return this;
        }

        /** A claim taken just now by another node. */
        RowSpec claimedNow() {
            this.claimedBy = "live-node";
            this.claimedAt = Instant.now();
            return this;
        }

        RowSpec publishedDaysAgo(long days) {
            this.publishedDaysAgo = days;
            return this;
        }

        long insert() throws Exception {
            OutboxFixture.Seed seed = env.fixture
                    .seed()
                    .aggregate("Order", aggregate != null ? aggregate : label)
                    .eventType(label)
                    .destinationType(type.id())
                    .destination(destination)
                    .state("PENDING")
                    .attempts(0, maxAttempts)
                    .unclaimed()
                    .scheduledNull()
                    .available(OutboxFixture.BASE)
                    .lastError(null)
                    .errorType(null);
            seed.metadata = handle == null
                    ? "{\"context\": {\"correlation\": {\"id\": \"c-1\"}}, \"delivery\": {}}"
                    : "{\"context\": {\"correlation\": {\"id\": \"c-1\"}}, \"delivery\": {\"reply\": {\"handle\": \""
                            + handle + "\", \"completesLater\": false}}}";
            if (claimedBy != null) {
                seed.state("PROCESSING").claimed(claimedAt, claimedBy);
            }
            if (publishedDaysAgo != null) {
                Instant at = Instant.now().minus(Duration.ofDays(publishedDaysAgo));
                seed.state("PUBLISHED").published(at).updated(at);
            }
            long id = seed.insert();
            if (expiresIn != null) {
                env.fixture.exec(
                        "UPDATE outbox SET expires_at = clock_timestamp() + (? * interval '1 second') WHERE id = ?",
                        expiresIn,
                        id);
            }
            if (availableIn != null) {
                env.fixture.exec(
                        "UPDATE outbox SET available_at = clock_timestamp() + (? * interval '1 second') WHERE id = ?",
                        availableIn,
                        id);
            }
            if (claimedBy != null) {
                env.fixture.exec("UPDATE outbox SET claim_token = ? WHERE id = ?", UUID.randomUUID(), id);
            }
            return id;
        }
    }
}
