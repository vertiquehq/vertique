// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.executor;

import static dev.vertique.workflow.postgresql.executor.ExecutorFixture.await;

import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityContexts;
import dev.vertique.security.SystemIdentities;
import dev.vertique.workflow.engine.ReplySignalsTestBridge;
import dev.vertique.workflow.executor.WorkflowExecutorEvent.CommandDeferred;
import dev.vertique.workflow.migration.DefaultWorkflowMigrationRegistry;
import dev.vertique.workflow.migration.WorkflowMigrationHandler;
import dev.vertique.workflow.ops.CorrelatedSignalReceipt;
import dev.vertique.workflow.ops.ServiceFailure;
import dev.vertique.workflow.ops.SignalProvenance;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.registry.PgWorkflowDefinitionRegistryStore;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.store.DeclaredSignalNames;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.DefinitionKind;
import dev.vertique.workflow.registry.store.DefinitionProvenance;
import dev.vertique.workflow.registry.store.DefinitionStatus;
import dev.vertique.workflow.registry.store.WorkflowDefinitionRecord;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import dev.vertique.workflow.sideeffect.IntentKind;
import dev.vertique.workflow.sideeffect.RecorderResult;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectRecorder;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.internal.ContextInternal;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Serial executors over one database. Only the service boundary is simulated. */
public final class WorkflowStepScenario implements AutoCloseable {
    private final ExecutorFixture fixture;
    private final PgWorkflowDefinitionRegistryStore store;
    private ExecutorFixture.Node worker;

    public WorkflowStepScenario(DbPoolConfig db) {
        fixture = ExecutorFixture.open(db);
        try {
            store = new PgWorkflowDefinitionRegistryStore(pool(), new PgDbExceptionMapper(), Optional.empty());
            await(pool().query("""
                    CREATE TABLE IF NOT EXISTS step_intents (
                        instance_id uuid REFERENCES workflow_instances(id) ON DELETE CASCADE,
                        seq bigint NOT NULL, position_id text NOT NULL, target text NOT NULL,
                        occurrence text NOT NULL, wait_id uuid NOT NULL)
                    """).execute());
        } catch (RuntimeException | Error failure) {
            fixture.close();
            throw failure;
        }
    }

    public Pool pool() {
        return fixture.observer();
    }

    public List<Row> rows(String sql, Object value) {
        var result = new ArrayList<Row>();
        for (Row row : await(pool().preparedQuery(sql).execute(Tuple.of(value)))) result.add(row);
        return result;
    }

    /** Publish the initial code rows only. Replacement workers get their own local registry. */
    public void publish(DefaultWorkflowRegistry registry) {
        Instant now = Instant.now();
        for (var runtime : registry.codeDefinitions()) {
            var plan = runtime.plan();
            await(store.upsertCode(
                    new WorkflowDefinitionRecord(
                            new DefinitionKey(WorkflowScopes.DEFAULT, plan.definitionId(), plan.definitionVersion()),
                            DefinitionKind.CODE,
                            runtime.contractName(),
                            plan.stateTypeName(),
                            plan.planHash(),
                            DefinitionStatus.AVAILABLE,
                            new DefinitionProvenance("code", "test", null, null, null, now),
                            null,
                            now,
                            now,
                            Map.of(),
                            null,
                            DeclaredSignalNames.of(runtime),
                            null),
                    true));
        }
    }

    public void replace(DefaultWorkflowRegistry registry, WorkflowMigrationHandler<?, ?>... migrations) {
        if (worker != null) worker.close();
        var spec = node(registry);
        if (migrations.length != 0) spec.migrations(new DefaultWorkflowMigrationRegistry(Set.of(migrations), registry));
        worker = spec.build();
    }

    private ExecutorFixture.NodeSpec node(DefaultWorkflowRegistry registry) {
        return fixture.node("steps")
                .withRegistry(registry)
                .definitionStore(store)
                .carryContext()
                .instances(1)
                .concurrency(1)
                .recorders(new Recorder());
    }

    public WorkflowInstanceId start(StartCommand command) {
        var id = worker.record(command);
        drive(id);
        return id;
    }

    public void drive(WorkflowInstanceId id) {
        try {
            worker.startExecutor();
            worker.awaitIdle(id);
        } finally {
            worker.stopExecutor();
        }
    }

    public void migrate(WorkflowInstanceId id) {
        await(worker.pool.withTransaction(tx -> worker.engine.migrate(id, 2L, tx)));
        drive(id);
    }

    public CorrelatedSignalReceipt.Outcome deliver(WorkflowInstanceId id, UUID waitId, String service, Object outcome) {
        Promise<CorrelatedSignalReceipt> recorded = Promise.promise();
        ContextInternal context = ((ContextInternal) fixture.vertx().getOrCreateContext()).duplicate();
        context.runOnContext(ignored -> {
            var scope = fixture.holder()
                    .bind(
                            SecurityContext.class,
                            SecurityContexts.unauthenticated(SystemIdentities.internal("outbox reply")));
            try {
                var relay = ReplySignalsTestBridge.relayedSignals(worker.engine);
                var provenance = SignalProvenance.outbox(service, 7L);
                worker.pool
                        .withTransaction(tx -> outcome instanceof ServiceFailure failure
                                ? relay.failWait(id, waitId, failure, provenance, tx)
                                : relay.signalWait(id, waitId, outcome, provenance, tx))
                        .eventually(() -> {
                            scope.close();
                            return Future.succeededFuture();
                        })
                        .onComplete(recorded);
            } catch (Throwable failure) {
                scope.close();
                recorded.tryFail(failure);
            }
        });
        return await(recorded.future()).outcome();
    }

    /** Count calls at the repository boundary, including claims which would be released again. */
    public int claimsBeforeDeferral(DefaultWorkflowRegistry incompatible, Runnable makeDue) {
        var claims = new AtomicInteger();
        Promise<Void> deferred = Promise.promise();
        try (var other = node(incompatible)
                .commands(ExecutorFixture.intercepting("claim", (call, method, args, forward) -> {
                    claims.incrementAndGet();
                    return forward.call();
                }))
                .observers(event -> {
                    if (event instanceof CommandDeferred d && "TIMER".equals(d.kind())) deferred.tryComplete();
                })
                .build()) {
            other.startExecutor();
            makeDue.run();
            await(deferred.future());
            other.stopExecutor();
            return claims.get();
        }
    }

    public void expireBackoff(long commandId) {
        fixture.fastForward(commandId);
    }

    @Override
    public void close() {
        fixture.close();
    }

    private static final class Recorder implements WorkflowSideEffectRecorder<SqlClient> {
        @Override
        public IntentKind kind() {
            return IntentKind.SERVICE;
        }

        @Override
        public Future<RecorderResult> record(WorkflowSideEffectIntent intent, SqlClient tx) {
            var c = intent.correlation();
            return tx.preparedQuery("INSERT INTO step_intents VALUES ($1, $2, $3, $4, $5, $6)")
                    .execute(Tuple.of(
                            c.workflowId().value(),
                            c.sequence(),
                            c.stepId(),
                            intent.targetId(),
                            intent.payload(),
                            c.reply().waitId()))
                    .map(RecorderResult.empty());
        }
    }
}
