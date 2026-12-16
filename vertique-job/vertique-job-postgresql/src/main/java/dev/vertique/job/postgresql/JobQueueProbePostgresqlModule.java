// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dagger.Module;
import dagger.Provides;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.DbSchemasModule;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.job.JobQueueProbe;
import io.vertx.sqlclient.Pool;
import jakarta.inject.Singleton;
import java.util.Optional;

/**
 * Dagger module that binds {@link JobQueueProbe} to {@link PgJobQueueProbe}.
 *
 * <p>Install it only in an application that reads the due delayed work, for example for monitoring. It is not part
 * of {@link JobPostgresqlModule}, and it contributes no migration: the job schema comes from that module. The probe
 * reads the table in the schema mapped for the {@code job} instance when a {@link DbSchemas} binding exists.
 */
@Module(includes = DbSchemasModule.class)
public abstract class JobQueueProbePostgresqlModule {

    /**
     * Provides the PostgreSQL queue probe.
     *
     * @param pool    the PostgreSQL connection pool
     * @param mapper  the PostgreSQL failure mapper
     * @param schemas the optional schema placement; absent means unqualified table names
     * @return the queue probe
     */
    @Provides
    @Singleton
    static JobQueueProbe jobQueueProbe(Pool pool, PgDbExceptionMapper mapper, Optional<DbSchemas> schemas) {
        return new PgJobQueueProbe(pool, mapper, schemas.orElseGet(DbSchemas::empty));
    }
}
