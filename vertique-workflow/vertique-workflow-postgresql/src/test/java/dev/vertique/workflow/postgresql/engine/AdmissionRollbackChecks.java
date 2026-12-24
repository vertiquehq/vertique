// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.engine.AdmissionRig.Visit;
import dev.vertique.workflow.postgresql.engine.AdmissionWriteFaults.Point;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

/**
 * A bounded call whose admission breaks leaves nothing of the admission behind, and the visit takes the elapsed route
 * when it is retried after the cutoff.
 *
 * <p>Every case starts a real visit on a node with a workflow executor, in the production graph, over the real
 * database. The first visit is a healthy bounded one: it has to be admitted, with all of its writes, before any
 * failure is read, so that a failure can never be mistaken for a refusal of the whole graph. The same visit shows
 * which writes the admission really makes, so that a fault is never armed on a write that does not happen.
 *
 * <p>A broken deadline is one the visit's state cannot resolve to a representable time: missing, throwing, malformed
 * or out of range. A broken write is a fault injected, in the database, right after each write that the admission
 * depends on, and a failed time read is a failure, a missing value or a backwards step of the clock at the two guarded
 * statements of the outbox row. In every case the segment fails and keeps only what a failure legitimately keeps: the
 * failed instance, its error and the failed command. The proof reads the committed database, never the transaction:
 * no outbox row, notification, wait, timer, timer command, recorded side effect, decision or progress remains, and a
 * sequence that no rollback undoes shows that the intended write was the one that failed.
 *
 * <p>The recovery is the supported one, a retry of the failed instance after the cutoff. A failed segment leaves an
 * instance that never had a state, so the retry initializes it again from the stored start payload and records no
 * {@code RETRIED} entry, which is for reopening an instance that already has a state. A deadline that cannot resolve
 * is carried by that payload, so the fixture replaces it there before the retry, as test intervention only; a retry
 * does not repair a payload and no such edit is an operator procedure. A broken write needs no such change: the fault
 * is removed and the clock runs past the cutoff.
 */
final class AdmissionRollbackChecks {

    private static final String REFERENCE_PREFIX = "P7-rollback-";

    /** The channel the outbox announces new rows on. */
    private static final String CHANNEL = "transactional_outbox_channel";

    /** A budget that never limits a healthy visit: the cutoff is the earlier of the two. */
    private static final Duration UNLIMITED = Duration.ofMillis(Long.MAX_VALUE);

    /** The definition of the visits that fail; any representable budget would do. */
    private static final Duration BUDGET = Duration.ofSeconds(30);

    /** Long enough for every visit to reach its fault on a loaded machine, short enough to wait for. */
    private static final Duration FAULT_WINDOW = Duration.ofSeconds(20);

    /** What an admission writes and a failed one must not leave. */
    private static final Set<String> ADMISSION_ENTRIES =
            Set.of("SIDE_EFFECT_RECORDED", "TIMER_SCHEDULED", "SIGNAL_RECEIVED");

    /** The commands that are not an admission's: the start and the retry. */
    private static final String RECOVERY_COMMANDS = "('START', 'RETRY')";

    /** Commands that have not run yet or are running. */
    private static final String UNSETTLED_COMMANDS = "('PENDING', 'DEFERRED', 'CLAIMED', 'PARKED')";

    /** Deadlines the state cannot resolve to a time the admission may use. */
    private static final List<Defect> DEFECTS = List.of(
            new Defect("missing", null),
            new Defect("throwing", "throw"),
            new Defect("malformed", "tomorrow-at-noon"),
            new Defect("after-year-9999", "+10000-01-01T00:00:00Z"),
            new Defect("before-year-1", "0000-12-31T23:59:59Z"),
            new Defect("below-a-microsecond", "2030-01-02T12:00:00.0000005Z"),
            new Defect("latest-instant", Instant.MAX.toString()),
            new Defect("earliest-instant", Instant.MIN.toString()));

    /** The visits a retry takes to the elapsed route: one per unresolvable deadline and one per failed write. */
    private static final int EXPIRED_ROWS = DEFECTS.size() + Point.values().length;

    private AdmissionRollbackChecks() {}

