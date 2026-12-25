// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.workflow.plan.CompleteNode;
import dev.vertique.workflow.plan.ServiceDispatchNode;
import dev.vertique.workflow.plan.TimerSpec;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.plan.WorkflowNode;
import dev.vertique.workflow.plan.WorkflowPlan;
import dev.vertique.workflow.registry.CallbackId;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import dev.vertique.workflow.types.DefaultWorkflowTypeNames;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;

/**
 * The ordinary parcel call as it is before any bounded-call change: the workflow that dispatches one service call and
 * waits for its reply with a success route, a failure route and a timeout route, together with the archived values
 * later work must keep unchanged. Every archived value is a literal. The plan graph is described through the node
 * accessors the ordinary plan already has, never through a record's text form, so a component added to a node later
 * cannot change the archive.
 */
final class ParcelFixture {

    /** The registered definition that waits for the reply of one call, with all three routes. */
    static final String DEFINITION = "service-reply-long-timed";

    /** Its version. */
    static final long VERSION = 1L;

    /** The plan hash the ordinary definition has always produced. */
    static final String PLAN_HASH = "fb4bc84eb574aee21f88ab814b83184e0e523452c72fafa1ba887122cb041832";

    /** The logical type names stored with the ordinary definition's row, by the class each one names. */
    static final Map<String, Object> NAME_BINDING = Map.of(
            "dev.vertique.workflow.postgresql.engine.ReplyGraph$State",
            "dev.vertique.workflow.postgresql.engine.ReplyGraph$State",
            "dev.vertique.workflow.postgresql.engine.ReplyGraph$Reserved",
            "dev.vertique.workflow.postgresql.engine.ReplyGraph$Reserved");

    /** The state type and the contract the ordinary definition's row names. */
    static final List<String> STORED_TYPES = List.of(
            "dev.vertique.workflow.postgresql.engine.ReplyGraph$State",
            "dev.vertique.workflow.postgresql.engine.ReplyGraph$Contract");

    /** The ordinary plan graph, one line per node, in plan order. */
    static final List<String> PLAN_GRAPH = List.of(
            "plan definition=service-reply-long-timed version=1"
                    + " state=dev.vertique.workflow.postgresql.engine.ReplyGraph$State initial=reserve subject=none"
                    + " output=null outputMapper=none",
            "dispatch step=reserve target=inventory.reserve payload=reserve.payload compensation=null"
                    + " next=reserve.reply",
            "wait step=reserve.reply signal=vertique.reply.ok.reserve"
                    + " payloadType=dev.vertique.workflow.postgresql.engine.ReplyGraph$Reserved"
                    + " updater=reserve.reply.updater next=done correlation=none timeout=after:PT1H"
                    + " timeoutMutator=reserve.reply.timeoutMutator timeoutNext=timed replyCall=reserve"
                    + " failureSignal=vertique.reply.failed.reserve failureUpdater=reserve.reply.failureUpdater"
                    + " failureNext=failed completesLater=false",
            "complete step=done",
            "complete step=failed",
            "complete step=timed");

    /** The claim scope of every destination type an ordinary relay registers, with the targets it may claim. */
    static final List<String> CLAIM_CAPABILITIES = List.of("SERVICE -> destinations [billing.charge,"
            + " inboxoutbox.outbox-maintenance.cleanup, inboxoutbox.outbox-maintenance.recoverStaleLeases,"
            + " inventory.ack, inventory.later, inventory.reserve, workflow.signals.post]");

    /** The history of the instance once its call is dispatched and its wait is open. */
    static final List<String> HISTORY_BEFORE_REPLY = List.of(
            "COMMAND_RECEIVED",
            "START",
            "STATE_BASELINE",
            "SIDE_EFFECT_RECORDED",
            "DECISION",
            "TIMER_SCHEDULED",
            "DECISION",
            "COMMAND_COMPLETED");

    /** The history once the recorded reply is applied exactly once. */
    static final List<String> HISTORY_AFTER_REPLY = List.of(
            "COMMAND_RECEIVED",
            "START",
            "STATE_BASELINE",
            "SIDE_EFFECT_RECORDED",
            "DECISION",
            "TIMER_SCHEDULED",
            "DECISION",
            "COMMAND_COMPLETED",
            "COMMAND_RECEIVED",
            "TIMER_CANCELLED",
            "DECISION",
            "SIGNAL_RECEIVED",
            "DECISION",
            "COMPLETED",
            "COMMAND_COMPLETED");

    private ParcelFixture() {}

    /** Compiles the ordinary definition with a registry that has no store. */
    static WorkflowPlan compile() {
        DefaultWorkflowRegistry registry = new DefaultWorkflowRegistry(null, Set.of(), new DefaultWorkflowTypeNames());
        registry.register(new ReplyGraph.LongTimedDefinition());
        return registry.resolve(new DefinitionKey(WorkflowScopes.DEFAULT, DEFINITION, VERSION))
                .plan();
    }

