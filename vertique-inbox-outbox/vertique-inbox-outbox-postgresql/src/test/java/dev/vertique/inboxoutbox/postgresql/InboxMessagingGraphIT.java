// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.multibindings.Multibinds;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.core.VertxConfig;
import dev.vertique.db.DbModule;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.MigrationDefinition;
import dev.vertique.db.postgresql.DbPostgresqlModule;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.inboxoutbox.InboxRepository;
import dev.vertique.inboxoutbox.InboxResult;
import dev.vertique.inboxoutbox.InboxService;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.postgresql.maintenance.OutboxMaintenanceCron;
import dev.vertique.services.Services;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Pool;
import jakarta.inject.Singleton;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Compiles and exercises the three supported ways of installing the PostgreSQL Inbox: the Inbox-only
 * module, the full transactional messaging module, and both together. Each graph must resolve one
 * {@link InboxService} serving all four overloads and contribute one migration declaration.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class InboxMessagingGraphIT {

    private static final String SOURCE = "graph-it";
    private static final MigrationDefinition DECLARATION =
            new MigrationDefinition("inbox-outbox", List.of("classpath:db/migration/inbox-outbox"), List.of());

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("inbox_graph")
            .withMigration("classpath:db/migration/inbox-outbox");

    @Test
    @DisplayName("Inbox-only graph serves all four overloads and contributes no relay or cron worker")
    void inboxOnlyGraph(Vertx vertx) throws Exception {
        InboxOnlyComponent graph =
                DaggerInboxMessagingGraphIT_InboxOnlyComponent.factory().create(vertx, config());
        try {
            assertSame(graph.inboxService(), graph.inboxService());
            assertSame(graph.inboxRepository(), graph.inboxRepository());
            assertEquals(Set.of(DECLARATION), graph.migrations());
            assertEquals(Set.of(), graph.deployments());
            assertEquals(Set.of(), graph.services());
            assertAllOverloads(graph.inboxService(), graph.pool());
        } finally {
            await(graph.pool().close());
        }
    }

    @Test
    @DisplayName("the original module keeps the shared repository and maintenance jobs and serves all four overloads")
    void fullGraph(Vertx vertx) throws Exception {
        FullComponent graph =
                DaggerInboxMessagingGraphIT_FullComponent.factory().create(vertx, config());
        try {
            assertSame(graph.inboxService(), graph.inboxService());
            assertSame(graph.concreteRepository(), graph.inboxRepository());
            assertSame(graph.concreteRepository(), graph.outboxRepository());
            assertEquals(Set.of(DECLARATION), graph.migrations());
            assertTrue(graph.services().stream().anyMatch(OutboxMaintenanceCron.class::isInstance));
            assertAllOverloads(graph.inboxService(), graph.pool());
        } finally {
            await(graph.pool().close());
        }
    }

    @Test
    @DisplayName("installing both modules reuses the same declarations and repository")
    void bothModules(Vertx vertx) throws Exception {
        BothComponent graph =
                DaggerInboxMessagingGraphIT_BothComponent.factory().create(vertx, config());
        try {
            assertSame(graph.inboxService(), graph.inboxService());
            assertSame(graph.concreteRepository(), graph.inboxRepository());
            assertSame(graph.concreteRepository(), graph.outboxRepository());
            assertEquals(Set.of(DECLARATION), graph.migrations());
            assertEquals(
                    1,
                    graph.services().stream()
                            .filter(OutboxMaintenanceCron.class::isInstance)
                            .count());
            assertAllOverloads(graph.inboxService(), graph.pool());
        } finally {
            await(graph.pool().close());
        }
    }

    private static void assertAllOverloads(InboxService service, Pool pool) throws Exception {
        String plainCaller = UUID.randomUUID().toString();
        InboxResult<String> first = await(pool.withTransaction(
                tx -> service.processOnce(plainCaller, SOURCE, tx, () -> Future.succeededFuture("a"))));
        assertEquals(new InboxResult.Processed<>("a"), first);

        String referencedCaller = UUID.randomUUID().toString();
        InboxResult<String> second = await(pool.withTransaction(tx ->
                service.processOnce(referencedCaller, SOURCE, tx, () -> Future.succeededFuture("b"), value -> "id-b")));
        assertEquals(new InboxResult.Processed<>("b", "id-b"), second);

        InboxResult<String> third = await(
                service.<String>processOnce(UUID.randomUUID().toString(), SOURCE, tx -> Future.succeededFuture("c")));
        assertEquals(new InboxResult.Processed<>("c"), third);

        InboxResult<String> fourth = await(service.<String>processOnce(
                UUID.randomUUID().toString(), SOURCE, tx -> Future.succeededFuture("d"), value -> "id-d"));
        assertEquals(new InboxResult.Processed<>("d", "id-d"), fourth);
    }

    private static JsonObject config() {
        DbPoolConfig pool = db.toPoolConfig();
        return new JsonObject()
                .put(
                        "db",
                        new JsonObject()
                                .put("host", pool.host())
                                .put("port", pool.port())
                                .put("database", pool.database())
                                .put("user", pool.user())
                                .put("password", pool.password()));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    /** Declares the worker multibindings so the Inbox-only graph can prove that both are empty. */
    @Module
    abstract static class WorkerSetsModule {

        @Multibinds
        abstract Set<VerticleDeployment> deployments();

        @Multibinds
        @Services
        abstract Set<Object> services();
    }

    @Singleton
    @Component(
            modules = {
                DbModule.class,
                DbPostgresqlModule.class,
                ConfigParsingModule.class,
                InboxPostgresqlModule.class,
                WorkerSetsModule.class
            })
    interface InboxOnlyComponent {

        Pool pool();

        InboxService inboxService();

        InboxRepository inboxRepository();

        Set<MigrationDefinition> migrations();

        Set<VerticleDeployment> deployments();

        @Services
        Set<Object> services();

        @Component.Factory
        interface Factory {
            InboxOnlyComponent create(@BindsInstance Vertx vertx, @BindsInstance @VertxConfig JsonObject config);
        }
    }

    @Singleton
    @Component(
            modules = {
                DbModule.class,
                DbPostgresqlModule.class,
                ConfigParsingModule.class,
                TransactionalMessagingPostgresqlModule.class
            })
    interface FullComponent {

        Pool pool();

        InboxService inboxService();

        InboxRepository inboxRepository();

        OutboxRepository outboxRepository();

        PgInboxOutboxRepository concreteRepository();

        Set<MigrationDefinition> migrations();

        @Services
        Set<Object> services();

        @Component.Factory
        interface Factory {
            FullComponent create(@BindsInstance Vertx vertx, @BindsInstance @VertxConfig JsonObject config);
        }
    }

    @Singleton
    @Component(
            modules = {
                DbModule.class,
                DbPostgresqlModule.class,
                ConfigParsingModule.class,
                TransactionalMessagingPostgresqlModule.class,
                InboxPostgresqlModule.class
            })
    interface BothComponent {

        Pool pool();

        InboxService inboxService();

        InboxRepository inboxRepository();

        OutboxRepository outboxRepository();

        PgInboxOutboxRepository concreteRepository();

        Set<MigrationDefinition> migrations();

        @Services
        Set<Object> services();

        @Component.Factory
        interface Factory {
            BothComponent create(@BindsInstance Vertx vertx, @BindsInstance @VertxConfig JsonObject config);
        }
    }
}
