// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.AdmissionRig.await;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.postgresql.CommitHintFixture;
import dev.vertique.workflow.postgresql.engine.ClaimLatencyReportValidator.Decision;
import dev.vertique.workflow.postgresql.engine.ClaimLatencyReportValidator.Family;
import dev.vertique.workflow.postgresql.engine.ClaimLatencyReportValidator.Outcome;
import dev.vertique.workflow.postgresql.engine.ClaimLatencyReportValidator.Strategy;
import dev.vertique.workflow.postgresql.engine.ClaimPathNode.Seed;
import dev.vertique.workflow.postgresql.engine.ClaimPathNode.Settings;
import dev.vertique.workflow.postgresql.engine.ClaimPathNode.Written;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Row;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The short paired control of the post-commit claim experiment, over the real relay and a real PostgreSQL, and the
 * decision rules of its report validator on synthetic reports.
 *
 * <p>Arm A is the production relay, with notification and fallback polling. Arm B is the same build plus the test-only
 * {@link CommitHintFixture}, which on the writer node queues the committed row id as a hint after a confirmed outer
 * commit and wakes that node's relay. The hinted row is claimed only through the relay's ordinary batch. Every case
 * runs on a node whose polling interval is long, so that a claim before the first poll can only come from a
 * notification or a hint, and the cases that suspend notifications end the listener's database session.
 *
 * <p>Times are database times: the row's cutoff and the sender's entry are read from the database clock, and the
 * write's commit is stamped with the database clock read inside the transaction immediately before the commit. The
 * shared test server does not track commit timestamps, so the stamp stands in for them; it is never later than the
 * commit, so a measured latency can only be too long.
 *
 * <p>When the system property {@code parcel.benchmark} is {@code arm}, the test runs the per-arm entry point of the
 * deployment experiment instead of the short control.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
