// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.registry;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.dsl.WorkflowDefinition;
import dev.vertique.workflow.postgresql.registry.ManagedDefinitionDatabase.AppComponent;
import dev.vertique.workflow.postgresql.registry.ManagedDefinitionDatabase.BootObservation;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry.Kind;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import java.util.List;

/** Restarts the application against one durable registry, including failed deployments. */
public final class WorkflowStepStartup implements AutoCloseable {
    private final DefinitionScenario database;
    private DefinitionScenario.Boot node;

    public WorkflowStepStartup(Vertx vertx, PostgresContainer db) {
        database = new DefinitionScenario(vertx, db);
    }

    public Throwable attempt(WorkflowDefinition<?, ?> first, WorkflowDefinition<?, ?>... others) {
        if (node != null) node.close();
        var definitions = new java.util.ArrayList<WorkflowDefinition<?, ?>>();
        definitions.add(first);
        definitions.addAll(List.of(others));
        var types = List.of(
                new WorkflowTypeCatalogEntry(Kind.CONTRACT, first.contract().getName(), first.contract()),
                new WorkflowTypeCatalogEntry(Kind.TYPE, first.stateType().getName(), first.stateType()));
        node = database.attempt(
                List::of,
                new BootObservation(first.definitionId(), 1, "unused", false),
                definitions,
                null,
                new JsonObject(),
                types);
        return node.failure();
    }

    public AppComponent app() {
        return node.app();
    }

    public String hash(String id) {
        return database.stored(id, 1).planHash();
    }

    public String status(String id) {
        return database.stored(id, 1).status();
    }

    public long pins(String id) {
        return database.livePinCount(id, 1, hash(id));
    }

    @Override
    public void close() {
        database.close();
    }
}
