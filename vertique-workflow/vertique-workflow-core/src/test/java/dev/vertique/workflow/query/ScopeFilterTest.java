// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.security.PrincipalType;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.state.WorkflowStatus;
import dev.vertique.workflow.tasks.TaskFilter;
import dev.vertique.workflow.tasks.TaskPrincipals;
import dev.vertique.workflow.tasks.TaskStatus;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Checks scope selection and immutable copies for instance and task queries. */
class ScopeFilterTest {

    @Test
    @DisplayName("Either scope setter replaces or clears the entire selection")
    void replacesScopeSelection() {
        var query = WorkflowInstanceQuery.none().withScopeKeys(Set.of("acme")).withScopeKey("beta");
        var filter = TaskFilter.empty().withScopeKeys(Set.of("acme")).withScopeKey("beta");
        assertEquals(Set.of("beta"), query.scopeKeys());
        assertEquals(Set.of("beta"), filter.scopeKeys());
        assertNull(query.withScopeKey(null).scopeKeys());
        assertNull(filter.withScopeKey(null).scopeKeys());
        assertEquals(WorkflowInstanceQuery.none(), query.withScopeKeys(null));
        assertEquals(TaskFilter.empty(), filter.withScopeKeys(null));
    }

    @Test
    @DisplayName("Unrelated copies retain an immutable scope selection")
    void copiesPreserveScopes() {
        var instances = WorkflowInstanceQuery.none();
        var tasks = TaskFilter.empty();
        var keys = new HashSet<>(Set.of("acme"));
        var query = instances.withScopeKeys(keys);
        var filter = tasks.withScopeKeys(keys);
        var copies = List.of(
                query.scopeKeys(),
                query.withStatus(WorkflowStatus.RUNNING).scopeKeys(),
                query.withStatuses(Set.of(WorkflowStatus.WAITING)).scopeKeys(),
                query.withBusinessKey("order").scopeKeys(),
                query.withSubjectType("item").scopeKeys(),
                query.withSubjectId("42").scopeKeys(),
                query.withSubjectVersion("v1").scopeKeys(),
                query.withDefinitionId("review").scopeKeys(),
                query.withIncludeArchived(true).scopeKeys(),
                filter.scopeKeys(),
                filter.withAssigneeUser("alice").scopeKeys(),
                filter.withAssigneeRole("admin").scopeKeys(),
                filter.withAssigneeQueue("queue").scopeKeys(),
                filter.withWorkflowId(new WorkflowInstanceId(UUID.randomUUID())).scopeKeys(),
                filter.withStatus(TaskStatus.OPEN).scopeKeys(),
                filter.withDueBefore(Instant.EPOCH).scopeKeys(),
                filter.withSubjectType("item").scopeKeys(),
                filter.withSubjectId("42").scopeKeys(),
                filter.withIncludeArchived(true).scopeKeys(),
                filter.withTaskType("review").scopeKeys(),
                filter.withAssignedTo(new TaskPrincipals("alice", PrincipalType.USER, Set.of(), Set.of()))
                        .scopeKeys());
        keys.clear();

        for (var copy : copies) {
            assertEquals(Set.of("acme"), copy);
            assertThrows(UnsupportedOperationException.class, () -> copy.add("beta"));
        }
        assertEquals(instances, query.withScopeKeys(null));
        assertEquals(tasks, filter.withScopeKeys(null));
        assertEquals(Set.of(), query.withScopeKeys(Set.of()).scopeKeys());
        assertEquals(Set.of(), filter.withScopeKeys(Set.of()).scopeKeys());
        assertEquals(Set.of("beta"), query.withScopeKeys(Set.of("beta")).scopeKeys());
        assertEquals(Set.of("beta"), filter.withScopeKeys(Set.of("beta")).scopeKeys());
    }
}
