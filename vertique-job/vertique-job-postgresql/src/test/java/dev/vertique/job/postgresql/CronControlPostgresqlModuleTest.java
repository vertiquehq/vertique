// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.job.JobRepository;
import dev.vertique.job.control.CronControlStore;
import io.vertx.sqlclient.Pool;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Tests that {@link CronControlPostgresqlModule} binds the store only over the worker's own PostgreSQL repository. */
@DisplayName("Cron control PostgreSQL wiring")
class CronControlPostgresqlModuleTest {

    private final PgJobRepository executions =
            new PgJobRepository(mock(Pool.class), new PgDbExceptionMapper(), DbSchemas.empty(), "test-node");

    @Test
    @DisplayName("the store is bound to the worker's decorated repository and node identity")
    void boundToWorker() {
        JobRepository worker = new NotifyingJobRepository(executions, Set.of());

        CronControlStore store =
                CronControlPostgresqlModule.cronControlStore(executions, executions, worker, Optional.empty());

        assertTrue(store.isBoundTo(worker, "test-node"));
        assertFalse(store.isBoundTo(executions, "test-node"));
    }

    @Test
    @DisplayName("a worker backed by another repository is rejected")
    void foreignRawRepository() {
        JobRepository foreign = mock(JobRepository.class);

        assertThrows(
                ConfigurationException.class,
                () -> CronControlPostgresqlModule.cronControlStore(executions, foreign, foreign, Optional.empty()));
    }
}
