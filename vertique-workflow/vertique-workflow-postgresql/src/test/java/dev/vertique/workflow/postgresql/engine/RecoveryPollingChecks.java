// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.OutboxEntryDisposition;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Tracking;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.assertj.core.api.SoftAssertions;

/**
 * A relay with one slot whose wake-ups are lost or whose work is interrupted: the listener's database session ends, a
 * permission check cannot take its lock, the handler fails, a settlement write fails, the relay stops while a claim is
 * in flight, and a bounded row is already expired when it is claimed.
 *
 * <p>Every case starts a bounded row and an ordinary row on the same one-slot relay, and the relay never gets a
 * wake-up for either, because nothing listens, or because the case itself claims them without one. Each case then
 * shows what must hold after its interruption: the rows never overlap at the target, so no claim overlaps another
 * and no slot is leaked; a stopped claim is released with its attempt count unchanged; the retry behavior of an
 * ordinary failure is the native one, a charged attempt and a long delay; and the next eligible row progresses.
 */
final class RecoveryPollingChecks {

    /** The deadline of a bounded visit whose cutoff no case reaches. */
    private static final Duration AMPLE = Duration.ofMinutes(10);

    /** How long the clock runs while a row that must not be claimed is watched, about several polling intervals. */
    private static final Duration DWELL = Duration.ofMillis(800);

    /** The wait for the instance lock of a permission check, short enough for a case to run out of it. */
    private static final long SHORT_LOCK_WAIT_MS = 1_500L;

    private static final String SETTLE_SEQUENCE = "zz_recovery_settle_seq";
    private static final String SETTLE_TRIGGER = "zz_recovery_refuse_settle";

    private RecoveryPollingChecks() {}

