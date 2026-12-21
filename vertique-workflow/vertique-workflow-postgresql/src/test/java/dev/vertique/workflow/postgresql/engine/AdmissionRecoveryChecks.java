// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.dedup.WorkflowDedupScopes;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.engine.AdmissionRig.Visit;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.ParcelService;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.ParcelService.Call;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Tracking;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Row;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * A bounded visit that is committed by a writer that then dies, and recovered by other nodes of the same database.
 *
 * <p>The writer admits the visit with its relay offline and is closed right after its commit, so nothing was handed to
 * the service by a local wake-up. A second node then claims the row before the cutoff and the service receives the
 * call. That node dies as a process dies: its database sessions are terminated, so that no statement of it can still
 * land. A third node reclaims the abandoned claim through the repository's lease recovery, and a last node runs only the
 * executor. The visit is inspected through its original ids before and after every restart, while no executor runs.
 *
 * <p>Two cases run. In the first the service answered before the claimant died and the answer was recorded but not yet
 * applied or settled; recovery must skip the answered visit, and one answer is applied. In the second nobody answered
 * and the cutoff passes before the reclaim; recovery must skip the expired visit, and the timeout is taken once, after
 * the cutoff. Each case counts the calls that reached the service across every node, the dead ones included.
 *
 * <p>Before either case a healthy bounded visit is run to its answer on one full node, so that a refusal of the
 * bounded call shows as itself.
 */
final class AdmissionRecoveryChecks {

    private static final String WAITING = "WAITING";
    private static final String COMPLETED = "COMPLETED";

    /** The deadline of a visit whose cutoff is the deadline itself, far enough that the proof never reaches it. */
    private static final Duration AMPLE = Duration.ofMinutes(10);

    /** The deadline of a visit whose reply budget, not its deadline, decides the cutoff. */
    private static final Duration FAR = Duration.ofHours(1);

    private static final Duration REPLY_BUDGET = Duration.ofSeconds(30);

    /** A budget that exceeds every representable deadline, so that the deadline alone is the cutoff. */
    private static final Duration OVERSIZED_BUDGET = Duration.ofMillis(Long.MAX_VALUE);

    /** The database application name of the node that dies, so that its sessions can be told from every other. */
    private static final String CLAIMANT = "p7-claimant";

    private AdmissionRecoveryChecks() {}

    // --- Entry point ---

    /**
     * Runs a healthy control, the recovery of an answered visit and the recovery of an unanswered one after its
     * cutoff. No graph may be alive on the database when it starts, and none is when it returns.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void recoverCommittedVisit(Vertx vertx, PostgresContainer db) throws Exception {
        AdmissionRig.reset(db);
        healthyControl(vertx, db);
        AdmissionRig.reset(db);
        recoverAnsweredVisit(vertx, db);
        AdmissionRig.reset(db);
        recoverExpiredVisit(vertx, db);
    }

    // --- Control ---

    /** One full node admits, delivers and applies a bounded visit, so that the recovery below starts from a working graph. */
    private static void healthyControl(Vertx vertx, PostgresContainer db) throws Exception {
        String reference = "P7-recover-control";
        try (Nodes nodes = new Nodes()) {
            AdmissionRig node = nodes.add(new AdmissionRig(vertx, db, true, true));
            Instant deadline = node.now().plus(AMPLE);
            WorkflowInstanceId id = node.start(reference, deadline, REPLY_BUDGET);
            node.progress(
                    id,
                    "the healthy bounded visit to be admitted, delivered and answered",
                    () -> COMPLETED.equals(node.status(id)));

            assertThat(node.state(id).getString("result"))
                    .as("control: the reply is applied")
                    .isEqualTo("received");
            assertThat(node.service().calls(reference))
                    .as("control: the service is called once")
                    .hasSize(1);
            Row row = node.outbox(id);
            assertThat(row.getString("state"))
                    .as("control: the row is delivered")
                    .isEqualTo("PUBLISHED");
            assertThat(row.getString("skip_reason"))
                    .as("control: a delivery, not a skip")
                    .isNull();
            assertThat(row.getInteger("attempt"))
                    .as("control: nothing is charged")
                    .isZero();
        }
    }

