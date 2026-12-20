// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.dsl;

import static example.activity.Activities.ai;
import static example.warehouse.Holds.coolingHold;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.workflow.contract.WorkflowContract;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.ops.ServiceFailure;
import dev.vertique.workflow.plan.DecisionNode;
import dev.vertique.workflow.plan.ServiceDispatchNode;
import dev.vertique.workflow.plan.TimerNode;
import dev.vertique.workflow.plan.TimerSpec;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.plan.WorkflowNode;
import dev.vertique.workflow.plan.WorkflowPlan;
import dev.vertique.workflow.registry.CallbackId;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.RuntimeWorkflow;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import example.activity.Activities.CaseState;
import example.activity.Activities.Receipt;
import example.activity.Activities.Status;
import example.warehouse.Holds.Lot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises typed library steps at the Java compiler, builder and registration boundaries. */
class WorkflowStepTest {
    private static final Duration HOLD = Duration.ofMinutes(30);
    private static final DefinitionKey KEY = new DefinitionKey(WorkflowScopes.DEFAULT, "sample", 1);

    @WorkflowContract
    interface Contract {}

    record Definition<S>(Class<S> stateType, Consumer<WorkflowBuilder<S>> host)
            implements WorkflowDefinition<S, Contract> {
        @Override
        public Class<Contract> contract() {
            return Contract.class;
        }

        @Override
        public String definitionId() {
            return KEY.definitionId();
        }

        @Override
        public long definitionVersion() {
            return 1;
        }

        @Override
        public void define(WorkflowBuilder<S> wf) {
            host.accept(wf.init(stateType, s -> s));
        }

        RuntimeWorkflow register() {
            var registry = new DefaultWorkflowRegistry();
            registry.register(this);
            return registry.resolve(KEY);
        }
    }

    @Test
    @DisplayName("Two placements per library expand once each and own their native callbacks")
    void composeTwice() {
        var holds = new AtomicInteger();
        var warehouse = buildTwice(Lot.class, wf -> {
            assertSame(wf, wf.step("cool", counted(holds, coolingHold(HOLD, "again", "reject"))));
            assertEquals(1, holds.get());
            wf.step("again", counted(holds, coolingHold(HOLD, "pack", "quarantine")))
                    .complete("pack")
                    .complete("reject")
                    .complete("quarantine");
            assertEquals(2, holds.get());
        });
        assertEquals("cool", warehouse.plan().initialStepId());
        assertHold(warehouse, "cool", "again", "reject");
        assertHold(warehouse, "again", "pack", "quarantine");
        assertEquals(2, holds.get());

        var activities = new AtomicInteger();
        var cases = buildTwice(CaseState.class, wf -> {
            wf.step("check", counted(activities, ai("invoke", "lookup", "next", "reject", "review")));
            assertEquals(1, activities.get());
            wf.step("next", counted(activities, ai("invoke2", "lookup2", "read", "refuse", "manual")))
                    .complete("read")
                    .complete("reject")
                    .complete("refuse");
            for (String id : List.of("review", "manual")) {
                wf.task(id)
                        .assignToRole("reviewer")
                        .decision("stop", String.class)
                        .onDecision((s, reason) -> s)
                        .toStep("reject")
                        .build();
            }
            assertEquals(2, activities.get());
        });
        assertEquals("check", cases.plan().initialStepId());
        assertActivity(cases, "check", "invoke", "lookup", "next", "reject", "review");
        assertActivity(cases, "next", "invoke2", "lookup2", "read", "refuse", "manual");
        assertEquals(2, activities.get());
    }

    private static <S> WorkflowStep<S> counted(AtomicInteger calls, WorkflowStep<S> step) {
        return c -> {
            calls.incrementAndGet();
            step.contribute(c);
        };
    }

    /** Registration performs the first build. Reuse that same builder without repeating define. */
    private static <S> RuntimeWorkflow buildTwice(Class<S> state, Consumer<WorkflowBuilder<S>> host) {
        var builder = new AtomicReference<WorkflowBuilder<S>>();
        var runtime = new Definition<>(state, wf -> {
                    builder.set(wf);
                    host.accept(wf);
                })
                .register();
        assertEquals(runtime.plan(), builder.get().build("sample", 1, state.getName()));
        return runtime;
    }

