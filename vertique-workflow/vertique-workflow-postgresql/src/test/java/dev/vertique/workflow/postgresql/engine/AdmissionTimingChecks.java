// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.engine.AdmissionBarriers.Hold;
import dev.vertique.workflow.postgresql.engine.AdmissionBarriers.Notifications;
import dev.vertique.workflow.postgresql.engine.AdmissionBarriers.Stall;
import dev.vertique.workflow.postgresql.engine.AdmissionRig.Visit;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The timing of the guarded admission of a bounded call, through the real executor, the real outbox and the real
 * PostgreSQL parcel path: which side of the cutoff a visit lands on when time passes while its write waits, what a
 * commit that becomes visible after the cutoff holds, and which cap, the cutoff or the budget, ends the wait.
 *
 * <p>Time is the database's own wherever a scenario can wait for it. Two scenarios need an exact sample, an equality
 * at the predicate that no real clock can hit, and read it from the controlled clock of {@link AdmissionClock}, which
 * only the node under test resolves and which is unpinned as soon as the write is decided. Every block is installed
 * before the visit starts, observed from outside, and waited for through the instance's progress check, so that a
 * refused visit fails with its stored error and never waits for a block it cannot reach.
 *
 * <p>A visit that waits is read while it still waits. The timeout of a short budget, or of a commit that becomes
 * visible after the cutoff, is already due the moment it exists, so the execution lock of the instance is queued
 * for from the test, behind the writing transaction, and holds the executor back until the evidence is read. The
 * timeout is then let go and taken, which keeps the control meaningful after the activation.
 */
final class AdmissionTimingChecks {

    private static final Duration BUDGET = Duration.ofSeconds(30);
    private static final Duration ONE_MS = Duration.ofMillis(1);
    private static final Duration OVERSIZED = Duration.ofMillis(Long.MAX_VALUE);
    private static final Duration MICRO = Duration.of(1, ChronoUnit.MICROS);

    /** A cutoff no scenario reaches. */
    private static final Duration FAR = Duration.ofMinutes(10);

    private static final long STALL_KEY = 7_302_071L;

    private AdmissionTimingChecks() {}

    // --- Resume after the workers were stopped ---

    /**
     * A visit submitted while no worker runs and resumed at the cutoff, with a sample that equals it, and after it, by
     * the database clock, only takes the elapsed route and creates nothing.
     */
    static void resumeOffline(Vertx vertx, PostgresContainer db) throws Exception {
        try (AdmissionRig rig = new AdmissionRig(vertx, db, true, false)) {
            WorkflowInstanceId ordinary = rig.startOrdinary("P7-ordinary");
            rig.progress(ordinary, "ordinary dispatch", () -> "WAITING".equals(rig.status(ordinary)));
            assertThat(rig.history(ordinary)).isEqualTo(ParcelFixture.HISTORY_BEFORE_REPLY);
        }
        AdmissionRig.reset(db);

        // A far cutoff leaves enough time to admit the bounded call.
        try (AdmissionRig rig = new AdmissionRig(vertx, db, true, false)) {
            Instant deadline = ahead(rig, FAR);
            WorkflowInstanceId id = rig.start("P7-resume-control", deadline, BUDGET);
            admitted(rig, id);
            rig.assertAdmitted(id, deadline, BUDGET);
        }
        AdmissionRig.reset(db);

        resumeAtTheCutoff(vertx, db);
        AdmissionRig.reset(db);

        resumeAfterTheCutoff(vertx, db);
        AdmissionRig.reset(db);
    }