    // --- Recovery of an answered visit ---

    /**
     * The claimant's call is answered and the answer is recorded, and the claimant dies while its settlement waits for
     * the row. The reclaiming node finds the visit answered: it sends nothing and skips the row as closed, and the
     * answer is applied once, by a node that runs only the executor.
     */
    private static void recoverAnsweredVisit(Vertx vertx, PostgresContainer db) throws Exception {
        try (Nodes nodes = new Nodes()) {
            // Given a writer that admitted the visit and died after its commit, before any wake-up
            Committed committed = commitThenDie(nodes, vertx, db, "P7-recover-answered", AMPLE, OVERSIZED_BUDGET);
            String reference = committed.reference();
            WorkflowInstanceId id = committed.id();
            Visit admitted = committed.visit();
            assertThat(admitted.expiresAt())
                    .as("answered: with an oversized budget the deadline is the cutoff")
                    .isEqualTo(committed.deadline());

            // When another node claims it before the cutoff and the service gets the call
            Claimant claimant = bootClaimant(nodes, vertx, db, committed);
            AdmissionRig.until(
                    "the claimant's call to reach the service",
                    () -> claimant.service().calls(reference).size() == 1);
            UUID generation = assertClaimedBeforeTheCutoff(claimant, committed);

            // And it answers, the answer is recorded, and the node dies while its settlement waits for the row
            try (RowHold hold = RowHold.of(db, admitted.entryId())) {
                claimant.held().complete(new Tracking(reference));
                AdmissionRig.until(
                        "the answer to be recorded while the settlement waits for the row",
                        () -> signalCommands(claimant.node(), id) == 1
                                && sessionsBlockedBehind(claimant.node(), hold) >= 1);
                assertStillClaimed(claimant.node().outbox(id), generation, "answered: before the death");
                crash(nodes, claimant.node(), db);
            }

            // Then the next node finds the row still claimed by the dead node, with the answer recorded and not applied
            AdmissionRig recoverer = nodes.add(new AdmissionRig(vertx, db, false, true));
            assertStillClaimed(recoverer.outbox(id), generation, "answered: after the restart");
            assertThat(recoverer.status(id))
                    .as("answered: the answer is not applied yet")
                    .isEqualTo(WAITING);
            assertThat(recoverer.assertAdmitted(id, committed.deadline(), committed.budget()))
                    .as("answered: the original admission survives the restart")
                    .isEqualTo(admitted);
            assertCutoffRetained(recoverer, id, admitted, "answered: after the restart");
            Footprint answered = new Footprint(1, 1, 1, 1, 1, 1);
            assertThat(footprint(recoverer, id, admitted))
                    .as("answered: one row, wait and timer, one recorded answer")
                    .isEqualTo(answered);

            // When the abandoned claim is reclaimed by the repository's own lease recovery
            AdmissionRig.await(recoverer.graph.outboxRepository().reclaimStale(Duration.ZERO));
            recoverer.progress(id, "the reclaimed row to be settled", () -> "PUBLISHED"
                    .equals(recoverer.outbox(id).getString("state")));

            // Then the answered visit is skipped as closed on the original row, and nothing is delivered again
            assertThat(recoverer.service().calls(reference))
                    .as("answered: the reclaiming node sends nothing")
                    .isEmpty();
            assertThat(calls(reference, claimant.service(), recoverer.service()))
                    .as("answered: one call reached the service across all nodes")
                    .isEqualTo(1);
            Row skipped = recoverer.outbox(id);
            assertThat(skipped.getLong("id")).as("answered: the original row").isEqualTo(admitted.entryId());
            assertThat(skipped.getString("skip_reason"))
                    .as("answered: an answered visit is skipped as closed")
                    .isEqualTo("CLOSED");
            assertSettledWithoutCharge(skipped, "answered");
            assertThat(footprint(recoverer, id, admitted))
                    .as("answered: recovery leaves the original row, wait, timer and answer as they were")
                    .isEqualTo(answered);
            assertThat(recoverer.status(id))
                    .as("answered: still waiting for the engine")
                    .isEqualTo(WAITING);
            assertThat(recoverer.assertAdmitted(id, committed.deadline(), committed.budget()))
                    .as("answered: the admission is unchanged after the skip")
                    .isEqualTo(admitted);
            assertCutoffRetained(recoverer, id, admitted, "answered: after the skip");

            // And a node that runs only the executor applies the recorded answer exactly once
            ParcelService recoveredService = recoverer.service();
            nodes.stop(recoverer);
            AdmissionRig applier = nodes.add(new AdmissionRig(vertx, db, true, false));
            applier.progress(id, "the recorded answer to be applied", () -> COMPLETED.equals(applier.status(id)));
            assertThat(applier.state(id).getString("result"))
                    .as("answered: the answer is applied")
                    .isEqualTo("received");
            List<String> history = applier.history(id);
            assertThat(Collections.frequency(history, "SIGNAL_RECEIVED"))
                    .as("answered: one outcome is applied")
                    .isEqualTo(1);
            assertThat(Collections.frequency(history, "TIMER_CANCELLED"))
                    .as("answered: the timeout is cancelled once")
                    .isEqualTo(1);
            assertThat(history).as("answered: the timeout never fires").doesNotContain("TIMEOUT", "TIMER_FIRED");
            assertThat(instantOf(
                            applier,
                            "SELECT fire_at AS at FROM workflow_timers WHERE timer_id = $1",
                            admitted.timerId()))
                    .as("answered: the cancelled timer keeps its cutoff")
                    .isEqualTo(admitted.expiresAt());
            assertThat(applier.rows("SELECT status FROM workflow_timers WHERE timer_id = $1", admitted.timerId())
                            .getFirst()
                            .getString("status"))
                    .as("answered: the timer is cancelled")
                    .isEqualTo("CANCELLED");
            assertThat(count(
                            applier,
                            "SELECT count(*) AS n FROM workflow_signal_waits WHERE instance_id = $1",
                            id.value()))
                    .as("answered: the wait is closed")
                    .isZero();
            assertThat(signalCommands(applier, id))
                    .as("answered: one reply command")
                    .isEqualTo(1);
            assertThat(count(
                            applier,
                            "SELECT count(*) AS n FROM outbox WHERE headers->>'x-workflow-id' = $1",
                            id.value().toString()))
                    .as("answered: still the one original row")
                    .isEqualTo(1);
            assertThat(calls(reference, claimant.service(), recoveredService, applier.service()))
                    .as("answered: one call reached the service in all")
                    .isEqualTo(1);
        }
    }

