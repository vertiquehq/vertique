// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.exception.WorkflowSignalNoMatchException;
import dev.vertique.workflow.migration.MigrationContext;
import dev.vertique.workflow.migration.MigrationResult;
import dev.vertique.workflow.migration.WorkflowMigrationHandler;
import dev.vertique.workflow.ops.SignalProvenance;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.Tracking;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.assertj.core.api.SoftAssertions;

/**
 * A visit that waits for its reply and is migrated to another version of its definition, or retried.
 *
 * <p>Every case starts with a persisted waiting visit whose call is admitted and not yet delivered, so that an old
 * attempt is outstanding. The migration maps the visit back onto its call; the next version recomputes the cutoff
 * from the migrated state.
 *
 * <ul>
 *   <li>Before the cutoff the old handle is invalidated, a late reply on it is refused, and a fresh visit entry is
 *       admitted: a new ordinary service row with an expiry, a wait and a timer. The old row, delivered later, is
 *       skipped without a send.
 *   <li>After the cutoff the visit takes the elapsed edge: no wait or timer is written, the new row is stored
 *       already settled as expired and never sent, and the old row is skipped.
 *   <li>A retry of a visit that failed at its wait keeps the original wait, timer and due time E, and writes no row.
 *   <li>An ordinary call that waits for its reply still calls its service again on a migration.
 * </ul>
 */
final class RecoveryMigrationChecks {

    private static final Duration AMPLE = Duration.ofHours(1);

    /** A cutoff long gone, which a migrated state can carry. */
    private static final String PAST = "2000-01-01T00:00:00Z";

    /** The next versions of the bounded and ordinary definitions, and the migrations onto them. */
    private static final RecoveryGraph.Variant NEXT_VERSIONS = new RecoveryGraph.Variant() {
        @Override
        public List<WorkflowDefinition<?, ?>> definitions(RecoveryGraph.Reducers reducers) {
            return List.of(
                    new RecoveryGraph.Call(
                            RecoveryGraph.BOUNDED_LONG,
                            2,
                            RecoveryGraph.LONG_BUDGET,
                            true,
                            reducers,
                            "closed",
                            "received"),
                    new RecoveryGraph.Call(
                            RecoveryGraph.ORDINARY,
                            2,
                            RecoveryGraph.LONG_BUDGET,
                            false,
                            reducers,
                            "closed",
                            "received"));
        }

        @Override
        public Set<WorkflowMigrationHandler<?, ?>> migrations() {
            return Set.of(new Remap(RecoveryGraph.BOUNDED_LONG), new Remap(RecoveryGraph.ORDINARY));
        }
    };

    /** Maps a visit back onto the wait of its call; a visit whose label starts with "after" gets a cutoff long gone. */
    private record Remap(String definitionId)
            implements WorkflowMigrationHandler<RecoveryGraph.State, RecoveryGraph.State> {

        @Override
        public long fromDefinitionVersion() {
            return 1L;
        }

        @Override
        public long targetDefinitionVersion() {
            return 2L;
        }

        @Override
        public Class<RecoveryGraph.State> sourceStateType() {
            return RecoveryGraph.State.class;
        }

        @Override
        public Class<RecoveryGraph.State> targetStateType() {
            return RecoveryGraph.State.class;
        }

        @Override
        public MigrationResult<RecoveryGraph.State> migrate(RecoveryGraph.State state, MigrationContext ctx) {
            String cutoff = state.reference().startsWith("after") ? PAST : state.cutoff();
            return MigrationResult.continueAt(
                    new RecoveryGraph.State(state.reference(), cutoff, state.result()), RecoveryGraph.PROBE + ".reply");
        }
    }

    private RecoveryMigrationChecks() {}