    /** The worker's one sample at the guarded write equals the cutoff exactly. */
    private static void resumeAtTheCutoff(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-resume-at";
        try (AdmissionClock clock = AdmissionClock.install(db);
                AdmissionRig submitter = new AdmissionRig(vertx, db, false, false)) {
            Instant deadline = ahead(submitter, FAR);
            WorkflowInstanceId id = submitter.start(reference, deadline, BUDGET);
            assertUnclaimedStart(submitter, id);

            // The worker is up and idle, and the instance is locked by the test, until its sample is pinned
            try (Hold lock = Hold.instance(submitter, id)) {
                AdmissionRig.until("the test to hold the instance lock", lock::granted);
                try (AdmissionRig worker = new AdmissionRig(vertx, db, true, true, clock.options())) {
                    clock.assertBound(worker);
                    clock.pin(deadline);
                    try {
                        lock.release();
                        elapsed(worker, id);
                    } finally {
                        clock.unpin();
                    }
                    assertThat(clock.reads())
                            .as("the guarded write read the controlled clock")
                            .isPositive();
                    assertOnlyExpiredRow(worker);
                    assertThat(AdmissionRig.instant(worker.outbox(id), "published_at"))
                            .as("the row is settled at the sample that equals the cutoff")
                            .isEqualTo(deadline);
                    assertThat(worker.service().calls(reference)).as("no send").isEmpty();
                }
            }
        }
    }

    /** The worker resumes a full second after the cutoff by the database's own clock. */
    private static void resumeAfterTheCutoff(Vertx vertx, PostgresContainer db) {
        String reference = "P7-resume-after";
        try (AdmissionRig submitter = new AdmissionRig(vertx, db, false, false)) {
            Instant deadline = ahead(submitter, Duration.ofSeconds(3));
            WorkflowInstanceId id = submitter.start(reference, deadline, BUDGET);
            assertUnclaimedStart(submitter, id);
            awaitReached(submitter, deadline.plusSeconds(1));
            try (AdmissionRig worker = new AdmissionRig(vertx, db, true, true)) {
                elapsed(worker, id);
                assertOnlyExpiredRow(worker);
                assertThat(worker.service().calls(reference)).as("no send").isEmpty();
            }
        }
    }

    // --- Cross the cutoff while a write waits ---

    /**
     * A write that waits across its cutoff, on the table lock before its sample, in the insert after its sample and
     * as a final sample that equals the cutoff, lands on the elapsed route and leaves nothing behind. A stall that
     * ends before the cutoff admits the visit with a time that follows it, and a busy executor re-enters after the
     * cutoff.
     */
    static void crossCutoff(Vertx vertx, PostgresContainer db) throws Exception {
        stallShorterThanTheBudget(vertx, db);
        AdmissionRig.reset(db);

        lockOutlastsTheCutoff(vertx, db);
        AdmissionRig.reset(db);

        insertStallOutlastsTheCutoff(vertx, db);
        AdmissionRig.reset(db);

        finalReadingAtTheCutoff(vertx, db);
        AdmissionRig.reset(db);

        busyExecutorReenters(vertx, db);
        AdmissionRig.reset(db);
    }

    /** The control: a stall in the insert longer than a 1 ms budget but over before the cutoff admits the visit. */
    private static void stallShorterThanTheBudget(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-stall-short";
        try (AdmissionRig rig = new AdmissionRig(vertx, db, true, false);
                Stall stall = Stall.onOutbox(db, STALL_KEY, reference)) {
            Instant deadline = ahead(rig, FAR);
            WorkflowInstanceId id = startPaused(rig, reference, deadline, ONE_MS);
            rig.resumeExecutor();
            rig.progress(id, "the admission to stall in the insert", stall::blocked);
            Instant stalledAt = rig.now();
            assertNothingDurable(rig);
            awaitReached(rig, stalledAt.plusMillis(200));

            try (Hold gate = Hold.instance(rig, id)) {
                AdmissionRig.until("the instance lock to queue behind the stalled segment", gate::queued);
                Instant released = rig.now();
                stall.release();
                AdmissionRig.until("the segment to commit and pass the lock on", gate::granted);

                Visit visit = rig.assertAdmitted(id, deadline, ONE_MS);
                assertThat(visit.admittedAt())
                        .as("the admission time follows the end of the stall")
                        .isAfterOrEqualTo(released);
                assertThat(visit.expiresAt())
                        .as("the budget counts from that time")
                        .isEqualTo(visit.admittedAt().plus(ONE_MS));
                assertThat(stall.reached())
                        .as("the insert reached the stall once")
                        .isEqualTo(1);
                assertTimeoutHeldBack(rig, id, visit);
            }
            rig.progress(id, "the timeout to be taken once the lock is free", () -> "COMPLETED".equals(rig.status(id)));
            assertThat(rig.state(id).getString("result")).isEqualTo("noReply");
        }
    }

