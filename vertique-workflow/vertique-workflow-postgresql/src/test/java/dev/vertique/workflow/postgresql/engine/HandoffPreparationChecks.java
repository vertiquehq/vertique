// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.context.DurableContextPropagator;
import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.Result;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.DeadlineConsumer;
import dev.vertique.inboxoutbox.DeadlineHandler;
import dev.vertique.inboxoutbox.DeadlineResult;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxDeliveryMetadata;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.OutboxOutcome;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.inboxoutbox.OutboxRelayControl;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.Permit;
import dev.vertique.inboxoutbox.TransactionalMessageContext;
import dev.vertique.inboxoutbox.services.HandoffHandlers;
import dev.vertique.inboxoutbox.services.ServiceOutboxDestinationHandler;
import dev.vertique.resilience.annotation.ResilienceAnnotations;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceRequestSender;
import dev.vertique.services.ServiceTargetResolver;
import dev.vertique.services.dispatch.ServiceMethodDescriptor;
import dev.vertique.services.dispatch.ServiceMethodMeta;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamMeta;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.SqlClient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Proves, on the service destination handler's actual preparation and its reserved companion, two things about a
 * claimed bounded entry: a preparation that fails is reported, charged or settled only on a permission, and a claim
 * that does not describe the entry it was handed is refused before anything reaches the sender.
 *
 * <p>The scenarios need no database. The handler runs over hand-written collaborators that fail loudly when a
 * scenario did not script them: a consumer that records every authorization and every reported outcome and answers
 * with the permission the scenario scripts, a claim that records any check the handler makes itself, and a sender that
 * records the dispatch envelope it is given. The permission a scenario scripts is the answer of the authorization seam
 * for the situation the scenario describes (a peer that reclaimed, a wait that closed, an expiry that passed); the
 * rules of that seam are proved where it is implemented.
 *
 * <p>Every scenario runs even when an earlier one fails, so that one run reports each outcome; the failures are
 * reported together, the first listed being the first scenario in the order the checks run.
 */
final class HandoffPreparationChecks {

    /** The cutoff of the call. */
    static final Instant DEADLINE = Instant.parse("2030-01-02T12:00:00Z");

    /** The time after which an attempt is no longer delivered. */
    static final Instant EXPIRES = Instant.parse("2030-01-02T11:59:30Z");

    /** The attempts a row may use. */
    static final int MAX_ATTEMPTS = 3;

    /** The stable target id of the operation. */
    static final String TARGET = "handoff.charge";

    /** The operation the target resolves to; the event type of a well-formed entry names it. */
    static final String OPERATION = "charge";

    private static final AtomicLong ENTRY_IDS = new AtomicLong(7_000);

    private HandoffPreparationChecks() {}

    /** The request of the operation. */
    record Parcel(String reference) {}

    /** The operation the entries address. */
    interface Probe {
        Future<Void> charge(Parcel parcel, DispatchDeadline deadline);
    }

    /** One scenario. */
    interface Scenario {
        void run() throws Exception;
    }

    // --- Entry points ---

    /**
     * Runs the failed-preparation scenarios.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated database; these scenarios need none
     * @throws Exception when a scenario cannot be set up
     */
    static void authorizeFailedPreparation(Vertx vertx, PostgresContainer db) throws Exception {
        // Positive setup first: what the ordinary handler already does, and a timely delivery through the companion.
        ordinaryPreparationFailureNeedsNoPermission();
        timelyEntryReachesTheSender();

        List<String> failures = new ArrayList<>();
        for (Failure failure : Failure.values()) {
            for (int attempt : new int[] {0, MAX_ATTEMPTS - 1}) {
                for (Permit permit : List.of(Permit.EXPIRED, Permit.CLOSED, Permit.LOST, Permit.SEND)) {
                    run(failures, label(failure, attempt, permit), () -> decided(failure, attempt, permit));
                }
            }
        }
        for (Permit permit : List.of(Permit.EXPIRED, Permit.CLOSED, Permit.LOST, Permit.SEND)) {
            for (int attempt : new int[] {0, MAX_ATTEMPTS - 1}) {
                run(
                        failures,
                        "paused before authorization, then " + permit + ", attempt " + attempt,
                        () -> pausedBeforeAuthorization(permit, attempt));
            }
        }
        for (int attempt : new int[] {0, MAX_ATTEMPTS - 1}) {
            run(
                    failures,
                    "authorization fails with a failed future, attempt " + attempt,
                    () -> unresolvable(
                            attempt, () -> Future.failedFuture(new IllegalStateException("connection reset"))));
            run(
                    failures,
                    "authorization throws, attempt " + attempt,
                    () -> unresolvable(attempt, () -> {
                        throw new IllegalStateException("gate defect");
                    }));
            run(
                    failures,
                    "authorization returns a null future, attempt " + attempt,
                    () -> unresolvable(attempt, () -> null));
            run(
                    failures,
                    "authorization returns a null permission, attempt " + attempt,
                    () -> unresolvable(attempt, () -> Future.succeededFuture(null)));
        }
        run(
                failures,
                "terminal failure is settled only after its outcome is recorded",
                () -> outcomeIsRecordedBeforeTheResult());
        run(failures, "a refused outcome keeps the classified result", () -> refusedOutcomeKeepsTheResult());
        run(
                failures,
                "event-bus faults after a permission keep their native classification",
                () -> HandoffBusChecks.classifyAfterPermit(vertx));
        if (!failures.isEmpty()) {
            throw new AssertionError(
                    failures.size() + " preparation scenario(s) failed:\n\n" + String.join("\n\n", failures));
        }
    }

