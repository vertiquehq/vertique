// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.dsl;

/**
 * A reusable, deterministic fragment of a workflow definition. A library typically returns one
 * from a typed factory. Only the registered callbacks run when a workflow instance advances.
 *
 * @param <S> the workflow state type
 * @see WorkflowBuilder#step
 */
@FunctionalInterface
public interface WorkflowStep<S> {
    /**
     * Declare a finite, acyclic graph starting at {@code entry}. Do not retain the context, read
     * mutable external state or perform I/O. Exceptions thrown by this callback propagate and are
     * fatal to the enclosing operation; processing does not continue.
     *
     * @param context the synchronous, placement-local definition context
     */
    void contribute(WorkflowStepContext<S> context);
}