    /** One state whose deadline cannot be used: the raw text the start carries, {@code null} for none. */
    private record Defect(String label, String cutoff) {
        String reference() {
            return REFERENCE_PREFIX + "deadline-" + label;
        }
    }

    static void rollbackEveryWrite(Vertx vertx, PostgresContainer db) throws Exception {
        AdmissionRig.reset(db);
        // The fault schema is installed before the node, which resolves its clock through it from its first connection.
        // The node closes first, then the listener, then the faults.
        try (AdmissionWriteFaults faults = AdmissionWriteFaults.install(db);
                Notifications notifications = Notifications.listen(db);
                AdmissionRig rig = new AdmissionRig(vertx, db, true, false, faults.options(db))) {
            // Given a healthy bounded visit, admitted on the node that every failure below runs on
            faults.watch(REFERENCE_PREFIX + "control");
            Visit control = admitHealthy(rig, "control");
            assertThat(notifications.next(1, "the announcement of the first admitted row"))
                    .as("the one admitted row is announced once, so that an announcement is observable")
                    .containsExactly(Long.toString(control.entryId()));
            assertThat(rig.rows(AdmissionWriteFaults.boundClockQuery())
                            .getFirst()
                            .getBoolean("bound"))
                    .as("the node resolves the clock in the fault schema")
                    .isTrue();
            assertThat(faults.unresolved())
                    .as("every write of a workflow table resolves to its visit's reference, so a point can be armed")
                    .isZero();
            assertThat(faults.unseen())
                    .as("every write and time read the faults target is made by the healthy control admission")
                    .isEmpty();

            // When the deadline cannot be resolved, the segment fails and is retried after the cutoff
            rejectBrokenDeadlines(rig);

            // And when each write or time read of the admission fails in turn
            failEveryWrite(rig, faults);

            // Then the node still admits and nothing of the failed visits was announced or kept
            Visit after = admitHealthy(rig, "after");
            List<String> settled =
                    rig.rows("SELECT id FROM outbox WHERE state = 'PUBLISHED' AND skip_reason = 'EXPIRED'").stream()
                            .map(row -> Long.toString(row.getLong("id")))
                            .toList();
            assertThat(settled)
                    .as("each retried visit stored one row settled as expired")
                    .hasSize(EXPIRED_ROWS);
            List<String> expected = new ArrayList<>(settled);
            expected.add(Long.toString(after.entryId()));
            assertThat(notifications.next(expected.size(), "the announcements of the committed rows"))
                    .as("only the healthy row and the rows stored as expired were announced, the failed segments"
                            + " announced nothing")
                    .containsExactlyInAnyOrderElementsOf(expected);
            assertThat(notifications.pending()).as("nothing else was announced").isEmpty();
            assertOnlyHealthyAdmissionsRemain(rig);
            assertElapsedOnFreshVisit(rig);
        }
    }

    // --- The healthy visit ---

    /** Starts a bounded visit that nothing breaks and returns what its admission stored. */
    private static Visit admitHealthy(AdmissionRig rig, String label) {
        Instant deadline = rig.now().plus(Duration.ofHours(1));
        WorkflowInstanceId id = rig.start(REFERENCE_PREFIX + label, deadline, UNLIMITED);
        rig.progress(
                id, "the healthy bounded visit " + label + " to be admitted", () -> "WAITING".equals(rig.status(id)));
        return rig.assertAdmitted(id, deadline, UNLIMITED);
    }

    // --- A deadline that cannot be resolved ---

    private static void rejectBrokenDeadlines(AdmissionRig rig) {
        Map<Defect, WorkflowInstanceId> started = new LinkedHashMap<>();
        for (Defect defect : DEFECTS) {
            started.put(defect, rig.startRaw(defect.reference(), defect.cutoff(), BUDGET));
        }
        started.forEach((defect, id) -> awaitFailed(rig, id, defect.label(), () -> ""));
        started.forEach((defect, id) -> assertFailureKept(rig, id, defect.reference(), defect.label()));

        // And a state with a deadline that has passed is what the fixture stores as the retry's start payload
        String past = rig.now().minus(Duration.ofMinutes(1)).toString();
        started.forEach((defect, id) -> repairStartPayload(rig, id, past, defect.label()));
        started.forEach((defect, id) -> retry(rig, id));
        started.forEach((defect, id) -> assertTookElapsed(rig, id, defect.reference(), past, defect.label()));
    }

