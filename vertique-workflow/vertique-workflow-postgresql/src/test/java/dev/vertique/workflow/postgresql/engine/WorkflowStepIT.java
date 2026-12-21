// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.ReplyGraph.await;
import static dev.vertique.workflow.registry.store.WorkflowScopes.DEFAULT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.contract.WorkflowContract;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.exception.WorkflowDefinitionLifecycleException;
import dev.vertique.workflow.exception.WorkflowDefinitionLifecycleException.Reason;
import dev.vertique.workflow.exception.WorkflowSignalNoMatchException;
import dev.vertique.workflow.migration.MigrationContext;
import dev.vertique.workflow.migration.MigrationResult;
import dev.vertique.workflow.migration.WorkflowMigrationHandler;
import dev.vertique.workflow.ops.CorrelatedSignalReceipt.Outcome;
import dev.vertique.workflow.ops.ServiceFailure;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.executor.WorkflowStepScenario;
import dev.vertique.workflow.postgresql.registry.WorkflowStepStartup;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.store.DefinitionKey;
import example.activity.KeyedActivity;
import example.activity.KeyedActivity.CaseState;
import example.activity.KeyedActivity.Receipt;
import example.activity.KeyedActivity.Status;
import example.warehouse.Cooling;
import example.warehouse.Cooling.Lot;
import io.vertx.core.Vertx;
import io.vertx.core.json.Json;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Row;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class WorkflowStepIT {
    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("workflow_step_it")
            .withMigration("classpath:db/migration/workflow");

    private static final String ACTIVITY = "keyed-activity";
    private static final String HOLD = "cooling-hold";
    private static final String INVOKE = "investigate";
    private static final String PROBE = "investigate.probe";
    private static final String LAST = "investigate.last";
    private static final Instant LOOKUP_AT = Instant.parse("2100-01-02T03:04:05Z");
    private static final Warehouse V1 = new Warehouse(1, 30);
    private static final Warehouse V2 = new Warehouse(2, 45);
    private static final Warehouse DRIFT = new Warehouse(1, 31);

    private final AtomicInteger contributions = new AtomicInteger();
    private WorkflowStepScenario run;

    @BeforeEach
    void openDatabase() {
        run = new WorkflowStepScenario(db.toPoolConfig());
    }

    @AfterEach
    void closeDatabase() {
        if (run != null) run.close();
    }

    @Test
    void applyReplyOutcomes() {
        deploy(new Activity(1, contributions));
        for (Delivery delivery : Delivery.values()) {
            var id = startCase(delivery.name());
            var invoke = waiting(id, INVOKE);

            apply(id, invoke, delivery);

            assertState(id, delivery.name(), delivery, "v1-entry");
            if (delivery.inconclusive()) {
                waiting(id, PROBE);
                intents(id, delivery.name(), INVOKE, PROBE);
            } else {
                assertExit(id, delivery);
                intents(id, delivery.name(), INVOKE);
            }
            assertLateReplyIgnored(id, invoke, delivery == Delivery.TIMEOUT);
        }
        assertThat(contributions).hasValue(1);
    }

    @Test
    void boundLookup() {
        deploy(new Activity(1, contributions));
        for (Delivery first : Delivery.values()) {
            String key = "first-" + first;
            var id = startCase(key);
            apply(id, waiting(id, INVOKE), Delivery.FAILURE);

            apply(id, waiting(id, PROBE), first);

            assertState(id, key, first, "v1-probe");
            intents(id, key, INVOKE, PROBE);
            if (first.inconclusive()) pause(id);
            else assertExit(id, first);
        }

        for (Delivery last : Delivery.values()) {
            String key = "last-" + last;
            var id = pausedCase(key);
            fire(id, pause(id));
            var finalWait = waiting(id, LAST);

            apply(id, finalWait, last);

            assertState(id, key, last, "v1-last");
            assertExit(id, last);
            intents(id, key, INVOKE, PROBE, LAST);
            if (last == Delivery.TIMEOUT) assertLateReplyIgnored(id, finalWait, true);
        }
        assertThat(contributions).hasValue(1);
    }

    @Test
    void resumeOldVariant() {
        var original = deploy(new Activity(1, contributions));
        var old = pausedCase("old");
        UUID timer = pause(old);
        String oldHash =
                original.resolve(new DefinitionKey(DEFAULT, ACTIVITY, 1)).plan().planHash();

        var upgraded = registry(new Activity(1, contributions), new Activity(2, contributions));
        run.publish(upgraded);
        run.replace(upgraded);
        assertThat(pause(old)).isEqualTo(timer);
        fire(old, timer);
        apply(old, waiting(old, LAST), Delivery.CHECKPOINTED);

        assertThat(instance(old).getLong("definition_version")).isEqualTo(1L);
        assertThat(instance(old).getString("plan_hash")).isEqualTo(oldHash);
        assertPosition(old, "read", "COMPLETED");
        assertState(old, "old", Delivery.CHECKPOINTED, "v1-last");
        intents(old, "old", INVOKE, PROBE, LAST);

        // A new unpinned start exercises the changed callback and exit on the same worker.
        var current = pausedCase("current");
        fire(current, pause(current));
        apply(current, waiting(current, LAST), Delivery.CHECKPOINTED);
        assertThat(instance(current).getLong("definition_version")).isEqualTo(2L);
        assertPosition(current, "read-v2", "COMPLETED");
        assertState(current, "current", Delivery.CHECKPOINTED, "v2-last");
        intents(current, "current", INVOKE, PROBE, LAST);
        assertThat(contributions).hasValue(3);
    }

    @Test
    void migrateToReview() {
        var registry = registry(new Activity(1, contributions), new Activity(2, contributions));
        run.publish(registry);
        run.replace(registry, new ReviewMigration());
        var id = run.start(caseCommand("lost", 1L));
        var old = waiting(id, INVOKE);
        intents(id, "lost", INVOKE);

        run.migrate(id);

        assertThat(instance(id).getLong("definition_version")).isEqualTo(2L);
        assertThat(instance(id).getString("plan_hash"))
                .isEqualTo(registry.resolve(new DefinitionKey(DEFAULT, ACTIVITY, 2))
                        .plan()
                        .planHash());
        assertThat(state(id)).isEqualTo(initial("lost"));
        assertReview(id);
        assertTimerSettled(old.timeout(), "CANCELLED", "CANCELLED");
        assertLateReplyIgnored(id, old, true);
        assertReview(id);
        intents(id, "lost", INVOKE);
    }

    @Test
    void coolLots() {
        deploy(V1);
        for (boolean intact : new boolean[] {true, false}) {
            var id = run.start(lotCommand(intact));

            fire(id, coolingTimer(id));

            assertPosition(id, intact ? "pack" : "isolate", intact ? "COMPLETED" : "FAILED");
            assertThat(instance(id).getString("error_type")).isEqualTo(intact ? null : "BrokenSeal");
            assertThat(Json.decodeValue(stateJson(id), Lot.class)).isEqualTo(new Lot(intact));
            assertThat(dispatches(id)).isEmpty();
        }
    }

    @Test
    void rejectIncompatibleStartup(Vertx vertx) {
        DefinitionKey key = new DefinitionKey(DEFAULT, HOLD, 1);
        try (var deployment = new WorkflowStepStartup(vertx, db)) {
            assertThat(deployment.attempt(V1, V2)).isNull();
            var id = await(deployment.app().workflowOperations().start(lotCommand(true)));
            await(deployment.app().executionProbe().awaitIdle(id, Duration.ofSeconds(10)));
            coolingTimer(id);
            assertThat(deployment.pins(HOLD)).isOne();
            String original = deployment.hash(HOLD);
            String changed = registry(DRIFT).resolve(key).plan().planHash();
            assertThat(changed).isNotEqualTo(original);

            assertThat(deployment.attempt(DRIFT, V2))
                    .isInstanceOfSatisfying(WorkflowDefinitionLifecycleException.class, failure -> {
                        assertThat(failure.key()).isEqualTo(key);
                        assertThat(failure.reason()).isEqualTo(Reason.DRIFT);
                        assertThat(failure.getMessage()).contains(original, changed);
                    });
            assertThat(deployment.hash(HOLD)).isEqualTo(original);
            assertMissingCode(deployment, key, "AVAILABLE");

            assertThat(deployment.attempt(V1, V2)).isNull();
            await(deployment.app().definitionService().deprecate(key));
            assertMissingCode(deployment, key, "DEPRECATED");
            assertThat(deployment.attempt(V1, V2)).isNull();
            await(deployment.app().workflowOperations().cancel(id, "drain"));
            assertThat(deployment.pins(HOLD)).isZero();
            assertMissingCode(deployment, key, "DEPRECATED");

            assertThat(deployment.attempt(V1, V2)).isNull();
            await(deployment.app().definitionService().retire(key));
            assertThat(deployment.status(HOLD)).isEqualTo("RETIRED");
            assertThat(deployment.attempt(V2)).isNull();
        }
    }

    @Test
    void deferMismatchedTimer() {
        var matching = deploy(V1);
        var key = new DefinitionKey(DEFAULT, HOLD, 1);
        var missing = registry(V2);
        var drifted = registry(DRIFT);
        assertThat(missing.find(key)).isEmpty();
        assertThat(drifted.resolve(key).plan().planHash())
                .isNotEqualTo(matching.resolve(key).plan().planHash());
        for (var incompatible : List.of(missing, drifted)) {
            var id = run.start(lotCommand(true));
            var timer = coolingTimer(id);
            String before = snapshot(id);

            int claims =
                    run.claimsBeforeDeferral(incompatible, () -> await(TimerCommandRows.makeDue(run.pool(), timer)));

            assertThat(claims).isZero();
            Row deferred = timerRow(timer);
            assertThat(deferred.getString("state")).isEqualTo("DEFERRED");
            assertThat(deferred.getInteger("deferral_count")).isPositive();
            assertThat(deferred.getInteger("attempts")).isZero();
            assertThat(deferred.getUUID("claim_token")).isNull();
            assertThat(deferred.getString("status")).isEqualTo("SCHEDULED");
            assertThat(snapshot(id)).isEqualTo(before);

            run.expireBackoff(deferred.getLong("command_id"));
            run.drive(id);
            assertTimerSettled(timer, "FIRED", "COMPLETE");
            assertThat(run.rows(
                            "SELECT entry_type FROM workflow_history WHERE workflow_id=$1 AND entry_type='TIMER_FIRED'",
                            id.value()))
                    .hasSize(1);
            assertPosition(id, "pack", "COMPLETED");
            assertThat(instance(id).getLong("definition_version")).isEqualTo(1L);
            assertThat(dispatches(id)).isEmpty();
        }
    }

    private static void assertMissingCode(WorkflowStepStartup deployment, DefinitionKey key, String status) {
        assertThat(deployment.status(HOLD)).isEqualTo(status);
        assertThat(deployment.attempt(V2))
                .isInstanceOfSatisfying(WorkflowDefinitionLifecycleException.class, failure -> {
                    assertThat(failure.key()).isEqualTo(key);
                    assertThat(failure.reason()).isEqualTo(Reason.CODE_UNAVAILABLE);
                });
    }

    private DefaultWorkflowRegistry deploy(WorkflowDefinition<?, ?> definition) {
        var registry = registry(definition);
        run.publish(registry);
        run.replace(registry);
        return registry;
    }

    private static DefaultWorkflowRegistry registry(WorkflowDefinition<?, ?>... definitions) {
        var registry = new DefaultWorkflowRegistry();
        for (var definition : definitions) registry.register(definition);
        registry.seal();
        return registry;
    }

    private static CaseState initial(String key) {
        return new CaseState(key, LOOKUP_AT.getEpochSecond(), null, null, null);
    }

    private static StartCommand caseCommand(String key, Long version) {
        return new StartCommand(
                ACTIVITY, CaseContract.class.getName(), initial(key), key, null, null, version, null, null);
    }

    private static StartCommand lotCommand(boolean intact) {
        return new StartCommand(
                HOLD,
                WarehouseContract.class.getName(),
                new Lot(intact),
                UUID.randomUUID().toString(),
                null,
                null,
                1L,
                null,
                null);
    }

    private WorkflowInstanceId startCase(String key) {
        var id = run.start(caseCommand(key, null));
        assertThat(state(id)).isEqualTo(initial(key));
        return id;
    }

    private WorkflowInstanceId pausedCase(String key) {
        var id = startCase(key);
        apply(id, waiting(id, INVOKE), Delivery.PENDING);
        apply(id, waiting(id, PROBE), Delivery.PENDING);
        intents(id, key, INVOKE, PROBE);
        return id;
    }

    private Row instance(WorkflowInstanceId id) {
        return run.rows("SELECT * FROM workflow_instances WHERE id=$1", id.value())
                .getFirst();
    }

    private String stateJson(WorkflowInstanceId id) {
        return instance(id).getValue("state_json").toString();
    }

    private String snapshot(WorkflowInstanceId id) {
        return run.rows("SELECT row_to_json(i)::text AS snapshot FROM workflow_instances i WHERE id=$1", id.value())
                .getFirst()
                .getString("snapshot");
    }

    private CaseState state(WorkflowInstanceId id) {
        return Json.decodeValue(stateJson(id), CaseState.class);
    }

    private void assertState(WorkflowInstanceId id, String key, Delivery delivery, String reducer) {
        assertThat(state(id))
                .isEqualTo(
                        new CaseState(key, LOOKUP_AT.getEpochSecond(), delivery.receipt, delivery.ambiguity, reducer));
    }

    private void assertPosition(WorkflowInstanceId id, String step, String status) {
        Row row = instance(id);
        assertThat(row.getString("current_step_id")).as("step of %s", id).isEqualTo(step);
        assertThat(row.getString("status")).as("status at %s", step).isEqualTo(status);
    }

    private void assertExit(WorkflowInstanceId id, Delivery delivery) {
        switch (delivery) {
            case CHECKPOINTED -> assertPosition(id, "read", "COMPLETED");
            case REFUSED -> assertPosition(id, "refused", "COMPLETED");
            default -> assertReview(id);
        }
        assertThat(waits(id)).isEmpty();
    }

    private void assertReview(WorkflowInstanceId id) {
        assertPosition(id, "manual", "WAITING");
        Row row = instance(id);
        assertThat(row.getString("wait_type")).isEqualTo("TASK");
        assertThat(waits(id)).isEmpty();
        assertThat(run.rows(
                        "SELECT task_id FROM workflow_tasks WHERE workflow_id=$1 AND step_id='manual' AND status='OPEN'",
                        id.value()))
                .singleElement()
                .satisfies(
                        task -> assertThat(task.getUUID("task_id").toString()).isEqualTo(row.getString("wait_key")));
    }

    private List<Row> dispatches(WorkflowInstanceId id) {
        return run.rows("SELECT * FROM step_intents WHERE instance_id=$1 ORDER BY seq", id.value());
    }

    private void intents(WorkflowInstanceId id, String key, String... steps) {
        var rows = dispatches(id);
        assertThat(rows).extracting(row -> row.getString("position_id")).containsExactly(steps);
        assertThat(rows).extracting(row -> row.getUUID("wait_id")).doesNotHaveDuplicates();
        for (Row row : rows) {
            assertThat(row.getString("occurrence")).isEqualTo(key);
            assertThat(row.getString("target"))
                    .isEqualTo(INVOKE.equals(row.getString("position_id")) ? "invoke" : "lookup");
        }
    }

    private List<Row> waits(WorkflowInstanceId id) {
        return run.rows("SELECT * FROM workflow_signal_waits WHERE instance_id=$1", id.value());
    }

    private record Call(UUID waitId, String service, UUID timeout) {}

    private Call waiting(WorkflowInstanceId id, String position) {
        String step = position + ".reply";
        assertPosition(id, step, "WAITING");
        var waits = waits(id);
        assertThat(waits).hasSize(1);
        Row wait = waits.getFirst();
        assertThat(wait.getString("step_id")).isEqualTo(step);
        assertThat(wait.getString("signal_name")).isEqualTo("vertique.reply.ok." + position);
        Row intent = dispatches(id).getLast();
        assertThat(intent.getString("position_id")).isEqualTo(position);
        assertThat(intent.getUUID("wait_id")).isEqualTo(wait.getUUID("wait_id"));
        var timeout = instance(id).getUUID("wait_aux_id");
        assertScheduled(timeout, step, "SIGNAL_TIMEOUT", Duration.ofHours(1));
        return new Call(wait.getUUID("wait_id"), intent.getString("target"), timeout);
    }

    private void apply(WorkflowInstanceId id, Call call, Delivery delivery) {
        if (delivery == Delivery.TIMEOUT) {
            fire(id, call.timeout());
        } else {
            Object value = delivery == Delivery.FAILURE
                    ? new ServiceFailure(ServiceFailure.Reason.REPORTED, 1)
                    : delivery.receipt;
            assertThat(run.deliver(id, call.waitId(), call.service(), value)).isEqualTo(Outcome.RECORDED);
            run.drive(id);
            assertTimerSettled(call.timeout(), "CANCELLED", "CANCELLED");
        }
    }

    private void assertLateReplyIgnored(WorkflowInstanceId id, Call call, boolean noMatch) {
        String before = snapshot(id);
        var intents = dispatches(id).size();
        if (noMatch) {
            assertThatThrownBy(() -> run.deliver(id, call.waitId(), call.service(), Delivery.CHECKPOINTED.receipt))
                    .hasRootCauseInstanceOf(WorkflowSignalNoMatchException.class);
        } else {
            assertThat(run.deliver(id, call.waitId(), call.service(), Delivery.REFUSED.receipt))
                    .isEqualTo(Outcome.DUPLICATE);
        }
        run.drive(id);
        assertThat(snapshot(id)).isEqualTo(before);
        assertThat(dispatches(id)).hasSize(intents);
    }

    private UUID pause(WorkflowInstanceId id) {
        assertPosition(id, "investigate.pause", "WAITING");
        assertThat(waits(id)).isEmpty();
        UUID timer = UUID.fromString(instance(id).getString("wait_key"));
        assertScheduled(timer, "investigate.pause", "STANDALONE", null);
        return timer;
    }

    private UUID coolingTimer(WorkflowInstanceId id) {
        assertPosition(id, "cool", "WAITING");
        UUID timer = UUID.fromString(instance(id).getString("wait_key"));
        assertScheduled(timer, "cool", "STANDALONE", Duration.ofMinutes(30));
        return timer;
    }

    private Row timerRow(UUID timer) {
        return run.rows("""
                SELECT t.*, c.state, c.attempts, c.claim_token, c.deferral_count, c.fire_at AS command_fire, c.available_at
                FROM workflow_timers t JOIN workflow_commands c ON c.id=t.command_id AND c.timer_id=t.timer_id
                WHERE t.timer_id=$1 AND c.kind='TIMER'
                """, timer).getFirst();
    }

    private void assertScheduled(UUID timer, String step, String purpose, Duration delay) {
        Row row = timerRow(timer);
        assertThat(row.getString("step_id")).isEqualTo(step);
        assertThat(row.getString("purpose")).isEqualTo(purpose);
        assertThat(row.getString("status")).isEqualTo("SCHEDULED");
        assertThat(row.getString("state")).isEqualTo("PENDING");
        Instant expected = delay == null
                ? LOOKUP_AT
                : row.getOffsetDateTime("scheduled_at").toInstant().plus(delay);
        for (String column : List.of("fire_at", "command_fire", "available_at")) {
            assertThat(row.getOffsetDateTime(column).toInstant()).as(column).isEqualTo(expected);
        }
    }

    private void fire(WorkflowInstanceId id, UUID timer) {
        await(TimerCommandRows.makeDue(run.pool(), timer));
        run.drive(id);
        assertTimerSettled(timer, "FIRED", "COMPLETE");
    }

    private void assertTimerSettled(UUID timer, String status, String commandState) {
        Row row = timerRow(timer);
        assertThat(row.getString("status")).isEqualTo(status);
        assertThat(row.getString("state")).isEqualTo(commandState);
    }

    private enum Delivery {
        CHECKPOINTED(new Receipt(Status.CHECKPOINTED, "opaque-42"), null),
        REFUSED(new Receipt(Status.REFUSED, null), null),
        UNCERTAIN(new Receipt(Status.UNCERTAIN, null), null),
        PENDING(new Receipt(Status.PENDING, null), null),
        FAILURE(null, "REPORTED"),
        TIMEOUT(null, "timeout");

        final Receipt receipt;
        final String ambiguity;

        Delivery(Receipt receipt, String ambiguity) {
            this.receipt = receipt;
            this.ambiguity = ambiguity;
        }

        boolean inconclusive() {
            return this == PENDING || this == FAILURE || this == TIMEOUT;
        }
    }

    @WorkflowContract
    public interface CaseContract {}

    @WorkflowContract
    public interface WarehouseContract {}

    private record Activity(long definitionVersion, AtomicInteger contributions)
            implements WorkflowDefinition<CaseState, CaseContract> {
        @Override
        public Class<CaseContract> contract() {
            return CaseContract.class;
        }

        @Override
        public Class<CaseState> stateType() {
            return CaseState.class;
        }

        @Override
        public String definitionId() {
            return ACTIVITY;
        }

        @Override
        public void define(WorkflowBuilder<CaseState> wf) {
            String read = definitionVersion == 1 ? "read" : "read-v2";
            var fragment = definitionVersion == 1
                    ? KeyedActivity.ai("invoke", "lookup", read, "refused", "manual")
                    : KeyedActivity.aiV2("invoke", "lookup", read, "refused", "manual");
            wf.init(CaseState.class, s -> s)
                    .step(INVOKE, context -> {
                        contributions.incrementAndGet();
                        fragment.contribute(context);
                    })
                    .task("manual")
                    .assignToRole("operations")
                    .decision("close", String.class)
                    .onDecision((s, note) -> s)
                    .toStep("closed")
                    .build()
                    .complete("closed")
                    .complete(read)
                    .complete("refused");
        }
    }

    private record Warehouse(long definitionVersion, int minutes)
            implements WorkflowDefinition<Lot, WarehouseContract> {
        @Override
        public Class<WarehouseContract> contract() {
            return WarehouseContract.class;
        }

        @Override
        public Class<Lot> stateType() {
            return Lot.class;
        }

        @Override
        public String definitionId() {
            return HOLD;
        }

        @Override
        public void define(WorkflowBuilder<Lot> wf) {
            wf.init(Lot.class, lot -> lot)
                    .step("cool", Cooling.coolingHold(Duration.ofMinutes(minutes), "pack", "isolate"))
                    .complete("pack")
                    .fail("isolate", "BrokenSeal", lot -> "The seal is damaged");
        }
    }

    private static final class ReviewMigration implements WorkflowMigrationHandler<CaseState, CaseState> {
        @Override
        public String definitionId() {
            return ACTIVITY;
        }

        @Override
        public long fromDefinitionVersion() {
            return 1;
        }

        @Override
        public long targetDefinitionVersion() {
            return 2;
        }

        @Override
        public Class<CaseState> sourceStateType() {
            return CaseState.class;
        }

        @Override
        public Class<CaseState> targetStateType() {
            return CaseState.class;
        }

        @Override
        public MigrationResult<CaseState> migrate(CaseState state, MigrationContext context) {
            return MigrationResult.continueAt(state, "manual");
        }
    }
}