    // --- Recovery of an unanswered visit after its cutoff ---

    /**
     * The claimant's call reaches the service before the cutoff and is never answered, and the claimant dies. The
     * cutoff passes with the claim still abandoned. The reclaiming node skips the expired visit without sending, and
     * the timeout, taken by a node that runs only the executor, ends the visit once and not before the cutoff.
     */
    private static void recoverExpiredVisit(Vertx vertx, PostgresContainer db) throws Exception {
        try (Nodes nodes = new Nodes()) {
            // Given a writer that admitted the visit with a budget shorter than its deadline and died after its commit
            Committed committed = commitThenDie(nodes, vertx, db, "P7-recover-expired", FAR, REPLY_BUDGET);
            String reference = committed.reference();
            WorkflowInstanceId id = committed.id();
            Visit admitted = committed.visit();
            Instant cutoff = admitted.expiresAt();
            assertThat(cutoff)
                    .as("expired: the budget, not the deadline, decides the cutoff")
                    .isBefore(admitted.deadline());

            // When another node claims it before the cutoff, the service gets the call and the node dies unanswered
            Claimant claimant = bootClaimant(nodes, vertx, db, committed);
            AdmissionRig.until(
                    "the claimant's call to reach the service",
                    () -> claimant.service().calls(reference).size() == 1);
            UUID generation = assertClaimedBeforeTheCutoff(claimant, committed);
            try (RowHold hold = RowHold.of(db, admitted.entryId())) {
                assertThat(sessionsBlockedBehind(claimant.node(), hold))
                        .as("expired: the call is in flight and nothing of the claimant waits for the row")
                        .isZero();
                crash(nodes, claimant.node(), db);
            }

            // Then the next node finds the row claimed by the dead node, unanswered and still inside the cutoff
            AdmissionRig recoverer = nodes.add(new AdmissionRig(vertx, db, false, true));
            assertStillClaimed(recoverer.outbox(id), generation, "expired: after the restart");
            Footprint unanswered = new Footprint(1, 1, 1, 0, 1, 0);
            assertThat(footprint(recoverer, id, admitted))
                    .as("expired: one row, wait and timer and no answer")
                    .isEqualTo(unanswered);
            assertThat(recoverer.assertAdmitted(id, committed.deadline(), committed.budget()))
                    .as("expired: the original admission survives the restart")
                    .isEqualTo(admitted);
            assertCutoffRetained(recoverer, id, admitted, "expired: after the restart");

            // When the cutoff passes while the claim is still abandoned
            awaitDatabaseClock(recoverer, cutoff);
            assertStillClaimed(recoverer.outbox(id), generation, "expired: after the cutoff");
            assertThat(recoverer.status(id))
                    .as("expired: the timeout waits for the engine")
                    .isEqualTo(WAITING);
            assertThat(recoverer.assertAdmitted(id, committed.deadline(), committed.budget()))
                    .as("expired: the cutoff passing changes nothing stored")
                    .isEqualTo(admitted);

            // And the abandoned claim is reclaimed by the repository's own lease recovery
            AdmissionRig.await(recoverer.graph.outboxRepository().reclaimStale(Duration.ZERO));
            recoverer.progress(id, "the reclaimed row to be settled", () -> "PUBLISHED"
                    .equals(recoverer.outbox(id).getString("state")));

            // Then the expired visit is skipped as expired on the original row, and nothing is delivered again
            assertThat(recoverer.service().calls(reference))
                    .as("expired: the reclaiming node sends nothing after the cutoff")
                    .isEmpty();
            assertThat(calls(reference, claimant.service(), recoverer.service()))
                    .as("expired: one call reached the service across all nodes")
                    .isEqualTo(1);
            Row skipped = recoverer.outbox(id);
            assertThat(skipped.getLong("id")).as("expired: the original row").isEqualTo(admitted.entryId());
            assertThat(skipped.getString("skip_reason"))
                    .as("expired: an expired visit is skipped as expired")
                    .isEqualTo("EXPIRED");
            assertSettledWithoutCharge(skipped, "expired");
            assertThat(footprint(recoverer, id, admitted))
                    .as("expired: recovery leaves the original row, wait and timer, and no answer appears")
                    .isEqualTo(unanswered);
            assertThat(recoverer.status(id))
                    .as("expired: the skip does not end the visit")
                    .isEqualTo(WAITING);
            assertCutoffRetained(recoverer, id, admitted, "expired: after the skip");

            // And a node that runs only the executor takes the timeout once, after the cutoff, from the original timer
            ParcelService recoveredService = recoverer.service();
            nodes.stop(recoverer);
            AdmissionRig applier = nodes.add(new AdmissionRig(vertx, db, true, false));
            applier.progress(id, "the timeout to be taken", () -> COMPLETED.equals(applier.status(id)));
            assertThat(applier.state(id).getString("result"))
                    .as("expired: the visit took the timeout route")
                    .isEqualTo("noReply");
            List<String> history = applier.history(id);
            assertThat(Collections.frequency(history, "TIMEOUT"))
                    .as("expired: the timeout is taken once")
                    .isEqualTo(1);
            assertThat(history).as("expired: no answer is ever applied").doesNotContain("SIGNAL_RECEIVED");
            Row timer = applier.rows(
                            "SELECT status, fire_at, fired_at FROM workflow_timers WHERE timer_id = $1",
                            admitted.timerId())
                    .getFirst();
            assertThat(timer.getString("status"))
                    .as("expired: the original timer fired")
                    .isEqualTo("FIRED");
            assertThat(timer.getOffsetDateTime("fire_at").toInstant())
                    .as("expired: the timer keeps its cutoff")
                    .isEqualTo(cutoff);
            assertThat(timer.getOffsetDateTime("fired_at").toInstant())
                    .as("expired: the timeout is taken at or after the cutoff")
                    .isAfterOrEqualTo(cutoff);
            assertThat(signalCommands(applier, id))
                    .as("expired: no reply command")
                    .isZero();
            assertThat(count(
                            applier,
                            "SELECT count(*) AS n FROM workflow_signal_waits WHERE instance_id = $1",
                            id.value()))
                    .as("expired: the wait is closed")
                    .isZero();
            assertThat(count(
                            applier,
                            "SELECT count(*) AS n FROM outbox WHERE headers->>'x-workflow-id' = $1",
                            id.value().toString()))
                    .as("expired: still the one original row")
                    .isEqualTo(1);
            assertThat(calls(reference, claimant.service(), recoveredService, applier.service()))
                    .as("expired: one call reached the service in all")
                    .isEqualTo(1);
        }
    }