    /**
     * Fixture-only test intervention, not a supported or operator procedure. An instance that failed before it had a
     * state keeps only the payload of its start command, which a retry initializes from, so the test replaces the
     * unresolvable deadline in that stored payload directly, and nothing else changes. The product offers no way to
     * correct a start payload; this edit exists so that the retry can be proven to take the elapsed route.
     */
    private static void repairStartPayload(AdmissionRig rig, WorkflowInstanceId id, String cutoff, String label) {
        List<Row> start = rig.rows(
                "SELECT id, payload_json::text AS payload FROM workflow_commands"
                        + " WHERE workflow_id = $1 AND kind = 'START' ORDER BY seq LIMIT 1",
                id.value());
        assertThat(start)
                .as(label + ": the failed instance keeps its start command")
                .hasSize(1);
        JsonObject payload = new JsonObject(start.getFirst().getString("payload"));
        assertThat(payload.fieldNames())
                .as(label + ": the stored start payload is the start input")
                .contains("reference");
        payload.put("cutoff", cutoff);
        rig.exec(
                "UPDATE workflow_commands SET payload_json = $2::text::jsonb WHERE id = $1",
                start.getFirst().getLong("id"),
                payload.encode());
    }

    // --- A write or a time read that fails ---

    private static void failEveryWrite(AdmissionRig rig, AdmissionWriteFaults faults) throws SQLException {
        Instant deadline = rig.now().plus(FAULT_WINDOW);
        Map<Point, WorkflowInstanceId> started = new LinkedHashMap<>();
        for (Point point : Point.values()) {
            faults.arm(point, reference(point));
        }
        for (Point point : Point.values()) {
            started.put(point, rig.start(reference(point), deadline, BUDGET));
        }
        for (Map.Entry<Point, WorkflowInstanceId> visit : started.entrySet()) {
            Point point = visit.getKey();
            awaitFailed(rig, visit.getValue(), point.label(), () -> countsOf(faults, point));
        }
        assertThat(rig.now())
                .as("every visit failed before its cutoff, so no visit took the elapsed route instead of reaching"
                        + " its fault; the machine was too slow for the window")
                .isBefore(deadline);
        for (Map.Entry<Point, WorkflowInstanceId> visit : started.entrySet()) {
            Point point = visit.getKey();
            long hits = faults.hits(point);
            if (point.returnsBadTime()) {
                assertThat(hits)
                        .as(point.label() + ": the intended time read returned a bad time")
                        .isPositive();
            } else {
                assertThat(hits)
                        .as(point.label() + ": the intended write or read failed, once, and the segment was not"
                                + " retried by the executor")
                        .isEqualTo(1);
            }
            assertFailureKept(rig, visit.getValue(), reference(point), point.label());
        }

        // When the faults are gone and the database clock has passed the cutoff, a retry takes the elapsed route
        faults.disarm();
        AdmissionRig.until(
                "the database clock to pass the cutoff", () -> !rig.now().isBefore(deadline));
        started.values().forEach(id -> retry(rig, id));
        started.forEach(
                (point, id) -> assertTookElapsed(rig, id, reference(point), deadline.toString(), point.label()));
    }

    private static String reference(Point point) {
        return REFERENCE_PREFIX + point.label();
    }

    /** The counts at the moment of a failure: read then, never before the wait, so that they are current. */
    private static String countsOf(AdmissionWriteFaults faults, Point point) {
        try {
            return ", fault " + point.label() + " fired " + faults.hits(point) + " time(s), " + faults.unresolved()
                    + " workflow write(s) had no resolvable reference";
        } catch (SQLException e) {
            return ", fault counts unreadable: " + e.getMessage();
        }
    }

    // --- The failed segment ---

