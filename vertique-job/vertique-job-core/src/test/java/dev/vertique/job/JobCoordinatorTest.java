// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.core.exception.ConfigurationException;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for {@link JobCoordinator}.
 *
 * <p>Verifies heartbeat lifecycle and listeners, the continuity a node needs before it recovers other
 * nodes, the recovery steps and their guards, clean shutdown, configuration validation and
 * cancellation. Time is a controlled clock and the periodic timer bodies are invoked directly; the
 * configured timer periods are far longer than any test.
 */
@ExtendWith({VertxExtension.class, MockitoExtension.class})
@DisplayName("JobCoordinator")
class JobCoordinatorTest {

    private static final String SELF = "self";
    private static final String DEAD = "dead-node";
    private static final long INTERVAL_MS = 100_000;
    private static final long TIMEOUT_MS = 400_000;
    private static final Duration TIMEOUT = Duration.ofMillis(TIMEOUT_MS);

    @Mock
    private JobRepository repository;

    /** Controlled monotonic clock, in nanoseconds. */
    private final AtomicLong clock = new AtomicLong(-1_000_000_000L);

    private final List<JobCoordinator> coordinators = new ArrayList<>();

    private JobCoordinator coordinator;

    @BeforeEach
    void createCoordinator(Vertx vertx) {
        coordinator = newCoordinator(vertx, config(true, INTERVAL_MS, TIMEOUT_MS, INTERVAL_MS));
    }

    @AfterEach
    void stopCoordinators() {
        // Cancel the timers. A failed claim check ends the shutdown path without further calls.
        lenient().when(repository.findByLockedBy(SELF)).thenReturn(Future.failedFuture("test finished"));
        coordinators.forEach(JobCoordinator::stop);
    }

    // --- Helpers ---

    private JobCoordinator newCoordinator(Vertx vertx, JobCoordinatorConfig config) {
        JobCoordinator created = new JobCoordinator(vertx, repository, config, SELF, clock::get);
        coordinators.add(created);
        return created;
    }

    private static JobCoordinatorConfig config(boolean enabled, long intervalMs, long timeoutMs, long scanMs) {
        return JobCoordinatorConfig.builder()
                .enabled(enabled)
                .nodeHeartbeatIntervalMs(intervalMs)
                .nodeHeartbeatTimeoutMs(timeoutMs)
                .scanIntervalMs(scanMs)
                .build();
    }

