// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql.maintenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.job.DefaultJobContext;
import dev.vertique.job.JobContext;
import dev.vertique.job.JobType;
import dev.vertique.job.postgresql.PgJobRepository;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests the batching of {@link JobRetentionService}: it deletes batch after batch until one comes
 * back short, stops at the per-run cap, and reports a failed batch.
 */
@DisplayName("JobRetentionService")
class JobRetentionServiceTest {

    private final PgJobRepository repository = mock(PgJobRepository.class);

    private JobRetentionService service(int batchSize) {
        return new JobRetentionService(
                repository,
                JobRetentionConfig.builder()
                        .retentionSeconds(3_600)
                        .batchSize(batchSize)
                        .build());
    }

    @Test
    @DisplayName("passes the retention age and batch size to the repository")
    void passesConfiguration() {
        when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(Future.succeededFuture(0));

        assertTrue(service(250).purgeFinishedExecutions().succeeded());

        verify(repository).purgeTerminalExecutions(Duration.ofHours(1), 250);
    }

    @Test
    @DisplayName("stops after the first batch that comes back short")
    void stopsAtAShortBatch() {
        when(repository.purgeTerminalExecutions(any(), anyInt()))
                .thenReturn(Future.succeededFuture(100), Future.succeededFuture(100), Future.succeededFuture(37));

        assertTrue(service(100).purgeFinishedExecutions().succeeded());

        verify(repository, times(3)).purgeTerminalExecutions(any(), anyInt());
    }

    @Test
    @DisplayName("an empty first batch is one call")
    void emptyFirstBatch() {
        when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(Future.succeededFuture(0));

        assertTrue(service(100).purgeFinishedExecutions().succeeded());

        verify(repository, times(1)).purgeTerminalExecutions(any(), anyInt());
    }

    @Test
    @DisplayName("stops at the per-run cap even when every batch is full")
    void stopsAtTheRunCap() {
        when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(Future.succeededFuture(100));

        assertTrue(service(100).purgeFinishedExecutions().succeeded());

        verify(repository, times(JobRetentionService.MAX_BATCHES_PER_RUN)).purgeTerminalExecutions(any(), anyInt());
    }

    @Test
    @DisplayName("a failed batch fails the run with the repository's cause and runs no further batch")
    void failedBatchFailsTheRun() {
        IllegalStateException cause = new IllegalStateException("pool closed");
        when(repository.purgeTerminalExecutions(any(), anyInt()))
                .thenReturn(Future.succeededFuture(100), Future.failedFuture(cause));

        Future<Void> result = service(100).purgeFinishedExecutions();

        assertTrue(result.failed());
        assertSame(cause, result.cause());
        verify(repository, times(2)).purgeTerminalExecutions(any(), anyInt());
    }

    @Test
    @DisplayName("a repository that throws synchronously fails the run instead of throwing")
    void synchronousThrowFailsTheRun() {
        IllegalStateException cause = new IllegalStateException("not connected");
        when(repository.purgeTerminalExecutions(any(), anyInt())).thenThrow(cause);

        Future<Void> result = service(100).purgeFinishedExecutions();

        assertTrue(result.failed());
        assertEquals("not connected", result.cause().getMessage());
    }

    @Test
    @DisplayName("a null batch count is an empty batch")
    void nullCountIsAnEmptyBatch() {
        when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(Future.succeededFuture(null));

        assertTrue(service(100).purgeFinishedExecutions().succeeded());

        verify(repository, times(1)).purgeTerminalExecutions(any(), anyInt());
    }

    @Nested
    @DisplayName("inside a cron execution")
    class InsideAnExecution {

        private final JobContext job =
                new DefaultJobContext("job-execution-retention", UUID.randomUUID(), 0, JobType.CRON);

        @Test
        @DisplayName("a run cancelled before it starts deletes nothing and ends successfully")
        void cancelledBeforeTheFirstBatch() {
            job.setCancelled(true);

            Future<Void> result = service(100).purgeFinishedExecutions(job);

            assertTrue(result.succeeded());
            verifyNoInteractions(repository);
            assertEquals(0, job.progress().snapshot().succeeded());
            assertEquals(1, job.logger().entries().size());
            assertTrue(job.logger().entries().get(0).message().contains("stopped on cancellation"));
        }