    // --- Steps shared by both cases ---

    /**
     * What a writer left behind.
     *
     * @param reference the label of the visit
     * @param id        the instance of the visit
     * @param deadline  the deadline the visit was started with
     * @param budget    the reply budget of the visit
     * @param visit     the committed admission, read through the original ids
     */
    private record Committed(String reference, WorkflowInstanceId id, Instant deadline, Duration budget, Visit visit) {}

    /**
     * The node that claims the committed row and dies.
     *
     * @param node    the node, whose relay is up and whose executor is not
     * @param service the target the node delivers to, kept after the node is gone
     * @param held    the answer of the call; the service gives none until a test completes it
     */
    private record Claimant(AdmissionRig node, ParcelService service, Promise<Tracking> held) {}

    /** The rows a visit leaves, counted from the database and compared before and after recovery. */
    private record Footprint(long rows, long waits, long timers, long signals, long timerCommands, long answers) {}

    /**
     * A writer with its relay offline admits the visit and is closed as soon as its commit is visible. Nothing has
     * been handed to the service: the row is still pending and unclaimed.
     */
    private static Committed commitThenDie(
            Nodes nodes, Vertx vertx, PostgresContainer db, String reference, Duration deadlineAfter, Duration budget)
            throws Exception {
        AdmissionRig writer = nodes.add(new AdmissionRig(vertx, db, true, false));
        Instant deadline = writer.now().plus(deadlineAfter);
        WorkflowInstanceId id = writer.start(reference, deadline, budget);
        writer.progress(id, "the bounded visit to be admitted by the writer", () -> WAITING.equals(writer.status(id)));
        Visit admitted = writer.assertAdmitted(id, deadline, budget);

        assertThat(writer.service().calls(reference))
                .as("writer: nothing was handed to the service")
                .isEmpty();
        Row row = writer.outbox(id);
        assertThat(row.getString("state"))
                .as("writer: the row waits to be claimed")
                .isEqualTo("PENDING");
        assertThat(row.getInteger("attempt")).as("writer: nothing is charged").isZero();
        assertThat(row.getString("claimed_by")).as("writer: no claim").isNull();
        assertThat(row.getUUID("claim_generation"))
                .as("writer: no claim generation")
                .isNull();
        assertThat(row.getString("skip_reason")).as("writer: not skipped").isNull();

        nodes.stop(writer);
        return new Committed(reference, id, deadline, budget, admitted);
    }

