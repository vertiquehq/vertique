// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.DEADLINE;
import static dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.EXPIRES;
import static dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.MAX_ATTEMPTS;
import static dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.config.parser.DefaultConfigMapper;
import dev.vertique.config.parser.DefaultConfigParser;
import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.eventbus.DispatchEnvelope;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.eventbus.EventBusExceptionMapper;
import dev.vertique.core.eventbus.LocalMessageCodec;
import dev.vertique.core.eventbus.Result;
import dev.vertique.inboxoutbox.DeadlineResult;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxOutcome;
import dev.vertique.inboxoutbox.OutboxPermanentFailure;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.inboxoutbox.Permit;
import dev.vertique.inboxoutbox.TransactionalMessageContext;
import dev.vertique.resilience.Resilience;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceRequestSender;
import dev.vertique.services.ServiceSupervisor;
import dev.vertique.services.config.ServicesConfig;
import dev.vertique.services.resilience.ServiceResilienceConfigAdapter;
import dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.Entry;
import dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.Parcel;
import dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.Probe;
import dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.Scenario;
import dev.vertique.workflow.postgresql.engine.HandoffPreparationChecks.Wiring;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Proves, on the production sender over a real event bus, that a claimed bounded entry which has been given its
 * permission classifies every transport fault, every missing or broken result and every legitimate null reply exactly
 * as the ordinary service handler classifies the same row over the same bus. The ordinary handler is the oracle, so
 * the classification rules are not restated here; what is pinned is only that each fault was actually exercised.
 *
 * <p>The bus carries real {@link DispatchEnvelope}s through the local codec, so the typed deadline that the companion
 * installs is read back from what the target actually received.
 */
final class HandoffBusChecks {

    /** The explicit send timeout of the production sender; short, and awaited through the sender's own future. */
    private static final long SEND_TIMEOUT_MS = 250;

    private HandoffBusChecks() {}

    /** What the target does with a request, or what stands in for the transport. */
    enum Behavior {
        SUCCESS(true, false),
        NULL_VALUE(true, false),
        FAILURE(true, false),
        PERMANENT(true, false),
        DROPPED_REPLY(true, false),
        DELAYED_REPLY(true, false),
        RECIPIENT_FAILURE(true, false),
        NULL_RESULT(true, false),
        MALFORMED_RESULT(true, false),
        OVERSIZED_REQUEST(true, false),
        OVERSIZED_REPLY_REFUSED(true, true),
        NO_HANDLER(false, false),
        SERVICE_UNAVAILABLE(false, false),
        SENDER_THROWS(true, false),
        SENDER_FAILS(true, false),
        SENDER_NULL_FUTURE(true, false);

        /** Whether a recipient or a scripted sender captures the request. */
        final boolean recordsEnvelope;

        /** Whether the outcome consumer refuses the reply value it is given. */
        final boolean refusesValue;

        Behavior(boolean recordsEnvelope, boolean refusesValue) {
            this.recordsEnvelope = recordsEnvelope;
            this.refusesValue = refusesValue;
        }

        boolean mocksSender() {
            return this == SENDER_THROWS || this == SENDER_FAILS || this == SENDER_NULL_FUTURE;
        }
    }

    /** A service failure the target marks as permanent. */
    static final class PermanentProblem extends RuntimeException implements OutboxPermanentFailure {}

    // --- Classification after a permission ---

