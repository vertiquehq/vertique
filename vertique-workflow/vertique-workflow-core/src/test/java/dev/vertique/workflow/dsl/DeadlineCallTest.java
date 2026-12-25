// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.vertique.workflow.contract.WorkflowContract;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.ops.ServiceFailure;
import dev.vertique.workflow.plan.CompleteNode;
import dev.vertique.workflow.plan.DefaultRaceSafetyTargetRegistry;
import dev.vertique.workflow.plan.RaceSafetyTargetContributor;
import dev.vertique.workflow.plan.ServiceDispatchNode;
import dev.vertique.workflow.plan.TimerSpec;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.plan.WorkflowNode;
import dev.vertique.workflow.plan.WorkflowPlan;
import dev.vertique.workflow.plan.WorkflowPlanValidator;
import dev.vertique.workflow.registry.CallbackId;
import dev.vertique.workflow.registry.DeadlinePlanProbe;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.RuntimeWorkflow;
import dev.vertique.workflow.registry.WorkflowCallbackRegistry;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import dev.vertique.workflow.types.DefaultWorkflowTypeNames;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies a bounded service call with an exclusive admission deadline and a step to take when admission is too late.
 *
 * <p>The parcel probe below is the native example: one call with four distinct successors, built through both build
 * overloads and through registration. It must carry the declared target, the five callbacks, the routes, the reply
 * type and the thirty second budget.
 */
class DeadlineCallTest {

    private static final String DEFINITION = "parcel";
    private static final long VERSION = 1L;
    private static final Instant CUTOFF = Instant.parse("2030-01-02T12:00:00Z");

    record Parcel(String request, Instant cutoff, String phase) {
        static Parcel of(String request) {
            return new Parcel(request, CUTOFF, "new");
        }

        Parcel tracked(Tracking tracking) {
            return new Parcel(request, cutoff, "tracked:" + tracking.code());
        }

        Parcel failed(ServiceFailure failure) {
            return new Parcel(request, cutoff, "failed:" + failure.reason());
        }

        Parcel timedOut() {
            return new Parcel(request, cutoff, "timed-out");
        }
    }

    record Tracking(String code) {}

    @WorkflowContract
    interface Contract {}

    /** The native example: one bounded call, four distinct successors. */
    static final class ProbeDefinition implements WorkflowDefinition<Parcel, Contract> {
        @Override
        public Class<Contract> contract() {
            return Contract.class;
        }

        @Override
        public Class<Parcel> stateType() {
            return Parcel.class;
        }

        @Override
        public String definitionId() {
            return DEFINITION;
        }

        @Override
        public long definitionVersion() {
            return VERSION;
        }

        @Override
        public void define(WorkflowBuilder<Parcel> wf) {
            wf.init(String.class, Parcel::of).initialStep("probe");
            wf.call("probe", "parcel.track", s -> s.request())
                    .before(Parcel::cutoff, "closed")
                    .onReply(Tracking.class, Parcel::tracked)
                    .toStepOnReply("received")
                    .onFailure(Parcel::failed)
                    .toStepOnFailure("unavailable")
                    .timeoutAfter(Duration.ofSeconds(30))
                    .onTimeout(Parcel::timedOut)
                    .toStepOnTimeout("noReply");
            wf.complete("received");
            wf.complete("unavailable");
            wf.complete("noReply");
            wf.complete("closed");
        }
    }

    private static WorkflowBuilder<Parcel> defined() {
        WorkflowBuilder<Parcel> wf = new WorkflowBuilder<>();
        new ProbeDefinition().define(wf);
        return wf;
    }

    @Test
    @DisplayName("the probe compiles with its target, five callbacks, routes, reply type and budget")
    void compileProbe() {
        WorkflowBuilder<Parcel> twoArguments = defined();
        WorkflowPlan fromTwoArguments = twoArguments.build(DEFINITION, VERSION);
        WorkflowBuilder<Parcel> threeArguments = defined();
        WorkflowPlan fromThreeArguments = threeArguments.build(DEFINITION, VERSION, Parcel.class.getName());

        assertProbe(fromTwoArguments, twoArguments.callbackRegistry());
        assertProbe(fromThreeArguments, threeArguments.callbackRegistry());
        assertThat(threeArguments.signalPayloadTypes()).containsEntry("vertique.reply.ok.probe", Tracking.class);
        assertThat(threeArguments.nameBinding(Parcel.class)).containsKey(Tracking.class.getName());

        DefaultWorkflowRegistry registry = new DefaultWorkflowRegistry(null, Set.of(), new DefaultWorkflowTypeNames());
        registry.register(new ProbeDefinition());
        RuntimeWorkflow registered = registry.resolve(new DefinitionKey(WorkflowScopes.DEFAULT, DEFINITION, VERSION));
        assertProbe(registered.plan(), registered.callbacks());
        assertThat(registered.signalPayloadTypes()).containsEntry("vertique.reply.ok.probe", Tracking.class);
    }