    /**
     * Starts a node with a relay and no executor over the committed row. While it boots, another connection holds the
     * row, so that the node claims nothing before its service is scripted to keep the call unanswered.
     */
    private static Claimant bootClaimant(Nodes nodes, Vertx vertx, PostgresContainer db, Committed committed)
            throws Exception {
        try (RowHold parked = RowHold.of(db, committed.visit().entryId())) {
            PgConnectOptions options = AdmissionRig.options(db);
            options.addProperty("application_name", CLAIMANT);
            AdmissionRig node = nodes.add(new AdmissionRig(vertx, db, false, true, options));
            ParcelService service = node.service();
            Promise<Tracking> held = service.hold(committed.reference());
            return new Claimant(node, service, held);
        }
    }

    /**
     * The call that reached the service carried the original control, and the row is claimed by a live generation
     * before its cutoff. Returns that generation.
     */
    private static UUID assertClaimedBeforeTheCutoff(Claimant claimant, Committed committed) {
        Visit admitted = committed.visit();
        Call call = claimant.service().calls(committed.reference()).getFirst();
        Row row = claimant.node().outbox(committed.id());
        assertThat(call.messageId())
                .as("claim: the call came from the original row")
                .isEqualTo(admitted.entryId());
        assertThat(call.deadline()).as("claim: the call carried a deadline").isNotNull();
        assertThat(call.deadline().deadline()).as("claim: the deadline").isEqualTo(admitted.deadline());
        assertThat(call.deadline().expiresAt()).as("claim: the cutoff").isEqualTo(admitted.expiresAt());
        assertThat(call.deadline().operationId())
                .as("claim: the operation is the carrier of the row")
                .isEqualTo(row.getUUID("carrier_id"));
        assertThat(row.getString("state"))
                .as("claim: the row is being processed")
                .isEqualTo("PROCESSING");
        assertThat(row.getInteger("attempt")).as("claim: nothing is charged").isZero();
        assertThat(row.getOffsetDateTime("claimed_at").toInstant())
                .as("claim: the claim precedes the cutoff, so the claimant must boot within the budget")
                .isBefore(admitted.expiresAt());
        UUID generation = row.getUUID("claim_generation");
        assertThat(generation).as("claim: the claim has a generation").isNotNull();
        return generation;
    }