    /** The transaction began before the cutoff, waits on the outbox table lock and is released after it. */
    private static void lockOutlastsTheCutoff(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-lock-past";
        try (AdmissionRig rig = new AdmissionRig(vertx, db, true, false);
                Notifications notifications = Notifications.listen(vertx, db)) {
            Instant deadline = ahead(rig, Duration.ofSeconds(6));
            WorkflowInstanceId id = startPaused(rig, reference, deadline, BUDGET);
            try (Hold lock = Hold.table(rig)) {
                AdmissionRig.until("the test to hold the table lock", lock::granted);
                rig.resumeExecutor();
                AtomicReference<Instant> began = new AtomicReference<>();
                rig.progress(id, "the admission to wait for the outbox table lock", () -> {
                    began.set(transactionStart(rig, lock));
                    return began.get() != null;
                });
                assertThat(began.get())
                        .as("the blocked transaction began before the cutoff")
                        .isBefore(deadline);
                awaitReached(rig, deadline);
                lock.release();
            }
            elapsed(rig, id);
            assertOnlyExpiredRow(rig);
            notifications.assertAnnounced(rig, rig.outbox(id).getLong("id"));
        }
    }

    /** The insert itself stalls past the cutoff, after its own sample was before it. */
    private static void insertStallOutlastsTheCutoff(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-insert-past";
        try (AdmissionRig rig = new AdmissionRig(vertx, db, true, false);
                Stall stall = Stall.onOutbox(db, STALL_KEY, reference);
                Notifications notifications = Notifications.listen(vertx, db)) {
            Instant deadline = ahead(rig, Duration.ofSeconds(6));
            WorkflowInstanceId id = startPaused(rig, reference, deadline, BUDGET);
            rig.resumeExecutor();
            rig.progress(id, "the admission to stall in the insert", stall::blocked);
            assertThat(rig.now()).as("the stall began before the cutoff").isBefore(deadline);
            assertNothingDurable(rig);
            awaitReached(rig, deadline);
            stall.release();

            elapsed(rig, id);
            assertThat(stall.reached()).as("the insert did reach the stall").isEqualTo(1);
            assertOnlyExpiredRow(rig);
            notifications.assertAnnounced(rig, rig.outbox(id).getLong("id"));
        }
    }

    /** The reading after the insert is the instant before the cutoff and then the cutoff itself. */
    private static void finalReadingAtTheCutoff(Vertx vertx, PostgresContainer db) throws Exception {
        try (AdmissionClock clock = AdmissionClock.install(db);
                AdmissionRig rig = new AdmissionRig(vertx, db, true, false, clock.options())) {
            clock.assertBound(rig);
            Instant deadline = ahead(rig, FAR);

            // Control: a final reading a microsecond before the cutoff is admitted with that time
            Visit before = finalReading(rig, clock, "P7-final-before", deadline, deadline.minus(MICRO), true);
            assertThat(before.admittedAt()).isEqualTo(deadline.minus(MICRO));
            assertThat(before.expiresAt()).isEqualTo(deadline);

            // The same reading at the cutoff is not before it
            finalReading(rig, clock, "P7-final-at", deadline, deadline, false);
        }
    }

    private static Visit finalReading(
            AdmissionRig rig,
            AdmissionClock clock,
            String reference,
            Instant deadline,
            Instant finalReading,
            boolean admits)
            throws SQLException {
        long before = clock.reads();
        WorkflowInstanceId id = startPaused(rig, reference, deadline, BUDGET);
        clock.advanceOnInsert(reference, finalReading);
        clock.pin(deadline.minus(MICRO.multipliedBy(2)));
        rig.resumeExecutor();
        try {
            if (admits) {
                admitted(rig, id);
                return rig.assertAdmitted(id, deadline, BUDGET);
            }
            elapsed(rig, id);
            assertThat(rig.rows("SELECT count(*) AS n FROM outbox WHERE payload->>'reference' = $1", reference)
                            .getFirst()
                            .getLong("n"))
                    .as("the one row of the visit is stored settled")
                    .isOne();
            assertThat(AdmissionRig.instant(rig.outbox(id), "published_at"))
                    .as("the row is settled at the final reading")
                    .isEqualTo(finalReading);
            return null;
        } finally {
            clock.unpin();
            assertThat(clock.reads())
                    .as("both readings came from the controlled clock")
                    .isGreaterThan(before);
        }
    }

