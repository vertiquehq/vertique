// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql.maintenance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.context.ContextValues;
import dev.vertique.inboxoutbox.InboxOutboxCleanupConfig;
import dev.vertique.inboxoutbox.InboxRepository;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.job.DefaultJobContext;
import dev.vertique.job.JobType;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The cron entry points hand the dispatch's job context to the service once, and run unchanged without one. */
@DisplayName("OutboxMaintenanceCron job context capture")
class OutboxMaintenanceCronContextTest {

    private Vertx vertx;
    private OutboxRepository outbox;
    private InboxRepository inbox;
    private OutboxMaintenanceCron cron;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        outbox = mock(OutboxRepository.class);
        inbox = mock(InboxRepository.class);
        OutboxMaintenanceService service = new OutboxMaintenanceService(
                outbox,
                inbox,
                OutboxRelayConfig.builder().build(),
                InboxOutboxCleanupConfig.builder().build());
        cron = new OutboxMaintenanceCron(() -> service);
    }

    @AfterEach
    void tearDown() {
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @Test
    @DisplayName("the installed context drives cancellation and progress of the stale lease recovery")
    void recoveryUsesInstalledContext() {
        DefaultJobContext cancelled =
                new DefaultJobContext("outbox-stale-lease-recovery", UUID.randomUUID(), 0, JobType.CRON);
        cancelled.setCancelled(true);

        Future<Void> result = inContext(cancelled, cron::recoverStaleLeases);

        assertTrue(result.failed());
        verify(outbox, never()).reclaimStale(any());
        verify(outbox, never()).sweepExpired(anyInt());
    }

    @Test
    @DisplayName("the installed context receives the cleanup's progress")
    void cleanupUsesInstalledContext() {
        DefaultJobContext context = new DefaultJobContext("outbox-cleanup", UUID.randomUUID(), 0, JobType.CRON);
        when(outbox.cleanupPublished(anyInt(), anyInt())).thenReturn(Future.succeededFuture(0));
        when(outbox.cleanupDeadLetter(anyInt(), anyInt())).thenReturn(Future.succeededFuture(0));
        when(outbox.cleanupDiscarded(anyInt(), anyInt())).thenReturn(Future.succeededFuture(0));
        when(inbox.cleanup(anyInt(), anyInt())).thenReturn(Future.succeededFuture(0));

        Future<Void> result = inContext(context, cron::cleanup);

        assertTrue(result.succeeded());
        assertEquals(4, context.progress().snapshot().total());
        assertEquals(4, context.progress().snapshot().succeeded());
    }

    @Test
    @DisplayName("without an installed context the operations run as a direct call")
    void noContext() {
        when(outbox.reclaimStale(any(Duration.class))).thenReturn(Future.succeededFuture());
        when(outbox.sweepExpired(anyInt())).thenReturn(Future.succeededFuture(0));

        assertTrue(cron.recoverStaleLeases().succeeded());
        verify(outbox).reclaimStale(any(Duration.class));
    }

    private <T> Future<T> inContext(DefaultJobContext context, java.util.function.Supplier<Future<T>> call) {
        ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        java.util.concurrent.CompletableFuture<Future<T>> out = new java.util.concurrent.CompletableFuture<>();
        duplicate.runOnContext(v -> {
            try (var scope = ContextValues.bind(dev.vertique.job.JobContext.class, context)) {
                out.complete(call.get());
            } catch (RuntimeException e) {
                out.completeExceptionally(e);
            }
        });
        return out.join();
    }
}
