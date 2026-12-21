// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.registry;

import static dev.vertique.workflow.registry.store.WorkflowScopes.DEFAULT;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.core.VertxModule;
import dev.vertique.core.lifecycle.CoreLifecycleStepsModule;
import dev.vertique.deploy.DeployerModule;
import dev.vertique.workflow.contract.WorkflowContract;
import dev.vertique.workflow.definition.callbacks.FailMessageFactoryContributor;
import dev.vertique.workflow.definition.callbacks.NamedFailMessageFactory;
import dev.vertique.workflow.definition.callbacks.NamedStartStateMapper;
import dev.vertique.workflow.definition.callbacks.StartStateMapperContributor;
import dev.vertique.workflow.definition.di.WorkflowDefinitionModule;
import dev.vertique.workflow.definition.extension.ScalarType;
import dev.vertique.workflow.definition.extension.WorkflowDocumentExtensionContributor;
import dev.vertique.workflow.definition.extension.WorkflowDocumentExtensionRegistrar;
import dev.vertique.workflow.definition.source.DefinitionResource;
import dev.vertique.workflow.di.WorkflowDefinitionsConfigModule;
import dev.vertique.workflow.di.WorkflowExecutorConfigModule;
import dev.vertique.workflow.ops.RelayedSignals;
import dev.vertique.workflow.postgresql.engine.WorkflowPostgresqlModule;
import dev.vertique.workflow.postgresql.registry.ManagedDefinitionDatabase.AppComponent;
import dev.vertique.workflow.postgresql.registry.ManagedDefinitionDatabase.DefinitionSourceModule;
import dev.vertique.workflow.postgresql.registry.ManagedDefinitionDatabase.PostgresInfrastructureModule;
import dev.vertique.workflow.schema.WorkflowSchemaModule;
import dev.vertique.workflow.types.WorkflowType;
import dev.vertique.workflow.types.WorkflowTypeCatalog;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry.Kind;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/** Each worker gets its own grants, callbacks, type catalog and durable registry. */
@Module
final class DocumentExtensionGraph {
    @WorkflowContract("warehouse")
    public interface Warehouse {}

    @WorkflowType("lot")
    public record Lot(boolean sealIntact) {}

    @WorkflowType("inventory.receipt")
    public record Receipt(boolean accepted) {}

    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                ConfigParsingModule.class,
                WorkflowDefinitionsConfigModule.class,
                WorkflowExecutorConfigModule.class,
                DeployerModule.class,
                CoreLifecycleStepsModule.class,
                WorkflowPostgresqlModule.class,
                WorkflowDefinitionModule.class,
                DefinitionSourceModule.class,
                PostgresInfrastructureModule.class,
                WorkflowSchemaModule.class,
                ManagedDefinitionDatabase.SchemaBindings.class,
                ManagedDefinitionDatabase.DefinitionEventsModule.class,
                DocumentExtensionGraph.class
            })
    interface Worker extends AppComponent {
        RelayedSignals<SqlClient> replies();
    }

    private final boolean grantEastV1;
    final AtomicInteger eastV1 = new AtomicInteger();
    final AtomicInteger eastV2 = new AtomicInteger();
    final AtomicInteger defaultV1 = new AtomicInteger();
    final AtomicInteger reductions = new AtomicInteger();

    DocumentExtensionGraph(boolean grantEastV1) {
        this.grantEastV1 = grantEastV1;
    }

    Worker build(Vertx vertx, Pool pool, DefinitionResource... resources) {
        return DaggerDocumentExtensionGraph_Worker.builder()
                .vertxModule(new VertxModule(vertx, ManagedDefinitionDatabase.withFastExecutor(new JsonObject())))
                .postgresInfrastructureModule(new PostgresInfrastructureModule(pool))
                .definitionSourceModule(new DefinitionSourceModule(() -> List.of(resources)))
                .documentExtensionGraph(this)
                .build();
    }

    @Provides
    @IntoSet
    static WorkflowTypeCatalog catalog() {
        return () -> List.of(
                new WorkflowTypeCatalogEntry(Kind.CONTRACT, "warehouse", Warehouse.class),
                new WorkflowTypeCatalogEntry(Kind.TYPE, "lot", Lot.class),
                new WorkflowTypeCatalogEntry(Kind.TYPE, "inventory.receipt", Receipt.class));
    }

    @Provides
    @IntoSet
    static StartStateMapperContributor identity() {
        return b -> b.register(new NamedStartStateMapper<>("lot.identity", Lot.class, Lot.class, lot -> lot));
    }

    @Provides
    @IntoSet
    static FailMessageFactoryContributor broken() {
        return b -> b.register(new NamedFailMessageFactory<>("lot.broken", Lot.class, lot -> "The seal is damaged"));
    }

    @Provides
    @IntoSet
    WorkflowDocumentExtensionContributor grants() {
        return registry -> {
            // Same timer and route table, different selectors. A matching hash cannot identify the callback.
            if (grantEastV1) hold(registry, "east", 1, eastV1, Lot::sealIntact);
            hold(registry, "east", 2, eastV2, lot -> !lot.sealIntact());
            hold(registry, DEFAULT, 1, defaultV1, lot -> false);
            registry.register(
                    "east",
                    "warehouse.check",
                    1,
                    Lot.class,
                    Map.of(),
                    Set.of("done"),
                    Map.of("inventory", Receipt.class),
                    input -> context -> {
                        context.exit("done", input.exit("done"));
                        context.call(
                                "entry",
                                "inventory",
                                lot -> lot,
                                Receipt.class,
                                (lot, receipt) -> {
                                    reductions.incrementAndGet();
                                    return new Lot(receipt.accepted());
                                },
                                "@done",
                                (lot, failure) -> lot,
                                "@done",
                                Duration.ofHours(1),
                                lot -> lot,
                                "@done");
                    });
        };
    }

    private static void hold(
            WorkflowDocumentExtensionRegistrar registry,
            String scope,
            int version,
            AtomicInteger builds,
            Predicate<Lot> release) {
        registry.register(
                scope,
                "warehouse.cooling-hold",
                version,
                Lot.class,
                Map.of("holdMs", ScalarType.LONG),
                Set.of("release", "quarantine"),
                Map.of(),
                input -> {
                    builds.incrementAndGet();
                    return context -> {
                        context.exit("release", input.exit("release"));
                        context.exit("quarantine", input.exit("quarantine"));
                        context.timer("entry", Duration.ofMillis(input.longValue("holdMs")), "check");
                        context.decide(
                                "check",
                                lot -> release.test(lot) ? "ok" : "damaged",
                                Map.of("ok", "@release", "damaged", "@quarantine"));
                    };
                });
    }
}