    /**
     * An executor that finds the instance locked yields without claiming, and takes the visit after the cutoff once the
     * lock is free. The claim only tries the execution lock, so the node counts its attempts that find the lock of the
     * test held: those are the proof that the executor met it before the cutoff and kept the start unclaimed.
     */
    private static void busyExecutorReenters(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-busy";
        try (AdmissionClock clock = AdmissionClock.install(db);
                AdmissionRig rig = new AdmissionRig(vertx, db, true, false, clock.options())) {
            clock.assertLockBound(rig);
            Instant deadline = ahead(rig, Duration.ofSeconds(4));
            WorkflowInstanceId id = startPaused(rig, reference, deadline, BUDGET);
            try (Hold lock = Hold.instance(rig, id)) {
                AdmissionRig.until("the test to hold the instance lock", lock::granted);
                clock.watchHeldLock(lock.pid());
                assertThat(clock.busyAttempts())
                        .as("no attempt before the executor runs")
                        .isZero();
                rig.resumeExecutor();
                rig.progress(id, "the executor to meet the held instance lock", () -> busyAttempts(clock) > 0);
                assertThat(rig.now())
                        .as("the executor met the lock before the cutoff")
                        .isBefore(deadline);
                assertUnclaimedStart(rig, id);
                awaitReached(rig, deadline);
                assertThat(decided(rig.status(id)))
                        .as("a busy executor does not run the segment")
                        .isFalse();
                assertUnclaimedStart(rig, id);
                assertNothingDurable(rig);
            }
            elapsed(rig, id);
            assertOnlyExpiredRow(rig);
        }
    }

    // --- Commit after the cutoff ---

    /**
     * A write admitted one millisecond before the cutoff whose commit is held until after it becomes visible as a
     * whole, with the cutoff as its expiry, and nothing is sent before the commit.
     */
    static void commitAtBoundary(Vertx vertx, PostgresContainer db) throws Exception {
        heldCommitOneMillisecondBefore(vertx, db);
        AdmissionRig.reset(db);

        heldCommitWithARelay(vertx, db);
        AdmissionRig.reset(db);
    }

    private static void heldCommitOneMillisecondBefore(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-commit-ms";
        try (AdmissionClock clock = AdmissionClock.install(db);
                ParcelCommitBarrier barrier = new ParcelCommitBarrier(db, reference);
                AdmissionRig rig = new AdmissionRig(vertx, db, true, false, clock.options())) {
            clock.assertBound(rig);
            Instant deadline = ahead(rig, Duration.ofSeconds(5));
            WorkflowInstanceId id = startPaused(rig, reference, deadline, BUDGET);
            clock.pin(deadline.minus(ONE_MS));
            rig.resumeExecutor();
            try {
                rig.progress(id, "the admission commit to wait at the barrier", barrier::commitIsBlocked);
            } finally {
                clock.unpin();
            }
            assertNothingDurable(rig);
            assertThat(rig.status(id))
                    .as("no progress is visible before the commit")
                    .isNotEqualTo("WAITING");
            awaitReached(rig, deadline.plusMillis(1));

            try (Hold gate = Hold.instance(rig, id)) {
                AdmissionRig.until("the instance lock to queue behind the held commit", gate::queued);
                barrier.release();
                AdmissionRig.until("the commit to finish and pass the lock on", gate::granted);

                Visit visit = rig.assertAdmitted(id, deadline, BUDGET);
                assertThat(visit.admittedAt()).isEqualTo(deadline.minus(ONE_MS));
                assertThat(visit.expiresAt()).isEqualTo(deadline);
                assertThat(barrier.sameTransaction())
                        .as("the wait, the timer and the progress were written by the transaction of the row")
                        .containsExactly(true, true, true);
                assertTimeoutHeldBack(rig, id, visit);
            }
            rig.progress(id, "the timeout to be taken once the lock is free", () -> "COMPLETED".equals(rig.status(id)));
            assertThat(rig.state(id).getString("result")).isEqualTo("noReply");
        }
    }

