// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static dev.vertique.job.cron.CronDispatchFixture.definition;
import static dev.vertique.job.cron.CronDispatchFixture.warningsDuring;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.core.eventbus.Result;
import dev.vertique.job.JobState;
import dev.vertique.job.ProgressSnapshot;
import dev.vertique.job.cron.CronDispatchFixture.Execution;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Verifies what a cron execution's timeout and terminal completion do as seen by the handler, the repositories and the
 * log: cooperative cancellation, the recorded state and progress, retained single-instance ownership, and the repeated
 * warning for work that has not ended. Uses only the global timeout; per-job overrides are covered by
 * {@link CronJobExecutionTimeoutOverrideTest}.
 */
@DisplayName("Cron execution timeout and completion")
@ExtendWith(VertxExtension.class)
class CronExecutionTimeoutTest {

    private static final long TIMEOUT_MS = 7_000L;
    private static final long STUCK_WARNING_INTERVAL_MS = 60_000L;
    private static final String JOB = "stuck-proof-job";

    @Nested
    @DisplayName("when the handler has not replied by the timeout")
    class Timeout {

        @Test
        @DisplayName("sets the cancellation flag on the JobContext the handler holds")
        void cancelsHeldContext(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.EVERY_INSTANCE));
            assertFalse(execution.context().isCancelled());

            fixture.fire(TIMEOUT_MS);

