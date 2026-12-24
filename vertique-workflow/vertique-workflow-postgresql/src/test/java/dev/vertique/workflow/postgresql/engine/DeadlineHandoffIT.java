// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxEntryDisposition;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.ParcelService;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Settings;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Tracking;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffRig.Gate;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffRig.Seeding;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffRig.Visit;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Row;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The service boundary of a bounded delivery, through the real relay, the real handler set the framework composes, the
 * real service dispatch and the real PostgreSQL parcel path.
 *
 * <p>Every visit is a workflow instance that waits for a reply, an ordinary SERVICE row with an expiry and a reply
 * handle published through the outbox service, and the cutoff of that row stored on the wait in the same transaction.
 * No producer of bounded calls is involved. The service counts what reaches it, with an idempotent count keyed as a
 * participating target would key its own effect. Timing is staged on database locks and on the database clock, never
 * on fixed sleeps.
 *
 * <p>Each test states its safe controls first and its discriminating assertion next, so that a missing guard fails on
 * the unsafe delivery, charge or overlap itself and not on a missing signature or a failed setup.
 *
 * <p>The tests that cover preparation faults, transport faults and registration delegate to the checks that own them.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 600, unit = TimeUnit.SECONDS)
public class DeadlineHandoffIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("workflow_deadline_handoff_it");

    /**
     * Long enough for a claim, a retry and the gates to be set up before the cutoff even on a loaded machine, short
     * enough to wait for on the database clock.
     */
    private static final Duration SHORT_BUDGET = Duration.ofSeconds(15);

    /** Long enough that the cutoff never matters. */
    private static final Duration AMPLE_BUDGET = Duration.ofSeconds(60);

    @BeforeAll
    static void migrate() {
        ParcelFixture.migrate(db);
    }

    @BeforeEach
    void clearLeftoverRows() throws SQLException {
        // Each graph supplies its own code definitions. A later graph must not inherit another graph's catalog.
        try (var connection = ParcelFixture.connect(db);
                var statement = connection.createStatement()) {
            statement.execute("TRUNCATE TABLE outbox, workflow_instances, workflow_definitions CASCADE");
        }
    }

    // --- Expiry ---

    @Test
    void rejectExpiredAttempt(Vertx vertx) {
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, Settings.standard())) {
            // Control: a visit that is delivered in time reaches the service once and its reply is applied
            deliverInTime(rig);

            // When the cutoff passes after a claim while the relay waits to read the wait, and again during a retry,
            // the visit is skipped and nothing reaches the service
            skipAtTheWaitRead(rig, "late-read", false);
            skipDuringARetry(rig);

            // And a claim whose payload cannot be decoded, a nonfinal failure, is held at the wait read until the
            // cutoff has passed, while it is still the current claim, and is skipped without a charge or a report
            skipAtTheWaitRead(rig, "late-read-undecodable", true);

            // And the operation that declares the deadline received the deadline of the visits it did serve
            assertThat(rig.service().calls("in-time")).singleElement().satisfies(call -> {
                assertThat(call.deadline())
                        .as("the deadline value the call carried")
                        .isNotNull();
            });
        }
    }

    private static void deliverInTime(DeadlineHandoffRig rig) {
        Visit visit = rig.seed("in-time", AMPLE_BUDGET);
        rig.awaitEvents(visit, 1);

        assertThat(rig.service().calls("in-time"))
                .as("a timely visit reaches the service once")
                .hasSize(1);
        Row row = rig.row(visit);
        assertThat(row.getString("state")).isEqualTo("PUBLISHED");
        assertThat(row.getInteger("attempt"))
                .as("a delivery in time is not charged")
                .isZero();
        assertThat(row.getString("skip_reason")).isNull();
        assertGenericRow(row, visit);
        assertThat(rig.events(visit)).singleElement().satisfies(event -> {
            assertThat(event.outcome()).isEqualTo(OutboxPublishOutcome.SUCCESS);
            assertThat(event.disposition()).isEqualTo(OutboxEntryDisposition.PUBLISHED);
            assertThat(event.dispositionRecorded()).isTrue();
        });
        rig.until("the reply to be applied", () -> "COMPLETED".equals(rig.status(visit)));
        assertThat(rig.result(visit)).as("the reply is applied once").isEqualTo("in-time");
        assertThat(rig.recordedReplies(visit)).isEqualTo(1);
    }

    /** The row is an ordinary SERVICE row with an expiry and none of the reserved admission columns. */
    private static void assertGenericRow(Row row, Visit visit) {
        assertThat(row.getString("destination_type"))
                .as("an expiring call is an ordinary SERVICE row")
                .isEqualTo("SERVICE");
        assertThat(row.getValue("admitted_at")).as("no reserved admission time").isNull();
        assertThat(row.getValue("deadline_at")).as("no reserved cutoff").isNull();
        assertThat(row.getOffsetDateTime("expires_at").toInstant())
                .as("the expiry of the row is the cutoff of the wait")
                .isEqualTo(visit.expiresAt());
    }

    /**
     * The first attempt is claimed in time and is paused before its wait read until the cutoff has passed, with a
     * payload that decodes or, as a nonfinal failure that only a passed gate may charge, one that does not.
     */
    private static void skipAtTheWaitRead(DeadlineHandoffRig rig, String reference, boolean undecodable) {
        Visit visit;
        try (Seeding seeding = rig.beginSeed(reference, SHORT_BUDGET, undecodable);
                Gate gate = rig.waitTableGate()) {
            gate.awaitQueued();
            visit = seeding.commit();
            gate.awaitGranted();
            rig.until(
                    "the claim to pause at the wait read or to reach the service",
                    () -> rig.claimedOtherThan(visit, null) && rig.waitingForWaitTable(gate) > 0
                            || sent(rig, reference));
            assertThat(rig.claimedBeforeExpiry(visit))
                    .as("the row is claimed before its cutoff, so the sweep of expired rows cannot take it")
                    .isTrue();
            assertThat(rig.attempt(visit))
                    .as("nothing is charged while the wait read is outstanding")
                    .isZero();
            rig.untilDatabaseReaches(visit.expiresAt());
        }
        rig.awaitEvents(visit, 1);

        assertThat(rig.service().calls(reference))
                .as("nothing reaches the service after the cutoff")
                .isEmpty();
        assertSkippedAsExpired(rig, visit, 0);

        // The engine alone decides the wait: its own timeout takes the visit.
        rig.fireOrdinaryTimeout(visit);
        rig.until("the engine to take the timeout", () -> "COMPLETED".equals(rig.status(visit)));
        assertThat(rig.result(visit)).isEqualTo("timeout");
    }

    /** A retry is claimed in time, paused before its wait read and reaches it after the cutoff. */
    private static void skipDuringARetry(DeadlineHandoffRig rig) {
        rig.service()
                .script(
                        "late-retry",
                        number -> number == 1
                                ? Future.failedFuture(new IllegalStateException("transient"))
                                : Future.succeededFuture(new Tracking("late-retry")));
        Visit visit = rig.seed("late-retry", SHORT_BUDGET);
        rig.awaitEvents(visit, 1);
        assertThat(rig.service().calls("late-retry"))
                .as("the first attempt was in time")
                .hasSize(1);
        assertThat(rig.row(visit).getString("state")).isEqualTo("PENDING");
        assertThat(rig.attempt(visit)).as("the failed first attempt is charged").isEqualTo(1);

        try (Gate gate = rig.waitTableGate()) {
            gate.awaitGranted();
            rig.makeAvailableNow(visit);
            rig.until(
                    "the retry to pause at the wait read or to reach the service",
                    () -> rig.claimedOtherThan(visit, null) && rig.waitingForWaitTable(gate) > 0
                            || rig.service().calls("late-retry").size() > 1);
            assertThat(rig.claimedBeforeExpiry(visit))
                    .as("the retry is claimed before the cutoff")
                    .isTrue();
            rig.untilDatabaseReaches(visit.expiresAt());
        }
        rig.awaitEvents(visit, 2);

        assertThat(rig.service().calls("late-retry"))
                .as("no retry reaches the service after the cutoff")
                .hasSize(1);
        assertSkippedAsExpired(rig, visit, 1);
    }

    private static void assertSkippedAsExpired(DeadlineHandoffRig rig, Visit visit, int chargedAttempts) {
        Row row = rig.row(visit);
        assertThat(row.getString("state")).isEqualTo("PUBLISHED");
        assertThat(row.getString("skip_reason"))
                .as("an expired visit is skipped")
                .isEqualTo("EXPIRED");
        assertThat(row.getInteger("attempt")).as("a skip charges no attempt").isEqualTo(chargedAttempts);
        assertThat(row.getString("last_error")).as("a skip records no failure").isNull();
        assertThat(row.getUUID("claim_token")).as("the claim is cleared").isNull();

        OutboxPublishCompletedEvent event = rig.events(visit).getLast();
        assertThat(event.outcome()).isEqualTo(OutboxPublishOutcome.SUCCESS);
        assertThat(event.disposition()).isEqualTo(OutboxEntryDisposition.PUBLISHED);
        assertThat(event.dispositionRecorded()).isTrue();
        assertThat(event.attempt()).isEqualTo(chargedAttempts);
        assertThat(event.nextAttemptAt()).isNull();
        assertThat(event.errorType()).isNull();

        assertThat(rig.recordedReplies(visit))
                .as("a skip posts no failure signal")
                .isZero();
        assertThat(rig.openWaits(visit))
                .as("the wait stays open for the engine")
                .isEqualTo(1);
        assertThat(rig.status(visit)).isEqualTo("WAITING");
    }

    private static void assertDeferred(DeadlineHandoffRig rig, Visit visit) {
        assertThat(rig.events(visit)).singleElement().satisfies(event -> {
            assertThat(event.outcome()).isEqualTo(OutboxPublishOutcome.UNRESOLVABLE);
            assertThat(event.disposition()).isEqualTo(OutboxEntryDisposition.DEFERRED);
            assertThat(event.dispositionRecorded()).isTrue();
        });
        Row deferred = rig.row(visit);
        assertThat(deferred.getString("state")).isEqualTo("PENDING");
        assertThat(deferred.getInteger("attempt"))
                .as("a deferral charges no attempt")
                .isZero();
        assertThat(deferred.getString("claimed_by")).as("the claim is given up").isNull();
        assertThat(deferred.getString("skip_reason")).isNull();
    }

    // --- The deadline of the row ---

    @Test
    void passDeadlineWhenDeclared(Vertx vertx) {
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, Settings.standard())) {
            // Given an expiring SERVICE row with a reply handle for an operation that declares the deadline
            Visit visit = rig.seed("declared", AMPLE_BUDGET);

            // When the relay delivers it
            rig.awaitEvents(visit, 1);

            // Then the operation received the deadline of the row, and only that: its expiry and its carrier id
            assertThat(rig.service().calls("declared"))
                    .as("the declaring operation is called once")
                    .singleElement()
                    .satisfies(call -> {
                        assertThat(call.deadline())
                                .as("a declaring target receives the deadline of its row")
                                .isNotNull();
                        assertThat(call.deadline())
                                .isEqualTo(new DispatchDeadline(visit.expiresAt(), rig.carrier(visit)));
                        assertThat(call.deadline().toString())
                                .as("the operation id is masked when the whole value is logged")
                                .contains("expiresAt=" + visit.expiresAt())
                                .doesNotContain(rig.carrier(visit).toString());
                    });
            Row row = rig.row(visit);
            assertThat(row.getString("state")).isEqualTo("PUBLISHED");
            assertThat(row.getInteger("attempt"))
                    .as("a delivery is not charged")
                    .isZero();
            assertThat(row.getString("skip_reason")).isNull();
            assertGenericRow(row, visit);
        }
    }

    @Test
    void holdUndeclaredBoundedRow(Vertx vertx) {
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, Settings.standard())) {
            // Control: the same kind of row for an operation that declares the deadline is delivered once
            Visit declared = rig.seed("declared-control", AMPLE_BUDGET);
            rig.awaitEvents(declared, 1);
            assertThat(rig.service().calls("declared-control")).hasSize(1);

            // Given an expiring SERVICE row with a reply handle for an operation that lacks the parameter
            // When the relay claims it
            Visit held = rig.seed("undeclared", DeadlineHandoffGraph.UNTRACKED, AMPLE_BUDGET);
            rig.until(
                    "the relay to report its attempt or to send the row",
                    () -> !rig.events(held).isEmpty()
                            || !rig.service().calls("undeclared").isEmpty());

            // Then it is neither sent nor charged: it waits, unclaimed, with nothing recorded for the wait
            assertThat(rig.service().calls("undeclared"))
                    .as("a row with an expiry and a reply handle never reaches a handler without the parameter")
                    .isEmpty();
            assertDeferred(rig, held);
            assertThat(rig.recordedReplies(held)).as("no failure signal").isZero();
            assertThat(rig.openWaits(held)).as("the wait stays open").isEqualTo(1);

            // And the slot went back, so the next visit is delivered
            Visit sibling = rig.seed("sibling", AMPLE_BUDGET);
            rig.awaitEvents(sibling, 1);
            assertThat(rig.service().calls("sibling")).hasSize(1);

            // And the sweep retires the row at its expiry: skipped as expired, still never sent or charged
            rig.expire(held);
            assertThat(rig.sweepExpired())
                    .as("the sweep retires the one expired row")
                    .isEqualTo(1);
            Row retired = rig.row(held);
            assertThat(retired.getString("state")).isEqualTo("PUBLISHED");
            assertThat(retired.getString("skip_reason")).isEqualTo("EXPIRED");
            assertThat(retired.getInteger("attempt"))
                    .as("retiring charges no attempt")
                    .isZero();
            assertThat(retired.getValue("published_at")).isNotNull();
            assertThat(rig.service().calls("undeclared")).as("still never sent").isEmpty();
            assertThat(rig.status(held)).as("the engine keeps the wait").isEqualTo("WAITING");
        }
    }

    // --- Ownership ---

    @Test
    void fencePausedOwners(Vertx vertx) {
        // One relay with room for two claims, so that it can reclaim a row it still holds
        try (DeadlineHandoffRig rig =
                new DeadlineHandoffRig(vertx, db, Settings.standard().withBatchSize(2))) {
            // Control: a visit with one owner is delivered once, and its reply is applied before anything is paused
            Visit control = rig.seed("one-owner", AMPLE_BUDGET);
            rig.awaitEvents(control, 1);
            assertThat(rig.service().calls("one-owner")).hasSize(1);
            rig.until("the control reply to be applied", () -> "COMPLETED".equals(rig.status(control)));

            // When an owner paused before its gate loses its lease and its own node claims the row again, only the
            // current owner delivers and the stale owner changes nothing
            Reclaimed before = reclaimWhilePausedBeforeTheGate(rig, "paused-before");
            assertThat(before.secondOwner())
                    .as("the same node claimed the recovered row")
                    .isEqualTo(before.firstOwner());
            assertThat(rig.service().calls("paused-before"))
                    .as("only the current owner reaches the service")
                    .hasSize(1);
            assertOneOwnerSettled(rig, before.visit(), 1);
            assertThat(rig.service().appliedEffects("paused-before")).isEqualTo(1);
            rig.until("the reply to be applied", () -> rig.recordedReplies(before.visit()) == 1);
            assertThat(rig.recordedReplies(before.visit()))
                    .as("one reply is applied")
                    .isEqualTo(1);

            // When an owner paused after its gate loses its lease, both deliveries pass the gate in turn, the target
            // applies one effect, one reply is applied and the stale settlement is rejected
            Visit after = reclaimWhileAPermittedDeliveryIsInFlight(rig);
            assertThat(rig.service().calls("paused-after")).hasSize(2);
            assertThat(rig.service().appliedEffects("paused-after"))
                    .as("the target deduplicates the repeat by its operation key")
                    .isEqualTo(1);
            assertOneOwnerSettled(rig, after, 2);
            rig.until("the reply to be applied", () -> "COMPLETED".equals(rig.status(after)));
            assertThat(rig.recordedReplies(after)).as("one reply is applied").isEqualTo(1);

            // When a reclaimed attempt reaches its gate after the cutoff, it is skipped once and nothing is sent
            reclaimedAttemptReachesTheGateAfterTheCutoff(rig);

            // And every call to the operation that declares the deadline carried the immutable control of its row
            for (String reference : List.of("paused-before", "paused-after")) {
                Visit visit = reference.equals("paused-before") ? before.visit() : after;
                for (ParcelService.Call call : rig.service().calls(reference)) {
                    assertThat(call.deadline())
                            .as("the deadline value of a call")
                            .isNotNull();
                    assertThat(call.deadline().expiresAt()).isEqualTo(visit.expiresAt());
                    assertThat(call.deadline().operationId()).isEqualTo(rig.carrier(visit));
                }
            }
        }

        // When a peer relay reclaims the row, because the first owner's node has no other free slot, the same holds
        Settings peers = Settings.standard().withInstances(2).withBatchSize(1);
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, peers)) {
            Reclaimed peer = reclaimWhilePausedBeforeTheGate(rig, "paused-peer");
            assertThat(peer.secondOwner())
                    .as("the peer node claimed the recovered row")
                    .isNotEqualTo(peer.firstOwner());
            assertThat(rig.service().calls("paused-peer"))
                    .as("only the current owner reaches the service")
                    .hasSize(1);
            assertOneOwnerSettled(rig, peer.visit(), 1);
            assertThat(rig.service().appliedEffects("paused-peer")).isEqualTo(1);
        }
    }

    /**
     * A visit whose claim was recovered while its owner was paused.
     *
     * @param visit       the visit
     * @param firstOwner  the node that held the first claim
     * @param secondOwner the node that held the second claim
     */
    private record Reclaimed(Visit visit, String firstOwner, String secondOwner) {}

    /**
     * Two owners pause at the wait read of the gate, the first loses its lease, and both resume together. The stale
     * owner's claim check is lost and writes nothing, not even a notice, so the current owner's is the one event.
     */
    private static Reclaimed reclaimWhilePausedBeforeTheGate(DeadlineHandoffRig rig, String reference) {
        try (Seeding seeding = rig.beginSeed(reference, AMPLE_BUDGET, false);
                Gate gate = rig.waitTableGate()) {
            gate.awaitQueued();
            Visit visit = seeding.commit();
            gate.awaitGranted();
            rig.until(
                    "the first owner to hold its claim and pause at the wait read",
                    () -> rig.claimedOtherThan(visit, null) && rig.waitingForWaitTable(gate) >= 1
                            || sent(rig, reference));
            assertThat(rig.service().calls(reference))
                    .as("nothing is sent while the owner is paused before its gate")
                    .isEmpty();
            UUID first = rig.generation(visit);
            String firstOwner = rig.claimedBy(visit);
            assertThat(first).as("the first claim has a generation").isNotNull();

            rig.recoverLeases();
            rig.until(
                    "a second owner to claim the recovered row and pause",
                    () -> rig.claimedOtherThan(visit, first) && rig.waitingForWaitTable(gate) >= 2
                            || sent(rig, reference));
            assertThat(rig.service().calls(reference))
                    .as("nothing is sent while both owners are paused before their gates")
                    .isEmpty();
            String secondOwner = rig.claimedBy(visit);
            gate.release();
            rig.awaitEvents(visit, 1);
            return new Reclaimed(visit, firstOwner, secondOwner);
        }
    }

    /** The first delivery is in flight when its lease is recovered; the second owner passes the gate and delivers too. */
    private static Visit reclaimWhileAPermittedDeliveryIsInFlight(DeadlineHandoffRig rig) {
        Promise<Tracking> inFlight = rig.service().hold("paused-after");
        Visit visit = rig.seed("paused-after", AMPLE_BUDGET);
        rig.until(
                "the first delivery", () -> rig.service().calls("paused-after").size() == 1);
        UUID first = rig.generation(visit);
        assertThat(first).isNotNull();

        rig.recoverLeases();
        rig.until(
                "the second delivery", () -> rig.service().calls("paused-after").size() == 2);
        assertThat(rig.generation(visit))
                .as("the second claim has a new generation")
                .isNotNull()
                .isNotEqualTo(first);

        inFlight.complete(new Tracking("paused-after"));
        rig.awaitEvents(visit, 2);
        return visit;
    }

    /**
     * Two owners pause at the wait read of the gate until the cutoff has passed; neither may send, the stale owner
     * writes nothing and one skip is recorded.
     */
    private static void reclaimedAttemptReachesTheGateAfterTheCutoff(DeadlineHandoffRig rig) {
        String reference = "paused-late";
        Visit visit;
        try (Seeding seeding = rig.beginSeed(reference, SHORT_BUDGET, false);
                Gate gate = rig.waitTableGate()) {
            gate.awaitQueued();
            visit = seeding.commit();
            gate.awaitGranted();
            rig.until(
                    "the first owner to hold its claim and pause at the wait read",
                    () -> rig.claimedOtherThan(visit, null) && rig.waitingForWaitTable(gate) >= 1
                            || sent(rig, reference));
            UUID first = rig.generation(visit);
            assertThat(first).isNotNull();
            rig.recoverLeases();
            rig.until(
                    "a second owner to claim the recovered row and pause",
                    () -> rig.claimedOtherThan(visit, first) && rig.waitingForWaitTable(gate) >= 2
                            || sent(rig, reference));
            assertThat(rig.claimedBeforeExpiry(visit))
                    .as("the second claim is before the cutoff, so the sweep of expired rows cannot take the row")
                    .isTrue();
            rig.untilDatabaseReaches(visit.expiresAt());
        }
        rig.awaitEvents(visit, 1);

        assertThat(rig.service().calls(reference))
                .as("nothing reaches the service after the cutoff")
                .isEmpty();
        Row row = rig.row(visit);
        assertThat(row.getString("state")).isEqualTo("PUBLISHED");
        assertThat(row.getString("skip_reason")).isEqualTo("EXPIRED");
        assertThat(row.getInteger("attempt")).as("a skip charges no attempt").isZero();
        assertThat(rig.events(visit).stream().filter(OutboxPublishCompletedEvent::dispositionRecorded))
                .as("one skip is recorded and the stale owner wrote nothing")
                .hasSize(1);
        assertThat(rig.events(visit)).as("a lost claim notifies nobody").hasSize(1);
        assertThat(rig.recordedReplies(visit)).isZero();
        assertThat(rig.status(visit)).isEqualTo("WAITING");
    }

    private static boolean sent(DeadlineHandoffRig rig, String reference) {
        return !rig.service().calls(reference).isEmpty();
    }

    /**
     * One settlement was written and no other; the row was published once and not charged. An owner whose claim was
     * lost before its send writes nothing, and one whose send was in flight proposes a settlement that is rejected as
     * stale, which is why the expected number of notices is given.
     */
    private static void assertOneOwnerSettled(DeadlineHandoffRig rig, Visit visit, int notices) {
        List<OutboxPublishCompletedEvent> events = rig.events(visit);
        assertThat(events).hasSize(notices);
        assertThat(events.stream().filter(OutboxPublishCompletedEvent::dispositionRecorded))
                .as("exactly one settlement is recorded")
                .hasSize(1);
        assertThat(events).as("neither owner is charged and neither fails").allSatisfy(event -> {
            assertThat(event.outcome()).isEqualTo(OutboxPublishOutcome.SUCCESS);
            assertThat(event.attempt()).isZero();
        });
        Row row = rig.row(visit);
        assertThat(row.getString("state")).isEqualTo("PUBLISHED");
        assertThat(row.getInteger("attempt")).isZero();
        assertThat(row.getString("skip_reason")).isNull();
        assertThat(row.getUUID("claim_token")).isNull();
    }

    // --- Gate per handoff ---

    @Test
    void authorizeEachHandoff(Vertx vertx) throws Exception {
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, Settings.standard())) {
            // Given a first attempt that passed the gate and failed, so that its retry is pending
            Promise<Tracking> inFlight = Promise.promise();
            rig.service()
                    .script(
                            "retried",
                            number -> number == 1
                                    ? Future.failedFuture(new IllegalStateException("transient"))
                                    : inFlight.future());
            Visit visit = rig.seed("retried", AMPLE_BUDGET);
            rig.awaitEvents(visit, 1);
            assertThat(rig.service().calls("retried")).as("the first attempt").hasSize(1);
            assertThat(rig.row(visit).getString("state")).isEqualTo("PENDING");
            assertThat(rig.attempt(visit))
                    .as("the failed first attempt is charged")
                    .isEqualTo(1);

            // When the retry is due while the wait read of the gate is held, it cannot reach the service
            try (Gate waitGate = rig.waitTableGate()) {
                waitGate.awaitGranted();
                rig.makeAvailableNow(visit);
                rig.until(
                        "the retry to wait at the gate or to reach the service",
                        () -> rig.claimedOtherThan(visit, null) && rig.waitingForWaitTable(waitGate) > 0
                                || rig.service().calls("retried").size() > 1);
                assertThat(rig.service().calls("retried"))
                        .as("a retry reaches the service only after a fresh pass of the gate")
                        .hasSize(1);

                // And while it waits, the outbox row and the instance are not locked by it, so another transaction
                // can lock both, now and while it holds the row
                assertThat(rig.locksFree(visit))
                        .as("the waiting gate holds neither the instance lock nor the row lock")
                        .isTrue();
                try (Gate rowGate = rig.rowGate(visit.entryId())) {
                    rowGate.awaitGranted();
                }
            }

            // Then the gate passes and the retry is the second and last call
            rig.until(
                    "the retry to reach the service",
                    () -> rig.service().calls("retried").size() == 2);
            assertThat(rig.locksFree(visit))
                    .as("nothing is locked while the service call is pending")
                    .isTrue();
            inFlight.complete(new Tracking("retried"));
            rig.awaitEvents(visit, 2);
            assertThat(rig.service().calls("retried")).hasSize(2);
            Row row = rig.row(visit);
            assertThat(row.getString("state")).isEqualTo("PUBLISHED");
            assertThat(row.getInteger("attempt"))
                    .as("the successful retry adds no charge")
                    .isEqualTo(1);
            assertThat(row.getString("skip_reason")).isNull();
            assertThat(rig.events(visit))
                    .extracting(OutboxPublishCompletedEvent::outcome)
                    .containsExactly(OutboxPublishOutcome.RETRYABLE_FAILURE, OutboxPublishOutcome.SUCCESS);

            // And a preparation failure consumes a gate pass of its own and sends nothing
            consumeGatePassWithoutASend(rig);
        }
        clearLeftoverRows();
        HandoffTransportChecks.authorizeEachHandoff(vertx, db);
    }

    /** A nonfinal decode failure is charged only after the gate has passed, and nothing is sent. */
    private static void consumeGatePassWithoutASend(DeadlineHandoffRig rig) {
        Visit visit;
        try (Seeding seeding = rig.beginSeed("undecodable", AMPLE_BUDGET, true);
                Gate gate = rig.waitTableGate()) {
            gate.awaitQueued();
            visit = seeding.commit();
            gate.awaitGranted();
            rig.until(
                    "the failed preparation to wait at the gate or to be charged",
                    () -> rig.claimedOtherThan(visit, null) && rig.waitingForWaitTable(gate) > 0
                            || rig.attempt(visit) > 0);
            assertThat(rig.attempt(visit))
                    .as("a preparation failure is charged only after the gate has passed")
                    .isZero();
            assertThat(rig.service().calls("undecodable")).isEmpty();
        }
        rig.awaitEvents(visit, 1);

        assertThat(rig.attempt(visit))
                .as("the failure after the gate is charged once")
                .isEqualTo(1);
        assertThat(rig.service().calls("undecodable"))
                .as("a preparation failure never reaches the service")
                .isEmpty();
        assertThat(rig.row(visit).getString("state")).isEqualTo("PENDING");
        assertThat(rig.events(visit)).singleElement().satisfies(event -> {
            assertThat(event.outcome()).isEqualTo(OutboxPublishOutcome.RETRYABLE_FAILURE);
            assertThat(event.disposition()).isEqualTo(OutboxEntryDisposition.RETRY_SCHEDULED);
        });
        assertThat(rig.recordedReplies(visit))
                .as("a nonfinal failure reports no outcome")
                .isZero();
    }

    // --- A reply recorded before the wait is read ---

    @Test
    void toleratePermitBeforeReply(Vertx vertx) {
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, Settings.standard())) {
            // Given a first delivery that is in flight and a reply that the engine has not applied, so that the wait
            // is still present
            Visit visit;
            Promise<Tracking> inFlight = rig.service().hold("tolerated");
            try (Seeding seeding = rig.beginSeed("tolerated", AMPLE_BUDGET, false)) {
                visit = seeding.commit();
            }
            DeadlineHandoffRig.SignalHold hold = rig.holdSignals(visit);
            try {
                rig.until(
                        "the first delivery",
                        () -> rig.service().calls("tolerated").size() == 1);

                // When the reply is recorded while the settlement of that delivery waits for the row, and the claim
                // is recovered ahead of that settlement
                try (Gate row = rig.rowGate(visit.entryId())) {
                    row.awaitGranted();
                    inFlight.complete(new Tracking("tolerated"));
                    rig.until(
                            "the reply to be recorded and the settlement to wait for the row",
                            () -> rig.recordedReplies(visit) == 1 && rig.waitingForRow(row, false) == 1);
                    assertThat(rig.openWaits(visit))
                            .as("the answer is recorded but not applied, so the wait is still present")
                            .isEqualTo(1);
                    rig.recoverClaimUnder(row, visit);
                }

                // Then the second claim reads the wait after the reply was recorded, is still permitted and sends
                // the same operation again
                rig.until(
                        "the second delivery",
                        () -> rig.service().calls("tolerated").size() == 2);
                rig.until("the second delivery to settle", () -> "PUBLISHED".equals(rig.state(visit)));

                // And the target committed one change for the one operation
                assertThat(rig.service().calls("tolerated")).hasSize(2);
                assertThat(rig.service().appliedEffects("tolerated"))
                        .as("the target commits one change per operation id")
                        .isEqualTo(1);
                assertThat(rig.recordedReplies(visit))
                        .as("one reply is recorded for the wait")
                        .isEqualTo(1);
                Row settled = rig.row(visit);
                assertThat(settled.getInteger("attempt"))
                        .as("neither delivery is charged")
                        .isZero();
                assertThat(settled.getString("skip_reason")).isNull();
            } finally {
                inFlight.tryComplete(new Tracking("tolerated"));
                hold.close();
            }
        }
    }

    // --- Checks owned elsewhere ---

    @Test
    void authorizeFailedPreparation(Vertx vertx) throws Exception {
        HandoffPreparationChecks.authorizeFailedPreparation(vertx, db);
        HandoffTransportChecks.authorizeFailedPreparation(vertx, db);
    }

    @Test
    void rejectCarrierMismatch(Vertx vertx) throws Exception {
        HandoffPreparationChecks.rejectCarrierMismatch(vertx, db);
    }

    @Test
    void loseAuthorizationConnection(Vertx vertx) throws Exception {
        HandoffTransportChecks.loseAuthorizationConnection(vertx, db);
    }

    @Test
    void refuseApplicationDeadlineHandler(Vertx vertx) throws Exception {
        HandoffRegistrationChecks.refuseApplicationDeadlineHandler(vertx, db);
    }
}