    /**
     * Runs the carrier and control scenarios.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated database; these scenarios need none
     * @throws Exception when a scenario cannot be set up
     */
    static void rejectCarrierMismatch(Vertx vertx, PostgresContainer db) throws Exception {
        // Positive setup first: an ordinary row, and a matching claim, both reach the sender.
        ordinaryEntryReachesTheSender();
        matchingClaimReachesTheSender();

        List<String> failures = new ArrayList<>();
        run(failures, "a carrier the claim does not name", () -> {
            Entry entry = Entry.at(0);
            refused("forged carrier", entry, entry.claim().withCarrier(UUID.randomUUID()), null);
        });
        run(failures, "a closed wait settles as a skip", HandoffPreparationChecks::closedWaitSkipsWithoutSend);
        run(
                failures,
                "an ordinary entry with a closed wait still succeeds without a send",
                HandoffPreparationChecks::ordinaryClosedWaitSucceedsWithoutSend);
        run(failures, "a row and control naming another operation", () -> {
            Entry entry = Entry.at(0);
            refused(
                    "row and control event type of another operation",
                    entry.envelope("refund", "refund"),
                    entry.claim(),
                    null);
        });
        run(failures, "a control naming another operation", () -> {
            Entry entry = Entry.at(0);
            refused(
                    "control event type of another operation",
                    entry.envelope(OPERATION, "refund"),
                    entry.claim(),
                    null);
        });
        run(failures, "a claim of another entry", () -> {
            Entry entry = Entry.at(0);
            refused("claim of another entry", entry, entry.claim().withEntry(entry.id() + 1), null);
        });
        run(failures, "a claim of another target", () -> {
            Entry entry = Entry.at(0);
            refused("claim of another target", entry, entry.claim().withTarget("handoff.other"), null);
        });
        run(failures, "a claim of another scope", () -> {
            Entry entry = Entry.at(0);
            refused("claim of another scope", entry, entry.claim().withScope("tenant-b"), null);
        });
        run(failures, "a claim whose expiry is after its deadline", () -> {
            Entry entry = Entry.at(0);
            refused("expiry after deadline", entry, entry.claim().withExpiry(DEADLINE.plusSeconds(1)), null);
        });
        run(failures, "an entry without a reply handle", () -> {
            Entry entry = Entry.at(0).withoutHandle();
            refused("no reply handle", entry, entry.claim(), null);
        });
        run(failures, "a target that no longer takes the deadline", () -> {
            Entry entry = Entry.at(0);
            Wiring wiring = new Wiring(
                    meta(Parcel.class, false, false, "services/handoff/probe/charge"),
                    DispatchEnvelopeBuilder.forTesting(),
                    Wiring.recordingSender());
            wiring.consumer.permit(Permit.SEND);
            DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), entry.claim()));
            assertThat(wiring.sent).as("target without deadline support").isEmpty();
            assertThat(wiring.consumer.outcomes)
                    .as("no synthetic service outcome")
                    .isEmpty();
            assertThat(result).isInstanceOf(DeadlineResult.Attempt.class);
            assertThat(((DeadlineResult.Attempt) result).result()).isInstanceOf(OutboxPublishResult.Unresolvable.class);
        });
        run(failures, "a propagated deadline of another expiry", () -> {
            Entry entry = Entry.at(0);
            refused(
                    "propagated deadline of another expiry",
                    entry,
                    entry.claim(),
                    new DispatchDeadline(DEADLINE, EXPIRES.minusSeconds(5), entry.carrier()));
        });
        run(failures, "a propagated deadline of another operation", () -> {
            Entry entry = Entry.at(0);
            refused(
                    "propagated deadline of another operation",
                    entry,
                    entry.claim(),
                    new DispatchDeadline(DEADLINE, EXPIRES, UUID.randomUUID()));
        });
        run(
                failures,
                "a matching claim installs the typed deadline once, after its permission",
                () -> typedDeadlineIsInstalledAfterPermission());
        run(
                failures,
                "the typed deadline crosses the actual sender and codec",
                () -> HandoffBusChecks.typedDeadlineCrossesTheBus(vertx));
        run(failures, "an ordinary send ignores a deadline header alone", () -> ordinarySendCarriesNoDeadline(false));
        run(failures, "an ordinary send strips a propagated deadline", () -> ordinarySendCarriesNoDeadline(true));
        run(
                failures,
                "an ordinary send over the actual sender carries no deadline",
                () -> HandoffBusChecks.ordinarySendCarriesNoDeadline(vertx));
        for (Reply reply : Reply.values()) {
            for (boolean propagated : new boolean[] {false, true}) {
                run(failures, outcomeLabel(reply, propagated), () -> outcomeCarriesNoDeadline(reply, propagated));
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(
                    failures.size() + " carrier scenario(s) failed:\n\n" + String.join("\n\n", failures));
        }
    }

    // --- Failed preparation: the matrix ---

    /** The preparation failures a claimed entry can hit before anything is sent. */
    enum Failure {
        /** The stored payload cannot be decoded to the operation's request. */
        PAYLOAD,
        /** The durable context cannot be decoded. */
        CONTEXT,
        /** The envelope construction throws unexpectedly. */
        THROW,
        /** The operation cannot be used as a destination at all. */
        ONE_WAY
    }

    private static String label(Failure failure, int attempt, Permit permit) {
        return failure + " failure at attempt " + attempt + " of " + MAX_ATTEMPTS + ", permission " + permit;
    }

    /** A preparation failure on a claim whose permission is already decided. */
    private static void decided(Failure failure, int attempt, Permit permit) throws Exception {
        String label = label(failure, attempt, permit);
        Wiring wiring = Wiring.failing(failure);
        Entry entry = Entry.at(attempt);
        FakeClaim claim = entry.claim();
        wiring.consumer.permit(permit);

        DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), claim));

        expectDecision(label, wiring, entry, claim, result, failure, permit);
    }

    /** What the handler must answer, report and leave unsent for one failure under one permission. */
    private static void expectDecision(
            String label,
            Wiring wiring,
            Entry entry,
            FakeClaim claim,
            DeadlineResult result,
            Failure failure,
            Permit permit) {
        switch (permit) {
            case EXPIRED ->
                assertThat(result)
                        .as(label + ": an expired current owner skips; it must not charge a retry or report")
                        .isEqualTo(new DeadlineResult.Skip(Permit.EXPIRED));
            case CLOSED ->
                assertThat(result)
                        .as(label + ": a closed visit skips; it must not charge a retry or report")
                        .isEqualTo(new DeadlineResult.Skip(Permit.CLOSED));
            case LOST ->
                assertThat(result)
                        .as(label + ": a reclaimed claim is lost; it must not charge a retry or report")
                        .isEqualTo(new DeadlineResult.Lost());
            case SEND -> {
                assertThat(result)
                        .as(label + ": a timely owner answers with an attempt")
                        .isInstanceOf(DeadlineResult.Attempt.class);
                OutboxPublishResult inner = ((DeadlineResult.Attempt) result).result();
                assertThat(inner)
                        .as(label + ": the native classification of the failure")
                        .isInstanceOf(
                                failure == Failure.ONE_WAY
                                        ? OutboxPublishResult.PermanentFailure.class
                                        : OutboxPublishResult.RetryableFailure.class);
            }
        }
        assertThat(wiring.sent)
                .as(label + ": a failed preparation sends nothing")
                .isEmpty();
        expectOutcomes(label, wiring, entry, failure, permit);
        expectOneAuthorization(label, wiring, entry, claim);
        assertThat(claim.checks.get())
                .as(label + ": the handler never checks a claim itself")
                .isZero();
        wiring.consumer.requireScripted();
    }

    private static void expectOutcomes(String label, Wiring wiring, Entry entry, Failure failure, Permit permit) {
        List<OutboxOutcome> outcomes = wiring.consumer.outcomes;
        boolean last = entry.attempt() + 1 >= MAX_ATTEMPTS;
        if (permit != Permit.SEND) {
            assertThat(outcomes)
                    .as(label + ": nothing is reported without a permission, whatever write a fence would reject")
                    .isEmpty();
            return;
        }
        switch (failure) {
            case ONE_WAY -> {
                assertThat(outcomes)
                        .as(label + ": a permanent failure is reported once")
                        .hasSize(1);
                expectFailure(label, outcomes.getFirst(), entry, OutboxOutcome.Failure.Kind.PERMANENT);
            }
            case PAYLOAD, CONTEXT, THROW -> {
                if (last) {
                    assertThat(outcomes)
                            .as(label + ": the last retryable failure is reported once")
                            .hasSize(1);
                    expectFailure(label, outcomes.getFirst(), entry, OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED);
                } else {
                    assertThat(outcomes)
                            .as(label + ": a nonfinal retry reports nothing")
                            .isEmpty();
                }
            }
        }
    }

    private static void expectFailure(
            String label, OutboxOutcome outcome, Entry entry, OutboxOutcome.Failure.Kind expectedKind) {
        assertThat(outcome).as(label).isInstanceOf(OutboxOutcome.Failure.class);
        OutboxOutcome.Failure failure = (OutboxOutcome.Failure) outcome;
        assertThat(failure.kind()).as(label + ": the kind").isEqualTo(expectedKind);
        assertThat(failure.attempts()).as(label + ": the one-based attempt").isEqualTo(entry.attempt() + 1);
        assertThat(failure.entryId()).as(label + ": the entry").isEqualTo(entry.id());
        assertThat(failure.destination()).as(label + ": the target").isEqualTo(TARGET);
        assertThat(failure.handle()).as(label + ": the reply handle").isEqualTo(entry.handle());
    }

    /** The one authorization a preparation failure needs, on the claim and handle the relay handed over. */
    private static void expectOneAuthorization(String label, Wiring wiring, Entry entry, FakeClaim claim) {
        assertThat(wiring.consumer.authorizations)
                .as(label + ": exactly one authorization")
                .hasSize(1);
        ScriptedConsumer.Authorization authorization = wiring.consumer.authorizations.getFirst();
        assertThat(authorization.handle())
                .as(label + ": on the reply handle of the entry")
                .isEqualTo(entry.handle());
        assertThat(authorization.claim().entryId())
                .as(label + ": on the claim of the entry")
                .isEqualTo(claim.entryId());
        assertThat(authorization.claim().carrierId())
                .as(label + ": on the carrier of the claim")
                .isEqualTo(claim.carrierId());
        assertThat(authorization.claim().generation())
                .as(label + ": on the generation the relay claimed")
                .isEqualTo(claim.generation());
        assertThat(authorization.claim().expiresAt())
                .as(label + ": on the expiry of the claim")
                .isEqualTo(claim.expiresAt());
    }

    // --- Failed preparation: paused before authorization ---

    /**
     * A terminal or nonfinal decode failure whose authorization is outstanding while the world changes: nothing is
     * reported or settled until the permission arrives, and then only the permission decides.
     */
    private static void pausedBeforeAuthorization(Permit eventual, int attempt) throws Exception {
        String label = "paused, then " + eventual + ", attempt " + attempt;
        Wiring wiring = Wiring.failing(Failure.PAYLOAD);
        Entry entry = Entry.at(attempt);
        FakeClaim claim = entry.claim();
        Promise<Permit> gate = Promise.promise();
        wiring.consumer.permission(gate::future);

        Future<DeadlineResult> pending = wiring.bounded.publishClaimed(entry.envelope(), claim);

        if (!pending.isComplete()) {
            wiring.consumer.awaitAuthorizing();
        }
        assertThat(wiring.consumer.outcomes)
                .as(label + ": nothing is reported while the permission is outstanding")
                .isEmpty();
        assertThat(pending.isComplete())
                .as(label + ": the failed preparation is not settled while the permission is outstanding")
                .isFalse();
        assertThat(wiring.sent)
                .as(label + ": nothing is sent while the permission is outstanding")
                .isEmpty();

        gate.complete(eventual);
        DeadlineResult result = await(pending);

        expectDecision(label, wiring, entry, claim, result, Failure.PAYLOAD, eventual);
    }

    // --- Failed preparation: no permission ---

    /** A failed authorization of a failed preparation gives no permission: no charge, no report, no send. */
    private static void unresolvable(int attempt, Supplier<Future<Permit>> script) throws Exception {
        String label = "failed authorization at attempt " + attempt;
        Wiring wiring = Wiring.failing(Failure.PAYLOAD);
        Entry entry = Entry.at(attempt);
        FakeClaim claim = entry.claim();
        wiring.consumer.permission(script);

        DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), claim));

        boolean deferred = result instanceof DeadlineResult.Attempt attemptResult
                && attemptResult.result() instanceof OutboxPublishResult.Unresolvable;
        assertThat(deferred)
                .as(label + ": an outage of the gate defers without a charge, but the result was " + result)
                .isTrue();
        assertThat(wiring.consumer.outcomes)
                .as(label + ": no outcome is reported")
                .isEmpty();
        assertThat(wiring.sent).as(label + ": nothing is sent").isEmpty();
        assertThat(wiring.consumer.authorizations)
                .as(label + ": one authorization was asked")
                .hasSize(1);
        assertThat(claim.checks.get())
                .as(label + ": the handler never checks a claim itself")
                .isZero();
        wiring.consumer.requireScripted();
    }

    // --- Failed preparation: recording the terminal outcome ---

    /** The terminal result is returned only after the consumer has recorded the outcome. */
    private static void outcomeIsRecordedBeforeTheResult() throws Exception {
        Wiring wiring = Wiring.failing(Failure.PAYLOAD);
        Entry entry = Entry.at(MAX_ATTEMPTS - 1);
        FakeClaim claim = entry.claim();
        Promise<Void> recorded = Promise.promise();
        wiring.consumer.permit(Permit.SEND);
        wiring.consumer.record(recorded::future);

        Future<DeadlineResult> pending = wiring.bounded.publishClaimed(entry.envelope(), claim);

        if (!pending.isComplete()) {
            wiring.consumer.awaitRecording();
        }
        assertThat(pending.isComplete())
                .as("the terminal result waits for the recorded outcome")
                .isFalse();
        recorded.complete();
        DeadlineResult result = await(pending);

        expectDecision("recorded before the result", wiring, entry, claim, result, Failure.PAYLOAD, Permit.SEND);
    }

    /** A consumer that refuses the terminal outcome does not change the classified result. */
    private static void refusedOutcomeKeepsTheResult() throws Exception {
        for (Failure failure : List.of(Failure.PAYLOAD, Failure.ONE_WAY)) {
            Wiring wiring = Wiring.failing(failure);
            Entry entry = Entry.at(MAX_ATTEMPTS - 1);
            FakeClaim claim = entry.claim();
            wiring.consumer.permit(Permit.SEND);
            wiring.consumer.record(() -> Future.failedFuture(new IllegalStateException("outcome refused")));

            DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), claim));

            expectDecision("refused outcome of " + failure, wiring, entry, claim, result, failure, Permit.SEND);
        }
    }

    // --- Positive setup ---

    /** The ordinary handler decodes, retries and reports a terminal failure without any permission. */
    private static void ordinaryPreparationFailureNeedsNoPermission() throws Exception {
        Wiring wiring = Wiring.failing(Failure.PAYLOAD);
        Entry entry = Entry.at(MAX_ATTEMPTS - 1);

        OutboxPublishResult result = await(wiring.ordinary.publish(entry.envelope()));

        assertThat(result).as("the ordinary retry").isInstanceOf(OutboxPublishResult.RetryableFailure.class);
        assertThat(wiring.consumer.outcomes).as("the ordinary terminal report").hasSize(1);
        assertThat(wiring.consumer.authorizations)
                .as("an ordinary entry needs no permission")
                .isEmpty();
        assertThat(wiring.sent)
                .as("nothing is sent for a payload that cannot be decoded")
                .isEmpty();
    }

    /** A timely permission lets the companion deliver, so the fixture reaches the sender and records the reply. */
    private static void timelyEntryReachesTheSender() throws Exception {
        Wiring wiring = Wiring.delivering();
        Entry entry = Entry.at(0);
        wiring.consumer.permit(Permit.SEND);

        DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), entry.claim()));

        assertThat(result).isInstanceOf(DeadlineResult.Attempt.class);
        assertThat(((DeadlineResult.Attempt) result).result()).isInstanceOf(OutboxPublishResult.Success.class);
        assertThat(wiring.sent).as("one send").hasSize(1);
        assertThat(wiring.consumer.outcomes).as("the reply is recorded once").hasSize(1);
    }

    private static void ordinaryEntryReachesTheSender() throws Exception {
        Wiring wiring = Wiring.delivering();
        Entry entry = Entry.at(0).withoutHandle();

        OutboxPublishResult result = await(wiring.ordinary.publish(entry.envelope()));

        assertThat(result).isInstanceOf(OutboxPublishResult.Success.class);
        assertThat(wiring.sent).as("one send").hasSize(1);
        assertThat(wiring.sent.getFirst().metadata().context(DispatchDeadline.class))
                .as("an ordinary send carries no deadline")
                .isEmpty();
    }

    private static void matchingClaimReachesTheSender() throws Exception {
        Wiring wiring = Wiring.delivering();
        Entry entry = Entry.at(0);
        wiring.consumer.permit(Permit.SEND);

        DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), entry.claim()));

        assertThat(result).isInstanceOf(DeadlineResult.Attempt.class);
        assertThat(wiring.sent)
                .as("a claim that matches its entry is delivered")
                .hasSize(1);
    }

    // --- Carrier and control ---

    /**
     * A claim that does not describe its entry, or a context that conflicts with the claim, never reaches the sender
     * and never produces a service outcome, a skip or a charge.
     *
     * @param conflicting a deadline the durable context decoded to, or {@code null}
     */
    private static void refused(String label, Entry entry, FakeClaim claim, DispatchDeadline conflicting)
            throws Exception {
        refused(label, entry.envelope(), claim, conflicting);
    }

    /** The same refusal for a row handed over as the given envelope. */
    private static void refused(String label, OutboxEnvelope envelope, FakeClaim claim, DispatchDeadline conflicting)
            throws Exception {
        Wiring wiring = Wiring.delivering();
        wiring.consumer.permit(Permit.SEND);
        if (conflicting != null) {
            wiring.propagate(Map.of(DispatchDeadline.class.getName(), conflicting));
        }

        DeadlineResult result = await(wiring.bounded.publishClaimed(envelope, claim));

        assertThat(wiring.sent)
                .as(label + ": the entry must not reach the sender")
                .isEmpty();
        assertThat(wiring.consumer.outcomes).as(label + ": no service outcome").isEmpty();
        assertThat(claim.checks.get())
                .as(label + ": the handler never checks a claim itself")
                .isZero();
        boolean refusedWithoutCharge = result instanceof DeadlineResult.Attempt attempt
                && attempt.result() instanceof OutboxPublishResult.Unresolvable;
        assertThat(refusedWithoutCharge)
                .as(label + ": a refusal neither succeeds, skips nor charges a retry, but the result was " + result)
                .isTrue();
        wiring.consumer.requireScripted();
    }

    /** A wait that is no longer open settles the claimed entry as a closed skip: nothing is sent or reported. */
    private static void closedWaitSkipsWithoutSend() throws Exception {
        Wiring wiring = Wiring.delivering();
        Entry entry = Entry.at(0);
        FakeClaim claim = entry.claim();
        wiring.consumer.awaiting(false);
        wiring.consumer.permit(Permit.CLOSED);

        DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), claim));

        assertThat(result)
                .as("a closed wait skips as closed; it must not succeed, charge a retry or defer")
                .isEqualTo(new DeadlineResult.Skip(Permit.CLOSED));
        assertThat(wiring.sent).as("a closed wait sends nothing").isEmpty();
        assertThat(wiring.consumer.outcomes)
                .as("a closed wait reports no service outcome")
                .isEmpty();
        assertThat(claim.checks.get())
                .as("the handler never checks a claim itself")
                .isZero();
        wiring.consumer.requireScripted();
    }

    /** An ordinary entry whose wait is closed still succeeds without a send or an outcome. */
    private static void ordinaryClosedWaitSucceedsWithoutSend() throws Exception {
        Wiring wiring = Wiring.delivering();
        Entry entry = Entry.at(0);
        wiring.consumer.awaiting(false);

        OutboxPublishResult result = await(wiring.ordinary.publish(entry.envelope()));

        assertThat(result)
                .as("an ordinary entry with a closed wait succeeds")
                .isInstanceOf(OutboxPublishResult.Success.class);
        assertThat(wiring.sent)
                .as("an ordinary entry with a closed wait sends nothing")
                .isEmpty();
        assertThat(wiring.consumer.outcomes)
                .as("an ordinary entry with a closed wait reports no outcome")
                .isEmpty();
    }

    /** A matching claim installs exactly the claimed bounds and the durable carrier, after its one permission. */
    private static void typedDeadlineIsInstalledAfterPermission() throws Exception {
        Wiring wiring = Wiring.delivering();
        Entry entry = Entry.at(0);
        FakeClaim claim = entry.claim();
        wiring.consumer.permit(Permit.SEND);

        DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), claim));

        assertThat(result).isInstanceOf(DeadlineResult.Attempt.class);
        assertThat(wiring.sent).as("one send").hasSize(1);
        DispatchEnvelope<?> sent = wiring.sent.getFirst();
        assertThat(sent.metadata().context(DispatchDeadline.class))
                .as("the typed deadline of the claim and the durable carrier")
                .contains(new DispatchDeadline(DEADLINE, EXPIRES, entry.carrier()));
        assertThat(sent.metadata().context(TransactionalMessageContext.class))
                .as("the message context still reaches the target")
                .hasValueSatisfying(context -> {
                    assertThat(context.messageId()).isEqualTo(entry.id());
                    assertThat(context.replyHandle()).isEqualTo(entry.handle());
                });
        assertThat(wiring.events)
                .as("one fresh permission, then one send, then the recorded reply")
                .containsExactly("authorize", "send", "outcome");
        assertThat(claim.checks.get())
                .as("the handler never checks a claim itself")
                .isZero();
        wiring.consumer.requireScripted();
    }

    /** An ordinary send removes a deadline the durable context decoded to and never takes one from a header. */
    private static void ordinarySendCarriesNoDeadline(boolean propagated) throws Exception {
        Wiring wiring = Wiring.delivering();
        Entry entry = Entry.at(0).withoutHandle().withHeaders(Map.of(DispatchDeadline.class.getName(), "forged"));
        if (propagated) {
            wiring.propagate(
                    Map.of(DispatchDeadline.class.getName(), new DispatchDeadline(DEADLINE, EXPIRES, entry.carrier())));
        }

        OutboxPublishResult result = await(wiring.ordinary.publish(entry.envelope()));

        assertThat(result).isInstanceOf(OutboxPublishResult.Success.class);
        assertThat(wiring.sent).as("one send").hasSize(1);
        assertThat(wiring.sent.getFirst().metadata().dispatchContext())
                .as("an ordinary send carries no deadline, from the context or from a header")
                .doesNotContainKey(DispatchDeadline.class.getName());
    }

    // --- Carrier and control: the outcome of a bounded entry ---

    /** How the target answers a bounded entry that was sent. */
    enum Reply {
        /** The target replies with a value. */
        SUCCESS,
        /** The target replies with a failed result. */
        FAILED_RESULT,
        /** The send itself fails after it began. */
        FAILED_FUTURE;

        Future<?> answer() {
            return switch (this) {
                case SUCCESS -> Future.succeededFuture(Result.success("charged"));
                case FAILED_RESULT ->
                    Future.succeededFuture(Result.failure(new IllegalStateException("service unavailable")));
                case FAILED_FUTURE -> Future.failedFuture(new IllegalStateException("service unreachable"));
            };
        }
    }

    /** A dispatch-context entry that is compatible with the claim and must reach both the target and the outcome. */
    private static final String COMPATIBLE_KEY = HandoffPreparationChecks.class.getName() + ".carried";

    private static String outcomeLabel(Reply reply, boolean propagated) {
        return "outcome of a bounded entry, reply " + reply + ", "
                + (propagated ? "propagated deadline equal to the claim" : "no propagated deadline");
    }

    /**
     * The deadline of a bounded entry reaches the target in the envelope it is sent and nowhere else: the success
     * outcome and the terminal failure outcome of the last attempt carry the rest of the dispatch context without it,
     * with and without a durable context that decoded to a separate but equal deadline.
     */
    private static void outcomeCarriesNoDeadline(Reply reply, boolean propagated) throws Exception {
        String label = outcomeLabel(reply, propagated);
        String key = DispatchDeadline.class.getName();
        Wiring wiring = new Wiring(
                meta(Parcel.class, true, false, "services/handoff/probe/charge"),
                DispatchEnvelopeBuilder.forTesting(),
                Wiring.answeringSender(reply::answer));
        Entry entry = Entry.at(MAX_ATTEMPTS - 1);
        FakeClaim claim = entry.claim();
        DispatchDeadline claimed = new DispatchDeadline(DEADLINE, EXPIRES, entry.carrier());
        Map<String, Object> decoded = new HashMap<>();
        decoded.put(COMPATIBLE_KEY, "kept");
        if (propagated) {
            // A separate instance that equals the claim, as a durable context would decode it.
            decoded.put(key, new DispatchDeadline(DEADLINE, EXPIRES, entry.carrier()));
        }
        wiring.propagate(decoded);
        wiring.consumer.permit(Permit.SEND);

        DeadlineResult result = await(wiring.bounded.publishClaimed(entry.envelope(), claim));

        assertThat(result).as(label + ": an answered attempt").isInstanceOf(DeadlineResult.Attempt.class);
        assertThat(wiring.sent).as(label + ": one send").hasSize(1);
        Map<String, Object> sentContext = wiring.sent.getFirst().metadata().dispatchContext();
        assertThat(sentContext)
                .as(label + ": the target receives exactly the claimed deadline")
                .containsEntry(key, claimed);
        assertThat(sentContext)
                .as(label + ": the compatible entry reaches the target")
                .containsEntry(COMPATIBLE_KEY, "kept");
        expectOneAuthorization(label, wiring, entry, claim);
        assertThat(wiring.consumer.outcomes).as(label + ": one outcome").hasSize(1);
        OutboxOutcome outcome = wiring.consumer.outcomes.getFirst();
        if (reply == Reply.SUCCESS) {
            assertThat(outcome).as(label).isInstanceOf(OutboxOutcome.Success.class);
            assertThat(outcome.entryId()).as(label + ": the entry").isEqualTo(entry.id());
            assertThat(outcome.handle()).as(label + ": the reply handle").isEqualTo(entry.handle());
            assertThat(outcome.attempts()).as(label + ": the one-based attempt").isEqualTo(MAX_ATTEMPTS);
        } else {
            expectFailure(label, outcome, entry, OutboxOutcome.Failure.Kind.RETRIES_EXHAUSTED);
        }
        Map<String, Object> outcomeContext = outcome.dispatchContext();
        assertThat(outcomeContext)
                .as(label + ": the outcome context must not carry the typed deadline the target received")
                .doesNotContainKey(key);
        assertThat(outcomeContext)
                .as(label + ": the compatible entry stays in the outcome context")
                .containsEntry(COMPATIBLE_KEY, "kept");
        Map<String, Object> expected = new HashMap<>(sentContext);
        expected.remove(key);
        assertThat(outcomeContext)
                .as(label + ": the outcome context is the context the target received, without the deadline")
                .isEqualTo(expected);
        assertThat(wiring.events)
                .as(label + ": one permission, then one send, then one outcome")
                .containsExactly("authorize", "send", "outcome");
        assertThat(claim.checks.get())
                .as(label + ": the handler never checks a claim itself")
                .isZero();
        wiring.consumer.requireScripted();
    }

    // --- Runner ---

    private static void run(List<String> failures, String scenario, Scenario body) throws Exception {
        try {
            body.run();
        } catch (AssertionError failure) {
            failures.add("[" + scenario + "] " + failure.getMessage());
        } catch (Exception | Error unexpected) {
            failures.forEach(earlier -> unexpected.addSuppressed(new AssertionError(earlier)));
            throw unexpected;
        }
    }

    /** Waits for a future that the scenario expects to complete, on whatever thread completes it. */
    static <T> T await(Future<T> future) throws Exception {
        if (future == null) {
            throw new AssertionError("The handler returned a null future");
        }
        return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    // --- Fixtures ---

    /** The consumer: scripted permission and recording, and a record of everything the handler asked of it. */
    static final class ScriptedConsumer implements DeadlineConsumer {

        /** One authorization the handler asked for. */
        record Authorization(String handle, DeadlineClaim claim) {}

        final List<Authorization> authorizations = new CopyOnWriteArrayList<>();
        final List<OutboxOutcome> outcomes = new CopyOnWriteArrayList<>();
        private final List<String> events;
        private final AtomicInteger unscripted = new AtomicInteger();
        private final CountDownLatch authorizing = new CountDownLatch(1);
        private final CountDownLatch recording = new CountDownLatch(1);
        private volatile Supplier<Future<Permit>> permission;
        private volatile Supplier<Future<Void>> recorder = Future::succeededFuture;
        private volatile boolean open = true;

        ScriptedConsumer(List<String> events) {
            this.events = events;
        }

        void permit(Permit permit) {
            this.permission = () -> Future.succeededFuture(permit);
        }

        void permission(Supplier<Future<Permit>> script) {
            this.permission = script;
        }

        void record(Supplier<Future<Void>> script) {
            this.recorder = script;
        }

        /** Whether the wait of every handle is still open; it is, unless a scenario closes it. */
        void awaiting(boolean open) {
            this.open = open;
        }

        void awaitAuthorizing() throws InterruptedException {
            assertThat(authorizing.await(10, TimeUnit.SECONDS))
                    .as("the handler asked for its permission")
                    .isTrue();
        }

        void awaitRecording() throws InterruptedException {
            assertThat(recording.await(10, TimeUnit.SECONDS))
                    .as("the handler reported its outcome")
                    .isTrue();
        }

        void requireScripted() {
            assertThat(unscripted.get())
                    .as("every authorization the handler asked for was scripted")
                    .isZero();
        }

        @Override
        public Future<Boolean> awaits(String handle) {
            return Future.succeededFuture(open);
        }

        @Override
        public Future<Permit> authorize(String handle, DeadlineClaim claim) {
            events.add("authorize");
            authorizations.add(new Authorization(handle, claim));
            authorizing.countDown();
            Supplier<Future<Permit>> script = permission;
            if (script == null) {
                unscripted.incrementAndGet();
                throw new AssertionError("An authorization this scenario did not script");
            }
            return script.get();
        }

        @Override
        public Future<Void> onOutcome(OutboxOutcome outcome) {
            events.add("outcome");
            outcomes.add(outcome);
            recording.countDown();
            return recorder.get();
        }
    }

    /** The claim of an entry; the handler must never check it, which belongs to the consumer. */
    static final class FakeClaim implements DeadlineClaim {
        private final long entryId;
        private final UUID carrierId;
        private final UUID generation;
        private final String scopeKey;
        private final String target;
        private final Instant deadline;
        private final Instant expiresAt;
        final AtomicInteger checks = new AtomicInteger();

        FakeClaim(
                long entryId,
                UUID carrierId,
                UUID generation,
                String scopeKey,
                String target,
                Instant deadline,
                Instant expiresAt) {
            this.entryId = entryId;
            this.carrierId = carrierId;
            this.generation = generation;
            this.scopeKey = scopeKey;
            this.target = target;
            this.deadline = deadline;
            this.expiresAt = expiresAt;
        }

        FakeClaim withCarrier(UUID carrier) {
            return new FakeClaim(entryId, carrier, generation, scopeKey, target, deadline, expiresAt);
        }

        FakeClaim withEntry(long entry) {
            return new FakeClaim(entry, carrierId, generation, scopeKey, target, deadline, expiresAt);
        }

        FakeClaim withTarget(String other) {
            return new FakeClaim(entryId, carrierId, generation, scopeKey, other, deadline, expiresAt);
        }

        FakeClaim withScope(String other) {
            return new FakeClaim(entryId, carrierId, generation, other, target, deadline, expiresAt);
        }

        FakeClaim withExpiry(Instant other) {
            return new FakeClaim(entryId, carrierId, generation, scopeKey, target, deadline, other);
        }

        @Override
        public long entryId() {
            return entryId;
        }

        @Override
        public UUID carrierId() {
            return carrierId;
        }

        @Override
        public UUID generation() {
            return generation;
        }

        @Override
        public String scopeKey() {
            return scopeKey;
        }

        @Override
        public String target() {
            return target;
        }

        @Override
        public Instant deadline() {
            return deadline;
        }

        @Override
        public Instant expiresAt() {
            return expiresAt;
        }

        @Override
        public Future<Permit> check(SqlClient tx, boolean unanswered) {
            checks.incrementAndGet();
            return Future.failedFuture(new AssertionError("The handler checked a claim itself"));
        }

        @Override
        public String toString() {
            return "FakeClaim[redacted]";
        }
    }

    /** One claimed row as the relay hands it over, and the claim it made for that row. */
    record Entry(
            long id,
            UUID carrier,
            int attempt,
            String handle,
            boolean withHandle,
            JsonObject payload,
            Map<String, String> headers,
            String scope) {

        static Entry at(int attempt) {
            return new Entry(
                    ENTRY_IDS.incrementAndGet(),
                    UUID.randomUUID(),
                    attempt,
                    UUID.randomUUID() + ":" + UUID.randomUUID(),
                    true,
                    new JsonObject().put("reference", "P7"),
                    Map.of(),
                    ScopeKey.DEFAULT.value());
        }

        Entry withoutHandle() {
            return new Entry(id, carrier, attempt, handle, false, payload, headers, scope);
        }

        Entry withPayload(JsonObject other) {
            return new Entry(id, carrier, attempt, handle, withHandle, other, headers, scope);
        }

        Entry withHeaders(Map<String, String> other) {
            return new Entry(id, carrier, attempt, handle, withHandle, payload, other, scope);
        }

        OutboxEnvelope envelope() {
            return envelope(OPERATION, OPERATION);
        }

        /** The row as handed over, with the event type of the row and of its relay control as given. */
        OutboxEnvelope envelope(String rowEventType, String controlEventType) {
            OutboxRelayControl control =
                    new OutboxRelayControl(id, carrier, controlEventType, "Parcel", "P7", MAX_ATTEMPTS);
            Optional<OutboxReplyControl> reply =
                    withHandle ? Optional.of(new OutboxReplyControl(handle, false)) : Optional.empty();
            OutboxMetadata metadata = new OutboxMetadata(
                    DurableMetadata.empty(), new OutboxDeliveryMetadata(Optional.of(control), Optional.empty(), reply));
            return new OutboxEnvelope(
                    id,
                    "Parcel",
                    "P7",
                    rowEventType,
                    TARGET,
                    payload,
                    headers,
                    metadata,
                    null,
                    attempt,
                    Instant.now(),
                    scope);
        }

        FakeClaim claim() {
            return new FakeClaim(id, carrier, UUID.randomUUID(), scope, TARGET, DEADLINE, EXPIRES);
        }
    }

    /** The handler under test over its collaborators. */
    static final class Wiring {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<DispatchEnvelope<?>> sent = new CopyOnWriteArrayList<>();
        final ScriptedConsumer consumer = new ScriptedConsumer(events);
        final DurableContextPropagator propagator = mock(DurableContextPropagator.class);
        final ServiceOutboxDestinationHandler ordinary;
        final DeadlineHandler bounded;

        Wiring(ServiceMethodMeta meta, DispatchEnvelopeBuilder builder, Function<Wiring, ServiceRequestSender> sender) {
            ServiceTargetResolver resolver = mock(ServiceTargetResolver.class);
            when(resolver.supportedTargetIds()).thenReturn(java.util.Set.of(TARGET));
            when(resolver.resolve(TARGET)).thenReturn(ResolvedServiceTarget.of(Probe.class, meta));
            when(propagator.decodeToDispatchContext(any(), any(), any())).thenReturn(Map.of());
            when(propagator.decodeToDispatchContext(any(), any())).thenReturn(Map.of());
            this.ordinary = HandoffHandlers.ordinary(resolver, sender.apply(this), propagator, builder, consumer);
            this.bounded = HandoffHandlers.bounded(ordinary);
        }

        /** Makes the durable context decode to these dispatch values. */
        void propagate(Map<String, Object> values) {
            when(propagator.decodeToDispatchContext(any(), any(), any())).thenReturn(values);
        }

        /** Makes the durable context fail to decode. */
        void failContextDecode() {
            when(propagator.decodeToDispatchContext(any(), any(), any()))
                    .thenThrow(new IllegalStateException("context cannot be decoded"));
        }

        /** A sender that records the envelope and answers one successful reply. */
        static Function<Wiring, ServiceRequestSender> recordingSender() {
            return answeringSender(() -> Future.succeededFuture(Result.success("charged")));
        }

        /** A sender that records the envelope, then answers as the scenario scripts; the answer is read after the send. */
        static Function<Wiring, ServiceRequestSender> answeringSender(Supplier<Future<?>> answer) {
            return wiring -> {
                ServiceRequestSender sender = mock(ServiceRequestSender.class);
                when(sender.send(any(ResolvedServiceTarget.class), any(DispatchEnvelope.class)))
                        .thenAnswer(invocation -> {
                            wiring.events.add("send");
                            wiring.sent.add(invocation.getArgument(1));
                            return answer.get();
                        });
                return sender;
            };
        }

        /** An operation that takes the deadline and decodes its request: an entry can be delivered. */
        static Wiring delivering() throws Exception {
            return new Wiring(
                    meta(Parcel.class, true, false, "services/handoff/probe/charge"),
                    DispatchEnvelopeBuilder.forTesting(),
                    recordingSender());
        }

        /** An operation and collaborators that make the preparation of an entry fail in the given way. */
        static Wiring failing(Failure failure) throws Exception {
            String address = "services/handoff/probe/charge";
            switch (failure) {
                case PAYLOAD -> {
                    return new Wiring(
                            meta(UUID.class, true, false, address),
                            DispatchEnvelopeBuilder.forTesting(),
                            recordingSender());
                }
                case CONTEXT -> {
                    Wiring wiring = delivering();
                    wiring.failContextDecode();
                    return wiring;
                }
                case THROW -> {
                    DispatchEnvelopeBuilder builder = mock(DispatchEnvelopeBuilder.class);
                    when(builder.build(any(), any(), any())).thenThrow(new IllegalStateException("builder defect"));
                    return new Wiring(meta(Parcel.class, true, false, address), builder, recordingSender());
                }
                case ONE_WAY -> {
                    return new Wiring(
                            meta(Parcel.class, true, true, address),
                            DispatchEnvelopeBuilder.forTesting(),
                            recordingSender());
                }
            }
            throw new IllegalStateException("Unreachable " + failure);
        }
    }

    /** The metadata of the operation: its request, whether its handler takes the deadline, whether it is one-way. */
    static ServiceMethodMeta meta(Class<?> payloadType, boolean takesDeadline, boolean oneWay, String address)
            throws NoSuchMethodException {
        List<ParamMeta> params = new ArrayList<>();
        params.add(new ParamMeta("request", ParamSource.PAYLOAD, payloadType));
        if (takesDeadline) {
            params.add(new ParamMeta(
                    "deadline",
                    ParamSource.DISPATCH_CONTEXT,
                    DispatchDeadline.class,
                    DispatchDeadline.class.getName()));
        }
        return ServiceMethodMeta.ofDirect(
                new Object(),
                ServiceMethodDescriptor.of(Probe.class.getMethod("charge", Parcel.class, DispatchDeadline.class)),
                address,
                TARGET,
                "handoff",
                "probe",
                "charge",
                payloadType,
                Void.class,
                List.copyOf(params),
                ResilienceAnnotations.NONE,
                List.of(),
                List.of(),
                oneWay);
    }
}