    /**
     * Runs the migration cases and the retry case on one node.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void migrateWaitingProbe(Vertx vertx, PostgresContainer db) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L, NEXT_VERSIONS)) {
            node.pauseRelay();
            Visit before = migrateBeforeCutoff(node, softly);
            Visit after = migrateAfterCutoff(node, softly);
            Visit ordinary = migrateOrdinary(node, softly);
            Visit retried = retryOriginalWait(node, softly);

            // When the relay delivers what the old attempts left
            node.resumeRelay();
            AdmissionRig.until(
                    "the visits to complete",
                    () -> "COMPLETED".equals(node.status(before.id()))
                            && "COMPLETED".equals(node.status(ordinary.id()))
                            && node.outboxRows(after.id()).stream()
                                    .allMatch(row -> "PUBLISHED".equals(row.getString("state")))
                            && node.outboxRows(retried.id()).stream()
                                    .allMatch(row -> "PUBLISHED".equals(row.getString("state")))
                            && node.outboxRows(before.id()).stream()
                                    .allMatch(row -> "PUBLISHED".equals(row.getString("state")))
                            && node.outboxRows(ordinary.id()).stream()
                                    .allMatch(row -> "PUBLISHED".equals(row.getString("state"))));

            // Then the old rows of a bounded visit are skipped without a send, and the fresh one is the only call
            List<Row> oldBefore = node.outboxRows(before.id());
            softly.assertThat(oldBefore.stream().map(row -> String.valueOf(row.getValue("skip_reason"))))
                    .as("before the cutoff: the old row is skipped, the fresh row is delivered")
                    .containsExactly("CLOSED", "null");
            softly.assertThat(node.service().calls("before-d"))
                    .as("before the cutoff: only the fresh row reached the service")
                    .hasSize(1);
            softly.assertThat(node.result(before.id()))
                    .as("before the cutoff: the fresh entry's reply was applied")
                    .isEqualTo(RecoveryGraph.RECEIVED);
            softly.assertThat(node.reducers().ran("before-d"))
                    .as("before the cutoff: one application")
                    .containsExactly(RecoveryGraph.RAN_REPLY);
            softly.assertThat(node.outboxRows(after.id()).stream()
                            .map(row -> String.valueOf(row.getValue("skip_reason"))))
                    .as("after the cutoff: the old row is skipped, the new row was stored as expired")
                    .containsExactly("CLOSED", "EXPIRED");
            softly.assertThat(node.service().calls("after-d"))
                    .as("after the cutoff: the service is never called")
                    .isEmpty();
            softly.assertThat(node.outboxRows(retried.id()).stream()
                            .map(row -> String.valueOf(row.getValue("skip_reason"))))
                    .as("retried wait: the one row is skipped, its visit has ended")
                    .hasSize(1)
                    .isSubsetOf("CLOSED", "EXPIRED");
            softly.assertThat(node.service().calls("retried"))
                    .as("retried wait: the service is never called")
                    .isEmpty();

            // And an ordinary call's old row is settled without a send, because no wait answers for it any more
            List<Row> ordinaryRows = node.outboxRows(ordinary.id());
            softly.assertThat(node.service().calls("ordinary").stream().map(call -> call.messageId()))
                    .as("ordinary call: only the fresh row reached the service")
                    .containsExactly(ordinaryRows.getLast().getLong("id"));
            softly.assertThat(node.reducers().ran("ordinary"))
                    .as("ordinary call: one application")
                    .containsExactly(RecoveryGraph.RAN_REPLY);
            softly.assertThat(node.signals(ordinary.id()))
                    .as("ordinary call: one recorded reply")
                    .hasSize(1);
        }
        softly.assertAll();
    }

    /** What a case leaves for the end of the proof. */
    private record Visit(WorkflowInstanceId id) {}

    // --- A migration before the cutoff ---