    /**
     * Waits for the instance to be failed, which a broken admission must cause. An instance that is admitted or that
     * completes instead is reported at once, with what is there and the counts of the faults read at that moment.
     */
    private static void awaitFailed(AdmissionRig rig, WorkflowInstanceId id, String label, Supplier<String> detail) {
        try {
            AdmissionRig.until(label + ": the segment to fail", () -> {
                String status = rig.status(id);
                return "FAILED".equals(status) || "WAITING".equals(status) || "COMPLETED".equals(status);
            });
        } catch (AssertionError timeout) {
            throw notFailed(rig, id, detail, timeout.getMessage(), timeout);
        }
        if (!"FAILED".equals(rig.status(id))) {
            throw notFailed(rig, id, detail, label + ": the segment was not failed by its fault", null);
        }
    }

    private static AssertionError notFailed(
            AdmissionRig rig, WorkflowInstanceId id, Supplier<String> detail, String message, Throwable cause) {
        return new AssertionError(
                message + " — the instance is " + rig.status(id) + " with history " + rig.history(id) + detail.get()
                        + "; a broken admission must fail the segment, never be admitted or take the elapsed route",
                cause);
    }

    /** What a failure keeps, and that nothing of the admission is kept with it. */
    private static void assertFailureKept(AdmissionRig rig, WorkflowInstanceId id, String reference, String label) {
        Row instance = rig.instance(id);
        assertThat(instance.getString("status")).as(label).isEqualTo("FAILED");
        assertThat(instance.getString("error_type"))
                .as(label + ": the failure is recorded on the instance")
                .isNotBlank();
        assertThat(instance.getString("error_message"))
                .as(label + ": the failure has a message")
                .isNotBlank();
        assertStartFailureRecorded(rig, id, label);
        assertNothingOfAdmission(rig, id, reference, label, false);
    }

    private static void assertStartFailureRecorded(AdmissionRig rig, WorkflowInstanceId id, String label) {
        List<Row> start = rig.rows(
                "SELECT last_error FROM workflow_commands WHERE workflow_id = $1 AND kind = 'START'", id.value());
        assertThat(start).as(label + ": one start command").hasSize(1);
        assertThat(start.getFirst().getString("last_error"))
                .as(label + ": the failed command keeps its error")
                .isNotBlank();
    }

    /**
     * No row, announcement, wait, timer, command, recorded side effect or decision of an admission, and no progress to
     * a wait. A decision is allowed once the instance has been decided: the elapsed one, which also leaves its one
     * row, stored settled as expired.
     */
    private static void assertNothingOfAdmission(
            AdmissionRig rig, WorkflowInstanceId id, String reference, String label, boolean decided) {
        String ofVisit = "FROM outbox WHERE (headers->>'x-workflow-id' = $1 OR payload->>'reference' = $2)";
        assertThat(count(rig, "SELECT count(*) AS n " + ofVisit, id.value().toString(), reference))
                .as(
                        decided
                                ? label + ": the elapsed visit stored one row"
                                : label + ": no outbox row, and so no announcement, survives")
                .isEqualTo(decided ? 1 : 0);
        if (decided) {
            assertThat(count(
                            rig,
                            "SELECT count(*) AS n " + ofVisit + " AND state = 'PUBLISHED' AND skip_reason = 'EXPIRED'"
                                    + " AND attempt = 0 AND claim_token IS NULL",
                            id.value().toString(),
                            reference))
                    .as(label + ": that row is stored settled as expired, uncharged and never claimed")
                    .isOne();
        }
        assertThat(count(rig, "SELECT count(*) AS n FROM workflow_signal_waits WHERE instance_id = $1", id.value()))
                .as(label + ": no reply wait survives")
                .isZero();
        assertThat(count(rig, "SELECT count(*) AS n FROM workflow_timers WHERE workflow_id = $1", id.value()))
                .as(label + ": no timer survives")
                .isZero();
        assertThat(count(
                        rig,
                        "SELECT count(*) AS n FROM workflow_commands WHERE workflow_id = $1" + " AND kind NOT IN "
                                + RECOVERY_COMMANDS,
                        id.value()))
                .as(label + ": no timer, signal or other command survives")
                .isZero();
        List<String> history = rig.history(id);
        assertThat(history)
                .as(label + ": nothing the admission records survives")
                .doesNotContainAnyElementsOf(ADMISSION_ENTRIES);
        if (!decided) {
            assertThat(history).as(label + ": no decision survives").doesNotContain("DECISION");
        }
        Row instance = rig.instance(id);
        assertThat(instance.getString("status"))
                .as(label + ": no progress to a wait")
                .isNotEqualTo("WAITING");
        assertThat(instance.getString("wait_type"))
                .as(label + ": no wait is recorded")
                .isNull();
        assertThat(instance.getString("wait_key"))
                .as(label + ": no wait key is recorded")
                .isNull();
    }

