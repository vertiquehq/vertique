// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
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
 * <p>Every visit is a workflow instance that waits for a reply, a bounded outbox row written through the guarded write
 * of the outbox, and the cutoff of that row stored on the wait in the same transaction. No producer of bounded calls
 * is involved. The service counts what reaches it, with an idempotent count keyed as a participating target would key
 * its own effect. Timing is staged on database locks and on the database clock, never on fixed sleeps.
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
            // Given the relay composes one reserved handler that claims the deadline-ready operation
            assertThat(rig.reservedTargets()).contains(DeadlineHandoffGraph.TRACK);

            // Control: a visit that is delivered in time reaches the service once and its reply is applied
            deliverInTime(rig);

            // When the cutoff passes after a claim while the relay waits to read the wait, and again during a retry
            // and again while it waits for the instance lock, the visit is skipped and nothing reaches the service
            skipAtTheWaitRead(rig);
            skipDuringARetry(rig);
            skipAtTheInstanceLock(rig, "late-lock", false);

            // And a claim whose payload cannot be decoded, a nonfinal failure, is held at the instance lock until the
            // cutoff has passed, while it is still the current claim, and is skipped without a charge or a report
            skipAtTheInstanceLock(rig, "late-lock-undecodable", true);

            // And the deadline-ready operation received the deadline of the visits it did serve
            assertThat(rig.service().calls("in-time")).singleElement().satisfies(call -> {
                assertThat(call.deadline())
                        .as("the deadline value the call carried")
                        .isNotNull();
            });
        }

        // And a lock that outlasts its timeout defers the visit without a permit, a charge or a lost slot
        deferWhenALockOutlastsItsTimeout(vertx, false);
        deferWhenALockOutlastsItsTimeout(vertx, true);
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
        assertThat(rig.events(visit)).singleElement().satisfies(event -> {
            assertThat(event.outcome()).isEqualTo(OutboxPublishOutcome.SUCCESS);
            assertThat(event.disposition()).isEqualTo(OutboxEntryDisposition.PUBLISHED);
            assertThat(event.dispositionRecorded()).isTrue();
        });
        rig.until("the reply to be applied", () -> "COMPLETED".equals(rig.status(visit)));
        assertThat(rig.result(visit)).as("the reply is applied once").isEqualTo("in-time");
        assertThat(rig.recordedReplies(visit)).isEqualTo(1);
    }

    /** The first attempt is claimed in time and is paused before its permission until the cutoff has passed. */
    private static void skipAtTheWaitRead(DeadlineHandoffRig rig) {
        Visit visit;
        try (Seeding seeding = rig.beginSeed("late-read", SHORT_BUDGET, false);
                Gate gate = rig.waitTableGate()) {
            gate.awaitQueued();
            visit = seeding.commit();
            gate.awaitGranted();
            rig.until(
                    "the claim to pause at the wait read or to reach the service",
                    () -> rig.claimedOtherThan(visit, null) && rig.waitingForWaitTable(gate) > 0
                            || sent(rig, "late-read"));
            assertThat(rig.claimedBeforeExpiry(visit))
                    .as("the row is claimed before its cutoff, so the sweep of expired rows cannot take it")
                    .isTrue();
            rig.untilDatabaseReaches(visit.expiresAt());
        }
        rig.awaitEvents(visit, 1);

        assertThat(rig.service().calls("late-read"))
                .as("nothing reaches the service after the cutoff")
                .isEmpty();
        assertSkippedAsExpired(rig, visit, 0);

        // The engine alone decides the wait: its own timeout takes the visit.
        rig.fireOrdinaryTimeout(visit);
        rig.until("the engine to take the timeout", () -> "COMPLETED".equals(rig.status(visit)));
        assertThat(rig.result(visit)).isEqualTo("timeout");
    }

    /** A retry is claimed in time, paused before its permission and reaches it after the cutoff. */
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

    /**
     * The relay holds a claim in time and waits for the instance lock until the cutoff has passed. With an
     * undecodable payload the claim is a failed preparation that is not final: it has not reached its last attempt, so
     * only a timely permission may charge it, and an expired claim must be skipped instead.
     */
    private static void skipAtTheInstanceLock(DeadlineHandoffRig rig, String reference, boolean undecodable) {
        Visit visit;
        try (Seeding seeding = rig.beginSeed(reference, SHORT_BUDGET, undecodable);
                Gate gate = rig.instanceGate(seeding.instance())) {
            gate.awaitQueued();
            visit = seeding.commit();
            gate.awaitGranted();
            rig.until(
                    "the claimed row to wait for the instance lock, to be charged or to reach the service",
                    () -> rig.waitingForInstanceLock(gate) > 0 || rig.attempt(visit) > 0 || sent(rig, reference));
            assertThat(rig.service().calls(reference))
                    .as("nothing reaches the service while the instance lock is held")
                    .isEmpty();
            assertThat(rig.attempt(visit))
                    .as("nothing is charged while the permission is waiting")
                    .isZero();
            assertThat(rig.waitingForInstanceLock(gate))
                    .as("the claimed row is observed waiting for the instance lock")
                    .isPositive();
            assertThat(rig.claimedBeforeExpiry(visit))
                    .as("the row is claimed before its cutoff")
                    .isTrue();
            assertThat(rig.row(visit).getInteger("max_attempts"))
                    .as("the first attempt is nonfinal")
                    .isGreaterThan(1);
            UUID claimed = rig.generation(visit);
            assertThat(claimed).as("the row is claimed with a generation").isNotNull();
            assertThat(rig.state(visit)).isEqualTo("PROCESSING");

            rig.untilDatabaseReaches(visit.expiresAt());

            // The claim is still the current one when the cutoff has passed, so that nothing but the cutoff
            // can account for the skip, and the claimed row is still waiting for the instance lock
            assertThat(rig.waitingForInstanceLock(gate))
                    .as("the claimed row waits for the instance lock through the cutoff")
                    .isPositive();
            assertThat(rig.generation(visit))
                    .as("the claim that waited before the cutoff is the current claim after it")
                    .isEqualTo(claimed);
            assertThat(rig.state(visit)).isEqualTo("PROCESSING");
            assertThat(rig.attempt(visit))
                    .as("nothing is charged before the lock is released")
                    .isZero();
            assertThat(rig.service().calls(reference))
                    .as("nothing reaches the service before the lock is released")
                    .isEmpty();
        }
        rig.awaitEvents(visit, 1);

        assertThat(rig.service().calls(reference))
                .as("the clock is read after the lock wait, so the cutoff is seen")
                .isEmpty();
        assertSkippedAsExpired(rig, visit, 0);
    }

    private static void assertSkippedAsExpired(DeadlineHandoffRig rig, Visit visit, int chargedAttempts) {
        Row row = rig.row(visit);
        assertThat(row.getString("state")).isEqualTo("PUBLISHED");
        assertThat(row.getString("skip_reason"))
                .as("an expired visit is skipped")
                .isEqualTo("EXPIRED");
        assertThat(row.getInteger("attempt")).as("a skip charges no attempt").isEqualTo(chargedAttempts);
        assertThat(row.getString("last_error")).as("a skip records no failure").isNull();
        assertThat(row.getString("claimed_by")).isNull();
        assertThat(row.getUUID("claim_generation")).as("the claim is cleared").isNull();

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

    /**
     * The relay waits for a lock longer than the lock timeout, with capacity for one claim. The visit is deferred with
     * no permission, no charge and no delivery, its slot is returned so that a later visit is delivered, and once the
     * lock is free a pulled-forward retry is delivered once.
     */
    private static void deferWhenALockOutlastsItsTimeout(Vertx vertx, boolean rowLock) {
        String reference = rowLock ? "row-timeout" : "instance-timeout";
        Settings settings = Settings.standard().withLockTimeoutMs(500).withBatchSize(1);
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, settings)) {
            Visit visit = rowLock ? deferAtTheRowLock(rig, reference) : deferAtTheInstanceLock(rig, reference);

            // The slot is given back: with capacity for one claim, the next visit is claimed and delivered
            Visit sibling = rig.seed(reference + "-sibling", AMPLE_BUDGET);
            rig.awaitEvents(sibling, 1);
            assertThat(rig.service().calls(reference + "-sibling"))
                    .as("the relay goes on with the next visit")
                    .hasSize(1);

            // And once the locks are free, the pulled-forward retry is delivered once
            rig.makeAvailableNow(visit);
            rig.until("the deferred visit to be delivered once the locks are free", () -> "PUBLISHED"
                    .equals(rig.state(visit)));
            assertThat(rig.service().calls(reference)).hasSize(1);
            assertThat(rig.attempt(visit)).isZero();
            assertThat(rig.row(visit).getString("skip_reason")).isNull();
        }
    }

    /** The instance lock is held past the lock timeout of the check. */
    private static Visit deferAtTheInstanceLock(DeadlineHandoffRig rig, String reference) {
        try (Seeding seeding = rig.beginSeed(reference, AMPLE_BUDGET, false);
                Gate gate = rig.instanceGate(seeding.instance())) {
            gate.awaitQueued();
            Visit visit = seeding.commit();
            gate.awaitGranted();
            awaitDeferralOrSend(rig, visit);
            assertDeferred(rig, visit);
            return visit;
        }
    }

    /**
     * The row lock is held past the lock timeout of the check, after the instance lock was taken. The relay is paused
     * at the wait read while the test takes the row lock, so that the instance lock timeout cannot be what ends the
     * check.
     */
    private static Visit deferAtTheRowLock(DeadlineHandoffRig rig, String reference) {
        try (Seeding seeding = rig.beginSeed(reference, AMPLE_BUDGET, false);
                Gate table = rig.waitTableGate()) {
            table.awaitQueued();
            Visit visit = seeding.commit();
            table.awaitGranted();
            rig.until(
                    "the claim to pause at the wait read or to reach the service",
                    () -> rig.claimedOtherThan(visit, null) && rig.waitingForWaitTable(table) > 0
                            || !rig.service().calls(reference).isEmpty());
            assertThat(rig.service().calls(reference))
                    .as("nothing reaches the service while the relay waits to read the wait")
                    .isEmpty();
            try (Gate row = rig.rowGate(visit.entryId())) {
                row.awaitGranted();
                table.release();
                rig.until(
                        "the check to hold the instance lock and wait for the row",
                        () -> rig.waitingForRow(row, true) == 1 || sent(rig, reference));
                assertThat(rig.service().calls(reference)).isEmpty();
                // Deferral itself needs the same row. Release only after authorization has rolled back.
                rig.until(
                        "the deferral to wait without the instance lock",
                        () -> rig.waitingForRow(row, false) == 1 || sent(rig, reference));
                assertThat(rig.service().calls(reference)).isEmpty();
            }
            awaitDeferralOrSend(rig, visit);
            assertDeferred(rig, visit);
            return visit;
        }
    }

    /** Waits for the relay to report its attempt or for a send, so that a missing guard fails on the send. */
    private static void awaitDeferralOrSend(DeadlineHandoffRig rig, Visit visit) {
        rig.until(
                "the permission check to time out and defer the visit",
                () -> !rig.events(visit).isEmpty()
                        || !rig.service().calls(visit.reference()).isEmpty());
    }

    private static void assertDeferred(DeadlineHandoffRig rig, Visit visit) {
        assertThat(rig.service().calls(visit.reference()))
                .as("a failed permission check never sends")
                .isEmpty();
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

            // When an owner paused before its permission loses its lease and its own node claims the row again, only
            // the current owner delivers and the stale owner changes nothing
            Reclaimed before = reclaimWhilePausedBeforeThePermit(rig, "paused-before");
            assertThat(before.secondOwner())
                    .as("the same node claimed the recovered row")
                    .isEqualTo(before.firstOwner());
            assertThat(rig.service().calls("paused-before"))
                    .as("only the current owner reaches the service")
                    .hasSize(1);
            assertOneOwnerSettled(rig, before.visit());
            assertThat(rig.service().appliedEffects("paused-before")).isEqualTo(1);
            rig.until("the reply to be applied", () -> rig.recordedReplies(before.visit()) == 1);
            assertThat(rig.recordedReplies(before.visit()))
                    .as("one reply is applied")
                    .isEqualTo(1);

            // When an owner paused after its permission loses its lease, both deliveries are authorized in turn,
            // the target applies one effect, one reply is applied and the stale settlement is rejected
            Visit after = reclaimWhileAnAuthorizedDeliveryIsInFlight(rig);
            assertThat(rig.service().calls("paused-after")).hasSize(2);
            assertThat(rig.service().appliedEffects("paused-after"))
                    .as("the target deduplicates the repeat by its operation key")
                    .isEqualTo(1);
            assertOneOwnerSettled(rig, after);
            rig.until("the reply to be applied", () -> "COMPLETED".equals(rig.status(after)));
            assertThat(rig.recordedReplies(after)).as("one reply is applied").isEqualTo(1);

            // When a reclaimed attempt reaches its permission after the cutoff, it is skipped once and nothing is sent
            reclaimedAttemptReachesThePermitAfterTheCutoff(rig);

            // And every call to the deadline-ready operation carried the immutable control of its row
            for (String reference : List.of("paused-before", "paused-after")) {
                Visit visit = reference.equals("paused-before") ? before.visit() : after;
                for (ParcelService.Call call : rig.service().calls(reference)) {
                    assertThat(call.deadline())
                            .as("the deadline value of a call")
                            .isNotNull();
                    assertThat(call.deadline().deadline()).isEqualTo(visit.deadline());
                    assertThat(call.deadline().expiresAt()).isEqualTo(visit.expiresAt());
                    assertThat(call.deadline().operationId()).isEqualTo(rig.carrier(visit));
                }
            }
        }

        // When a peer relay reclaims the row, because the first owner's node has no other free slot, the same holds
        Settings peers = Settings.standard().withInstances(2).withBatchSize(1);
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, peers)) {
            Reclaimed peer = reclaimWhilePausedBeforeThePermit(rig, "paused-peer");
            assertThat(peer.secondOwner())
                    .as("the peer node claimed the recovered row")
                    .isNotEqualTo(peer.firstOwner());
            assertThat(rig.service().calls("paused-peer"))
                    .as("only the current owner reaches the service")
                    .hasSize(1);
            assertOneOwnerSettled(rig, peer.visit());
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

    /** Two owners pause at the wait read, the first loses its lease, and both resume together. */
    private static Reclaimed reclaimWhilePausedBeforeThePermit(DeadlineHandoffRig rig, String reference) {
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
                    .as("nothing is sent while the owner is paused before its permission")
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
                    .as("nothing is sent while both owners are paused before their permissions")
                    .isEmpty();
            String secondOwner = rig.claimedBy(visit);
            gate.release();
            rig.awaitEvents(visit, 2);
            return new Reclaimed(visit, firstOwner, secondOwner);
        }
    }

    /** The first delivery is in flight when its lease is recovered; the second owner is authorized and delivers too. */
    private static Visit reclaimWhileAnAuthorizedDeliveryIsInFlight(DeadlineHandoffRig rig) {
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

    /** Two owners pause at the wait read until the cutoff has passed; neither may send and one skip is recorded. */
    private static void reclaimedAttemptReachesThePermitAfterTheCutoff(DeadlineHandoffRig rig) {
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
        rig.awaitEvents(visit, 2);

        assertThat(rig.service().calls(reference))
                .as("nothing reaches the service after the cutoff")
                .isEmpty();
        Row row = rig.row(visit);
        assertThat(row.getString("state")).isEqualTo("PUBLISHED");
        assertThat(row.getString("skip_reason")).isEqualTo("EXPIRED");
        assertThat(row.getInteger("attempt")).as("a skip charges no attempt").isZero();
        assertThat(rig.events(visit).stream().filter(OutboxPublishCompletedEvent::dispositionRecorded))
                .as("one skip is recorded and the stale settlement is rejected")
                .hasSize(1);
        assertThat(rig.recordedReplies(visit)).isZero();
        assertThat(rig.status(visit)).isEqualTo("WAITING");
    }

    private static boolean sent(DeadlineHandoffRig rig, String reference) {
        return !rig.service().calls(reference).isEmpty();
    }

    /** One settlement was written and the other was rejected as stale; the row was published once and not charged. */
    private static void assertOneOwnerSettled(DeadlineHandoffRig rig, Visit visit) {
        List<OutboxPublishCompletedEvent> events = rig.events(visit);
        assertThat(events).hasSize(2);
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
        assertThat(row.getString("claimed_by")).isNull();
        assertThat(row.getUUID("claim_generation")).isNull();
    }

    // --- Permission per handoff ---

    @Test
    void authorizeEachHandoff(Vertx vertx) throws Exception {
        try (DeadlineHandoffRig rig = new DeadlineHandoffRig(vertx, db, Settings.standard())) {
            // Given a first attempt that was authorized and failed, so that its retry is pending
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

            // When the retry is due while the instance lock is held, it cannot reach the service
            try (Gate instanceGate = rig.instanceGate(visit.instance())) {
                instanceGate.awaitGranted();
                rig.makeAvailableNow(visit);
                rig.until(
                        "the retry to wait for the instance lock or to reach the service",
                        () -> rig.waitingForInstanceLock(instanceGate) > 0
                                || rig.service().calls("retried").size() > 1);
                assertThat(rig.service().calls("retried"))
                        .as("a retry reaches the service only after a fresh permission, which needs the instance lock")
                        .hasSize(1);

                // And while it waits, the outbox row is not locked by it, so another transaction can lock the row
                try (Gate rowGate = rig.rowGate(visit.entryId())) {
                    rowGate.awaitGranted();

                    // And when the instance lock is free, the same transaction takes the row lock second and waits
                    instanceGate.release();
                    rig.until(
                            "the check to hold the instance lock and wait for the row",
                            () -> rig.waitingForRow(rowGate, true) > 0
                                    || rig.service().calls("retried").size() > 1);
                    assertThat(rig.service().calls("retried"))
                            .as("the retry still waits for its permission")
                            .hasSize(1);
                    assertThat(rig.waitingForRow(rowGate, true))
                            .as("one transaction holds the instance lock and asks for the row lock")
                            .isEqualTo(1);
                }
            }

            // Then the permission commits and the retry is the second and last call
            rig.until(
                    "the retry to reach the service",
                    () -> rig.service().calls("retried").size() == 2);
            assertThat(rig.locksFree(visit))
                    .as("the authorization transaction released both locks before the service call")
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

            // And a preparation failure consumes a permission of its own and sends nothing
            consumePermissionWithoutASend(rig);
        }
        clearLeftoverRows();
        HandoffTransportChecks.authorizeEachHandoff(vertx, db);
    }

    /** A nonfinal decode failure is charged only after the permission check has passed, and nothing is sent. */
    private static void consumePermissionWithoutASend(DeadlineHandoffRig rig) {
        Visit visit;
        try (Seeding seeding = rig.beginSeed("undecodable", AMPLE_BUDGET, true);
                Gate gate = rig.instanceGate(seeding.instance())) {
            gate.awaitQueued();
            visit = seeding.commit();
            gate.awaitGranted();
            rig.until(
                    "the failed preparation to wait for its permission or to be charged",
                    () -> rig.waitingForInstanceLock(gate) > 0 || rig.attempt(visit) > 0);
            assertThat(rig.attempt(visit))
                    .as("a preparation failure is charged only after a committed permission")
                    .isZero();
            assertThat(rig.service().calls("undecodable")).isEmpty();
        }
        rig.awaitEvents(visit, 1);

        assertThat(rig.attempt(visit))
                .as("the authorized failure is charged once")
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
        HandoffAuthorizationChecks.rejectUnsafePermission(vertx, db);
    }

    @Test
    void refuseApplicationDeadlineHandler(Vertx vertx) throws Exception {
        HandoffRegistrationChecks.refuseApplicationDeadlineHandler(vertx, db);
    }
}