    private static Visit migrateBeforeCutoff(RecoveryNode node, SoftAssertions softly) {
        String name = "before the cutoff";
        // Given a waiting visit with its call admitted and not delivered
        WorkflowInstanceId id = node.startVersion(RecoveryGraph.BOUNDED_LONG, 1L, "before-d", node.ahead(AMPLE));
        AdmissionRig.until(
                name + ": the admitted call",
                () -> node.outbox(id) != null && node.waits(id).size() == 1);
        Row oldRow = node.outbox(id);
        UUID oldWait = node.waits(id).getFirst().getUUID("wait_id");
        UUID oldTimer = node.timers(id).getFirst().getUUID("timer_id");
        String oldHash = node.instance(id).getString("plan_hash");

        // When the visit is migrated to the next version
        node.migrate(id, 2L);
        AdmissionRig.until(name + ": the fresh entry", () -> {
            Row instance = node.instance(id);
            return instance.getLong("definition_version") == 2L
                    && node.waits(id).size() == 1
                    && !oldWait.equals(node.waits(id).getFirst().getUUID("wait_id"))
                    && node.outboxRows(id).size() == 2;
        });

        // Then a fresh id was admitted with a fresh row, wait and timer, and the old ones are retired
        Row instance = node.instance(id);
        softly.assertThat(instance.getString("status"))
                .as(name + ": still waiting")
                .isEqualTo("WAITING");
        softly.assertThat(instance.getString("plan_hash"))
                .as(name + ": the pin follows the migration")
                .isNotEqualTo(oldHash);
        List<Row> rows = node.outboxRows(id);
        softly.assertThat(rows).as(name + ": the old row and one fresh row").hasSize(2);
        Row fresh = rows.getLast();
        softly.assertThat(fresh.getLong("id")).as(name + ": a fresh row").isNotEqualTo(oldRow.getLong("id"));
        softly.assertThat(fresh.getString("destination_type"))
                .as(name + ": the fresh row is an ordinary service row with an expiry")
                .isEqualTo("SERVICE");
        softly.assertThat(AdmissionRig.instant(fresh, "expires_at"))
                .as(name + ": the fresh row carries its expiry")
                .isNotNull();
        softly.assertThat(AdmissionRig.instant(fresh, "admitted_at"))
                .as(name + ": the fresh row has no reserved admission time")
                .isNull();
        softly.assertThat(rows.getFirst().getString("state"))
                .as(name + ": the old row is untouched while the relay is paused")
                .isEqualTo("PENDING");
        Row wait = node.waits(id).getFirst();
        softly.assertThat(wait.getUUID("wait_id"))
                .as(name + ": a fresh wait id")
                .isNotEqualTo(oldWait);
        softly.assertThat(AdmissionRig.instant(wait, "reply_expires_at"))
                .as(name + ": the fresh wait carries the fresh cutoff E")
                .isEqualTo(AdmissionRig.instant(fresh, "expires_at"));
        softly.assertThat(String.valueOf(fresh.getValue("metadata")))
                .as(name + ": the fresh row answers the fresh wait")
                .contains(wait.getUUID("wait_id").toString());
        List<Row> timers = node.timers(id);
        softly.assertThat(timers.stream().map(row -> row.getString("status")))
                .as(name + ": the old timer is cancelled and one fresh timer is scheduled")
                .containsExactly("CANCELLED", "SCHEDULED");
        softly.assertThat(timers.getFirst().getUUID("timer_id"))
                .as(name + ": the cancelled timer is the old one")
                .isEqualTo(oldTimer);
        softly.assertThat(AdmissionRig.instant(timers.getLast(), "fire_at"))
                .as(name + ": the fresh timer is due at the fresh E")
                .isEqualTo(AdmissionRig.instant(fresh, "expires_at"));

        // And a late reply on the old handle is refused and changes nothing
        softly.assertThat(lateReply(node, id, oldWait, "before-d"))
                .as(name + ": a late reply on the old handle")
                .isEqualTo("NO_MATCH");
        softly.assertThat(node.signals(id)).as(name + ": no reply was recorded").isEmpty();
        softly.assertThat(node.waits(id).stream().map(row -> row.getUUID("wait_id")))
                .as(name + ": the fresh wait is still open")
                .doesNotContain(oldWait);
        return new Visit(id);
    }

    // --- A migration after the cutoff ---