    /** With a relay running throughout, nothing is sent before the commit and a row visible after its cutoff never is. */
    private static void heldCommitWithARelay(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-commit-relay";
        try (ParcelCommitBarrier barrier = new ParcelCommitBarrier(db, reference);
                AdmissionRig rig = new AdmissionRig(vertx, db, true, true)) {
            Instant deadline = ahead(rig, Duration.ofSeconds(4));
            WorkflowInstanceId id = startPaused(rig, reference, deadline, BUDGET);
            rig.resumeExecutor();
            rig.progress(id, "the admission commit to wait at the barrier", barrier::commitIsBlocked);
            assertThat(rig.now()).as("the commit is held before the cutoff").isBefore(deadline);
            assertNothingDurable(rig);
            assertThat(rig.service().calls(reference))
                    .as("no send before the commit")
                    .isEmpty();
            awaitReached(rig, deadline.plusMillis(1));
            barrier.release();

            rig.progress(id, "the timeout to be taken", () -> "COMPLETED".equals(rig.status(id)));
            assertThat(rig.state(id).getString("result"))
                    .as("the reply never came: the row was visible only after its cutoff")
                    .isEqualTo("noReply");
            assertThat(rig.outbox(id)).as("the committed row").isNotNull();
            assertThat(rig.service().calls(reference))
                    .as("no send after the cutoff")
                    .isEmpty();
        }
    }

    // --- The shorter of the cutoff and the budget ---

    /**
     * The wait, the row and the timer all end at the admission time plus the budget when that is before the cutoff
     * and at the cutoff otherwise: with the timer recorded late, after a reload, at every equality of the two and with
     * a budget that no timestamp can hold.
     */
    static void capAtReplyBudget(Vertx vertx, PostgresContainer db) throws Exception {
        oversizedBudget(vertx, db);
        AdmissionRig.reset(db);

        timerRecordedLate(vertx, db);
        AdmissionRig.reset(db);

        equalityOfTheCaps(vertx, db);
        AdmissionRig.reset(db);
    }

    private static void oversizedBudget(Vertx vertx, PostgresContainer db) {
        try (AdmissionRig rig = new AdmissionRig(vertx, db, true, false)) {
            Instant deadline = ahead(rig, Duration.ofSeconds(90));
            WorkflowInstanceId id = rig.start("P7-cap-oversized", deadline, OVERSIZED);
            admitted(rig, id);
            Visit visit = rig.assertAdmitted(id, deadline, OVERSIZED);
            assertThat(visit.admittedAt()).isBefore(deadline);
            assertThat(visit.expiresAt())
                    .as("the cutoff caps an oversized budget")
                    .isEqualTo(deadline);
        }
    }

    private static void timerRecordedLate(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-cap-late";
        Instant deadline;
        WorkflowInstanceId id;
        Visit visit;
        try (AdmissionRig rig = new AdmissionRig(vertx, db, true, false)) {
            deadline = ahead(rig, Duration.ofSeconds(90));
            id = startPaused(rig, reference, deadline, BUDGET);
            Instant stalledAt;
            try (Stall stall = Stall.onWait(db, STALL_KEY, id)) {
                rig.resumeExecutor();
                rig.progress(id, "the admission to stall before its timer is recorded", stall::blocked);
                stalledAt = rig.now();
                awaitReached(rig, stalledAt.plusSeconds(2));
                stall.release();
                admitted(rig, id);
            }
            visit = rig.assertAdmitted(id, deadline, BUDGET);
            assertThat(visit.admittedAt())
                    .as("admitted before the timer was held")
                    .isBeforeOrEqualTo(stalledAt);
            assertThat(visit.expiresAt()).isEqualTo(visit.admittedAt().plus(BUDGET));
            Instant recorded = rig.rows(
                            "SELECT c.recorded_at FROM workflow_commands c WHERE c.timer_id = $1", visit.timerId())
                    .getFirst()
                    .getOffsetDateTime("recorded_at")
                    .toInstant();
            assertThat(recorded)
                    .as("the timer was recorded two seconds after the admission")
                    .isAfterOrEqualTo(stalledAt.plusSeconds(2));
        }
        // A node that starts over the persisted rows reads the same tuple
        try (AdmissionRig reloaded = new AdmissionRig(vertx, db, false, false)) {
            assertThat(reloaded.assertAdmitted(id, deadline, BUDGET))
                    .as("the persisted tuple")
                    .isEqualTo(visit);
        }
    }