            assertTrue(execution.context().isCancelled());
        }

        @Test
        @DisplayName("sets the cancellation flag for a SINGLE_INSTANCE execution too")
        void cancelsHeldSingleInstanceContext(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.SINGLE_INSTANCE));
            assertFalse(execution.context().isCancelled());

            fixture.fire(TIMEOUT_MS);

            assertTrue(execution.context().isCancelled());
        }

        @Test
        @DisplayName("records ABANDONED with the last reported progress, once, and never CANCELLED")
        void recordsAbandonedWithFinalProgress(Vertx vertx) throws Exception {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.EVERY_INSTANCE));
            execution.context().progress().setTotal(10);
            execution.context().progress().incrementSucceeded(4);
            execution.context().progress().incrementFailed();
            execution.context().progress().setStatus("batch 5");

            fixture.fire(TIMEOUT_MS);
            execution.context().progress().incrementSucceeded(5);
            fixture.reply(execution, Result.success(null));

            verify(fixture.repository)
                    .completeExecution(
                            eq(execution.id()),
                            eq(JobState.ABANDONED),
                            any(),
                            any(),
                            eq(new ProgressSnapshot(10, 4, 1, "batch 5")));
            verify(fixture.repository, never()).completeExecution(any(), eq(JobState.CANCELLED), any(), any(), any());
            verify(fixture.repository, times(1)).completeExecution(any(), any(), any(), any(), any());
        }
    }

    @Nested
    @DisplayName("SINGLE_INSTANCE work that outlives its timeout")
    class Stuck {

        @Test
        @DisplayName("keeps its ownership until the work actually ends")
        void keepsExclusionUntilWorkEnds(Vertx vertx) throws Exception {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.SINGLE_INSTANCE));

            fixture.fire(TIMEOUT_MS);

            verify(fixture.cronRepository, never()).release(JOB, execution.id());
            Future<Void> work = fixture.dispatcher.unsettledWork(JOB);
            assertNotNull(work);
            assertFalse(work.isComplete());

            fixture.reply(execution, Result.success(null));

            verify(fixture.cronRepository).release(JOB, execution.id());
            assertNull(fixture.dispatcher.unsettledWork(JOB));
        }

        @Test
        @DisplayName("is warned about again on every 60 s interval while it has not ended, and not afterwards")
        void warnsRepeatedlyWhileStuck(Vertx vertx) throws Exception {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.SINGLE_INSTANCE));
            fixture.fire(TIMEOUT_MS);

            for (int interval = 1; interval <= 3; interval++) {
                List<String> warnings = warningsDuring(() -> fixture.fire(STUCK_WARNING_INTERVAL_MS));
                assertTrue(
                        warnings.stream().anyMatch(message -> message.contains(JOB)),
                        "expected a warning naming the job on interval " + interval + ", got " + warnings);
            }

            fixture.reply(execution, Result.success(null));

            List<String> afterEnd = warningsDuring(() -> fixture.fire(STUCK_WARNING_INTERVAL_MS));
            assertFalse(
                    afterEnd.stream().anyMatch(message -> message.contains(JOB)),
                    "no warning may follow the end of the work, got " + afterEnd);
        }

        @Test
        void shutdownWhilePersistingTimeoutPreventsALateAlert(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            fixture.dispatch(definition(JOB, ExecutionMode.SINGLE_INSTANCE));
            when(fixture.repository.completeExecution(any(), any(), any(), any(), any()))
                    .thenAnswer(call -> {
                        fixture.dispatcher.shutdown();
                        return Future.succeededFuture();
                    });
            fixture.fire(TIMEOUT_MS);
            assertFalse(fixture.isArmed(STUCK_WARNING_INTERVAL_MS));
        }

        @Test
        void confirmedLossEndsTheAlert(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            AtomicReference<Runnable> loss = new AtomicReference<>();
            fixture.dispatcher.trackOwnersWith((job, id, due, missing) -> {
                loss.set(missing);
                return () -> {};
            });
            fixture.dispatch(definition(JOB, ExecutionMode.SINGLE_INSTANCE));
            fixture.fire(TIMEOUT_MS);
            assertTrue(fixture.isArmed(STUCK_WARNING_INTERVAL_MS));
            loss.get().run();
            assertFalse(fixture.isArmed(STUCK_WARNING_INTERVAL_MS));
        }

        @Test
        @DisplayName("is not killed, released or completed again however many intervals pass")
        void noAutoKill(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.SINGLE_INSTANCE));
            fixture.fire(TIMEOUT_MS);

            for (int interval = 0; interval < 10; interval++) {
                fixture.fire(STUCK_WARNING_INTERVAL_MS);
            }

            verify(fixture.cronRepository, never()).release(JOB, execution.id());
            verify(fixture.cronRepository, never()).revoke(JOB, execution.id());
            verify(fixture.repository, times(1)).completeExecution(any(), any(), any(), any(), any());
            Future<Void> work = fixture.dispatcher.unsettledWork(JOB);
            assertNotNull(work);
            assertFalse(work.isComplete());
        }
    }

    @Nested
    @DisplayName("with the timeout disabled")
    class Disabled {

        @Test
        @DisplayName("an execution that reports no progress is neither cancelled nor abandoned")
        void noStallWatchdog(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, 0L, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.EVERY_INSTANCE));

            fixture.fire(TIMEOUT_MS);
            fixture.fire(STUCK_WARNING_INTERVAL_MS);

            assertFalse(fixture.isArmed(TIMEOUT_MS));
            assertFalse(execution.context().isCancelled());
            verify(fixture.repository, never()).completeExecution(any(), any(), any(), any(), any());
        }
    }

    @Nested
    @DisplayName("terminal completion")
    class TerminalProgress {

        @Test
        @DisplayName("SUCCEEDED persists the latest progress with periodic flushing disabled")
        void successPersistsProgress(Vertx vertx) throws Exception {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.EVERY_INSTANCE));
            execution.context().progress().setTotal(8);
            execution.context().progress().incrementSucceeded(8);
            execution.context().progress().setStatus("done");

            fixture.reply(execution, Result.success(null));

            verify(fixture.repository)
                    .completeExecution(
                            execution.id(), JobState.SUCCEEDED, null, null, new ProgressSnapshot(8, 8, 0, "done"));
        }

        @Test
        @DisplayName("FAILED persists the latest progress with periodic flushing disabled")
        void failurePersistsProgress(Vertx vertx) throws Exception {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.EVERY_INSTANCE));
            execution.context().progress().setTotal(8);
            execution.context().progress().incrementSucceeded(3);
            execution.context().progress().incrementFailed(2);

            fixture.reply(execution, Result.failure(new IllegalArgumentException("boom")));

            verify(fixture.repository)
                    .completeExecution(
                            execution.id(),
                            JobState.FAILED,
                            "boom",
                            IllegalArgumentException.class.getName(),
                            new ProgressSnapshot(8, 3, 2, null));
        }

        @Test
        @DisplayName("persists progress reported after the last periodic flush")
        void progressAfterLastFlush(Vertx vertx) throws Exception {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 1_234L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.EVERY_INSTANCE));
            execution.context().progress().setTotal(8);
            execution.context().progress().incrementSucceeded(3);
            fixture.fire(1_234L);
            execution.context().progress().incrementSucceeded(4);

            fixture.reply(execution, Result.success(null));

            verify(fixture.repository)
                    .completeExecution(
                            execution.id(), JobState.SUCCEEDED, null, null, new ProgressSnapshot(8, 7, 0, null));
        }

        @Test
        @DisplayName("a reply recorded during the shutdown grace period persists the latest progress")
        void replyDuringShutdownPersistsProgress(Vertx vertx) throws Exception {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, 0L);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.SINGLE_INSTANCE));
            execution.context().progress().setTotal(5);
            execution.context().progress().incrementSucceeded(5);

            Future<Void> stopped = fixture.dispatcher.shutdown();
            fixture.reply(execution, Result.success(null));

            verify(fixture.repository)
                    .completeExecution(
                            execution.id(), JobState.SUCCEEDED, null, null, new ProgressSnapshot(5, 5, 0, null));
            stopped.toCompletionStage().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Nested
    @DisplayName("periodic flush")
    class PeriodicFlush {

        private static final long FLUSH_MS = 1_234L;

        @Test
        @DisplayName("writes progress only when it has changed since the previous tick")
        void writesChangedProgress(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, FLUSH_MS);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.EVERY_INSTANCE));

            fixture.fire(FLUSH_MS);
            verify(fixture.repository, never()).heartbeat(any(), any());

            execution.context().progress().setTotal(6);
            execution.context().progress().incrementSucceeded(2);
            fixture.fire(FLUSH_MS);
            fixture.fire(FLUSH_MS);
            verify(fixture.repository, times(1)).heartbeat(execution.id(), new ProgressSnapshot(6, 2, 0, null));

            clearInvocations(fixture.repository);
            execution.context().progress().incrementFailed();
            fixture.fire(FLUSH_MS);
            verify(fixture.repository, times(1)).heartbeat(execution.id(), new ProgressSnapshot(6, 2, 1, null));
        }

        @Test
        @DisplayName("writes buffered log entries although progress has not changed")
        void writesLogsWithoutProgress(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, TIMEOUT_MS, FLUSH_MS);
            Execution execution = fixture.dispatch(definition(JOB, ExecutionMode.EVERY_INSTANCE));

            execution.context().logger().info("still working");
            fixture.fire(FLUSH_MS);

            verify(fixture.repository).saveLogs(eq(execution.id()), any());
            verify(fixture.repository, never()).heartbeat(any(), any());
        }
    }
}