    private static Visit migrateAfterCutoff(RecoveryNode node, SoftAssertions softly) {
        String name = "after the cutoff";
        // Given a waiting visit with its call admitted and not delivered, whose migrated state carries a past cutoff
        WorkflowInstanceId id = node.startVersion(RecoveryGraph.BOUNDED_LONG, 1L, "after-d", node.ahead(AMPLE));
        AdmissionRig.until(
                name + ": the admitted call",
                () -> node.outbox(id) != null && node.waits(id).size() == 1);
        UUID oldWait = node.waits(id).getFirst().getUUID("wait_id");
        long oldRow = node.entryId(id);

        // When the visit is migrated
        node.migrate(id, 2L);
        AdmissionRig.until(name + ": the visit to take the elapsed edge", () -> "COMPLETED".equals(node.status(id)));

        // Then it took the closed edge, wrote only a row stored as expired, and its old wait and timer are gone
        Row instance = node.instance(id);
        softly.assertThat(instance.getLong("definition_version"))
                .as(name + ": migrated")
                .isEqualTo(2L);
        softly.assertThat(instance.getString("current_step_id"))
                .as(name + ": the elapsed step")
                .isEqualTo("closed");
        softly.assertThat(node.result(id)).as(name + ": the state is unchanged").isNull();
        List<Row> rows = node.outboxRows(id);
        softly.assertThat(rows.getFirst().getLong("id"))
                .as(name + ": the old row first")
                .isEqualTo(oldRow);
        softly.assertThat(rows)
                .as(name + ": the old row and one row stored at the elapsed edge")
                .hasSize(2);
        Row settled = rows.getLast();
        softly.assertThat(settled.getString("destination_type"))
                .as(name + ": the new row is an ordinary service row")
                .isEqualTo("SERVICE");
        softly.assertThat(settled.getString("state"))
                .as(name + ": the new row is stored settled")
                .isEqualTo("PUBLISHED");
        softly.assertThat(settled.getString("skip_reason"))
                .as(name + ": the new row is stored as expired")
                .isEqualTo("EXPIRED");
        softly.assertThat(AdmissionRig.instant(settled, "published_at"))
                .as(name + ": the new row is settled at a time not before its expiry")
                .isAfterOrEqualTo(AdmissionRig.instant(settled, "expires_at"));
        softly.assertThat(settled.getString("claimed_by"))
                .as(name + ": no relay claimed the new row")
                .isNull();
        softly.assertThat(node.waits(id)).as(name + ": no wait").isEmpty();
        softly.assertThat(node.timers(id).stream().map(row -> row.getString("status")))
                .as(name + ": the old timer is cancelled and none is scheduled")
                .containsExactly("CANCELLED");
        softly.assertThat(node.reducers().ran("after-d"))
                .as(name + ": no reducer ran")
                .isEmpty();
        softly.assertThat(lateReply(node, id, oldWait, "after-d"))
                .as(name + ": a late reply on the old handle")
                .isEqualTo("NO_MATCH");
        softly.assertThat(node.signals(id)).as(name + ": no reply was recorded").isEmpty();
        return new Visit(id);
    }

    // --- An ordinary call ---

    private static Visit migrateOrdinary(RecoveryNode node, SoftAssertions softly) {
        String name = "ordinary call";
        // Given a waiting ordinary call with its row not delivered
        WorkflowInstanceId id = node.startVersion(RecoveryGraph.ORDINARY, 1L, "ordinary", null);
        AdmissionRig.until(
                name + ": the call",
                () -> node.outbox(id) != null && node.waits(id).size() == 1);
        UUID oldWait = node.waits(id).getFirst().getUUID("wait_id");

        // When the visit is migrated onto its reply wait
        node.migrate(id, 2L);
        AdmissionRig.until(name + ": the call to be driven again", () -> {
            Row instance = node.instance(id);
            return instance.getLong("definition_version") == 2L
                    && node.waits(id).size() == 1
                    && !oldWait.equals(node.waits(id).getFirst().getUUID("wait_id"))
                    && node.outboxRows(id).size() == 2;
        });

        // Then the call was driven again: a fresh wait and a second ordinary row, with the old wait gone
        softly.assertThat(node.outboxRows(id).stream().map(row -> row.getString("destination_type")))
                .as(name + ": two ordinary rows")
                .containsExactly("SERVICE", "SERVICE");
        softly.assertThat(node.timers(id).stream().map(row -> row.getString("status")))
                .as(name + ": the old timer is cancelled, a fresh one is scheduled")
                .containsExactly("CANCELLED", "SCHEDULED");
        softly.assertThat(lateReply(node, id, oldWait, "ordinary"))
                .as(name + ": a late reply on the old handle")
                .isEqualTo("NO_MATCH");
        return new Visit(id);
    }