    private static void equalityOfTheCaps(Vertx vertx, PostgresContainer db) throws Exception {
        try (AdmissionClock clock = AdmissionClock.install(db);
                AdmissionRig rig = new AdmissionRig(vertx, db, true, false, clock.options())) {
            clock.assertBound(rig);
            Instant deadline = ahead(rig, FAR);
            // The budget ends a microsecond before the cutoff, exactly at it, and a microsecond after it
            capped(
                    rig,
                    clock,
                    "P7-cap-below",
                    deadline,
                    BUDGET,
                    deadline.minus(BUDGET).minus(MICRO));
            capped(rig, clock, "P7-cap-equal", deadline, BUDGET, deadline.minus(BUDGET));
            capped(
                    rig,
                    clock,
                    "P7-cap-above",
                    deadline,
                    BUDGET,
                    deadline.minus(BUDGET).plus(MICRO));
            // And the same at the smallest whole budget
            capped(
                    rig,
                    clock,
                    "P7-cap-ms-below",
                    deadline,
                    ONE_MS,
                    deadline.minus(ONE_MS).minus(MICRO));
            capped(rig, clock, "P7-cap-ms-equal", deadline, ONE_MS, deadline.minus(ONE_MS));
        }
    }

    private static void capped(
            AdmissionRig rig,
            AdmissionClock clock,
            String reference,
            Instant deadline,
            Duration budget,
            Instant admittedAt)
            throws SQLException {
        WorkflowInstanceId id = startPaused(rig, reference, deadline, budget);
        clock.pin(admittedAt);
        rig.resumeExecutor();
        try {
            admitted(rig, id);
        } finally {
            clock.unpin();
        }
        Visit visit = rig.assertAdmitted(id, deadline, budget);
        Instant cap = admittedAt.plus(budget);
        assertThat(visit.admittedAt()).as(reference + ": the sample").isEqualTo(admittedAt);
        assertThat(visit.expiresAt())
                .as(reference + ": the shorter of the budget and the cutoff")
                .isEqualTo(cap.isBefore(deadline) ? cap : deadline);
    }

    // --- Shared steps ---

    private static boolean decided(String status) {
        return "WAITING".equals(status) || "COMPLETED".equals(status);
    }

    /** Demands a decision of the visit; a refused visit fails here with its stored error. */
    private static void decide(AdmissionRig rig, WorkflowInstanceId id) {
        rig.progress(id, "the visit to be admitted or to elapse", () -> decided(rig.status(id)));
    }

    private static void admitted(AdmissionRig rig, WorkflowInstanceId id) {
        decide(rig, id);
        assertThat(rig.status(id))
                .as("a visit before its cutoff waits for its reply")
                .isEqualTo("WAITING");
    }

    private static void elapsed(AdmissionRig rig, WorkflowInstanceId id) {
        decide(rig, id);
        assertThat(rig.status(id))
                .as("a visit at or after its cutoff takes the elapsed route")
                .isEqualTo("COMPLETED");
        rig.assertElapsed(id);
    }

    /** Starts the visit while the executor is stopped, so that a block can be installed before anything runs. */
    private static WorkflowInstanceId startPaused(
            AdmissionRig rig, String reference, Instant deadline, Duration budget) {
        rig.pauseExecutor();
        return rig.start(reference, deadline, budget);
    }

    private static Instant ahead(AdmissionRig rig, Duration by) {
        return rig.now().plus(by).truncatedTo(ChronoUnit.MICROS);
    }

