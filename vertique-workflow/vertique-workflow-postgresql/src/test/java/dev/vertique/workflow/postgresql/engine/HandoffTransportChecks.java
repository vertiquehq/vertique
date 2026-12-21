// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dagger.multibindings.Multibinds;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.context.InboundExecutionContextScope;
import dev.vertique.core.VertxModule;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.json.JsonProfileRegistry;
import dev.vertique.core.lifecycle.CoreLifecycleStepsModule;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.DeployerModule;
import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.DeadlineConsumer;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineWrite;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEntryDisposition;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxOutcome;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishObserver;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.OutboxService;
import dev.vertique.inboxoutbox.Permit;
import dev.vertique.inboxoutbox.postgresql.TransactionalMessagingPostgresqlModule;
import dev.vertique.inboxoutbox.services.TransactionalMessagingServiceModule;
import dev.vertique.job.cron.dagger.CronPersistenceModule;
import dev.vertique.job.postgresql.JobPostgresqlModule;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.JsonConfig;
import dev.vertique.services.DispatchModule;
import dev.vertique.services.ServiceContractContributor;
import dev.vertique.services.ServiceContractEntries;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import dev.vertique.workflow.config.WorkflowRecordingConfig;
import dev.vertique.workflow.dedup.WorkflowDedupScopes;
import dev.vertique.workflow.di.WorkflowDefinitionsConfigModule;
import dev.vertique.workflow.di.WorkflowExecutorConfigModule;
import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.ops.RelayedSignals;
import dev.vertique.workflow.ops.ReplyOutcomeObserver;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.plan.DefaultRaceSafetyTargetRegistry;
import dev.vertique.workflow.plan.WorkflowPlanValidator;
import dev.vertique.workflow.registry.WorkflowContributor;
import dev.vertique.workflow.schema.WorkflowSchemaModule;
import dev.vertique.workflow.services.recorder.OutboxSideEffectRecorder;
import dev.vertique.workflow.services.reply.HandoffConsumerFactory;
import dev.vertique.workflow.sideeffect.IntentKind;
import dev.vertique.workflow.sideeffect.RecorderResult;
import dev.vertique.workflow.sideeffect.WorkflowRecorders;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectRecorder;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetClientOptions;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;

/**
 * The permission check of a bounded call against the failures of the transport it runs over, in the real PostgreSQL
 * parcel path with a capacity of one slot.
 *
 * <p>A bounded call is delivered by the reserved handler of the actual relay, the actual service handler and the actual
 * reply consumer. Only the permission transactions run over a controllable loopback proxy to the
 * database; the relay's claims and settlements, the executor and every observation of the test keep their direct
 * connections, so the settlement and the recorded outcome of a call stay visible while its permission is lost.
 *
 * <p>The test waits only on what an attempt always produces, the observer event of the entry, and on database state.
 * Retry backoff is ten minutes and the unresolvable deferral is a minute, so a settled entry is not claimed again
 * until the test makes it due. Each case asserts the ordinary control before the bounded entry.
 */
final class HandoffTransportChecks {

    private static final String TRACK = "handoff.track";
    private static final String ORDINARY = "handoff.ordinary";
    private static final String TRACK_DEFINITION = "handoff-track";
    private static final String ORDINARY_DEFINITION = "handoff-ordinary";
    private static final DestinationType RESERVED = DeadlineOutbox.DESTINATION_TYPE;
    private static final String APPLICATION = "handoff-permission";
    private static final String PARK_TRIGGER = "handoff_park";
    private static final String HOLD_TRIGGER = "handoff_hold_signal";
    private static final Duration SETTLE = Duration.ofSeconds(30);
    private static final Duration BOUND = Duration.ofSeconds(20);

    /**
     * One increasing clock for the whole proof: a permission is stamped when its check returned and a call is stamped
     * when it reached the service, so that the order of a permission and of the send it allows can be asserted.
     */
    private static final AtomicLong LEDGER = new AtomicLong();

    /** The stored payload of an entry whose reference cannot be decoded to the request of the operation. */
    private static final JsonObject UNDECODABLE =
            new JsonObject().put("reference", new JsonObject().put("secret", "x"));

    private HandoffTransportChecks() {}

    // --- Entry point ---

    /**
     * An open ordinary and bounded visit with a current claim and one slot: a failing check of the ordinary path is
     * retried, and a failing check of the bounded path gives no permit, sends nothing, charges nothing, records no
     * outcome, returns the slot and is retried or skipped once the transport is healthy again.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void loseAuthorizationConnection(Vertx vertx, PostgresContainer db) throws Exception {
        ParcelFixture.clearLeftoverRows(db);
        try (Rig rig = new Rig(vertx, db)) {
            failAwaits(rig);
            loseTransport(rig);
        }
    }

    // --- Awaits that throws, fails, yields no future or yields no value ---

    private static void failAwaits(Rig rig) throws Exception {
        for (AwaitsFault fault : AwaitsFault.values()) {
            String label = fault.name().toLowerCase(Locale.ROOT).replace('_', '-');
            // Given: an open ordinary visit and an open bounded visit, the awaits of both broken in the same way
            Visit ordinary = rig.start(ORDINARY_DEFINITION, "hold-" + label + "-ordinary");
            Visit bounded = rig.startBounded(label + "-bounded");
            rig.controls.breakAwaits(ordinary.handle(), fault);
            rig.controls.breakAwaits(bounded.handle(), fault);
            rig.replies.outcomes.clear();

            // When: the relay claims each in turn with one slot, and a healthy sibling follows
            rig.release(ordinary.parkedRow());
            rig.awaitEvents(ordinary.parkedRow(), 1);
            long boundedRow = rig.publishReserved(bounded);
            rig.awaitEvents(boundedRow, 1);
            long sibling = rig.publishOrdinary(label + "-sibling");
            rig.until("the sibling to be delivered", () -> "PUBLISHED"
                    .equals(rig.row(sibling).state()));

            // Then: the broken check of the ordinary path costs a retry and sends nothing
            assertThat(rig.controls.awaitsCalls(ordinary.handle()))
                    .as(label + ": the ordinary awaits was exercised")
                    .isGreaterThanOrEqualTo(1);
            assertThat(rig.probe.calls(ordinary.reference()))
                    .as(label + ": the ordinary call")
                    .isZero();
            RowState ordinaryRow = rig.row(ordinary.parkedRow());
            assertThat(ordinaryRow.state()).as(label + ": the ordinary row").isEqualTo("PENDING");
            assertThat(ordinaryRow.attempt())
                    .as(label + ": the ordinary attempt")
                    .isEqualTo(1);
            assertThat(ordinaryRow.claimedBy())
                    .as(label + ": the ordinary claim")
                    .isNull();
            assertThat(ordinaryRow.lastError())
                    .as(label + ": the ordinary failure")
                    .isNotNull();
            assertEvent(
                    rig.events.of(ordinary.parkedRow()).getFirst(),
                    OutboxPublishOutcome.RETRYABLE_FAILURE,
                    OutboxEntryDisposition.RETRY_SCHEDULED);

            // And: the same broken check of the bounded path gives no permit and costs nothing
            assertThat(rig.controls.awaitsCalls(bounded.handle()))
                    .as(label + ": the bounded awaits was exercised")
                    .isGreaterThanOrEqualTo(1);
            assertThat(rig.probe.calls(bounded.reference()))
                    .as(label + ": the bounded call")
                    .isZero();
            assertDeferredWithoutCharge(rig, boundedRow, bounded, label);
            assertThat(rig.controls.authorizations(bounded.handle()))
                    .as(label + ": no permission was asked for before the preparation succeeded")
                    .isEmpty();

            // And: the slot went back, the sibling was delivered and the batch went on
            assertThat(rig.probe.calls(label + "-sibling"))
                    .as(label + ": the sibling call")
                    .isEqualTo(1);

            // When: the awaits is healthy again and both entries are due
            rig.controls.repair(ordinary.handle());
            rig.controls.repair(bounded.handle());
            rig.makeDue(ordinary.parkedRow());
            rig.makeDue(boundedRow);
            rig.until(
                    "both entries to be delivered",
                    () -> "PUBLISHED".equals(rig.row(ordinary.parkedRow()).state())
                            && "PUBLISHED".equals(rig.row(boundedRow).state()));

            // Then: each is sent once, the bounded one with its one fresh permission, and each outcome is recorded once
            assertThat(rig.probe.calls(ordinary.reference()))
                    .as(label + ": the ordinary delivery")
                    .isEqualTo(1);
            assertThat(rig.row(ordinary.parkedRow()).attempt())
                    .as(label + ": the charge of the ordinary retry stays")
                    .isEqualTo(1);
            assertThat(rig.probe.calls(bounded.reference()))
                    .as(label + ": the bounded delivery")
                    .isEqualTo(1);
            assertThat(rig.probe.deadlines(bounded.reference()))
                    .as(label + ": the bounded call received its timing")
                    .singleElement()
                    .satisfies(deadline -> assertThat(deadline.operationId()).isEqualTo(rig.carrierOf(boundedRow)));
            RowState delivered = rig.row(boundedRow);
            assertThat(delivered.attempt())
                    .as(label + ": the bounded delivery is not a charged retry")
                    .isZero();
            assertThat(delivered.skipReason())
                    .as(label + ": the bounded delivery is not a skip")
                    .isNull();
            assertThat(rig.controls.authorizations(bounded.handle()))
                    .as(label + ": one permission for the one send")
                    .singleElement()
                    .satisfies(
                            authorization -> assertThat(authorization.permit()).isEqualTo(Permit.SEND));
            rig.until("both replies to be recorded", () -> rig.signals(ordinary) == 1 && rig.signals(bounded) == 1);
            assertThat(rig.replies.outcomes)
                    .as(label + ": the recorded outcomes")
                    .containsExactly(ReplyOutcomeObserver.Outcome.RECORDED, ReplyOutcomeObserver.Outcome.RECORDED);
        }
    }

    // --- A transport that fails under the permission check ---

    /** How an entry ends once its transport is healthy again. */
    private enum Ending {
        /** The wait is open and the cutoff ahead, so the entry is sent once. */
        SEND,
        /** The cutoff has passed, so the entry is skipped as expired without a send. */
        EXPIRED
    }

    private record Transport(HandoffPgProxy.Fault fault, Ending ending) {}