    private void advanceMs(long millis) {
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    private void heartbeatsSucceed() {
        when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(Future.succeededFuture());
    }

    private void startHealthy() {
        heartbeatsSucceed();
        coordinator.start();
    }

    /** Confirms heartbeats once per interval for the given number of intervals. */
    private void heartbeatFor(int intervals) {
        for (int i = 0; i < intervals; i++) {
            advanceMs(INTERVAL_MS);
            coordinator.heartbeatTick();
        }
    }

    private void becomeEligible() {
        startHealthy();
        heartbeatFor(4);
    }

    private void deadServers(String... ids) {
        when(repository.findDeadServers(TIMEOUT)).thenReturn(Future.succeededFuture(List.of(ids)));
    }

    private void cronRecoveryReturns(List<JobExecution> abandoned) {
        when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any()))
                .thenReturn(Future.succeededFuture(Optional.of(abandoned)));
    }

    private void orphans(JobExecution... executions) {
        when(repository.findByLockedBy(DEAD)).thenReturn(Future.succeededFuture(List.of(executions)));
    }

    private void removalSucceeds() {
        when(repository.removeServerIfIdle(DEAD, TIMEOUT)).thenReturn(Future.succeededFuture());
    }

    private static JobExecution execution(JobType type, int attempt, int maxAttempts) {
        return new JobExecution(
                UUID.randomUUID(),
                "test-job-" + UUID.randomUUID(),
                type,
                "test.handler",
                "default",
                JobState.PROCESSING,
                attempt,
                maxAttempts,
                null,
                0,
                DEAD,
                Instant.now(),
                Instant.now(),
                Instant.now(),
                null,
                null,
                null,
                ProgressSnapshot.EMPTY,
                null,
                null,
                null);
    }

    // --- Configuration ---

    @Nested
    @DisplayName("configuration")
    class Configuration {

        private void construct(Vertx vertx, JobCoordinatorConfig config) {
            new JobCoordinator(vertx, repository, config, SELF);
        }

        @Test
        @DisplayName("rejects a non-positive heartbeat interval, timeout or scan interval")
        void rejectsNonPositiveDurations(Vertx vertx) {
            assertThrows(ConfigurationException.class, () -> construct(vertx, config(true, 0, 30, 10)));
            assertThrows(ConfigurationException.class, () -> construct(vertx, config(true, -1, 30, 10)));
            assertThrows(ConfigurationException.class, () -> construct(vertx, config(true, 10, 0, 10)));
            assertThrows(ConfigurationException.class, () -> construct(vertx, config(true, 10, 30, 0)));
            assertThrows(ConfigurationException.class, () -> construct(vertx, config(true, 10, 30, -1)));
        }

        @Test
        @DisplayName("requires a timeout of at least three heartbeat intervals")
        void requiresThreeIntervals(Vertx vertx) {
            assertThrows(ConfigurationException.class, () -> construct(vertx, config(true, 10, 29, 10)));
            assertThrows(
                    ConfigurationException.class,
                    () -> construct(vertx, config(true, Long.MAX_VALUE / 2, Long.MAX_VALUE, 10)));
            assertDoesNotThrow(() -> construct(vertx, config(true, 10, 30, 10)));
        }

        @Test
        @DisplayName("does not validate a disabled coordinator")
        void disabledIsNotValidated(Vertx vertx) {
            assertDoesNotThrow(() -> construct(vertx, config(false, 0, 0, 0)));
        }

        @Test
        @DisplayName("rejects a null or blank node identity")
        void rejectsBlankNodeIdentity(Vertx vertx) {
            JobCoordinatorConfig defaults = JobCoordinatorConfig.builder().build();
            assertThrows(IllegalArgumentException.class, () -> new JobCoordinator(vertx, repository, defaults, " "));
            assertThrows(IllegalArgumentException.class, () -> new JobCoordinator(vertx, repository, defaults, null));
        }
    }

    // --- Start and heartbeats ---

    @Nested
    @DisplayName("start() and heartbeats")
    class Heartbeats {

        @Test
        @DisplayName("heartbeats immediately under the node identity it was built with")
        void heartbeatsUnderGivenNodeIdentity() {
            heartbeatsSucceed();

            assertTrue(coordinator.start().succeeded());

            assertEquals(SELF, coordinator.serverId());
            verify(repository).serverHeartbeat(SELF, TIMEOUT);
            verify(repository, never()).serverHeartbeat(anyString());
        }

        @Test
        @DisplayName("start completes only when the initial heartbeat has settled")
        void startWaitsForInitialHeartbeat() {
            Promise<Void> write = Promise.promise();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(write.future());

            Future<Void> start = coordinator.start();
            assertFalse(start.isComplete());

            write.complete();
            assertTrue(start.succeeded());
        }

        @Test
        void admissionRequiresFreshConfirmationButDoesNotWaitForScanQualification() {
            assertFalse(coordinator.hasFreshHeartbeat());
            startHealthy();
            assertTrue(coordinator.hasFreshHeartbeat());
            advanceMs(TIMEOUT.toMillis());
            assertFalse(coordinator.hasFreshHeartbeat());
            coordinator.heartbeatTick();
            assertTrue(coordinator.hasFreshHeartbeat());
            coordinator.stop();
            assertFalse(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("a failed initial heartbeat does not fail start, and the next tick retries")
        void failedInitialHeartbeatIsRetried() {
            when(repository.serverHeartbeat(eq(SELF), any()))
                    .thenReturn(Future.failedFuture("db down"))
                    .thenReturn(Future.succeededFuture());

            assertTrue(coordinator.start().succeeded());
            coordinator.heartbeatTick();

            verify(repository, times(2)).serverHeartbeat(eq(SELF), any());
        }

        @Test
        @DisplayName("a synchronously throwing heartbeat does not leave the in-flight guard set")
        void throwingHeartbeatReleasesGuard() {
            when(repository.serverHeartbeat(eq(SELF), any()))
                    .thenThrow(new IllegalStateException("closed"))
                    .thenReturn(Future.succeededFuture());

            assertTrue(coordinator.start().succeeded());
            coordinator.heartbeatTick();

            verify(repository, times(2)).serverHeartbeat(eq(SELF), any());
        }

        @Test
        @DisplayName("a second start while started arms nothing more")
        void secondStartIsNoOp() {
            startHealthy();
            coordinator.start();

            verify(repository, times(1)).serverHeartbeat(eq(SELF), any());
        }

        @Test
        @DisplayName("ticks do not overlap a heartbeat in flight")
        void heartbeatsDoNotOverlap() {
            Promise<Void> write = Promise.promise();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(write.future());

            coordinator.start();
            coordinator.heartbeatTick();
            coordinator.heartbeatTick();
            verify(repository, times(1)).serverHeartbeat(eq(SELF), any());

            write.complete();
            coordinator.heartbeatTick();
            verify(repository, times(2)).serverHeartbeat(eq(SELF), any());
        }

        @Test
        @DisplayName("start arms the periodic heartbeat and the periodic scan")
        void startArmsBothTimers(Vertx vertx) {
            heartbeatsSucceed();
            when(repository.findDeadServers(Duration.ofMillis(300))).thenReturn(Future.succeededFuture(List.of()));
            // Real timers and the real clock: this is the only test of the timer wiring.
            JobCoordinator real = new JobCoordinator(vertx, repository, config(true, 100, 300, 50), SELF);
            coordinators.add(real);

            real.start();

            verify(repository, timeout(5_000).atLeast(2)).serverHeartbeat(eq(SELF), any());
            verify(repository, timeout(10_000).atLeastOnce()).findDeadServers(Duration.ofMillis(300));
        }

        @Test
        @DisplayName("disabled coordinator writes no heartbeat and never scans")
        void disabledCoordinatorDoesNotStart(Vertx vertx) {
            JobCoordinator disabled = newCoordinator(vertx, config(false, INTERVAL_MS, TIMEOUT_MS, INTERVAL_MS));

            assertTrue(disabled.start().succeeded());
            disabled.heartbeatTick();
            disabled.scanTick();

            verifyNoInteractions(repository);
        }
    }

    // --- Listeners ---

    @Nested
    @DisplayName("onHeartbeat()")
    class Listeners {

        private final AtomicInteger calls = new AtomicInteger();

        @Test
        @DisplayName("runs after every confirmed heartbeat, including the first one after an outage")
        void runsAfterEverySuccess() {
            when(repository.serverHeartbeat(eq(SELF), any()))
                    .thenReturn(Future.succeededFuture())
                    .thenReturn(Future.failedFuture("db down"))
                    .thenReturn(Future.succeededFuture());
            coordinator.onHeartbeat(calls::incrementAndGet);

            coordinator.start();
            assertEquals(1, calls.get());
            coordinator.heartbeatTick();
            assertEquals(1, calls.get());
            coordinator.heartbeatTick();
            assertEquals(2, calls.get());
        }

        @Test
        @DisplayName("a throwing listener does not stop the others or later heartbeats")
        void listenerFailureIsIsolated() {
            coordinator.onHeartbeat(() -> {
                throw new IllegalStateException("boom");
            });
            coordinator.onHeartbeat(calls::incrementAndGet);

            startHealthy();
            coordinator.heartbeatTick();

            assertEquals(2, calls.get());
        }

        @Test
        @DisplayName("unregistering removes only that registration and is idempotent")
        void unregisterRemovesOneRegistration() {
            Runnable listener = calls::incrementAndGet;
            Runnable first = coordinator.onHeartbeat(listener);
            coordinator.onHeartbeat(listener);

            first.run();
            first.run();
            startHealthy();

            assertEquals(1, calls.get());
        }

        @Test
        @DisplayName("does not run for a heartbeat that completes after stop")
        void silentAfterStop() {
            Promise<Void> write = Promise.promise();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(write.future());
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(Future.succeededFuture());
            coordinator.onHeartbeat(calls::incrementAndGet);

            coordinator.start();
            coordinator.stop();
            write.complete();

            assertEquals(0, calls.get());
        }
    }

    // --- Stop and restart ---

    @Nested
    @DisplayName("stop()")
    class Stop {

        private void cleanRemoval() {
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(Future.succeededFuture());
        }

        @Test
        @DisplayName("clean stop with no claims held removes the server heartbeat row")
        void cleanStopRemovesServerHeartbeat() {
            startHealthy();
            cleanRemoval();

            assertTrue(coordinator.stop().succeeded());

            verify(repository).removeServer(SELF);
        }

        @Test
        @DisplayName("stop keeps the heartbeat row while this node still holds PROCESSING claims")
        void stopKeepsHeartbeatWhileClaimsHeld() {
            startHealthy();
            when(repository.findByLockedBy(SELF))
                    .thenReturn(Future.succeededFuture(List.of(execution(JobType.DELAYED, 0, 3))));

            assertTrue(coordinator.stop().succeeded());

            verify(repository, never()).removeServer(anyString());
        }

        @Test
        @DisplayName("stop succeeds when the removal fails")
        void stopSucceedsWhenRemovalFails() {
            startHealthy();
            when(repository.findByLockedBy(SELF)).thenReturn(Future.failedFuture("db down"));

            assertTrue(coordinator.stop().succeeded());
        }

        @Test
        @DisplayName("stop without start touches no repository state")
        void stopWithoutStartIsNoOp() {
            assertTrue(coordinator.stop().succeeded());

            verifyNoInteractions(repository);
        }

        @Test
        @DisplayName("removal waits for the heartbeat write in flight")
        void removalWaitsForHeartbeatInFlight() {
            Promise<Void> write = Promise.promise();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(write.future());
            cleanRemoval();

            coordinator.start();
            coordinator.stop();
            verify(repository, never()).removeServer(anyString());

            write.complete();
            verify(repository, timeout(5_000)).removeServer(SELF);
        }

        @Test
        @DisplayName("a heartbeat write that does not settle leaves the row in place and lets stop finish")
        void stopGivesUpOnHungHeartbeat(Vertx vertx, VertxTestContext ctx) {
            when(repository.serverHeartbeat(eq(SELF), any()))
                    .thenReturn(Promise.<Void>promise().future());
            JobCoordinator hung = newCoordinator(vertx, config(true, 20, 60_000, 60_000));

            hung.start();
            hung.stop()
                    .onComplete(ctx.succeeding(v -> ctx.verify(() -> {
                        verify(repository, never()).findByLockedBy(anyString());
                        verify(repository, never()).removeServer(anyString());
                        ctx.completeNow();
                    })));
        }

        @Test
        @DisplayName("a restart heartbeats only after the previous stop has removed the row")
        void restartWaitsForPendingRemoval() {
            startHealthy();
            Promise<Void> removal = Promise.promise();
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(removal.future());

            coordinator.stop();
            clearInvocations(repository);
            Future<Void> restart = coordinator.start();
            coordinator.heartbeatTick();
            verify(repository, never()).serverHeartbeat(anyString(), any());
            assertFalse(restart.isComplete());

            removal.complete();
            assertTrue(restart.succeeded());
            verify(repository).serverHeartbeat(eq(SELF), any());
        }
    }

    // --- Scan eligibility ---

    @Nested
    @DisplayName("scan eligibility")
    class Eligibility {

        private void assertScans() {
            clearInvocations(repository);
            deadServers();
            coordinator.scanTick();
            verify(repository).findDeadServers(TIMEOUT);
        }

        private void assertDoesNotScan() {
            clearInvocations(repository);
            coordinator.scanTick();
            verify(repository, never()).findDeadServers(any());
        }

        @Test
        @DisplayName("no scan before heartbeats have been confirmed for a full timeout")
        void requiresFullTimeout() {
            startHealthy();
            assertDoesNotScan();
            heartbeatFor(3);
            advanceMs(INTERVAL_MS - 1);
            assertDoesNotScan();
            advanceMs(1);
            coordinator.heartbeatTick();
            assertScans();
        }

        @Test
        @DisplayName("elapsed time without any confirmed heartbeat does not qualify")
        void requiresConfirmation() {
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(Future.failedFuture("db down"));
            coordinator.start();
            heartbeatFor(10);
            assertDoesNotScan();
        }

        @Test
        @DisplayName("a failed heartbeat begins the period again")
        void failureResets() {
            becomeEligible();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(Future.failedFuture("db down"));
            heartbeatFor(1);
            assertDoesNotScan();

            heartbeatsSucceed();
            heartbeatFor(4);
            assertDoesNotScan();
            heartbeatFor(1);
            assertScans();
        }

        @Test
        @DisplayName("a gap of more than two intervals between confirmed heartbeats begins the period again")
        void gapResets() {
            becomeEligible();
            advanceMs(2 * INTERVAL_MS + 1);
            coordinator.heartbeatTick();
            assertDoesNotScan();
            heartbeatFor(3);
            assertDoesNotScan();
            heartbeatFor(1);
            assertScans();
        }

        @Test
        @DisplayName("a gap of exactly two intervals keeps the period")
        void shortGapKeepsContinuity() {
            becomeEligible();
            advanceMs(2 * INTERVAL_MS);
            coordinator.heartbeatTick();
            assertScans();
        }

        @Test
        @DisplayName("regular confirmations two intervals apart qualify even with a slow database")
        void slowButRegularHeartbeatsQualify() {
            startHealthy();
            for (int i = 0; i < 4; i++) {
                Promise<Void> slow = Promise.promise();
                when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(slow.future());
                advanceMs(INTERVAL_MS - 1);
                coordinator.heartbeatTick();
                advanceMs(INTERVAL_MS + 1);
                slow.complete();
            }
            assertScans();
        }

        @Test
        @DisplayName("a slow answer after a gap longer than two intervals resets continuity")
        void slowAnswerResets() {
            becomeEligible();
            Promise<Void> slow = Promise.promise();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(slow.future());
            heartbeatFor(1);
            advanceMs(INTERVAL_MS + 1);
            slow.complete();
            heartbeatsSucceed();
            coordinator.heartbeatTick();
            assertDoesNotScan();
        }

        @Test
        @DisplayName("no scan when the last confirmed heartbeat is older than two intervals")
        void staleConfirmationBlocksScan() {
            becomeEligible();
            advanceMs(2 * INTERVAL_MS + 1);
            assertDoesNotScan();
        }

        @Test
        @DisplayName("a restart begins the period again")
        void restartResets() {
            becomeEligible();
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(Future.succeededFuture());
            coordinator.stop();
            coordinator.start();
            assertDoesNotScan();
            heartbeatFor(4);
            assertScans();
        }

        @Test
        @DisplayName("a heartbeat from before a restart does not count towards the new period")
        void staleHeartbeatDoesNotQualify() {
            Promise<Void> old = Promise.promise();
            when(repository.serverHeartbeat(eq(SELF), any()))
                    .thenReturn(old.future())
                    .thenReturn(Future.failedFuture("db down"));
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(Future.succeededFuture());
            AtomicInteger calls = new AtomicInteger();
            coordinator.onHeartbeat(calls::incrementAndGet);

            coordinator.start();
            coordinator.stop();
            coordinator.start();
            old.complete();

            assertEquals(0, calls.get());
            advanceMs(TIMEOUT_MS);
            assertDoesNotScan();
        }
    }

    // --- Dead-node recovery ---

    @Nested
    @DisplayName("dead-node recovery")
    class Recovery {

        @Test
        @DisplayName("never recovers its own server id")
        void skipsSelf() {
            becomeEligible();
            deadServers(SELF);

            coordinator.scanTick();

            verify(repository, never()).recoverCronOwners(anyString(), any(), any());
            verify(repository, never()).findByLockedBy(anyString());
        }

        @Test
        @DisplayName("a missing or fresh heartbeat at the recheck ends recovery of that server")
        void freshServerIsLeftAlone() {
            becomeEligible();
            deadServers(DEAD);
            orphans(execution(JobType.DELAYED, 0, 3));
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any()))
                    .thenReturn(Future.succeededFuture(Optional.empty()));

            coordinator.scanTick();

            verify(repository, never())
                    .abandonClaimedAndScheduleRetry(any(), any(), anyInt(), any(), any(), any(), any(), anyInt());
            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("claims are read before the reclaim and the heartbeat row is removed last")
        void stepsRunInOrder() {
            JobExecution job = execution(JobType.DELAYED, 2, 3);
            becomeEligible();
            deadServers(DEAD);
            cronRecoveryReturns(List.of());
            orphans(execution(JobType.CRON, 0, 3), job);
            when(repository.completeClaimedExecution(any(), any(), anyInt(), any(), any(), any(), any()))
                    .thenReturn(Future.succeededFuture(Optional.of(job)));
            removalSucceeds();

            coordinator.scanTick();

            InOrder order = inOrder(repository);
            order.verify(repository).findByLockedBy(DEAD);
            order.verify(repository).recoverCronOwners(eq(DEAD), eq(TIMEOUT), any());
            order.verify(repository)
                    .completeClaimedExecution(
                            eq(job.id()), eq(DEAD), eq(2), eq(JobState.DEAD_LETTER), anyString(), anyString(), any());
            order.verify(repository).removeServerIfIdle(DEAD, TIMEOUT);
            verify(repository, times(1)).completeClaimedExecution(any(), any(), anyInt(), any(), any(), any(), any());
            verify(repository, never()).removeServer(anyString());
        }

        @Test
        @DisplayName("work claimed by a server that returns after the reclaim is not recovered")
        void claimsAfterReclaimAreNotRecovered() {
            JobExecution fresh = execution(JobType.DELAYED, 0, 3);
            List<JobExecution> claims = new ArrayList<>();
            becomeEligible();
            deadServers(DEAD);
            when(repository.findByLockedBy(DEAD)).thenAnswer(call -> Future.succeededFuture(List.copyOf(claims)));
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any())).thenAnswer(call -> {
                claims.add(fresh);
                return Future.succeededFuture(Optional.of(List.of()));
            });
            removalSucceeds();

            coordinator.scanTick();

            verify(repository, times(1)).findByLockedBy(DEAD);
            verify(repository, never())
                    .abandonClaimedAndScheduleRetry(any(), any(), anyInt(), any(), any(), any(), any(), anyInt());
        }

        @Test
        @DisplayName("a failed claim read still reclaims cron ownership but keeps the heartbeat row")
        void failedSnapshotKeepsHeartbeat() {
            becomeEligible();
            deadServers(DEAD);
            when(repository.findByLockedBy(DEAD)).thenReturn(Future.failedFuture("db down"));
            cronRecoveryReturns(List.of());

            coordinator.scanTick();

            verify(repository).recoverCronOwners(eq(DEAD), eq(TIMEOUT), any());
            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("DELAYED job with retries remaining is atomically abandoned and re-enqueued")
        void delayedJobWithRetries() {
            JobExecution job = execution(JobType.DELAYED, 0, 3);
            becomeEligible();
            deadServers(DEAD);
            cronRecoveryReturns(List.of());
            orphans(job);
            when(repository.abandonClaimedAndScheduleRetry(
                            any(), any(), anyInt(), any(), any(), any(), any(), anyInt()))
                    .thenReturn(Future.succeededFuture(Optional.of(job)));
            removalSucceeds();

            coordinator.scanTick();

            verify(repository)
                    .abandonClaimedAndScheduleRetry(
                            eq(job.id()), eq(DEAD), eq(0), anyString(), anyString(), any(), any(Instant.class), eq(1));
            verify(repository, never()).completeExecution(any(), any(), any(), any(), any());
            verify(repository, never()).scheduleRetry(any(), any(), anyInt());
        }

        @Test
        @DisplayName("DELAYED job with exhausted retries is dead-lettered")
        void delayedJobWithoutRetries() {
            JobExecution job = execution(JobType.DELAYED, 2, 3);
            becomeEligible();
            deadServers(DEAD);
            cronRecoveryReturns(List.of());
            orphans(job);
            when(repository.completeClaimedExecution(any(), any(), anyInt(), any(), any(), any(), any()))
                    .thenReturn(Future.succeededFuture(Optional.of(job)));
            removalSucceeds();

            coordinator.scanTick();

            verify(repository)
                    .completeClaimedExecution(
                            eq(job.id()), eq(DEAD), eq(2), eq(JobState.DEAD_LETTER), anyString(), anyString(), any());
            verify(repository, never())
                    .abandonClaimedAndScheduleRetry(any(), any(), anyInt(), any(), any(), any(), any(), anyInt());
        }

        @Test
        @DisplayName("a server with owned executions already abandoned and nothing PROCESSING is still cleaned up")
        void ownersWithoutProcessingWork() {
            becomeEligible();
            deadServers(DEAD);
            cronRecoveryReturns(List.of(execution(JobType.CRON, 0, 1)));
            orphans();
            removalSucceeds();

            coordinator.scanTick();

            verify(repository).removeServerIfIdle(DEAD, TIMEOUT);
        }

        @Test
        @DisplayName("an execution claimed again since the scan read it is skipped on every branch")
        void claimedAgainExecutionIsSkipped() {
            becomeEligible();
            deadServers(DEAD);
            cronRecoveryReturns(List.of());
            orphans(execution(JobType.CRON, 0, 3), execution(JobType.DELAYED, 0, 3), execution(JobType.DELAYED, 2, 3));
            when(repository.completeClaimedExecution(any(), any(), anyInt(), any(), any(), any(), any()))
                    .thenReturn(Future.succeededFuture(Optional.empty()));
            when(repository.abandonClaimedAndScheduleRetry(
                            any(), any(), anyInt(), any(), any(), any(), any(), anyInt()))
                    .thenReturn(Future.succeededFuture(Optional.empty()));
            removalSucceeds();

            coordinator.scanTick();

            verify(repository).removeServerIfIdle(DEAD, TIMEOUT);
            verify(repository, times(1)).completeClaimedExecution(any(), any(), anyInt(), any(), any(), any(), any());
            verify(repository, never()).completeExecution(any(), any(), any(), any(), any());
            verify(repository, never()).abandonAndScheduleRetry(any(), any(), any(), any(), any(), anyInt());
            verify(repository, never()).scheduleRetry(any(), any(), anyInt());
        }

        @Test
        @DisplayName("heartbeat row is not removed when a per-execution recovery write fails")
        void heartbeatRetainedWhenRecoveryFails() {
            becomeEligible();
            deadServers(DEAD);
            cronRecoveryReturns(List.of());
            orphans(execution(JobType.DELAYED, 0, 3));
            when(repository.abandonClaimedAndScheduleRetry(
                            any(), any(), anyInt(), any(), any(), any(), any(), anyInt()))
                    .thenReturn(Future.failedFuture("db down"));

            assertTrue(coordinator.scanTick().succeeded());

            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("a failed ownership reclaim ends recovery and a later scan retries")
        void failedReclaimIsRetried() {
            becomeEligible();
            deadServers(DEAD);
            orphans();
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any()))
                    .thenReturn(Future.failedFuture("db down"))
                    .thenReturn(Future.succeededFuture(Optional.of(List.of())));

            coordinator.scanTick();
            verify(repository, never()).removeServerIfIdle(anyString(), any());

            removalSucceeds();
            coordinator.scanTick();
            verify(repository).removeServerIfIdle(DEAD, TIMEOUT);
        }

        @Test
        @DisplayName("scans do not overlap until every recovery of the previous one has settled")
        void scansDoNotOverlap() {
            becomeEligible();
            deadServers(DEAD);
            orphans();
            Promise<Optional<List<JobExecution>>> reclaim = Promise.promise();
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any())).thenReturn(reclaim.future());

            Future<Void> first = coordinator.scanTick();
            coordinator.scanTick();
            verify(repository, times(1)).findDeadServers(TIMEOUT);
            assertFalse(first.isComplete());

            reclaim.complete(Optional.empty());
            assertTrue(first.succeeded());
            coordinator.scanTick();
            verify(repository, times(2)).findDeadServers(TIMEOUT);
        }

        @Test
        @DisplayName("a synchronously throwing scan does not leave the in-flight guard set")
        void throwingScanReleasesGuard() {
            becomeEligible();
            when(repository.findDeadServers(TIMEOUT))
                    .thenThrow(new IllegalStateException("closed"))
                    .thenReturn(Future.succeededFuture(List.of()));

            coordinator.scanTick();
            coordinator.scanTick();

            verify(repository, times(2)).findDeadServers(TIMEOUT);
        }
    }

    // --- Eligibility lost during a scan ---

    @Nested
    @DisplayName("eligibility lost during a scan")
    class InterruptedScan {

        @Test
        @DisplayName("a stop while the scan query is in flight prevents the ownership reclaim")
        void stopBeforeReclaim() {
            becomeEligible();
            Promise<List<String>> query = Promise.promise();
            when(repository.findDeadServers(TIMEOUT)).thenReturn(query.future());
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(Future.succeededFuture());

            coordinator.scanTick();
            coordinator.stop();
            query.complete(List.of(DEAD));

            verify(repository, never()).recoverCronOwners(anyString(), any(), any());
        }

        @Test
        @DisplayName("a heartbeat failure during the reclaim prevents the processing recovery")
        void failureBeforeProcessingRecovery() {
            becomeEligible();
            deadServers(DEAD);
            orphans(execution(JobType.DELAYED, 0, 3));
            Promise<Optional<List<JobExecution>>> reclaim = Promise.promise();
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any())).thenReturn(reclaim.future());

            coordinator.scanTick();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(Future.failedFuture("db down"));
            heartbeatFor(1);
            reclaim.complete(Optional.of(List.of()));

            verify(repository, never())
                    .abandonClaimedAndScheduleRetry(any(), any(), anyInt(), any(), any(), any(), any(), anyInt());
            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("a gap during the orphan read prevents the recovery writes")
        void gapBeforeRecoveryWrites() {
            becomeEligible();
            deadServers(DEAD);
            Promise<List<JobExecution>> read = Promise.promise();
            when(repository.findByLockedBy(DEAD)).thenReturn(read.future());

            coordinator.scanTick();
            advanceMs(2 * INTERVAL_MS + 1);
            read.complete(List.of(execution(JobType.DELAYED, 0, 3)));

            verify(repository, never()).recoverCronOwners(anyString(), any(), any());
            verify(repository, never())
                    .abandonClaimedAndScheduleRetry(any(), any(), anyInt(), any(), any(), any(), any(), anyInt());
            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("an outage during the recovery writes prevents the heartbeat row removal")
        void outageBeforeRemoval() {
            JobExecution job = execution(JobType.DELAYED, 0, 3);
            becomeEligible();
            deadServers(DEAD);
            cronRecoveryReturns(List.of());
            orphans(job);
            Promise<Optional<JobExecution>> write = Promise.promise();
            when(repository.abandonClaimedAndScheduleRetry(
                            any(), any(), anyInt(), any(), any(), any(), any(), anyInt()))
                    .thenReturn(write.future());

            coordinator.scanTick();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(Future.failedFuture("db down"));
            heartbeatFor(1);
            write.complete(Optional.of(job));

            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("a scan from an earlier run of heartbeats stays void after eligibility is regained")
        void earlierRunStaysVoid() {
            becomeEligible();
            deadServers(DEAD);
            orphans(execution(JobType.DELAYED, 0, 3));
            Promise<Optional<List<JobExecution>>> reclaim = Promise.promise();
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any())).thenReturn(reclaim.future());

            coordinator.scanTick();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(Future.failedFuture("db down"));
            heartbeatFor(1);
            heartbeatsSucceed();
            heartbeatFor(5);
            reclaim.complete(Optional.of(List.of()));

            verify(repository, never())
                    .abandonClaimedAndScheduleRetry(any(), any(), anyInt(), any(), any(), any(), any(), anyInt());
            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("the qualification passed to the reclaim turns false on a heartbeat failure")
        void qualificationFollowsEligibility() {
            becomeEligible();
            deadServers(DEAD);
            orphans();
            AtomicReference<Predicate<Duration>> qualified = new AtomicReference<>();
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any())).thenAnswer(call -> {
                qualified.set(call.getArgument(2));
                return Promise.<Optional<List<JobExecution>>>promise().future();
            });

            coordinator.scanTick();
            assertTrue(qualified.get().test(TIMEOUT));
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(Future.failedFuture("db down"));
            heartbeatFor(1);

            assertFalse(qualified.get().test(TIMEOUT));
        }

        @Test
        @DisplayName("qualification cannot combine a timely heartbeat with a later peer deadline")
        void qualificationUsesOneInstant(Vertx vertx) {
            AtomicLong step = new AtomicLong();
            coordinator = new JobCoordinator(
                    vertx,
                    repository,
                    config(true, INTERVAL_MS, TIMEOUT_MS, INTERVAL_MS),
                    SELF,
                    () -> clock.getAndAdd(step.get()));
            coordinators.add(coordinator);
            becomeEligible();
            deadServers(DEAD);
            orphans();
            AtomicReference<Predicate<Duration>> qualified = new AtomicReference<>();
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any())).thenAnswer(call -> {
                qualified.set(call.getArgument(2));
                return Promise.<Optional<List<JobExecution>>>promise().future();
            });
            coordinator.scanTick();
            // The peer qualifies one millisecond after the local continuity window closes.
            advanceMs(2 * INTERVAL_MS - 1);
            step.set(TimeUnit.MILLISECONDS.toNanos(1));
            Duration peer = TIMEOUT.plusMillis(2 * INTERVAL_MS + 1);
            assertFalse(qualified.get().test(peer));
            advanceMs(2);
            assertFalse(qualified.get().test(peer));
        }

        @Test
        @DisplayName("the qualification expires with the scan deadline even while heartbeats stay healthy")
        void qualificationExpiresWithScanDeadline() {
            becomeEligible();
            deadServers(DEAD);
            orphans();
            AtomicReference<Predicate<Duration>> qualified = new AtomicReference<>();
            when(repository.recoverCronOwners(eq(DEAD), eq(TIMEOUT), any())).thenAnswer(call -> {
                qualified.set(call.getArgument(2));
                return Promise.<Optional<List<JobExecution>>>promise().future();
            });

            coordinator.scanTick();
            heartbeatFor(3);
            assertTrue(qualified.get().test(TIMEOUT));
            // A fast scanner must give a slower peer its whole timeout to return after a shared outage.
            assertFalse(qualified.get().test(TIMEOUT.multipliedBy(2)));
            heartbeatFor(1);

            assertFalse(qualified.get().test(TIMEOUT));
        }
    }

    // --- Calls that never answer ---

    @Nested
    @DisplayName("repository calls that never answer")
    class UnansweredCalls {

        private static final long SHORT_INTERVAL_MS = 20;
        private static final long SHORT_TIMEOUT_MS = 100;
        private static final Duration SHORT_TIMEOUT = Duration.ofMillis(SHORT_TIMEOUT_MS);

        private JobCoordinator quick;

        @BeforeEach
        void createQuickCoordinator(Vertx vertx) {
            // Heartbeats and scans are driven by hand; the controlled clock decides eligibility.
            Vertx timers = mock(Vertx.class, delegatesTo(vertx));
            lenient().doReturn(-2L).when(timers).setPeriodic(anyLong(), any());
            quick = newCoordinator(timers, config(true, SHORT_INTERVAL_MS, SHORT_TIMEOUT_MS, SHORT_INTERVAL_MS));
        }

        private void makeEligible() {
            heartbeatsSucceed();
            quick.start();
            for (int i = 0; i < 6; i++) {
                advanceMs(SHORT_INTERVAL_MS);
                quick.heartbeatTick();
            }
        }

        @Test
        @DisplayName("a heartbeat times out, later ticks write again and its late answer is dropped")
        void heartbeatTimesOut() throws Exception {
            Promise<Void> hung = Promise.promise();
            when(repository.serverHeartbeat(eq(SELF), any())).thenReturn(hung.future());
            AtomicInteger confirmed = new AtomicInteger();
            quick.onHeartbeat(confirmed::incrementAndGet);

            quick.start().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            hung.complete();
            assertEquals(0, confirmed.get());

            heartbeatsSucceed();
            quick.heartbeatTick();
            assertEquals(1, confirmed.get());
        }

        @Test
        @DisplayName("a timed-out heartbeat invalidates scan eligibility")
        void heartbeatTimeoutInvalidatesEligibility() throws Exception {
            makeEligible();
            when(repository.serverHeartbeat(eq(SELF), any()))
                    .thenReturn(Promise.<Void>promise().future())
                    .thenReturn(Future.succeededFuture());

            quick.heartbeatTick().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            quick.heartbeatTick();
            quick.scanTick();

            verify(repository, never()).findDeadServers(any());
        }

        @Test
        @DisplayName("stop keeps the heartbeat row while a timed-out heartbeat may still write")
        void stopKeepsRowAfterTimedOutHeartbeat() throws Exception {
            when(repository.serverHeartbeat(eq(SELF), any()))
                    .thenReturn(Promise.<Void>promise().future());

            quick.start().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            quick.stop().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            verify(repository, never()).removeServer(anyString());
        }

        @Test
        @DisplayName("a scan that never answers is given up and its late result recovers nothing")
        void scanTimesOut() throws Exception {
            makeEligible();
            Promise<List<String>> hung = Promise.promise();
            when(repository.findDeadServers(SHORT_TIMEOUT))
                    .thenReturn(hung.future())
                    .thenReturn(Future.succeededFuture(List.of()));

            quick.scanTick().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            hung.complete(List.of(DEAD));
            quick.scanTick();

            verify(repository, times(2)).findDeadServers(SHORT_TIMEOUT);
            verify(repository, never()).findByLockedBy(DEAD);
            verify(repository, never()).recoverCronOwners(anyString(), any(), any());
        }

        @Test
        @DisplayName("a reclaim that outlives its scan can no longer qualify, even once a new scan runs")
        void staleQualificationAfterTimeout() throws Exception {
            makeEligible();
            when(repository.findDeadServers(SHORT_TIMEOUT)).thenReturn(Future.succeededFuture(List.of(DEAD)));
            orphans();
            List<Predicate<Duration>> qualifications = new ArrayList<>();
            when(repository.recoverCronOwners(eq(DEAD), eq(SHORT_TIMEOUT), any()))
                    .thenAnswer(call -> {
                        qualifications.add(call.getArgument(2));
                        return Promise.<Optional<List<JobExecution>>>promise().future();
                    });

            quick.scanTick().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            quick.scanTick();

            assertEquals(2, qualifications.size());
            assertFalse(qualifications.get(0).test(SHORT_TIMEOUT));
            assertTrue(qualifications.get(1).test(SHORT_TIMEOUT));
        }

        @Test
        @DisplayName("an unanswered claim read times out, the reclaim still runs and the row is kept")
        void snapshotTimesOut() throws Exception {
            makeEligible();
            when(repository.findDeadServers(SHORT_TIMEOUT)).thenReturn(Future.succeededFuture(List.of(DEAD)));
            when(repository.findByLockedBy(DEAD))
                    .thenReturn(Promise.<List<JobExecution>>promise().future());
            when(repository.recoverCronOwners(eq(DEAD), eq(SHORT_TIMEOUT), any()))
                    .thenReturn(Future.succeededFuture(Optional.of(List.of())));

            quick.scanTick().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            verify(repository).recoverCronOwners(eq(DEAD), eq(SHORT_TIMEOUT), any());
            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("exposes the configuration it was built with")
        void exposesConfig(Vertx vertx) {
            JobCoordinatorConfig own = config(true, SHORT_INTERVAL_MS, SHORT_TIMEOUT_MS, SHORT_INTERVAL_MS);
            assertSame(own, newCoordinator(vertx, own).config());
        }
    }

    // --- Deadlines and unanswered writes ---

    /**
     * Every timer is captured and fired by hand, so each test chooses whether a deadline is reached by
     * its timer, by the clock or by neither.
     */
    @Nested
    @DisplayName("deadlines and unanswered writes")
    class Deadlines {

        private static final long HEARTBEAT_LIMIT_MS = 2 * INTERVAL_MS;

        private final Map<Long, Handler<Long>> timers = new HashMap<>();
        private final List<Promise<Void>> writes = new ArrayList<>();
        private final AtomicInteger confirmed = new AtomicInteger();

        @BeforeEach
        void createManualCoordinator(Vertx vertx) {
            Vertx manual = mock(Vertx.class, delegatesTo(vertx));
            AtomicLong ids = new AtomicLong();
            lenient().doReturn(-2L).when(manual).setPeriodic(anyLong(), any());
            lenient()
                    .doAnswer(call -> {
                        long id = ids.incrementAndGet();
                        timers.put(id, call.getArgument(1));
                        return id;
                    })
                    .when(manual)
                    .setTimer(anyLong(), any());
            lenient()
                    .doAnswer(call -> timers.remove(call.<Long>getArgument(0)) != null)
                    .when(manual)
                    .cancelTimer(anyLong());
            coordinator = newCoordinator(manual, config(true, INTERVAL_MS, TIMEOUT_MS, INTERVAL_MS));
            coordinator.onHeartbeat(confirmed::incrementAndGet);
        }

        /** Fires every armed timer once. */
        private void fireTimers() {
            Map<Long, Handler<Long>> due = new HashMap<>(timers);
            timers.clear();
            due.forEach((id, handler) -> handler.handle(id));
        }

        private void heartbeatsHang() {
            when(repository.serverHeartbeat(SELF, TIMEOUT)).thenAnswer(call -> {
                Promise<Void> write = Promise.promise();
                writes.add(write);
                return write.future();
            });
        }

        private void heartbeatAnswersAfterNanos(long nanos) {
            when(repository.serverHeartbeat(SELF, TIMEOUT)).thenAnswer(call -> {
                clock.addAndGet(nanos);
                return Future.succeededFuture();
            });
        }

        private long nanos(long millis) {
            return TimeUnit.MILLISECONDS.toNanos(millis);
        }

        @Test
        @DisplayName("a heartbeat that returns already complete after its deadline confirms nothing")
        void synchronousLateSuccessIsRejected() {
            heartbeatAnswersAfterNanos(nanos(HEARTBEAT_LIMIT_MS));

            assertTrue(coordinator.start().succeeded());

            assertEquals(0, confirmed.get());
            assertFalse(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("a heartbeat that returns already complete just inside its deadline is confirmed")
        void synchronousSuccessInsideDeadline() {
            heartbeatAnswersAfterNanos(nanos(HEARTBEAT_LIMIT_MS) - 1);

            coordinator.start();

            assertEquals(1, confirmed.get());
            assertTrue(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("time spent inside the repository call counts against the deadline")
        void timeInsideTheCallCounts() {
            when(repository.serverHeartbeat(SELF, TIMEOUT)).thenAnswer(call -> {
                advanceMs(HEARTBEAT_LIMIT_MS);
                Promise<Void> write = Promise.promise();
                writes.add(write);
                return write.future();
            });

            assertTrue(coordinator.start().succeeded());
            writes.get(0).complete();

            assertEquals(0, confirmed.get());
        }

        @Test
        void unansweredAtDrainDeadlineKeepsMarkerEvenBeforeTimerDelivery() {
            heartbeatsHang();
            coordinator.start();
            Future<Void> stopped = coordinator.stop();
            advanceMs(INTERVAL_MS);
            writes.get(0).complete();
            assertTrue(stopped.succeeded());
            verify(repository, never()).findByLockedBy(SELF);
            verify(repository, never()).removeServer(SELF);
        }

        @Test
        void readinessExpiresBeforeTheOverdueWatchdogRuns() {
            startHealthy();
            advanceMs(INTERVAL_MS);
            heartbeatsHang();
            coordinator.heartbeatTick();
            clock.addAndGet(nanos(HEARTBEAT_LIMIT_MS) - 1);
            assertTrue(coordinator.hasFreshHeartbeat());
            clock.incrementAndGet();
            assertFalse(coordinator.hasFreshHeartbeat());
            writes.get(0).complete();
            assertFalse(coordinator.hasFreshHeartbeat());
        }

        @Test
        void restartDoesNotWaitForAnUndeployedHeartbeatOrScanTimer() {
            becomeEligible();
            Promise<List<String>> discovery = Promise.promise();
            when(repository.findDeadServers(TIMEOUT))
                    .thenReturn(discovery.future())
                    .thenReturn(Future.succeededFuture(List.of()));
            coordinator.scanTick();
            heartbeatsHang();
            coordinator.heartbeatTick();
            // The old deployment never delivers the two watchdogs. Only its stop deadline runs.
            timers.clear();
            Future<Void> stopped = coordinator.stop();
            fireTimers();
            assertTrue(stopped.succeeded());
            Future<Void> restarted = coordinator.start();
            assertEquals(2, writes.size());
            writes.get(0).complete();
            coordinator.heartbeatTick();
            assertEquals(2, writes.size(), "a late old answer cannot clear the new in-flight slot");
            writes.get(1).complete();
            assertTrue(restarted.succeeded());
            heartbeatsSucceed();
            heartbeatFor(4);
            assertTrue(coordinator.scanTick().succeeded());
            verify(repository, times(2)).findDeadServers(TIMEOUT);
            discovery.complete(List.of(DEAD));
            verify(repository, never()).findByLockedBy(DEAD);
        }

        @Test
        @DisplayName("a success callback that beats the overdue timer is rejected")
        void lateCallbackBeatingTimerIsRejected() {
            heartbeatsHang();
            Future<Void> start = coordinator.start();

            advanceMs(HEARTBEAT_LIMIT_MS);
            writes.get(0).complete();

            assertTrue(start.succeeded());
            assertEquals(0, confirmed.get());
            assertFalse(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("a success callback one nanosecond before the deadline is confirmed")
        void callbackInsideDeadline() {
            heartbeatsHang();
            coordinator.start();

            clock.addAndGet(nanos(HEARTBEAT_LIMIT_MS) - 1);
            writes.get(0).complete();

            assertEquals(1, confirmed.get());
        }

        @Test
        @DisplayName("a late success ends the current run of confirmed heartbeats")
        void lateSuccessBreaksContinuity() {
            heartbeatsSucceed();
            coordinator.start();
            heartbeatFor(4);
            heartbeatsHang();
            heartbeatFor(1);

            advanceMs(HEARTBEAT_LIMIT_MS);
            writes.get(0).complete();

            coordinator.scanTick();
            verify(repository, never()).findDeadServers(any());
            assertFalse(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("repeated timeouts stop issuing writes once every slot is unanswered")
        void repeatedTimeoutsAreBounded() {
            heartbeatsHang();
            coordinator.start();
            for (int i = 0; i < 20; i++) {
                fireTimers();
                coordinator.heartbeatTick();
            }

            assertEquals(JobCoordinator.MAX_OUTSTANDING_HEARTBEATS, writes.size());
        }

        @Test
        @DisplayName("an answer to any unanswered write lets heartbeats resume")
        void anyAnswerFreesASlot() {
            heartbeatsHang();
            coordinator.start();
            for (int i = 1; i < JobCoordinator.MAX_OUTSTANDING_HEARTBEATS; i++) {
                fireTimers();
                coordinator.heartbeatTick();
            }
            fireTimers();
            coordinator.heartbeatTick();
            int saturated = writes.size();

            writes.get(1).fail("connection reset");
            coordinator.heartbeatTick();

            assertEquals(saturated + 1, writes.size());
            writes.get(saturated).complete();
            assertEquals(1, confirmed.get());
        }

        @Test
        @DisplayName("one write that never answers does not stop fresh heartbeats")
        void oneHungWriteLeavesHeartbeatsRunning() {
            when(repository.serverHeartbeat(SELF, TIMEOUT))
                    .thenReturn(Promise.<Void>promise().future())
                    .thenReturn(Future.succeededFuture());
            coordinator.start();
            fireTimers();

            heartbeatFor(20);

            assertEquals(20, confirmed.get());
            assertTrue(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("stop removes the row only after the last unanswered write has answered")
        void removalWaitsForEveryOutstandingWrite() {
            heartbeatsHang();
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(Future.succeededFuture());
            coordinator.start();
            fireTimers();
            coordinator.heartbeatTick();
            assertEquals(2, writes.size());

            Future<Void> stop = coordinator.stop();
            writes.get(1).complete();
            verify(repository, never()).findByLockedBy(anyString());
            verify(repository, never()).removeServer(anyString());
            assertFalse(stop.isComplete());

            writes.get(0).complete();
            verify(repository).removeServer(SELF);
            assertTrue(stop.succeeded());
        }

        @Test
        @DisplayName("a drain that times out keeps the row even when the writes answer afterwards")
        void drainTimeoutKeepsRow() {
            heartbeatsHang();
            coordinator.start();

            Future<Void> stop = coordinator.stop();
            fireTimers();
            assertTrue(stop.succeeded());

            writes.get(0).complete();
            verify(repository, never()).findByLockedBy(anyString());
            verify(repository, never()).removeServer(anyString());
        }

        @Test
        @DisplayName("a write left unanswered by an earlier run still blocks removal after a restart")
        void outstandingWriteSurvivesRestart() {
            when(repository.serverHeartbeat(SELF, TIMEOUT))
                    .thenReturn(Promise.<Void>promise().future())
                    .thenReturn(Future.succeededFuture());
            coordinator.start();
            Future<Void> firstStop = coordinator.stop();
            fireTimers();
            assertTrue(firstStop.succeeded());
            coordinator.start();
            fireTimers();
            coordinator.heartbeatTick();

            Future<Void> secondStop = coordinator.stop();
            assertFalse(secondStop.isComplete());
            fireTimers();

            assertTrue(secondStop.succeeded());
            verify(repository, never()).removeServer(anyString());
        }

        @Test
        @DisplayName("stop gives up on a claim check that does not answer, and sends no removal later")
        void hungClaimCheckIsBounded() {
            heartbeatsSucceed();
            Promise<List<JobExecution>> claims = Promise.promise();
            when(repository.findByLockedBy(SELF)).thenReturn(claims.future());
            coordinator.start();

            Future<Void> stop = coordinator.stop();
            assertFalse(stop.isComplete());
            fireTimers();
            assertTrue(stop.succeeded());

            claims.complete(List.of());
            verify(repository, never()).removeServer(anyString());
        }

        @Test
        @DisplayName("a claim check that answers after its deadline, ahead of the timer, sends no removal")
        void lateClaimCheckSendsNoRemoval() {
            heartbeatsSucceed();
            Promise<List<JobExecution>> claims = Promise.promise();
            when(repository.findByLockedBy(SELF)).thenReturn(claims.future());
            coordinator.start();

            Future<Void> stop = coordinator.stop();
            advanceMs(INTERVAL_MS);
            claims.complete(List.of());

            assertTrue(stop.succeeded());
            verify(repository, never()).removeServer(anyString());
        }

        @Test
        @DisplayName("stop gives up on a removal that does not answer")
        void hungRemovalIsBounded() {
            heartbeatsSucceed();
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF))
                    .thenReturn(Promise.<Void>promise().future());
            coordinator.start();

            Future<Void> stop = coordinator.stop();
            assertFalse(stop.isComplete());
            fireTimers();

            assertTrue(stop.succeeded());
        }

        @Test
        @DisplayName("a given-up removal that lands after a restart unconfirms the node until the next heartbeat")
        void lateRemovalAfterRestart() {
            heartbeatsSucceed();
            Promise<Void> removal = Promise.promise();
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(removal.future());
            coordinator.start();
            coordinator.stop();
            fireTimers();
            coordinator.start();
            assertTrue(coordinator.hasFreshHeartbeat());

            removal.complete();
            assertFalse(coordinator.hasFreshHeartbeat());

            coordinator.heartbeatTick();
            assertTrue(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("a heartbeat sent before a given-up removal landed does not confirm the node")
        void heartbeatOverlappingLateRemoval() {
            heartbeatsSucceed();
            Promise<Void> removal = Promise.promise();
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(removal.future());
            coordinator.start();
            coordinator.stop();
            fireTimers();
            heartbeatsHang();
            coordinator.start();

            removal.complete();
            writes.get(0).complete();

            assertFalse(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("a restart waits for an earlier stop that is still working on the row")
        void restartWaitsForEveryStop() {
            when(repository.serverHeartbeat(SELF, TIMEOUT)).thenReturn(Future.succeededFuture());
            Promise<List<JobExecution>> claims = Promise.promise();
            List<JobExecution> held = List.of(execution(JobType.DELAYED, 0, 3));
            when(repository.findByLockedBy(SELF)).thenReturn(claims.future()).thenReturn(Future.succeededFuture(held));
            coordinator.start();
            Future<Void> firstStop = coordinator.stop();
            coordinator.start();
            Future<Void> secondStop = coordinator.stop();
            Future<Void> restart = coordinator.start();

            verify(repository, times(2)).findByLockedBy(SELF);
            assertFalse(secondStop.isComplete());
            assertFalse(restart.isComplete());
            verify(repository, times(1)).serverHeartbeat(SELF, TIMEOUT);

            claims.complete(held);
            assertTrue(firstStop.succeeded());
            assertTrue(secondStop.succeeded());
            assertTrue(restart.succeeded());
            verify(repository, times(2)).serverHeartbeat(SELF, TIMEOUT);
        }

        // --- Claim read of a dead server ---

        private void scanFindsDeadServer() {
            heartbeatsSucceed();
            coordinator.start();
            heartbeatFor(4);
            deadServers(DEAD);
            cronRecoveryReturns(List.of());
        }

        @Test
        @DisplayName("a claim read that returns already complete after one interval keeps the row")
        void synchronousLateSnapshotIsRejected() {
            scanFindsDeadServer();
            when(repository.findByLockedBy(DEAD)).thenAnswer(call -> {
                advanceMs(INTERVAL_MS);
                return Future.succeededFuture(List.of());
            });

            coordinator.scanTick();

            verify(repository).recoverCronOwners(eq(DEAD), eq(TIMEOUT), any());
            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("a claim read whose answer beats the overdue timer is rejected")
        void lateSnapshotBeatingTimerIsRejected() {
            scanFindsDeadServer();
            Promise<List<JobExecution>> read = Promise.promise();
            when(repository.findByLockedBy(DEAD)).thenReturn(read.future());

            coordinator.scanTick();
            advanceMs(INTERVAL_MS);
            read.complete(List.of(execution(JobType.DELAYED, 0, 3)));

            verify(repository).recoverCronOwners(eq(DEAD), eq(TIMEOUT), any());
            verify(repository, never())
                    .abandonClaimedAndScheduleRetry(any(), any(), anyInt(), any(), any(), any(), any(), anyInt());
            verify(repository, never()).removeServerIfIdle(anyString(), any());
        }

        @Test
        @DisplayName("a claim read answered one nanosecond before its deadline is used")
        void snapshotInsideDeadline() {
            scanFindsDeadServer();
            removalSucceeds();
            Promise<List<JobExecution>> read = Promise.promise();
            when(repository.findByLockedBy(DEAD)).thenReturn(read.future());

            coordinator.scanTick();
            clock.addAndGet(nanos(INTERVAL_MS) - 1);
            read.complete(List.of());

            verify(repository).removeServerIfIdle(DEAD, TIMEOUT);
        }
    }

    // --- Tracked cron ownership ---

    /** Timers are captured and fired by hand; the controlled clock decides what is timely. */
    @Nested
    @DisplayName("trackCronOwner()")
    class TrackedCronOwners {

        private static final long HEARTBEAT_LIMIT_MS = 2 * INTERVAL_MS;

        private final Map<Long, Handler<Long>> timers = new HashMap<>();
        private final List<Promise<Optional<Set<UUID>>>> writes = new ArrayList<>();
        private final List<Map<UUID, String>> releases = new ArrayList<>();
        private final AtomicInteger confirmed = new AtomicInteger();
        private final AtomicInteger missing = new AtomicInteger();
        private final UUID token = UUID.randomUUID();

        @BeforeEach
        void createManualCoordinator(Vertx vertx) {
            Vertx manual = mock(Vertx.class, delegatesTo(vertx));
            AtomicLong ids = new AtomicLong();
            lenient().doReturn(-2L).when(manual).setPeriodic(anyLong(), any());
            lenient()
                    .doAnswer(call -> {
                        long id = ids.incrementAndGet();
                        timers.put(id, call.getArgument(1));
                        return id;
                    })
                    .when(manual)
                    .setTimer(anyLong(), any());
            lenient()
                    .doAnswer(call -> timers.remove(call.<Long>getArgument(0)) != null)
                    .when(manual)
                    .cancelTimer(anyLong());
            coordinator = newCoordinator(manual, config(true, INTERVAL_MS, TIMEOUT_MS, INTERVAL_MS));
            coordinator.onHeartbeat(confirmed::incrementAndGet);
        }

        private void fireTimers() {
            Map<Long, Handler<Long>> due = new HashMap<>(timers);
            timers.clear();
            due.forEach((id, handler) -> handler.handle(id));
        }

        private void combinedReturns(Optional<Set<UUID>> remaining) {
            when(repository.serverHeartbeat(eq(SELF), eq(TIMEOUT), any())).thenAnswer(call -> {
                releases.add(call.getArgument(2));
                return Future.succeededFuture(remaining);
            });
        }

        private void combinedHangs() {
            when(repository.serverHeartbeat(eq(SELF), eq(TIMEOUT), any())).thenAnswer(call -> {
                releases.add(call.getArgument(2));
                Promise<Optional<Set<UUID>>> write = Promise.promise();
                writes.add(write);
                return write.future();
            });
        }

        private Runnable track(UUID executionId) {
            return coordinator.trackCronOwner("job", executionId, () -> false, missing::incrementAndGet);
        }

        private Optional<Set<UUID>> known(UUID... tokens) {
            return Optional.of(Set.of(tokens));
        }

        @Test
        @DisplayName("with nothing tracked the plain heartbeat write is used")
        void nothingTrackedUsesPlainWrite() {
            startHealthy();
            coordinator.heartbeatTick();

            verify(repository, times(2)).serverHeartbeat(SELF, TIMEOUT);
            verify(repository, never()).serverHeartbeat(anyString(), any(), any());
            assertEquals(2, confirmed.get());
        }

        @Test
        @DisplayName("unregistering the last guard returns to the plain heartbeat write")
        void lastUnregisterRestoresPlainWrite() {
            combinedReturns(known(token));
            Runnable unregister = track(token);
            coordinator.start();
            unregister.run();
            heartbeatsSucceed();

            coordinator.heartbeatTick();

            verify(repository, times(1)).serverHeartbeat(eq(SELF), eq(TIMEOUT), any());
            verify(repository, times(1)).serverHeartbeat(SELF, TIMEOUT);
        }

        @Test
        @DisplayName("only registrations due for release are passed, as an immutable map")
        void passesOnlyDuePairs() {
            UUID due = UUID.randomUUID();
            combinedReturns(known(token, due));
            track(token);
            coordinator.trackCronOwner("due-job", due, () -> true, missing::incrementAndGet);

            coordinator.start();

            assertEquals(List.of(Map.of(due, "due-job")), releases);
            assertThrows(
                    UnsupportedOperationException.class, () -> releases.get(0).clear());
        }

        @Test
        @DisplayName("tracked ownership with nothing due still uses the combined write, with an empty map")
        void nothingDueStillUsesCombinedWrite() {
            combinedReturns(known(token));
            track(token);

            coordinator.start();

            assertEquals(List.of(Map.of()), releases);
            verify(repository, never()).serverHeartbeat(anyString(), any());
        }

        @Test
        @DisplayName("release eligibility is asked again for every write")
        void eligibilityIsAskedPerWrite() {
            combinedReturns(known(token));
            AtomicBoolean due = new AtomicBoolean();
            coordinator.trackCronOwner("job", token, due::get, missing::incrementAndGet);

            coordinator.start();
            due.set(true);
            coordinator.heartbeatTick();

            assertEquals(List.of(Map.of(), Map.of(token, "job")), releases);
        }

        @Test
        @DisplayName("only a token absent from a known answer is reported missing")
        void reportsOnlyAbsentTokens() {
            UUID gone = UUID.randomUUID();
            AtomicInteger goneCalls = new AtomicInteger();
            combinedReturns(known(token, UUID.randomUUID()));
            track(token);
            coordinator.trackCronOwner("gone-job", gone, () -> false, goneCalls::incrementAndGet);

            coordinator.start();

            assertEquals(0, missing.get());
            assertEquals(1, goneCalls.get());
            assertEquals(1, confirmed.get());
        }

        @Test
        @DisplayName("a known empty answer reports every tracked token missing")
        void knownEmptyReportsAll() {
            combinedReturns(known());
            track(token);
            track(UUID.randomUUID());

            coordinator.start();

            assertEquals(2, missing.get());
        }

        @Test
        @DisplayName("an unknown answer confirms the heartbeat and reports nothing")
        void unknownReportsNothing() {
            combinedReturns(Optional.empty());
            track(token);

            coordinator.start();

            assertEquals(0, missing.get());
            assertEquals(1, confirmed.get());
            assertTrue(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("a heartbeat completed without a value cannot report loss or stall the next heartbeat")
        void missingSnapshotDoesNotReportLoss() {
            when(repository.serverHeartbeat(eq(SELF), eq(TIMEOUT), any()))
                    .thenReturn(Future.succeededFuture())
                    .thenReturn(Future.succeededFuture(known()));
            track(token);

            assertTrue(coordinator.start().succeeded());
            assertEquals(1, confirmed.get());
            assertEquals(0, missing.get());

            assertTrue(coordinator.heartbeatTick().succeeded());
            assertEquals(2, confirmed.get());
            assertEquals(1, missing.get());
        }

        @Test
        @DisplayName("a token is reported once per answer, again on the next, and not after unregistering")
        void reportsOncePerAnswer() {
            combinedReturns(known());
            Runnable unregister = track(token);
            track(UUID.randomUUID());

            coordinator.start();
            assertEquals(2, missing.get());
            coordinator.heartbeatTick();
            assertEquals(4, missing.get());

            unregister.run();
            coordinator.heartbeatTick();
            assertEquals(5, missing.get());
        }

        @Test
        @DisplayName("unregistering is idempotent and removes only its own registration")
        void unregisterIsIdempotent() {
            combinedReturns(known());
            Runnable first = track(token);
            track(token);

            first.run();
            first.run();
            coordinator.start();

            assertEquals(1, missing.get());
        }

        @Test
        @DisplayName("a registration made while a write is in flight is not judged by its answer")
        void registrationDuringWriteIsNotJudged() {
            combinedHangs();
            track(token);
            coordinator.start();
            AtomicInteger late = new AtomicInteger();
            coordinator.trackCronOwner("late-job", UUID.randomUUID(), () -> false, late::incrementAndGet);

            writes.get(0).complete(known());
            assertEquals(1, missing.get());
            assertEquals(0, late.get());

            coordinator.heartbeatTick();
            writes.get(1).complete(known());
            assertEquals(1, late.get());
        }

        @Test
        @DisplayName("a registration made while release eligibility is evaluated waits for the next write")
        void registrationDuringEligibilityIsNotJudged() {
            combinedReturns(known());
            AtomicInteger late = new AtomicInteger();
            AtomicBoolean registered = new AtomicBoolean();
            coordinator.trackCronOwner(
                    "job",
                    token,
                    () -> {
                        if (registered.compareAndSet(false, true)) {
                            coordinator.trackCronOwner(
                                    "late-job", UUID.randomUUID(), () -> true, late::incrementAndGet);
                        }
                        return false;
                    },
                    missing::incrementAndGet);

            coordinator.start();
            assertEquals(List.of(Map.of()), releases);
            assertEquals(0, late.get());

            coordinator.heartbeatTick();
            assertEquals(1, late.get());
        }

        @Test
        @DisplayName("a registration removed while a write is in flight is not reported")
        void unregisteredDuringWriteIsNotReported() {
            combinedHangs();
            Runnable unregister = track(token);
            coordinator.start();

            unregister.run();
            writes.get(0).complete(known());

            assertEquals(0, missing.get());
            assertEquals(1, confirmed.get());
        }

        @Test
        @DisplayName("a callback that unregisters another snapshotted token stops that token's report")
        void callbackUnregisteringAnotherToken() {
            combinedReturns(known());
            AtomicReference<Runnable> second = new AtomicReference<>();
            coordinator.trackCronOwner(
                    "job", token, () -> false, () -> second.get().run());
            second.set(track(UUID.randomUUID()));

            coordinator.start();

            assertEquals(0, missing.get());
        }

        @Test
        @DisplayName("ordinary heartbeat listeners run before missing ownership is reported")
        void listenersStillRun() {
            combinedReturns(known());
            List<String> order = new ArrayList<>();
            coordinator.onHeartbeat(() -> order.add("listener"));
            coordinator.trackCronOwner("job", token, () -> false, () -> order.add("missing"));

            coordinator.start();

            assertEquals(List.of("listener", "missing"), order);
        }

        @Test
        @DisplayName("a throwing release check counts as not due and does not stop the write")
        void throwingReleaseCheckIsIsolated() {
            UUID due = UUID.randomUUID();
            combinedReturns(known(token, due));
            coordinator.trackCronOwner(
                    "job",
                    token,
                    () -> {
                        throw new IllegalStateException("boom");
                    },
                    missing::incrementAndGet);
            coordinator.trackCronOwner("due-job", due, () -> true, missing::incrementAndGet);

            coordinator.start();

            assertEquals(List.of(Map.of(due, "due-job")), releases);
            assertEquals(1, confirmed.get());
        }

        @Test
        @DisplayName("a throwing missing callback does not stop the other callbacks")
        void throwingMissingCallbackIsIsolated() {
            combinedReturns(known());
            coordinator.trackCronOwner("job", token, () -> false, () -> {
                throw new IllegalStateException("boom");
            });
            track(UUID.randomUUID());

            assertTrue(coordinator.start().succeeded());

            assertEquals(1, missing.get());
        }

        @Test
        @DisplayName("no coordinator lock is held while either callback runs")
        void callbacksRunWithoutLock() {
            combinedReturns(known());
            AtomicInteger unblocked = new AtomicInteger();
            Runnable probe = () -> {
                // hasFreshHeartbeat takes the coordinator lock, so another thread can only finish if it is free
                CompletableFuture.supplyAsync(coordinator::hasFreshHeartbeat)
                        .orTimeout(5, TimeUnit.SECONDS)
                        .join();
                unblocked.incrementAndGet();
            };
            coordinator.trackCronOwner(
                    "job",
                    token,
                    () -> {
                        probe.run();
                        return false;
                    },
                    probe);

            coordinator.start();

            assertEquals(2, unblocked.get());
        }

        @Test
        @DisplayName("a failed combined write confirms nothing and reports nothing")
        void failedWriteReportsNothing() {
            when(repository.serverHeartbeat(eq(SELF), eq(TIMEOUT), any())).thenReturn(Future.failedFuture("db down"));
            track(token);

            coordinator.start();

            assertEquals(0, missing.get());
            assertEquals(0, confirmed.get());
            assertFalse(coordinator.hasFreshHeartbeat());
        }

        @Test
        @DisplayName("an answer already complete after its deadline reports nothing")
        void synchronousLateAnswerReportsNothing() {
            when(repository.serverHeartbeat(eq(SELF), eq(TIMEOUT), any())).thenAnswer(call -> {
                advanceMs(HEARTBEAT_LIMIT_MS);
                return Future.succeededFuture(known());
            });
            track(token);

            coordinator.start();

            assertEquals(0, missing.get());
            assertEquals(0, confirmed.get());
        }

        @Test
        @DisplayName("an answer that beats the overdue timer is rejected with its snapshot")
        void lateAnswerBeatingTimerReportsNothing() {
            combinedHangs();
            track(token);
            coordinator.start();

            advanceMs(HEARTBEAT_LIMIT_MS);
            writes.get(0).complete(known());

            assertEquals(0, missing.get());
            assertEquals(0, confirmed.get());
        }

        @Test
        @DisplayName("an answer one nanosecond before the deadline is used")
        void answerInsideDeadlineIsUsed() {
            combinedHangs();
            track(token);
            coordinator.start();

            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(HEARTBEAT_LIMIT_MS) - 1);
            writes.get(0).complete(known());

            assertEquals(1, missing.get());
        }

        @Test
        @DisplayName("an answer after the deadline timer has fired reports nothing")
        void answerAfterTimeoutReportsNothing() {
            combinedHangs();
            track(token);
            coordinator.start();

            fireTimers();
            writes.get(0).complete(known());

            assertEquals(0, missing.get());
        }

        @Test
        @DisplayName("a combined write that does not answer does not keep the node healthy")
        void hungWriteIsNotHealthy() {
            combinedReturns(known(token));
            track(token);
            coordinator.start();
            assertTrue(coordinator.hasFreshHeartbeat());

            combinedHangs();
            advanceMs(INTERVAL_MS);
            coordinator.heartbeatTick();
            advanceMs(HEARTBEAT_LIMIT_MS);
            assertFalse(coordinator.hasFreshHeartbeat());

            fireTimers();
            assertFalse(coordinator.hasFreshHeartbeat());
            assertEquals(1, confirmed.get());
        }

        @Test
        @DisplayName("combined writes that never answer are bounded by the outstanding write limit")
        void hungWritesAreBounded() {
            combinedHangs();
            track(token);
            coordinator.start();
            for (int i = 0; i < 20; i++) {
                fireTimers();
                coordinator.heartbeatTick();
            }

            assertEquals(JobCoordinator.MAX_OUTSTANDING_HEARTBEATS, writes.size());
            assertEquals(0, missing.get());
        }

        @Test
        @DisplayName("plain and combined writes share the outstanding write limit")
        void writeFormsShareTheLimit() {
            List<Promise<Void>> plain = new ArrayList<>();
            when(repository.serverHeartbeat(SELF, TIMEOUT)).thenAnswer(call -> {
                Promise<Void> write = Promise.promise();
                plain.add(write);
                return write.future();
            });
            combinedHangs();
            coordinator.start();
            track(token);
            for (int i = 0; i < 20; i++) {
                fireTimers();
                coordinator.heartbeatTick();
            }

            assertEquals(JobCoordinator.MAX_OUTSTANDING_HEARTBEATS, plain.size() + writes.size());
        }

        @Test
        @DisplayName("guards survive a stop and restart, and an answer from before the restart reports nothing")
        void guardsSurviveRestart() {
            combinedHangs();
            track(token);
            coordinator.start();
            Future<Void> stopped = coordinator.stop();
            fireTimers();
            assertTrue(stopped.succeeded());

            coordinator.start();
            assertEquals(2, writes.size());
            writes.get(0).complete(known());
            assertEquals(0, missing.get());

            writes.get(1).complete(known());
            assertEquals(1, missing.get());
        }

        @Test
        @DisplayName("an answer to a write sent before a given-up removal landed reports nothing")
        void answerOverlappingLateRemovalReportsNothing() {
            heartbeatsSucceed();
            Promise<Void> removal = Promise.promise();
            when(repository.findByLockedBy(SELF)).thenReturn(Future.succeededFuture(List.of()));
            when(repository.removeServer(SELF)).thenReturn(removal.future());
            coordinator.start();
            coordinator.stop();
            fireTimers();
            combinedHangs();
            track(token);
            coordinator.start();

            removal.complete();
            writes.get(0).complete(known());

            assertEquals(0, missing.get());
        }

        @Test
        @DisplayName("a stop from a missing callback ends the reports of that answer")
        void stopDuringReportsEndsThem() {
            combinedReturns(known());
            when(repository.findByLockedBy(SELF)).thenReturn(Future.failedFuture("db down"));
            coordinator.trackCronOwner("job", token, () -> false, () -> coordinator.stop());
            track(UUID.randomUUID());

            coordinator.start();

            assertEquals(0, missing.get());
        }
    }

    // --- Cancellation ---

    @Nested
    @DisplayName("cancelExecution()")
    class CancelExecution {

        @Test
        @DisplayName("cancelExecution publishes event-bus signal and marks execution CANCELLED")
        void cancelPublishesEventAndUpdatesState(Vertx vertx, VertxTestContext ctx) {
            UUID executionId = UUID.randomUUID();
            when(repository.completeExecution(eq(executionId), eq(JobState.CANCELLED), anyString(), any(), any()))
                    .thenReturn(Future.succeededFuture(Optional.empty()));

            // Register a consumer to capture the cancel event
            vertx.eventBus()
                    .consumer(
                            "job.cancel." + executionId,
                            msg -> ctx.verify(() -> {
                                assertEquals("cancel", msg.body());
                                ctx.completeNow();
                            }));

            new JobCoordinator(vertx, repository, JobCoordinatorConfig.builder().build(), SELF)
                    .cancelExecution(executionId)
                    .onFailure(ctx::failNow);
        }

        @Test
        @DisplayName("cancelExecution calls completeExecution with CANCELLED state")
        void cancelCallsCompleteExecution(Vertx vertx) {
            UUID executionId = UUID.randomUUID();
            when(repository.completeExecution(any(), any(), anyString(), any(), any()))
                    .thenReturn(Future.succeededFuture(Optional.empty()));

            assertTrue(new JobCoordinator(
                            vertx, repository, JobCoordinatorConfig.builder().build(), SELF)
                    .cancelExecution(executionId)
                    .succeeded());

            verify(repository).completeExecution(eq(executionId), eq(JobState.CANCELLED), anyString(), any(), any());
        }
    }
}
