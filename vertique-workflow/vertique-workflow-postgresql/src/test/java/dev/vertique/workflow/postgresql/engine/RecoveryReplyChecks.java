// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.OutboxPermanentFailure;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Tracking;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import org.assertj.core.api.SoftAssertions;

/**
 * What happens to a bounded call whose answer is a failure, and to a bounded call whose answer cannot be applied.
 *
 * <p>The first cases give a bounded call, each in its own run, a timely permanent failure, a timely exhausted
 * failure and a timely refused reply. Each answer is recorded once and applied by the failure reducer alone: the
 * success reducer and the timeout reducer never run, the wait and the timer are gone, and the service is called once.
 *
 * <p>The last case lets the success reducer throw. The answer is recorded before the cutoff E and parked, the
 * instance fails, and the database clock passes E while it is failed: a due timeout does not win, because a recorded
 * answer excludes it. The reducer is then repaired and the visit retried after E. The parked answer is applied once,
 * by the repaired reducer, with no new outbox row and no second call of the service.
 */
final class RecoveryReplyChecks {

    /** The reply budget of the bounded visits is the long one, so that no case reaches its cutoff. */
    private static final Duration AMPLE = Duration.ofMinutes(10);

    /** How long past E the database clock runs before the failed visit is retried, so the executor sees the due timer. */
    private static final Duration PAST_CUTOFF = Duration.ofMillis(800);

    /** The oversized reply the service API refuses to carry, in characters. */
    private static final int OVERSIZED = 300_000;

    /** A service failure the target marks as permanent. */
    private static final class PermanentProblem extends RuntimeException implements OutboxPermanentFailure {}

    private static final String ONE_ATTEMPT_TRIGGER = "zz_recovery_one_attempt";

    private RecoveryReplyChecks() {}

