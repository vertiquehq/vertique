// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.ops.ReplyOutcomeObserver;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.plan.WorkflowPlan;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Characterizes the ordinary call that waits for its reply, as it behaves before any bounded-call change: the plan
 * graph, its hash and the stored type binding match archived literals, the outbox row and the wait commit in one
 * transaction with no earlier invocation of the service, and a reply recorded before a restart is applied exactly
 * once afterwards. The failure and the timeout route are exercised on the same actual service.
 *
 * <p>The class allows 120 seconds per test: the restart test starts two complete application graphs, each with a
 * relay and an executor, one after the other.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class ParcelRoundTripIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("workflow_parcel_round_trip_it");

    /** Keep the lease longer than the service send timeout while the probe holds a reply. */
    private static final long LEASE_MS = 60_000;

    @BeforeAll
    static void migrate() {
        ParcelFixture.migrate(db);
    }

    @BeforeEach
    void clearLeftoverRows() throws SQLException {
        ParcelFixture.clearLeftoverRows(db);
    }

    @Test
    void ordinaryCallSurvivesRestart(Vertx vertx) throws Exception {
        WorkflowPlan compiled = ParcelFixture.compile();
        assertThat(compiled.planHash()).as("the hash of a store-less compile").isEqualTo(ParcelFixture.PLAN_HASH);
        assertThat(ParcelFixture.describe(compiled))
                .as("the ordinary plan graph")
                .isEqualTo(ParcelFixture.PLAN_GRAPH);

        String reference = "parcel-restart";
        WorkflowInstanceId id;
        long outboxId;
        try (ReplyGraph first = new ReplyGraph(vertx, db, 10_000, false, LEASE_MS)) {
            assertThat(ParcelFixture.describe(first.graph.destinationHandlers()))
                    .as("what the relay may claim")
                    .isEqualTo(ParcelFixture.CLAIM_CAPABILITIES);
            var definition = first.rows(
                            "SELECT plan_hash, name_binding::text AS name_binding, state_type_name, contract_name"
                                    + " FROM workflow_definitions WHERE definition_id = $1 AND definition_version = $2",
                            ParcelFixture.DEFINITION,
                            ParcelFixture.VERSION)
                    .getFirst();
            assertThat(definition.getString("plan_hash")).isEqualTo(ParcelFixture.PLAN_HASH);
            assertThat(new JsonObject(definition.getString("name_binding")).getMap())
                    .as("the stored type binding")
                    .isEqualTo(ParcelFixture.NAME_BINDING);
            assertThat(List.of(definition.getString("state_type_name"), definition.getString("contract_name")))
                    .isEqualTo(ParcelFixture.STORED_TYPES);

            first.graph.inventoryProbe().held = Promise.promise();
            try (ParcelCommitBarrier barrier = new ParcelCommitBarrier(db, reference)) {
                id = first.start(ParcelFixture.DEFINITION, reference);
                first.until("the call's transaction to wait at its commit", barrier::commitIsBlocked);

                // Every write of the transaction is done and none is visible: no row, no wait, no timer, no call.
                assertThat(first.row(id)).as("the outbox row before commit").isNull();
                assertThat(first.rows("SELECT 1 FROM workflow_signal_waits WHERE instance_id = $1", id.value()))
                        .as("the wait before commit")
                        .isEmpty();
                assertThat(first.rows("SELECT 1 FROM workflow_timers WHERE workflow_id = $1", id.value()))
                        .as("the timer before commit")
                        .isEmpty();
                assertThat(first.graph.inventoryProbe().calls)
                        .as("the service before commit")
                        .hasValue(0);

                barrier.release();
                first.until("the committed row", () -> first.row(id) != null);
                first.until(
                        "the service call",
                        () -> first.graph.inventoryProbe().calls.get() == 1);
                assertThat(barrier.sameTransaction())
                        .as("the wait, the timer and the instance were written by the transaction of the row")
                        .containsExactly(true, true, true);
            }
            outboxId = first.row(id).getLong("id");
            var waits = first.rows(
                    "SELECT wait_id::text AS wait_id FROM workflow_signal_waits WHERE instance_id = $1", id.value());
            assertThat(waits).as("the open wait").hasSize(1);
            String handle = ReplyGraph.json(first.row(id), "metadata")
                    .getJsonObject("delivery")
                    .getJsonObject("reply")
                    .getString("handle");
            assertThat(handle)
                    .as("the reply handle is the wait's key")
                    .contains(waits.getFirst().getString("wait_id"));
            assertThat(first.instance(id).getString("status")).isEqualTo("WAITING");
            assertThat(first.instance(id).getString("plan_hash")).isEqualTo(ParcelFixture.PLAN_HASH);

            // The reply is recorded while no executor runs, then the whole application goes away.
            first.pauseExecutor();
            first.graph.inventoryProbe().held.complete(new ReplyGraph.Reserved("reserved-" + reference));
            first.until(
                    "the reply to be recorded and the row settled",
                    () -> first.signals(id).size() == 1
                            && "PUBLISHED".equals(first.row(id).getString("state")));
            assertThat(first.instance(id).getString("status"))
                    .as("not yet applied")
                    .isEqualTo("WAITING");
            assertThat(first.signals(id).getFirst().getString("state")).isEqualTo("PENDING");
            assertThat(first.graph.replyProbe().outcomes).containsExactly(ReplyOutcomeObserver.Outcome.RECORDED);
            assertThat(history(first, id)).isEqualTo(ParcelFixture.HISTORY_BEFORE_REPLY);
            assertThat(first.graph.inventoryProbe().calls)
                    .as("one call before the restart")
                    .hasValue(1);
        }

        try (ReplyGraph second = new ReplyGraph(vertx, db, 10_000, false, LEASE_MS)) {
            second.until(
                    "the recorded reply to be applied after the restart",
                    () -> "COMPLETED".equals(second.instance(id).getString("status"))
                            && "COMPLETE".equals(second.signals(id).getFirst().getString("state")));
            assertThat(ReplyGraph.json(second.instance(id), "state_json").getString("result"))
                    .isEqualTo("reserved-" + reference);
            assertThat(second.instance(id).getString("plan_hash")).isEqualTo(ParcelFixture.PLAN_HASH);
            assertThat(second.signals(id)).as("one recorded reply").hasSize(1);
            assertThat(second.graph.replyProbe().outcomes).isEmpty();
            assertThat(history(second, id)).as("one application").isEqualTo(ParcelFixture.HISTORY_AFTER_REPLY);
            assertThat(second.rows("SELECT 1 FROM workflow_signal_waits WHERE instance_id = $1", id.value()))
                    .as("the wait is consumed")
                    .isEmpty();
            assertThat(second.graph.inventoryProbe().calls)
                    .as("the restarted service is not called again")
                    .hasValue(0);
            assertThat(second.rows("SELECT state, attempt FROM outbox WHERE id = $1", outboxId))
                    .singleElement()
                    .satisfies(row -> {
                        assertThat(row.getString("state")).isEqualTo("PUBLISHED");
                        assertThat(row.getInteger("attempt")).isZero();
                    });
        }
    }

    private static List<String> history(ReplyGraph run, WorkflowInstanceId id) {
        return run
                .rows("SELECT entry_type FROM workflow_history WHERE workflow_id = $1 ORDER BY sequence", id.value())
                .stream()
                .map(row -> row.getString("entry_type"))
                .toList();
    }

    @Test
    void ordinaryCallTakesTheFailureRoute(Vertx vertx) {
        try (ReplyGraph run = new ReplyGraph(vertx, db, 10_000, false, LEASE_MS)) {
            WorkflowInstanceId id = run.start(ParcelFixture.DEFINITION, "permanent");
            run.until(
                    "the failure route and the settled row",
                    () -> "COMPLETED".equals(run.instance(id).getString("status"))
                            && run.row(id) != null
                            && "DEAD_LETTER".equals(run.row(id).getString("state")));
            assertThat(ReplyGraph.json(run.instance(id), "state_json").getString("result"))
                    .isEqualTo("PERMANENT:1");
            assertThat(run.graph.inventoryProbe().calls).hasValue(1);
            assertThat(run.signals(id)).hasSize(1);
            assertThat(run.row(id).getInteger("attempt"))
                    .as("a permanent failure is not retried")
                    .isZero();
        }
    }

    @Test
    void ordinaryCallTakesTheTimeoutRoute(Vertx vertx) {
        try (ReplyGraph run = new ReplyGraph(vertx, db, 10_000, false, LEASE_MS)) {
            run.graph.inventoryProbe().held = Promise.promise();
            WorkflowInstanceId id = run.start(ParcelFixture.DEFINITION, "parcel-timeout");
            run.until("the service call", () -> run.graph.inventoryProbe().calls.get() == 1);
            assertThat(run.rows(
                            "SELECT timer_id FROM workflow_timers WHERE workflow_id = $1 AND status = 'SCHEDULED'"
                                    + " AND fire_at > now() + interval '30 minutes'",
                            id.value()))
                    .as("the declared timeout is one hour out")
                    .hasSize(1);
            ReplyGraph.await(run.pool.withTransaction(tx -> tx.preparedQuery(
                            "UPDATE workflow_timers SET fire_at = now() - interval '1 second' WHERE workflow_id = $1")
                    .execute(io.vertx.sqlclient.Tuple.of(id.value()))
                    .compose(ignored -> tx.preparedQuery(
                                    "UPDATE workflow_commands SET fire_at = now() - interval '1 second',"
                                            + " available_at = now() - interval '1 second'"
                                            + " WHERE workflow_id = $1 AND kind = 'TIMER'")
                            .execute(io.vertx.sqlclient.Tuple.of(id.value())))));
            run.until("the timeout route", () -> "COMPLETED"
                    .equals(run.instance(id).getString("status")));
            assertThat(ReplyGraph.json(run.instance(id), "state_json").getString("result"))
                    .isEqualTo("timeout");

            run.graph.inventoryProbe().held.complete(new ReplyGraph.Reserved("late"));
            run.until("the late row to settle", () -> "PUBLISHED"
                    .equals(run.row(id).getString("state")));
            assertThat(run.signals(id)).as("a late reply records nothing").isEmpty();
            assertThat(ReplyGraph.json(run.instance(id), "state_json").getString("result"))
                    .isEqualTo("timeout");
            assertThat(run.row(id).getInteger("attempt"))
                    .as("no attempt is charged")
                    .isZero();
        }
    }
}