    // --- A retry ---

    private static Visit retryOriginalWait(RecoveryNode node, SoftAssertions softly) {
        String name = "retried wait";
        // Given a waiting visit whose timeout reducer is broken, so that it fails at its wait when E passes
        node.reducers().breakTimeout();
        WorkflowInstanceId id = node.startVersion(RecoveryGraph.BOUNDED_SHORT, 1L, "retried", node.ahead(AMPLE));
        AdmissionRig.until(
                name + ": the admitted call",
                () -> node.outbox(id) != null && node.waits(id).size() == 1);
        Row original = node.outbox(id);
        UUID wait = node.waits(id).getFirst().getUUID("wait_id");
        UUID timer = node.timers(id).getFirst().getUUID("timer_id");
        Instant expiresAt = AdmissionRig.instant(original, "expires_at");
        AdmissionRig.until(name + ": the visit to fail at its wait", () -> "FAILED".equals(node.status(id)));
        softly.assertThat(node.waits(id).stream().map(row -> row.getUUID("wait_id")))
                .as(name + ": the failed visit keeps its wait")
                .containsExactly(wait);

        // When the reducer is repaired and the visit is retried
        node.reducers().repairTimeout();
        node.retry(id);
        AdmissionRig.until(name + ": the retried visit to complete", () -> "COMPLETED".equals(node.status(id)));

        // Then the original timer and due time were used again, and nothing was written for a new call
        softly.assertThat(node.result(id)).as(name + ": the timeout applied").isEqualTo(RecoveryGraph.NO_REPLY);
        softly.assertThat(node.reducers().ran("retried"))
                .as(name + ": the failed and the repaired application of the timeout")
                .containsExactly(RecoveryGraph.RAN_TIMEOUT_THREW, RecoveryGraph.RAN_TIMEOUT);
        softly.assertThat(node.outboxRows(id).stream().map(row -> row.getLong("id")))
                .as(name + ": no new row")
                .containsExactly(original.getLong("id"));
        softly.assertThat(AdmissionRig.instant(node.outbox(id), "expires_at"))
                .as(name + ": the row keeps E")
                .isEqualTo(expiresAt);
        List<Row> timers = node.timers(id);
        softly.assertThat(timers.stream().map(row -> row.getUUID("timer_id")))
                .as(name + ": no new timer, the original one is used")
                .containsExactly(timer);
        softly.assertThat(AdmissionRig.instant(timers.getFirst(), "fire_at"))
                .as(name + ": the timer is still due at the original E")
                .isEqualTo(expiresAt);
        softly.assertThat(node.count(
                        "SELECT count(*) FROM workflow_history WHERE workflow_id = $1 AND entry_type = 'SIDE_EFFECT_RECORDED'",
                        id.value()))
                .as(name + ": the call was recorded once")
                .isEqualTo(1L);
        return new Visit(id);
    }

    // --- Late replies ---

    /** What the reply consumer does with a reply for a wait: {@code NO_MATCH} when no wait answers, else the outcome. */
    private static String lateReply(RecoveryNode node, WorkflowInstanceId id, UUID waitId, String reference) {
        try {
            return AdmissionRig.await(node.pool.withTransaction(tx -> node.graph
                            .relayedSignals()
                            .signalWait(id, waitId, new Tracking(reference), SignalProvenance.completed(), tx)))
                    .outcome()
                    .name();
        } catch (AssertionError failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof WorkflowSignalNoMatchException) return "NO_MATCH";
            }
            throw failure;
        }
    }
}