    /**
     * Runs the three failure cases and the parked reducer case, each on a node of its own.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void recoverFailedReducer(Vertx vertx, PostgresContainer db) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        failureCases(vertx, db, softly);
        AdmissionRig.reset(db);
        repairParkedReducer(vertx, db, softly);
        softly.assertAll();
    }

    // --- Failure answers ---

    private record FailureCase(
            String name, String reference, Function<Integer, Future<Tracking>> service, String expected) {}

    private static void failureCases(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        List<FailureCase> cases = List.of(
                new FailureCase(
                        "permanent",
                        "failure-permanent",
                        call -> Future.failedFuture(new PermanentProblem()),
                        "failed:PERMANENT:1"),
                new FailureCase(
                        "exhausted",
                        "exhausted",
                        call -> Future.failedFuture(new IllegalStateException("target unavailable")),
                        "failed:RETRIES_EXHAUSTED:1"),
                new FailureCase(
                        "refused",
                        "failure-refused",
                        call -> Future.succeededFuture(new Tracking("x".repeat(OVERSIZED))),
                        "failed:REPLY_REFUSED:1"));
        for (FailureCase failureCase : cases) {
            try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
                node.exec("CREATE FUNCTION " + ONE_ATTEMPT_TRIGGER + "() RETURNS trigger LANGUAGE plpgsql AS $$"
                        + " BEGIN IF NEW.payload->>'reference' = 'exhausted' THEN NEW.max_attempts := 1; END IF;"
                        + " RETURN NEW; END $$");
                node.exec("CREATE TRIGGER " + ONE_ATTEMPT_TRIGGER + " BEFORE INSERT ON outbox FOR EACH ROW EXECUTE"
                        + " FUNCTION " + ONE_ATTEMPT_TRIGGER + "()");
                failureCase(node, softly, failureCase);
            }
            try {
                AdmissionRig.clean(db);
            } catch (java.sql.SQLException e) {
                throw new AssertionError("The database could not be cleaned after " + failureCase.name(), e);
            }
        }
    }

    private static void failureCase(RecoveryNode node, SoftAssertions softly, FailureCase failureCase) {
        String name = failureCase.name();
        String reference = failureCase.reference();
        node.service().script(reference, failureCase.service());
        Instant deadline = node.ahead(AMPLE);

        // Given a bounded call whose service answers with a failure in time
        WorkflowInstanceId id = node.start(RecoveryGraph.BOUNDED_LONG, reference, deadline);
        // When the failure is recorded and applied
        AdmissionRig.until(
                name + ": the visit to complete or to fail",
                () -> "COMPLETED".equals(node.status(id)) || "FAILED".equals(node.status(id)));

        // Then only the failure reducer ran, once, and its answer is the only winner
        softly.assertThat(node.status(id)).as(name + ": the visit completes").isEqualTo("COMPLETED");
        softly.assertThat(node.result(id))
                .as(name + ": the failure route is taken")
                .isEqualTo(failureCase.expected());
        softly.assertThat(node.reducers().ran(reference))
                .as(name + ": only the failure reducer ran, once")
                .containsExactly(failureCase.expected());
        List<Row> signals = node.signals(id);
        softly.assertThat(signals).as(name + ": one recorded answer").hasSize(1);
        softly.assertThat(signals.stream().map(row -> row.getString("state")))
                .as(name + ": the answer is applied")
                .containsExactly("COMPLETE");
        softly.assertThat(node.rows("SELECT 1 FROM workflow_signal_waits WHERE instance_id = $1", id.value()))
                .as(name + ": the wait is consumed")
                .isEmpty();
        softly.assertThat(node.rows(
                        "SELECT 1 FROM workflow_timers WHERE workflow_id = $1 AND status = 'SCHEDULED'", id.value()))
                .as(name + ": no timeout is left to fire")
                .isEmpty();
        softly.assertThat(node.service().calls(reference))
                .as(name + ": the service is called once")
                .hasSize(1);
        softly.assertThat(node.rows(
                        "SELECT 1 FROM outbox WHERE headers->>'x-workflow-id' = $1",
                        id.value().toString()))
                .as(name + ": one outbox row, no redispatch")
                .hasSize(1);
        Row row = node.outbox(id);
        softly.assertThat(row.getString("skip_reason"))
                .as(name + ": a failure answer is not a skip")
                .isNull();
    }

    // --- A reducer that throws ---

    private static void repairParkedReducer(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        String name = "parked";
        String reference = "parked";
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
            // Given a success reducer that throws and a bounded call whose service answers in time
            node.reducers().breakReply();
            Instant deadline = node.ahead(AMPLE);
            WorkflowInstanceId id = node.start(RecoveryGraph.BOUNDED_SHORT, reference, deadline);

            // When the answer is recorded before E and the application fails
            AdmissionRig.until(
                    name + ": the answer to be parked",
                    () -> "FAILED".equals(node.status(id))
                            && node.signals(id).stream().anyMatch(row -> "PARKED".equals(row.getString("state"))));
            Row outbox = node.outbox(id);
            Instant expiresAt = AdmissionRig.instant(outbox, "expires_at");
            Instant recordedAt = AdmissionRig.instant(node.signals(id).getFirst(), "recorded_at");
            assertThat(recordedAt)
                    .as("Setup: " + name
                            + ": the answer must be recorded strictly before E, or this proof ran too slowly")
                    .isBefore(expiresAt);

            // And the database clock passes E while the visit is failed
            node.untilDatabaseReaches(expiresAt.plus(PAST_CUTOFF));

            // Then the due timeout has not won: the answer is parked, the wait is open and nothing else was applied
            softly.assertThat(node.status(id))
                    .as(name + ": the visit stays failed after E")
                    .isEqualTo("FAILED");
            softly.assertThat(node.result(id)).as(name + ": no result after E").isNull();
            softly.assertThat(node.reducers().ran(reference))
                    .as(name + ": only the broken reply reducer ran, and no timeout")
                    .containsExactly(RecoveryGraph.RAN_REPLY_THREW);
            softly.assertThat(node.rows("SELECT 1 FROM workflow_signal_waits WHERE instance_id = $1", id.value()))
                    .as(name + ": the wait is still open while parked")
                    .hasSize(1);
            softly.assertThat(node.signals(id).stream().map(signal -> signal.getString("state")))
                    .as(name + ": the answer is parked, not lost")
                    .containsExactly("PARKED");
            softly.assertThat(node.service().calls(reference))
                    .as(name + ": one call before the repair")
                    .hasSize(1);
            long entry = node.entryId(id);

            // When the reducer is repaired and the visit is retried after E
            node.reducers().repairReply();
            node.retry(id);
            AdmissionRig.until(name + ": the parked answer to be applied", () -> "COMPLETED".equals(node.status(id)));

            // Then the parked answer applied once, the timeout never won and nothing was dispatched again
            softly.assertThat(node.status(id))
                    .as(name + ": the visit completes")
                    .isEqualTo("COMPLETED");
            softly.assertThat(node.result(id))
                    .as(name + ": the answer wins after E")
                    .isEqualTo("received");
            softly.assertThat(node.reducers().ran(reference))
                    .as(name + ": one failed application, one repaired application, no timeout")
                    .containsExactly(RecoveryGraph.RAN_REPLY_THREW, RecoveryGraph.RAN_REPLY);
            softly.assertThat(node.signals(id).stream().map(signal -> signal.getString("state")))
                    .as(name + ": the one answer is applied")
                    .containsExactly("COMPLETE");
            softly.assertThat(node.rows("SELECT 1 FROM workflow_signal_waits WHERE instance_id = $1", id.value()))
                    .as(name + ": the wait is consumed")
                    .isEmpty();
            softly.assertThat(node.rows(
                            "SELECT 1 FROM workflow_timers WHERE workflow_id = $1 AND status = 'SCHEDULED'",
                            id.value()))
                    .as(name + ": no timeout is left to fire")
                    .isEmpty();
            softly.assertThat(
                            node
                                    .rows(
                                            "SELECT id FROM outbox WHERE headers->>'x-workflow-id' = $1",
                                            id.value().toString())
                                    .stream()
                                    .map(row -> row.getLong("id")))
                    .as(name + ": the same single outbox row, no new one")
                    .containsExactly(entry);
            softly.assertThat(node.service().calls(reference))
                    .as(name + ": the service is not called again")
                    .hasSize(1);
            softly.assertThat(node.outbox(id).getInteger("attempt"))
                    .as(name + ": no attempt is charged")
                    .isZero();
        }
    }
}
