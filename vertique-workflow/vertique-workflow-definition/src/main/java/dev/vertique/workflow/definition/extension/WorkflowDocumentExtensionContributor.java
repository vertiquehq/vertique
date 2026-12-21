// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

/** Contributes explicit scope grants once at startup. The contributor set is unordered. */
@FunctionalInterface
public interface WorkflowDocumentExtensionContributor {
    /**
     * Register trusted factories synchronously on the calling thread.
     * Exceptions thrown by this callback propagate and are fatal to the enclosing operation;
     * processing does not continue.
     *
     * @param registry registrar valid only during this callback
     */
    void contribute(WorkflowDocumentExtensionRegistrar registry);
}
