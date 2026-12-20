// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.plan;

import dev.vertique.workflow.exception.WorkflowDefinitionException;
import jakarta.annotation.Nullable;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * INTERNAL framework seam: the structural rules and the hash encoding of a bounded service call, shared by the
 * builder and by registration. Not an application contract and outside the maturity promise.
 *
 * <p>A bounded call is a {@link ServiceDispatchNode} that carries a {@link ServiceDispatchNode.Deadline}. Together
 * with the generated reply wait it must keep the shape the builder produces. {@link #validate} checks that shape on a
 * finished node list, so the same rules apply to a plan the builder made and to a plan assembled by hand:
 *
 * <ul>
 *   <li>the call has no compensation, and continues into its own reply wait, which has a relative budget of a
 *       positive whole number of milliseconds and does not complete later;
 *   <li>the elapsed step exists and is an ordinary main step: not a reply wait, a join, a compensation or a step
 *       inside a branch;
 *   <li>neither the call nor its reply wait can be reached from a branch;
 *   <li>no step other than the call enters its reply wait, and the initial step is not that wait;
 *   <li>the elapsed step cannot lead back to the call through steps that never suspend.
 * </ul>
 *
 * <p>The rules are static. A decision node resolves its step at run time and is not followed, so the engine must also
 * refuse a bounded call or its reply wait when a decision names it.
 */
public final class BoundedCalls {

    /** The tag that opens the plan hash trailer of a bounded call. */
    public static final String HASH_TAG = "workflow-call-before-v1";

    /** The role of the callback that reads the cutoff instant; the id is {@code <call step>.deadlineResolver}. */
    public static final String RESOLVER_ROLE = "deadlineResolver";

    private BoundedCalls() {}

    /**
     * Returns the callback id value under which the resolver of a bounded call is registered.
     *
     * @param callStepId the step id of the call
     * @return {@code <call step>.deadlineResolver}
     */
    public static String resolverId(String callStepId) {
        return callStepId + "." + RESOLVER_ROLE;
    }

    /**
     * Reports whether {@code value} encodes to UTF-8 without a lone surrogate.
     *
     * @param value the text to check; must not be null
     * @return true when every surrogate is part of a pair
     */
    public static boolean isWellFormed(String value) {
        return StandardCharsets.UTF_8.newEncoder().canEncode(value);
    }

    /**
     * Encodes {@code value} as UTF-8, refusing a lone surrogate instead of replacing it.
     *
     * @param value the text to encode; must not be null
     * @param what what the text is, for the refusal
     * @return the UTF-8 bytes
     * @throws WorkflowDefinitionException if {@code value} is not well-formed Unicode
     */
    public static byte[] utf8(String value, String what) {
        if (!isWellFormed(value)) {
            throw new WorkflowDefinitionException(what + " is not valid Unicode");
        }
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Checks the relative budget of a bounded call: a positive whole number of milliseconds that fits a signed long.
     *
     * @param delay the budget; may be null, which is refused
     * @throws IllegalArgumentException if the budget is null, not positive, has a fraction of a millisecond or
     *     exceeds a signed long of milliseconds
     */
    public static void requireBudget(@Nullable Duration delay) {
        if (delay == null) {
            throw new IllegalArgumentException("the budget of a bounded call must not be null");
        }
        if (delay.isNegative() || delay.isZero()) {
            throw new IllegalArgumentException("the budget of a bounded call must be positive; got " + delay);
        }
        if (delay.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException(
                    "the budget of a bounded call must be a whole number of milliseconds; got " + delay);
        }
        try {
            delay.toMillis();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(
                    "the budget of a bounded call must fit a signed long of milliseconds; got " + delay, e);
        }
    }

    /**
     * Checks every bounded call of a finished node list; does nothing, beyond one scan, when there is none.
     *
     * @param nodes the nodes of the plan in declaration order
     * @param initialStepId the initial step id; may be null
     * @param label names the plan for the refusal, such as {@code plan 'parcel' v1}
     * @throws WorkflowDefinitionException on the first rule a bounded call breaks
     */
    public static void validate(List<WorkflowNode> nodes, @Nullable String initialStepId, String label) {
        List<ServiceDispatchNode> bounded = null;
        for (WorkflowNode node : nodes) {
            if (node instanceof ServiceDispatchNode dispatch && dispatch.deadline() != null) {
                if (bounded == null) {
                    bounded = new ArrayList<>();
                }
                bounded.add(dispatch);
            }
        }
        if (bounded == null) {
            return;
        }
        Map<String, WorkflowNode> byId = new HashMap<>();
        for (WorkflowNode node : nodes) {
            byId.putIfAbsent(node.stepId(), node);
        }
        Map<String, String> branchOf = branchInteriors(nodes, byId);
        Map<String, List<String>> enteredFrom = incomingEdges(nodes);
        for (ServiceDispatchNode call : bounded) {
            new Check(call, label, byId, branchOf, enteredFrom, initialStepId).run();
        }
    }

    /** The steps inside a branch, each mapped to a description of the first branch that reaches it. */
    private static Map<String, String> branchInteriors(List<WorkflowNode> nodes, Map<String, WorkflowNode> byId) {
        Map<String, String> branchOf = new HashMap<>();
        for (WorkflowNode node : nodes) {
            if (node instanceof ForkNode fork) {
                for (BranchStart branch : fork.branches()) {
                    String description = "branch '" + branch.branchId() + "' of fork '" + fork.stepId() + "'";
                    Set<String> reached =
                            WorkflowPlanValidator.reachableFrom(branch.startStepId(), fork.stepId(), byId);
                    for (String stepId : reached) {
                        branchOf.putIfAbsent(stepId, description);
                    }
                }
            }
        }
        return branchOf;
    }

    /** Every static edge of the plan, grouped by its target and listing the steps it leaves from. */
    private static Map<String, List<String>> incomingEdges(List<WorkflowNode> nodes) {
        Map<String, List<String>> entered = new HashMap<>();
        for (WorkflowNode node : nodes) {
            for (String target : successors(node)) {
                entered.computeIfAbsent(target, key -> new ArrayList<>()).add(node.stepId());
            }
        }
        return entered;
    }

    /** The step ids a node can lead to by a static edge, including the elapsed edge of a bounded call. */
    private static List<String> successors(WorkflowNode node) {
        List<String> targets = new ArrayList<>();
        switch (node) {
            case ServiceDispatchNode dispatch -> {
                targets.add(dispatch.nextStepId());
                if (dispatch.deadline() != null) {
                    targets.add(dispatch.deadline().elapsedStepId());
                }
            }
            case WaitSignalNode wait -> {
                targets.add(wait.nextStepId());
                if (wait.reply() != null) {
                    targets.add(wait.reply().failureNextStepId());
                }
                if (wait.timeout() != null) {
                    targets.add(wait.timeout().timeoutNextStepId());
                }
            }
            case TimerNode timer -> targets.add(timer.nextStepId());
            case HumanTaskNode task -> {
                for (HumanTaskNode.TaskDecision decision : task.decisions()) {
                    targets.add(decision.nextStepId());
                }
                targets.add(task.dueNextStepId());
            }
            case JoinNode join -> {
                targets.add(join.nextStepId());
                targets.add(join.failureStepId());
            }
            case ForkNode fork -> {
                for (BranchStart branch : fork.branches()) {
                    targets.add(branch.startStepId());
                }
                targets.add(fork.joinStepId());
            }
            default -> {
                // complete, fail, decision and compensation nodes have no static successor
            }
        }
        targets.removeIf(Objects::isNull);
        return targets;
    }

    /** Renders an id for a refusal, without a lone surrogate. */
    private static String display(String id) {
        return isWellFormed(id) ? id : "<invalid Unicode>";
    }

    /** The checks of one bounded call, in the order the refusals are reported. */
    private static final class Check {
        private final ServiceDispatchNode call;
        private final String label;
        private final Map<String, WorkflowNode> byId;
        private final Map<String, String> branchOf;
        private final Map<String, List<String>> enteredFrom;
        private final @Nullable String initialStepId;
        private final String elapsedId;

        Check(
                ServiceDispatchNode call,
                String label,
                Map<String, WorkflowNode> byId,
                Map<String, String> branchOf,
                Map<String, List<String>> enteredFrom,
                @Nullable String initialStepId) {
            this.call = call;
            this.label = label;
            this.byId = byId;
            this.branchOf = branchOf;
            this.enteredFrom = enteredFrom;
            this.initialStepId = initialStepId;
            this.elapsedId = call.deadline().elapsedStepId();
        }

        void run() {
            requireIds();
            if (call.compensationStepId() != null) {
                throw refusal("cannot have a compensation '" + display(call.compensationStepId()) + "'");
            }
            WaitSignalNode wait = requireReplyWait();
            String inBranch = branchOf.get(call.stepId());
            if (inBranch == null) {
                inBranch = branchOf.get(wait.stepId());
            }
            if (inBranch != null) {
                throw refusal("is reachable from " + inBranch + "; a bounded call cannot run inside a branch");
            }
            requireElapsedTarget();
            requireNoForeignEntry(wait);
            requireNoInstantaneousLoop();
        }

        private WorkflowDefinitionException refusal(String reason) {
            return new WorkflowDefinitionException("bounded call '" + display(call.stepId()) + "' (elapsed step '"
                    + display(elapsedId) + "') " + reason + " in " + label);
        }

        private void requireIds() {
            if (elapsedId.isBlank()) {
                throw refusal("needs a non-blank elapsed step");
            }
            if (!isWellFormed(elapsedId)) {
                throw refusal("has an elapsed step id that is not valid Unicode");
            }
            if (!isWellFormed(call.deadline().resolver().value())) {
                throw refusal("has a deadline resolver id that is not valid Unicode");
            }
        }

        private WaitSignalNode requireReplyWait() {
            if (!(byId.get(call.nextStepId()) instanceof WaitSignalNode wait)
                    || wait.reply() == null
                    || !call.stepId().equals(wait.reply().callStepId())) {
                throw refusal("must continue into its own reply wait; '" + display(call.nextStepId()) + "' is not");
            }
            if (wait.reply().completesLater()) {
                throw refusal("cannot complete later");
            }
            if (wait.timeout() == null) {
                throw refusal("needs a relative timeoutAfter budget on '" + wait.stepId() + "'");
            }
            if (!(wait.timeout().timeout() instanceof TimerSpec.After after)) {
                throw refusal("needs a relative timeoutAfter budget on '" + wait.stepId()
                        + "'; an absolute or state-derived timeout is not supported");
            }
            try {
                requireBudget(after.delay());
            } catch (IllegalArgumentException e) {
                throw new WorkflowDefinitionException(
                        "bounded call '" + display(call.stepId()) + "' (elapsed step '" + display(elapsedId) + "') on '"
                                + wait.stepId() + "': " + e.getMessage() + " in " + label,
                        e);
            }
            return wait;
        }

        private void requireElapsedTarget() {
            WorkflowNode target = byId.get(elapsedId);
            if (target == null) {
                throw refusal("names an elapsed step that does not exist");
            }
            if (target instanceof WaitSignalNode wait && wait.reply() != null) {
                throw refusal("names the reply wait of call '" + wait.reply().callStepId()
                        + "'; the elapsed step must be an ordinary main step");
            }
            if (target instanceof JoinNode) {
                throw refusal("names a join node; the elapsed step must be an ordinary main step");
            }
            if (target instanceof CompensationNode) {
                throw refusal("names a compensation node; the elapsed step must be an ordinary main step");
            }
            String inBranch = branchOf.get(elapsedId);
            if (inBranch != null) {
                throw refusal("names a step inside " + inBranch + "; the elapsed step must be an ordinary main step");
            }
        }

        private void requireNoForeignEntry(WaitSignalNode wait) {
            if (wait.stepId().equals(initialStepId)) {
                throw refusal("has the reply wait '" + wait.stepId() + "' as the initial step");
            }
            for (String source : enteredFrom.getOrDefault(wait.stepId(), List.of())) {
                if (!source.equals(call.stepId())) {
                    throw refusal("has its reply wait '" + wait.stepId() + "' entered from step '" + display(source)
                            + "'; only the call itself may enter it");
                }
            }
        }

        private void requireNoInstantaneousLoop() {
            List<String> loop = instantaneousLoop();
            if (loop != null) {
                throw refusal("can loop back to itself without waiting: " + String.join(" -> ", loop));
            }
        }

        /**
         * Follows the steps that never suspend from the elapsed step: the next step of a dispatch, or the elapsed step
         * of a bounded one. Waits, timers, tasks, forks, joins, decisions and terminals end the walk.
         */
        private @Nullable List<String> instantaneousLoop() {
            String callId = call.stepId();
            Set<String> seen = new LinkedHashSet<>();
            String id = elapsedId;
            while (id != null && seen.add(id)) {
                if (callId.equals(id)) {
                    List<String> path = new ArrayList<>();
                    path.add(display(callId));
                    for (String step : seen) {
                        path.add(display(step));
                    }
                    return path;
                }
                if (!(byId.get(id) instanceof ServiceDispatchNode dispatch)) {
                    return null;
                }
                id = dispatch.deadline() != null ? dispatch.deadline().elapsedStepId() : dispatch.nextStepId();
            }
            return null;
        }
    }
}