        @Test
        @DisplayName("cancellation between batches stops before the next batch")
        void cancelledBetweenBatches() {
            when(repository.purgeTerminalExecutions(any(), anyInt())).thenAnswer(invocation -> {
                job.setCancelled(true);
                return Future.succeededFuture(100);
            });

            Future<Void> result = service(100).purgeFinishedExecutions(job);

            assertTrue(result.succeeded());
            verify(repository, times(1)).purgeTerminalExecutions(any(), anyInt());
            assertEquals(100, job.progress().snapshot().succeeded());
            assertTrue(job.progress().snapshot().status().contains("stopped on cancellation"));
        }

        @Test
        @DisplayName("cancellation during a batch waits for it, counts it, and runs no further batch")
        void cancelledWhileABatchIsInFlight() {
            Promise<Integer> inFlight = Promise.promise();
            when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(inFlight.future());

            Future<Void> result = service(100).purgeFinishedExecutions(job);
            job.setCancelled(true);

            assertFalse(result.isComplete(), "the run must wait for the batch that is running");
            inFlight.complete(100);
            assertTrue(result.succeeded());
            verify(repository, times(1)).purgeTerminalExecutions(any(), anyInt());
            assertEquals(100, job.progress().snapshot().succeeded());
        }

        @Test
        @DisplayName("a batch that fails after cancellation was requested still fails the run")
        void failureWinsOverCancellation() {
            IllegalStateException cause = new IllegalStateException("pool closed");
            Promise<Integer> inFlight = Promise.promise();
            when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(inFlight.future());

            Future<Void> result = service(100).purgeFinishedExecutions(job);
            job.setCancelled(true);
            inFlight.fail(cause);

            assertTrue(result.failed());
            assertSame(cause, result.cause());
        }

        @Test
        @DisplayName("every batch adds its count to the progress and names itself in the status")
        void reportsProgressPerBatch() {
            when(repository.purgeTerminalExecutions(any(), anyInt()))
                    .thenReturn(Future.succeededFuture(100), Future.succeededFuture(100), Future.succeededFuture(37));

            assertTrue(service(100).purgeFinishedExecutions(job).succeeded());

            assertEquals(237, job.progress().snapshot().succeeded());
            assertEquals(0, job.progress().snapshot().failed());
            assertTrue(job.progress().snapshot().status().startsWith("Batch 3 removed 37"));
        }

        @Test
        @DisplayName("progress made before a failed batch is kept and the failure writes no job log line")
        void keepsProgressOfEarlierBatches() {
            when(repository.purgeTerminalExecutions(any(), anyInt()))
                    .thenReturn(Future.succeededFuture(100), Future.failedFuture(new IllegalStateException("x")));

            assertTrue(service(100).purgeFinishedExecutions(job).failed());

            assertEquals(100, job.progress().snapshot().succeeded());
            assertTrue(job.logger().entries().isEmpty());
        }

        @Test
        @DisplayName("a run writes one job log line however many batches it takes, and none when it removed nothing")
        void logsOnceAtTheEnd() {
            when(repository.purgeTerminalExecutions(any(), anyInt()))
                    .thenReturn(Future.succeededFuture(100), Future.succeededFuture(100), Future.succeededFuture(37));

            assertTrue(service(100).purgeFinishedExecutions(job).succeeded());

            assertEquals(1, job.logger().entries().size());
            assertEquals(
                    "Removed 237 finished executions in 3 batches",
                    job.logger().entries().get(0).message());

            JobContext empty = new DefaultJobContext("job-execution-retention", UUID.randomUUID(), 0, JobType.CRON);
            when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(Future.succeededFuture(0));

            assertTrue(service(100).purgeFinishedExecutions(empty).succeeded());

            assertTrue(empty.logger().entries().isEmpty());
        }

        @Test
        @DisplayName("a run that reaches the cap says the next run continues")
        void capIsLogged() {
            when(repository.purgeTerminalExecutions(any(), anyInt())).thenReturn(Future.succeededFuture(100));

            assertTrue(service(100).purgeFinishedExecutions(job).succeeded());

            assertEquals(
                    JobRetentionService.MAX_BATCHES_PER_RUN,
                    job.progress().snapshot().succeeded() / 100);
            assertTrue(job.logger().entries().get(0).message().endsWith("(run cap reached; the next run continues)"));
        }
    }
}
