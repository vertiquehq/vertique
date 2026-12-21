// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

import dev.vertique.workflow.dsl.WorkflowStep;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Scoped host grants. Duplicate keys, including identical declarations, prevent startup. */
public interface WorkflowDocumentExtensionRegistrar {
    /**
     * Register a deterministic library step for one exact scope, kind and schema version.
     * Exceptions thrown by this callback propagate and are fatal to the enclosing operation;
     * processing does not continue.
     *
     * @param <S> workflow state
     * @param scopeKey owning scope, without fallback
     * @param kind qualified name of at most 128 characters
     * @param version positive schema version
     * @param stateType exact indexed state class
     * @param fields up to sixteen required literal fields
     * @param exits one to sixteen required exit names
     * @param serviceReplies allowed service ids and exact reply classes, empty to forbid calls
     * @param factory constructs a fresh step on each build from checked inputs.
     *                Throw {@link ExtensionInput#invalid(String)} to reject a declared field.
     */
    <S> void register(
            String scopeKey,
            String kind,
            int version,
            Class<S> stateType,
            Map<String, ScalarType> fields,
            Set<String> exits,
            Map<String, Class<?>> serviceReplies,
            Function<ExtensionInput, WorkflowStep<S>> factory);
}