    private static void assertProbe(WorkflowPlan plan, WorkflowCallbackRegistry callbacks) {
        assertThat(plan.initialStepId()).isEqualTo("probe");
        assertThat(plan.nodes().stream().map(n -> n.stepId()).toList())
                .containsExactly("probe", "probe.reply", "received", "unavailable", "noReply", "closed");

        ServiceDispatchNode dispatch = (ServiceDispatchNode) plan.nodes().get(0);
        assertThat(dispatch.targetId()).isEqualTo("parcel.track");
        assertThat(dispatch.payloadCallbackId()).isEqualTo(new CallbackId("probe.payload"));
        assertThat(dispatch.compensationStepId()).isNull();
        assertThat(dispatch.nextStepId()).isEqualTo("probe.reply");

        WaitSignalNode wait = (WaitSignalNode) plan.nodes().get(1);
        assertThat(wait.signalName()).isEqualTo("vertique.reply.ok.probe");
        assertThat(wait.payloadTypeName()).isEqualTo(Tracking.class.getName());
        assertThat(wait.stateUpdaterCallbackId()).isEqualTo(new CallbackId("probe.reply.updater"));
        assertThat(wait.nextStepId()).isEqualTo("received");
        assertThat(wait.reply().callStepId()).isEqualTo("probe");
        assertThat(wait.reply().failureSignalName()).isEqualTo("vertique.reply.failed.probe");
        assertThat(wait.reply().failureUpdaterCallbackId()).isEqualTo(new CallbackId("probe.reply.failureUpdater"));
        assertThat(wait.reply().failureNextStepId()).isEqualTo("unavailable");
        assertThat(wait.reply().completesLater()).isFalse();
        assertThat(wait.timeout().timeout()).isEqualTo(new TimerSpec.After(Duration.ofSeconds(30)));
        assertThat(wait.timeout().onTimeoutMutatorCallbackId()).isEqualTo(new CallbackId("probe.reply.timeoutMutator"));
        assertThat(wait.timeout().timeoutNextStepId()).isEqualTo("noReply");
        assertThat(plan.nodes().subList(2, 6)).allMatch(CompleteNode.class::isInstance);

        // The five callbacks resolve and are the functions the example supplied.
        Parcel parcel = Parcel.of("P7");
        assertThat(callbacks
                        .<Parcel>payloadFactory(dispatch.payloadCallbackId())
                        .apply(parcel))
                .isEqualTo("P7");
        assertThat(callbacks.<Parcel>stateUpdater(wait.stateUpdaterCallbackId()).apply(parcel, new Tracking("T1")))
                .isEqualTo(parcel.tracked(new Tracking("T1")));
        ServiceFailure failure = new ServiceFailure(ServiceFailure.Reason.PERMANENT, 1);
        assertThat(callbacks
                        .<Parcel>stateUpdater(wait.reply().failureUpdaterCallbackId())
                        .apply(parcel, failure))
                .isEqualTo(parcel.failed(failure));
        assertThat(callbacks
                        .<Parcel>stateMutator(wait.timeout().onTimeoutMutatorCallbackId())
                        .apply(parcel))
                .isEqualTo(parcel.timedOut());
        assertThat(callbacks
                        .<Parcel>timerResolver(new CallbackId("probe.deadlineResolver"))
                        .apply(parcel))
                .isEqualTo(CUTOFF);
    }

    // ---------------------------------------------------------------------------------------------
    // Shapes shared by the cases below
    // ---------------------------------------------------------------------------------------------

    private static final String STATE = Parcel.class.getName();

    private static WorkflowBuilder<Parcel> start() {
        WorkflowBuilder<Parcel> wf = new WorkflowBuilder<>();
        wf.init(String.class, Parcel::of).initialStep("probe");
        return wf;
    }

    private static WorkflowBuilder<Parcel>.CallBuilder probe(WorkflowBuilder<Parcel> wf) {
        return wf.call("probe", "parcel.track", s -> s.request());
    }

    private static WorkflowBuilder<Parcel>.CallBuilder guarded(WorkflowBuilder<Parcel> wf) {
        return probe(wf).before(Parcel::cutoff, "closed");
    }

    private static WorkflowBuilder<Parcel>.SignalWaitWithNextStep replies(WorkflowBuilder<Parcel>.CallBuilder call) {
        return call.onReply(Tracking.class, Parcel::tracked)
                .toStepOnReply("received")
                .onFailure(Parcel::failed)
                .toStepOnFailure("unavailable");
    }

    private static void finish(WorkflowBuilder<Parcel>.SignalWaitWithNextStep tail) {
        tail.timeoutAfter(Duration.ofSeconds(30)).onTimeout(Parcel::timedOut).toStepOnTimeout("noReply");
    }

    private static void terminals(WorkflowBuilder<Parcel> wf) {
        wf.complete("received");
        wf.complete("unavailable");
        wf.complete("noReply");
        wf.complete("closed");
    }

    /** A complete, valid bounded call whose elapsed successor is the given step. */
    private static void chain(WorkflowBuilder<Parcel> wf, String elapsed) {
        finish(replies(probe(wf).before(Parcel::cutoff, elapsed)));
        terminals(wf);
    }

    /** An ordinary call, so that a case can aim an edge at a wait that is not the probe's own. */
    private static void otherCall(WorkflowBuilder<Parcel> wf, String successor) {
        wf.call("other", "parcel.other", s -> s.request())
                .onReply(Tracking.class, Parcel::tracked)
                .toStepOnReply(successor)
                .onFailure(Parcel::failed)
                .toStepOnFailure("unavailable")
                .timeoutAfter(Duration.ofSeconds(30))
                .onTimeout(Parcel::timedOut)
                .toStepOnTimeout("noReply");
    }

