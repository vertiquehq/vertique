// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

import dev.vertique.workflow.dsl.WorkflowStepContext;
import dev.vertique.workflow.ops.ServiceFailure;
import dev.vertique.workflow.types.WorkflowTypeNames;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

/** One build of one placement. Native recording owns the graph, ids and callbacks. */
final class DocumentStepContext<S> implements WorkflowStepContext<S> {
    private final Thread owner = Thread.currentThread();
    private final WorkflowStepContext<S> delegate;
    private final ExtensionRegistry.Binding<S> binding;
    private final WorkflowTypeNames typeNames;
    private final Map<String, String> remaining;
    private int nodes = 32;
    private int edges = 64;
    private int callbacks = 64;
    private boolean closed;
    private volatile boolean invalidAccess;
    private boolean failed;

    DocumentStepContext(
            WorkflowStepContext<S> delegate, ExtensionRegistry.Binding<S> binding, WorkflowTypeNames typeNames) {
        this.delegate = delegate;
        this.binding = binding;
        this.typeNames = typeNames;
        remaining = new HashMap<>(binding.step.exits());
    }

    void record() {
        try {
            binding.grant.factory().apply(binding.input).contribute(this);
            if (failed || invalidAccess || !remaining.isEmpty()) throw invalid();
        } finally {
            closed = true;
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
        delegate.timer(local, delay, next);
        failed = false;
    }

    @Override
    public void timerAt(String local, Function<S, Instant> fireAt, String next) {
        begin(1, 1, 1);
        delegate.timerAt(local, fireAt, next);
        failed = false;
    }
}