    private static void loseTransport(Rig rig) throws Exception {
        List<Transport> matrix = List.of(
                new Transport(HandoffPgProxy.Fault.REFUSE, Ending.SEND),
                new Transport(HandoffPgProxy.Fault.STALL_CONNECT, Ending.SEND),
                new Transport(HandoffPgProxy.Fault.STALL_READ, Ending.EXPIRED),
                new Transport(HandoffPgProxy.Fault.RESET_BEFORE_COMMIT, Ending.SEND),
                new Transport(HandoffPgProxy.Fault.RESET_AFTER_COMMIT, Ending.SEND),
                new Transport(HandoffPgProxy.Fault.RESET_AT_CLOCK_READ, Ending.SEND));
        for (Transport transport : matrix) {
            String label = transport.fault().name().toLowerCase(Locale.ROOT).replace('_', '-');
            // Given: an open bounded visit whose permission connection will fail after its preparation succeeded
            // Drain the previous permission connection before exercising a new connection fault.
            rig.proxy.recover();
            Visit bounded = rig.startBounded(label);
            rig.controls.breakTransport(bounded.handle(), transport.fault());
            int resetsBefore = rig.proxy.resets();
            int appliedBefore = rig.proxy.appliedCommits();
            int stalledBefore = rig.proxy.stalledConnections();
            int droppedBefore = rig.proxy.droppedFrames();
            int clockResetsBefore = rig.proxy.clockReadResets();
            int commitRequestsBefore = rig.proxy.commitRequests();
            int journalMark = rig.proxy.statementMark();
            rig.replies.outcomes.clear();

            // When: the relay claims the entry and the permission check meets the fault
            long started = System.nanoTime();
            long row = rig.publishReserved(bounded);
            rig.awaitEvents(row, 1);
            Duration took = Duration.ofNanos(System.nanoTime() - started);

            // Then: the work was bounded and the fault was actually met by the check
            assertThat(took).as(label + ": the time to give up").isLessThan(BOUND);
            assertThat(rig.controls.authorizations(bounded.handle()))
                    .as(label + ": the one permission check")
                    .singleElement()
                    .satisfies(authorization -> {
                        assertThat(authorization.permit())
                                .as(label + ": no permit")
                                .isNull();
                        assertThat(authorization.failure())
                                .as(label + ": the failure")
                                .isNotNull();
                    });
            switch (transport.fault()) {
                case RESET_BEFORE_COMMIT, RESET_AFTER_COMMIT -> {
                    assertThat(rig.proxy.resets())
                            .as(label + ": the commit was reset")
                            .isEqualTo(resetsBefore + 1);
                    int applied = transport.fault() == HandoffPgProxy.Fault.RESET_AFTER_COMMIT ? 1 : 0;
                    assertThat(rig.proxy.appliedCommits() - appliedBefore)
                            .as(label + ": successful commit responses withheld")
                            .isEqualTo(applied);
                }
                case RESET_AT_CLOCK_READ ->
                    assertClockReadInterrupted(
                            rig,
                            label,
                            clockResetsBefore,
                            commitRequestsBefore,
                            rig.proxy.statementsSince(journalMark));
                case STALL_CONNECT ->
                    assertThat(rig.proxy.stalledConnections())
                            .as(label + ": the connection was stalled")
                            .isGreaterThan(stalledBefore);
                case STALL_READ ->
                    assertThat(rig.proxy.droppedFrames())
                            .as(label + ": the answers were swallowed")
                            .isGreaterThan(droppedBefore);
                default -> {
                    // A refused connection leaves no counter; the failed check above is the evidence.
                }
            }

            // And: nothing was sent, charged or reported, and the entry waits unclaimed
            assertThat(rig.probe.calls(bounded.reference()))
                    .as(label + ": the call")
                    .isZero();
            assertDeferredWithoutCharge(rig, row, bounded, label);

            // And: the permission connection was released, with no session or lock left behind
            rig.until(
                    label + ": the permission sessions to end their transactions", () -> rig.idleInTransaction() == 0);
            rig.until(label + ": the permission sessions to hold no advisory lock", () -> rig.advisoryLocks() == 0);
            assertThat(rig.lockable("SELECT id FROM outbox WHERE id = $1 FOR UPDATE NOWAIT", row))
                    .as(label + ": the row is free")
                    .isTrue();

            // And: the slot went back, so a healthy sibling is claimed and delivered with the entry deferred
            long sibling = rig.publishOrdinary(label + "-sibling");
            rig.until("the sibling to be delivered", () -> "PUBLISHED"
                    .equals(rig.row(sibling).state()));
            assertThat(rig.probe.calls(label + "-sibling"))
                    .as(label + ": the sibling call")
                    .isEqualTo(1);
            assertThat(rig.row(row).state())
                    .as(label + ": the entry is still deferred")
                    .isEqualTo("PENDING");

            // When: the connection is healthy again and the entry is due, or its cutoff has passed
            UUID failedGeneration =
                    rig.controls.authorizations(bounded.handle()).getFirst().generation();
            rig.controls.repair(bounded.handle());
            if (transport.ending() == Ending.EXPIRED) {
                rig.expire(row, bounded);
            } else {
                rig.makeDue(row);
            }
            rig.until(label + ": the entry to be settled", () -> "PUBLISHED"
                    .equals(rig.row(row).state()));
            RowState settled = rig.row(row);

            // Then: it is sent once under a fresh permit, or skipped as expired without a send
            assertThat(settled.attempt())
                    .as(label + ": no attempt was ever charged")
                    .isZero();
            if (transport.ending() == Ending.SEND) {
                assertThat(rig.probe.calls(bounded.reference()))
                        .as(label + ": the send")
                        .isEqualTo(1);
                assertThat(settled.skipReason())
                        .as(label + ": a delivery, not a skip")
                        .isNull();
                List<Authorization> asked = rig.controls.authorizations(bounded.handle());
                assertThat(asked)
                        .as(label + ": the failed and the healthy check")
                        .hasSize(2);
                assertThat(asked.get(1).permit()).as(label + ": the permit").isEqualTo(Permit.SEND);
                assertThat(asked.get(1).generation())
                        .as(label + ": the permit belongs to a fresh claim")
                        .isNotEqualTo(failedGeneration);
                rig.until(label + ": the reply to be recorded", () -> rig.signals(bounded) == 1);
                assertThat(rig.replies.outcomes)
                        .as(label + ": the one outcome")
                        .containsExactly(ReplyOutcomeObserver.Outcome.RECORDED);
            } else {
                assertThat(rig.probe.calls(bounded.reference()))
                        .as(label + ": no send")
                        .isZero();
                assertThat(settled.skipReason()).as(label + ": the skip").isEqualTo("EXPIRED");
                assertThat(rig.controls.authorizations(bounded.handle()))
                        .as(label + ": no permit was ever given")
                        .noneMatch(authorization -> authorization.permit() == Permit.SEND);
                assertThat(rig.signals(bounded)).as(label + ": no outcome").isZero();
                assertThat(rig.replies.outcomes)
                        .as(label + ": no recorded outcome")
                        .isEmpty();
            }
            rig.until(label + ": the sessions to settle", () -> rig.idleInTransaction() == 0);
        }
    }

    // --- A committed permission for every handoff ---

    /**
     * Every send of a bounded call follows one committed permission of its own: a first send, a retry after a failed
     * send, a delivery after the claim was recovered before the permission and one after it, and a preparation that
     * fails after its permission and so sends nothing. It also covers a wait that stops being open after the early
     * check of the handler: answered but still present, and removed. The permission then is CLOSED for a valid and for
     * an undecodable payload, at the first and at the last attempt. The proof runs one claim at a time and holds a
     * claim before its permission with a gate of the test, so a missing request for permission shows as a send, a
     * charge or a report and never as a hang. Run it with no other application of the same database alive: any other
     * relay would claim its entries.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void authorizeEachHandoff(Vertx vertx, PostgresContainer db) throws Exception {
        ParcelFixture.clearLeftoverRows(db);
        try (Rig rig = new Rig(vertx, db)) {
            sendAfterOneFreshPermit(rig);
            lockAndCheckShareATransaction(rig);
            retryAfterAFailedSend(rig);
            reclaimBeforeThePermit(rig);
            reclaimAfterThePermit(rig);
            int consumedWithoutASend = authorizedPreparationFailure(rig);
            closedAfterTheEarlyCheck(rig);
            accountForEverySend(rig, consumedWithoutASend);
        }
    }

    /**
     * Control: one timely entry is sent once, after exactly one permission that returned after its commit. The
     * reply is committed before the entry settles: while a test holds the outbox row, the one reported outcome is
     * already visible to another connection and the claim is still the one that was authorized.
     */
    private static void sendAfterOneFreshPermit(Rig rig) {
        Visit visit = rig.startBounded("each-send");
        String reference = visit.reference();
        Promise<Reply> inFlight = Promise.promise();
        rig.probe.script(
                reference,
                number -> number == 1 ? inFlight.future() : Future.succeededFuture(new Reply("tracked-" + reference)));
        rig.replies.outcomes.clear();
        int committedBefore = rig.proxy.commitCompletions();

        long row;
        try {
            row = rig.publishReserved(visit);
            rig.until("the first send", () -> rig.probe.calls(reference) == 1);
            UUID authorized = sendPermits(rig, visit).getFirst().generation();
            assertThat(rig.row(row).generation())
                    .as("first send: the in-flight claim is the authorized one")
                    .isEqualTo(authorized);

            try (Rig.RowHold hold = rig.holdRow(row)) {
                inFlight.complete(new Reply("tracked-" + reference));
                rig.until("the outcome to be recorded while the row is held", () -> rig.signals(visit) == 1);
                RowState reported = rig.row(row);
                assertThat(rig.signals(visit))
                        .as("first send: one signal is committed before the settlement")
                        .isEqualTo(1);
                assertThat(rig.controls.outcomeCalls(visit.handle()))
                        .as("first send: the one outcome was reported before the settlement")
                        .isEqualTo(1);
                assertThat(reported.state())
                        .as("first send: the entry is still being processed")
                        .isEqualTo("PROCESSING");
                assertThat(reported.generation())
                        .as("first send: the claim is unchanged")
                        .isEqualTo(authorized);
                assertThat(rig.events.of(row))
                        .as("first send: nothing is settled while the row is held")
                        .isEmpty();
            }
        } finally {
            inFlight.tryComplete(new Reply("tracked-" + reference));
        }
        rig.until("the entry to be delivered", () -> "PUBLISHED"
                .equals(rig.row(row).state()));
        rig.awaitEvents(row, 1);

        assertOnePermitPerSend(rig, visit, "first send", 1);
        assertThat(rig.proxy.commitCompletions() - committedBefore)
                .as("first send: the one permission returned after its own commit")
                .isEqualTo(1);
        RowState delivered = rig.row(row);
        assertThat(delivered.attempt()).as("first send: no charge").isZero();
        assertThat(delivered.skipReason())
                .as("first send: a delivery, not a skip")
                .isNull();
        assertEvent(rig.events.of(row).getFirst(), OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED);
        rig.until("the reply to be recorded", () -> rig.signals(visit) == 1);
        assertThat(rig.controls.outcomeCalls(visit.handle()))
                .as("first send: the one outcome")
                .isEqualTo(1);
        assertThat(rig.replies.outcomes).containsExactly(ReplyOutcomeObserver.Outcome.RECORDED);
    }

    /**
     * The instance lock, the unanswered check and the claim check run in one transaction of the permission
     * connection. While a test holds the outbox row, that session holds the instance lock and waits for the row, and
     * the journal of the proxy shows one {@code BEGIN}, the instance lock, the row lock, the clock read and one
     * {@code COMMIT}, with nothing else between.
     */
    private static void lockAndCheckShareATransaction(Rig rig) {
        Visit visit = rig.startBounded("each-lock");
        String reference = visit.reference();
        rig.replies.outcomes.clear();
        int mark = rig.proxy.statementMark();
        Controls.Gate gate = rig.controls.pauseAuthorization(visit.handle());
        long row;
        try {
            row = rig.publishReserved(visit);
            rig.until(
                    "the claim to pause before its permission, or the service to be reached",
                    () -> gate.arrivals() > 0 || rig.probe.calls(reference) > 0);
            assertThat(gate.arrivals())
                    .as("same transaction: a send is preceded by a request for permission")
                    .isEqualTo(1);
            assertThat(rig.probe.calls(reference))
                    .as("same transaction: nothing is sent yet")
                    .isZero();

            try (Rig.RowHold hold = rig.holdRow(row)) {
                gate.release();
                rig.until(
                        "the permission to wait for the row after the instance lock, or the service to be reached",
                        () -> rig.permissionWaitsForRowAfterInstanceLock() > 0 || rig.probe.calls(reference) > 0);
                assertThat(rig.permissionWaitsForRowAfterInstanceLock())
                        .as("same transaction: one session of the permission connection holds the instance lock"
                                + " and waits for the row lock")
                        .isEqualTo(1);
                assertThat(rig.probe.calls(reference))
                        .as("same transaction: still no send")
                        .isZero();
            }
        } finally {
            gate.release();
        }
        rig.until("the entry to be delivered", () -> "PUBLISHED"
                .equals(rig.row(row).state()));
        rig.awaitEvents(row, 1);

        assertOnePermitPerSend(rig, visit, "same transaction", 1);
        List<String> journal = rig.proxy.statementsSince(mark).stream()
                .map(statement -> statement.strip().toUpperCase(Locale.ROOT))
                .toList();
        assertThat(journal.stream().filter(statement -> statement.startsWith("BEGIN")))
                .as("same transaction: one transaction")
                .hasSize(1);
        assertThat(journal.stream().filter(statement -> statement.startsWith("COMMIT")))
                .as("same transaction: one commit")
                .hasSize(1);
        assertThat(journal.getFirst()).as("same transaction: it opens").startsWith("BEGIN");
        assertThat(journal.getLast())
                .as("same transaction: it ends with the commit")
                .startsWith("COMMIT");
        int instanceLock = indexOfFirst(journal, statement -> statement.contains("ADVISORY"));
        int rowLock =
                indexOfFirst(journal, statement -> statement.contains("FOR UPDATE") && statement.contains("OUTBOX"));
        int clockRead = journal.indexOf("SELECT CLOCK_TIMESTAMP() AS SAMPLED_AT");
        assertThat(instanceLock)
                .as("same transaction: the instance lock was taken")
                .isNotNegative();
        assertThat(rowLock)
                .as("same transaction: the row lock was taken after it")
                .isGreaterThan(instanceLock);
        assertThat(clockRead).as("same transaction: the clock was read last").isGreaterThan(rowLock);
        assertThat(journal.subList(clockRead + 1, journal.size()))
                .as("same transaction: no other transaction opens after the clock read")
                .noneMatch(statement -> statement.startsWith("BEGIN"));
    }

