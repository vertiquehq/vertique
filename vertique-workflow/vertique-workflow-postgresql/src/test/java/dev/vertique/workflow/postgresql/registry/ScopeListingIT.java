// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.registry;

import static dev.vertique.workflow.postgresql.registry.ActivationFixtures.DEFAULT;
import static dev.vertique.workflow.postgresql.registry.DefinitionScenario.await;
import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.contract.WorkflowContract;
import dev.vertique.workflow.definition.it.fixture.OrderDocumentSignals;
import dev.vertique.workflow.definition.service.WorkflowDefinitionService;
import dev.vertique.workflow.postgresql.registry.ActivationFixtures.Scenario;
import dev.vertique.workflow.postgresql.registry.ManagedDefinitionDatabase.BootObservation;
import dev.vertique.workflow.registry.store.DefinitionFilter;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.DefinitionStatus;
import dev.vertique.workflow.registry.store.WorkflowDefinitionRecord;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Verifies scope intersections on ordered definition metadata and activation records through the service. */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class ScopeListingIT {

    @WorkflowContract
    public interface ListingContract extends OrderDocumentSignals {}

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("workflow_scope_listing_it")
            .withMigration("classpath:db/migration/workflow");

    private static final String ID = "listing-order";
    private static final String OTHER = "listing-return";

    @Test
    @DisplayName("Definition scope sets intersect with scalar scope, id and status without reading document bodies")
    void definitions(Vertx vertx) {
        try (var database = new DefinitionScenario(vertx, db)) {
            var observer = new WorkflowDefinitionSqlObserver();
            var node = database.attempt(List::of, new BootObservation(ID, 1, "unused", false), List.of(), observer, 10);
            assertThat(node.failure()).isNull();
            var scenario = new Scenario(database, node, ListingContract.class);
            scenario.own(ID, OTHER);
            scenario.publish(DEFAULT, ID, 1, 2);
            scenario.publish(DEFAULT, OTHER, 1);
            scenario.publishOwnGraph("beta", ID, 1);
            scenario.publishOwnGraph("acme", ID, 1);
            scenario.load("acme", ID, 2);

            var service = scenario.service();
            var acme = new DefinitionKey("acme", ID, 1);
            var beta = new DefinitionKey("beta", ID, 1);
            var first = new DefinitionKey(DEFAULT, ID, 1);
            var second = new DefinitionKey(DEFAULT, ID, 2);
            var available = Set.of(DefinitionStatus.AVAILABLE);
            var keys = new HashSet<>(Set.of("acme", DEFAULT));
            var selected = new DefinitionFilter(null, ID, available, keys);
            keys.clear();
            int bodiesBefore = observer.queries().size();

            assertKeys(service, new DefinitionFilter(null, ID, available, null), acme, beta, first, second);
            assertKeys(service, new DefinitionFilter("beta", ID, available, null), beta);
            assertKeys(service, new DefinitionFilter(null, ID, available, Set.of()));
            assertKeys(service, selected, acme, first, second);
            assertKeys(service, new DefinitionFilter("acme", ID, available, Set.of("acme", DEFAULT)), acme);
            assertKeys(service, new DefinitionFilter("beta", ID, available, Set.of("acme", DEFAULT)));
            assertThat(observer.queries()).hasSize(bodiesBefore);
        }
    }

    private static void assertKeys(
            WorkflowDefinitionService service, DefinitionFilter filter, DefinitionKey... expected) {
        assertThat(await(service.list(filter)))
                .as("metadata for %s", filter)
                .extracting(WorkflowDefinitionRecord::key)
                .containsExactly(expected);
    }

    @Test
    @DisplayName("Activation filters select the owning scope even when the target belongs to default")
    void activations(Vertx vertx) {
        try (var database = new DefinitionScenario(vertx, db)) {
            var scenario = new Scenario(database, database.node(List::of), ListingContract.class);
            scenario.own(ID);
            scenario.publish(DEFAULT, ID, 1, 2);
            scenario.publishOwnGraph("beta", ID, 1);
            var service = scenario.service();
            await(service.activate(DEFAULT, ID, DEFAULT, 1));
            await(service.activate("beta", ID, "beta", 1));
            await(service.activate("acme", ID, DEFAULT, 2));

            var acme = new Pointer("acme", ID, DEFAULT, 2);
            var beta = new Pointer("beta", ID, "beta", 1);
            var shared = new Pointer(DEFAULT, ID, DEFAULT, 1);
            var selected = Set.of("acme", DEFAULT);
            assertPointers(service, null, null, acme, beta, shared);
            assertPointers(service, "beta", null, beta);
            assertPointers(service, null, Set.of());
            assertPointers(service, null, selected, acme, shared);
            assertPointers(service, null, Set.of("acme"), acme);
            assertPointers(service, null, Set.of(DEFAULT), shared);
            assertPointers(service, "acme", selected, acme);
            assertPointers(service, "beta", selected);
        }
    }

    private record Pointer(String scope, String id, String target, long version) {}

    private static void assertPointers(
            WorkflowDefinitionService service, String scope, Set<String> keys, Pointer... expected) {
        var pointers = await(service.activations(scope, keys)).stream()
                .map(row -> new Pointer(row.scopeKey(), row.definitionId(), row.targetScopeKey(), row.version()))
                .toList();
        assertThat(pointers).as("scope %s and keys %s", scope, keys).containsExactly(expected);
    }
}