    /**
     * Runs every behavior at a nonfinal and at the last attempt.
     *
     * @param vertx the Vert.x instance of the test
     * @throws Exception when a scenario cannot be set up
     */
    static void classifyAfterPermit(Vertx vertx) throws Exception {
        List<String> failures = new ArrayList<>();
        for (Behavior behavior : Behavior.values()) {
            for (int attempt : new int[] {0, MAX_ATTEMPTS - 1}) {
                run(failures, behavior + " at attempt " + attempt, () -> sameAsOrdinary(vertx, behavior, attempt));
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(failures.size() + " bus scenario(s) failed:\n\n" + String.join("\n\n", failures));
        }
    }

    private static void sameAsOrdinary(Vertx vertx, Behavior behavior, int attempt) throws Exception {
        String label = behavior + " at attempt " + attempt;
        try (Bus bus = new Bus(vertx, behavior)) {
            Observation oracle = observe(bus, behavior, attempt, false);
            Observation subject = observe(bus, behavior, attempt, true);

            assertThat(oracle.sends()).as(label + ": ordinary sender calls").isOne();
            assertThat(subject.sends()).as(label + ": bounded sender calls").isOne();
            assertThat(subject.result())
                    .as(label + ": the native classification of the result")
                    .isEqualTo(oracle.result());
            if (behavior == Behavior.SENDER_NULL_FUTURE && attempt + 1 == MAX_ATTEMPTS) {
                // A null future escapes the ordinary send path before it can report a terminal failure.
                assertThat(oracle.outcomes()).as(label + ": ordinary recovery").isEmpty();
                assertThat(subject.outcomes())
                        .as(label + ": a broken sender still consumes the authorized final attempt")
                        .containsExactly("failure(RETRIES_EXHAUSTED)#" + MAX_ATTEMPTS);
            } else {
                assertThat(subject.outcomes())
                        .as(label + ": the native reports to the consumer")
                        .isEqualTo(oracle.outcomes());
            }
            assertThat(oracle.authorizations())
                    .as(label + ": the ordinary path asks for no permission")
                    .isZero();
            assertThat(subject.authorizations())
                    .as(label + ": one fresh permission for the one handoff")
                    .isEqualTo(1);
            assertThat(subject.events())
                    .as(label + ": the permission comes before any send or report")
                    .startsWith("authorize");
            switch (behavior) {
                case SUCCESS ->
                    assertThat(subject.outcomes())
                            .as(label + ": a reply is recorded once")
                            .containsExactly("success(reserved)#" + (attempt + 1));
                case NULL_VALUE ->
                    assertThat(subject.outcomes())
                            .as(label + ": a legitimate null reply is a success")
                            .containsExactly("success(null)#" + (attempt + 1));
                case OVERSIZED_REQUEST ->
                    assertThat(subject.outcomes())
                            .as(label + ": the whole request reached the target")
                            .containsExactly("success(seen:1000000)#" + (attempt + 1));
                default -> {}
            }
        }
    }

    /** What one handler did with one entry. */
    record Observation(String result, List<String> outcomes, int sends, int authorizations, List<String> events) {}

    private static Observation observe(Bus bus, Behavior behavior, int attempt, boolean bounded) throws Exception {
        Entry entry = Entry.at(attempt);
        if (behavior == Behavior.OVERSIZED_REQUEST) {
            entry = entry.withPayload(new JsonObject().put("reference", "r".repeat(1_000_000)));
        }
        Wiring wiring = bus.wire();
        if (behavior.refusesValue) {
            wiring.consumer.record(() -> Future.failedFuture(new IllegalArgumentException("reply too large")));
        }
        OutboxPublishResult result;
        if (bounded) {
            wiring.consumer.permit(Permit.SEND);
            DeadlineResult answer = await(wiring.bounded.publishClaimed(entry.envelope(), entry.claim()));
            assertThat(answer)
                    .as(behavior + ": a permitted entry answers with an attempt")
                    .isInstanceOf(DeadlineResult.Attempt.class);
            result = ((DeadlineResult.Attempt) answer).result();
        } else {
            result = await(wiring.ordinary.publish(entry.envelope()));
        }
        List<String> outcomes = new ArrayList<>();
        for (OutboxOutcome outcome : wiring.consumer.outcomes) {
            outcomes.add(describe(outcome));
        }
        assertThat(wiring.sent)
                .as(behavior + ": envelope captured by recipient or scripted sender")
                .hasSize(behavior.recordsEnvelope ? 1 : 0);
        int sends = (int) wiring.events.stream().filter("send"::equals).count();
        return new Observation(
                result.getClass().getSimpleName(),
                List.copyOf(outcomes),
                sends,
                wiring.consumer.authorizations.size(),
                List.copyOf(wiring.events));
    }

    private static String describe(OutboxOutcome outcome) {
        if (outcome instanceof OutboxOutcome.Success success) {
            Object value = success.value();
            String shown = value instanceof String text && text.length() > 64
                    ? "String[" + text.length() + "]"
                    : String.valueOf(value);
            return "success(" + shown + ")#" + success.attempts();
        }
        OutboxOutcome.Failure failure = (OutboxOutcome.Failure) outcome;
        return "failure(" + failure.kind() + ")#" + failure.attempts();
    }

    // --- The typed deadline on the wire ---

    /**
     * The target receives, through the production sender and the local codec, exactly the claimed bounds and the
     * durable carrier, with the message context, and the permission came before the send.
     *
     * @param vertx the Vert.x instance of the test
     * @throws Exception when a scenario cannot be set up
     */
    static void typedDeadlineCrossesTheBus(Vertx vertx) throws Exception {
        try (Bus bus = new Bus(vertx, Behavior.SUCCESS)) {
            Entry entry = Entry.at(0);
            Wiring wiring = bus.wire();
            wiring.consumer.permit(Permit.SEND);

            DeadlineResult answer = await(wiring.bounded.publishClaimed(entry.envelope(), entry.claim()));

            assertThat(answer).isInstanceOf(DeadlineResult.Attempt.class);
            assertThat(((DeadlineResult.Attempt) answer).result()).isInstanceOf(OutboxPublishResult.Success.class);
            assertThat(wiring.sent).as("the target received one request").hasSize(1);
            DispatchEnvelope<?> received = wiring.sent.getFirst();
            assertThat(received.metadata().context(DispatchDeadline.class))
                    .as("the deadline the target received")
                    .contains(new DispatchDeadline(DEADLINE, EXPIRES, entry.carrier()));
            assertThat(received.metadata().context(TransactionalMessageContext.class))
                    .as("the message context the target received")
                    .hasValueSatisfying(
                            context -> assertThat(context.replyHandle()).isEqualTo(entry.handle()));
            assertThat(received.payload()).as("the decoded request").isEqualTo(new Parcel("P7"));
            assertThat(wiring.events)
                    .as("one fresh permission, then the one send, then the recorded reply")
                    .containsExactly("authorize", "send", "outcome");
        }
    }

    /**
     * An ordinary entry whose durable context decoded to a deadline reaches the target without one.
     *
     * @param vertx the Vert.x instance of the test
     * @throws Exception when a scenario cannot be set up
     */
    static void ordinarySendCarriesNoDeadline(Vertx vertx) throws Exception {
        try (Bus bus = new Bus(vertx, Behavior.SUCCESS)) {
            Entry entry = Entry.at(0).withoutHandle().withHeaders(Map.of(DispatchDeadline.class.getName(), "forged"));
            Wiring wiring = bus.wire();
            wiring.propagate(
                    Map.of(DispatchDeadline.class.getName(), new DispatchDeadline(DEADLINE, EXPIRES, entry.carrier())));

            OutboxPublishResult result = await(wiring.ordinary.publish(entry.envelope()));

            assertThat(result).isInstanceOf(OutboxPublishResult.Success.class);
            assertThat(wiring.sent).as("the target received one request").hasSize(1);
            assertThat(wiring.sent.getFirst().metadata().dispatchContext())
                    .as("what the target received")
                    .doesNotContainKey(DispatchDeadline.class.getName());
            assertThat(wiring.consumer.authorizations)
                    .as("an ordinary entry needs no permission")
                    .isEmpty();
        }
    }

    // --- The bus ---

    /**
     * An address on the real event bus with the behavior of one target, and the production sender over it. Every
     * resource it opens is closed by {@link #close()}.
     */
    static final class Bus implements AutoCloseable {
        private static final DeliveryOptions REPLY = new DeliveryOptions().setCodecName("dispatch.result");

        private final Vertx vertx;
        private final Behavior behavior;
        private final String address = "services/handoff/" + UUID.randomUUID();
        private final Resilience resilience;
        private final ServiceRequestSender production;
        private final MessageConsumer<Object> consumer;
        private final List<Message<Object>> held = new CopyOnWriteArrayList<>();
        private volatile Wiring current;

        Bus(Vertx vertx, Behavior behavior) throws Exception {
            this.vertx = vertx;
            this.behavior = behavior;
            register("dispatch.envelope");
            register("dispatch.result");
            this.resilience = Resilience.create(vertx);
            ServiceSupervisor supervisor = mock(ServiceSupervisor.class);
            // The sender asks the supervisor first, including when no recipient can receive a request.
            when(supervisor.isAvailable(Probe.class)).thenAnswer(ignored -> {
                current.events.add("send");
                return behavior != Behavior.SERVICE_UNAVAILABLE;
            });
            ServicesConfig config = ServicesConfig.fromConfig(
                    new JsonObject().put("services", new JsonObject().put("sendTimeoutMs", SEND_TIMEOUT_MS)),
                    new DefaultConfigParser(DefaultConfigMapper.lenient()));
            this.production = new ServiceRequestSender(
                    new EventBusClient(vertx, new EventBusExceptionMapper()),
                    supervisor,
                    new ServiceResilienceConfigAdapter(resilience, config, config.index(), Optional.empty()));
            if (behavior == Behavior.NO_HANDLER) {
                this.consumer = null;
            } else {
                this.consumer = vertx.eventBus().<Object>consumer(address, this::receive);
                await(consumer.completion());
            }
        }

        /** The handler under test, over this bus. */
        Wiring wire() throws Exception {
            Wiring wiring = new Wiring(
                    HandoffPreparationChecks.meta(Parcel.class, true, false, address),
                    DispatchEnvelopeBuilder.forTesting(),
                    this::senderFor);
            current = wiring;
            return wiring;
        }

        private ServiceRequestSender senderFor(Wiring wiring) {
            if (!behavior.mocksSender()) {
                return production;
            }
            ServiceRequestSender sender = mock(ServiceRequestSender.class);
            when(sender.send(any(ResolvedServiceTarget.class), any(DispatchEnvelope.class)))
                    .thenAnswer(invocation -> {
                        wiring.events.add("send");
                        wiring.sent.add(invocation.getArgument(1));
                        return switch (behavior) {
                            case SENDER_THROWS -> throw new IllegalStateException("sender defect");
                            case SENDER_FAILS -> Future.failedFuture(new IllegalStateException("transport down"));
                            default -> null;
                        };
                    });
            return sender;
        }

        private void receive(Message<Object> message) {
            Wiring wiring = current;
            DispatchEnvelope<?> envelope = (DispatchEnvelope<?>) message.body();
            wiring.sent.add(envelope);
            switch (behavior) {
                case SUCCESS -> message.reply(Result.success("reserved"), REPLY);
                case NULL_VALUE -> message.reply(Result.success(null), REPLY);
                case FAILURE -> message.reply(Result.failure(new IllegalStateException("target failed")), REPLY);
                case PERMANENT -> message.reply(Result.failure(new PermanentProblem()), REPLY);
                case DROPPED_REPLY -> {}
                case DELAYED_REPLY -> held.add(message);
                case RECIPIENT_FAILURE -> message.fail(500, "target rejected the request");
                case NULL_RESULT -> message.reply(null);
                case MALFORMED_RESULT -> message.reply("not a result");
                case OVERSIZED_REQUEST ->
                    message.reply(
                            Result.success("seen:"
                                    + ((Parcel) envelope.payload()).reference().length()),
                            REPLY);
                case OVERSIZED_REPLY_REFUSED -> message.reply(Result.success("x".repeat(300_000)), REPLY);
                default -> message.fail(500, "no behavior for " + behavior);
            }
        }

        private void register(String codec) {
            try {
                vertx.eventBus().registerCodec(new LocalMessageCodec<>(codec));
            } catch (IllegalStateException alreadyRegistered) {
                // a codec of an earlier test on the same Vert.x instance is the same local codec
            }
        }

        @Override
        public void close() throws Exception {
            try {
                if (consumer != null) {
                    await(consumer.unregister());
                }
                // A reply that arrives after the sender gave up reaches nobody.
                for (Message<Object> late : held) {
                    late.reply(Result.success("late"), REPLY);
                }
            } finally {
                await(resilience.close());
            }
        }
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
}