// One deployment arm may take up to 1,200 seconds, below the module's 1,500 second fork limit.
@Timeout(value = 1_300, unit = TimeUnit.SECONDS)
public class DeadlineLatencyIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("workflow_deadline_latency_it");

    /** The relay's polling interval: no case outlasts it, so no poll is reached unless a case wakes the relay. */
    private static final long POLL_MS = 30_000L;

    /** How soon a claim that a notification or a hint caused must reach the sender, far below the polling interval. */
    private static final Duration PROMPT = Duration.ofSeconds(10);

    /** How long the clock runs while a row that must not be claimed is watched. */
    private static final Duration DWELL = Duration.ofMillis(1_000);

    /** The reply budget of a row that must still be open when it is claimed. */
    private static final Duration OPEN_BUDGET = Duration.ofSeconds(60);

    /** The reply budget of a row that must be expired when it is committed. */
    private static final Duration SHORT_BUDGET = Duration.ofSeconds(1);

    /** The lease of a claim, as the nodes configure it. */
    private static final Duration LEASE = Duration.ofMillis(600_000L);

    /** The row as it was read while the last observed call was held at the target. */
    private static Row lastClaimed;

    private static final String REPORT = "/claim-latency/passing-report.json";
    private static final String REVISION = "0123456789abcdef0123456789abcdef01234567";
    private static final long SEED = 20_260_101L;

    @BeforeEach
    void prepare() throws SQLException {
        ParcelFixture.migrate(db);
        AdmissionRig.clean(db);
    }

    /** What a settled or claimed row looks like, for comparing the two arms on the same workload. */
    private record Shape(
            String stateWhileClaimed,
            boolean generationWhileClaimed,
            boolean claimedBeforeCutoff,
            String finalState,
            int finalAttempt,
            String skipReason,
            boolean generationAfterSettlement,
            int calls,
            long effects) {}

    /** What the arm A cases established, for the arm B cases to be compared with. */
    private static final class Reference {
        Shape sent;
        Shape expired;
    }

    @Test
    void compareClaimPaths(Vertx vertx) throws Exception {
        if (ClaimLatencyArm.requested()) {
            ClaimLatencyArm.run(vertx, db);
            return;
        }
        SoftAssertions softly = new SoftAssertions();
        Reference reference = new Reference();

        // Given arm A on the production relay and arm B with the hint fixture, over the same workload
        scenario(softly, "arm A", () -> armA(vertx, softly, reference));
        scenario(softly, "arm B with notifications", () -> armBWithNotifications(vertx, softly, reference));
        scenario(softly, "winning hint", () -> winningHint(vertx, softly, reference));
        scenario(softly, "losing race", () -> losingRace(vertx, softly, reference));
        scenario(softly, "held lease", () -> heldLease(vertx, softly, reference));
        scenario(softly, "rollback and savepoint", () -> rollbackAndSavepoint(vertx, softly, reference));
        scenario(softly, "ineligible hint", () -> ineligibleHint(vertx, softly, reference));
        scenario(softly, "report validator", () -> reportValidator(softly));
        softly.assertAll();
    }

    // --- Cases ---

    /**
     * Arm A. A row is claimed promptly through the notification. With the notifications suspended a committed row is
     * not claimed before the next poll, and an expired bounded row settles skipped.
     */
    private static void armA(Vertx vertx, SoftAssertions softly, Reference reference) {
        String label = "arm A";
        try (ClaimPathNode node = node(vertx, 32)) {
            // When a row is committed with the notification alive
            node.script("a-sent", true);
            Written sent = write(node, "a-sent", OPEN_BUDGET, null);
            Shape shape = observeSent(softly, label + " notified row", node, sent, "a-sent");
            // Then the notification claimed it before any poll could
            premise(softly, label + " notified row", node);
            reference.sent = shape;

            // And with the notifications suspended a row with no hint waits for the next poll
            node.suspendNotifications();
            node.script("a-missing", false);
            Written missing = write(node, "a-missing", OPEN_BUDGET, null);
            node.untilDatabaseReaches(node.databaseNow().plus(DWELL));
            expectUnclaimed(softly, label + " missing hint", node, missing, "a-missing");
            premise(softly, label + " missing hint", node);

            // And an expired bounded row is settled skipped when the relay next claims
            node.script("a-expired", false);
            Written expired = writeExpired(node, "a-expired", null);
            node.drain();
            reference.expired = observeSkipped(node, expired, "a-expired");
            softly.assertThat(reference.expired.skipReason())
                    .as(label + " expired row: skipped as expired")
                    .isEqualTo("EXPIRED");

            // Then every row is drained or classified, with no duplicate attempt or effect
            safety(softly, label, node, List.of("a-sent", "a-missing", "a-expired"));
        }
    }

    /**
     * Arm B on the same workload as arm A, with notifications alive: the hint and the notification both wake the
     * relay, and the claim is the same ordinary claim. With the notifications suspended a row written with no hint
     * waits for the next poll exactly as in arm A.
     */
    private static void armBWithNotifications(Vertx vertx, SoftAssertions softly, Reference reference) {
        String label = "arm B with notifications";
        try (ClaimPathNode node = node(vertx, 32)) {
            CommitHintFixture fixture = new CommitHintFixture(node.relay, 32);
            node.script("n-sent", true);
            Written sent = write(node, "n-sent", OPEN_BUDGET, fixture);
            Shape shape = observeSent(softly, label + " hinted row", node, sent, "n-sent");
            premise(softly, label + " hinted row", node);
            if (shape != null && reference.sent != null) {
                softly.assertThat(shape)
                        .as(label + ": the same claim generation and settlement as arm A")
                        .isEqualTo(sameCalls(reference.sent, shape));
            }

            node.suspendNotifications();
            node.script("n-missing", false);
            Written missing = write(node, "n-missing", OPEN_BUDGET, null);
            node.untilDatabaseReaches(node.databaseNow().plus(DWELL));
            expectUnclaimed(softly, label + " missing hint", node, missing, "n-missing");
            premise(softly, label + " missing hint", node);

            node.drain();
            safety(softly, label, node, List.of("n-sent", "n-missing"));
        }
    }

    /**
     * An eligible hinted row is claimed by the hinted relay, promptly, with notifications suspended and a long poll
     * interval, through the ordinary claim, with the same claim generation and settlement as in arm A.
     */
    private static void winningHint(Vertx vertx, SoftAssertions softly, Reference reference) {
        String label = "winning hint";
        try (ClaimPathNode node = node(vertx, 32)) {
            CommitHintFixture fixture = new CommitHintFixture(node.relay, 32);
            node.suspendNotifications();
            String nodeId = claimerOf(softly, label, node, node, "w-probe");
            node.script("w-hinted", true);

            // When a row is committed with a hint and nothing else can wake the relay
            Written hinted = write(node, "w-hinted", OPEN_BUDGET, fixture);

            // Then the hinted relay claims it promptly, before its first poll
            Shape shape =
                    observeSent(softly, label + " hinted row with notifications suspended", node, hinted, "w-hinted");
            premise(softly, label, node);
            if (shape != null) {
                softly.assertThat(lastClaimed.getString("claimed_by"))
                        .as(label + ": the hinted node holds the claim")
                        .isEqualTo(nodeId);
                Instant claimedAt = lastClaimed.getOffsetDateTime("claimed_at").toInstant();
                softly.assertThat(claimedAt.plus(LEASE))
                        .as(label + ": the lease of the claim runs out in the future")
                        .isAfter(node.databaseNow());
            }
            if (shape != null && reference.sent != null) {
                softly.assertThat(shape)
                        .as(label + ": the same claim generation and settlement as arm A")
                        .isEqualTo(sameCalls(reference.sent, shape));
            }
            softly.assertThat(fixture.queued())
                    .as(label + ": one hint was queued after the commit")
                    .isEqualTo(1L);
            softly.assertThat(fixture.dropped())
                    .as(label + ": no hint was dropped")
                    .isZero();

            node.drain();
            safety(softly, label, node, List.of("w-probe", "w-hinted"));
        }
    }

    /**
     * A second relay claims the hinted row first. The hinted relay, whose only slot is busy, then does nothing for it:
     * no second claim, no send, no attempt charged.
     */
    private static void losingRace(Vertx vertx, SoftAssertions softly, Reference reference) {
        String label = "losing race";
        Vertx other = Vertx.vertx();
        try (ClaimPathNode node = new ClaimPathNode(vertx, db, new Settings(POLL_MS, 1, true, true));
                ClaimPathNode rival = new ClaimPathNode(other, db, new Settings(POLL_MS, 32, false, false))) {
            CommitHintFixture fixture = new CommitHintFixture(node.relay, 1);
            node.suspendNotifications();
            rival.suspendNotifications();

            // Given the hinted relay's only slot held by another row
            node.script("l-blocker", true);
            Written blocker = write(node, "l-blocker", OPEN_BUDGET, null);
            node.wake();
            boolean busy = within(PROMPT, () -> node.enteredAt("l-blocker") != null);
            softly.assertThat(busy)
                    .as(label + ": the hinted relay holds the blocker")
                    .isTrue();

            // When the hinted row is committed and the second relay claims it first
            node.script("l-race", false);
            rival.script("l-race", true);
            Written race = write(node, "l-race", OPEN_BUDGET, fixture);
            softly.assertThat(fixture.queued() + fixture.dropped())
                    .as(label + ": the hint was offered after the commit")
                    .isEqualTo(1L);
            boolean claimed = withinAfter(() -> rival.wake(), PROMPT, () -> rival.enteredAt("l-race") != null);
            softly.assertThat(claimed)
                    .as(label + ": the second relay claimed the row")
                    .isTrue();
            Row claim = node.row(race.write().entryId());
            Row blocked = node.row(blocker.write().entryId());
            softly.assertThat(claim.getString("claimed_by"))
                    .as(label + ": another relay holds the claim")
                    .isNotNull()
                    .isNotEqualTo(blocked.getString("claimed_by"));
            UUID winnerGeneration = claim.getUUID("claim_generation");
            rival.release("l-race");
            ClaimPathNode.until(label + ": the winner to settle the row", () -> "PUBLISHED"
                    .equals(node.state(race.write().entryId())));

            // And then the hinted relay's slot frees and it takes a pass
            node.release("l-blocker");
            ClaimPathNode.until(label + ": the blocker to settle", () -> "PUBLISHED"
                    .equals(node.state(blocker.write().entryId())));
            node.wake();
            node.untilDatabaseReaches(node.databaseNow().plus(DWELL));

            // Then the hinted relay did nothing for the row
            Row settled = node.row(race.write().entryId());
            softly.assertThat(node.calls("l-race"))
                    .as(label + ": no send by the hinted relay")
                    .isZero();
            softly.assertThat(rival.calls("l-race"))
                    .as(label + ": one send by the winner")
                    .isEqualTo(1);
            softly.assertThat(node.effects("l-race") + rival.effects("l-race"))
                    .as(label + ": one effect")
                    .isEqualTo(1L);
            softly.assertThat(winnerGeneration)
                    .as(label + ": the winner held a claim generation")
                    .isNotNull();
            softly.assertThat(settled.getUUID("claim_generation"))
                    .as(label + ": no claim is left")
                    .isNull();
            if (reference.sent != null) {
                softly.assertThat(settled.getInteger("attempt"))
                        .as(label + ": no attempt charged beyond the winner's")
                        .isEqualTo(reference.sent.finalAttempt());
            }
            softly.assertThat(settled.getString("skip_reason"))
                    .as(label + ": not skipped")
                    .isNull();
            safety(softly, label, node, List.of("l-blocker", "l-race"));
        } finally {
            await(other.close());
        }
    }

    /**
     * A rival holds the claim on the target row while the hinted relay has spare capacity and is woken by a hint for
     * that row. The hinted relay must not claim it: the row stays with the rival, with the claim stamp unchanged,
     * until the rival settles it.
     */
    private static void heldLease(Vertx vertx, SoftAssertions softly, Reference reference) {
        String label = "held lease";
        Vertx other = Vertx.vertx();
        try (ClaimPathNode node = node(vertx, 32);
                ClaimPathNode rival = new ClaimPathNode(other, db, new Settings(POLL_MS, 32, false, false))) {
            CommitHintFixture fixture = new CommitHintFixture(node.relay, 32);
            node.suspendNotifications();
            rival.suspendNotifications();
            String nodeId = claimerOf(softly, label, node, node, "h-probe-node");
            String rivalId = claimerOf(softly, label, node, rival, "h-probe-rival");
            softly.assertThat(rivalId)
                    .as(label + ": the two relays have distinct ids")
                    .isNotEqualTo(nodeId);

            // Given the rival holding the claim on the target row
            node.script("h-target", false);
            rival.script("h-target", true);
            Written target = write(node, "h-target", OPEN_BUDGET, null);
            rival.wake();
            boolean claimed = within(PROMPT, () -> rival.enteredAt("h-target") != null);
            softly.assertThat(claimed).as(label + ": the rival claimed the row").isTrue();
            long id = target.write().entryId();
            Row before = node.row(id);
            softly.assertThat(before.getString("claimed_by"))
                    .as(label + ": the rival holds the claim")
                    .isEqualTo(rivalId);
            Instant stamp = before.getOffsetDateTime("claimed_at").toInstant();

            // When a hint for the row wakes the hinted relay, which has spare capacity
            fixture.afterCommit(List.of(id));
            node.untilDatabaseReaches(node.databaseNow().plus(DWELL));

            // Then the hinted relay does not take the row over
            Row after = node.row(id);
            softly.assertThat(after.getString("state"))
                    .as(label + ": the row is still being processed")
                    .isEqualTo("PROCESSING");
            softly.assertThat(after.getString("claimed_by"))
                    .as(label + ": the row stays with the rival")
                    .isEqualTo(rivalId);
            softly.assertThat(after.getOffsetDateTime("claimed_at").toInstant())
                    .as(label + ": the claim and its lease are unchanged")
                    .isEqualTo(stamp);
            softly.assertThat(after.getUUID("claim_generation"))
                    .as(label + ": the claim generation is unchanged")
                    .isEqualTo(before.getUUID("claim_generation"));
            softly.assertThat(node.calls("h-target"))
                    .as(label + ": the hinted relay sent nothing")
                    .isZero();
            softly.assertThat(fixture.queued())
                    .as(label + ": the hint was queued")
                    .isEqualTo(1L);

            rival.release("h-target");
            ClaimPathNode.until(label + ": the rival to settle the row", () -> "PUBLISHED".equals(node.state(id)));
            softly.assertThat(rival.calls("h-target") + node.calls("h-target"))
                    .as(label + ": exactly one send")
                    .isEqualTo(1);
            softly.assertThat(rival.effects("h-target") + node.effects("h-target"))
                    .as(label + ": exactly one effect")
                    .isEqualTo(1L);
            safety(softly, label, node, List.of("h-probe-node"));
        } finally {
            await(other.close());
        }
    }

    /** Has the claimer claim a fresh unhinted row written by the writer, and returns the claimer's relay id. */
    private static String claimerOf(
            SoftAssertions softly, String label, ClaimPathNode writer, ClaimPathNode claimer, String reference) {
        claimer.script(reference, true);
        Written probe = write(writer, reference, OPEN_BUDGET, null);
        claimer.wake();
        boolean entered = within(PROMPT, () -> claimer.enteredAt(reference) != null);
        softly.assertThat(entered)
                .as(label + ": the probe " + reference + " was claimed")
                .isTrue();
        long id = probe.write().entryId();
        String id0 = writer.row(id).getString("claimed_by");
        claimer.release(reference);
        ClaimPathNode.until(label + ": the probe to settle", () -> "PUBLISHED".equals(writer.state(id)));
        return id0;
    }

    /**
     * A rolled-back write, and a savepoint that is released and then rolled back with its transaction, produce no
     * hint and no send. A savepoint release is not a commit: the hint follows only the outer commit.
     */
    private static void rollbackAndSavepoint(Vertx vertx, SoftAssertions softly, Reference reference) {
        String label = "rollback and savepoint";
        try (ClaimPathNode node = node(vertx, 32)) {
            CommitHintFixture fixture = new CommitHintFixture(node.relay, 32);
            node.suspendNotifications();
            node.script("r-rolled", false);
            node.script("r-savepoint", false);
            node.script("r-released", true);

            // When a write is rolled back
            Seed rolledSeed = node.seed("r-rolled");
            CommitHintFixture.Write rolled = await(fixture.begin(node.pool));
            Written rolledRow = node.writeBounded(rolled, rolledSeed, OPEN_BUDGET);
            await(rolled.rollback());

            // And a savepoint is released and the outer transaction is then rolled back
            Seed savepointSeed = node.seed("r-savepoint");
            CommitHintFixture.Write nested = await(fixture.begin(node.pool));
            await(nested.savepoint("nested_savepoint"));
            Written nestedRow = node.writeBounded(nested, savepointSeed, OPEN_BUDGET);
            await(nested.release("nested_savepoint"));
            softly.assertThat(fixture.queued() + fixture.dropped())
                    .as(label + ": a savepoint release hints nothing")
                    .isZero();
            await(nested.rollback());

            // Then no row exists, no hint was queued and nothing was sent
            node.wake();
            node.untilDatabaseReaches(node.databaseNow().plus(DWELL));
            softly.assertThat(node.row(rolledRow.write().entryId()))
                    .as(label + ": the rolled-back row does not exist")
                    .isNull();
            softly.assertThat(node.row(nestedRow.write().entryId()))
                    .as(label + ": the row of the rolled-back savepoint does not exist")
                    .isNull();
            softly.assertThat(fixture.queued() + fixture.dropped())
                    .as(label + ": a rollback hints nothing")
                    .isZero();
            softly.assertThat(fixture.pending())
                    .as(label + ": no hint is pending")
                    .isEmpty();
            softly.assertThat(node.calls("r-rolled") + node.calls("r-savepoint"))
                    .as(label + ": nothing was sent")
                    .isZero();

            // And a savepoint released inside a transaction that then commits hints only after that commit
            Seed releasedSeed = node.seed("r-released");
            CommitHintFixture.Write committed = await(fixture.begin(node.pool));
            await(committed.savepoint("nested_savepoint"));
            Written released = node.writeBounded(committed, releasedSeed, OPEN_BUDGET);
            await(committed.release("nested_savepoint"));
            softly.assertThat(fixture.queued() + fixture.dropped())
                    .as(label + ": the release before the outer commit hints nothing")
                    .isZero();
            await(committed.commit());
            observeSent(softly, label + " row committed after its release", node, released, "r-released");
            softly.assertThat(fixture.queued())
                    .as(label + ": the outer commit hinted the row once")
                    .isEqualTo(1L);
            node.drain();
            safety(softly, label, node, List.of("r-released"));
            if (reference.sent == null) {
                softly.fail(label + ": no arm A reference to compare with");
            }
        }
    }

    /**
     * A hint for a row that is not eligible sends nothing: a row that is not yet due stays pending, and an expired
     * bounded row settles skipped exactly as in arm A.
     */
    private static void ineligibleHint(Vertx vertx, SoftAssertions softly, Reference reference) {
        String label = "ineligible hint";
        try (ClaimPathNode node = node(vertx, 32)) {
            CommitHintFixture fixture = new CommitHintFixture(node.relay, 32);
            node.suspendNotifications();
            node.script("i-notdue", false);
            node.script("i-expired", false);

            // When a row that is not yet due is hinted
            Seed seed = node.seed("i-notdue");
            CommitHintFixture.Write write = await(fixture.begin(node.pool));
            Written notDue = node.writeBounded(write, seed, OPEN_BUDGET);
            await(write.connection()
                    .preparedQuery("UPDATE outbox SET available_at = now() + interval '1 hour' WHERE id = $1")
                    .execute(io.vertx.sqlclient.Tuple.of(notDue.write().entryId())));
            await(write.commit());
            node.untilDatabaseReaches(node.databaseNow().plus(DWELL));

            // Then nothing is claimed or sent for it
            Row waiting = node.row(notDue.write().entryId());
            softly.assertThat(waiting.getString("state"))
                    .as(label + ": the row that is not yet due stays pending")
                    .isEqualTo("PENDING");
            softly.assertThat(waiting.getUUID("claim_generation"))
                    .as(label + ": no claim")
                    .isNull();
            softly.assertThat(waiting.getInteger("attempt"))
                    .as(label + ": no attempt charged")
                    .isZero();
            softly.assertThat(node.calls("i-notdue")).as(label + ": no send").isZero();

            // When an expired bounded row is hinted
            Written expired = writeExpired(node, "i-expired", fixture);
            boolean settled = within(
                    PROMPT, () -> "PUBLISHED".equals(node.state(expired.write().entryId())));
            softly.assertThat(settled)
                    .as(label + ": the hinted expired row settles promptly")
                    .isTrue();

            // Then it settles skipped as in arm A, with no send
            Shape shape = observeSkipped(node, expired, "i-expired");
            softly.assertThat(shape.skipReason())
                    .as(label + ": the expired row is skipped as expired")
                    .isEqualTo("EXPIRED");
            softly.assertThat(shape.calls())
                    .as(label + ": no send for the expired row")
                    .isZero();
            if (reference.expired != null) {
                softly.assertThat(shape)
                        .as(label + ": the expired row settles exactly as in arm A")
                        .isEqualTo(reference.expired);
            }
            node.drain();
            safety(softly, label, node, List.of("i-notdue", "i-expired"));
        }
    }

    // --- The report validator ---

    private static void reportValidator(SoftAssertions softly) throws IOException {
        List<JsonObject> passing = passingReport();
        softly.assertThat(passing)
                .as("validator: the passing fixture is complete")
                .hasSize(76);

        decideReports(softly, "incomplete report", incomplete(passing), Outcome.REJECTED, null);
        decideReports(softly, "missing record", without(passing, "steady-500", 3, "B"), Outcome.REJECTED, null);
        decideReports(softly, "duplicate record", withDuplicate(passing), Outcome.REJECTED, null);
        decideReports(
                softly,
                "skewed record",
                edit(passing, "steady-50", 2, "B", r -> r.getJsonObject("clock").put("skewedSamples", 2)),
                Outcome.REJECTED,
                null);
        decideReports(
                softly,
                "negative sample",
                edit(passing, "burst-10000", 1, "A", r -> r.getJsonObject("clock")
                        .put("negativeSamples", 1)),
                Outcome.REJECTED,
                null);
        decideReports(
                softly,
                "mixed revision",
                edit(passing, "writer-death", 4, "A", r -> r.put("sourceRevision", "fedcba9876543210")),
                Outcome.REJECTED,
                null);
        decideReports(
                softly,
                "undrained record",
                edit(passing, "third-relay", 6, "B", r -> r.put("drained", false)),
                Outcome.REJECTED,
                null);

        rejectUnmeasured(
                softly,
                "null fairness failure count",
                edit(passing, "steady-500", 3, "B", r -> r.getJsonObject("failures")
                        .putNull("fairness")),
                "fairness");
        rejectUnmeasured(
                softly,
                "null cost metric",
                edit(passing, "burst-10000", 2, "A", r -> r.putNull("queriesPerRow")),
                "queriesPerRow");
        rejectUnmeasured(
                softly,
                "null latency metric",
                edit(passing, "steady-50", 4, "B", r -> r.getJsonObject("latencyMs")
                        .getJsonObject("senderEntry")
                        .putNull("p99")),
                "p99");

        rejectWith(
                softly,
                "non-finite latency",
                edit(passing, "steady-50", 3, "A", r -> r.getJsonObject("latencyMs")
                        .getJsonObject("senderEntry")
                        .put("p99", Double.POSITIVE_INFINITY)),
                REVISION,
                "non-finite latency");
        rejectWith(
                softly,
                "non-finite failure count",
                edit(passing, "steady-500", 2, "B", r -> r.getJsonObject("failures")
                        .put("safety", Double.NaN)),
                REVISION,
                "non-finite failure count");
        rejectWith(
                softly,
                "non-finite clock value",
                edit(passing, "burst-10000", 5, "A", r -> r.getJsonObject("clock")
                        .put("uncertaintyMs", Double.POSITIVE_INFINITY)),
                REVISION,
                "non-finite clock");
        rejectWith(softly, "null expected revision", passing, null, "source revision");
        rejectWith(softly, "blank expected revision", passing, "  ", "source revision");
        rejectWith(
                softly,
                "null revision in a record",
                edit(passing, "steady-50", 1, "A", r -> r.putNull("sourceRevision")),
                REVISION,
                "sourceRevision");
        rejectWith(
                softly,
                "no committed row in a measured cell",
                edit(passing, "steady-500", 4, "B", r -> r.put("committed", 0).put("completed", 0)),
                REVISION,
                "committed no row");
        rejectWith(
                softly,
                "offered fewer than committed",
                everyPairOf(passing, "burst-10000", 2, r -> r.put("offered", 500)),
                REVISION,
                "offered fewer");
        rejectWith(
                softly,
                "unequal offered within a pair",
                edit(passing, "writer-death", 3, "B", r -> r.put("offered", r.getInteger("offered") + 100)),
                REVISION,
                "unequal");
        rejectWith(
                softly,
                "even order on an odd pair",
                everyPairOf(passing, "steady-50", 1, r -> r.put("order", "BA")),
                REVISION,
                "must be AB");
        rejectWith(
                softly,
                "odd order on an even pair",
                everyPairOf(passing, "steady-500", 2, r -> r.put("order", "AB")),
                REVISION,
                "must be BA");
        failSafety(
                softly,
                "expired control that sent",
                edit(passing, "expired", 1, "B", r -> r.put("completed", 10).put("suppressed", 90)),
                "expired");
        failSafety(
                softly,
                "rolled-back control that committed",
                edit(passing, "rolled-back", 1, "A", r -> r.put("committed", 10).put("suppressed", 10)),
                "rolled-back");
        failSafety(
                softly,
                "rolled-back control that sent",
                edit(passing, "rolled-back", 1, "B", r -> r.put("committed", 10)
                        .put("completed", 10)
                        .put("distinctEffects", 10)),
                "rolled-back");

        decideReports(softly, "report meeting every threshold", passing, Outcome.REVIEW_ONLY, null);

        decideReports(
                softly,
                "latency gain too small",
                everyPair(passing, "steady-50", "B", r -> scaleSenderP99(r, 1.8)),
                Outcome.FAILED,
                Family.LATENCY);
        decideReports(
                softly,
                "clock uncertainty",
                edit(passing, "steady-500", 2, "A", r -> r.getJsonObject("clock")
                        .put("uncertaintyMs", 0.6)),
                Outcome.FAILED,
                Family.CLOCK);
        decideReports(
                softly,
                "throughput loss",
                everyPair(passing, "burst-10000", "B", r -> scale(r, "throughputPerSecond", 0.9)),
                Outcome.FAILED,
                Family.THROUGHPUT);
        decideReports(
                softly,
                "database cost rise",
                everyPair(passing, "steady-500", "B", r -> scale(r, "dbCpuPerCommittedRow", 1.2)),
                Outcome.FAILED,
                Family.DB_CPU);
        decideReports(
                softly,
                "query rise",
                everyPair(passing, "steady-50", "B", r -> scale(r, "queriesPerRow", 1.2)),
                Outcome.FAILED,
                Family.QUERIES);
        decideReports(
                softly,
                "ordinary traffic slower",
                everyPair(passing, "steady-500", "B", r -> scale(r, "ordinaryP99Ms", 1.2)),
                Outcome.FAILED,
                Family.ORDINARY);
        decideReports(
                softly,
                "recovery backlog worse",
                everyPair(passing, "writer-death", "B", r -> r.put("recoveryBacklogAfter60s", 40)),
                Outcome.FAILED,
                Family.RECOVERY);
        decideReports(
                softly,
                "duplicate attempt",
                edit(passing, "third-relay", 3, "B", r -> r.put("duplicateAttempts", 1)),
                Outcome.FAILED,
                Family.DUPLICATES);
        decideReports(
                softly,
                "safety failure",
                edit(passing, "listener-disconnected", 5, "B", r -> r.getJsonObject("failures")
                        .put("safety", 1)),
                Outcome.FAILED,
                Family.SAFETY);
    }

    /** Decides a report and checks the outcome, the failed family and that the default is retained. */
    private static void decideReports(
            SoftAssertions softly, String name, List<JsonObject> report, Outcome outcome, Family family) {
        String label = "validator " + name;
        try {
            Decision decision = ClaimLatencyReportValidator.decide(report, REVISION, SEED);
            softly.assertThat(decision.outcome()).as(label + ": outcome").isEqualTo(outcome);
            softly.assertThat(decision.retained())
                    .as(label + ": the default is retained, whatever the outcome")
                    .isEqualTo(Strategy.NOTIFICATION_WITH_POLLING);
            if (family != null) {
                softly.assertThat(decision.failed())
                        .as(label + ": the failed family")
                        .contains(family);
            } else {
                softly.assertThat(decision.failed())
                        .as(label + ": no family is named")
                        .isEmpty();
            }
            if (outcome == Outcome.REJECTED) {
                softly.assertThat(decision.problems())
                        .as(label + ": the reason")
                        .isNotEmpty();
            }
        } catch (RuntimeException failure) {
            softly.fail(label + ": the validator could not decide: " + failure);
        }
    }

    /** Both arms of one pair of a cell. */
    private static List<JsonObject> everyPairOf(
            List<JsonObject> report, String cell, int pair, Consumer<JsonObject> change) {
        List<JsonObject> copy = copy(report);
        copy.stream()
                .filter(record -> cell.equals(record.getString("cell")) && pair == record.getInteger("pair"))
                .forEach(change);
        return copy;
    }

    /** The report is rejected, with the default retained, and the reasons name the problem. */
    private static void rejectWith(
            SoftAssertions softly, String name, List<JsonObject> report, String revision, String phrase) {
        String label = "validator " + name;
        try {
            Decision decision = ClaimLatencyReportValidator.decide(report, revision, SEED);
            softly.assertThat(decision.outcome()).as(label + ": outcome").isEqualTo(Outcome.REJECTED);
            softly.assertThat(decision.retained())
                    .as(label + ": the default is retained")
                    .isEqualTo(Strategy.NOTIFICATION_WITH_POLLING);
            softly.assertThat(String.join("\n", decision.problems()))
                    .as(label + ": the reason names the problem")
                    .contains(phrase);
        } catch (RuntimeException failure) {
            softly.fail(label + ": the validator could not decide: " + failure);
        }
    }

    /** A control that breaks its own definition is a safety violation: FAILED with SAFETY, the default retained. */
    private static void failSafety(SoftAssertions softly, String name, List<JsonObject> report, String phrase) {
        String label = "validator " + name;
        try {
            Decision decision = ClaimLatencyReportValidator.decide(report, REVISION, SEED);
            softly.assertThat(decision.outcome()).as(label + ": outcome").isEqualTo(Outcome.FAILED);
            softly.assertThat(decision.failed())
                    .as(label + ": the failed family")
                    .contains(Family.SAFETY);
            softly.assertThat(decision.retained())
                    .as(label + ": the default is retained")
                    .isEqualTo(Strategy.NOTIFICATION_WITH_POLLING);
            softly.assertThat(String.join("\n", decision.problems()))
                    .as(label + ": the reason names the control")
                    .contains(phrase);
        } catch (RuntimeException failure) {
            softly.fail(label + ": the validator could not decide: " + failure);
        }
    }

    /** A metric present as JSON null is unmeasured: missing evidence, so the report is rejected and names it. */
    private static void rejectUnmeasured(SoftAssertions softly, String name, List<JsonObject> report, String metric) {
        String label = "validator " + name;
        decideReports(softly, name, report, Outcome.REJECTED, null);
        try {
            Decision decision = ClaimLatencyReportValidator.decide(report, REVISION, SEED);
            softly.assertThat(String.join("\n", decision.problems()))
                    .as(label + ": the reason names the unmeasured metric")
                    .contains(metric);
        } catch (RuntimeException failure) {
            softly.fail(label + ": the validator could not decide: " + failure);
        }
    }

    private static List<JsonObject> passingReport() throws IOException {
        try (InputStream in = DeadlineLatencyIT.class.getResourceAsStream(REPORT)) {
            Objects.requireNonNull(in, REPORT);
            JsonArray array = new JsonArray(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            List<JsonObject> records = new ArrayList<>();
            for (int index = 0; index < array.size(); index++) {
                records.add(array.getJsonObject(index));
            }
            return records;
        }
    }

    private static List<JsonObject> copy(List<JsonObject> report) {
        return new ArrayList<>(report.stream().map(JsonObject::copy).toList());
    }

    private static List<JsonObject> incomplete(List<JsonObject> report) {
        return copy(report).subList(0, report.size() / 2);
    }

    private static boolean matches(JsonObject record, String cell, int pair, String arm) {
        return cell.equals(record.getString("cell"))
                && pair == record.getInteger("pair")
                && arm.equals(record.getString("arm"));
    }

    private static List<JsonObject> without(List<JsonObject> report, String cell, int pair, String arm) {
        List<JsonObject> copy = copy(report);
        copy.removeIf(record -> matches(record, cell, pair, arm));
        return copy;
    }

    private static List<JsonObject> withDuplicate(List<JsonObject> report) {
        List<JsonObject> copy = copy(report);
        copy.add(copy.getFirst().copy());
        return copy;
    }

    private static List<JsonObject> edit(
            List<JsonObject> report, String cell, int pair, String arm, Consumer<JsonObject> change) {
        List<JsonObject> copy = copy(report);
        copy.stream().filter(record -> matches(record, cell, pair, arm)).forEach(change);
        return copy;
    }

    private static List<JsonObject> everyPair(
            List<JsonObject> report, String cell, String arm, Consumer<JsonObject> change) {
        List<JsonObject> copy = copy(report);
        copy.stream()
                .filter(record -> cell.equals(record.getString("cell")) && arm.equals(record.getString("arm")))
                .forEach(change);
        return copy;
    }

    private static void scale(JsonObject record, String member, double factor) {
        record.put(member, record.getDouble(member) * factor);
    }

    /** Raises the sender-entry p99 so that the arm's gain over arm A shrinks to the stated divisor of its size. */
    private static void scaleSenderP99(JsonObject record, double factor) {
        JsonObject sender = record.getJsonObject("latencyMs").getJsonObject("senderEntry");
        sender.put("p99", sender.getDouble("p99") * factor);
    }

    // --- Writing and observing ---

    private static ClaimPathNode node(Vertx vertx, int batchSize) {
        return new ClaimPathNode(vertx, db, new Settings(POLL_MS, batchSize, true, true));
    }

    /** Seeds a visit and writes its open bounded row in one outer transaction, hinted when a fixture is given. */
    private static Written write(ClaimPathNode node, String reference, Duration budget, CommitHintFixture fixture) {
        Seed seed = node.seed(reference);
        CommitHintFixture.Write write =
                await(fixture == null ? CommitHintFixture.beginUnhinted(node.pool) : fixture.begin(node.pool));
        Written written = node.writeBounded(write, seed, budget);
        await(write.commit());
        stamps.put(written.write().entryId(), write.databaseTimeBeforeCommit());
        return written;
    }

    /** The database time stamped before the commit of each row, by row id. */
    private static final java.util.concurrent.ConcurrentMap<Long, Instant> stamps =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Seeds a visit, writes its bounded row with a short budget and commits only once the row is past its cutoff. */
    private static Written writeExpired(ClaimPathNode node, String reference, CommitHintFixture fixture) {
        Seed seed = node.seed(reference);
        CommitHintFixture.Write write =
                await(fixture == null ? CommitHintFixture.beginUnhinted(node.pool) : fixture.begin(node.pool));
        Written written = node.writeBounded(write, seed, SHORT_BUDGET);
        node.untilDatabaseReaches(written.write().expiresAt().plusMillis(200));
        await(write.commit());
        stamps.put(written.write().entryId(), write.databaseTimeBeforeCommit());
        return written;
    }

    private static Shape observeSent(
            SoftAssertions softly, String label, ClaimPathNode node, Written written, String reference) {
        return observeSentRow(softly, label, node, written, reference);
    }

    /**
     * Waits for the sender's entry, reads the claim while the call is held at the target, lets it answer and reads the
     * settlement. Returns {@code null} when the row was not claimed promptly.
     */
    private static Shape observeSentRow(
            SoftAssertions softly, String label, ClaimPathNode node, Written written, String reference) {
        long id = written.write().entryId();
        boolean entered = within(PROMPT, () -> node.enteredAt(reference) != null);
        softly.assertThat(entered)
                .as(label + ": the row was claimed and sent promptly, before the first poll")
                .isTrue();
        if (!entered) {
            node.release(reference);
            return null;
        }
        Row claimed = node.row(id);
        lastClaimed = claimed;
        Instant at = node.enteredAt(reference);
        Instant stamp = stamps.get(id);
        softly.assertThat(at)
                .as(label + ": the send is at database time before the cutoff")
                .isBefore(written.write().expiresAt());
        if (stamp != null) {
            softly.assertThat(Duration.between(stamp, at))
                    .as(label + ": the commit-to-sender latency is not negative and below the polling interval")
                    .isGreaterThanOrEqualTo(Duration.ZERO)
                    .isLessThan(PROMPT);
        }
        String stateWhileClaimed = claimed.getString("state");
        boolean generation = claimed.getUUID("claim_generation") != null;
        boolean beforeCutoff = claimed.getOffsetDateTime("claimed_at")
                .toInstant()
                .isBefore(claimed.getOffsetDateTime("expires_at").toInstant());
        node.release(reference);
        ClaimPathNode.until(label + ": the row to settle", () -> "PUBLISHED".equals(node.state(id)));
        Row settled = node.row(id);
        return new Shape(
                stateWhileClaimed,
                generation,
                beforeCutoff,
                settled.getString("state"),
                settled.getInteger("attempt"),
                settled.getString("skip_reason"),
                settled.getUUID("claim_generation") != null,
                node.calls(reference),
                node.effects(reference));
    }

    /** Reads the settlement of a row the relay skipped, after waiting for it to settle. */
    private static Shape observeSkipped(ClaimPathNode node, Written written, String reference) {
        long id = written.write().entryId();
        ClaimPathNode.until("the expired row to settle", () -> "PUBLISHED".equals(node.state(id)));
        Row settled = node.row(id);
        return new Shape(
                "none",
                false,
                false,
                settled.getString("state"),
                settled.getInteger("attempt"),
                settled.getString("skip_reason"),
                settled.getUUID("claim_generation") != null,
                node.calls(reference),
                node.effects(reference));
    }

    /** A committed row with no wake-up is still pending, unclaimed and unsent once the dwell has passed. */
    private static void expectUnclaimed(
            SoftAssertions softly, String label, ClaimPathNode node, Written written, String reference) {
        Row row = node.row(written.write().entryId());
        softly.assertThat(row.getString("state"))
                .as(label + ": the committed row is not claimed before the next poll")
                .isEqualTo("PENDING");
        softly.assertThat(row.getUUID("claim_generation"))
                .as(label + ": no claim")
                .isNull();
        softly.assertThat(node.calls(reference)).as(label + ": no send").isZero();
    }

    /** The first poll has not been reached, so a claim so far came from a notification or a hint. */
    private static void premise(SoftAssertions softly, String label, ClaimPathNode node) {
        softly.assertThat(node.databaseNow())
                .as(label + ": the relay's first poll was not reached, so no poll explains the claim")
                .isBefore(node.relayStartedAt().plusMillis(POLL_MS));
    }

    /** Every bounded row is drained or classified, nothing was sent twice or after its cutoff, no claim is left. */
    private static void safety(SoftAssertions softly, String label, ClaimPathNode node, List<String> references) {
        softly.assertThat(node.unclassified())
                .as(label + ": every row is drained or classified")
                .isZero();
        softly.assertThat(node.rows("SELECT count(*) AS n FROM outbox WHERE state = 'PROCESSING'")
                        .getFirst()
                        .getLong("n"))
                .as(label + ": no claim is left")
                .isZero();
        for (String reference : references) {
            softly.assertThat(node.calls(reference))
                    .as(label + ": " + reference + " has no duplicate attempt")
                    .isLessThanOrEqualTo(1);
            softly.assertThat(node.effects(reference))
                    .as(label + ": " + reference + " has no duplicate effect")
                    .isEqualTo((long) node.calls(reference));
        }
    }

    /** The calls and effects of a case belong to the case; the rest of the shape is the comparison. */
    private static Shape sameCalls(Shape expected, Shape actual) {
        return new Shape(
                expected.stateWhileClaimed(),
                expected.generationWhileClaimed(),
                expected.claimedBeforeCutoff(),
                expected.finalState(),
                expected.finalAttempt(),
                expected.skipReason(),
                expected.generationAfterSettlement(),
                actual.calls(),
                actual.effects());
    }

    // --- Waiting ---

    private static boolean within(Duration limit, BooleanSupplier predicate) {
        long end = System.nanoTime() + limit.toNanos();
        while (true) {
            if (predicate.getAsBoolean()) return true;
            if (System.nanoTime() >= end) return false;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static boolean withinAfter(Runnable action, Duration limit, BooleanSupplier predicate) {
        action.run();
        return within(limit, predicate);
    }

    private interface Body {
        void run() throws Exception;
    }

    /** Runs one case and reports a case that cannot finish without hiding the others. */
    private static void scenario(SoftAssertions softly, String name, Body body) throws SQLException {
        AdmissionRig.clean(db);
        try {
            body.run();
        } catch (AssertionError | Exception failure) {
            softly.fail(name + ": the case could not finish: " + describe(failure), failure);
        }
    }

    /** The messages of a failure and its causes, so that a case that cannot finish says why. */
    private static String describe(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (text.length() > 0) text.append(" <- ");
            text.append(cause.getClass().getSimpleName()).append(": ").append(cause.getMessage());
        }
        return text.toString();
    }
}
