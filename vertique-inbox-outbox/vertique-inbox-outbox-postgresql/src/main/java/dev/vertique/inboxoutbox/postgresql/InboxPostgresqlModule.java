// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dagger.Module;
import dagger.Provides;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.DbSchemasModule;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.inboxoutbox.InboxRepository;
import dev.vertique.inboxoutbox.InboxService;
import io.vertx.sqlclient.Pool;
import jakarta.inject.Singleton;
import java.util.Optional;

/**
 * Dagger module that wires the PostgreSQL-backed inbox on its own.
 *
 * <p>Provides {@link InboxService}, {@link InboxRepository} and the shared
 * {@link PgInboxOutboxRepository}, and includes {@link InboxOutboxMigrationsModule} for the
 * {@code inbox-outbox} migration declaration and {@link DbSchemasModule} for the optional
 * {@link DbSchemas} binding. The component must supply the database bindings ({@link Pool} and
 * {@link PgDbExceptionMapper}).
 *
 * <p>It contributes no relay, no cron job and no other scheduled work, so nothing deletes expired
 * inbox rows unless the deployment calls {@link InboxRepository#cleanup(int, int)}.
 *
 * <p>{@link TransactionalMessagingPostgresqlModule} includes this module. Installing both yields the
 * same single set of bindings.
 */
@Module(includes = {InboxOutboxMigrationsModule.class, DbSchemasModule.class})
public abstract class InboxPostgresqlModule {

    /**
     * Provides the {@link PgInboxOutboxRepository}, applying the schema mapping for the
     * {@code inbox-outbox} instance when a {@link DbSchemas} binding exists.
     *
     * <p>Every binding and component that uses the repository resolves to this single scoped instance,
     * so they share one {@code nodeId} as claim identity.
     *
     * @param pool    the PostgreSQL connection pool
     * @param mapper  the PostgreSQL failure mapper
     * @param schemas the optional schema placement; absent means unqualified table names
     * @return the scoped PostgreSQL inbox/outbox repository
     */
    @Provides
    @Singleton
    static PgInboxOutboxRepository pgInboxOutboxRepository(
            Pool pool, PgDbExceptionMapper mapper, Optional<DbSchemas> schemas) {
        return new PgInboxOutboxRepository(pool, mapper, schemas.orElseGet(DbSchemas::empty));
    }

    /**
     * Provides the {@link InboxRepository} binding, delegating to the shared PostgreSQL
     * repository implementation.
     *
     * @param impl the PostgreSQL inbox/outbox repository
     * @return the {@link InboxRepository} to use throughout the application
     */
    @Provides
    @Singleton
    static InboxRepository inboxRepository(PgInboxOutboxRepository impl) {
        return impl;
    }

    /**
     * Provides the {@link InboxService} binding, delegating to the default implementation.
     *
     * @param impl the default inbox service
     * @return the {@link InboxService} to use throughout the application
     */
    @Provides
    @Singleton
    static InboxService inboxService(DefaultInboxService impl) {
        return impl;
    }
}
