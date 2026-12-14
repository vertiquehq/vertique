// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.query.PageCursor;
import dev.vertique.security.PrincipalType;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.tasks.TaskFilter;
import dev.vertique.workflow.tasks.TaskPrincipals;
import dev.vertique.workflow.tasks.TaskStatus;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowIterator;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Checks the statement and bindings sent to the caller's client for a task page. */
class PgTaskStoreQueryTest {

    @Test
    @DisplayName("A workflow id wrapping null still binds one null to the workflow predicate")
    void bindsNullWorkflowIdValue() throws Exception {
        var filter = TaskFilter.empty().withWorkflowId(new WorkflowInstanceId(null));

        var query = capture(filter);

        assertThat(query.sql().replace("\"", "")).contains("workflow_id = $1");
        assertEquals(1, query.params().size());
        assertNull(query.params().getValue(0));
    }

    @Test
    @DisplayName("Inbox keys, UTC cutoff and scope selections retain their types and positions on the page")
    void capturesFilterBindings() throws Exception {
        var workflow = new WorkflowInstanceId(new UUID(0, 42));
        var alice = TaskPrincipals.ofUser("alice", Set.of("reviewer"), Set.of("inbox"));
        var cutoff = Instant.parse("2026-01-02T03:04:05Z");
        var filter = TaskFilter.empty()
                .withWorkflowId(workflow)
                .withStatus(TaskStatus.OPEN)
                .withAssignedTo(alice)
                .withDueBefore(cutoff)
                .withSubjectType("invoice")
                .withSubjectId("s-1")
                .withScopeKey("east")
                .withTaskType("approve");

        var query = capture(filter);

        assertThat(query.sql().replace("\"", ""))
                .contains("wt.status = 'OPEN'", "wt.assignee_type = 'USER'", "wt.assignee_key = $2")
                .contains("wt.assignee_type = 'ROLE'", "wt.assignee_key = ANY($3)")
                .contains("wt.assignee_type = 'QUEUE'", "wt.assignee_key = ANY($4)")
                .contains("wt.due_at < $5", "wt.scope_key = $8", "wi.archived_at IS NULL")
                .doesNotContain("alice", "reviewer", "inbox", "invoice", "s-1", "east", "approve");
        Tuple params = query.params();
        assertEquals(9, params.size());
        assertEquals(workflow.value(), params.getValue(0));
        assertEquals("alice", params.getValue(1));
        assertThat(assertInstanceOf(String[].class, params.getValue(2))).containsExactly("reviewer");
        assertThat(assertInstanceOf(String[].class, params.getValue(3))).containsExactly("inbox");
        assertEquals(cutoff.atOffset(ZoneOffset.UTC), params.getValue(4));
        assertEquals("invoice", params.getValue(5));
        assertEquals("s-1", params.getValue(6));
        assertEquals("east", params.getValue(7));
        assertEquals("approve", params.getValue(8));

        for (var scopes : List.of(Set.<String>of(), Set.of("east", "west"))) {
            var scoped = capture(TaskFilter.empty().withStatus(TaskStatus.OPEN).withScopeKeys(scopes));
            assertThat(scoped.sql().replace("\"", "")).contains("status = $1", "scope_key = ANY($2::varchar[])");
            assertEquals(2, scoped.params().size());
            assertEquals("OPEN", scoped.params().getValue(0));
            assertThat(assertInstanceOf(String[].class, scoped.params().getValue(1)))
                    .containsExactlyInAnyOrder(scopes.toArray(String[]::new));
        }

        var userOnly = capture(TaskFilter.empty().withAssignedTo(TaskPrincipals.ofUser("alice", Set.of(), Set.of())));
        assertEquals(1, userOnly.params().size());
        assertEquals("alice", userOnly.params().getValue(0));
        assertThat(userOnly.sql()).doesNotContain("'ROLE'", "'QUEUE'");

        var service = new TaskPrincipals("alice", PrincipalType.SERVICE, alice.roles(), alice.queues());
        var denied = capture(TaskFilter.empty().withAssignedTo(service));
        assertThat(denied.sql()).contains("FALSE");
        assertEquals(0, denied.params().size());
    }

    @SuppressWarnings("unchecked")
    private static PageStatement capture(TaskFilter filter) throws Exception {
        var store = new PgTaskStore(mock(Pool.class), new PgDbExceptionMapper());
        RowSet<Row> empty = mock(RowSet.class);
        when(empty.iterator()).thenReturn(mock(RowIterator.class));
        return capture(store, filter, (sql, tuple) -> Future.succeededFuture(empty));
    }

    record PageStatement(String sql, Tuple params) {}

    /** Forward the exact page to the supplied executor, so the plan test can use the live database. */
    @SuppressWarnings("unchecked")
    static PageStatement capture(
            PgTaskStore store, TaskFilter filter, BiFunction<String, Tuple, Future<RowSet<Row>>> execute)
            throws Exception {
        var calls = new ArrayList<PageStatement>();
        var client = mock(SqlClient.class);
        when(client.preparedQuery(anyString())).thenAnswer(preparation -> {
            String sql = preparation.getArgument(0);
            PreparedQuery<RowSet<Row>> prepared = mock(PreparedQuery.class);
            when(prepared.execute(any(Tuple.class))).thenAnswer(execution -> {
                Tuple tuple = execution.getArgument(0);
                calls.add(new PageStatement(sql, tuple));
                return execute.apply(sql, tuple);
            });
            return prepared;
        });

        store.findByFilter(filter, PageCursor.first(20), client)
                .toCompletionStage()
                .toCompletableFuture()
                .get(10, TimeUnit.SECONDS);
        assertEquals(1, calls.size(), "one prepared statement per task page");
        return calls.getFirst();
    }
}