    // --- The retry ---

    private static void retry(AdmissionRig rig, WorkflowInstanceId id) {
        AdmissionRig.await(rig.pool.withTransaction(
                tx -> rig.graph.transactionalOperations().retry(id, tx)));
    }

    /**
     * The instance stays failed until the executor has run the retry, so the wait is on the retry command, and the
     * result is the elapsed route: completed at the elapsed step with the state exactly as the start made it, and
     * nothing of an admission, while the legitimate record of the failure is still there. The retry initialized the
     * state again, so it is one completed retry command, and its segment is the only one in the history that follows
     * the failure: its receipt, the start, the baseline, one elapsed and one completed decision, the completion and
     * the command's completion, each written once and attributed to that retry.
     */
    private static void assertTookElapsed(
            AdmissionRig rig, WorkflowInstanceId id, String reference, String cutoff, String label) {
        AdmissionRig.until(label + ": the retry to settle", () -> !rig.rows(
                        "SELECT 1 FROM workflow_commands WHERE workflow_id = $1 AND kind = 'RETRY'"
                                + " AND state NOT IN " + UNSETTLED_COMMANDS,
                        id.value())
                .isEmpty());
        Row instance = rig.instance(id);
        assertThat(instance.getString("status"))
                .as(label + ": the retried visit takes the elapsed route; its error is "
                        + instance.getString("error_message"))
                .isEqualTo("COMPLETED");
        assertThat(instance.getString("current_step_id")).as(label).isEqualTo("closed");
        JsonObject state = rig.state(id);
        assertThat(state.getString("reference"))
                .as(label + ": the state is unchanged")
                .isEqualTo(reference);
        assertThat(state.getString("cutoff"))
                .as(label + ": the deadline is unchanged")
                .isEqualTo(cutoff);
        assertThat(state.getString("result"))
                .as(label + ": no reply, failure or timeout was applied")
                .isNull();
        assertNothingOfAdmission(rig, id, reference, label, true);
        assertRetrySegment(rig, id, label);
        assertStartFailureRecorded(rig, id, label);
    }

    /** The commands and the history entries that a retry of an instance without a state leaves, each once. */
    private static void assertRetrySegment(AdmissionRig rig, WorkflowInstanceId id, String label) {
        List<Row> retries = rig.rows(
                "SELECT id, state FROM workflow_commands WHERE workflow_id = $1 AND kind = 'RETRY'", id.value());
        assertThat(retries).as(label + ": one retry command").hasSize(1);
        assertThat(retries.getFirst().getString("state"))
                .as(label + ": the retry was applied, not settled as stale or rejected")
                .isEqualTo("COMPLETE");
        long retry = retries.getFirst().getLong("id");

        List<Row> entries = rig.rows(
                "SELECT entry_type, command_id, step_id, outcome FROM workflow_history WHERE workflow_id = $1"
                        + " ORDER BY sequence",
                id.value());
        List<String> types =
                entries.stream().map(entry -> entry.getString("entry_type")).toList();
        assertThat(types)
                .as(label + ": a retry that initializes records no RETRIED entry, which is for reopening a state")
                .doesNotContain("RETRIED");
        assertThat(Collections.frequency(types, "FAILED"))
                .as(label + ": the failure is recorded once")
                .isOne();
        assertThat(Collections.frequency(types, "COMMAND_RECEIVED"))
                .as(label + ": the failed start's receipt was rolled back with its segment, only the retry's remains")
                .isOne();
        int received = types.indexOf("COMMAND_RECEIVED");
        assertThat(types.indexOf("FAILED"))
                .as(label + ": the failure comes before the retry")
                .isLessThan(received);
        assertThat(types.subList(received, types.size()))
                .as(label + ": the history of the retry segment, with no duplicate")
                .containsExactly(
                        "COMMAND_RECEIVED",
                        "START",
                        "STATE_BASELINE",
                        "DECISION",
                        "DECISION",
                        "COMPLETED",
                        "COMMAND_COMPLETED");

        List<Row> segment = entries.subList(received, entries.size());
        for (Row entry : segment) {
            String type = entry.getString("entry_type");
            if (type.equals("COMMAND_RECEIVED")
                    || type.equals("STATE_BASELINE")
                    || type.equals("DECISION")
                    || type.equals("COMMAND_COMPLETED")) {
                assertThat(entry.getLong("command_id"))
                        .as(label + ": the retry command of " + type)
                        .isEqualTo(retry);
            }
        }
        List<Row> decisions = segment.stream()
                .filter(entry -> entry.getString("entry_type").equals("DECISION"))
                .toList();
        assertThat(decisions.stream()
                        .map(decision -> decision.getString("step_id") + ":" + decision.getString("outcome"))
                        .toList())
                .as(label + ": one elapsed decision at the call, then one completed decision at the closing step")
                .containsExactly(AdmissionGraph.PROBE + ":elapsed", AdmissionGraph.CLOSED + ":completed");
    }