    private static void swallow(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            // the declaration goes on, as an application that catches the error would
        }
    }

    private static Throwable thrownBy(Runnable action) {
        try {
            action.run();
            return null;
        } catch (Throwable thrown) {
            return thrown;
        }
    }

    private static WorkflowPlan plan(Consumer<WorkflowBuilder<Parcel>> body) {
        WorkflowBuilder<Parcel> wf = start();
        body.accept(wf);
        return wf.build(DEFINITION, VERSION, STATE);
    }

    private static WorkflowPlan guardedPlan(String elapsed, Function<Parcel, Instant> resolver, Duration budget) {
        return plan(wf -> {
            finish(replies(wf.call("probe", "parcel.track", s -> s.request()).before(resolver, elapsed)), budget);
            terminals(wf);
            if (!List.of("received", "unavailable", "noReply", "closed").contains(elapsed)) {
                wf.complete(elapsed);
            }
        });
    }

    private static void finish(WorkflowBuilder<Parcel>.SignalWaitWithNextStep tail, Duration budget) {
        tail.timeoutAfter(budget).onTimeout(Parcel::timedOut).toStepOnTimeout("noReply");
    }

    private static WorkflowPlan ordinaryPlan() {
        return plan(wf -> {
            finish(replies(probe(wf)));
            terminals(wf);
        });
    }

    private static WorkflowDefinition<Parcel, Contract> definitionOf(Consumer<WorkflowBuilder<Parcel>> body) {
        return new WorkflowDefinition<>() {
            @Override
            public Class<Contract> contract() {
                return Contract.class;
            }

            @Override
            public Class<Parcel> stateType() {
                return Parcel.class;
            }

            @Override
            public String definitionId() {
                return DEFINITION;
            }

            @Override
            public long definitionVersion() {
                return VERSION;
            }

            @Override
            public void define(WorkflowBuilder<Parcel> wf) {
                wf.init(String.class, Parcel::of).initialStep("probe");
                body.accept(wf);
            }
        };
    }

    private static DefaultWorkflowRegistry registry() {
        return new DefaultWorkflowRegistry(
                new WorkflowPlanValidator(new DefaultRaceSafetyTargetRegistry(Set.<RaceSafetyTargetContributor>of())),
                Set.of(),
                new DefaultWorkflowTypeNames());
    }

    // ---------------------------------------------------------------------------------------------
    // Refused declarations
    // ---------------------------------------------------------------------------------------------

    /**
     * One declaration that must be refused.
     *
     * @param name what is wrong with it, for the report
     * @param type the exception type the declaration is refused with
     * @param mention text the refusal must contain, empty when its wording does not matter
     * @param body the declaration, after {@code init} and the initial step
     */
    private record Refusal(
            String name, Class<? extends Throwable> type, String mention, Consumer<WorkflowBuilder<Parcel>> body) {}

    private static Refusal definition(String name, String mention, Consumer<WorkflowBuilder<Parcel>> body) {
        return new Refusal(name, WorkflowDefinitionException.class, mention, body);
    }

    private static Refusal duration(String name, Duration budget) {
        return new Refusal(name, IllegalArgumentException.class, "", wf -> {
            finish(replies(guarded(wf)), budget);
            terminals(wf);
        });
    }

    private static void forkAround(WorkflowBuilder<Parcel> wf, String firstBranchStart) {
        wf.fork("fork").branch("a", firstBranchStart).branch("b", "side-b").join("join");
        wf.complete("side-a");
        wf.complete("side-b");
        wf.join("join")
                .allRequired((s, results) -> s)
                .toStep("received")
                .onFailure("unavailable")
                .endJoin();
    }

    private static List<Refusal> refusals() {
        List<Refusal> cases = new ArrayList<>();

        // Arguments. Every chain is complete, so the argument is the only fault.
        cases.add(definition("no resolver", "", wf -> {
            finish(replies(probe(wf).before(null, "closed")));
            terminals(wf);
        }));
        cases.add(definition("no elapsed step", "", wf -> {
            finish(replies(probe(wf).before(Parcel::cutoff, null)));
            terminals(wf);
        }));
        cases.add(definition("empty elapsed step", "", wf -> {
            finish(replies(probe(wf).before(Parcel::cutoff, "")));
            terminals(wf);
        }));
        cases.add(definition("blank elapsed step", "", wf -> {
            finish(replies(probe(wf).before(Parcel::cutoff, "   ")));
            terminals(wf);
        }));
        cases.add(definition("elapsed step that is not Unicode", "", wf -> {
            finish(replies(probe(wf).before(Parcel::cutoff, "\uD800")));
            terminals(wf);
            wf.complete("\uD800");
        }));
        cases.add(definition("second before", "", wf -> {
            var call = probe(wf).before(Parcel::cutoff, "closed").before(Parcel::cutoff, "closed");
            finish(replies(call));
            terminals(wf);
        }));

        // The timeout. Only a relative budget of whole milliseconds is allowed.
        cases.add(definition("no timeout", "probe", wf -> {
            replies(guarded(wf)).build();
            terminals(wf);
        }));
        cases.add(definition("absolute timeout", "probe", wf -> {
            replies(guarded(wf)).timeoutAt(CUTOFF).toStepOnTimeout("noReply");
            terminals(wf);
        }));
        cases.add(definition("timeout from state", "probe", wf -> {
            replies(guarded(wf)).timeoutFromState(Parcel::cutoff).toStepOnTimeout("noReply");
            terminals(wf);
        }));
        cases.add(duration("zero budget", Duration.ZERO));
        cases.add(duration("negative budget", Duration.ofSeconds(-30)));
        cases.add(duration("budget below a millisecond", Duration.ofNanos(500_000)));
        cases.add(duration("fractional millisecond budget", Duration.ofNanos(1_500_000)));
        cases.add(
                duration("budget beyond a signed long of milliseconds", Duration.ofSeconds(Long.MAX_VALUE / 1000 + 1)));

        // Features a bounded call cannot combine with.
        cases.add(definition("completes later", "probe", wf -> {
            finish(replies(guarded(wf).completesLater()));
            terminals(wf);
        }));
        cases.add(definition("compensation after before", "probe", wf -> {
            finish(replies(guarded(wf).compensateWith("undo")));
            terminals(wf);
            wf.compensate("undo", "probe", "parcel.cancel", s -> s.request());
        }));
        cases.add(definition("compensation before before", "probe", wf -> {
            finish(replies(probe(wf).compensateWith("undo").before(Parcel::cutoff, "closed")));
            terminals(wf);
            wf.compensate("undo", "probe", "parcel.cancel", s -> s.request());
        }));

        // The elapsed successor must be an ordinary main step that suspends before it can come back.
        cases.add(definition("elapsed step that does not exist", "nowhere", wf -> chain(wf, "nowhere")));
        cases.add(definition("elapsed step is the call's own wait", "probe.reply", wf -> chain(wf, "probe.reply")));
        cases.add(definition("elapsed step is the call itself", "probe", wf -> chain(wf, "probe")));
        cases.add(definition("elapsed step is another call's wait", "other.reply", wf -> {
            otherCall(wf, "received");
            chain(wf, "other.reply");
        }));
        cases.add(definition("elapsed step loops back through another dispatch", "bounce", wf -> {
            wf.dispatch("bounce", "parcel.bounce", s -> s.request(), "probe");
            chain(wf, "bounce");
        }));
        cases.add(definition("elapsed step is a compensation", "undo", wf -> {
            wf.dispatchWithCompensation("charge", "parcel.charge", s -> s.request(), "undo", "closed");
            wf.compensate("undo", "charge", "parcel.refund", s -> s.request());
            chain(wf, "undo");
        }));
        cases.add(definition("elapsed step is a join", "join", wf -> {
            forkAround(wf, "side-a");
            chain(wf, "join");
        }));
        cases.add(definition("elapsed step is inside a branch", "side-a", wf -> {
            forkAround(wf, "side-a");
            chain(wf, "side-a");
        }));

        // The synthetic wait is entered through its own call and nothing else.
        cases.add(definition("another dispatch enters the wait", "probe.reply", wf -> {
            wf.dispatch("feeder", "parcel.feed", s -> s.request(), "probe.reply");
            chain(wf, "closed");
        }));
        cases.add(definition("another call's reply route enters the wait", "probe.reply", wf -> {
            otherCall(wf, "probe.reply");
            chain(wf, "closed");
        }));

        // A bounded call cannot be reached from a branch, directly or through other steps.
        cases.add(definition("branch starts at the call", "probe", wf -> {
            forkAround(wf, "probe");
            chain(wf, "closed");
        }));
        cases.add(definition("branch reaches the call through another step", "probe", wf -> {
            wf.dispatch("pre", "parcel.pre", s -> s.request(), "probe");
            forkAround(wf, "pre");
            chain(wf, "closed");
        }));

        // Stages kept after the chain ended cannot change what was already declared.
        cases.add(definition("before added to a finished call", "", wf -> {
            var call = probe(wf);
            finish(replies(call));
            terminals(wf);
            call.before(Parcel::cutoff, "closed");
        }));
        cases.add(definition("completesLater added to a finished call", "", wf -> {
            var call = guarded(wf);
            finish(replies(call));
            terminals(wf);
            call.completesLater();
        }));
        cases.add(definition("compensation added to a finished call", "", wf -> {
            var call = guarded(wf);
            finish(replies(call));
            terminals(wf);
            call.compensateWith("undo");
        }));
        cases.add(definition("timeout ended twice", "", wf -> {
            var tail = replies(guarded(wf));
            finish(tail);
            finish(tail);
            terminals(wf);
        }));
        cases.add(definition("failure route ended twice", "", wf -> {
            var failure = guarded(wf)
                    .onReply(Tracking.class, Parcel::tracked)
                    .toStepOnReply("received")
                    .onFailure(Parcel::failed);
            finish(failure.toStepOnFailure("unavailable"));
            swallow(() -> failure.toStepOnFailure("unavailable"));
            terminals(wf);
        }));

        // A declaration that was refused and caught keeps the whole build refused, however it goes on.
        cases.add(definition("no resolver, caught and repaired", "", wf -> {
            var call = probe(wf);
            swallow(() -> call.before(null, "closed"));
            call.before(Parcel::cutoff, "closed");
            finish(replies(call));
            terminals(wf);
        }));
        cases.add(definition("blank elapsed step, caught and repaired", "", wf -> {
            var call = probe(wf);
            swallow(() -> call.before(Parcel::cutoff, ""));
            call.before(Parcel::cutoff, "closed");
            finish(replies(call));
            terminals(wf);
        }));
        cases.add(definition("second before, caught", "", wf -> {
            var call = guarded(wf);
            swallow(() -> call.before(Parcel::cutoff, "closed"));
            finish(replies(call));
            terminals(wf);
        }));
        cases.add(definition("zero budget, caught and repaired", "", wf -> {
            var tail = replies(guarded(wf));
            swallow(() -> finish(tail, Duration.ZERO));
            finish(tail);
            terminals(wf);
        }));

        // Stages kept in the middle of the chain cannot declare a step twice before the call is completed. Each
        // chain below is complete and valid without the second use, which is caught, so a builder that lets the
        // repeat through builds a plan and the case fails on that.
        cases.add(definition("success route declared twice, caught", "", wf -> {
            var reply = guarded(wf).onReply(Tracking.class, Parcel::tracked);
            var routed = reply.toStepOnReply("received");
            swallow(() -> reply.toStepOnReply("received"));
            finish(routed.onFailure(Parcel::failed).toStepOnFailure("unavailable"));
            terminals(wf);
        }));
        cases.add(definition("budget declared twice before either timeout ends, caught", "", wf -> {
            var tail = replies(guarded(wf));
            var first = tail.timeoutAfter(Duration.ofSeconds(30));
            swallow(() -> tail.timeoutAfter(Duration.ofSeconds(31)));
            first.onTimeout(Parcel::timedOut).toStepOnTimeout("noReply");
            terminals(wf);
        }));
        cases.add(definition("timeout mutator declared twice before the timeout ends, caught", "", wf -> {
            var timeout = replies(guarded(wf)).timeoutAfter(Duration.ofSeconds(30));
            var mutator = timeout.onTimeout(Parcel::timedOut);
            swallow(() -> timeout.onTimeout(parcel -> parcel));
            mutator.toStepOnTimeout("noReply");
            terminals(wf);
        }));
        cases.add(definition("identity timeout ends a call whose mutator was declared", "", wf -> {
            var timeout = replies(guarded(wf)).timeoutAfter(Duration.ofSeconds(30));
            timeout.onTimeout(Parcel::timedOut);
            timeout.toStepOnTimeout("noReply");
            terminals(wf);
        }));
        cases.add(definition("identity timeout over a declared mutator, caught and repaired", "", wf -> {
            var timeout = replies(guarded(wf)).timeoutAfter(Duration.ofSeconds(30));
            var mutator = timeout.onTimeout(Parcel::timedOut);
            swallow(() -> timeout.toStepOnTimeout("noReply"));
            mutator.toStepOnTimeout("noReply");
            terminals(wf);
        }));
        return cases;
    }

    private static String describe(Throwable thrown) {
        return thrown == null ? "nothing" : thrown.getClass().getSimpleName() + ": " + thrown.getMessage();
    }

    @Test
    @DisplayName("every unsupported declaration is refused, and a refused call publishes no plan")
    void rejectInvalidGraph() {
        List<String> problems = new ArrayList<>();
        for (Refusal refusal : refusals()) {
            // Recording and both build overloads on one builder: the first refusal is the one that counts, and no
            // overload may publish a plan once a declaration was refused, even a caught one.
            WorkflowBuilder<Parcel> wf = start();
            Throwable recorded = thrownBy(() -> refusal.body().accept(wf));
            Throwable twoArguments = thrownBy(() -> wf.build(DEFINITION, VERSION));
            Throwable threeArguments = thrownBy(() -> wf.build(DEFINITION, VERSION, STATE));
            Throwable first = recorded != null ? recorded : twoArguments;
            if (!refusal.type().isInstance(first)) {
                problems.add(refusal.name() + ": expected " + refusal.type().getSimpleName() + " but got "
                        + describe(first));
            } else if (!refusal.mention().isEmpty()
                    && (first.getMessage() == null || !first.getMessage().contains(refusal.mention()))) {
                problems.add(
                        refusal.name() + ": the refusal does not name '" + refusal.mention() + "': " + describe(first));
            }
            if (twoArguments == null) {
                problems.add(refusal.name() + ": build(id, version) published a plan");
            }
            if (threeArguments == null) {
                problems.add(refusal.name() + ": build(id, version, state) published a plan");
            }

            // Registration refuses it too, and nothing is registered.
            DefaultWorkflowRegistry registry = registry();
            Throwable registered = thrownBy(() -> registry.register(definitionOf(refusal.body())));
            if (registered == null) {
                problems.add(refusal.name() + ": the definition was registered");
            } else if (!(refusal.type().isInstance(registered) || registered instanceof WorkflowDefinitionException)) {
                problems.add(refusal.name() + ": registration failed with " + describe(registered));
            }
            if (registry.find(new DefinitionKey(WorkflowScopes.DEFAULT, DEFINITION, VERSION))
                    .isPresent()) {
                problems.add(refusal.name() + ": a plan is resolvable after the refusal");
            }
        }
        assertThat(problems).isEmpty();
    }

    @Test
    @DisplayName("the scaffolding of the refused declarations is itself valid without the fault")
    void controlDeclarationsAreAccepted() {
        List<Refusal> controls = List.of(
                new Refusal("bounded call", null, "", wf -> chain(wf, "closed")),
                new Refusal("elapsed step that is an ordinary dispatch", null, "", wf -> {
                    wf.dispatch("bounce", "parcel.bounce", s -> s.request(), "closed");
                    chain(wf, "bounce");
                }),
                new Refusal("another call beside the bounded call", null, "", wf -> {
                    otherCall(wf, "received");
                    chain(wf, "closed");
                }),
                new Refusal("another dispatch that does not enter the wait", null, "", wf -> {
                    wf.dispatch("feeder", "parcel.feed", s -> s.request(), "closed");
                    chain(wf, "closed");
                }),
                new Refusal("compensation beside the bounded call", null, "", wf -> {
                    wf.dispatchWithCompensation("charge", "parcel.charge", s -> s.request(), "undo", "closed");
                    wf.compensate("undo", "charge", "parcel.refund", s -> s.request());
                    chain(wf, "closed");
                }),
                new Refusal("branches that do not reach the call", null, "", wf -> {
                    forkAround(wf, "side-a");
                    chain(wf, "closed");
                }),
                new Refusal("elapsed step that is the success step", null, "", wf -> chain(wf, "received")),
                new Refusal("kept stages each used once", null, "", wf -> {
                    var call = probe(wf);
                    call.before(Parcel::cutoff, "closed");
                    var reply = call.onReply(Tracking.class, Parcel::tracked);
                    var routed = reply.toStepOnReply("received");
                    var failure = routed.onFailure(Parcel::failed);
                    var tail = failure.toStepOnFailure("unavailable");
                    var timeout = tail.timeoutAfter(Duration.ofSeconds(30));
                    var mutator = timeout.onTimeout(Parcel::timedOut);
                    mutator.toStepOnTimeout("noReply");
                    terminals(wf);
                }),
                new Refusal("identity timeout without a declared mutator", null, "", wf -> {
                    var timeout = replies(guarded(wf)).timeoutAfter(Duration.ofSeconds(30));
                    timeout.toStepOnTimeout("noReply");
                    terminals(wf);
                }));
        List<String> problems = new ArrayList<>();
        for (Refusal control : controls) {
            WorkflowBuilder<Parcel> wf = start();
            Throwable thrown = thrownBy(() -> {
                control.body().accept(wf);
                wf.build(DEFINITION, VERSION);
                wf.build(DEFINITION, VERSION, STATE);
                registry().register(definitionOf(control.body()));
            });
            if (thrown != null) {
                problems.add(control.name() + ": " + describe(thrown));
            }
        }
        assertThat(problems).isEmpty();
    }

    @Test
    @DisplayName("a hand-built plan is refused at registration for the same elapsed routes and missing callbacks")
    void rejectHandBuiltPlans() {
        WorkflowBuilder<Parcel> wf = defined();
        WorkflowPlan plan = wf.build(DEFINITION, VERSION, STATE);
        DeadlinePlanProbe.validateGraph(plan);
        DeadlinePlanProbe.validateCallbacks(plan, wf.callbackRegistry());

        List<String> problems = new ArrayList<>();
        for (String elapsed : List.of("probe.reply", "probe", "nowhere")) {
            Throwable thrown = thrownBy(() -> DeadlinePlanProbe.validateGraph(withElapsed(plan, elapsed)));
            if (!(thrown instanceof WorkflowDefinitionException)) {
                problems.add("elapsed step '" + elapsed + "': " + describe(thrown));
            }
        }
        WorkflowNode bounce =
                new ServiceDispatchNode("bounce", "parcel.bounce", new CallbackId("bounce.payload"), null, "probe");
        Throwable cycle = thrownBy(
                () -> DeadlinePlanProbe.validateGraph(withNodes(withElapsed(plan, "bounce"), List.of(bounce))));
        if (!(cycle instanceof WorkflowDefinitionException)) {
            problems.add("cycle through another dispatch: " + describe(cycle));
        }
        WorkflowNode feeder =
                new ServiceDispatchNode("feeder", "parcel.feed", new CallbackId("feeder.payload"), null, "probe.reply");
        Throwable entered = thrownBy(() -> DeadlinePlanProbe.validateGraph(withNodes(plan, List.of(feeder))));
        if (!(entered instanceof WorkflowDefinitionException)) {
            problems.add("second entry into the synthetic wait: " + describe(entered));
        }

        // The resolver is a timer resolver of its own definition: missing, or registered in another family, is refused.
        for (String resolver : List.of("missing.deadlineResolver", "probe.payload", "probe.reply.updater")) {
            Throwable thrown = thrownBy(
                    () -> DeadlinePlanProbe.validateCallbacks(withResolver(plan, resolver), wf.callbackRegistry()));
            if (!(thrown instanceof WorkflowDefinitionException)) {
                problems.add("resolver '" + resolver + "': " + describe(thrown));
            }
        }
        assertThat(problems).isEmpty();
    }

    // ---------------------------------------------------------------------------------------------
    // Identity
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("the elapsed route and the resolver are part of the dispatch node and of the plan hash")
    void hashAndBind() {
        // The deadline is part of the node identity: a hand-built node that differs only in its resolver id or its
        // elapsed step id has another hash, and each hash is the stream the contract describes.
        WorkflowPlan plain = ordinaryPlan();
        Map<String, WorkflowPlan> handBuilt = new LinkedHashMap<>();
        handBuilt.put("elapsed closed", withElapsed(plain, "closed"));
        handBuilt.put("elapsed unavailable", withElapsed(plain, "unavailable"));
        handBuilt.put("other resolver", withResolver(plain, "other.deadlineResolver"));
        Map<String, String> handBuiltHashes = new LinkedHashMap<>();
        handBuiltHashes.put("none", WorkflowBuilder.computePlanHashForTesting(plain));
        handBuilt.forEach((name, built) -> handBuiltHashes.put(name, WorkflowBuilder.computePlanHashForTesting(built)));
        assertThat(Set.copyOf(handBuiltHashes.values()))
                .as("hashes of %s", handBuiltHashes.keySet())
                .hasSize(handBuiltHashes.size());
        assertThat(handBuiltHashes.get("elapsed closed"))
                .isEqualTo(oracle(handBuilt.get("elapsed closed"), "probe.deadlineResolver", "closed"));
        assertThat(handBuiltHashes.get("elapsed unavailable"))
                .isEqualTo(oracle(handBuilt.get("elapsed unavailable"), "probe.deadlineResolver", "unavailable"));
        assertThat(handBuiltHashes.get("other resolver"))
                .isEqualTo(oracle(handBuilt.get("other resolver"), "other.deadlineResolver", "closed"));

        // Bound to the node by the builder.
        WorkflowPlan base = guardedPlan("closed", Parcel::cutoff, Duration.ofSeconds(30));
        ServiceDispatchNode dispatch = (ServiceDispatchNode) base.nodes().get(0);
        assertThat(dispatch.deadline())
                .isEqualTo(new ServiceDispatchNode.Deadline(new CallbackId("probe.deadlineResolver"), "closed"));
        assertThat(dispatch.deadline().resolver()).isEqualTo(new CallbackId("probe.deadlineResolver"));
        assertThat(dispatch.deadline().elapsedStepId()).isEqualTo("closed");

        // The hash is exactly the canonical stream with the tagged trailer straight after the dispatch successor.
        assertThat(base.planHash()).isEqualTo(oracle(base, "probe.deadlineResolver", "closed"));
        assertThat(WorkflowBuilder.computePlanHashForTesting(base)).isEqualTo(base.planHash());

        // Every part of the declaration changes the identity, and the change is the one the stream describes.
        Map<String, String> variants = new LinkedHashMap<>();
        variants.put("base", base.planHash());
        variants.put(
                "elapsed step",
                guardedPlan("unavailable", Parcel::cutoff, Duration.ofSeconds(30))
                        .planHash());
        variants.put(
                "budget",
                guardedPlan("closed", Parcel::cutoff, Duration.ofSeconds(31)).planHash());
        variants.put("no deadline", ordinaryPlan().planHash());
        variants.put(
                "resolver id", WorkflowBuilder.computePlanHashForTesting(withResolver(base, "other.deadlineResolver")));
        variants.put("elapsed id in node", WorkflowBuilder.computePlanHashForTesting(withElapsed(base, "unavailable")));
        assertThat(Set.copyOf(variants.values()))
                .as("hashes of %s", variants.keySet())
                .hasSize(variants.size() - 1);
        // Moving the elapsed step through the builder or through the node is the same declaration.
        assertThat(variants.get("elapsed step")).isEqualTo(variants.get("elapsed id in node"));
        assertThat(variants.get("resolver id"))
                .isEqualTo(oracle(withResolver(base, "other.deadlineResolver"), "other.deadlineResolver", "closed"));

        // A route of the reply changes it as well.
        WorkflowPlan otherRoute = plan(wf -> {
            finish(wf.call("probe", "parcel.track", s -> s.request())
                    .before(Parcel::cutoff, "closed")
                    .onReply(Tracking.class, Parcel::tracked)
                    .toStepOnReply("closed")
                    .onFailure(Parcel::failed)
                    .toStepOnFailure("unavailable"));
            terminals(wf);
        });
        assertThat(otherRoute.planHash()).isNotEqualTo(base.planHash());

        // Closure bodies and the instants they produce are never hashed.
        WorkflowPlan otherBody = guardedPlan("closed", s -> s.cutoff().plusSeconds(99), Duration.ofSeconds(30));
        assertThat(otherBody.planHash()).isEqualTo(base.planHash());
    }

    @Test
    @DisplayName("the elapsed step id is hashed as UTF-8 bytes with their length")
    void hashesUnicodeElapsedStepsByTheirBytes() {
        String elapsed = "ferm\u00e9-\u65e5\u672c\u8a9e-\uD83D\uDE42";
        assertThat(elapsed.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(elapsed.length());
        WorkflowPlan plan = guardedPlan(elapsed, Parcel::cutoff, Duration.ofSeconds(30));
        assertThat(((ServiceDispatchNode) plan.nodes().get(0)).deadline().elapsedStepId())
                .isEqualTo(elapsed);
        assertThat(plan.planHash()).isEqualTo(oracle(plan, "probe.deadlineResolver", elapsed));
    }

    @Test
    @DisplayName("a call without before keeps its node, its callbacks and its hash")
    void ordinaryCallIsUnchanged() {
        WorkflowPlan plan = ordinaryPlan();
        ServiceDispatchNode dispatch = (ServiceDispatchNode) plan.nodes().get(0);
        assertThat(dispatch.deadline()).isNull();
        assertThat(dispatch)
                .isEqualTo(new ServiceDispatchNode(
                        "probe", "parcel.track", new CallbackId("probe.payload"), null, "probe.reply"))
                .isEqualTo(new ServiceDispatchNode(
                        "probe", "parcel.track", new CallbackId("probe.payload"), null, "probe.reply", null));
        assertThat(plan.nodes().stream().map(n -> n.getClass().getSimpleName()).distinct())
                .containsExactlyInAnyOrder("ServiceDispatchNode", "WaitSignalNode", "CompleteNode");
        assertThat(plan.planHash()).isEqualTo(oracle(plan, null, null));
        assertThat(plan.planHash())
                .isNotEqualTo(defined().build(DEFINITION, VERSION, STATE).planHash());

        WorkflowBuilder<Parcel> wf = start();
        finish(replies(probe(wf)));
        terminals(wf);
        assertThatThrownBy(() -> wf.callbackRegistry().timerResolver(new CallbackId("probe.deadlineResolver")))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("before returns its own stage, and the smallest and largest whole-millisecond budgets are accepted")
    void acceptsTheBoundaries() {
        WorkflowBuilder<Parcel> wf = start();
        var call = probe(wf);
        assertThat(call.before(Parcel::cutoff, "closed")).isSameAs(call);
        finish(replies(call), Duration.ofMillis(1));
        terminals(wf);
        assertThat(wf.build(DEFINITION, VERSION, STATE).nodes()).hasSize(6);

        WorkflowBuilder<Parcel> largest = start();
        finish(replies(guarded(largest)), Duration.ofMillis(Long.MAX_VALUE));
        terminals(largest);
        assertThat(largest.build(DEFINITION, VERSION)).isNotNull();

        // The elapsed step resolves like any main successor, so a step shared with another route is fine.
        WorkflowBuilder<Parcel> shared = start();
        finish(replies(probe(shared).before(Parcel::cutoff, "unavailable")));
        terminals(shared);
        assertThat(shared.build(DEFINITION, VERSION, STATE).nodes()).hasSize(6);
    }

    // ---------------------------------------------------------------------------------------------
    // Hand-built plans and the independent hash oracle
    // ---------------------------------------------------------------------------------------------

    private static WorkflowPlan rebuilt(WorkflowPlan plan, List<WorkflowNode> nodes) {
        return new WorkflowPlan(
                plan.definitionId(),
                plan.definitionVersion(),
                "",
                plan.stateTypeName(),
                plan.initialStepId(),
                nodes,
                plan.subjectResolverCallbackId());
    }

    private static WorkflowPlan withDeadline(WorkflowPlan plan, ServiceDispatchNode.Deadline deadline) {
        List<WorkflowNode> nodes = new ArrayList<>(plan.nodes());
        ServiceDispatchNode dispatch = (ServiceDispatchNode) nodes.get(0);
        nodes.set(
                0,
                new ServiceDispatchNode(
                        dispatch.stepId(),
                        dispatch.targetId(),
                        dispatch.payloadCallbackId(),
                        dispatch.compensationStepId(),
                        dispatch.nextStepId(),
                        deadline));
        return rebuilt(plan, nodes);
    }

    private static WorkflowPlan withElapsed(WorkflowPlan plan, String elapsed) {
        return withDeadline(plan, new ServiceDispatchNode.Deadline(new CallbackId("probe.deadlineResolver"), elapsed));
    }

    private static WorkflowPlan withResolver(WorkflowPlan plan, String resolver) {
        return withDeadline(plan, new ServiceDispatchNode.Deadline(new CallbackId(resolver), "closed"));
    }

    private static WorkflowPlan withNodes(WorkflowPlan plan, List<WorkflowNode> extra) {
        List<WorkflowNode> nodes = new ArrayList<>(plan.nodes());
        nodes.addAll(extra);
        return rebuilt(plan, nodes);
    }

    /**
     * The plan hash as the contract describes it, written without the builder's code: SHA-256 over length-prefixed
     * UTF-8 fields. Only the shapes the probe plans use are described. The deadline trailer follows the dispatch
     * successor when {@code resolver} is not null.
     */
    private static String oracle(WorkflowPlan plan, String resolver, String elapsed) {
        MessageDigest digest = sha256();
        field(digest, plan.definitionId());
        field(digest, Long.toString(plan.definitionVersion()));
        field(digest, plan.stateTypeName());
        field(digest, plan.initialStepId());
        for (WorkflowNode node : plan.nodes()) {
            field(digest, node.getClass().getSimpleName());
            field(digest, node.stepId());
            switch (node) {
                case ServiceDispatchNode n -> {
                    field(digest, n.targetId());
                    field(digest, n.payloadCallbackId().value());
                    field(digest, n.compensationStepId() == null ? "" : n.compensationStepId());
                    field(digest, n.nextStepId());
                    if (resolver != null) {
                        field(digest, "workflow-call-before-v1");
                        field(digest, resolver);
                        field(digest, elapsed);
                    }
                }
                case WaitSignalNode n -> {
                    field(digest, n.signalName());
                    field(digest, n.payloadTypeName());
                    field(digest, n.stateUpdaterCallbackId().value());
                    field(digest, n.nextStepId());
                    TimerSpec.After after = (TimerSpec.After) n.timeout().timeout();
                    field(digest, "After");
                    field(digest, Long.toString(after.delay().getSeconds()));
                    field(digest, Integer.toString(after.delay().getNano()));
                    field(digest, n.timeout().onTimeoutMutatorCallbackId().value());
                    field(digest, n.timeout().timeoutNextStepId());
                    field(digest, "reply");
                    field(digest, n.reply().callStepId());
                    field(digest, n.reply().failureSignalName());
                    field(
                            digest,
                            n.reply().failureUpdaterCallbackId() == null
                                    ? ""
                                    : n.reply().failureUpdaterCallbackId().value());
                    field(digest, n.reply().failureNextStepId());
                    field(digest, Boolean.toString(n.reply().completesLater()));
                }
                case CompleteNode ignored -> {
                    // no further fields
                }
                default -> throw new AssertionError("the oracle does not describe " + node);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static void field(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