    private static void assertHold(RuntimeWorkflow runtime, String id, String intact, String damaged) {
        assertEquals(
                new TimerNode(id, id + ".check", new TimerSpec.After(HOLD)),
                runtime.nodeById().get(id));
        var resolver = runtime.callbacks().decisionResolver(resolverId(runtime, id + ".check"));
        assertEquals(intact, resolver.apply(new Lot(true)));
        assertEquals(damaged, resolver.apply(new Lot(false)));
    }

    private static CallbackId resolverId(RuntimeWorkflow runtime, String id) {
        return assertInstanceOf(DecisionNode.class, runtime.nodeById().get(id)).nextStepResolverCallbackId();
    }

    private static void assertActivity(
            RuntimeWorkflow runtime,
            String id,
            String invoke,
            String lookup,
            String read,
            String refused,
            String manual) {
        var state = new CaseState("key", Instant.EPOCH, null, null);
        assertAttempt(runtime, state, id, invoke, id + ".inspect", id + ".probe");
        assertAttempt(runtime, state, id + ".probe", lookup, id + ".checked", id + ".pause");
        assertAttempt(runtime, state, id + ".last", lookup, id + ".finalStatus", manual);
        var timerId = new CallbackId(id + ".pause.timerResolver");
        assertEquals(
                new TimerNode(id + ".pause", id + ".last", new TimerSpec.FromState(timerId)),
                runtime.nodeById().get(id + ".pause"));
        assertEquals(
                state.lookupAt(), runtime.callbacks().timerResolver(timerId).apply(state));
        Map.of(".inspect", id + ".probe", ".checked", id + ".pause", ".finalStatus", manual)
                .forEach((local, pending) -> {
                    var resolver = runtime.callbacks().decisionResolver(resolverId(runtime, id + local));
                    Map.of(
                                    Status.CHECKPOINTED,
                                    read,
                                    Status.REFUSED,
                                    refused,
                                    Status.UNCERTAIN,
                                    manual,
                                    Status.PENDING,
                                    pending)
                            .forEach((status, target) -> assertEquals(
                                    target,
                                    resolver.apply(
                                            new CaseState("key", Instant.EPOCH, new Receipt(status, null), null))));
                });
    }

    private static void assertAttempt(
            RuntimeWorkflow runtime, CaseState state, String id, String service, String success, String ambiguous) {
        String wait = id + ".reply";
        var payload = new CallbackId(id + ".payload");
        var update = new CallbackId(wait + ".updater");
        var failure = new CallbackId(wait + ".failureUpdater");
        var timeout = new CallbackId(wait + ".timeoutMutator");
        String ok = "vertique.reply.ok." + id;
        String failed = "vertique.reply.failed." + id;
        assertEquals(
                new ServiceDispatchNode(id, service, payload, null, wait),
                runtime.nodeById().get(id));
        assertEquals(
                new WaitSignalNode(
                        wait,
                        ok,
                        Receipt.class.getName(),
                        update,
                        success,
                        new WaitSignalNode.TimeoutBranch(
                                new TimerSpec.After(Duration.ofSeconds(30)), timeout, ambiguous),
                        null,
                        new WaitSignalNode.ReplyWait(id, failed, failure, ambiguous, false)),
                runtime.nodeById().get(wait));
        assertEquals(Receipt.class, runtime.signalPayloadTypes().get(ok));
        assertEquals(ServiceFailure.class, runtime.signalPayloadTypes().get(failed));

        var callbacks = runtime.callbacks();
        var receipt = new Receipt(Status.CHECKPOINTED, "ref");
        var error = new ServiceFailure(ServiceFailure.Reason.REPORTED, 1);
        assertEquals(state.key(), callbacks.payloadFactory(payload).apply(state));
        assertEquals(
                new CaseState(state.key(), state.lookupAt(), receipt, null),
                callbacks.stateUpdater(update).apply(state, receipt));
        assertEquals(
                new CaseState(state.key(), state.lookupAt(), null, "REPORTED"),
                callbacks.stateUpdater(failure).apply(state, error));
        assertEquals(
                new CaseState(state.key(), state.lookupAt(), null, "timeout"),
                callbacks.stateMutator(timeout).apply(state));
    }

