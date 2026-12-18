// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dagger.Module;
import dagger.Provides;
import dagger.multibindings.Multibinds;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.DbSchemasModule;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.job.JobExecutionStateTransitionListener;
import dev.vertique.job.dagger.JobModule;
import dev.vertique.job.operations.JobOperations;
import dev.vertique.job.operations.JobRetryTarget;
import dev.vertique.job.query.JobExecutionQueryService;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Pool;
import jakarta.inject.Singleton;
import java.util.Optional;
import java.util.Set;

/**
 * Opt-in Dagger module that binds {@link JobExecutionQueryService} and {@link JobOperations} to
 * their PostgreSQL implementations.
 *
 * <p>Install it alongside {@link JobPostgresqlModule}. It needs the same {@link Pool} and
 * {@link PgDbExceptionMapper}, uses the same schema placement, and needs a {@link Vertx} binding for
 * the cancel signal. It starts no worker, timer or pool, and it changes none of the worker bindings.
 * Authorizing callers is the host application's job.
 *
 * <p>No execution can be retried by default. Contribute each handler and queue pair that is safe to
 * run again:
 *
 * <pre>{@code
 * @Provides
 * @IntoSet
 * static JobRetryTarget mailRetries() {
 *     return new JobRetryTarget("job.delayed.mail", "mail");
 * }
 * }</pre>
 */
@Module(includes = {JobModule.class, JobMigrationsModule.class, DbSchemasModule.class})
public abstract class JobOperationsPostgresqlModule {

    /**
     * Declares the replay-safe targets the application contributes; empty without contributions.
     *
     * @return the contributed handler and queue pairs
     */
    @Multibinds
    abstract Set<JobRetryTarget> jobRetryTargets();

    /**
     * Provides the PostgreSQL execution query service.
     *
     * @param pool    the PostgreSQL connection pool
     * @param mapper  the PostgreSQL failure mapper
     * @param schemas the optional schema placement; absent means unqualified table names
     * @param targets the replay-safe targets, used for the advertised retry eligibility
     * @return the query service
     */
    @Provides
    @Singleton
    static JobExecutionQueryService jobExecutionQueryService(
            Pool pool, PgDbExceptionMapper mapper, Optional<DbSchemas> schemas, Set<JobRetryTarget> targets) {
        return new PgJobExecutionQueryService(pool, mapper, schemas.orElseGet(DbSchemas::empty), targets);
    }

    /**
     * Provides the PostgreSQL command service.
     *
     * @param pool      the PostgreSQL connection pool
     * @param mapper    the PostgreSQL failure mapper
     * @param schemas   the optional schema placement; absent means unqualified table names
     * @param targets   the replay-safe targets, used for retry admission
     * @param listeners the state-transition observers notified after a committed cancellation
     * @param vertx     the Vert.x instance whose event bus carries the cancel signal
     * @param holder    the optional source of the command caller
     * @return the command service
     */
    @Provides
    @Singleton
    static JobOperations jobOperations(
            Pool pool,
            PgDbExceptionMapper mapper,
            Optional<DbSchemas> schemas,
            Set<JobRetryTarget> targets,
            Set<JobExecutionStateTransitionListener> listeners,
            Vertx vertx,
            Optional<ContextHolder> holder) {
        return new PgJobOperations(
                pool, mapper, schemas.orElseGet(DbSchemas::empty), targets, listeners, vertx, holder.orElse(null));
    }
}
