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

/** Checks scope set compatibility and immutable copies for instance and task queries. */
class ScopeFilterTest {

    @Test
    @DisplayName("Previous constructors omit scope sets and unrelated copies retain an immutable snapshot")
    void previousConstructorsAndCopies() {
        var instances = new WorkflowInstanceQuery(Set.of(), null, null, null, null, null, false, "beta");
        var tasks = new TaskFilter(null, null, null, null, null, null, null, null, false, "beta", null, null);
        assertNull(new WorkflowInstanceQuery(null, null, null, null, null, null, false).scopeKeys());
        assertNull(instances.scopeKeys());
        assertNull(new TaskFilter(null, null, null, null, null, null, null, null, false).scopeKeys());
        assertNull(new TaskFilter(null, null, null, null, null, null, null, null, false, "beta").scopeKeys());
        assertNull(new TaskFilter(null, null, null, null, null, null, null, null, false, "beta", null).scopeKeys());
        assertNull(tasks.scopeKeys());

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
                query.withScopeKey("default").scopeKeys(),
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
                filter.withScopeKey("default").scopeKeys(),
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