    /** The row is still processing under the claim that was made, uncharged, unskipped and unsettled. */
    private static void assertStillClaimed(Row row, UUID generation, String label) {
        assertThat(row.getString("state"))
                .as(label + ": the dead node's claim stands")
                .isEqualTo("PROCESSING");
        assertThat(row.getUUID("claim_generation"))
                .as(label + ": the claim is the one that was made")
                .isEqualTo(generation);
        assertThat(row.getInteger("attempt")).as(label + ": nothing is charged").isZero();
        assertThat(row.getString("skip_reason"))
                .as(label + ": nothing is skipped")
                .isNull();
        assertThat(row.getOffsetDateTime("published_at"))
                .as(label + ": nothing is settled")
                .isNull();
    }

    /** A skipped row is settled once, released and uncharged, with no failure recorded. */
    private static void assertSettledWithoutCharge(Row row, String label) {
        assertThat(row.getString("state")).as(label + ": the row is settled").isEqualTo("PUBLISHED");
        assertThat(row.getOffsetDateTime("published_at"))
                .as(label + ": settled at")
                .isNotNull();
        assertThat(row.getInteger("attempt")).as(label + ": no charge").isZero();
        assertThat(row.getString("claimed_by"))
                .as(label + ": the claim is released")
                .isNull();
        assertThat(row.getUUID("claim_generation"))
                .as(label + ": the claim generation is cleared")
                .isNull();
        assertThat(row.getString("last_error"))
                .as(label + ": no failure is recorded")
                .isNull();
    }