    /**
     * Runs every case on a node of its own, with the database emptied between them.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void recoverMissedNotification(Vertx vertx, PostgresContainer db) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        scenario(db, softly, "listener lost", () -> pollAfterListenerLoss(vertx, db, softly));
        scenario(db, softly, "check interrupted", () -> interruptCheck(vertx, db, softly));
        scenario(db, softly, "handler interrupted", () -> interruptHandler(vertx, db, softly));
        scenario(db, softly, "settlement interrupted", () -> interruptSettlement(vertx, db, softly));
        scenario(db, softly, "stop interrupted", () -> interruptStop(vertx, db, softly));
        scenario(db, softly, "expired row", () -> skipExpiredRow(vertx, db, softly));
        softly.assertAll();
    }

    /** Runs one case on an emptied database, and reports a case that cannot finish without hiding the others. */
    private static void scenario(PostgresContainer db, SoftAssertions softly, String name, ThrowingRunnable body)
            throws SQLException {
        AdmissionRig.clean(db);
        try {
            body.run();
        } catch (AssertionError | Exception failure) {
            softly.fail(name + ": the case could not finish: " + failure.getMessage(), failure);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    // --- Observing the target and the claims ---

    /** What the target saw: the calls in flight at once, as the one-slot relay must keep at most one. */
    private static final class Target {
        private int active;
        private int peak;

        /** Scripts the answers of a visit and counts how many of its calls are in flight at once. */
        void answer(RecoveryNode node, String reference, Function<Integer, Future<Tracking>> behavior) {
            node.service().script(reference, call -> {
                enter();
                Future<Tracking> answer = behavior.apply(call);
                answer.onComplete(ignored -> leave());
                return answer;
            });
        }

        /** Holds every call of a visit until the returned promise completes. */
        Promise<Tracking> hold(RecoveryNode node, String reference) {
            Promise<Tracking> held = Promise.promise();
            answer(node, reference, call -> held.future());
            return held;
        }

        /** Lets every call of a visit succeed, as an unscripted call does, but counted. */
        void succeed(RecoveryNode node, String reference) {
            answer(node, reference, call -> Future.succeededFuture(new Tracking(reference)));
        }

        private synchronized void enter() {
            active++;
            peak = Math.max(peak, active);
        }

        private synchronized void leave() {
            active--;
        }

        synchronized int peak() {
            return peak;
        }
    }

    /** The most rows the database showed as processing at once while a case waited. */
    private static final class Claims {
        private final RecoveryNode node;
        private long peak;

        Claims(RecoveryNode node) {
            this.node = node;
        }

        void until(String label, BooleanSupplier predicate) {
            AdmissionRig.until(label, () -> {
                peak = Math.max(peak, node.processing());
                return predicate.getAsBoolean();
            });
        }

        long peak() {
            return peak;
        }
    }

    private static boolean completed(RecoveryNode node, WorkflowInstanceId id) {
        return "COMPLETED".equals(node.status(id));
    }

    private static boolean rowIs(RecoveryNode node, WorkflowInstanceId id, String state) {
        return state.equals(node.rowState(id));
    }

    private static WorkflowInstanceId bounded(RecoveryNode node, String reference) {
        return node.start(RecoveryGraph.BOUNDED_LONG, reference, node.ahead(AMPLE));
    }

    private static WorkflowInstanceId ordinary(RecoveryNode node, String reference) {
        return node.start(RecoveryGraph.ORDINARY, reference, null);
    }

    private static void awaitRows(RecoveryNode node, WorkflowInstanceId... ids) {
        for (WorkflowInstanceId id : ids) {
            AdmissionRig.until("the outbox row of " + id, () -> node.outbox(id) != null);
        }
    }

    // --- The listener is gone ---

    /**
     * The relay's listening session ends. An ordinary row is claimed by polling alone and held at the target, so the
     * one slot is taken; the bounded row waits behind it and is claimed by polling once the slot is free.
     */
    private static void pollAfterListenerLoss(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        String name = "listener lost";
        try (RecoveryNode node = new RecoveryNode(vertx, db, 1, 25_000L)) {
            // Given a relay whose listening session is gone, one slot, and a call held at the target
            softly.assertThat(node.listeners())
                    .as(name + ": the relay listens at start")
                    .hasSize(1);
            node.killListeners();
            AdmissionRig.until(
                    name + ": the listener to be gone", () -> node.listeners().isEmpty());
            Target target = new Target();
            Claims claims = new Claims(node);
            Promise<Tracking> held = target.hold(node, "listener-ordinary");
            target.succeed(node, "listener-bounded");

            // When an ordinary row and then a bounded row are written, with nothing to announce them
            WorkflowInstanceId ordinary = ordinary(node, "listener-ordinary");
            claims.until(
                    name + ": the ordinary row to be claimed by polling",
                    () -> node.service().calls("listener-ordinary").size() == 1);
            WorkflowInstanceId bounded = bounded(node, "listener-bounded");
            awaitRows(node, bounded);
            node.untilDatabaseReaches(node.now().plus(DWELL));

            // Then the bounded row waits for the one slot
            softly.assertThat(node.rowState(bounded))
                    .as(name + ": the bounded row is not claimed while the slot is taken")
                    .isEqualTo("PENDING");
            softly.assertThat(node.service().calls("listener-bounded"))
                    .as(name + ": nothing is sent for it")
                    .isEmpty();
            softly.assertThat(node.processing())
                    .as(name + ": exactly one claim")
                    .isEqualTo(1);
            softly.assertThat(node.listeners())
                    .as(name + ": no listener came back, so polling did all of it")
                    .isEmpty();

            // And both rows progress once the slot is free
            held.complete(new Tracking("listener-ordinary"));
            claims.until(
                    name + ": both visits to complete", () -> completed(node, ordinary) && completed(node, bounded));
            softly.assertThat(claims.peak()).as(name + ": never two claims").isLessThanOrEqualTo(1);
            softly.assertThat(target.peak())
                    .as(name + ": never two calls at the target")
                    .isEqualTo(1);
            softly.assertThat(node.result(ordinary))
                    .as(name + ": the ordinary answer applies")
                    .isEqualTo("received");
            softly.assertThat(node.result(bounded))
                    .as(name + ": the bounded answer applies")
                    .isEqualTo("received");
            softly.assertThat(node.service().calls("listener-bounded"))
                    .as(name + ": one send of the bounded row")
                    .hasSize(1);
            softly.assertThat(node.outbox(bounded).getString("state")).isEqualTo("PUBLISHED");
            softly.assertThat(node.outbox(bounded).getInteger("attempt"))
                    .as(name + ": no attempt charged")
                    .isZero();
        }
    }

    // --- The permission check is interrupted ---

    /**
     * The check of a bounded row cannot take the instance lock within its wait. The row is deferred with no attempt
     * charged and no send, the slot goes back, and the ordinary row behind it progresses. After the lock is free and
     * the delay is pulled forward the bounded row is sent once.
     */
    private static void interruptCheck(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        String name = "check interrupted";
        try (RecoveryNode node = new RecoveryNode(vertx, db, 1, SHORT_LOCK_WAIT_MS)) {
            Target target = new Target();
            Claims claims = new Claims(node);
            target.succeed(node, "check-bounded");
            target.succeed(node, "check-ordinary");
            node.pauseRelay();
            WorkflowInstanceId bounded = bounded(node, "check-bounded");
            WorkflowInstanceId ordinary = ordinary(node, "check-ordinary");
            awaitRows(node, bounded, ordinary);
            long entry = node.entryId(bounded);

            // Given the instance lock of the bounded visit held by someone else
            try (RecoveryNode.Gate gate = node.instanceGate(bounded)) {
                // When the relay claims the bounded row first and its check runs out of its wait
                node.resumeRelay();
                claims.until(
                        name + ": the bounded row to be deferred and the ordinary visit to complete",
                        () -> completed(node, ordinary) && deferred(node, entry));

                // Then the bounded row was neither sent nor charged, and the ordinary row went on
                softly.assertThat(node.rowState(bounded))
                        .as(name + ": still pending")
                        .isEqualTo("PENDING");
                softly.assertThat(node.outbox(bounded).getInteger("attempt"))
                        .as(name + ": no attempt charged")
                        .isZero();
                softly.assertThat(node.outbox(bounded).getString("claimed_by"))
                        .as(name + ": the claim is released")
                        .isNull();
                softly.assertThat(node.service().calls("check-bounded"))
                        .as(name + ": nothing sent")
                        .isEmpty();
                softly.assertThat(node.signals(bounded))
                        .as(name + ": no failure signal")
                        .isEmpty();
                softly.assertThat(node.service().calls("check-ordinary"))
                        .as(name + ": the next row was sent")
                        .hasSize(1);
            }

            // And the deferred row is sent once when the lock is free and the delay is over
            node.makeAvailableNow(entry);
            claims.until(name + ": the bounded visit to complete", () -> completed(node, bounded));
            softly.assertThat(node.result(bounded))
                    .as(name + ": the answer applies")
                    .isEqualTo("received");
            softly.assertThat(node.service().calls("check-bounded"))
                    .as(name + ": one send")
                    .hasSize(1);
            softly.assertThat(node.outbox(bounded).getInteger("attempt"))
                    .as(name + ": still no attempt charged")
                    .isZero();
            softly.assertThat(claims.peak()).as(name + ": never two claims").isLessThanOrEqualTo(1);
            softly.assertThat(target.peak())
                    .as(name + ": never two calls at the target")
                    .isEqualTo(1);
        }
    }

    /** Whether a pending row was deferred by a minute or more, as an unresolvable permission check does. */
    private static boolean deferred(RecoveryNode node, long entry) {
        return node.count(
                        "SELECT count(*) FROM outbox WHERE id = $1 AND state = 'PENDING'"
                                + " AND available_at > now() + interval '30 seconds'",
                        entry)
                == 1;
    }

    // --- The handler is interrupted ---

    /**
     * The target fails the first call of a row with a retryable failure. For an ordinary row and for a bounded row,
     * each in its own run, the failure is the native one: one attempt charged, no failure signal, a long delay.
     * The next row on the one slot progresses, and the pulled-forward retry succeeds.
     */
    private static void interruptHandler(Vertx vertx, PostgresContainer db, SoftAssertions softly) throws SQLException {
        interruptHandler(vertx, db, softly, false);
        AdmissionRig.clean(db);
        interruptHandler(vertx, db, softly, true);
    }

    private static void interruptHandler(Vertx vertx, PostgresContainer db, SoftAssertions softly, boolean bounded)
            throws SQLException {
        String name = bounded ? "handler interrupted (bounded)" : "handler interrupted (ordinary)";
        String failing = bounded ? "handler-bounded" : "handler-ordinary";
        String next = bounded ? "handler-next-ordinary" : "handler-next-bounded";
        try (RecoveryNode node = new RecoveryNode(vertx, db, 1, 25_000L)) {
            Target target = new Target();
            Claims claims = new Claims(node);
            target.answer(
                    node,
                    failing,
                    call -> call == 1
                            ? Future.failedFuture(new IllegalStateException("target unavailable"))
                            : Future.succeededFuture(new Tracking(failing)));
            target.succeed(node, next);
            node.pauseRelay();
            WorkflowInstanceId first = bounded ? bounded(node, failing) : ordinary(node, failing);
            WorkflowInstanceId second = bounded ? ordinary(node, next) : bounded(node, next);
            awaitRows(node, first, second);
            long entry = node.entryId(first);
            Instant expiresBefore = AdmissionRig.instant(node.outbox(first), "expires_at");

            // When the first row's handler fails once, with a second row behind it on the one slot
            node.resumeRelay();
            claims.until(
                    name + ": the first row to be retried later and the second visit to complete",
                    () -> completed(node, second) && retryScheduled(node, entry));

            // Then the failure is the native one and the next row progressed
            Row row = node.outbox(first);
            softly.assertThat(row.getString("state"))
                    .as(name + ": back to pending")
                    .isEqualTo("PENDING");
            softly.assertThat(row.getInteger("attempt"))
                    .as(name + ": one attempt charged")
                    .isEqualTo(1);
            softly.assertThat(row.getString("last_error"))
                    .as(name + ": the failure is kept")
                    .isNotNull();
            softly.assertThat(node.signals(first))
                    .as(name + ": a nonfinal failure signals nothing")
                    .isEmpty();
            softly.assertThat(node.status(first)).as(name + ": still waiting").isEqualTo("WAITING");
            softly.assertThat(node.service().calls(failing))
                    .as(name + ": one call so far")
                    .hasSize(1);
            softly.assertThat(node.service().calls(next))
                    .as(name + ": the next row was sent")
                    .hasSize(1);

            // And the pulled-forward retry succeeds with the same cutoff
            node.makeAvailableNow(entry);
            claims.until(name + ": the retried visit to complete", () -> completed(node, first));
            softly.assertThat(node.result(first))
                    .as(name + ": the answer applies")
                    .isEqualTo("received");
            softly.assertThat(node.service().calls(failing))
                    .as(name + ": two calls")
                    .hasSize(2);
            softly.assertThat(node.outbox(first).getInteger("attempt"))
                    .as(name + ": the one charge stays")
                    .isEqualTo(1);
            softly.assertThat(AdmissionRig.instant(node.outbox(first), "expires_at"))
                    .as(name + ": the cutoff is the one admitted")
                    .isEqualTo(expiresBefore);
            softly.assertThat(claims.peak()).as(name + ": never two claims").isLessThanOrEqualTo(1);
            softly.assertThat(target.peak())
                    .as(name + ": never two calls at the target")
                    .isEqualTo(1);
        }
    }

    /** Whether a pending row was charged and delayed by about the configured hour. */
    private static boolean retryScheduled(RecoveryNode node, long entry) {
        return node.count(
                        "SELECT count(*) FROM outbox WHERE id = $1 AND state = 'PENDING' AND attempt = 1"
                                + " AND available_at > now() + interval '30 minutes'",
                        entry)
                == 1;
    }

    // --- The settlement is interrupted ---

    /**
     * The settlement write of a delivered bounded row fails once. The row stays claimed, but the relay's slot is free,
     * so the ordinary row behind it is sent and settled. After lease recovery the bounded row is claimed again and
     * settled as closed, without a second send.
     */
    private static void interruptSettlement(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        String name = "settlement interrupted";
        try (RecoveryNode node = new RecoveryNode(vertx, db, 1, 25_000L)) {
            Target target = new Target();
            target.succeed(node, "settle-bounded");
            target.succeed(node, "settle-ordinary");
            node.exec("CREATE SEQUENCE " + SETTLE_SEQUENCE);
            node.exec("CREATE FUNCTION " + SETTLE_TRIGGER + "() RETURNS trigger LANGUAGE plpgsql AS $$"
                    + " BEGIN IF OLD.state = 'PROCESSING' AND NEW.state = 'PUBLISHED'"
                    + " AND NEW.payload->>'reference' = 'settle-bounded' AND nextval('" + SETTLE_SEQUENCE + "') = 1"
                    + " THEN RAISE EXCEPTION 'settlement interrupted'; END IF; RETURN NEW; END $$");
            node.exec("CREATE TRIGGER " + SETTLE_TRIGGER + " BEFORE UPDATE ON outbox FOR EACH ROW EXECUTE FUNCTION "
                    + SETTLE_TRIGGER + "()");
            node.pauseRelay();
            WorkflowInstanceId bounded = bounded(node, "settle-bounded");
            WorkflowInstanceId ordinary = ordinary(node, "settle-ordinary");
            awaitRows(node, bounded, ordinary);

            // When the bounded row is delivered and its settlement write fails
            node.resumeRelay();
            AdmissionRig.until(
                    name + ": the ordinary row to be sent and settled while the bounded row stays claimed",
                    () -> completed(node, ordinary) && completed(node, bounded) && rowIs(node, ordinary, "PUBLISHED"));

            // Then the slot was not leaked: the next row went through, and the bounded row was sent once
            softly.assertThat(node.rowState(bounded))
                    .as(name + ": the bounded row stays claimed")
                    .isEqualTo("PROCESSING");
            softly.assertThat(node.service().calls("settle-bounded"))
                    .as(name + ": one send")
                    .hasSize(1);
            softly.assertThat(node.service().calls("settle-ordinary"))
                    .as(name + ": the next row was sent")
                    .hasSize(1);
            softly.assertThat(node.result(bounded))
                    .as(name + ": its answer applies")
                    .isEqualTo("received");

            // And lease recovery returns it, and it is settled as closed with no second send
            AdmissionRig.await(node.graph.outboxRepository().reclaimStale(Duration.ZERO));
            AdmissionRig.until(name + ": the recovered row to settle", () -> rowIs(node, bounded, "PUBLISHED"));
            Row row = node.outbox(bounded);
            softly.assertThat(row.getString("skip_reason"))
                    .as(name + ": the answered visit is skipped as closed")
                    .isEqualTo("CLOSED");
            softly.assertThat(row.getInteger("attempt"))
                    .as(name + ": no attempt charged")
                    .isZero();
            softly.assertThat(node.service().calls("settle-bounded"))
                    .as(name + ": still one send")
                    .hasSize(1);
            softly.assertThat(node.signals(bounded)).as(name + ": one answer").hasSize(1);
            softly.assertThat(target.peak())
                    .as(name + ": never two calls at the target")
                    .isEqualTo(1);
        }
    }

    // --- The relay stops ---

    /**
     * The relay stops while its claim is waiting for a lock the test holds. The late claim delivers nothing: its row is
     * released back to pending with no attempt charged. A relay that runs afterwards sends both rows, one at a time.
     */
    private static void interruptStop(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        String name = "stop interrupted";
        try (RecoveryNode node = new RecoveryNode(vertx, db, 1, 25_000L)) {
            Target target = new Target();
            Claims claims = new Claims(node);
            target.succeed(node, "stop-bounded");
            target.succeed(node, "stop-ordinary");
            node.pauseRelay();
            WorkflowInstanceId bounded = bounded(node, "stop-bounded");
            WorkflowInstanceId ordinary = ordinary(node, "stop-ordinary");
            awaitRows(node, bounded, ordinary);

            try (RecoveryNode.Gate gate = node.outboxUpdateGate()) {
                // Given a claim in flight that cannot finish
                node.resumeRelay();
                AdmissionRig.until(name + ": the claim to wait for the lock", () -> node.waitingForOutbox(gate) >= 1);

                // When the relay stops and then the claim finishes
                node.pauseRelay();
                Instant released = node.now();
                gate.release();
                AdmissionRig.until(name + ": the late claim to be released", () -> releasedSince(node, released));
            }

            // Then nothing was delivered and nothing was charged, on either row
            for (WorkflowInstanceId id : List.of(bounded, ordinary)) {
                Row row = node.outbox(id);
                softly.assertThat(row.getString("state"))
                        .as(name + ": back to pending")
                        .isEqualTo("PENDING");
                softly.assertThat(row.getString("claimed_by"))
                        .as(name + ": no claim is held")
                        .isNull();
                softly.assertThat(row.getInteger("attempt"))
                        .as(name + ": no attempt charged")
                        .isZero();
            }
            softly.assertThat(node.service().calls("stop-bounded"))
                    .as(name + ": nothing sent")
                    .isEmpty();
            softly.assertThat(node.service().calls("stop-ordinary"))
                    .as(name + ": nothing sent for the other row either")
                    .isEmpty();
            softly.assertThat(node.processing()).as(name + ": no claim remains").isZero();

            // And the next relay takes both rows, one after the other
            node.resumeRelay();
            claims.until(
                    name + ": both visits to complete", () -> completed(node, bounded) && completed(node, ordinary));
            softly.assertThat(claims.peak()).as(name + ": never two claims").isLessThanOrEqualTo(1);
            softly.assertThat(target.peak())
                    .as(name + ": never two calls at the target")
                    .isEqualTo(1);
            softly.assertThat(node.service().calls("stop-bounded"))
                    .as(name + ": one send")
                    .hasSize(1);
            softly.assertThat(node.outbox(bounded).getInteger("attempt"))
                    .as(name + ": still no attempt charged")
                    .isZero();
        }
    }

    /** Whether a late claim gave a row back after the instant: one pending, unclaimed row was written since. */
    private static boolean releasedSince(RecoveryNode node, Instant since) {
        return node.count(
                                "SELECT count(*) FROM outbox WHERE state = 'PENDING' AND claimed_by IS NULL"
                                        + " AND updated_at > $1",
                                OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
                        == 1
                && node.processing() == 0;
    }

    // --- An expired bounded row ---

    /**
     * A bounded row is claimed after its cutoff E while its wait is still open and unanswered. It settles skipped as
     * expired, with no send, no failure signal and no attempt charge, the one slot goes to the next row, and the
     * timeout is left to the engine.
     */
    private static void skipExpiredRow(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        String name = "expired row";
        try (RecoveryNode node = new RecoveryNode(vertx, db, 1, 25_000L)) {
            Target target = new Target();
            Claims claims = new Claims(node);
            target.succeed(node, "expired-bounded");
            target.succeed(node, "expired-ordinary");
            node.pauseRelay();
            WorkflowInstanceId bounded = node.start(RecoveryGraph.BOUNDED_SHORT, "expired-bounded", node.ahead(AMPLE));
            WorkflowInstanceId ordinary = ordinary(node, "expired-ordinary");
            awaitRows(node, bounded, ordinary);
            AdmissionRig.until(
                    name + ": both visits to wait",
                    () -> "WAITING".equals(node.status(bounded)) && "WAITING".equals(node.status(ordinary)));
            node.pauseExecutor();

            // Given the database clock past E with the wait open
            Instant expiresAt = AdmissionRig.instant(node.outbox(bounded), "expires_at");
            node.untilDatabaseReaches(expiresAt.plusMillis(200));

            // When the relay claims the expired row first
            node.resumeRelay();
            claims.until(
                    name + ": both rows to settle",
                    () -> rowIs(node, bounded, "PUBLISHED") && rowIs(node, ordinary, "PUBLISHED"));

            // Then it is skipped as expired and the next row progressed
            Row row = node.outbox(bounded);
            softly.assertThat(row.getString("skip_reason"))
                    .as(name + ": skipped as expired")
                    .isEqualTo("EXPIRED");
            softly.assertThat(row.getInteger("attempt"))
                    .as(name + ": no attempt charged")
                    .isZero();
            softly.assertThat(node.service().calls("expired-bounded"))
                    .as(name + ": no send")
                    .isEmpty();
            softly.assertThat(node.signals(bounded))
                    .as(name + ": no failure signal")
                    .isEmpty();
            softly.assertThat(node.reducers().ran("expired-bounded"))
                    .as(name + ": nothing applied yet")
                    .isEmpty();
            softly.assertThat(node.service().calls("expired-ordinary"))
                    .as(name + ": the next row was sent")
                    .hasSize(1);
            softly.assertThat(node.graph.observed().forEntry(row.getLong("id")).stream()
                            .map(event -> event.outcome() + "/" + event.disposition())
                            .toList())
                    .as(name + ": the relay reports the skip as one published success, which proves no delivery")
                    .containsExactly(OutboxPublishOutcome.SUCCESS + "/" + OutboxEntryDisposition.PUBLISHED);

            // And the engine takes the timeout once the executor runs
            node.resumeExecutor();
            claims.until(
                    name + ": both visits to complete", () -> completed(node, bounded) && completed(node, ordinary));
            softly.assertThat(node.result(bounded))
                    .as(name + ": the timeout route is taken")
                    .isEqualTo("noReply");
            softly.assertThat(node.reducers().ran("expired-bounded"))
                    .as(name + ": only the timeout reducer ran")
                    .containsExactly(RecoveryGraph.RAN_TIMEOUT);
            softly.assertThat(node.result(ordinary))
                    .as(name + ": the ordinary answer applies")
                    .isEqualTo("received");
            softly.assertThat(target.peak())
                    .as(name + ": never two calls at the target")
                    .isEqualTo(1);
        }
    }
}
