// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql.maintenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.context.ContextValues;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.job.DefaultJobContext;
import dev.vertique.job.JobContext;
import dev.vertique.job.JobType;
import dev.vertique.job.postgresql.PgJobRepository;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests that {@link JobMaintenanceCron} hands the execution's {@link JobContext}, bound by the dispatch scope, to
 * the retention run, and that a call outside any execution behaves as before.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 10, unit = TimeUnit.SECONDS)
@DisplayName("JobMaintenanceCron")
class JobMaintenanceCronTest {

    private final PgJobRepository repository = mock(PgJobRepository.class);

    private final JobMaintenanceCron cron = new JobMaintenanceCron(() -> new JobRetentionService(
            repository,
            JobRetentionConfig.builder().retentionSeconds(3_600).batchSize(100).build()));

    private static JobContext execution() {
        return new DefaultJobContext("job-execution-retention", UUID.randomUUID(), 0, JobType.CRON);
    }

    /** Runs {@code body} on a duplicated context, where a context value can be bound as the dispatch scope does. */
    private static void onDuplicatedContext(Vertx vertx, Runnable body) {
        ((ContextInternal) vertx.getOrCreateContext()).duplicate().runOnContext(ignored -> body.run());
    }

    @Test
    @DisplayName("a cancelled execution runs no batch")
    void cancelledExecutionRunsNoBatch(Vertx vertx, VertxTestContext ctx) {
        JobContext job = execution();
        job.setCancelled(true);

        onDuplicatedContext(vertx, () -> {
            try (ContextHolder.Scope bound = ContextValues.bind(JobContext.class, job)) {
                cron.purgeFinishedExecutions().onComplete(ctx.succeeding(v -> {
                    ctx.verify(() -> {
                        verifyNoInteractions(repository);
                        assertEquals(1, job.logger().entries().size());
                    });
                    ctx.completeNow();
                }));
            }
        });
    }

    @Test
    @DisplayName("the context is read once: batches after the scope ended still report to the execution")
    void contextIsCapturedOnce(Vertx vertx, VertxTestContext ctx) {
        JobContext job = execution();
        AtomicReference<ContextHolder.Scope> bound = new AtomicReference<>();
        when(repository.purgeTerminalExecutions(any(), anyInt()))
                .thenAnswer(invocation -> {
                    bound.get().close();
                    return Future.succeededFuture(100);
                })
                .thenReturn(Future.succeededFuture(37));

        onDuplicatedContext(vertx, () -> {
            bound.set(ContextValues.bind(JobContext.class, job));
            cron.purgeFinishedExecutions().onComplete(ctx.succeeding(v -> {
                ctx.verify(() -> {
                    verify(repository, times(2)).purgeTerminalExecutions(any(), anyInt());
                    assertEquals(137, job.progress().snapshot().succeeded());
                });
                ctx.completeNow();
            }));
        });
    }

    @Test
    @DisplayName("outside an execution the run is unchanged")
    void withoutAContextTheRunIsUnchanged() {
        when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(Future.succeededFuture(3));

        assertTrue(cron.purgeFinishedExecutions().succeeded());

        verify(repository, times(1)).purgeTerminalExecutions(any(), anyInt());
    }
}