    /**
     * The cutoff of the visit as each table stores it, read independently of the shared verification: the wait, the
     * row, the timer and the timer command, which all keep the one cutoff the admission fixed.
     */
    private static void assertCutoffRetained(AdmissionRig node, WorkflowInstanceId id, Visit visit, String label) {
        Instant cutoff = visit.expiresAt();
        assertThat(instantOf(
                        node,
                        "SELECT reply_expires_at AS at FROM workflow_signal_waits WHERE wait_id = $1",
                        visit.waitId()))
                .as(label + ": the wait keeps the cutoff")
                .isEqualTo(cutoff);
        assertThat(instantOf(node, "SELECT expires_at AS at FROM outbox WHERE id = $1", visit.entryId()))
                .as(label + ": the row keeps the cutoff")
                .isEqualTo(cutoff);
        assertThat(instantOf(node, "SELECT fire_at AS at FROM workflow_timers WHERE timer_id = $1", visit.timerId()))
                .as(label + ": the timer keeps the cutoff")
                .isEqualTo(cutoff);
        String command = "SELECT %s AS at FROM workflow_commands WHERE workflow_id = $1 AND kind = 'TIMER'"
                + " AND timer_kind = 'TIMEOUT' AND timer_id = $2";
        assertThat(instantOf(node, command.formatted("fire_at"), id.value(), visit.timerId()))
                .as(label + ": the timer command keeps the cutoff")
                .isEqualTo(cutoff);
        assertThat(instantOf(node, command.formatted("available_at"), id.value(), visit.timerId()))
                .as(label + ": the timer command is available at the cutoff")
                .isEqualTo(cutoff);
    }

    private static Footprint footprint(AdmissionRig node, WorkflowInstanceId id, Visit visit) {
        return new Footprint(
                count(
                        node,
                        "SELECT count(*) AS n FROM outbox WHERE headers->>'x-workflow-id' = $1",
                        id.value().toString()),
                count(node, "SELECT count(*) AS n FROM workflow_signal_waits WHERE instance_id = $1", id.value()),
                count(node, "SELECT count(*) AS n FROM workflow_timers WHERE workflow_id = $1", id.value()),
                signalCommands(node, id),
                count(
                        node,
                        "SELECT count(*) AS n FROM workflow_commands WHERE workflow_id = $1 AND kind = 'TIMER'",
                        id.value()),
                count(
                        node,
                        "SELECT count(*) AS n FROM workflow_dedup WHERE kind = 'correlated' AND dedup_namespace = $1"
                                + " AND key = $2 AND workflow_id = $3",
                        WorkflowDedupScopes.REPLY_NAMESPACE,
                        WorkflowDedupScopes.correlatedKey(visit.waitId().toString()),
                        id.value()));
    }

    private static long signalCommands(AdmissionRig node, WorkflowInstanceId id) {
        return count(
                node,
                "SELECT count(*) AS n FROM workflow_commands WHERE workflow_id = $1 AND kind = 'SIGNAL'",
                id.value());
    }

    private static long count(AdmissionRig node, String sql, Object... arguments) {
        return node.rows(sql, arguments).getFirst().getLong("n");
    }

    private static Instant instantOf(AdmissionRig node, String sql, Object... arguments) {
        return node.rows(sql, arguments).getFirst().getOffsetDateTime("at").toInstant();
    }

    /** The calls of one visit that reached the services of all the given nodes, the dead ones included. */
    private static long calls(String reference, ParcelService... services) {
        long total = 0;
        for (ParcelService service : services) {
            total += service.calls(reference).size();
        }
        return total;
    }

