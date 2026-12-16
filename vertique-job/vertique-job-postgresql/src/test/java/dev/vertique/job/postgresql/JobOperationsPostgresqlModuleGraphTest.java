// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.job.JobRepository;
import dev.vertique.job.operations.JobOperations;
import dev.vertique.job.operations.JobRetryTarget;
import dev.vertique.job.query.JobExecutionQueryService;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Pool;
import jakarta.inject.Singleton;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Dagger graph tests for {@link JobOperationsPostgresqlModule}: both services resolve as singletons
 * beside {@link JobPostgresqlModule}, and the retry-target multibinding is empty until the
 * application contributes to it.
 */
class JobOperationsPostgresqlModuleGraphTest {

    @Test
    @DisplayName("query and command services resolve to the PostgreSQL implementations, once per component")
    void bindsSingletonServices() {
        DefaultComponent component = DaggerJobOperationsPostgresqlModuleGraphTest_DefaultComponent.create();

        assertInstanceOf(PgJobExecutionQueryService.class, component.queries());
        assertInstanceOf(PgJobOperations.class, component.operations());
        assertSame(component.queries(), component.queries());
        assertSame(component.operations(), component.operations());
    }

    @Test
    @DisplayName("the worker repository binding is unchanged by the operations module")
    void keepsWorkerBinding() {
        DefaultComponent component = DaggerJobOperationsPostgresqlModuleGraphTest_DefaultComponent.create();

        assertInstanceOf(NotifyingJobRepository.class, component.jobRepository());
    }

    @Test
    @DisplayName("no retry target exists unless the application contributes one")
    void targetsDefaultEmpty() {
        DefaultComponent component = DaggerJobOperationsPostgresqlModuleGraphTest_DefaultComponent.create();

        assertTrue(component.targets().isEmpty());
    }

    @Test
    @DisplayName("an application contribution appears in the retry-target set")
    void targetsAcceptContributions() {
        ContributingComponent component = DaggerJobOperationsPostgresqlModuleGraphTest_ContributingComponent.create();

        assertTrue(component.targets().contains(new JobRetryTarget("job.delayed.mail", "mail")));
    }

    // --- Components ---

    @Singleton
    @Component(modules = {JobPostgresqlModule.class, JobOperationsPostgresqlModule.class, StubsModule.class})
    interface DefaultComponent {
        JobExecutionQueryService queries();

        JobOperations operations();

        JobRepository jobRepository();

        Set<JobRetryTarget> targets();
    }

    @Singleton
    @Component(
            modules = {
                JobPostgresqlModule.class,
                JobOperationsPostgresqlModule.class,
                StubsModule.class,
                TargetModule.class
            })
    interface ContributingComponent {
        Set<JobRetryTarget> targets();
    }

    @Module
    static final class StubsModule {

        @Provides
        @Singleton
        static Pool pool() {
            return mock(Pool.class);
        }

        @Provides
        @Singleton
        static PgDbExceptionMapper pgDbExceptionMapper() {
            return mock(PgDbExceptionMapper.class);
        }

        @Provides
        @Singleton
        static Vertx vertx() {
            return mock(Vertx.class);
        }
    }

    @Module
    static final class TargetModule {

        @Provides
        @IntoSet
        static JobRetryTarget mailTarget() {
            return new JobRetryTarget("job.delayed.mail", "mail");
        }
    }
}
