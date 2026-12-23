// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;

import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.core.VertxConfig;
import dev.vertique.db.DbModule;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.postgresql.DbPostgresqlModule;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.inboxoutbox.OutboxOutcome;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.job.cron.CronJobRegistrar;
import dev.vertique.job.cron.CronScheduler;
import dev.vertique.job.cron.dagger.CronPersistenceMarker;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Pool;
import jakarta.inject.Singleton;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Proves that the relay deployment composes whether or not an application or another module binds an
 * {@link OutboxOutcomeConsumer}: the consumer is an optional binding of the PostgreSQL module.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class RelayOutcomeConsumerGraphIT {

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("relay_consumer_graph")
            .withMigration("classpath:db/migration/inbox-outbox");

    @Test
    @DisplayName("the relay is deployed when no outcome consumer is bound")
    void composesWithoutConsumer(Vertx vertx) throws Exception {
        WithoutConsumer graph =
                DaggerRelayOutcomeConsumerGraphIT_WithoutConsumer.factory().create(vertx, config());
        try {
            assertRelayDeployed(graph.deployments());
        } finally {
            await(graph.pool().close());
        }
    }

    @Test
    @DisplayName("the relay is deployed when an outcome consumer is bound")
    void composesWithConsumer(Vertx vertx) throws Exception {
        WithConsumer graph =
                DaggerRelayOutcomeConsumerGraphIT_WithConsumer.factory().create(vertx, config());
        try {
            assertRelayDeployed(graph.deployments());
        } finally {
            await(graph.pool().close());
        }
    }

    private static void assertRelayDeployed(Set<VerticleDeployment> deployments) {
        assertEquals(1, deployments.size());
        VerticleDeployment relay = deployments.iterator().next();
        assertEquals("outbox-relay", relay.name());
        assertInstanceOf(OutboxRelay.class, relay.supplier().get());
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

    /** Stands in for the cron bindings the compose validator of the PostgreSQL module needs. */
    @Module
    static class CronStubs {

        @Provides
        @Singleton
        static CronJobRegistrar registrar() {
            return mock(CronJobRegistrar.class);
        }

        @Provides
        @Singleton
        static CronScheduler scheduler() {
            return mock(CronScheduler.class);
        }

        @Provides
        @Singleton
        static CronPersistenceMarker marker() {
            return mock(CronPersistenceMarker.class);
        }
    }

    /** Binds an outcome consumer, as the services module does for a Workflow application. */
    @Module
    static class ConsumerModule {

        @Provides
        @Singleton
        static OutboxOutcomeConsumer consumer() {
            return new OutboxOutcomeConsumer() {
                @Override
                public Future<Boolean> awaits(String handle) {
                    return Future.succeededFuture(true);
                }

                @Override
                public Future<Void> onOutcome(OutboxOutcome outcome) {
                    return Future.succeededFuture();
                }
            };
        }
    }

    @Singleton
    @Component(
            modules = {
                DbModule.class,
                DbPostgresqlModule.class,
                ConfigParsingModule.class,
                CronStubs.class,
                TransactionalMessagingPostgresqlModule.class
            })
    interface WithoutConsumer {

        Pool pool();

        Set<VerticleDeployment> deployments();

        @Component.Factory
        interface Factory {
            WithoutConsumer create(@BindsInstance Vertx vertx, @BindsInstance @VertxConfig JsonObject config);
        }
    }

    @Singleton
    @Component(
            modules = {
                DbModule.class,
                DbPostgresqlModule.class,
                ConfigParsingModule.class,
                CronStubs.class,
                TransactionalMessagingPostgresqlModule.class,
                ConsumerModule.class
            })
    interface WithConsumer {

        Pool pool();

        Set<VerticleDeployment> deployments();

        @Component.Factory
        interface Factory {
            WithConsumer create(@BindsInstance Vertx vertx, @BindsInstance @VertxConfig JsonObject config);
        }
    }
}