    // --- The end state ---

    /** Of everything the test wrote, only the two healthy visits and the settled rows of the retried ones remain. */
    private static void assertOnlyHealthyAdmissionsRemain(AdmissionRig rig) {
        assertThat(count(rig, "SELECT count(*) AS n FROM outbox WHERE state = 'PENDING'"))
                .as("only the healthy rows wait in the outbox")
                .isEqualTo(2);
        assertThat(count(rig, "SELECT count(*) AS n FROM outbox"))
                .as("the healthy rows and one settled row for each retried visit are in the outbox")
                .isEqualTo(2 + EXPIRED_ROWS);
        assertThat(count(rig, "SELECT count(*) AS n FROM workflow_signal_waits"))
                .as("only the healthy waits are open")
                .isEqualTo(2);
        assertThat(count(rig, "SELECT count(*) AS n FROM workflow_timers"))
                .as("only the healthy timers are stored")
                .isEqualTo(2);
    }

    /** An elapsed cutoff on a fresh visit, so that the elapsed route is also proven without a failure before it. */
    private static void assertElapsedOnFreshVisit(AdmissionRig rig) {
        Instant past = rig.now().minus(Duration.ofMinutes(1));
        WorkflowInstanceId id = rig.start(REFERENCE_PREFIX + "elapsed", past, BUDGET);
        rig.progress(id, "the fresh visit past its cutoff to complete", () -> "COMPLETED".equals(rig.status(id)));
        rig.assertElapsed(id);
    }

    private static long count(AdmissionRig rig, String sql, Object... arguments) {
        return rig.rows(sql, arguments).getFirst().getLong("n");
    }

    /**
     * A listener on the outbox's channel. It never waits for silence: a later announcement of a visit that did commit
     * is the marker that every earlier announcement has been delivered, because the database delivers in commit order.
     */
    private static final class Notifications implements AutoCloseable {
        private final Connection connection;
        private final PGConnection postgres;
        private final List<String> received = new ArrayList<>();

        private Notifications(Connection connection) throws SQLException {
            this.connection = connection;
            this.postgres = connection.unwrap(PGConnection.class);
        }

        static Notifications listen(PostgresContainer db) throws SQLException {
            Connection connection = ParcelFixture.connect(db);
            try (Statement statement = connection.createStatement()) {
                statement.execute("LISTEN " + CHANNEL);
                return new Notifications(connection);
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        }

        /** Waits for the given number of announcements and returns every one received since the last call. */
        List<String> next(int count, String label) {
            AdmissionRig.until(label, () -> {
                poll();
                return received.size() >= count;
            });
            return drain();
        }

        /** The announcements that have been delivered by now, after a round trip that delivers every earlier one. */
        List<String> pending() {
            poll();
            return drain();
        }

        private void poll() {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT 1");
                PGNotification[] arrived = postgres.getNotifications();
                if (arrived != null) {
                    for (PGNotification notification : arrived) {
                        received.add(notification.getParameter());
                    }
                }
            } catch (SQLException e) {
                throw new AssertionError("Cannot read the announcements", e);
            }
        }

        private List<String> drain() {
            List<String> drained = List.copyOf(received);
            received.clear();
            return drained;
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }
}
