// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.db.DbSchemas;
import dev.vertique.job.JobRepository;
import dev.vertique.job.control.CronControlStore;
import jakarta.inject.Singleton;
import java.util.Optional;

/**
 * Dagger module that binds the PostgreSQL store behind cron administration.
 *
 * <p>Include it next to {@code CronPersistenceModule} and {@code CronAdministrationModule} from
 * {@code dev.vertique:vertique-job-cron} when the application selects cron jobs for administration. The store is
 * derived from the same {@link PgJobRepository}, schema placement and node identity as the worker's
 * {@link JobRepository} from {@link JobPostgresqlModule}, and keeps its state on the {@code job_schedules} rows of the
 * {@code job} migration instance. On its own it supports pause and resume. Manual triggers also need
 * {@link CronTriggerPostgresqlModule}.
 */
@Module(includes = JobPostgresqlModule.class)
public abstract class CronControlPostgresqlModule {

    /**
     * Declares the optional manual-trigger support.
     *
     * @return the trigger bridge, if the component binds one
     */
    @BindsOptionalOf
    abstract CronTriggerBridge cronTriggerBridge();

    /**
     * Provides the PostgreSQL cron control store.
     *
     * @param executions the PostgreSQL job repository
     * @param raw        the undecorated repository behind the worker's binding
     * @param worker     the repository binding the cron scheduler uses
     * @param schemas    the optional schema placement shared with the job repository
     * @param trigger    the optional manual-trigger support
     * @return the store
     * @throws ConfigurationException if the worker's raw repository is not the PostgreSQL job repository
     */
    @Provides
    @Singleton
    static CronControlStore boundCronControlStore(
            PgJobRepository executions,
            @RawJobRepository JobRepository raw,
            JobRepository worker,
            Optional<DbSchemas> schemas,
            Optional<CronTriggerBridge> trigger) {
        if (raw != executions) {
            throw new ConfigurationException(
                    "Cron administration requires the job repository and the cron control store to share one"
                            + " PostgreSQL job repository");
        }
        return new PgCronControlStore(executions, worker, schemas.orElseGet(DbSchemas::empty), trigger.orElse(null));
    }

    /**
     * Creates a pause-only PostgreSQL cron control store.
     *
     * @param executions the PostgreSQL job repository
     * @param raw        the undecorated repository behind the worker's binding
     * @param worker     the repository binding the cron scheduler uses
     * @param schemas    the optional schema placement shared with the job repository
     * @return the store
     * @throws ConfigurationException if the worker's raw repository is not the PostgreSQL job repository
     */
    static CronControlStore cronControlStore(
            PgJobRepository executions,
            @RawJobRepository JobRepository raw,
            JobRepository worker,
            Optional<DbSchemas> schemas) {
        return boundCronControlStore(executions, raw, worker, schemas, Optional.empty());
    }
}
