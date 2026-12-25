// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.plan;

import dev.vertique.workflow.registry.CallbackId;
import jakarta.annotation.Nullable;
import java.util.Objects;

/**
 * A plan node that dispatches a service call and advances to the next step.
 *
 * <p>The engine builds a {@code WorkflowSideEffectIntent} from this node and records it via the
 * {@code WorkflowSideEffectRecorder}. After recording the intent, the engine advances to
 * {@code nextStepId}. If a {@code compensationStepId} is set, compensation is possible if the
 * workflow subsequently fails.
 *
 * <p>Source compatibility: the record gained the trailing {@code deadline} component, so a record deconstruction
 * pattern over {@code ServiceDispatchNode} must list it. The five-argument constructor stays and passes {@code null}.
 *
 * @param stepId unique step identifier within the plan
 * @param targetId service target identifier resolved at dispatch time
 * @param payloadCallbackId callback id for the function that derives the request payload from state
 * @param compensationStepId optional step id of the matching {@link CompensationNode}; null if no
 *     compensation is needed for this dispatch
 * @param nextStepId step to advance to after the intent is recorded
 * @param deadline optional bound that decides whether the call is admitted: the callback that reads the cutoff
 *     instant and the step that runs when the cutoff has already passed at admission; null for an ordinary call.
 *     Components added later are appended after this one
 */
public record ServiceDispatchNode(
        String stepId,
        String targetId,
        CallbackId payloadCallbackId,
        @Nullable String compensationStepId,
        String nextStepId,
        @Nullable Deadline deadline)
        implements WorkflowNode {

    /**
     * Creates an ordinary dispatch node without a deadline.
     *
     * @param stepId unique step identifier within the plan
     * @param targetId service target identifier resolved at dispatch time
     * @param payloadCallbackId callback id for the function that derives the request payload from state
     * @param compensationStepId optional step id of the matching {@link CompensationNode}
     * @param nextStepId step to advance to after the intent is recorded
     */
    public ServiceDispatchNode(
            String stepId,
            String targetId,
            CallbackId payloadCallbackId,
            @Nullable String compensationStepId,
            String nextStepId) {
        this(stepId, targetId, payloadCallbackId, compensationStepId, nextStepId, null);
    }

    /**
     * The bound of a service call.
     *
     * <p>At or after the cutoff, the engine takes the elapsed step with unchanged state.
     * An admitted call has a reply budget capped at the cutoff. Each delivery attempt needs
     * fresh permission before that limit. An authorized request can remain in flight past
     * the cutoff, so the target must guard any time-sensitive effect.
     *
     * @param resolver callback id of the timer resolver that reads the cutoff instant from state; by contract
     *     {@code <call step>.deadlineResolver}
     * @param elapsedStepId step that runs when the cutoff has passed at admission
     */
    public record Deadline(CallbackId resolver, String elapsedStepId) {

        /** Requires both components. */
        public Deadline {
            Objects.requireNonNull(resolver, "resolver");
            Objects.requireNonNull(elapsedStepId, "elapsedStepId");
        }
    }
}