    /**
     * A first send fails and is charged; the retry is a new claim that waits for a permission of its own before it
     * reaches the service, and the first permission is neither reused nor still the latest.
     */
    private static void retryAfterAFailedSend(Rig rig) {
        Visit visit = rig.startBounded("each-retry");
        String reference = visit.reference();
        rig.probe.script(
                reference,
                number -> number == 1
                        ? Future.failedFuture(new IllegalStateException("transient"))
                        : Future.succeededFuture(new Reply("tracked-" + reference)));
        rig.replies.outcomes.clear();

        long row = rig.publishReserved(visit);
        rig.awaitEvents(row, 1);

        // Then the first send was authorized and its failure is charged without any report
        assertThat(rig.probe.calls(reference)).as("retry: the first send").isEqualTo(1);
        assertThat(sendPermits(rig, visit))
                .as("retry: the first send had its permission")
                .hasSize(1);
        UUID first = sendPermits(rig, visit).getFirst().generation();
        RowState failed = rig.row(row);
        assertThat(failed.state()).as("retry: the failed send waits").isEqualTo("PENDING");
        assertThat(failed.attempt()).as("retry: the failed send is charged").isEqualTo(1);
        assertThat(failed.claimedBy()).isNull();
        assertEvent(
                rig.events.of(row).getFirst(),
                OutboxPublishOutcome.RETRYABLE_FAILURE,
                OutboxEntryDisposition.RETRY_SCHEDULED);
        assertThat(rig.controls.outcomeCalls(visit.handle()))
                .as("retry: a nonfinal failure reports nothing")
                .isZero();

        // When the retry is due but its permission is held back
        Controls.Gate gate = rig.controls.pauseAuthorization(visit.handle());
        int committedBefore = rig.proxy.commitCompletions();
        try {
            rig.makeDue(row);
            rig.until(
                    "the retry to pause before its permission, or reach the service",
                    () -> gate.arrivals() > 0 || rig.probe.calls(reference) > 1);

            // Then it asks for its own permission on its own claim and cannot reach the service without it
            assertThat(gate.arrivals())
                    .as("retry: the retry asks for a permission before it sends")
                    .isEqualTo(1);
            assertThat(rig.probe.calls(reference))
                    .as("retry: no send without the new permission")
                    .isEqualTo(1);
            assertThat(gate.generation(0)).as("retry: the retry is a new claim").isNotEqualTo(first);
            assertThat(rig.row(row).generation())
                    .as("retry: the permission is asked for the claim the row holds")
                    .isEqualTo(gate.generation(0));
            assertThat(sendPermits(rig, visit))
                    .as("retry: the first permit is not reused")
                    .hasSize(1);
        } finally {
            gate.release();
        }
        rig.until("the retry to be delivered", () -> "PUBLISHED"
                .equals(rig.row(row).state()));
        rig.awaitEvents(row, 2);

        assertOnePermitPerSend(rig, visit, "retry", 2);
        assertThat(sendPermits(rig, visit).get(1).generation())
                .as("retry: the second permit belongs to the retry's claim")
                .isEqualTo(gate.generation(0));
        assertThat(rig.proxy.commitCompletions() - committedBefore)
                .as("retry: the retry's one permission returned after its commit")
                .isEqualTo(1);
        RowState settled = rig.row(row);
        assertThat(settled.attempt())
                .as("retry: the successful retry adds no charge")
                .isEqualTo(1);
        assertThat(settled.skipReason()).isNull();
        assertThat(rig.events.of(row))
                .extracting(OutboxPublishCompletedEvent::outcome)
                .containsExactly(OutboxPublishOutcome.RETRYABLE_FAILURE, OutboxPublishOutcome.SUCCESS);
        rig.until("the reply to be recorded", () -> rig.signals(visit) == 1);
        assertThat(rig.replies.outcomes).containsExactly(ReplyOutcomeObserver.Outcome.RECORDED);
    }

    /**
     * The claim is recovered while its owner waits to ask for a permission. The stale owner's permission is LOST and
     * nothing is sent, charged or reported; the next claim has a new generation, a permission of its own
     * and the one send.
     */
    private static void reclaimBeforeThePermit(Rig rig) {
        Visit visit = rig.startBounded("reclaim-before");
        String reference = visit.reference();
        rig.replies.outcomes.clear();
        Controls.Gate gate = rig.controls.pauseAuthorization(visit.handle());
        long row;
        UUID stale;
        JsonObject recovered;
        try {
            row = rig.publishReserved(visit);
            long entry = row;
            rig.until(
                    "the claim to pause before its permission, or the entry to be settled",
                    () -> gate.arrivals() > 0
                            || rig.probe.calls(reference) > 0
                            || !rig.events.of(entry).isEmpty());
            assertThat(gate.arrivals())
                    .as("reclaim before: a send is preceded by a request for permission")
                    .isEqualTo(1);
            stale = gate.generation(0);
            assertThat(rig.row(row).generation())
                    .as("reclaim before: the paused claim")
                    .isEqualTo(stale);

            rig.invalidate(row, Invalidation.MAINTENANCE);
            recovered = rig.snapshot(row);
            assertThat(rig.row(row).state())
                    .as("reclaim before: the row was recovered")
                    .isEqualTo("PENDING");
        } finally {
            gate.release();
        }
        rig.awaitEvents(row, 1);

        // Then the stale owner was refused and left everything as it found it
        assertThat(rig.probe.calls(reference))
                .as("reclaim before: a lost claim sends nothing")
                .isZero();
        assertThat(rig.controls.authorizations(visit.handle()))
                .as("reclaim before: the stale owner's one permission")
                .singleElement()
                .satisfies(authorization -> {
                    assertThat(authorization.permit())
                            .as("reclaim before: the stale permit")
                            .isEqualTo(Permit.LOST);
                    assertThat(authorization.generation()).isEqualTo(stale);
                });
        assertThat(rig.controls.outcomeCalls(visit.handle()))
                .as("reclaim before: no outcome call")
                .isZero();
        assertThat(rig.snapshot(row))
                .as("reclaim before: the recovered row is unchanged")
                .isEqualTo(recovered);
        assertLost(rig.events.of(row).getFirst(), 0, "reclaim before");
        assertThat(rig.signals(visit)).isZero();
        assertThat(rig.replies.outcomes).isEmpty();

        // And the slot went back, so a healthy sibling is delivered with the recovered row still parked
        long sibling = rig.publishOrdinary("reclaim-before-sibling");
        rig.until("the sibling to be delivered", () -> "PUBLISHED"
                .equals(rig.row(sibling).state()));
        assertThat(rig.row(row).state()).isEqualTo("PENDING");

        // When the recovered row is due, the new claim has its own permission and the one send
        rig.makeDue(row);
        rig.until("the entry to be delivered", () -> "PUBLISHED"
                .equals(rig.row(row).state()));
        rig.awaitEvents(row, 2);
        assertOnePermitPerSend(rig, visit, "reclaim before", 1);
        assertThat(sendPermits(rig, visit).getFirst().generation())
                .as("reclaim before: the permit belongs to a new claim")
                .isNotEqualTo(stale);
        assertThat(rig.row(row).attempt())
                .as("reclaim before: nothing was ever charged")
                .isZero();
        assertThat(rig.events.of(row).stream().filter(OutboxPublishCompletedEvent::dispositionRecorded))
                .as("reclaim before: one settlement is recorded")
                .hasSize(1);
    }

    /**
     * The claim is recovered while an authorized send is in flight, and the send then fails. The settlement of the
     * stale owner is refused without a charge; the next claim has a new generation and a new permission, and the old
     * permission is not reused for its send.
     */
    private static void reclaimAfterThePermit(Rig rig) {
        Visit visit = rig.startBounded("reclaim-after");
        String reference = visit.reference();
        Promise<Reply> inFlight = Promise.promise();
        rig.probe.script(
                reference,
                number -> number == 1 ? inFlight.future() : Future.succeededFuture(new Reply("tracked-" + reference)));
        rig.replies.outcomes.clear();
        try {
            long row = rig.publishReserved(visit);
            rig.until("the first send", () -> rig.probe.calls(reference) == 1);
            assertThat(sendPermits(rig, visit))
                    .as("reclaim after: the first send had its permission")
                    .hasSize(1);
            UUID stale = sendPermits(rig, visit).getFirst().generation();
            assertThat(rig.row(row).generation())
                    .as("reclaim after: the in-flight claim")
                    .isEqualTo(stale);

            rig.invalidate(row, Invalidation.MAINTENANCE);
            JsonObject recovered = rig.snapshot(row);
            inFlight.fail(new IllegalStateException("transient"));
            rig.awaitEvents(row, 1);

            assertThat(rig.snapshot(row))
                    .as("reclaim after: the stale settlement wrote nothing")
                    .isEqualTo(recovered);
            // The send was authorized. Its retry proposal survives, but its stale write must fail.
            OutboxPublishCompletedEvent proposed = rig.events.of(row).getFirst();
            assertThat(proposed.outcome()).isEqualTo(OutboxPublishOutcome.RETRYABLE_FAILURE);
            assertThat(proposed.disposition()).isEqualTo(OutboxEntryDisposition.RETRY_SCHEDULED);
            assertThat(proposed.attempt()).isZero();
            assertThat(proposed.dispositionRecorded()).isFalse();
            assertThat(proposed.nextAttemptAt()).isNotNull();
            assertThat(rig.controls.outcomeCalls(visit.handle()))
                    .as("reclaim after: no report")
                    .isZero();

            rig.makeDue(row);
            rig.until("the entry to be delivered", () -> "PUBLISHED"
                    .equals(rig.row(row).state()));
            rig.awaitEvents(row, 2);
            assertOnePermitPerSend(rig, visit, "reclaim after", 2);
            assertThat(sendPermits(rig, visit).get(1).generation())
                    .as("reclaim after: the second send's permit belongs to a new claim")
                    .isNotEqualTo(stale);
            assertThat(rig.row(row).attempt())
                    .as("reclaim after: nothing was ever charged")
                    .isZero();
            rig.until("the reply to be recorded", () -> rig.signals(visit) == 1);
            assertThat(rig.replies.outcomes).containsExactly(ReplyOutcomeObserver.Outcome.RECORDED);
        } finally {
            inFlight.tryComplete(new Reply("released"));
        }
    }

    /**
     * A permitted preparation failure consumes its permission and sends nothing: one permission, no call, a charged
     * retry and no report.
     *
     * @return the number of permissions that were consumed without a send
     */
    private static int authorizedPreparationFailure(Rig rig) {
        Visit visit = rig.startBounded("each-failed-preparation");
        rig.replies.outcomes.clear();
        int committedBefore = rig.proxy.commitCompletions();

        long row = rig.publishReserved(visit, Tuning.undecodable(0, 20));
        rig.awaitEvents(row, 1);

        assertThat(rig.probe.calls(visit.reference()))
                .as("failed preparation: nothing reaches the service")
                .isZero();
        assertThat(rig.controls.authorizations(visit.handle()))
                .as("failed preparation: the failure consumed one permission")
                .singleElement()
                .satisfies(authorization -> assertThat(authorization.permit()).isEqualTo(Permit.SEND));
        assertThat(rig.proxy.commitCompletions() - committedBefore)
                .as("failed preparation: the permission returned after its commit")
                .isEqualTo(1);
        RowState charged = rig.row(row);
        assertThat(charged.state()).isEqualTo("PENDING");
        assertThat(charged.attempt())
                .as("failed preparation: charged once after the permission")
                .isEqualTo(1);
        assertThat(charged.claimedBy()).isNull();
        assertEvent(
                rig.events.of(row).getFirst(),
                OutboxPublishOutcome.RETRYABLE_FAILURE,
                OutboxEntryDisposition.RETRY_SCHEDULED);
        assertThat(rig.controls.outcomeCalls(visit.handle()))
                .as("failed preparation: a nonfinal failure reports nothing")
                .isZero();
        return 1;
    }

    /** What became of the reply wait after the early check of the handler returned true and before the permission. */
    private enum Waiting {
        /** A real answer is committed for the wait, but the engine has not applied it: the wait is still present. */
        ANSWERED("answered wait still present", true),
        /** The same answer was applied by the engine and the wait is gone. */
        REMOVED("removed wait", false);

        private final String description;
        private final boolean present;

        Waiting(String description, boolean present) {
            this.description = description;
            this.present = present;
        }
    }

    /** Whether the stored payload of the entry can be decoded to the request of the operation. */
    private enum Payload {
        VALID("valid payload"),
        UNDECODABLE("undecodable payload");

        private final String description;

        Payload(String description) {
            this.description = description;
        }

        Tuning tuning(String reference, Position position) {
            return this == VALID
                    ? Tuning.decodable(reference, position.attempt, position.maxAttempts)
                    : Tuning.undecodable(position.attempt, position.maxAttempts);
        }
    }