    /** Describes the plan's own fields and then every node, one line each, with explicit accessors. */
    static List<String> describe(WorkflowPlan plan) {
        List<String> lines = new ArrayList<>();
        lines.add("plan definition=" + plan.definitionId() + " version=" + plan.definitionVersion() + " state="
                + plan.stateTypeName() + " initial=" + plan.initialStepId() + " subject="
                + callback(plan.subjectResolverCallbackId()) + " output=" + plan.outputTypeName() + " outputMapper="
                + callback(plan.outputMapperCallbackId()));
        for (WorkflowNode node : plan.nodes()) {
            lines.add(describe(node));
        }
        return List.copyOf(lines);
    }

    private static String describe(WorkflowNode node) {
        if (node instanceof ServiceDispatchNode dispatch) {
            return "dispatch step=" + dispatch.stepId() + " target=" + dispatch.targetId() + " payload="
                    + callback(dispatch.payloadCallbackId()) + " compensation=" + dispatch.compensationStepId()
                    + " next=" + dispatch.nextStepId();
        }
        if (node instanceof WaitSignalNode wait) {
            StringBuilder line = new StringBuilder("wait step=" + wait.stepId() + " signal=" + wait.signalName()
                    + " payloadType=" + wait.payloadTypeName() + " updater=" + callback(wait.stateUpdaterCallbackId())
                    + " next=" + wait.nextStepId() + " correlation=" + callback(wait.correlationKeyCallbackId()));
            WaitSignalNode.TimeoutBranch timeout = wait.timeout();
            if (timeout == null) {
                line.append(" timeout=none");
            } else {
                line.append(" timeout=")
                        .append(timer(timeout.timeout()))
                        .append(" timeoutMutator=")
                        .append(callback(timeout.onTimeoutMutatorCallbackId()))
                        .append(" timeoutNext=")
                        .append(timeout.timeoutNextStepId());
            }
            WaitSignalNode.ReplyWait reply = wait.reply();
            if (reply == null) {
                line.append(" reply=none");
            } else {
                line.append(" replyCall=")
                        .append(reply.callStepId())
                        .append(" failureSignal=")
                        .append(reply.failureSignalName())
                        .append(" failureUpdater=")
                        .append(callback(reply.failureUpdaterCallbackId()))
                        .append(" failureNext=")
                        .append(reply.failureNextStepId())
                        .append(" completesLater=")
                        .append(reply.completesLater());
            }
            return line.toString();
        }
        if (node instanceof CompleteNode complete) {
            return "complete step=" + complete.stepId();
        }
        throw new AssertionError(
                "Unexpected node in the ordinary plan: " + node.getClass().getName());
    }

    private static String timer(TimerSpec spec) {
        if (spec instanceof TimerSpec.After after) {
            return "after:" + after.delay();
        }
        throw new AssertionError(
                "Unexpected timer in the ordinary plan: " + spec.getClass().getName());
    }

    private static String callback(CallbackId id) {
        return id == null ? "none" : id.value();
    }

    /**
     * Describes what each registered handler lets this relay claim: the destination type, whether the scope admits
     * every row or only listed targets, and the sorted targets.
     */
    static List<String> describe(Set<OutboxDestinationHandler> handlers) {
        TreeMap<String, String> byType = new TreeMap<>();
        for (OutboxDestinationHandler handler : handlers) {
            ClaimScope scope = handler.claimScope();
            String described;
            if (scope instanceof ClaimScope.Destinations destinations) {
                described = "destinations "
                        + destinations.claimableTargets().get().stream()
                                .sorted()
                                .collect(Collectors.toList());
            } else if (scope instanceof ClaimScope.All) {
                described = "all";
            } else {
                throw new AssertionError(
                        "Unexpected claim scope: " + scope.getClass().getName());
            }
            byType.put(handler.destinationType().id(), described);
        }
        return byType.entrySet().stream()
                .map(entry -> entry.getKey() + " -> " + entry.getValue())
                .toList();
    }

    /** Migrates the workflow, outbox and job schemas the parcel graph needs. */
    static void migrate(PostgresContainer db) {
        migrate(db, "classpath:db/migration/workflow", "flyway_workflow_history", false);
        migrate(db, "classpath:db/migration/inbox-outbox", "flyway_inbox_outbox_history", true);
        migrate(db, "classpath:db/migration/job", "flyway_job_history", true);
    }

    private static void migrate(PostgresContainer db, String path, String table, boolean baseline) {
        var flyway = Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations(path)
                .table(table);
        if (baseline) flyway.baselineOnMigrate(true).baselineVersion("0");
        flyway.load().migrate();
    }

    /** Removes what an earlier test left, so a row still retryable cannot be claimed by the next test's relay. */
    static void clearLeftoverRows(PostgresContainer db) throws SQLException {
        try (Connection connection = connect(db);
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE TABLE outbox, workflow_instances CASCADE");
        }
    }

    static Connection connect(PostgresContainer db) throws SQLException {
        return DriverManager.getConnection(db.jdbcUrl(), db.username(), db.password());
    }
}
