// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.ElementsIntoSet;
import dagger.multibindings.IntoSet;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.config.JsonConfigPaths;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.core.lifecycle.ComposeValidator;
import dev.vertique.core.lifecycle.LifecyclePhase;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.DbSchemasModule;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.InboxOutboxCleanupConfig;
import dev.vertique.inboxoutbox.InboxRepository;
import dev.vertique.inboxoutbox.InboxService;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.inboxoutbox.OutboxPublishObserver;
import dev.vertique.inboxoutbox.OutboxQueueProbe;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.OutboxService;
import dev.vertique.inboxoutbox.RelayCapabilities;
import dev.vertique.inboxoutbox.TransactionalMessagingModule;
import dev.vertique.inboxoutbox.ops.OutboxOperationListener;
import dev.vertique.inboxoutbox.ops.OutboxOperations;
import dev.vertique.inboxoutbox.postgresql.compose.InboxOutboxPostgresqlComposeValidator;
import dev.vertique.inboxoutbox.postgresql.maintenance.OutboxMaintenanceCron;
import dev.vertique.inboxoutbox.query.OutboxQueryConfig;
import dev.vertique.inboxoutbox.query.OutboxQueryService;
import dev.vertique.logging.LoggingContextModule;
import dev.vertique.services.Services;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import jakarta.annotation.Nullable;
import jakarta.inject.Qualifier;
import jakarta.inject.Singleton;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dagger module that wires the PostgreSQL-backed transactional messaging implementation.
 *
 * <p>Includes {@link InboxPostgresqlModule} for the inbox service and the shared repository, binds
 * the outbox repository interface to the same {@link PgInboxOutboxRepository}, registers the service
 * implementations, and contributes a set of {@link VerticleDeployment} descriptors for the
 * {@link OutboxRelay} verticle when local delivery is enabled. Setting
 * {@code inboxOutbox.relay.enabled=false} keeps publishing and maintenance available.
 *
 * <p>The repository is built with the optional {@link DbSchemas} placement, so the inbox and outbox
 * tables are read and written in the schema mapped for the {@code inbox-outbox} instance and resolve
 * through the connection's default schema when no mapping exists. The module also includes,
 * through {@link InboxPostgresqlModule}, {@link InboxOutboxMigrationsModule}, which contributes the
 * inbox/outbox migration declaration, and it includes {@link DbSchemasModule}, which declares the optional {@link DbSchemas} binding.
 *
 * <p>Includes {@link TransactionalMessagingModule} so that the {@link OutboxDestinationHandler}
 * multibinding is available for adapter modules to contribute to. Each registered handler declares
 * its own {@link ClaimScope} via {@link OutboxDestinationHandler#claimScope()}, which is collected
 * at startup to build the {@link RelayCapabilities} that drive the dynamic claim query. The same
 * included module declares the {@link OutboxPublishObserver} multibinding; every contributed
 * observer is handed to each relay instance.
 *
 * <p>Usage:
 * <pre>{@code
 * @Component(modules = {
 *     DbPostgresqlModule.class,
 *     TransactionalMessagingPostgresqlModule.class,
 *     // optional adapter modules:
 *     // TransactionalMessagingServiceModule.class,
 *     // TransactionalMessagingKafkaModule.class,
 * })
 * public interface AppComponent { ... }
 * }</pre>
 */
@Module(
        includes = {
            TransactionalMessagingModule.class,
            dev.vertique.context.ContextRuntimeModule.class,
            LoggingContextModule.class,
            InboxPostgresqlModule.class,
            DbSchemasModule.class
        })
public abstract class TransactionalMessagingPostgresqlModule {

    // Components compiled before the Inbox-only module call three generated factories by name.
    // Keep their entry points without contributing duplicate unqualified bindings to new graphs.
    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    @interface LegacyFactory {}

    /** The consumer that says whether a reply wait is still open: absent unless a module or application binds one. */
    @BindsOptionalOf
    abstract OutboxOutcomeConsumer outcomeConsumer();

    @Provides
    @LegacyFactory
    static PgInboxOutboxRepository pgInboxOutboxRepository(
            Pool pool, PgDbExceptionMapper mapper, Optional<DbSchemas> schemas) {
        return InboxPostgresqlModule.pgInboxOutboxRepository(pool, mapper, schemas);
    }

    @Provides
    @LegacyFactory
    static InboxRepository inboxRepository(PgInboxOutboxRepository impl) {
        return InboxPostgresqlModule.inboxRepository(impl);
    }

    @Provides
    @LegacyFactory
    static InboxService inboxService(DefaultInboxService impl) {
        return InboxPostgresqlModule.inboxService(impl);
    }

    /**
     * Provides the {@link OutboxRepository} binding, delegating to the shared PostgreSQL
     * repository implementation.
     *
     * @param impl the PostgreSQL inbox/outbox repository
     * @return the {@link OutboxRepository} to use throughout the application
     */
    @Provides
    @Singleton
    static OutboxRepository outboxRepository(PgInboxOutboxRepository impl) {
        return impl;
    }

    /**
     * Provides the {@link PgOutboxQueryService}, applying the schema mapping for the {@code inbox-outbox}
     * instance when a {@link DbSchemas} binding exists, so its statements address the same {@code outbox} table
     * as the repository.
     *
     * <p>A binding exposes no endpoint by itself; an administration adapter has to be installed to use it.
     *
     * @param pool    the PostgreSQL connection pool
     * @param mapper  the PostgreSQL failure mapper
     * @param schemas the optional schema placement; absent means unqualified table names
     * @param config  the query configuration
     * @return the scoped PostgreSQL outbox query service
     */
    @Provides
    @Singleton
    static PgOutboxQueryService pgOutboxQueryService(
            Pool pool, PgDbExceptionMapper mapper, Optional<DbSchemas> schemas, OutboxQueryConfig config) {
        return new PgOutboxQueryService(pool, mapper, schemas.orElseGet(DbSchemas::empty), config);
    }

    /**
     * Provides the {@link OutboxQueryService} binding, delegating to the PostgreSQL implementation.
     *
     * @param impl the PostgreSQL outbox query service
     * @return the {@link OutboxQueryService} to use throughout the application
     */
    @Provides
    @Singleton
    static OutboxQueryService outboxQueryService(PgOutboxQueryService impl) {
        return impl;
    }

    /**
     * Provides the {@link PgOutboxOperations}, applying the schema mapping for the {@code inbox-outbox}
     * instance when a {@link DbSchemas} binding exists.
     *
     * @param pool      the PostgreSQL connection pool
     * @param mapper    the PostgreSQL failure mapper
     * @param schemas   the optional schema placement; absent means unqualified table names
     * @param holder    the context holder the security context of a command is read from when it is called
     * @param listeners the listeners contributed by applications and adapter modules, told how each command ended;
     *                  empty when nothing listens
     * @return the scoped PostgreSQL outbox operations service
     */
    @Provides
    @Singleton
    static PgOutboxOperations pgOutboxOperations(
            Pool pool,
            PgDbExceptionMapper mapper,
            Optional<DbSchemas> schemas,
            ContextHolder holder,
            Set<OutboxOperationListener> listeners) {
        return new PgOutboxOperations(
                pool, mapper, schemas.orElseGet(DbSchemas::empty), holder, listeners, Clock.systemUTC());
    }

    /**
     * Provides the {@link OutboxOperations} binding, delegating to the PostgreSQL implementation.
     *
     * @param impl the PostgreSQL outbox operations service
     * @return the {@link OutboxOperations} to use throughout the application
     */
    @Provides
    @Singleton
    static OutboxOperations outboxOperations(PgOutboxOperations impl) {
        return impl;
    }

    /**
     * Provides the {@link OutboxQueueProbe} binding, delegating to the shared PostgreSQL
     * repository implementation.
     *
     * @param impl the PostgreSQL inbox/outbox repository
     * @return the {@link OutboxQueueProbe} that reads the outbox queue size
     */
    @Provides
    @Singleton
    static OutboxQueueProbe outboxQueueProbe(PgInboxOutboxRepository impl) {
        return impl;
    }

    /**
     * Provides the {@link OutboxService} binding, delegating to the default implementation.
     *
     * @param impl the default outbox service
     * @return the {@link OutboxService} to use throughout the application
     */
    @Provides
    @Singleton
    static OutboxService outboxService(DefaultOutboxService impl) {
        return impl;
    }

    /**
     * Provides {@link OutboxRelayConfig} as a Dagger {@link Singleton} binding so it can be
     * injected by both {@link OutboxRelay} and the cluster-singleton outbox maintenance service.
     *
     * <p>Deserialised from the {@code inboxOutbox.relay} section of the application config.
     *
     * @param config the application configuration root
     * @param parser the injected config parser
     * @return the outbox relay configuration
     * @throws dev.vertique.inboxoutbox.exception.InboxOutboxConfigurationException when
     *     {@code inboxOutbox.relay.maxAttempts} is below 1
     */
    @Provides
    @Singleton
    static OutboxRelayConfig outboxRelayConfig(@VertxConfig JsonObject config, ConfigParser parser) {
        return parser.parse(
                        JsonConfigPaths.navigateObject(JsonConfigPaths.navigateObject(config, "inboxOutbox"), "relay"),
                        OutboxRelayConfig.class)
                .validated();
    }

    /**
     * Contributes {@link OutboxMaintenanceCron} into the {@code @Services} multibinding so
     * the cron registrar discovers its {@code @CronJob}-annotated maintenance methods
     * ({@code recoverStaleLeases} and {@code cleanup}).
     *
     * @param impl the outbox maintenance service implementation
     * @return the impl as a raw {@link Object} (required by the {@code @Services} binding shape)
     */
    @Provides
    @Singleton
    @IntoSet
    @Services
    static Object outboxMaintenance(OutboxMaintenanceCron impl) {
        return impl;
    }

    /**
     * Provides {@link InboxOutboxCleanupConfig} as a Dagger {@link Singleton} binding so it can be
     * injected by both {@link OutboxRelay} and the cluster-singleton outbox maintenance service.
     *
     * <p>Deserialised from the {@code inboxOutbox.cleanup} section of the application config.
     *
     * @param config the application configuration root
     * @param parser the injected config parser
     * @return the inbox/outbox cleanup configuration
     */
    @Provides
    @Singleton
    static InboxOutboxCleanupConfig inboxOutboxCleanupConfig(@VertxConfig JsonObject config, ConfigParser parser) {
        return parser.parse(
                JsonConfigPaths.navigateObject(JsonConfigPaths.navigateObject(config, "inboxOutbox"), "cleanup"),
                InboxOutboxCleanupConfig.class);
    }

    /**
     * Provides {@link OutboxQueryConfig} as a Dagger {@link Singleton} binding for the outbox query service.
     *
     * <p>Deserialised from the {@code inboxOutbox.query} section of the application config; an absent section
     * yields the defaults.
     *
     * @param config the application configuration root
     * @param parser the injected config parser
     * @return the query configuration
     */
    @Provides
    @Singleton
    static OutboxQueryConfig outboxQueryConfig(@VertxConfig JsonObject config, ConfigParser parser) {
        return parser.parse(
                JsonConfigPaths.navigateObject(JsonConfigPaths.navigateObject(config, "inboxOutbox"), "query"),
                OutboxQueryConfig.class);
    }

    /**
     * Contributes {@link InboxOutboxPostgresqlComposeValidator} into the
     * {@code Set<ComposeValidator>} multibinding so the framework materializes it in the
     * {@link LifecyclePhase#VALIDATE VALIDATE} lifecycle phase (forcing its construction-time,
     * constructible-as-validation check) with no app code referencing it directly.
     *
     * <p>Dagger constructs the validator through its {@code @Inject} constructor, which
     * establishes the required dependency edges ({@link dev.vertique.job.cron.CronJobRegistrar},
     * {@link dev.vertique.job.cron.CronScheduler},
     * {@link dev.vertique.job.cron.dagger.CronPersistenceMarker}).
     *
     * @param impl the compose validator, constructed via its {@code @Inject} constructor
     * @return the validator as a {@link ComposeValidator}
     */
    @Provides
    @Singleton
    @IntoSet
    static ComposeValidator inboxOutboxPostgresqlComposeValidator(InboxOutboxPostgresqlComposeValidator impl) {
        return impl;
    }

    record RelayExecutionConfig(boolean enabled) {
        @JsonCreator
        static RelayExecutionConfig fromJson(@JsonProperty("enabled") @Nullable Boolean enabled) {
            return enabled == null ? defaults() : new RelayExecutionConfig(enabled);
        }

        static RelayExecutionConfig defaults() {
            return new RelayExecutionConfig(true);
        }
    }

    @Provides
    @Singleton
    static RelayExecutionConfig relayExecutionConfig(@VertxConfig JsonObject config, ConfigParser parser) {
        JsonObject section = JsonConfigPaths.navigateObject(config, "inboxOutbox", "relay");
        try {
            return parser.parse(section, RelayExecutionConfig.class);
        } catch (ConfigurationException invalid) {
            // Mapper causes can contain the rejected value.
            throw new ConfigurationException("Invalid configuration at inboxOutbox.relay.enabled");
        }
    }

    /**
     * Provides the set of {@link VerticleDeployment} descriptors for outbox relay instances.
     *
     * <p>Reads relay configuration from {@code inboxOutbox.relay} in the application config.
     * Deploys {@link OutboxRelayConfig#instances()} instances of {@link OutboxRelay} in the
     * {@link LifecyclePhase#SERVICES} phase at priority 100.
     *
     * <p>The relay deployment uses the {@code nodeId} derived from the shared
     * {@link PgInboxOutboxRepository} instance as a base prefix, then appends a per-instance
     * counter suffix (e.g., {@code "hostname-a1b2c3d4-0"}, {@code "hostname-a1b2c3d4-1"}) so
     * that each {@link OutboxRelay} instance holds a unique {@code claimed_by} value and stale
     * lease reclaim operates correctly under multi-instance deployments.
     *
     * <p>{@link RelayCapabilities} are derived directly from the deduped handler map: each
     * registered {@link OutboxDestinationHandler} must return a non-null {@link ClaimScope} from
     * {@link OutboxDestinationHandler#claimScope()}. A {@code null} scope fails fast at startup
     * with a {@link NullPointerException} naming the offending destination type
     * (see {@link OutboxRelay#deriveCapabilities(Map)}).
     *
     * @param relayConfig      outbox relay configuration (polling interval, batch size, etc.)
     * @param pgRepository     the concrete PostgreSQL repository (provides nodeId)
     * @param handlers         the set of destination handlers contributed by adapter modules
     * @param observers        the set of publish observers contributed by applications and adapter
     *                         modules; empty when nothing observes publish attempts
     * @param outcomeConsumer  the consumer that says whether a reply wait is still open; empty when no module or
     *                         application binds one, in which case the relay defers a reply entry unsent
     * @param connectOptions   PostgreSQL connect options for the LISTEN/NOTIFY connection
     * @param composeValidator compose-time validation guard; its presence as a parameter forces
     *                         Dagger to construct the validator (and the cron bindings it depends
     *                         on) during graph construction, providing the manual-path guarantee
     *                         for applications that still deploy the relay themselves
     * @param executionConfig whether this node runs the relay
     * @return the relay deployment descriptor, or an empty set when local delivery is disabled
     */
    @Provides
    @Singleton
    @ElementsIntoSet
    static Set<VerticleDeployment> relayDeployments(
            OutboxRelayConfig relayConfig,
            PgInboxOutboxRepository pgRepository,
            Set<OutboxDestinationHandler> handlers,
            Set<OutboxPublishObserver> observers,
            Optional<OutboxOutcomeConsumer> outcomeConsumer,
            PgConnectOptions connectOptions,
            @SuppressWarnings("unused") InboxOutboxPostgresqlComposeValidator composeValidator,
            RelayExecutionConfig executionConfig) {
        Map<DestinationType, OutboxDestinationHandler> handlerMap = OutboxRelay.buildHandlerMap(handlers);
        RelayCapabilities capabilities = OutboxRelay.deriveCapabilities(handlerMap);
        if (!executionConfig.enabled()) {
            return Set.of();
        }

        List<OutboxPublishObserver> observerList = List.copyOf(observers);

        String baseNodeId = pgRepository.nodeId();
        AtomicInteger instanceCounter = new AtomicInteger();

        return Set.of(new VerticleDeployment(
                "outbox-relay",
                () -> new OutboxRelay(
                        relayConfig,
                        pgRepository,
                        handlerMap,
                        capabilities,
                        connectOptions,
                        baseNodeId + "-" + instanceCounter.getAndIncrement(),
                        observerList,
                        outcomeConsumer),
                new DeploymentOptions().setInstances(relayConfig.instances()),
                LifecyclePhase.SERVICES,
                100));
    }
}
