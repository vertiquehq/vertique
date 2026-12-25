// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql.maintenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.inboxoutbox.InboxOutboxCleanupConfig;
import dev.vertique.inboxoutbox.InboxRepository;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.job.DefaultJobContext;
import dev.vertique.job.JobContext;
import dev.vertique.job.JobType;
import dev.vertique.job.LogEntry;
import dev.vertique.job.ProgressSnapshot;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The job-context overloads of {@link OutboxMaintenanceService}: cancellation before work, awaiting started
 * operations, progress as each operation settles, sparse non-sensitive job logs, and unchanged outcomes.
 */
@DisplayName("OutboxMaintenanceService with a job context")
class OutboxMaintenanceJobContextTest {

    private static final OutboxRelayConfig RELAY_CONFIG =
            OutboxRelayConfig.builder().build();
    private static final InboxOutboxCleanupConfig CLEANUP_CONFIG =
            InboxOutboxCleanupConfig.builder().build();

    private OutboxRepository outbox;
    private InboxRepository inbox;
    private OutboxMaintenanceService service;
    private DefaultJobContext context;

    @BeforeEach
    void setUp() {
        outbox = mock(OutboxRepository.class);
        inbox = mock(InboxRepository.class);
        service = new OutboxMaintenanceService(outbox, inbox, RELAY_CONFIG, CLEANUP_CONFIG);
        context = new DefaultJobContext("outbox-cleanup", UUID.randomUUID(), 0, JobType.CRON);
    }

    @Test
    @DisplayName("a cancelled execution runs no cleanup and fails with a cancellation")
    void cleanupCancelledBeforeWork() {
        context.setCancelled(true);

        Future<Void> result = service.cleanup(context);

        assertInstanceOf(CancellationException.class, result.cause());
        verifyNoInteractions(outbox, inbox);
        assertEquals(
                ProgressSnapshot.EMPTY.total(), context.progress().snapshot().total());
        assertTrue(context.progress().snapshot().status().contains("cancelled"));
        assertEquals(1, context.logger().entries().size());
    }

    @Test
    @DisplayName("a cancelled execution runs no stale lease recovery and fails with a cancellation")
    void recoveryCancelledBeforeWork() {
        context.setCancelled(true);

        Future<Void> result = service.recoverStaleLeases(context);

        assertInstanceOf(CancellationException.class, result.cause());
        verifyNoInteractions(outbox, inbox);
    }

    @Test
    @DisplayName("no context behaves as before: the public methods ignore cancellation state entirely")
    void withoutContext() {
        when(outbox.reclaimStale(any(Duration.class))).thenReturn(Future.succeededFuture());
        when(outbox.sweepExpired(anyInt())).thenReturn(Future.succeededFuture(0));
        stubCleanups(
                Future.succeededFuture(1),
                Future.succeededFuture(0),
                Future.succeededFuture(0),
                Future.succeededFuture(0));

        assertTrue(service.recoverStaleLeases().succeeded());
        assertTrue(service.cleanup().succeeded());
        assertTrue(service.cleanup(null).succeeded());
    }

    @Test
    void synchronousFailureStillWaitsForEveryCleanup() {
        Promise<Integer> first = Promise.promise();
        RuntimeException failure = new IllegalStateException("before returning a future");
        stubCleanups(first.future(), Future.succeededFuture(0), Future.succeededFuture(1), Future.succeededFuture(2));
        when(outbox.cleanupDeadLetter(anyInt(), anyInt())).thenThrow(failure);

        Future<Void> result = service.cleanup(context);
        assertFalse(result.isComplete());
        first.complete(3);
        assertInstanceOf(OutboxMaintenanceException.class, result.cause());
        assertSame(failure, result.cause().getCause());
        assertEquals(3, context.progress().snapshot().succeeded());
        assertEquals(1, context.progress().snapshot().failed());
    }

    @Test
    @DisplayName("progress counts each cleanup as it settles and the result waits for every started operation")
    void cleanupReportsProgressAsOperationsSettleAndAwaitsAll() {
        Promise<Integer> published = Promise.promise();
        Promise<Integer> deadLetter = Promise.promise();
        Promise<Integer> discarded = Promise.promise();
        Promise<Integer> inboxRows = Promise.promise();
        stubCleanups(published.future(), deadLetter.future(), discarded.future(), inboxRows.future());

        Future<Void> result = service.cleanup(context);

        assertEquals(4, context.progress().snapshot().total());
        assertEquals(0, context.progress().snapshot().succeeded());

        published.complete(3);
        assertEquals(1, context.progress().snapshot().succeeded());
        assertEquals("Cleanup: 1 of 4 settled", context.progress().snapshot().status());

        // cancellation after the operations started does not stop them: the result still waits for all four
        context.setCancelled(true);
        deadLetter.fail(new RuntimeException("sensitive detail"));
        discarded.complete(0);
        assertFalse(result.isComplete());
        assertEquals(2, context.progress().snapshot().succeeded());
        assertEquals(1, context.progress().snapshot().failed());

        inboxRows.complete(2);
        assertTrue(result.failed());
        OutboxMaintenanceException failure = assertInstanceOf(OutboxMaintenanceException.class, result.cause());
        assertEquals("outbox cleanup failed for [deadLetter] (1 of 4): sensitive detail", failure.getMessage());
        ProgressSnapshot done = context.progress().snapshot();
        assertEquals(4, done.total());
        assertEquals(3, done.succeeded());
        assertEquals(1, done.failed());
        assertEquals("Cleanup: 4 of 4 settled", done.status());
    }