    /** Waits on the database clock, never on a fixed time, until it has reached the instant. */
    private static void awaitDatabaseClock(AdmissionRig node, Instant instant) throws InterruptedException {
        long end = System.nanoTime()
                + Duration.between(node.now(), instant).toNanos()
                + Duration.ofSeconds(30).toNanos();
        while (node.now().isBefore(instant)) {
            if (System.nanoTime() > end) {
                throw new AssertionError("Timed out waiting for the database clock to reach " + instant);
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    // --- Death of a node ---

    /** The database sessions that are blocked on the lock the holder's transaction owns, from the node's own pool. */
    private static long sessionsBlockedBehind(AdmissionRig node, RowHold hold) {
        return count(
                node,
                "SELECT count(*) AS n FROM pg_stat_activity WHERE application_name = $1"
                        + " AND $2 = ANY(pg_blocking_pids(pid))",
                CLAIMANT,
                hold.pid());
    }

    /**
     * Kills the node as a dying process is killed. Its sessions are terminated first, then it is stopped, then its
     * sessions are terminated until none is left, so that no statement of it, even one waiting on a lock, can land
     * once the lock is released. A node that dies need not stop cleanly.
     */
    private static void crash(Nodes nodes, AdmissionRig victim, PostgresContainer db) {
        endSessions(db);
        try {
            nodes.stop(victim);
        } catch (Exception | AssertionError dying) {
            // Only the absence of its sessions matters, not how the dying node stopped.
        }
        AdmissionRig.until("no session of the dead claimant to remain", () -> endSessions(db) == 0);
    }

    /** Terminates every session of the claimant and returns how many it found. */
    private static int endSessions(PostgresContainer db) {
        String sql = "SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                + " WHERE application_name = ? AND pid <> pg_backend_pid()";
        try (Connection connection = ParcelFixture.connect(db);
                PreparedStatement ended = connection.prepareStatement(sql)) {
            ended.setString(1, CLAIMANT);
            int found = 0;
            try (ResultSet sessions = ended.executeQuery()) {
                while (sessions.next()) {
                    found++;
                }
            }
            return found;
        } catch (SQLException failure) {
            throw new IllegalStateException("The sessions of the claimant could not be ended", failure);
        }
    }

    // --- Local helpers ---

    /** The nodes of one case, so that every one of them is stopped even when an assertion fails. */
    private static final class Nodes implements AutoCloseable {
        private final Deque<AdmissionRig> open = new ArrayDeque<>();

        AdmissionRig add(AdmissionRig node) {
            open.push(node);
            return node;
        }

        void stop(AdmissionRig node) throws Exception {
            open.remove(node);
            node.close();
        }

        @Override
        public void close() throws Exception {
            Throwable failure = null;
            while (!open.isEmpty()) {
                try {
                    open.pop().close();
                } catch (Exception | Error closing) {
                    if (failure == null) {
                        failure = closing;
                    } else {
                        failure.addSuppressed(closing);
                    }
                }
            }
            if (failure instanceof Exception exception) {
                throw exception;
            }
            if (failure instanceof Error error) {
                throw error;
            }
        }
    }

    /** An open transaction on a connection of its own that holds one outbox row until it is closed. */
    private static final class RowHold implements AutoCloseable {
        private final Connection connection;
        private final int pid;

        private RowHold(Connection connection, int pid) {
            this.connection = connection;
            this.pid = pid;
        }

        static RowHold of(PostgresContainer db, long entryId) throws SQLException {
            Connection connection = ParcelFixture.connect(db);
            try {
                connection.setAutoCommit(false);
                try (PreparedStatement lock =
                        connection.prepareStatement("SELECT id FROM outbox WHERE id = ? FOR UPDATE")) {
                    lock.setLong(1, entryId);
                    try (ResultSet locked = lock.executeQuery()) {
                        if (!locked.next()) {
                            throw new AssertionError("The outbox row to hold does not exist: " + entryId);
                        }
                    }
                }
                try (Statement session = connection.createStatement();
                        ResultSet backend = session.executeQuery("SELECT pg_backend_pid()")) {
                    backend.next();
                    return new RowHold(connection, backend.getInt(1));
                }
            } catch (SQLException | RuntimeException | Error failure) {
                connection.close();
                throw failure;
            }
        }

        /** The backend process of the holding session. */
        int pid() {
            return pid;
        }

        @Override
        public void close() throws SQLException {
            try {
                connection.rollback();
            } finally {
                connection.close();
            }
        }
    }
}
