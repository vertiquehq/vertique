// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.APPLIED;
import static dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.GRANTED_TENANT;
import static dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.OPERATION;
import static dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.ORIGIN_KIND;
import static dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.OTHER_TENANT;
import static dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.UNGRANTED_TENANT;

import dev.vertique.core.eventbus.Result;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.DedupRow;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.Forgery;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.LogCapture;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.Node;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.ParcelRow;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.Receipt;
import dev.vertique.workflow.postgresql.engine.ParcelDeadlineEffectGraph.Visit;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The parcel example application under a bounded call, through the real workflow executor, the real outbox relay, the
 * real service dispatch over the event bus and PostgreSQL, where the parcel and its stored outcomes live.
 *
 * <p>The parcel service is {@link ParcelTrackingTarget}; everything it runs on is {@link ParcelDeadlineEffectGraph}.
 * The proofs observe only database rows, replies and captured diagnostics. A case that cannot be set up fails the
 * test at once with its own message; every outcome of a case is a soft assertion that names the case, so that one run
 * reports every case that is wrong.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 600, unit = TimeUnit.SECONDS)
public class ParcelDeadlineEffectIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("workflow_parcel_effect_it");

    /** Long enough to admit the call and reach the target before the cutoff even on a loaded machine. */
    private static final Duration SHORT = Duration.ofSeconds(8);

    /** Long enough that the cutoff of a call never matters. */
    private static final Duration AMPLE = Duration.ofSeconds(60);

    @BeforeAll
    static void migrate() {
        ParcelFixture.migrate(db);
    }

    @BeforeEach
    void clean() throws SQLException {
        AdmissionRig.clean(db);
    }

    // --- A delayed target ---

    @Test
    void guardEffectOnEveryRetry(Vertx vertx) throws Exception {
        SoftAssertions soft = new SoftAssertions();
        Protected protectedValues = new Protected();
        try (LogCapture log = new LogCapture()) {
            try (Node node = new Node(vertx, false, db, true, true, 30_000)) {
                delayedPastExpiry(node, soft, protectedValues);
                delayedPastClosure(node, soft, protectedValues);
                retriedPastExpiry(node, soft, protectedValues);
                lockHeldAcrossExpiry(node, soft, protectedValues);
                concurrentDuplicateDelivery(node, soft, protectedValues);
            }
            AdmissionRig.reset(db);
            try (Node node = new Node(vertx, false, db, true, true, 2_000)) {
                repeatedAfterDroppedAcknowledgement(node, soft, protectedValues);
            }
            protectedValues.assertNotIn("the diagnostics of the delayed target", log.texts(), soft);
        }
        soft.assertAll();
    }

    /**
     * Permitted and authorized before the expiry, the handler waits until the database clock has passed it and only
     * then attempts its update.
     */
    private static void delayedPastExpiry(Node node, SoftAssertions soft, Protected protectedValues) {
        String reference = "delayed-past-expiry";
        node.hooks.pauseAt(reference, 1);
        Visit visit = node.begin(reference, GRANTED_TENANT, SHORT, null);
        protectedValues.add(visit);
        node.awaitArrival(reference, 1);
        requireBefore(node, visit, "the handler reached its update");
        node.untilReaches(visit.expiresAt());
        node.hooks.release(reference, 1);
        node.until("the relay to settle " + reference, () -> node.settled(visit.entryId()));

        soft.assertThat(node.claimedBeforeExpiry(visit))
                .as("delayed past expiry: the handoff was permitted before the expiry")
                .isTrue();
        assertNotChanged(soft, "delayed past expiry", node, visit);
    }

    /** Permitted and authorized, the handler waits while the business of the parcel is closed. */
    private static void delayedPastClosure(Node node, SoftAssertions soft, Protected protectedValues) {
        String reference = "delayed-past-closure";
        node.hooks.pauseAt(reference, 1);
        Visit visit = node.begin(reference, GRANTED_TENANT, AMPLE, null);
        protectedValues.add(visit);
        node.awaitArrival(reference, 1);
        node.closeParcel(reference);
        requireBefore(node, visit, "the parcel was closed");
        node.hooks.release(reference, 1);
        node.until("the relay to settle " + reference, () -> node.settled(visit.entryId()));

        soft.assertThat(node.claimedBeforeExpiry(visit))
                .as("delayed past closure: the handoff was permitted before the expiry")
                .isTrue();
        assertNotChanged(soft, "delayed past closure", node, visit);
        soft.assertThat(node.parcel(reference).status())
                .as("delayed past closure: the parcel stays closed")
                .isEqualTo(ParcelDeadlineEffectGraph.CLOSED);
    }

    /** The first attempt at the update fails transiently and the handler's own retry comes after the expiry. */
    private static void retriedPastExpiry(Node node, SoftAssertions soft, Protected protectedValues) {
        String reference = "retried-past-expiry";
        node.hooks.failTransientlyAt(reference, 1);
        node.hooks.pauseAt(reference, 2);
        Visit visit = node.begin(reference, GRANTED_TENANT, SHORT, null);
        protectedValues.add(visit);
        node.awaitArrival(reference, 1);
        node.awaitArrival(reference, 2);
        requireBefore(node, visit, "the handler retried its update");
        soft.assertThat(node.parcel(reference).scans())
                .as("retried past expiry: the failed first attempt changed nothing")
                .isZero();
        node.untilReaches(visit.expiresAt());
        node.hooks.release(reference, 2);
        node.until("the relay to settle " + reference, () -> node.settled(visit.entryId()));

        soft.assertThat(node.claimedBeforeExpiry(visit))
                .as("retried past expiry: the handoff was permitted before the expiry")
                .isTrue();
        assertNotChanged(soft, "retried past expiry", node, visit);
    }

    /**
     * The effect commits before the expiry and its reply is lost. The relay delivers the same row again: the same
     * operation id commits one change and the repeat returns the stored result.
     */
    private static void repeatedAfterDroppedAcknowledgement(Node node, SoftAssertions soft, Protected protectedValues) {
        String reference = "dropped-acknowledgement";
        node.dropReplies(true);
        Visit visit = node.begin(reference, GRANTED_TENANT, AMPLE, null);
        protectedValues.add(visit);
        node.until("the effect to commit", () -> node.parcel(reference).scans() >= 1);
        node.until("the lost reply to fail the first attempt", () -> {
            var row = node.row(visit.entryId());
            return "PENDING".equals(row.getString("state")) && row.getInteger("attempt") >= 1;
        });
        requireBefore(node, visit, "the reply was lost");
        soft.assertThat(node.status(visit.instance()))
                .as("dropped acknowledgement: the visit is still open after the effect")
                .isEqualTo("WAITING");
        soft.assertThat(node.replies(visit.instance()))
                .as("dropped acknowledgement: the visit is still unanswered after the effect")
                .isZero();

        node.dropReplies(false);
        node.makeAvailableNow(visit.entryId());
        node.progress(visit.instance(), "the repeat to answer the visit", () -> "COMPLETED"
                .equals(node.status(visit.instance())));

        ParcelRow parcel = node.parcel(reference);
        List<DedupRow> stored = node.dedup(visit.carrier().toString());
        soft.assertThat(parcel.scans())
                .as("dropped acknowledgement: exactly one change in the parcel table")
                .isEqualTo(1);
        soft.assertThat(parcel.changedAt())
                .as("dropped acknowledgement: the change happened at database time strictly before the expiry")
                .isBefore(visit.expiresAt());
        soft.assertThat(stored)
                .as("dropped acknowledgement: one stored outcome under the same operation id")
                .hasSize(1);
        soft.assertThat(stored.stream().map(DedupRow::outcome).toList())
                .as("dropped acknowledgement: the stored outcome records the applied effect")
                .containsOnly(APPLIED);
        if (!stored.isEmpty()) {
            soft.assertThat(node.result(visit.instance()))
                    .as("dropped acknowledgement: the repeat returns the stored result")
                    .isEqualTo(stored.getFirst().result());
        }
        soft.assertThat(node.row(visit.entryId()).getString("state"))
                .as("dropped acknowledgement: the repeated row is published")
                .isEqualTo("PUBLISHED");
        soft.assertThat(node.claimedBeforeExpiry(visit))
                .as("dropped acknowledgement: the repeat was permitted before the expiry")
                .isTrue();
    }

    /**
     * The attempt starts its transaction before the expiry and blocks on the lock of the parcel row, which the test
     * holds on a connection of its own. The lock is released only after the database clock has passed the expiry.
     */
    private static void lockHeldAcrossExpiry(Node node, SoftAssertions soft, Protected protectedValues) {
        String reference = "lock-held-across-expiry";
        node.hooks.pauseAt(reference, 1);
        Visit visit = node.begin(reference, GRANTED_TENANT, SHORT, null);
        protectedValues.add(visit);
        node.awaitArrival(reference, 1);
        try (HeldLock lock = new HeldLock(
                node,
                "SELECT 1 FROM " + ParcelDeadlineEffectGraph.PARCELS + " WHERE reference = '" + reference
                        + "' FOR UPDATE")) {
            node.hooks.release(reference, 1);
            node.until(
                    "the attempt to block on the parcel lock",
                    () -> waitingOnLock(node, "%" + ParcelDeadlineEffectGraph.PARCELS + "%FOR UPDATE%") >= 1);
            requireBefore(node, visit, "the attempt blocked on the lock");
            node.untilReaches(visit.expiresAt());
            lock.release();
        }
        node.until("the relay to settle " + reference, () -> node.settled(visit.entryId()));

        soft.assertThat(node.claimedBeforeExpiry(visit))
                .as("lock held across expiry: the handoff was permitted before the expiry")
                .isTrue();
        assertNotChanged(soft, "lock held across expiry", node, visit);
    }

    /**
     * Two authorized deliveries of one operation id overlap: the first holds the parcel lock and waits to store its
     * outcome, the second waits for the parcel lock. Both end with the one stored result.
     */
    private static void concurrentDuplicateDelivery(Node node, SoftAssertions soft, Protected protectedValues) {
        String reference = "concurrent-duplicate";
        node.insertParcel(reference, GRANTED_TENANT, ParcelDeadlineEffectGraph.OPEN, 0);
        Forgery request = Forgery.authorized(
                reference, UUID.randomUUID(), node.now().plus(AMPLE), node.now().plus(AMPLE.dividedBy(2)), 7_001L);
        protectedValues.add(request);
        java.util.concurrent.CompletableFuture<Result<?>> first;
        java.util.concurrent.CompletableFuture<Result<?>> second;
        try (HeldLock lock = new HeldLock(node, "LOCK TABLE " + ParcelDeadlineEffectGraph.DEDUP + " IN SHARE MODE")) {
            first = java.util.concurrent.CompletableFuture.supplyAsync(() -> node.send(request));
            node.until(
                    "the first delivery to wait to store its outcome",
                    () -> waitingOnLock(node, "INSERT INTO " + ParcelDeadlineEffectGraph.DEDUP + "%") >= 1);
            second = java.util.concurrent.CompletableFuture.supplyAsync(() -> node.send(request));
            node.until("the second delivery to wait on a lock", () -> waitingOnLock(node, "%") >= 2);
            lock.release();
        }
        Result<?> firstReply = first.join();
        Result<?> secondReply = second.join();

        List<DedupRow> stored = node.dedup(request.operationId().toString());
        soft.assertThat(node.parcel(reference).scans())
                .as("concurrent duplicate: exactly one change")
                .isEqualTo(1);
        soft.assertThat(stored)
                .as("concurrent duplicate: exactly one stored outcome")
                .hasSize(1);
        String result = stored.isEmpty() ? null : stored.getFirst().result();
        soft.assertThat(outcome(firstReply))
                .as("concurrent duplicate: the first reply is the stored result")
                .isNotNull()
                .isEqualTo(result);
        soft.assertThat(outcome(secondReply))
                .as("concurrent duplicate: the second reply is the stored result")
                .isNotNull()
                .isEqualTo(result);
    }

    /** The number of backends of this database that wait for a lock while running a statement like the pattern. */
    private static long waitingOnLock(Node node, String like) {
        return node.rows(
                        "SELECT count(*) AS n FROM pg_stat_activity WHERE datname = current_database()"
                                + " AND wait_event_type = 'Lock' AND query LIKE $1",
                        like)
                .getFirst()
                .getLong("n");
    }

    /** A transaction of the test, on a connection of its own, that holds a lock until it is released. */
    private static final class HeldLock implements AutoCloseable {
        private final io.vertx.sqlclient.SqlConnection connection;
        private final io.vertx.sqlclient.Transaction transaction;
        private boolean released;

        HeldLock(Node node, String statement) {
            connection = ParcelDeadlineEffectGraph.await(node.pool.getConnection());
            transaction = ParcelDeadlineEffectGraph.await(connection.begin());
            ParcelDeadlineEffectGraph.await(connection.query(statement).execute());
        }

        void release() {
            if (released) return;
            released = true;
            ParcelDeadlineEffectGraph.await(transaction.rollback());
        }

        @Override
        public void close() {
            try {
                release();
            } finally {
                ParcelDeadlineEffectGraph.await(connection.close());
            }
        }
    }

    private static void requireBefore(Node node, Visit visit, String what) {
        if (!node.now().isBefore(visit.expiresAt())) {
            throw new IllegalStateException("Setup: " + what + " after the expiry of " + visit.reference());
        }
    }

    private static void assertNotChanged(SoftAssertions soft, String name, Node node, Visit visit) {
        ParcelRow parcel = node.parcel(visit.reference());
        soft.assertThat(parcel.scans())
                .as(name + ": the parcel row is unchanged")
                .isZero();
        soft.assertThat(parcel.changedAt())
                .as(name + ": the parcel row carries no change time")
                .isNull();
        soft.assertThat(node.dedup(visit.carrier().toString()).stream()
                        .filter(row -> APPLIED.equals(row.outcome()))
                        .toList())
                .as(name + ": no stored outcome records an applied effect")
                .isEmpty();
    }

    // --- Forged control ---

    @Test
    void refuseForgedControl(Vertx vertx) throws Exception {
        SoftAssertions soft = new SoftAssertions();
        Protected protectedValues = new Protected();

        // Guards the relay and the composition already give; they come first so that no other graph is alive.
        soft.assertThatCode(() -> HandoffPreparationChecks.rejectCarrierMismatch(vertx, db))
                .as("the relay rejects a carrier different from the locked row before sending")
                .doesNotThrowAnyException();
        soft.assertThatCode(() -> HandoffRegistrationChecks.refuseApplicationDeadlineHandler(vertx, db))
                .as("a bounded target whose handler lacks the typed control is refused at composition")
                .doesNotThrowAnyException();
        AdmissionRig.clean(db);

        try (LogCapture log = new LogCapture();
                Node node = new Node(vertx, false, db, true, true, 30_000)) {
            Instant deadline = node.now().plus(AMPLE);
            Instant expiresAt = node.now().plus(AMPLE.dividedBy(2));
            Forged forged = new Forged(node, soft, protectedValues, deadline, expiresAt);

            forged.control();
            forged.refused("absent typed control", GRANTED_TENANT, f -> f.withoutControl());
            forged.refused("absent authority", GRANTED_TENANT, f -> f.withOrigin(null, null));
            forged.refused("invalid origin kind", GRANTED_TENANT, f -> f.withOrigin("delayed-job", OPERATION));
            forged.refused(
                    "invalid origin reference", GRANTED_TENANT, f -> f.withOrigin(ORIGIN_KIND, "another-operation"));
            forged.refused("wrong tenant", UNGRANTED_TENANT, f -> f);
            forged.refused("conflicting request tenant", GRANTED_TENANT, f -> f.withRequestTenant(OTHER_TENANT));
            forged.refused("copied application headers", GRANTED_TENANT, f -> f.withoutControl()
                    .withHeaders(Map.of(
                            DispatchDeadline.class.getName(),
                            "{\"deadline\":\"" + f.deadline() + "\",\"expiresAt\":\"" + f.expiresAt()
                                    + "\",\"operationId\":\"" + f.operationId() + "\"}")));

            ordinaryDispatchCarriesNoControl(node, soft);
            copiedHeadersOnARealRow(node, soft);
            repeatOnAnotherNode(node, soft, protectedValues, forged);

            protectedValues.assertNotIn("the diagnostics of the forged requests", log.texts(), soft);
            protectedValues.assertNotIn("the failures replied to the forged requests", forged.replied, soft);
        }
        soft.assertAll();
    }

    /** The forged requests of one node, and the values they use that no diagnostic may reveal. */
    private static final class Forged {
        private final Node node;
        private final SoftAssertions soft;
        private final Protected protectedValues;
        private final Instant deadline;
        private final Instant expiresAt;
        private final List<String> replied = new ArrayList<>();
        private int sequence;

        Forged(Node node, SoftAssertions soft, Protected protectedValues, Instant deadline, Instant expiresAt) {
            this.node = node;
            this.soft = soft;
            this.protectedValues = protectedValues;
            this.deadline = deadline;
            this.expiresAt = expiresAt;
        }

        private Forgery authorized(String reference) {
            sequence++;
            Forgery forgery = Forgery.authorized(reference, UUID.randomUUID(), deadline, expiresAt, 9_000L + sequence);
            protectedValues.add(forgery);
            return forgery;
        }

        /** Safe controls: an authorized request applies once and an authorized repeat returns the stored result. */
        void control() {
            String reference = "control-fresh";
            node.insertParcel(reference, GRANTED_TENANT, ParcelDeadlineEffectGraph.OPEN, 0);
            Forgery request = authorized(reference);
            Result<?> first = node.send(request);
            Result<?> repeat = node.send(request);
            soft.assertThat(first.isSuccess())
                    .as("control: an authorized request is accepted")
                    .isTrue();
            soft.assertThat(repeat.isSuccess())
                    .as("control: an authorized repeat is accepted")
                    .isTrue();
            soft.assertThat(outcome(repeat))
                    .as("control: the repeat returns the result of the first request")
                    .isEqualTo(outcome(first));
            soft.assertThat(node.parcel(reference).scans())
                    .as("control: the repeat changed nothing")
                    .isEqualTo(1);

            String cached = "control-cached";
            node.insertParcel(cached, GRANTED_TENANT, ParcelDeadlineEffectGraph.OPEN, 1);
            Forgery stored = authorized(cached);
            node.insertDedup(GRANTED_TENANT, stored.operationId().toString(), APPLIED, "stored-control");
            Result<?> read = node.send(stored);
            soft.assertThat(outcome(read))
                    .as("control: an authorized request reads the stored result")
                    .isEqualTo("stored-control");
            soft.assertThat(node.parcel(cached).scans())
                    .as("control: the stored result changed nothing")
                    .isEqualTo(1);
        }

        /**
         * A forged request that must be denied both before its effect and before any stored outcome is read. One
         * parcel holds a stored outcome, so that a read would answer; another holds none, so that an effect would
         * change it.
         */
        void refused(String name, String tenant, UnaryOperator<Forgery> forge) {
            String cached = "cached " + name;
            node.insertParcel(cached, tenant, ParcelDeadlineEffectGraph.OPEN, 1);
            Forgery readRequest = forge.apply(authorized(cached));
            // Both keys an unguarded target could answer by: the operation id and the message id.
            String messageKey = "row-" + readRequest.messageId();
            node.insertDedup(tenant, readRequest.operationId().toString(), APPLIED, "stored-" + name);
            node.insertDedup(tenant, messageKey, APPLIED, "stored-" + name);
            ParcelRow before = node.parcel(cached);

            Result<?> read = node.send(readRequest);
            record(read);
            soft.assertThat(read.isFailure())
                    .as(name + ": a stored outcome is not returned to the forged request")
                    .isTrue();
            soft.assertThat(node.parcel(cached))
                    .as(name + ": the forged read leaves the parcel as it was")
                    .isEqualTo(before);
            soft.assertThat(node.dedup(readRequest.operationId().toString()))
                    .as(name + ": the forged read leaves the stored outcome as it was")
                    .hasSize(1);

            String fresh = "fresh " + name;
            node.insertParcel(fresh, tenant, ParcelDeadlineEffectGraph.OPEN, 0);
            Forgery effectRequest = forge.apply(authorized(fresh));
            Result<?> effect = node.send(effectRequest);
            record(effect);
            soft.assertThat(effect.isFailure())
                    .as(name + ": the forged request is refused")
                    .isTrue();
            ParcelRow parcel = node.parcel(fresh);
            soft.assertThat(parcel.scans())
                    .as(name + ": the forged request changes nothing")
                    .isZero();
            soft.assertThat(parcel.changedAt())
                    .as(name + ": the forged request leaves no change time")
                    .isNull();
            soft.assertThat(node.dedup(effectRequest.operationId().toString()))
                    .as(name + ": the forged request stores no outcome")
                    .isEmpty();
            soft.assertThat(node.dedup("row-" + effectRequest.messageId()))
                    .as(name + ": the forged request stores no outcome by message")
                    .isEmpty();
        }

        private void record(Result<?> result) {
            for (Throwable cause = result.isFailure() ? result.cause() : null;
                    cause != null;
                    cause = cause.getCause()) {
                replied.add(String.valueOf(cause.getMessage()));
            }
        }
    }

    private static String outcome(Result<?> result) {
        return result.isSuccess() && result.get() instanceof Receipt receipt ? receipt.outcome() : null;
    }

    /** A call the workflow makes without a cutoff reaches the target with the relay's identity and no typed control. */
    private static void ordinaryDispatchCarriesNoControl(Node node, SoftAssertions soft) {
        String reference = "ordinary-dispatch";
        WorkflowInstanceId id = node.beginOrdinary(reference, GRANTED_TENANT);
        long entryId = node.outbox(id).getLong("id");
        node.until("the relay to settle " + reference, () -> node.settled(entryId));

        soft.assertThat(node.parcel(reference).scans())
                .as("ordinary dispatch: it carries no deadline, so the target changes nothing")
                .isZero();
        soft.assertThat(node.dedup("row-" + entryId))
                .as("ordinary dispatch: it stores no outcome")
                .isEmpty();
    }

    /** An application header that copies the typed control onto an ordinary row supplies no deadline. */
    private static void copiedHeadersOnARealRow(Node node, SoftAssertions soft) {
        String reference = "copied-headers";
        node.insertParcel(reference, GRANTED_TENANT, ParcelDeadlineEffectGraph.OPEN, 0);
        long entryId = node.publishOrdinary(
                reference,
                Map.of(
                        DispatchDeadline.class.getName(),
                        "{\"deadline\":\"2999-01-01T00:00:00Z\",\"expiresAt\":\"2999-01-01T00:00:00Z\","
                                + "\"operationId\":\"" + UUID.randomUUID() + "\"}"));
        node.until("the relay to settle " + reference, () -> node.settled(entryId));

        soft.assertThat(node.parcel(reference).scans())
                .as("copied application headers: they supply no deadline, so the target changes nothing")
                .isZero();
    }

    /**
     * The effect is made through the relay of one node. A second node over the same database, with the same issuer
     * configuration, denies an unauthorized read of the stored result and answers an authorized repeat with it and
     * without a second effect.
     */
    private static void repeatOnAnotherNode(Node first, SoftAssertions soft, Protected protectedValues, Forged forged) {
        String reference = "node-switch";
        Visit visit = first.begin(reference, GRANTED_TENANT, AMPLE, null);
        protectedValues.add(visit);
        first.progress(
                visit.instance(), "the effect and its reply", () -> "COMPLETED".equals(first.status(visit.instance())));
        List<DedupRow> stored = first.dedup(visit.carrier().toString());
        if (stored.size() != 1) {
            throw new IllegalStateException("Setup: the first node stored " + stored.size() + " outcomes");
        }
        ParcelRow before = first.parcel(reference);

        try (Node second = new Node(Vertx.vertx(), true, db, false, false, 30_000)) {
            if (!second.now().isBefore(visit.expiresAt())) {
                throw new IllegalStateException("Setup: the expiry of the first visit has passed");
            }
            Forgery authorized = Forgery.authorized(
                    reference, visit.carrier(), visit.deadline(), visit.expiresAt(), visit.entryId());

            Result<?> unauthorized = second.send(authorized.withOrigin(null, null));
            forged.record(unauthorized);
            soft.assertThat(unauthorized.isFailure())
                    .as("node switch: an unauthorized read of the stored result is denied on the second node")
                    .isTrue();

            Result<?> repeat = second.send(authorized);
            soft.assertThat(outcome(repeat))
                    .as("node switch: an authorized repeat returns the stored result on the second node")
                    .isEqualTo(stored.getFirst().result());
            soft.assertThat(second.parcel(reference))
                    .as("node switch: the repeat makes no second effect")
                    .isEqualTo(before);
            soft.assertThat(second.dedup(visit.carrier().toString()))
                    .as("node switch: the stored outcome is the one the first node wrote")
                    .isEqualTo(stored);
        }
    }

    // --- Diagnostics ---

    /** The values no diagnostic may reveal: operation ids, tenants, cutoffs and expiries. */
    private static final class Protected {
        private final Set<String> values = new HashSet<>(Set.of(GRANTED_TENANT, OTHER_TENANT, UNGRANTED_TENANT));

        void add(Visit visit) {
            values.add(visit.carrier().toString());
            values.add(visit.deadline().toString());
            values.add(visit.expiresAt().toString());
        }

        void add(Forgery forgery) {
            values.add(forgery.operationId().toString());
            values.add(forgery.deadline().toString());
            values.add(forgery.expiresAt().toString());
        }

        void assertNotIn(String what, List<String> texts, SoftAssertions soft) {
            List<String> leaks = new ArrayList<>();
            for (String text : texts) {
                if (text == null) continue;
                for (String value : values) {
                    if (text.contains(value)) leaks.add(value);
                }
            }
            soft.assertThat(leaks)
                    .as(what + " reveal no operation id, tenant, deadline or expiry")
                    .isEmpty();
        }
    }
}