    @Test
    @DisplayName("An external host can place a hold but cannot mix state or reply types")
    void enforceStateAndReplyTypes(@TempDir Path temp) throws IOException {
        String source = """
        package example.host;
        import dev.vertique.workflow.dsl.WorkflowBuilder;
        import example.warehouse.Holds;
        import example.warehouse.Holds.Lot;
        import example.activity.Activities;
        import java.time.Duration;
        class Host {
            void define(WorkflowBuilder<Lot> wf) {
                wf.init(Lot.class, lot -> lot);
                wf.step("cool", Holds.coolingHold(Duration.ofMinutes(1), "pack", "reject"));
                wf.step("verify", c -> {
                    c.exit("end", "pack");
                    c.call("entry", "svc", Lot::sealIntact, String.class, (Lot s, String r) -> s,
                            "@end", (s, f) -> s, "@end", Duration.ofSeconds(5), s -> s, "@end");
                });
                wf.complete("pack").complete("reject");
            }
        }
        """;
        compile(temp, source, null);
        compile(
                temp,
                source.replace(
                        "Holds.coolingHold(Duration.ofMinutes(1), \"pack\", \"reject\")",
                        "Activities.ai(\"invoke\", \"lookup\", \"pack\", \"reject\", \"manual\")"),
                "wf.step(\"cool\"");
        compile(temp, source.replace("String r", "Integer r"), "c.call(");
        compile(temp, source.replace("String r) -> s", "String r) -> r"), "c.call(");
    }

    private static void compile(Path temp, String source, String errorLine) throws IOException {
        var file = Files.writeString(temp.resolve("Host.java"), source);
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            var options = List.of(
                    "-proc:none",
                    "-Xlint:rawtypes,unchecked",
                    "-Werror",
                    "-d",
                    temp.toString(),
                    "-classpath",
                    System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
            var task = compiler.getTask(null, manager, diagnostics, options, null, manager.getJavaFileObjects(file));
            assertEquals(errorLine == null, task.call(), diagnostics.getDiagnostics()::toString);
        }
        if (errorLine != null) {
            var errors = diagnostics.getDiagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .toList();
            assertEquals(1, errors.size(), errors::toString);
            var error = errors.getFirst();
            assertTrue(
                    source.lines().toList().get((int) error.getLineNumber() - 1).contains(errorLine), errors::toString);
            assertTrue(
                    error.getCode().startsWith("compiler.err.cant.apply")
                            || error.getCode().equals("compiler.err.prob.found.req"),
                    errors::toString);
        }
    }

