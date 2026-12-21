// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

import dev.vertique.workflow.dsl.WorkflowBuilder;
import dev.vertique.workflow.dsl.WorkflowStepContext;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.ops.ServiceFailure;
import dev.vertique.workflow.plan.ReplySignals;
import dev.vertique.workflow.types.WorkflowTypeNames;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/** One build of one placement. Native recording owns the graph, ids and callbacks. */
final class DocumentStepContext<S> implements WorkflowStepContext<S> {
    private final Thread owner = Thread.currentThread();
    private WorkflowStepContext<S> delegate;
    private final Set<String> hostIds;
    private WorkflowDefinitionException diagnostic;
    private final ExtensionRegistry.Binding<S> binding;
    private final WorkflowTypeNames typeNames;
    private final Map<String, String> remaining;
    private int nodes = 32;
    private int edges = 64;
    private int callbacks = 64;
    private boolean closed;
    private volatile boolean invalidAccess;
    private boolean failed;

    DocumentStepContext(ExtensionRegistry.Binding<S> binding, WorkflowTypeNames typeNames, Set<String> hostIds) {
        this.hostIds = hostIds;
        this.binding = binding;
        this.typeNames = typeNames;
        remaining = new HashMap<>(binding.step.exits());
    }

    void place(WorkflowBuilder<S> builder) {
        try {
            builder.step(binding.step.id(), this::record);
        } catch (WorkflowDefinitionException failure) {
            // Core invalidates the builder and drops callback exceptions. Only restore
            // diagnostics created here from verified metadata on this build.
            throw diagnostic == null ? failure : diagnostic;
        }
    }

    private void record(WorkflowStepContext<S> context) {
        delegate = context;
        try {
            binding.grant.factory().apply(binding.input).contribute(this);
            if (failed || invalidAccess || !remaining.isEmpty()) throw invalid();
        } catch (CheckedInput.Rejection rejection) {
            if (diagnostic == null
                    && rejection.field != null
                    && binding.grant.fields().containsKey(rejection.field)) {
                diagnostic = binding.error(
                        "EXTENSION_INPUT_INVALID", ".inputs." + rejection.field, "Input rejected by extension");
            }
            throw invalid();
        } finally {
            closed = true;
            delegate = null;
        }
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid document step declaration");
    }

    // Clear the failure only after complete forwarding. An adapter cannot recover
    // from a rejected declaration by catching the exception and declaring a substitute.
    private void begin(int nodeCount, int edgeCount, int callbackCount) {
        if (Thread.currentThread() != owner || closed || failed) {
            invalidAccess = true;
            throw invalid();
        }
        failed = true;
        if (nodeCount > nodes || edgeCount > edges || callbackCount > callbacks) throw invalid();
        nodes -= nodeCount;
        edges -= edgeCount;
        callbacks -= callbackCount;
    }

    private void checkName(String local, boolean call) {
        if (!ExtensionRegistry.name(local)) throw invalid();
        boolean entry = local.equals("entry");
        String id = entry ? binding.step.id() : binding.step.id() + "." + local;
        if ((!entry && hostIds.contains(id)) || (call && hostIds.contains(ReplySignals.waitStepId(id)))) {
            diagnostic = binding.error("EXTENSION_PLACEMENT_INVALID", ".id", "Generated step conflicts with host");
            throw invalid();
        }
    }

    @Override
    public void exit(String name, String targetStepId) {
        begin(0, 0, 0);
        if (!remaining.remove(name, targetStepId)) throw invalid();
        delegate.exit(name, targetStepId);
        failed = false;
    }

    @Override
    public <P, R> void call(
            String local,
            String targetId,
            Function<S, P> request,
            Class<R> replyType,
            BiFunction<S, R, S> applyReply,
            String success,
            BiFunction<S, ServiceFailure, S> applyFailure,
            String failure,
            Duration timeout,
            Function<S, S> onTimeout,
            String expired) {
        begin(2, 4, 4);
        checkName(local, true);
        if (replyType == null
                || targetId == null
                || binding.grant.serviceReplies().get(targetId) != replyType
                || typeNames.find(typeNames.nameOf(replyType)).orElse(null) != replyType) throw invalid();
        delegate.call(
                local,
                targetId,
                request,
                replyType,
                applyReply,
                success,
                applyFailure,
                failure,
                timeout,
                onTimeout,
                expired);
        failed = false;
    }

    @Override
    public void decide(String local, Function<S, String> select, Map<String, String> routes) {
        begin(1, 0, 1);
        checkName(local, false);
        if (routes.size() > edges) throw invalid();
        // Charge the actual entries too, so even a changing map cannot exceed the budget.
        Map<String, String> snapshot = new HashMap<>();
        for (var entry : routes.entrySet()) {
            String label = entry.getKey();
            if (edges == 0 || snapshot.containsKey(label)) throw invalid();
            edges--;
            snapshot.put(label, entry.getValue());
        }
        delegate.decide(local, select, snapshot);
        failed = false;
    }

    @Override
    public void timer(String local, Duration delay, String next) {
        begin(1, 1, 0);
        checkName(local, false);
        delegate.timer(local, delay, next);
        failed = false;
    }

    @Override
    public void timerAt(String local, Function<S, Instant> fireAt, String next) {
        begin(1, 1, 1);
        checkName(local, false);
        delegate.timerAt(local, fireAt, next);
        failed = false;
    }
}
