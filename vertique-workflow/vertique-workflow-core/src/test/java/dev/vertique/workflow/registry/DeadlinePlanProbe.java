// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.registry;

import dev.vertique.workflow.plan.WorkflowPlan;
import dev.vertique.workflow.registry.store.WorkflowScopes;

/**
 * Test access to the registration checks that run on a plan after it is built, so that a plan assembled by hand
 * can be put through exactly the checks a registered definition meets.
 */
public final class DeadlinePlanProbe {

    private DeadlinePlanProbe() {}

    /** Runs the structural check of registration on {@code plan}. */
    public static void validateGraph(WorkflowPlan plan) {
        DefaultWorkflowRegistry.validatePlanGraph(
                plan, WorkflowScopes.DEFAULT, plan.definitionId(), plan.definitionVersion());
    }

    /** Runs the callback check of registration on {@code plan} against {@code callbacks}. */
    public static void validateCallbacks(WorkflowPlan plan, WorkflowCallbackRegistry callbacks) {
        DefaultWorkflowRegistry.validateCallbackConsistency(
                plan, callbacks, WorkflowScopes.DEFAULT, plan.definitionId(), plan.definitionVersion());
    }
}