    private static void awaitReached(AdmissionRig rig, Instant instant) {
        AdmissionRig.until(
                "the database clock to reach " + instant, () -> !rig.now().isBefore(instant));
    }

    /** The outbox, the timers and the waits of the whole database are empty: the write left nothing visible. */
    private static void assertNothingDurable(AdmissionRig rig) {
        Row counts = rig.rows(
                        "SELECT (SELECT count(*) FROM outbox) AS outbox_rows, (SELECT count(*) FROM workflow_timers)"
                                + " AS timers, (SELECT count(*) FROM workflow_signal_waits) AS waits")
                .getFirst();
        assertThat(List.of(counts.getLong("outbox_rows"), counts.getLong("timers"), counts.getLong("waits")))
                .as("outbox rows, timers and waits")
                .containsExactly(0L, 0L, 0L);
    }

    /**
     * The visit elapsed at the write: its one outbox row is stored settled as expired and no timer or wait of the
     * whole database exists.
     */
    private static void assertOnlyExpiredRow(AdmissionRig rig) {
        Row counts = rig.rows("SELECT (SELECT count(*) FROM outbox) AS outbox_rows, (SELECT count(*) FROM outbox"
                        + " WHERE state = 'PUBLISHED' AND skip_reason = 'EXPIRED') AS expired_rows,"
                        + " (SELECT count(*) FROM workflow_timers) AS timers,"
                        + " (SELECT count(*) FROM workflow_signal_waits) AS waits")
                .getFirst();
        assertThat(List.of(
                        counts.getLong("outbox_rows"),
                        counts.getLong("expired_rows"),
                        counts.getLong("timers"),
                        counts.getLong("waits")))
                .as("outbox rows, rows settled as expired, timers and waits")
                .containsExactly(1L, 1L, 0L, 0L);
    }

    /** The timeout is due by the database clock and still not taken: the lock of the test holds the executor back. */
    private static void assertTimeoutHeldBack(AdmissionRig rig, WorkflowInstanceId id, Visit visit) {
        AdmissionRig.until("the timeout of the visit to be due", () -> rig.rows(
                        "SELECT c.available_at <= pg_catalog.clock_timestamp() AS due FROM workflow_commands c"
                                + " WHERE c.timer_id = $1",
                        visit.timerId())
                .getFirst()
                .getBoolean("due"));
        assertThat(rig.status(id)).as("the due timeout is held back").isEqualTo("WAITING");
    }

    /** The start of the transaction that waits for the outbox table lock while it holds an instance lock. */
    private static Instant transactionStart(AdmissionRig rig, Hold holder) {
        List<Row> rows = rig.rows(
                "SELECT a.xact_start FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid"
                        + " WHERE NOT l.granted AND l.locktype = 'relation' AND l.relation = 'outbox'::regclass"
                        + " AND l.pid <> $1 AND EXISTS (SELECT 1 FROM pg_locks h WHERE h.pid = l.pid"
                        + " AND h.locktype = 'advisory' AND h.granted)",
                holder.pid());
        return rows.isEmpty()
                ? null
                : rows.getFirst().getOffsetDateTime("xact_start").toInstant();
    }

    private static long busyAttempts(AdmissionClock clock) {
        try {
            return clock.busyAttempts();
        } catch (SQLException e) {
            throw new AssertionError("The busy attempts could not be read", e);
        }
    }

    /**
     * The visit is submitted and nothing has run it: the instance is pending, and its start is the one command, pending
     * and never claimed.
     */
    private static void assertUnclaimedStart(AdmissionRig rig, WorkflowInstanceId id) {
        assertThat(rig.status(id)).as("the visit is submitted and pending").isEqualTo("PENDING");
        List<Row> starts = rig.rows(
                "SELECT c.state, c.attempts FROM workflow_commands c WHERE c.workflow_id = $1 AND c.kind = 'START'",
                id.value());
        assertThat(starts).as("the one start command").hasSize(1);
        assertThat(starts.getFirst().getString("state"))
                .as("the start is pending, not claimed")
                .isEqualTo("PENDING");
        assertThat(starts.getFirst().getInteger("attempts"))
                .as("no worker has claimed the start")
                .isZero();
    }
}