    @Test
    @DisplayName("Only the owner can record, and only during contribution")
    void rejectEscapedContext() {
        var retained = new AtomicReference<WorkflowStepContext<Lot>>();
        var wf = builder();
        wf.step("cool", c -> {
                    retained.set(c);
                    var attempt = new FutureTask<>(
                            () -> assertThrows(IllegalStateException.class, () -> c.timer("entry", HOLD, "@done")));
                    var worker = Thread.ofVirtual().start(attempt);
                    try {
                        attempt.get(5, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    } finally {
                        worker.interrupt();
                        try {
                            assertTrue(worker.join(Duration.ofSeconds(5)));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                    }
                    timer("finish").contribute(c);
                })
                .complete("finish");
        var before = wf.build("test", 1);
        assertThrows(IllegalStateException.class, () -> retained.get().exit("late", "finish"));
        assertThrows(IllegalStateException.class, () -> retained.get().timer("late", HOLD, "@done"));
        assertEquals(
                List.of("cool", "finish"),
                before.nodes().stream().map(WorkflowNode::stepId).toList());
        assertEquals(before, wf.build("test", 1));
    }

    private static WorkflowBuilder<Lot> builder() {
        return new WorkflowBuilder<Lot>().init(Lot.class, s -> s);
    }

    private static WorkflowStep<Lot> timer(String target) {
        return c -> {
            c.timer("entry", HOLD, "@done");
            c.exit("done", target);
        };
    }

    private static void call(WorkflowStepContext<Lot> c, Duration timeout, String failure, String expired) {
        c.call(
                "entry",
                "svc",
                Lot::sealIntact,
                String.class,
                (s, r) -> s,
                "@done",
                (s, f) -> s,
                failure,
                timeout,
                s -> s,
                expired);
    }

    @Test
    @DisplayName("Invalid local graphs fail before publication, including caught duration errors")
    void validateDeclarations() {
        String longest = "A".repeat(64);
        var control = builder()
                .step(longest, c -> {
                    c.exit(longest, "finish");
                    c.timer("entry", HOLD, longest);
                    c.decide(longest, s -> longest, Map.of(longest, "@" + longest));
                })
                .complete("finish");
        assertEquals(longest, control.build("test", 1).initialStepId());
        assertThrows(
                WorkflowDefinitionException.class, () -> new WorkflowBuilder<Lot>().step("check", timer("finish")));
        var invalidName =
                assertThrows(WorkflowDefinitionException.class, () -> builder().step(longest + "x", timer("finish")));
        assertTrue(invalidName.getMessage().contains("<invalid>"));
        assertFalse(invalidName.getMessage().contains(longest + "x"));

        invalid("empty|entry|operation", c -> {});
        invalid("entry", c -> c.timer("start", HOLD, "@done"));
        invalid("<invalid>", c -> c.timer(longest + "x", HOLD, "@done"));
        invalid("<invalid>", c -> c.timer("bad.local", HOLD, "@done"));
        invalid("reply|reserved", c -> {
            c.timer("entry", HOLD, "reply");
            c.timer("reply", HOLD, "@done");
        });
        invalid("duplicate", c -> {
            c.timer("entry", HOLD, "@done");
            c.timer("entry", HOLD, "@done");
        });
        invalid("duplicate", c -> {
            c.timer("entry", HOLD, "@done");
            c.exit("done", "finish");
        });
        invalid("unused|done", c -> {
            c.exit("other", "finish");
            c.timer("entry", HOLD, "@other");
        });
        invalid("entry|decision|route", c -> c.decide("entry", s -> "a", Map.of()));
        invalid("entry|local", c -> c.timer("entry", HOLD, "missing"));
        invalid("entry|exit", c -> c.timer("entry", HOLD, "@missing"));
        invalid("entry|delay", c -> c.timer("entry", null, "@done"));
        invalid("entry|label|<invalid>", c -> c.decide("entry", s -> "ok", Map.of("bad.label", "@done")));
        invalid("unreachable|orphan", c -> {
            c.timer("entry", HOLD, "@done");
            c.timer("orphan", HOLD, "@done");
        });
        invalid("cycle|cyclic|entry", c -> c.decide("entry", s -> "ok", Map.of("ok", "@done", "back", "entry")));
        for (boolean caught : List.of(true, false)) {
            nonpositive("entry|delay|timer", caught, c -> c.timer("entry", Duration.ZERO, "@done"));
            nonpositive("entry|timeout|call", caught, c -> call(c, Duration.ofSeconds(-1), "@done", "@done"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "expired", "request"})
    @DisplayName("An invalid call identifies the placement, local name and offending role")
    void identifyInvalidCallRole(String role) {
        var wf = builder().complete("finish");
        var error = assertThrows(
                WorkflowDefinitionException.class,
                () -> wf.step("check", c -> {
                    c.exit("done", "finish");
                    c.timer("entry", HOLD, "submit");
                    c.call(
                            "submit",
                            "svc",
                            role.equals("request") ? null : Lot::sealIntact,
                            String.class,
                            (s, r) -> s,
                            role.equals("success") ? "missing" : "@done",
                            (s, f) -> s,
                            role.equals("failure") ? "missing" : "@done",
                            HOLD,
                            s -> s,
                            role.equals("expired") ? "missing" : "@done");
                }));
        for (String field : List.of("check", "submit", role)) {
            assertTrue(error.getMessage().contains(field), error::getMessage);
        }
    }

    @Test
    @DisplayName("Catching an exception during the route snapshot still prevents publication")
    void rejectCaughtRouteCopyFailure() {
        var broken = new AbstractMap<String, String>() {
            @Override
            public Set<Entry<String, String>> entrySet() {
                throw new IllegalStateException("secret-42");
            }
        };
        var caught = caughtDuringAssembly((wf, c) -> c.decide("late", s -> "ok", broken));
        sanitized(assertInstanceOf(WorkflowDefinitionException.class, caught));
    }

    @Test
    @DisplayName("Equal decision labels from an identity map cannot collapse into one route")
    void rejectDuplicateRouteLabels() {
        var routes = new IdentityHashMap<String, String>();
        routes.put(new String("ok"), "@done");
        routes.put(new String("ok"), "@done");
        assertEquals(2, routes.size());
        invalid("duplicate|label", c -> c.decide("entry", s -> "ok", routes));
    }

    private static void nonpositive(String role, boolean caught, WorkflowStep<Lot> declaration) {
        var error = new AtomicReference<RuntimeException>();
        invalid(role, c -> {
            try {
                declaration.contribute(c);
            } catch (RuntimeException failure) {
                error.set(failure);
                if (!caught) throw failure;
            }
        });
        assertInstanceOf(IllegalArgumentException.class, error.get());
    }

    private static void invalid(String role, WorkflowStep<Lot> declaration) {
        var wf = builder().complete("finish");
        var error = assertThrows(
                WorkflowDefinitionException.class,
                () -> wf.step("check", c -> {
                    c.exit("done", "finish");
                    declaration.contribute(c);
                }),
                role);
        assertTrue(error.getMessage().contains("check"), error::getMessage);
        assertTrue(error.getMessage().matches("(?is).*(" + role + ").*"), error::getMessage);
        assertThrows(WorkflowDefinitionException.class, () -> wf.build("test", 1));
        assertThrows(WorkflowDefinitionException.class, () -> wf.build("test", 1, "Lot"));
    }

    private static WorkflowStep<Lot> check() {
        return c -> {
            c.exit("done", "finish");
            c.exit("bad", "reject");
            c.call(
                    "entry",
                    "svc",
                    Lot::sealIntact,
                    String.class,
                    (s, r) -> s,
                    "inspect",
                    (s, f) -> s,
                    "@bad",
                    HOLD,
                    s -> s,
                    "@bad");
            c.decide("inspect", s -> "ok", Map.of("ok", "@done"));
        };
    }

    @Test
    @DisplayName("Placements reserve emitted nodes, generated callback slots and both signal bindings")
    @SuppressWarnings("deprecation")
    void protectReservations() {
        var control = new Definition<>(
                Lot.class, wf -> wf.step("check", check()).complete("finish").complete("reject"));
        var registered = control.register();
        var resolver = resolverId(registered, "check.inspect");
        String ok = "vertique.reply.ok.check";
        String failed = "vertique.reply.failed.check";
        assertEquals(String.class, registered.signalPayloadTypes().get(ok));
        assertEquals(ServiceFailure.class, registered.signalPayloadTypes().get(failed));

        bothOrders(wf -> wf.decideWithCallbackId("other", s -> "reject", resolver));
        bothOrders(wf -> wf.complete("check.reply"));
        bothOrders(wf -> wf.complete("check.inspect"));
        bothOrders(wf -> wf.call("check", "other", s -> s));
        bothOrders(wf -> wf.step("check", timer("finish")));
        for (String signal : List.of(ok, failed)) {
            bothOrders(wf -> wf.waitForSignal("other", signal, Wrong.class).onSignal((s, wrong) -> s));
            bothOrders(wf -> wf.waitFor("other", signal, Wrong.class, (s, wrong) -> s, "finish"));
        }
        bothOrders(wf -> wf.waitForSignal("other", ok, String.class).onSignal((s, same) -> s));
        bothOrders(wf -> wf.waitForSignal("other", failed, ServiceFailure.class).onSignal((s, same) -> s));

        var delayed = builder().complete("finish").complete("reject");
        var wait = delayed.waitForSignal("check.reply", "other", Wrong.class);
        delayed.step("check", check());
        assertThrows(WorkflowDefinitionException.class, () -> wait.onSignal((s, wrong) -> s));
        assertThrows(WorkflowDefinitionException.class, () -> delayed.build("test", 1));

        var appended = builder().complete("finish").complete("reject");
        var opened = appended.timer("check.inspect", HOLD);
        appended.step("check", check());
        assertThrows(
                WorkflowDefinitionException.class, () -> opened.toStep("finish").build("test", 1));
        assertThrows(WorkflowDefinitionException.class, () -> appended.build("test", 1));

        var independent = control.register();
        assertEquals(
                "finish", independent.callbacks().decisionResolver(resolver).apply(new Lot(true)));
    }

    @Test
    @DisplayName("An unfinished native timer with a null id cannot replace a placement's timer callback")
    void protectTimerResolverFromNullId() {
        var wf = builder()
                .step("null", c -> {
                    c.exit("done", "finish");
                    c.timerAt("entry", s -> Instant.EPOCH, "@done");
                })
                .complete("finish");
        assertEquals("null", wf.build("test", 1).initialStepId());
        assertThrows(WorkflowDefinitionException.class, () -> wf.timerAt((String) null, s -> Instant.MAX));
        assertEquals(
                Instant.EPOCH, wf.timerResolverMap().get("null.timerResolver").apply(new Lot(true)));
        assertThrows(WorkflowDefinitionException.class, () -> wf.build("test", 1));
    }

    record Wrong() {}

    private static void bothOrders(Consumer<WorkflowBuilder<Lot>> conflict) {
        var first = builder().complete("finish").complete("reject");
        conflict.accept(first);
        assertThrows(WorkflowDefinitionException.class, () -> first.step("check", check()));
        assertThrows(WorkflowDefinitionException.class, () -> first.build("test", 1));

        var last = builder().step("check", check()).complete("finish").complete("reject");
        assertThrows(WorkflowDefinitionException.class, () -> conflict.accept(last));
        assertThrows(WorkflowDefinitionException.class, () -> last.build("test", 1));
    }

    @Test
    @DisplayName("Both builds resolve exits, protect interiors and keep branches outside placements")
    void validateHostEdges() {
        for (boolean named : List.of(false, true)) {
            var valid = builder().step("entry", timer("finish")).complete("finish");
            assertEquals("entry", build(valid, named).initialStepId());
            var nativeFirst = builder();
            var pending = nativeFirst.call("native", "svc", s -> s);
            nativeFirst.step("cool", timer("finish")).complete("finish");
            pending.onReply(String.class, (s, r) -> s)
                    .toStepOnReply("cool")
                    .onFailure()
                    .toStepOnFailure("finish")
                    .build();
            assertEquals("cool", build(nativeFirst, named).initialStepId());

            for (String target : List.of(
                    "missing", "cool", "check.inspect", "check.reply", "native.reply", "left", "join", "undo")) {
                var wf = builder()
                        .step("cool", timer(target))
                        .step("check", check())
                        .complete("finish")
                        .complete("reject");
                nativeCall(wf, "finish", "finish");
                fork(wf, "left");
                wf.complete("left")
                        .dispatchWithCompensation("forward", "svc", s -> s, "undo", "finish")
                        .compensate("undo", "forward", "undo-service", s -> s);
                assertThrows(WorkflowDefinitionException.class, () -> build(wf, named), target);
            }

            forbidden(named, wf -> wf.initialStep("check.inspect"));
            forbidden(named, wf -> wf.dispatch("outside", "svc", s -> s, "check.reply"));
            forbidden(named, wf -> wf.timer("outside", HOLD).toStep("check.inspect"));
            forbidden(named, wf -> wf.compensate("undo", "check.inspect", "svc", s -> s));
            forbidden(named, wf -> wf.dispatchWithCompensation("outside", "svc", s -> s, "check.inspect", "finish"));
            forbidden(named, wf -> wf.task("task")
                    .assignToRole("staff")
                    .decision("accept", String.class)
                    .onDecision((s, r) -> s)
                    .toStep("check.inspect")
                    .build());
            forbidden(named, wf -> wf.task("task")
                    .assignToRole("staff")
                    .decision("accept", String.class)
                    .onDecision((s, r) -> s)
                    .toStep("finish")
                    .dueIn(HOLD)
                    .onDue(s -> s)
                    .toStepOnDue("check.reply")
                    .build());
            forbidden(named, wf -> fork(wf, "check.inspect"));
            forbidden(named, wf -> fork(wf, "check"));
            forbidden(named, wf -> {
                fork(wf, "native");
                nativeCall(wf, "check", "finish");
            });
            forbidden(named, wf -> {
                fork(wf, "native");
                nativeCall(wf, "finish", "check");
            });

            String secret = "secret-42" + "x".repeat(81);
            unbound(named, "done", timer(secret));
            for (boolean failure : List.of(false, true)) {
                unbound(named, "missing", c -> {
                    c.exit("done", "finish");
                    c.exit("missing", secret);
                    call(c, HOLD, failure ? "@missing" : "@done", failure ? "@done" : "@missing");
                });
            }
            var nativeEdge = builder()
                    .step("cool", timer("finish"))
                    .complete("finish")
                    .timer("host", HOLD)
                    .toStep("absent");
            var error = assertThrows(WorkflowDefinitionException.class, () -> build(nativeEdge, named));
            assertTrue(error.getMessage().contains("absent"), error::getMessage);
        }
    }

    @Test
    @DisplayName("An exit into another placement's interior identifies the source placement and exit")
    void identifyInvalidInteriorExit() {
        for (boolean named : List.of(false, true)) {
            var wf = builder()
                    .step("cool", timer("check.inspect"))
                    .step("check", check())
                    .complete("finish")
                    .complete("reject");
            var error = assertThrows(WorkflowDefinitionException.class, () -> build(wf, named));
            assertTrue(error.getMessage().contains("cool"), error::getMessage);
            assertTrue(error.getMessage().contains("done"), error::getMessage);
        }
    }

    private static void nativeCall(WorkflowBuilder<Lot> wf, String failure, String timeout) {
        wf.call("native", "svc", s -> s)
                .onReply(String.class, (s, r) -> s)
                .toStepOnReply("finish")
                .onFailure()
                .toStepOnFailure(failure)
                .timeoutAfter(HOLD)
                .toStepOnTimeout(timeout);
    }

    private static void fork(WorkflowBuilder<Lot> wf, String start) {
        wf.fork("split")
                .branch("one", start)
                .branch("two", "right")
                .join("join")
                .complete("right")
                .join("join")
                .allRequired((s, results) -> s)
                .toStep("finish")
                .endJoin();
    }

    private static WorkflowPlan build(WorkflowBuilder<Lot> wf, boolean named) {
        return named ? wf.build("test", 1, "Lot") : wf.build("test", 1);
    }

    private static void forbidden(boolean named, Consumer<WorkflowBuilder<Lot>> edge) {
        var wf = builder().step("check", check()).complete("finish").complete("reject");
        edge.accept(wf);
        assertThrows(WorkflowDefinitionException.class, () -> build(wf, named));
    }

    private static void unbound(boolean named, String exit, WorkflowStep<Lot> fragment) {
        var wf = builder().step("cool", fragment).complete("finish");
        var error = assertThrows(WorkflowDefinitionException.class, () -> build(wf, named));
        assertTrue(error.getMessage().contains("cool"), error::getMessage);
        assertTrue(error.getMessage().contains(exit), error::getMessage);
        sanitized(error);
    }

    private static void sanitized(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            assertFalse(cause.toString().contains("secret-42"), cause::toString);
        }
    }

    @Test
    @DisplayName("An assertion failure in a contributor is sanitized and prevents publication")
    void sanitizeContributorAssertion() {
        failedRegistration(c -> {
            timer("finish").contribute(c);
            throw new AssertionError("secret-42");
        });
    }

    @Test
    @DisplayName("Catching an assertion during the route snapshot still prevents publication")
    void rejectCaughtRouteCopyAssertion() {
        var broken = new AbstractMap<String, String>() {
            @Override
            public Set<Entry<String, String>> entrySet() {
                throw new AssertionError("secret-42");
            }
        };
        var caught = caughtDuringAssembly((wf, c) -> c.decide("late", s -> "ok", broken));
        sanitized(assertInstanceOf(WorkflowDefinitionException.class, caught));
    }

    private static final class FatalFailure extends VirtualMachineError {}

    @Test
    @DisplayName("A fatal VM error escapes the contributor unchanged")
    void propagateFatalContributorError() {
        var fatal = new FatalFailure();
        var error = assertThrows(FatalFailure.class, () -> builder().step("cool", c -> {
            throw fatal;
        }));
        assertSame(fatal, error);
    }

    @Test
    @DisplayName("A caught contribution or reentrancy failure prevents registration")
    void preventPartialPublication() {
        failedRegistration(wf -> {
            timer("finish").contribute(wf);
            throw new IllegalArgumentException("secret-42");
        });
        assertInstanceOf(
                IllegalArgumentException.class,
                caughtDuringAssembly((wf, c) -> c.timer("late", Duration.ZERO, "@done")));
        for (boolean named : List.of(true, false)) {
            assertInstanceOf(WorkflowDefinitionException.class, caughtDuringAssembly((wf, c) -> build(wf, named)));
        }
        assertInstanceOf(
                WorkflowDefinitionException.class, caughtDuringAssembly((wf, c) -> wf.step("nested", timer("finish"))));
    }

    /** Assert the captured result only after the contributor can no longer sanitize assertion failures. */
    private static Throwable caughtDuringAssembly(
            BiConsumer<WorkflowBuilder<Lot>, WorkflowStepContext<Lot>> operation) {
        var caught = new AtomicReference<Throwable>();
        failedAssembly(wf -> c -> {
            timer("finish").contribute(c);
            try {
                operation.accept(wf, c);
            } catch (RuntimeException | AssertionError failure) {
                caught.set(failure);
            }
        });
        return caught.get();
    }

    private static void failedRegistration(WorkflowStep<Lot> step) {
        failedAssembly(wf -> step);
    }

    private static void failedAssembly(java.util.function.Function<WorkflowBuilder<Lot>, WorkflowStep<Lot>> fragment) {
        var registry = new DefaultWorkflowRegistry();
        var definition = new Definition<>(Lot.class, wf -> {
            wf.complete("finish");
            var failure = assertThrows(WorkflowDefinitionException.class, () -> wf.step("cool", fragment.apply(wf)));
            sanitized(failure);
        });
        var error = assertThrows(WorkflowDefinitionException.class, () -> registry.register(definition));
        for (String field : List.of("sample", "v1", "default", "cool")) {
            assertTrue(error.getMessage().contains(field), error::getMessage);
        }
        sanitized(error);
        assertTrue(registry.find(KEY).isEmpty());
    }

    @Test
    @DisplayName("The registered decision freezes routes and rejects unknown selections without disclosing" + " them")
    void restrictSelections() {
        var selected = new AtomicReference<>("ok");
        var calls = new AtomicInteger();
        var runtime = new Definition<>(Lot.class, wf -> wf.step("cool", c -> {
                            c.exit("release", "pack");
                            c.exit("reject", "secret-42");
                            var routes = new HashMap<>(Map.of("ok", "@release", "bad", "@reject"));
                            c.decide(
                                    "entry",
                                    s -> {
                                        calls.incrementAndGet();
                                        return selected.get();
                                    },
                                    routes);
                            routes.put("ok", "@reject");
                            routes.put("secret-42", "@reject");
                        })
                        .complete("pack")
                        .complete("secret-42"))
                .register();
        var resolve = runtime.callbacks().decisionResolver(resolverId(runtime, "cool"));
        assertEquals(0, calls.get());
        assertEquals("pack", resolve.apply(new Lot(true)));
        selected.set(null);
        sanitized(assertThrows(WorkflowDefinitionException.class, () -> resolve.apply(new Lot(true))));
        selected.set("secret-42");
        var error = assertThrows(WorkflowDefinitionException.class, () -> resolve.apply(new Lot(false)));
        assertTrue(error.getMessage().contains("cool"), error::getMessage);
        sanitized(error);
        assertEquals(3, calls.get());
    }
}