    /** Where the claimed attempt is within the three attempts of the entry. */
    private enum Position {
        /** The first of three. */
        FIRST(0, 3),
        /** The last of three. */
        LAST(2, 3);

        private final int attempt;
        private final int maxAttempts;

        Position(int attempt, int maxAttempts) {
            this.attempt = attempt;
            this.maxAttempts = maxAttempts;
        }
    }

    /**
     * The early check of the handler found the wait open; then the wait stops being open while the claim waits to ask
     * for its permission, and the cutoff is still ahead. The permission must be CLOSED, whichever way the wait stopped
     * being open and whatever the entry would have done with its permission: the handler sends nothing, charges no attempt and
     * reports no outcome. The entry is skipped as closed, and the slot goes back. Both ways run for a valid and an undecodable
     * payload at the first and at the last attempt, and every failure is collected, so that a single run names every
     * scenario that does not hold.
     */
    private static void closedAfterTheEarlyCheck(Rig rig) {
        List<String> failures = new ArrayList<>();
        int scenarios = 0;
        for (Waiting waiting : Waiting.values()) {
            for (Payload payload : Payload.values()) {
                for (Position position : Position.values()) {
                    scenarios++;
                    String label = waiting.description + ", " + payload.description + " at attempt " + position.attempt
                            + " of " + position.maxAttempts;
                    try {
                        closedAfterTheEarlyCheck(rig, waiting, payload, position, label);
                    } catch (AssertionError | RuntimeException failure) {
                        failures.add(label + "\n" + failure.getMessage());
                    }
                }
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(failures.size() + " of " + scenarios
                    + " closed-after-the-early-check scenario(s) failed:\n\n" + String.join("\n\n", failures));
        }
    }

    private static void closedAfterTheEarlyCheck(
            Rig rig, Waiting waiting, Payload payload, Position position, String label) {
        Visit visit = rig.startBounded("closed-" + waiting.name().toLowerCase(Locale.ROOT) + "-"
                + payload.name().toLowerCase(Locale.ROOT) + "-"
                + position.name().toLowerCase(Locale.ROOT));
        String reference = visit.reference();
        String handle = visit.handle();
        rig.replies.outcomes.clear();
        Controls.Gate gate = rig.controls.pauseAuthorization(handle);
        Rig.SignalHold hold = null;
        long row = -1;
        try {
            // Given: a claim whose early check returned true, held before its permission
            row = rig.publishReserved(visit, payload.tuning(reference, position));
            long entry = row;
            rig.until(
                    "the claim to pause before its permission, or to be settled, reported or sent",
                    () -> gate.arrivals() > 0
                            || !rig.events.of(entry).isEmpty()
                            || rig.controls.outcomeCalls(handle) > 0
                            || rig.probe.calls(reference) > 0);
            assertThat(gate.arrivals())
                    .as(label + ": the early check found the wait open, so the claim asks for a permission")
                    .isEqualTo(1);
            assertThat(rig.controls.awaitsCalls(handle))
                    .as(label + ": the early check ran once")
                    .isEqualTo(1);
            assertThat(rig.replies.outcomes)
                    .as(label + ": the early check found no stale wait")
                    .isEmpty();
            UUID claimed = gate.generation(0);
            assertThat(rig.waitsOpen(visit))
                    .as(label + ": the wait is open before the answer")
                    .isEqualTo(1);
            assertThat(rig.answered(visit))
                    .as(label + ": the wait is unanswered before the answer")
                    .isFalse();

            // When the wait stops being open before the permission is asked for
            if (waiting == Waiting.ANSWERED) {
                hold = rig.holdSignals(visit);
            }
            await(rig.controls.outcomes.onOutcome(
                    new OutboxOutcome.Success(row, TRACK, handle, Map.of(), 1, new Reply("competing-" + reference))));
            if (waiting == Waiting.REMOVED) {
                rig.until("the engine to apply the answer and close the wait", () -> rig.waitsOpen(visit) == 0);
            }

            // Then the wait is present or absent as the state says, the answer is committed once, and the claim is
            // still the current one and still before its cutoff, so that nothing else can account for a skip
            assertThat(rig.waitsOpen(visit))
                    .as(label + ": the wait is " + (waiting.present ? "still present" : "gone")
                            + " when the permission is asked for")
                    .isEqualTo(waiting.present ? 1 : 0);
            assertThat(rig.answered(visit))
                    .as(label + ": the answer is committed for the wait")
                    .isTrue();
            assertThat(rig.signals(visit))
                    .as(label + ": the competing answer is the one recorded signal")
                    .isEqualTo(1);
            if (waiting.present) {
                assertThat(rig.signalStates(visit))
                        .as(label + ": the engine has not applied the answer")
                        .containsExactly("PENDING");
            } else {
                assertThat(rig.signalStates(visit))
                        .as(label + ": the engine applied the answer")
                        .hasSize(1)
                        .doesNotContain("PENDING", "DEFERRED", "CLAIMED");
            }
            RowState paused = rig.row(row);
            assertThat(paused.state()).as(label + ": the claim is still held").isEqualTo("PROCESSING");
            assertThat(paused.generation())
                    .as(label + ": the claim is still the one that paused")
                    .isEqualTo(claimed);
            assertThat(paused.attempt()).as(label + ": nothing is charged yet").isEqualTo(position.attempt);
            assertThat(rig.cutoffAhead(row))
                    .as(label + ": the cutoff is still ahead")
                    .isTrue();
            assertThat(rig.events.of(row))
                    .as(label + ": nothing is settled while the permission is outstanding")
                    .isEmpty();
            assertThat(rig.probe.calls(reference))
                    .as(label + ": nothing is sent while the permission is outstanding")
                    .isZero();
            assertThat(rig.controls.outcomeCalls(handle))
                    .as(label + ": nothing is reported while the permission is outstanding")
                    .isZero();
            assertThat(rig.controls.authorizations(handle))
                    .as(label + ": no permission has been given yet")
                    .isEmpty();

            gate.release();
            rig.awaitEvents(row, 1);

            // Then the permission is CLOSED on the paused claim and nothing is sent, charged or reported
            assertThat(rig.controls.authorizations(handle))
                    .as(label + ": one permission, asked on the paused claim")
                    .singleElement()
                    .satisfies(authorization -> {
                        assertThat(authorization.failure())
                                .as(label + ": the check did not fail")
                                .isNull();
                        assertThat(authorization.permit())
                                .as(label + ": the permit of a wait that is no longer open and unanswered")
                                .isEqualTo(Permit.CLOSED);
                        assertThat(authorization.generation()).isEqualTo(claimed);
                    });
            assertThat(rig.probe.calls(reference))
                    .as(label + ": nothing is sent")
                    .isZero();
            assertThat(rig.probe.deadlines(reference))
                    .as(label + ": nothing reached the service")
                    .isEmpty();
            assertThat(rig.controls.outcomeCalls(handle))
                    .as(label + ": no outcome call reached the consumer")
                    .isZero();
            RowState skipped = rig.row(row);
            assertThat(skipped.state())
                    .as(label + ": the skipped row is settled")
                    .isEqualTo("PUBLISHED");
            assertThat(skipped.skipReason()).as(label + ": the row is skipped").isEqualTo("CLOSED");
            assertThat(skipped.attempt()).as(label + ": no charge").isEqualTo(position.attempt);
            assertThat(skipped.lastError())
                    .as(label + ": no failure is recorded")
                    .isNull();
            assertThat(skipped.claimedBy())
                    .as(label + ": the claim is released")
                    .isNull();
            assertThat(skipped.generation())
                    .as(label + ": the claim generation is cleared")
                    .isNull();
            assertThat(rig.events.of(row)).as(label + ": one observer event").hasSize(1);
            OutboxPublishCompletedEvent event = rig.events.of(row).getFirst();
            assertEvent(event, OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED);
            assertThat(event.attempt())
                    .as(label + ": the event carries the claimed attempt")
                    .isEqualTo(position.attempt);
            assertThat(event.nextAttemptAt()).as(label + ": no next attempt").isNull();
            assertThat(event.errorType()).as(label + ": no failure").isNull();
            assertThat(rig.signals(visit))
                    .as(label + ": nothing is recorded beyond the competing answer")
                    .isEqualTo(1);
            assertThat(rig.replies.outcomes)
                    .as(label + ": nothing is reported beyond the competing answer")
                    .containsExactly(ReplyOutcomeObserver.Outcome.RECORDED);
            assertThat(rig.cutoffAhead(row))
                    .as(label + ": the cutoff is still ahead after the skip")
                    .isTrue();

            // And the slot went back
            // The workflow reference starts with hold-, which would park an ordinary row for a day.
            String siblingReference = "sibling-" + reference;
            long sibling = rig.publishOrdinary(siblingReference);
            rig.until(label + ": the sibling to be delivered", () -> "PUBLISHED"
                    .equals(rig.row(sibling).state()));
            assertThat(rig.probe.calls(siblingReference))
                    .as(label + ": the freed slot delivered the ordinary sibling once")
                    .isEqualTo(1);
            assertThat(rig.events.of(row))
                    .as(label + ": the skipped row was not claimed again")
                    .hasSize(1);
        } finally {
            gate.release();
            if (hold != null) {
                hold.close();
            }
            if (row >= 0) {
                rig.exec("DELETE FROM outbox WHERE id = $1", row);
            }
        }
    }

    /** Over the whole run: SEND permissions equal sends plus the permissions consumed by a failed preparation. */
    private static void accountForEverySend(Rig rig, int consumedWithoutASend) {
        List<Authorization> all = rig.controls.allAuthorizations();
        assertThat(all.stream().filter(authorization -> authorization.permit() == Permit.SEND))
                .as("every SEND permission is either one send of the bounded operation or one failed preparation")
                .hasSize(rig.probe.boundedCalls() + consumedWithoutASend);
        assertThat(all)
                .as("every permission belongs to a claim of its own")
                .extracting(Authorization::generation)
                .doesNotHaveDuplicates();
        assertThat(all.stream().filter(authorization -> authorization.failure() != null))
                .as("no check failed in a healthy run")
                .isEmpty();
    }

    /** The SEND permissions of a visit, in the order their checks returned. */
    private static List<Authorization> sendPermits(Rig rig, Visit visit) {
        return rig.controls.authorizations(visit.handle()).stream()
                .filter(authorization -> authorization.permit() == Permit.SEND)
                .sorted(Comparator.comparingLong(Authorization::order))
                .toList();
    }

    /**
     * Each send reached the service after a SEND permission of its own claim, and the next permission came after
     * that send.
     */
    private static void assertOnePermitPerSend(Rig rig, Visit visit, String label, int sends) {
        List<Authorization> permits = sendPermits(rig, visit);
        List<Long> calls = rig.probe.callOrders(visit.reference());
        assertThat(calls).as(label + ": the sends").hasSize(sends);
        assertThat(permits).as(label + ": one committed SEND per send").hasSize(sends);
        assertThat(permits.stream().map(Authorization::generation).distinct().count())
                .as(label + ": each permit belongs to a claim of its own")
                .isEqualTo((long) sends);
        for (int i = 0; i < sends; i++) {
            assertThat(permits.get(i).order())
                    .as(label + ": permit " + (i + 1) + " came before send " + (i + 1))
                    .isLessThan(calls.get(i));
            if (i + 1 < sends) {
                assertThat(calls.get(i))
                        .as(label + ": send " + (i + 1) + " came before permit " + (i + 2))
                        .isLessThan(permits.get(i + 1).order());
            }
        }
    }

    private static void assertLost(OutboxPublishCompletedEvent event, int attempt, String label) {
        assertThat(event.dispositionRecorded())
                .as(label + ": a lost claim records no disposition")
                .isFalse();
        assertThat(event.outcome()).as(label + ": the proposed outcome").isEqualTo(OutboxPublishOutcome.SUCCESS);
        assertThat(event.disposition())
                .as(label + ": the proposed disposition")
                .isEqualTo(OutboxEntryDisposition.PUBLISHED);
        assertThat(event.attempt())
                .as(label + ": the attempt is the one claimed")
                .isEqualTo(attempt);
        assertThat(event.nextAttemptAt()).as(label + ": no next attempt").isNull();
        assertThat(event.errorType()).as(label + ": no failure").isNull();
    }

    private static int indexOfFirst(List<String> statements, Predicate<String> test) {
        for (int i = 0; i < statements.size(); i++) {
            if (test.test(statements.get(i))) {
                return i;
            }
        }
        return -1;
    }

    // --- A failed preparation under a permission that is not given ---

    /** How far a decode failure is from the last attempt of its entry. */
    private enum Kind {
        /** The first of twenty: a charged retry once permitted, and no report. */
        NONFINAL(0, 20),
        /** The last of three: one reported failure once permitted. */
        TERMINAL(2, 3);

        private final int attempt;
        private final int maxAttempts;

        Kind(int attempt, int maxAttempts) {
            this.attempt = attempt;
            this.maxAttempts = maxAttempts;
        }
    }

    /** How the claim of the entry is invalidated while its owner waits to ask for a permission. */
    private enum Invalidation {
        /** Maintenance returns the row to the queue and a day passes before it is due. */
        MAINTENANCE,
        /** A peer relay claims the row under its own name and a new generation. */
        PEER_CLAIM,
        /** The same owner name holds the row under a new generation. */
        NEW_GENERATION
    }

    /**
     * A decode failure at the first and at the last attempt is charged or reported only on a SEND permission. With the
     * claim invalidated while its owner waits to ask, the permission is LOST and the failure is not charged, reported
     * or written: no outcome call reaches the consumer, the recovered row is unchanged and the observer is told
     * {@code recorded=false}. Run it with no other application of the same database alive.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void authorizeFailedPreparation(Vertx vertx, PostgresContainer db) throws Exception {
        ParcelFixture.clearLeftoverRows(db);
        try (Rig rig = new Rig(vertx, db)) {
            for (Kind kind : Kind.values()) {
                permittedPreparationFailure(rig, kind);
            }
            List<String> failures = new ArrayList<>();
            for (Kind kind : Kind.values()) {
                for (Invalidation invalidation : Invalidation.values()) {
                    String label =
                            kind + " at attempt " + kind.attempt + " of " + kind.maxAttempts + ", " + invalidation;
                    try {
                        invalidatedPreparationFailure(rig, kind, invalidation, label);
                    } catch (AssertionError | RuntimeException failure) {
                        failures.add(label + "\n" + failure.getMessage());
                    }
                }
            }
            if (!failures.isEmpty()) {
                throw new AssertionError(failures.size() + " invalidated preparation scenario(s) failed:\n\n"
                        + String.join("\n\n", failures));
            }
        }
    }

    /** Control: the owner of an intact claim is permitted, so the failure is charged or reported as always. */
    private static void permittedPreparationFailure(Rig rig, Kind kind) {
        String label = kind + " at attempt " + kind.attempt + ", permitted";
        Visit visit = rig.startBounded("failed-" + kind.name().toLowerCase(Locale.ROOT) + "-permitted");
        rig.replies.outcomes.clear();

        long row = rig.publishReserved(visit, Tuning.undecodable(kind.attempt, kind.maxAttempts));
        rig.awaitEvents(row, 1);

        assertThat(rig.probe.calls(visit.reference()))
                .as(label + ": nothing reaches the service")
                .isZero();
        assertThat(rig.controls.authorizations(visit.handle()))
                .as(label + ": one permission")
                .singleElement()
                .satisfies(authorization -> assertThat(authorization.permit()).isEqualTo(Permit.SEND));
        RowState state = rig.row(row);
        if (kind == Kind.NONFINAL) {
            assertThat(state.state()).as(label + ": the row").isEqualTo("PENDING");
            assertThat(state.attempt()).as(label + ": charged once").isEqualTo(kind.attempt + 1);
            assertThat(rig.controls.outcomeCalls(visit.handle()))
                    .as(label + ": no report")
                    .isZero();
            assertEvent(
                    rig.events.of(row).getFirst(),
                    OutboxPublishOutcome.RETRYABLE_FAILURE,
                    OutboxEntryDisposition.RETRY_SCHEDULED);
        } else {
            assertThat(rig.controls.outcomeCalls(visit.handle()))
                    .as(label + ": one report")
                    .isEqualTo(1);
            assertThat(rig.controls.outcomes(visit.handle())).singleElement().satisfies(outcome -> {
                assertThat(outcome).as(label + ": a failure").isInstanceOf(OutboxOutcome.Failure.class);
                OutboxOutcome.Failure failure = (OutboxOutcome.Failure) outcome;
                assertThat(failure.kind()).isEqualTo(OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED);
                assertThat(failure.attempts()).isEqualTo(kind.attempt + 1);
                assertThat(failure.entryId()).isEqualTo(row);
                assertThat(failure.handle()).isEqualTo(visit.handle());
            });
            // The report counts this attempt (attempts=3); the native dead letter only settles the state and
            // leaves the stored counter at the claimed value, because only a scheduled retry writes it.
            assertThat(state.state()).as(label + ": the row").isEqualTo("DEAD_LETTER");
            assertThat(state.attempt())
                    .as(label + ": the native dead letter leaves the stored attempt as claimed")
                    .isEqualTo(kind.attempt);
            OutboxPublishCompletedEvent event = rig.events.of(row).getFirst();
            assertThat(event.outcome())
                    .as(label + ": the native outcome is a retryable failure")
                    .isEqualTo(OutboxPublishOutcome.RETRYABLE_FAILURE);
            assertThat(event.disposition())
                    .as(label + ": the native disposition is a dead letter")
                    .isEqualTo(OutboxEntryDisposition.DEAD_LETTERED);
            assertThat(event.dispositionRecorded())
                    .as(label + ": the dead letter is recorded")
                    .isTrue();
            assertThat(event.attempt())
                    .as(label + ": the event carries the claimed attempt count")
                    .isEqualTo(kind.attempt);
            rig.until(label + ": the failure to be recorded", () -> rig.signals(visit) == 1);
            assertThat(rig.replies.outcomes).containsExactly(ReplyOutcomeObserver.Outcome.RECORDED);
        }
        rig.exec("DELETE FROM outbox WHERE id = $1", row);
    }

    private static void invalidatedPreparationFailure(Rig rig, Kind kind, Invalidation invalidation, String label) {
        Visit visit = rig.startBounded("failed-" + kind.name().toLowerCase(Locale.ROOT) + "-"
                + invalidation.name().toLowerCase(Locale.ROOT).replace('_', '-'));
        String reference = visit.reference();
        rig.replies.outcomes.clear();
        Controls.Gate gate = rig.controls.pauseAuthorization(visit.handle());
        long row = -1;
        try {
            row = rig.publishReserved(visit, Tuning.undecodable(kind.attempt, kind.maxAttempts));
            long entry = row;
            rig.until(
                    "the failed preparation to pause before its permission, or to be charged or reported",
                    () -> gate.arrivals() > 0
                            || !rig.events.of(entry).isEmpty()
                            || rig.controls.outcomeCalls(visit.handle()) > 0
                            || rig.probe.calls(reference) > 0);
            assertThat(gate.arrivals())
                    .as(label + ": a failed preparation asks for a permission before it is charged or reported")
                    .isEqualTo(1);
            UUID stale = gate.generation(0);
            RowState held = rig.row(row);
            assertThat(held.state()).as(label + ": the paused claim").isEqualTo("PROCESSING");
            assertThat(held.generation()).isEqualTo(stale);
            assertThat(held.attempt()).isEqualTo(kind.attempt);
            assertThat(rig.events.of(row))
                    .as(label + ": nothing is settled while the permission is outstanding")
                    .isEmpty();
            assertThat(rig.controls.outcomeCalls(visit.handle()))
                    .as(label + ": nothing is reported while the permission is outstanding")
                    .isZero();

            rig.invalidate(row, invalidation);
            JsonObject recovered = rig.snapshot(row);
            assertThat(rig.row(row).generation())
                    .as(label + ": the claim of the paused owner is gone")
                    .isNotEqualTo(stale);
            gate.release();
            rig.awaitEvents(row, 1);

            // Then the permission is LOST, so nothing is charged, reported, sent or written
            assertThat(rig.controls.outcomeCalls(visit.handle()))
                    .as(label + ": no outcome call reached the consumer")
                    .isZero();
            assertThat(rig.probe.calls(reference))
                    .as(label + ": nothing is sent")
                    .isZero();
            assertThat(rig.controls.authorizations(visit.handle()))
                    .as(label + ": one permission, asked on the stale claim")
                    .singleElement()
                    .satisfies(authorization -> {
                        assertThat(authorization.permit())
                                .as(label + ": the permit")
                                .isEqualTo(Permit.LOST);
                        assertThat(authorization.generation()).isEqualTo(stale);
                    });
            assertThat(rig.snapshot(row))
                    .as(label + ": the row is unchanged: no charge, no failure, no settlement")
                    .isEqualTo(recovered);
            assertThat(rig.row(row).attempt()).as(label + ": no charge").isEqualTo(kind.attempt);
            assertLost(rig.events.of(row).getFirst(), kind.attempt, label);
            assertThat(rig.events.of(row)).as(label + ": one observer event").hasSize(1);
            assertThat(rig.signals(visit))
                    .as(label + ": no outcome was recorded")
                    .isZero();
            assertThat(rig.replies.outcomes)
                    .as(label + ": no outcome was reported")
                    .isEmpty();

            // And the slot went back
            // The workflow reference starts with hold-, which would park an ordinary row for a day.
            String siblingReference = "sibling-" + reference;
            long sibling = rig.publishOrdinary(siblingReference);
            rig.until(label + ": the sibling to be delivered", () -> "PUBLISHED"
                    .equals(rig.row(sibling).state()));
            assertThat(rig.probe.calls(siblingReference))
                    .as(label + ": the freed slot delivered the ordinary sibling once")
                    .isEqualTo(1);
        } finally {
            gate.release();
            if (row >= 0) {
                rig.exec("DELETE FROM outbox WHERE id = $1", row);
            }
        }
    }

    // --- The final clock read ---

    /**
     * The fault met the last statement of the check: the clock read followed a row lock in the same transaction, the
     * database never saw a commit, and nothing was applied.
     */
    private static void assertClockReadInterrupted(
            Rig rig, String label, int clockResetsBefore, int commitRequestsBefore, List<String> journal) {
        assertThat(rig.proxy.clockReadResets())
                .as(label + ": the connection was reset at the clock read")
                .isEqualTo(clockResetsBefore + 1);
        assertThat(rig.proxy.commitRequests())
                .as(label + ": the transaction never sent a commit")
                .isEqualTo(commitRequestsBefore);
        List<String> normalized = journal.stream()
                .map(statement -> statement.strip().toUpperCase(Locale.ROOT))
                .toList();
        assertThat(normalized).as(label + ": the check reached the database").isNotEmpty();
        assertThat(normalized.getLast())
                .as(label + ": the last statement the proxy read was the clock read")
                .isEqualTo("SELECT CLOCK_TIMESTAMP() AS SAMPLED_AT");
        assertThat(normalized)
                .as(label + ": the clock read followed the row lock of the same transaction")
                .anyMatch(statement -> statement.contains("FOR UPDATE") && statement.contains("OUTBOX"));
        assertThat(normalized.stream().filter(statement -> statement.startsWith("COMMIT")))
                .as(label + ": no commit statement")
                .isEmpty();
    }

    // --- Shared assertions ---

    /** The entry is back in the queue, unclaimed, uncharged and deferred, and reported to nobody. */
    private static void assertDeferredWithoutCharge(Rig rig, long row, Visit visit, String label) {
        RowState state = rig.row(row);
        assertThat(state.attempt()).as(label + ": the bounded attempt").isZero();
        assertThat(state.state()).as(label + ": the bounded row").isEqualTo("PENDING");
        assertThat(state.claimedBy()).as(label + ": the bounded claim").isNull();
        assertThat(state.generation())
                .as(label + ": the bounded claim generation")
                .isNull();
        assertThat(state.skipReason()).as(label + ": the bounded skip").isNull();
        assertThat(state.deferred()).as(label + ": the bounded row waits").isTrue();
        assertEvent(rig.events.of(row).getFirst(), OutboxPublishOutcome.UNRESOLVABLE, OutboxEntryDisposition.DEFERRED);
        assertThat(rig.signals(visit)).as(label + ": no outcome was recorded").isZero();
        assertThat(rig.replies.outcomes).as(label + ": no outcome was reported").isEmpty();
    }

    private static void assertEvent(
            OutboxPublishCompletedEvent event, OutboxPublishOutcome outcome, OutboxEntryDisposition disposition) {
        assertThat(event.outcome()).isEqualTo(outcome);
        assertThat(event.disposition()).isEqualTo(disposition);
        assertThat(event.dispositionRecorded()).isTrue();
    }

    // --- The decorated consumer ---

    /** How the awaits of a handle breaks. */
    private enum AwaitsFault {
        /** It throws. */
        THROWS,
        /** It returns a failed future. */
        FAILS,
        /** It returns no future. */
        NULL_FUTURE,
        /** It returns a future with no value. */
        NULL_VALUE
    }

    /** One permission check as the relay's reserved handler asked for it. */
    private record Authorization(UUID generation, Permit permit, Throwable failure, long order) {}

    /**
     * The consumer the actual service handler is built with: the actual reply consumer over a pool that runs through
     * the proxy for the permission check, and over a direct pool for the lookup and recorded outcome. It
     * breaks the awaits of chosen handles, and arms a transport fault of a chosen handle once its awaits succeeded, so
     * that the fault meets the permission transaction and not the lookup before it.
     */
    static final class Controls implements DeadlineConsumer {
        private final DeadlineConsumer permission;
        private final OutboxOutcomeConsumer outcomes;
        private final HandoffPgProxy proxy;
        private final ConcurrentMap<String, AwaitsFault> awaitsFaults = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, HandoffPgProxy.Fault> transportFaults = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, AtomicInteger> awaitsCalls = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, List<Authorization>> authorizations = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, List<OutboxOutcome>> reported = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, Gate> gates = new ConcurrentHashMap<>();

        /**
         * A pause of the permission check of one handle, immediately before the actual consumer is asked. It records
         * the generation of every claim that arrives and holds each arrival until it is released.
         */
        final class Gate {
            private final String handle;
            private final Promise<Void> released = Promise.promise();
            private final List<UUID> generations = new CopyOnWriteArrayList<>();

            private Gate(String handle) {
                this.handle = handle;
            }

            /** The number of claims that reached the gate. */
            int arrivals() {
                return generations.size();
            }

            /** The generation of the claim that arrived at the given position. */
            UUID generation(int index) {
                return generations.get(index);
            }

            /** Lets every held and every later arrival through, and removes the gate. Safe to repeat. */
            void release() {
                gates.remove(handle, this);
                released.tryComplete();
            }
        }

        Controls(DeadlineConsumer permission, OutboxOutcomeConsumer outcomes, HandoffPgProxy proxy) {
            this.permission = permission;
            this.outcomes = outcomes;
            this.proxy = proxy;
        }

        void breakAwaits(String handle, AwaitsFault fault) {
            awaitsFaults.put(handle, fault);
        }

        void breakTransport(String handle, HandoffPgProxy.Fault fault) {
            transportFaults.put(handle, fault);
        }

        /** Ends every fault of the handle and, when it had a transport fault, heals the proxy. */
        void repair(String handle) {
            awaitsFaults.remove(handle);
            if (transportFaults.remove(handle) != null) {
                proxy.recover();
            }
        }

        int awaitsCalls(String handle) {
            AtomicInteger count = awaitsCalls.get(handle);
            return count == null ? 0 : count.get();
        }

        List<Authorization> authorizations(String handle) {
            return List.copyOf(authorizations.getOrDefault(handle, List.of()));
        }

        /** Every permission check that returned, whatever its handle, oldest first. */
        List<Authorization> allAuthorizations() {
            return authorizations.values().stream()
                    .flatMap(List::stream)
                    .sorted(Comparator.comparingLong(Authorization::order))
                    .toList();
        }

        /** Holds the next permission checks of the handle immediately before the actual consumer is asked. */
        Gate pauseAuthorization(String handle) {
            Gate gate = new Gate(handle);
            gates.put(handle, gate);
            return gate;
        }

        /** Lets every held permission check through, so that no claim is left waiting when the rig ends. */
        void releaseGates() {
            gates.values().forEach(Gate::release);
        }

        /** The outcomes the handler reported for the handle, counted at the consumer and independent of recording. */
        List<OutboxOutcome> outcomes(String handle) {
            return List.copyOf(reported.getOrDefault(handle, List.of()));
        }

        int outcomeCalls(String handle) {
            return outcomes(handle).size();
        }

        @Override
        public Future<Boolean> awaits(String handle) {
            awaitsCalls.computeIfAbsent(handle, ignored -> new AtomicInteger()).incrementAndGet();
            AwaitsFault fault = awaitsFaults.get(handle);
            if (fault != null) {
                switch (fault) {
                    case THROWS -> throw new IllegalStateException("the awaits threw");
                    case FAILS -> {
                        return Future.failedFuture(new IllegalStateException("the awaits failed"));
                    }
                    case NULL_FUTURE -> {
                        return null;
                    }
                    case NULL_VALUE -> {
                        return Future.succeededFuture(null);
                    }
                }
            }
            return outcomes.awaits(handle).andThen(result -> {
                if (result.succeeded() && Boolean.TRUE.equals(result.result())) {
                    HandoffPgProxy.Fault armed = transportFaults.get(handle);
                    if (armed != null) {
                        proxy.arm(armed);
                    }
                }
            });
        }

        @Override
        public Future<Permit> authorize(String handle, DeadlineClaim claim) {
            UUID generation = claim.generation();
            Gate gate = gates.get(handle);
            Future<Permit> asked;
            if (gate == null) {
                asked = permission.authorize(handle, claim);
            } else {
                gate.generations.add(generation);
                asked = gate.released.future().compose(ignored -> permission.authorize(handle, claim));
            }
            return asked.andThen(result -> authorizations
                    .computeIfAbsent(handle, ignored -> new CopyOnWriteArrayList<>())
                    .add(new Authorization(
                            generation,
                            result.succeeded() ? result.result() : null,
                            result.cause(),
                            LEDGER.incrementAndGet())));
        }

        @Override
        public Future<Void> onOutcome(OutboxOutcome outcome) {
            reported.computeIfAbsent(outcome.handle(), ignored -> new CopyOnWriteArrayList<>())
                    .add(outcome);
            return outcomes.onOutcome(outcome);
        }
    }

    // --- The service, the observers and the definitions ---

    record Start(String reference) {}

    record State(String reference, String result) {}

    record Reply(String value) {}

    interface Contract {}

    interface Parcels {
        Future<Reply> track(Start request, DispatchDeadline deadline);

        Future<Reply> ordinary(Start request);
    }

    /** The service behind both targets: counts every call by its reference and keeps the timing it received. */
    @Singleton
    static final class Probe implements Parcels {
        private final ConcurrentMap<String, AtomicInteger> calls = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, List<DispatchDeadline>> deadlines = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, List<Long>> orders = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, IntFunction<Future<Reply>>> scripts = new ConcurrentHashMap<>();
        private final AtomicInteger boundedCalls = new AtomicInteger();

        @Inject
        Probe() {}

        /** Answers the numbered calls of the reference as the script says, instead of with a reply. */
        void script(String reference, IntFunction<Future<Reply>> script) {
            scripts.put(reference, script);
        }

        /** The calls of the bounded operation, whatever their reference. */
        int boundedCalls() {
            return boundedCalls.get();
        }

        /** When each call of the reference reached the service, on the clock of the whole proof. */
        List<Long> callOrders(String reference) {
            return List.copyOf(orders.getOrDefault(reference, List.of()));
        }

        int calls(String reference) {
            AtomicInteger count = calls.get(reference);
            return count == null ? 0 : count.get();
        }

        List<DispatchDeadline> deadlines(String reference) {
            return List.copyOf(deadlines.getOrDefault(reference, List.of()));
        }

        @Override
        public Future<Reply> track(Start request, DispatchDeadline deadline) {
            int number = calls.computeIfAbsent(request.reference(), ignored -> new AtomicInteger())
                    .incrementAndGet();
            orders.computeIfAbsent(request.reference(), ignored -> new CopyOnWriteArrayList<>())
                    .add(LEDGER.incrementAndGet());
            boundedCalls.incrementAndGet();
            if (deadline != null) {
                deadlines
                        .computeIfAbsent(request.reference(), ignored -> new CopyOnWriteArrayList<>())
                        .add(deadline);
            }
            IntFunction<Future<Reply>> script = scripts.get(request.reference());
            if (script != null) {
                return script.apply(number);
            }
            return Future.succeededFuture(new Reply("tracked-" + request.reference()));
        }

        @Override
        public Future<Reply> ordinary(Start request) {
            calls.computeIfAbsent(request.reference(), ignored -> new AtomicInteger())
                    .incrementAndGet();
            return Future.succeededFuture(new Reply("ordinary-" + request.reference()));
        }
    }

    /** Keeps what the relay's observers were told, by entry. */
    @Singleton
    static final class Events implements OutboxPublishObserver {
        private final ConcurrentMap<Long, List<OutboxPublishCompletedEvent>> byEntry = new ConcurrentHashMap<>();

        @Inject
        Events() {}

        @Override
        public void onPublishCompleted(OutboxPublishCompletedEvent event, OutboxEnvelope envelope) {
            byEntry.computeIfAbsent(envelope.entryId(), ignored -> new CopyOnWriteArrayList<>())
                    .add(event);
        }

        List<OutboxPublishCompletedEvent> of(long entryId) {
            return byEntry.getOrDefault(entryId, List.of());
        }
    }

    /** Keeps the reply outcomes the consumer reported. */
    @Singleton
    static final class Replies implements ReplyOutcomeObserver {
        final List<Outcome> outcomes = new CopyOnWriteArrayList<>();

        @Inject
        Replies() {}

        @Override
        public void onOutcome(Outcome outcome) {
            outcomes.add(outcome);
        }
    }

    /** One workflow that calls one target and waits for its reply with every route. */
    static final class CallDefinition implements WorkflowDefinition<State, Contract> {
        private final String id;
        private final String target;

        CallDefinition(String id, String target) {
            this.id = id;
            this.target = target;
        }

        @Override
        public Class<Contract> contract() {
            return Contract.class;
        }

        @Override
        public Class<State> stateType() {
            return State.class;
        }

        @Override
        public String definitionId() {
            return id;
        }

        @Override
        public long definitionVersion() {
            return 1;
        }

        @Override
        public void define(WorkflowBuilder<State> wf) {
            wf.init(Start.class, start -> new State(start.reference(), null)).initialStep("call");
            wf.call("call", target, state -> new Start(state.reference()))
                    .onReply(Reply.class, (state, reply) -> new State(state.reference(), reply.value()))
                    .toStepOnReply("done")
                    .onFailure((state, failure) ->
                            new State(state.reference(), failure.reason() + ":" + failure.attempts()))
                    .toStepOnFailure("failed")
                    .timeoutAfter(Duration.ofHours(1))
                    .onTimeout(state -> new State(state.reference(), "timeout"))
                    .toStepOnTimeout("timed");
            wf.complete("done");
            wf.complete("failed");
            wf.complete("timed");
        }
    }

    // --- The application graph ---

    /**
     * What a relay, an executor and the service layer need, with the actual service handler and its reserved companion
     * from the service module, and with the consumer supplied by {@link Wiring}.
     */
    @Module(
            includes = {
                ConfigParsingModule.class,
                DeployerModule.class,
                CoreLifecycleStepsModule.class,
                DispatchModule.class,
                TransactionalMessagingPostgresqlModule.class,
                TransactionalMessagingServiceModule.class,
                WorkflowPostgresqlModule.class,
                WorkflowDefinitionsConfigModule.class,
                WorkflowExecutorConfigModule.class,
                WorkflowSchemaModule.class,
                CronPersistenceModule.class,
                JobPostgresqlModule.class
            })
    abstract static class Base {

        @Provides
        @Singleton
        static Clock clock() {
            return Clock.systemUTC();
        }

        @Provides
        @Singleton
        static PgDbExceptionMapper pgDbExceptionMapper() {
            return new PgDbExceptionMapper();
        }

        @Provides
        @Singleton
        static WorkflowPlanValidator planValidator() {
            return new WorkflowPlanValidator(new DefaultRaceSafetyTargetRegistry(Set.of()));
        }

        @Provides
        @Singleton
        static JsonProfileRegistry profileRegistry() {
            return new DefaultJsonProfileRegistry(Set.of());
        }

        @Provides
        static JsonConfig jsonConfig() {
            return JsonConfig.defaults();
        }

        @Provides
        @IntoSet
        @WorkflowRecorders
        @Singleton
        static WorkflowSideEffectRecorder<SqlClient> eventRecorder() {
            return new WorkflowSideEffectRecorder<>() {
                @Override
                public IntentKind kind() {
                    return IntentKind.WORKFLOW_EVENT;
                }

                @Override
                public Future<RecorderResult> record(WorkflowSideEffectIntent intent, SqlClient transaction) {
                    return Future.succeededFuture(RecorderResult.empty());
                }
            };
        }

        @Provides
        @Singleton
        @IntoSet
        @WorkflowRecorders
        static WorkflowSideEffectRecorder<SqlClient> outboxRecorder(OutboxSideEffectRecorder impl) {
            return impl;
        }
    }

    /** The service, the observers and the definitions of the proof. */
    @Module
    abstract static class Bindings {

        @Multibinds
        abstract Set<ReplyOutcomeObserver> replyObservers();

        @Provides
        @IntoSet
        static ReplyOutcomeObserver replyObserver(Replies replies) {
            return replies;
        }

        @Provides
        @IntoSet
        static OutboxPublishObserver publishObserver(Events events) {
            return events;
        }

        @Provides
        @IntoSet
        static WorkflowContributor definitions() {
            return registry -> {
                registry.register(new CallDefinition(TRACK_DEFINITION, TRACK));
                registry.register(new CallDefinition(ORDINARY_DEFINITION, ORDINARY));
            };
        }

        @Provides
        @IntoSet
        static ServiceContractContributor parcels(Probe probe) {
            return config -> List.of(ServiceContractEntries.deployable()
                    .contract(Parcels.class)
                    .serviceInstance(probe)
                    .name("handoff")
                    .operation("track")
                    .method(method("track", Start.class, DispatchDeadline.class))
                    .payloadType(Start.class)
                    .returnType(Reply.class)
                    .param("payload", ParamSource.PAYLOAD, Start.class)
                    .param("deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .done()
                    .operation("ordinary")
                    .method(method("ordinary", Start.class))
                    .payloadType(Start.class)
                    .returnType(Reply.class)
                    .param("payload", ParamSource.PAYLOAD, Start.class)
                    .done()
                    .deploymentOptions(config, "services", "handoff")
                    .build());
        }

        private static Method method(String name, Class<?>... parameters) {
            try {
                return Parcels.class.getMethod(name, parameters);
            } catch (NoSuchMethodException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    /** Supplies the consumer, built over the pools the test chose. */
    @Module
    static final class Wiring {
        private final Pool permissionPool;
        private final HandoffPgProxy proxy;

        Wiring(Pool permissionPool, HandoffPgProxy proxy) {
            this.permissionPool = permissionPool;
            this.proxy = proxy;
        }

        @Provides
        @Singleton
        Controls controls(
                Provider<RelayedSignals<SqlClient>> signals,
                Pool pool,
                Vertx vertx,
                InboundExecutionContextScope scope,
                Set<ReplyOutcomeObserver> observers,
                ContextHolder holder,
                Optional<WorkflowRecordingConfig> recording) {
            WorkflowRecordingConfig config = recording.orElseGet(WorkflowRecordingConfig::defaults);
            DeadlineConsumer permission =
                    HandoffConsumerFactory.create(signals, permissionPool, vertx, scope, observers, holder, config);
            DeadlineConsumer outcomes =
                    HandoffConsumerFactory.create(signals, pool, vertx, scope, observers, holder, config);
            return new Controls(permission, outcomes, proxy);
        }

        @Provides
        static OutboxOutcomeConsumer outcomeConsumer(Controls controls) {
            return controls;
        }
    }

    @Singleton
    @Component(modules = {VertxModule.class, Base.class, Bindings.class, RelayGraph.Infrastructure.class, Wiring.class})
    interface HandoffGraph extends RelayGraph.Graph {
        Controls controls();

        Probe probe();

        Events events();

        Replies replies();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            Builder wiring(Wiring module);

            HandoffGraph build();
        }
    }

    // --- The rig ---

    /** One open workflow instance with its reply wait and its parked ordinary row. */
    private record Visit(WorkflowInstanceId instance, UUID waitId, String handle, String reference, long parkedRow) {}

    /** What the entry is stored with instead of what the guarded write made it. */
    private record Tuning(JsonObject payload, int attempt, int maxAttempts) {

        /** A payload the operation cannot decode, at the given attempt of the given limit. */
        static Tuning undecodable(int attempt, int maxAttempts) {
            return new Tuning(UNDECODABLE.copy(), attempt, maxAttempts);
        }

        /** A payload the operation can decode, at the given attempt of the given limit. */
        static Tuning decodable(String reference, int attempt, int maxAttempts) {
            return new Tuning(new JsonObject().put("reference", reference), attempt, maxAttempts);
        }
    }

    /** What a test reads of an outbox row. */
    private record RowState(
            String state,
            int attempt,
            String claimedBy,
            UUID generation,
            String skipReason,
            String lastError,
            boolean deferred) {}

    /**
     * One application with its relay, its executor, the proxy and the permission pool, over a migrated database.
     * Closing it ends the application, the pools and the proxy and removes the parking trigger and every row.
     */
    private static final class Rig implements AutoCloseable {
        final PostgresContainer db;
        final HandoffPgProxy proxy;
        final Pool pool;
        final Pool permissionPool;
        final HandoffGraph graph;
        final VertiqueApplicationHandle<?> application;
        final Controls controls;
        final Probe probe;
        final Events events;
        final Replies replies;
        private final Vertx vertx;
        private final AtomicInteger sequence = new AtomicInteger();

        Rig(Vertx vertx, PostgresContainer db) throws Exception {
            this.vertx = vertx;
            this.db = db;
            DbPoolConfig config = db.toPoolConfig();
            proxy = new HandoffPgProxy(config.host(), config.port());
            PgConnectOptions direct = RelayGraph.options(db);
            pool = RelayGraph.pool(vertx, config, direct);
            PgConnectOptions throughProxy = RelayGraph.options(db);
            throughProxy.setHost("127.0.0.1");
            throughProxy.setPort(proxy.port());
            throughProxy.addProperty("application_name", APPLICATION);
            // Every statement is parsed again, so that the journal of the proxy lists every statement of a check.
            throughProxy.setCachePreparedStatements(false);
            NetClientOptions network = new NetClientOptions()
                    .setConnectTimeout(1_000)
                    .setIdleTimeoutUnit(TimeUnit.MILLISECONDS)
                    .setReadIdleTimeout(1_500);
            permissionPool = PgBuilder.pool()
                    .with(network)
                    .with(new PoolOptions()
                            .setMaxSize(1)
                            .setConnectionTimeoutUnit(TimeUnit.MILLISECONDS)
                            .setConnectionTimeout(3_000))
                    .connectingTo(throughProxy)
                    .using(vertx)
                    .build();
            parkOrdinaryStarts();

            JsonObject appConfig = RelayGraph.config(null);
            appConfig
                    .getJsonObject("inboxOutbox")
                    .getJsonObject("relay")
                    .put("batchSize", 1)
                    .put("instances", 1)
                    .put("leaseTimeoutMs", 120_000)
                    .put("backoffBaseDelayMs", 600_000)
                    .put("backoffMaxDelayMs", 600_000);
            appConfig.put("services", new JsonObject().put("sendTimeoutMs", 10_000));
            graph = DaggerHandoffTransportChecks_HandoffGraph.builder()
                    .vertxModule(new VertxModule(vertx, appConfig))
                    .infrastructure(new RelayGraph.Infrastructure(pool, direct))
                    .wiring(new Wiring(permissionPool, proxy))
                    .build();
            controls = graph.controls();
            probe = graph.probe();
            events = graph.events();
            replies = graph.replies();
            VertiqueApplicationHandle<?> started;
            try {
                started = await(RelayGraph.start(vertx, graph));
            } catch (RuntimeException | Error failure) {
                closeResources();
                throw failure;
            }
            application = started;
        }

        // --- Visits ---

        /**
         * Starts a workflow whose ordinary row is parked by the trigger, so that the test arms its faults before any
         * relay can claim it.
         */
        Visit start(String definition, String reference) {
            WorkflowInstanceId id = await(pool.withTransaction(tx -> graph.transactionalOperations()
                    .start(
                            new StartCommand(
                                    definition,
                                    Contract.class.getName(),
                                    new Start(reference),
                                    reference + "-" + sequence.incrementAndGet(),
                                    null,
                                    null,
                                    null,
                                    null,
                                    null),
                            tx)));
            until("the ordinary workflow row to be parked", () -> !rows(
                            "SELECT id FROM outbox WHERE headers->>'x-workflow-id' = $1",
                            id.value().toString())
                    .isEmpty());
            Row parked = rows(
                            "SELECT id, metadata FROM outbox WHERE headers->>'x-workflow-id' = $1",
                            id.value().toString())
                    .getFirst();
            Object metadata = parked.getValue("metadata");
            JsonObject json = metadata instanceof JsonObject object ? object : new JsonObject(String.valueOf(metadata));
            String handle =
                    json.getJsonObject("delivery").getJsonObject("reply").getString("handle");
            UUID waitId = UUID.fromString(handle.substring(handle.indexOf(':') + 1));
            return new Visit(id, waitId, handle, reference, parked.getLong("id"));
        }

        /** A visit whose reply wait has no ordinary row: the bounded entry is published for it afterwards. */
        Visit startBounded(String label) {
            Visit visit = start(TRACK_DEFINITION, "hold-" + label);
            exec("DELETE FROM outbox WHERE id = $1", visit.parkedRow());
            return visit;
        }

        /**
         * Publishes the bounded entry of the visit and stores its cutoff on the wait in the same transaction, so that
         * the relay never sees one without the other.
         */
        long publishReserved(Visit visit) {
            return publishReserved(visit, null);
        }

        /**
         * Publishes the bounded entry as {@link #publishReserved(Visit)} does and, in the same transaction, replaces
         * its stored payload and attempt counters, so that the relay never sees the entry as the guarded write made
         * it.
         */
        long publishReserved(Visit visit, Tuning tuning) {
            OutboxEntry entry = draft(RESERVED, TRACK, visit.reference())
                    .reply(new OutboxReplyControl(visit.handle(), false))
                    .build();
            Instant cutoff =
                    Instant.ofEpochSecond(rows("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint AS now")
                                    .getFirst()
                                    .getLong("now")
                            + 3600);
            DeadlineOutbox deadlines = (DeadlineOutbox) graph.outboxService();
            DeadlineWrite write = await(inTransaction(tx -> deadlines
                    .publishBefore(tx, entry, cutoff, Duration.ofMinutes(30))
                    .map(Optional::orElseThrow)
                    .compose(admitted -> tuning == null
                            ? Future.<DeadlineWrite>succeededFuture(admitted)
                            : tx.preparedQuery("UPDATE outbox SET payload = $2, attempt = $3, max_attempts = $4"
                                            + " WHERE id = $1")
                                    .execute(Tuple.of(
                                            admitted.entryId(),
                                            tuning.payload(),
                                            tuning.attempt(),
                                            tuning.maxAttempts()))
                                    .map(updated -> admitted))
                    .compose(admitted -> tx.preparedQuery(
                                    "UPDATE workflow_signal_waits SET reply_expires_at = $2 WHERE wait_id = $1")
                            .execute(Tuple.of(
                                    visit.waitId(), admitted.expiresAt().atOffset(ZoneOffset.UTC)))
                            .map(updated -> {
                                if (updated.rowCount() != 1) {
                                    throw new IllegalStateException("The wait of the visit is gone");
                                }
                                return admitted;
                            }))));
            return write.entryId();
        }

        long publishOrdinary(String reference) {
            OutboxService service = graph.outboxService();
            OutboxEntry entry =
                    draft(DestinationType.SERVICE, ORDINARY, reference).build();
            return await(inTransaction(tx -> service.publish(tx, entry)));
        }

        private static OutboxEntry.OutboxEntryBuilder draft(DestinationType type, String target, String reference) {
            return OutboxEntry.builder()
                    .aggregateType("WorkflowInstance")
                    .aggregateId(reference)
                    .eventType(target.equals(TRACK) ? "track" : "ordinary")
                    .destinationType(type)
                    .destination(target)
                    .payload(Map.of("reference", reference))
                    .headers(Map.of("x-app", "1"))
                    .scopeKey("tenant-a");
        }

        /** Runs the work in one transaction on a fresh duplicated context with an ambient scope, as a producer would. */
        private <T> Future<T> inTransaction(Function<SqlConnection, Future<T>> work) {
            io.vertx.core.Promise<T> result = io.vertx.core.Promise.promise();
            ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
            duplicate.runOnContext(ignored -> {
                ContextHolder.Scope ambient =
                        graph.contextHolder().bind(ScopeContext.class, new ScopeContext(new ScopeKey("acme")));
                try {
                    pool.<T>withTransaction(connection -> {
                                try {
                                    return work.apply(connection);
                                } catch (Throwable failure) {
                                    return Future.failedFuture(failure);
                                }
                            })
                            .eventually(() -> {
                                ambient.close();
                                return Future.succeededFuture();
                            })
                            .onComplete(result);
                } catch (Throwable failure) {
                    ambient.close();
                    result.tryFail(failure);
                }
            });
            return result.future();
        }

        // --- Time ---

        void release(long row) {
            makeDue(row);
        }

        /** Makes the entry claimable now, as the end of its backoff would. */
        void makeDue(long row) {
            exec("UPDATE outbox SET available_at = clock_timestamp() WHERE id = $1", row);
        }

        /**
         * Moves the admission, the expiry and the stored cutoff two hours back together, so that the entry and its wait
         * agree on a cutoff that has passed, and makes the entry claimable now.
         */
        void expire(long row, Visit visit) {
            await(pool.withTransaction(tx -> tx.preparedQuery(
                            "UPDATE workflow_signal_waits SET reply_expires_at = reply_expires_at - interval '2 hours'"
                                    + " WHERE wait_id = $1")
                    .execute(Tuple.of(visit.waitId()))
                    .compose(ignored -> tx.preparedQuery(
                                    "UPDATE outbox SET admitted_at = admitted_at - interval '2 hours',"
                                            + " expires_at = expires_at - interval '2 hours',"
                                            + " available_at = clock_timestamp() WHERE id = $1")
                            .execute(Tuple.of(row)))
                    .<Void>mapEmpty()));
        }

        // --- Reading ---

        RowState row(long id) {
            Row row = rows(
                            "SELECT state, attempt, claimed_by, claim_generation, skip_reason, last_error,"
                                    + " available_at > clock_timestamp() + interval '30 seconds' AS deferred"
                                    + " FROM outbox WHERE id = $1",
                            id)
                    .getFirst();
            return new RowState(
                    row.getString("state"),
                    row.getInteger("attempt"),
                    row.getString("claimed_by"),
                    row.getUUID("claim_generation"),
                    row.getString("skip_reason"),
                    row.getString("last_error"),
                    row.getBoolean("deferred"));
        }

        /** The whole stored row, so that a test can prove that nothing wrote it. */
        JsonObject snapshot(long id) {
            Object stored = rows("SELECT to_jsonb(o) AS stored FROM outbox o WHERE o.id = $1", id)
                    .getFirst()
                    .getValue("stored");
            return stored instanceof JsonObject object ? object : new JsonObject(String.valueOf(stored));
        }

        /**
         * Invalidates the claim of a processing row as the actor named would, in one statement. A recovered row is
         * also made not due for a day, so that no relay claims it again before the test says so.
         */
        void invalidate(long id, Invalidation how) {
            String sql =
                    switch (how) {
                        case MAINTENANCE ->
                            "UPDATE outbox SET state = 'PENDING', claimed_at = NULL, claimed_by = NULL,"
                                    + " claim_generation = NULL, available_at = clock_timestamp() + interval '1 day',"
                                    + " updated_at = NOW() WHERE id = $1 AND state = 'PROCESSING'";
                        case PEER_CLAIM ->
                            "UPDATE outbox SET claimed_by = 'peer-relay', claim_generation = gen_random_uuid(),"
                                    + " claimed_at = clock_timestamp(), updated_at = NOW()"
                                    + " WHERE id = $1 AND state = 'PROCESSING'";
                        case NEW_GENERATION ->
                            "UPDATE outbox SET claim_generation = gen_random_uuid(), claimed_at = clock_timestamp(),"
                                    + " updated_at = NOW() WHERE id = $1 AND state = 'PROCESSING'";
                    };
            int changed = await(pool.preparedQuery(sql).execute(Tuple.of(id))).rowCount();
            if (changed != 1) {
                throw new AssertionError("The claim was gone before the test invalidated it (" + how + ")");
            }
        }

        /** Holds the lock of an outbox row on a connection of its own until closed. */
        RowHold holdRow(long id) {
            return new RowHold(id);
        }

        /**
         * The sessions of the permission pool that wait for a row lock while they already hold an instance execution
         * lock; for a transaction-level lock, one transaction took the instance lock first and then asks for the row.
         */
        int permissionWaitsForRowAfterInstanceLock() {
            return rows(
                            "SELECT count(*) AS n FROM pg_stat_activity a JOIN pg_locks w ON w.pid = a.pid"
                                    + " WHERE a.application_name = $1 AND NOT w.granted"
                                    + " AND w.locktype IN ('transactionid', 'tuple')"
                                    + " AND EXISTS (SELECT 1 FROM pg_locks h WHERE h.pid = a.pid"
                                    + " AND h.locktype = 'advisory' AND h.objsubid = 2 AND h.granted)",
                            APPLICATION)
                    .getFirst()
                    .getLong("n")
                    .intValue();
        }

        /** An open transaction that holds one outbox row. */
        final class RowHold implements AutoCloseable {
            private final SqlConnection connection;
            private Transaction transaction;
            private boolean closed;

            private RowHold(long id) {
                connection = await(pool.getConnection());
                try {
                    transaction = await(connection.begin());
                    await(connection
                            .preparedQuery("SELECT id FROM outbox WHERE id = $1 FOR UPDATE")
                            .execute(Tuple.of(id)));
                } catch (RuntimeException | Error failure) {
                    close();
                    throw failure;
                }
            }

            @Override
            public void close() {
                if (closed) {
                    return;
                }
                closed = true;
                try {
                    if (transaction != null) {
                        await(transaction.rollback());
                    }
                } finally {
                    await(connection.close());
                }
            }
        }

        UUID carrierOf(long id) {
            return rows("SELECT carrier_id FROM outbox WHERE id = $1", id)
                    .getFirst()
                    .getUUID("carrier_id");
        }

        int signals(Visit visit) {
            return rows(
                            "SELECT count(*) AS n FROM workflow_commands WHERE workflow_id = $1 AND kind = 'SIGNAL'",
                            visit.instance().value())
                    .getFirst()
                    .getLong("n")
                    .intValue();
        }

        /** The reply wait rows of the visit: one while the wait is present, none once it is closed. */
        int waitsOpen(Visit visit) {
            return rows("SELECT count(*) AS n FROM workflow_signal_waits WHERE wait_id = $1", visit.waitId())
                    .getFirst()
                    .getLong("n")
                    .intValue();
        }

        /** Whether a reply is committed for the wait of the visit. */
        boolean answered(Visit visit) {
            long committed = rows(
                            "SELECT count(*) AS n FROM workflow_dedup WHERE kind = 'correlated'"
                                    + " AND dedup_namespace = $1 AND key = $2 AND workflow_id = $3",
                            WorkflowDedupScopes.REPLY_NAMESPACE,
                            WorkflowDedupScopes.correlatedKey(visit.waitId().toString()),
                            visit.instance().value())
                    .getFirst()
                    .getLong("n");
            return committed > 0;
        }

        /** The states of the signal commands of the visit, oldest first. */
        List<String> signalStates(Visit visit) {
            return rows(
                            "SELECT state FROM workflow_commands WHERE workflow_id = $1 AND kind = 'SIGNAL'"
                                    + " ORDER BY seq",
                            visit.instance().value())
                    .stream()
                    .map(command -> command.getString("state"))
                    .toList();
        }

        /** Whether the cutoff of the entry is still ahead on the database clock. */
        boolean cutoffAhead(long id) {
            return rows("SELECT expires_at > clock_timestamp() AS ahead FROM outbox WHERE id = $1", id)
                    .getFirst()
                    .getBoolean("ahead");
        }

        /**
         * Keeps every signal command the instance of the visit records from becoming claimable for a day, so that the
         * engine cannot apply an answer that is committed while the hold is open.
         */
        SignalHold holdSignals(Visit visit) {
            return new SignalHold(visit);
        }

        /** The hold of the signal commands of one instance; closing it removes the trigger that keeps them back. */
        final class SignalHold implements AutoCloseable {
            private SignalHold(Visit visit) {
                try (Connection connection = ParcelFixture.connect(db);
                        Statement statement = connection.createStatement()) {
                    statement.execute("""
                            CREATE OR REPLACE FUNCTION handoff_hold_signal() RETURNS trigger LANGUAGE plpgsql AS $$
                            BEGIN
                                NEW.available_at := clock_timestamp() + interval '1 day';
                                RETURN NEW;
                            END $$
                            """);
                    statement.execute("DROP TRIGGER IF EXISTS " + HOLD_TRIGGER + " ON workflow_commands");
                    statement.execute("CREATE TRIGGER " + HOLD_TRIGGER
                            + " BEFORE INSERT ON workflow_commands FOR EACH ROW"
                            + " WHEN (NEW.kind = 'SIGNAL' AND NEW.workflow_id = '"
                            + visit.instance().value() + "')"
                            + " EXECUTE FUNCTION handoff_hold_signal()");
                } catch (SQLException failure) {
                    throw new AssertionError("The signal hold could not be installed", failure);
                }
            }

            @Override
            public void close() {
                try (Connection connection = ParcelFixture.connect(db);
                        Statement statement = connection.createStatement()) {
                    statement.execute("DROP TRIGGER IF EXISTS " + HOLD_TRIGGER + " ON workflow_commands");
                    statement.execute("DROP FUNCTION IF EXISTS handoff_hold_signal()");
                } catch (SQLException failure) {
                    throw new AssertionError("The signal hold could not be removed", failure);
                }
            }
        }

        /** The sessions of the permission pool that sit in an open transaction. */
        int idleInTransaction() {
            return rows(
                            "SELECT count(*) AS n FROM pg_stat_activity WHERE application_name = $1"
                                    + " AND state LIKE 'idle in transaction%'",
                            APPLICATION)
                    .getFirst()
                    .getLong("n")
                    .intValue();
        }

        /** The advisory locks the sessions of the permission pool hold. */
        int advisoryLocks() {
            return rows(
                            "SELECT count(*) AS n FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid"
                                    + " WHERE a.application_name = $1 AND l.locktype = 'advisory' AND l.granted",
                            APPLICATION)
                    .getFirst()
                    .getLong("n")
                    .intValue();
        }

        /** Whether another connection can lock the row right now. */
        boolean lockable(String sql, Object id) {
            return await(pool.withTransaction(tx -> tx.preparedQuery(sql)
                    .execute(Tuple.of(id))
                    .map(ignored -> true)
                    .recover(failure -> Future.succeededFuture(false))));
        }

        void awaitEvents(long entry, int count) {
            until(
                    count + " observer events of entry " + entry,
                    () -> events.of(entry).size() >= count);
        }

        void until(String what, BooleanSupplier condition) {
            long end = System.nanoTime() + SETTLE.toNanos();
            while (System.nanoTime() < end) {
                if (condition.getAsBoolean()) {
                    return;
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while waiting for " + what, e);
                }
            }
            throw new AssertionError("Timed out waiting for " + what);
        }

        List<Row> rows(String sql, Object... args) {
            List<Row> result = new ArrayList<>();
            await(pool.preparedQuery(sql).execute(Tuple.tuple(List.of(args)))).forEach(result::add);
            return result;
        }

        void exec(String sql, Object... args) {
            await(pool.preparedQuery(sql).execute(Tuple.tuple(List.of(args))));
        }

        // --- Setup and teardown ---

        /** Parks every ordinary row a workflow starts with a reference that begins with {@code hold-}. */
        private void parkOrdinaryStarts() throws SQLException {
            try (Connection connection = ParcelFixture.connect(db);
                    Statement statement = connection.createStatement()) {
                statement.execute("""
                        CREATE OR REPLACE FUNCTION handoff_park() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            NEW.available_at := clock_timestamp() + interval '1 day';
                            RETURN NEW;
                        END $$
                        """);
                statement.execute("DROP TRIGGER IF EXISTS " + PARK_TRIGGER + " ON outbox");
                statement.execute("CREATE TRIGGER " + PARK_TRIGGER
                        + " BEFORE INSERT ON outbox FOR EACH ROW"
                        + " WHEN (NEW.destination_type = 'SERVICE' AND NEW.payload->>'reference' LIKE 'hold-%')"
                        + " EXECUTE FUNCTION handoff_park()");
            }
        }

        private void closeResources() {
            try {
                await(permissionPool.close());
            } finally {
                try {
                    await(pool.close());
                } finally {
                    proxy.close();
                }
            }
        }

        @Override
        public void close() throws Exception {
            controls.releaseGates();
            try {
                await(application.shutdown());
            } finally {
                closeResources();
                try (Connection connection = ParcelFixture.connect(db);
                        Statement statement = connection.createStatement()) {
                    statement.execute("DROP TRIGGER IF EXISTS " + PARK_TRIGGER + " ON outbox");
                    statement.execute("DROP FUNCTION IF EXISTS handoff_park()");
                    statement.execute("DROP TRIGGER IF EXISTS " + HOLD_TRIGGER + " ON workflow_commands");
                    statement.execute("DROP FUNCTION IF EXISTS handoff_hold_signal()");
                }
                ParcelFixture.clearLeftoverRows(db);
            }
        }
    }

    private static <T> T await(Future<T> future) {
        try {
            return future.toCompletionStage().toCompletableFuture().get(45, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Future failed", e);
        }
    }
}