    @Test
    @DisplayName("the job log gets one summary line and never carries a failure message or a row identity")
    void cleanupLogIsSparseAndNonSensitive() {
        stubCleanups(
                Future.succeededFuture(3),
                Future.failedFuture(new IllegalStateException("secret-tenant-id")),
                Future.succeededFuture(0),
                Future.succeededFuture(2));

        Future<Void> result = service.cleanup(context);

        assertTrue(result.failed());
        List<LogEntry> entries = context.logger().entries();
        assertEquals(1, entries.size());
        String message = entries.getFirst().message();
        assertTrue(message.contains("deadLetter"), message);
        assertTrue(message.contains("removed 5 rows"), message);
        assertTrue(message.contains("IllegalStateException"), message);
        assertFalse(message.contains("secret-tenant-id"), message);
    }

    @Test
    @DisplayName("a successful cleanup logs a single line with the total")
    void cleanupSuccessLog() {
        stubCleanups(
                Future.succeededFuture(1),
                Future.succeededFuture(2),
                Future.succeededFuture(3),
                Future.succeededFuture(4));

        assertTrue(service.cleanup(context).succeeded());

        List<LogEntry> entries = context.logger().entries();
        assertEquals(1, entries.size());
        assertEquals(
                "Outbox cleanup finished, removed 10 rows", entries.getFirst().message());
        assertEquals(4, context.progress().snapshot().succeeded());
    }

    @Test
    @DisplayName("stale lease recovery reports one operation and keeps the repository's cause")
    void recoveryProgressAndFailure() {
        RuntimeException boom = new RuntimeException("db down");
        Promise<Void> reclaim = Promise.promise();
        when(outbox.reclaimStale(any(Duration.class))).thenReturn(reclaim.future());
        when(outbox.sweepExpired(anyInt())).thenReturn(Future.succeededFuture(0));

        Future<Void> result = service.recoverStaleLeases(context);

        assertEquals(1, context.progress().snapshot().total());
        assertFalse(result.isComplete());
        reclaim.fail(boom);

        assertSame(boom, result.cause());
        assertEquals(1, context.progress().snapshot().failed());
        List<LogEntry> entries = context.logger().entries();
        assertEquals(1, entries.size());
        assertFalse(entries.getFirst().message().contains("db down"));
    }

    @Test
    @DisplayName("stale lease recovery that succeeds counts one succeeded operation")
    void recoverySuccess() {
        when(outbox.reclaimStale(any(Duration.class))).thenReturn(Future.succeededFuture());
        when(outbox.sweepExpired(anyInt())).thenReturn(Future.succeededFuture(0));

        assertTrue(service.recoverStaleLeases(context).succeeded());

        assertEquals(1, context.progress().snapshot().succeeded());
        assertEquals(
                "Outbox stale lease recovery finished",
                context.logger().entries().getFirst().message());
    }

    @Test
    @DisplayName("a context that throws while reporting never changes the maintenance outcome")
    void reportingFailureIsContained() {
        JobContext broken = mock(JobContext.class);
        when(broken.isCancelled()).thenReturn(false);
        when(broken.progress()).thenThrow(new IllegalStateException("reporter gone"));
        stubCleanups(
                Future.succeededFuture(1),
                Future.succeededFuture(1),
                Future.succeededFuture(1),
                Future.succeededFuture(1));

        assertTrue(service.cleanup(broken).succeeded());
    }

    private void stubCleanups(
            Future<Integer> published,
            Future<Integer> deadLetter,
            Future<Integer> discarded,
            Future<Integer> inboxRows) {
        when(outbox.cleanupPublished(anyInt(), anyInt())).thenReturn(published);
        when(outbox.cleanupDeadLetter(anyInt(), anyInt())).thenReturn(deadLetter);
        when(outbox.cleanupDiscarded(anyInt(), anyInt())).thenReturn(discarded);
        when(inbox.cleanup(anyInt(), anyInt())).thenReturn(inboxRows);
    }
}
