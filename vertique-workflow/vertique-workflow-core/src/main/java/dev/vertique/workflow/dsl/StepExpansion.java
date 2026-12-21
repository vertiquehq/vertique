// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.dsl;

import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.plan.CompensationNode;
import dev.vertique.workflow.plan.ForkNode;
import dev.vertique.workflow.plan.HumanTaskNode;
import dev.vertique.workflow.plan.JoinNode;
import dev.vertique.workflow.plan.ReplySignals;
import dev.vertique.workflow.plan.ServiceDispatchNode;
import dev.vertique.workflow.plan.TimerNode;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.plan.WorkflowNode;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Builder-local ownership retained after each short-lived recording has been discarded. */
final class StepExpansion {
    private final Map<String, String> owners = new HashMap<>();
    private final Map<String, String> signals = new HashMap<>();
    private final Map<String, String> resolvers = new HashMap<>();
    private final Map<String, Map<String, String>> exits = new LinkedHashMap<>();
    private String current;
    private String failure;

    void begin(String id) {
        checkReady();
        current = id;
    }

    void checkReady() {
        if (failure != null) throw new WorkflowDefinitionException(failure);
        if (current != null) throw reject(current, "reentrant assembly");
    }

    WorkflowDefinitionException failed(String message) {
        if (failure == null) failure = message;
        return new WorkflowDefinitionException(failure);
    }

    private WorkflowDefinitionException reject(String owner, String reason) {
        return failed("Placement " + owner + ": " + reason);
    }

    void finish(StepRecorder<?> recorder) {
        if (failure != null) throw new WorkflowDefinitionException(failure);
        exits.put(current, Map.copyOf(recorder.exits));
        recorder.nodes.forEach(node -> owners.put(node, current));
        recorder.resolvers.values().forEach(resolver -> resolvers.put(resolver, current));
        for (String call : recorder.calls) {
            signals.put(ReplySignals.replyName(call), current);
            signals.put(ReplySignals.failureName(call), current);
        }
        current = null;
    }

    void checkNode(String id) {
        String owner = owners.get(id);
        if (owner != null) throw reject(owner, "duplicate step");
    }

    void checkSignal(String signal) {
        String owner = signals.get(signal);
        if (owner != null) throw reject(owner, "duplicate reply signal");
    }

    void checkResolver(String id) {
        String owner = resolvers.get(id);
        if (owner != null) throw reject(owner, "duplicate decision resolver");
    }

    /** Validate against the finished graph so native stages opened before a placement cannot bypass ownership. */
    void validate(String initial, List<WorkflowNode> nodes) {
        checkReady();
        if (owners.isEmpty()) return;
        Map<String, WorkflowNode> index = new HashMap<>();
        var pending = new ArrayDeque<String>();
        checkIngress(initial);
        for (WorkflowNode node : nodes) {
            String id = node.stepId();
            if (index.put(id, node) != null) checkNode(id);
            // The recorder checks local edges. Validate outgoing exits below with their source names.
            String owner = owners.get(id);
            if (owner == null) successors(node, this::checkIngress);
            switch (node) {
                case CompensationNode n -> checkIngress(n.forwardStepId());
                case ServiceDispatchNode n -> checkIngress(n.compensationStepId());
                case ForkNode n -> {
                    checkIngress(n.joinStepId());
                    n.branches().forEach(branch -> pending.add(branch.startStepId()));
                }
                default -> {}
            }
        }
        Set<String> branches = new HashSet<>();
        while (!pending.isEmpty()) {
            String id = pending.remove();
            if (!branches.add(id)) continue;
            if (owners.containsKey(id)) throw reject(owners.get(id), "placement in fork branch");
            WorkflowNode node = index.get(id);
            if (node != null && !(node instanceof JoinNode)) successors(node, pending::add);
        }
        exits.forEach((placement, bindings) -> bindings.forEach((name, target) -> {
            WorkflowNode node = index.get(target);
            if (node == null
                    || placement.equals(target)
                    || branches.contains(target)
                    || node instanceof CompensationNode
                    || node instanceof JoinNode
                    || node instanceof WaitSignalNode wait && wait.reply() != null
                    || owners.containsKey(target) && !target.equals(owners.get(target))) {
                throw reject(placement, "invalid exit " + name);
            }
        }));
    }

    private void checkIngress(String target) {
        String owner = owners.get(target);
        if (owner != null && !owner.equals(target)) {
            throw reject(owner, "external reference to internal step");
        }
    }

    /** Static forward edges only. Dynamic decisions are opaque and fork starts are handled separately. */
    private static void successors(WorkflowNode node, Consumer<String> add) {
        switch (node) {
            case ServiceDispatchNode n -> add.accept(n.nextStepId());
            case TimerNode n -> add.accept(n.nextStepId());
            case WaitSignalNode n -> {
                add.accept(n.nextStepId());
                if (n.reply() != null) add.accept(n.reply().failureNextStepId());
                if (n.timeout() != null) add.accept(n.timeout().timeoutNextStepId());
            }
            case HumanTaskNode n -> {
                n.decisions().forEach(d -> add.accept(d.nextStepId()));
                if (n.dueNextStepId() != null) add.accept(n.dueNextStepId());
            }
            case JoinNode n -> {
                add.accept(n.nextStepId());
                if (n.failureStepId() != null) add.accept(n.failureStepId());
            }
            default -> {}
        }
    }
}
