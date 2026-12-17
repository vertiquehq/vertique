// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.eventbus.EventBusClient;
import dev.vertique.core.eventbus.EventBusExceptionMapper;
import dev.vertique.job.CronJobSchedule;
import dev.vertique.job.CronRepository;
import dev.vertique.job.CronRepository.TickOutcome;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.services.ServiceTargetResolver;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests the ordinary (unmanaged) election of a {@code SINGLE_INSTANCE} tick: the scheduler's two-second deadline on
 * {@link CronRepository#electTick}, and the handling of election and recovery-read answers that a custom repository
 * completes on a context other than the scheduler's.
 *
 * <p>Tick timers are captured and fired by the test. Every activation is refused, so an {@code activate} call is the
 * evidence of a dispatch and nothing is ever sent.
 */
@DisplayName("Ordinary single-instance election")
@ExtendWith(VertxExtension.class)
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class OrdinaryElectionTest {

    private static final String JOB = "ordinary-job";
    private static final String ADDRESS = "test.ordinary";
    /** Identifies the scheduler's tick timers among all timers armed through its Vert.x. */
    private static final long TICK_DELAY_MS = 7_654_321L;

    private record Election(JobExecution execution, Context context) {
        UUID id() {
            return execution.id();
        }
    }

    private record Activation(UUID id, Context context) {}

    private Vertx vertx;
    /** The scheduler's lifecycle context. */
    private Context owner;
    /** A context on another event loop, on which the repository completes its held answers. */
    private Context foreign;

    private CronRepository repository;
    private CronScheduler scheduler;
    private final AtomicReference<Handler<Long>> nextTick = new AtomicReference<>();
    private final Queue<Future<TickOutcome>> answers = new ConcurrentLinkedQueue<>();
    private final Queue<Future<Optional<CronJobSchedule>>> reads = new ConcurrentLinkedQueue<>();
    private final List<Election> elections = new CopyOnWriteArrayList<>();
    private final List<Activation> activations = new CopyOnWriteArrayList<>();
    private final List<UUID> revoked = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp(Vertx injected) throws Exception {
        vertx = injected;
        owner = contextFromNewThread();
        Thread ownerThread = on(owner, Thread::currentThread);
        for (int i = 0; i < 64 && foreign == null; i++) {
            Context candidate = contextFromNewThread();
            if (on(candidate, Thread::currentThread) != ownerThread) {
                foreign = candidate;
            }
        }
        assertTrue(foreign != null, "a second event loop is required");

        repository = mock(CronRepository.class);
        when(repository.electTick(any(JobExecution.class))).thenAnswer(call -> {
            elections.add(new Election(call.getArgument(0), Vertx.currentContext()));
            Future<TickOutcome> scripted = answers.poll();
            return scripted != null ? scripted : Future.succeededFuture(TickOutcome.LOST);
        });
        when(repository.findSchedule(anyString())).thenAnswer(call -> {
            Future<Optional<CronJobSchedule>> scripted = reads.poll();
            return scripted != null ? scripted : Future.succeededFuture(Optional.empty());
        });
        when(repository.activate(anyString(), any())).thenAnswer(call -> {
            activations.add(new Activation(call.getArgument(1), Vertx.currentContext()));
            return Future.succeededFuture(false);
        });
        when(repository.revoke(anyString(), any())).thenAnswer(call -> {
            revoked.add(call.getArgument(1));
            return Future.succeededFuture();
        });
        when(repository.release(anyString(), any())).thenReturn(Future.succeededFuture());
        when(repository.updateScheduleFireTimes(anyString(), any(), any())).thenReturn(Future.succeededFuture());

        JobRepository jobs = mock(JobRepository.class);
        when(jobs.saveLogs(any(), any())).thenReturn(Future.succeededFuture());
        when(jobs.completeExecution(any(), any(), any(), any(), any()))
                .thenReturn(Future.succeededFuture(Optional.empty()));

        Vertx timers = mock(Vertx.class, delegatesTo(vertx));
        doAnswer(call -> {
                    nextTick.set(call.getArgument(1));
                    return -2L;
                })
                .when(timers)
                .setTimer(eq(TICK_DELAY_MS), any());
        AtomicInteger plans = new AtomicInteger();
        scheduler = new CronScheduler(
                timers,
                Set.of(),
                jobs,
                repository,
                mock(ServiceTargetResolver.class),
                new EventBusClient(vertx, new EventBusExceptionMapper()),
                10,
                0L,
                0L,
                DispatchEnvelopeBuilder.forTesting(),
                (job, previous, now) ->
                        new CronTickPlanner.Tick(now.plusSeconds(3600L + plans.incrementAndGet()), TICK_DELAY_MS),
                "test-node");
        scheduler.enableOwnershipRecovery(listener -> () -> {}, true, 120_000L);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (scheduler != null) {
            on(owner, scheduler::stop).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Nested
    @DisplayName("deadline")
    class Deadline {

        @Test
        @DisplayName("a hung election is revoked after two seconds, dispatches nothing, and the next tick elects")
        void hungElectionIsRevokedAndTheNextTickElects() throws Exception {
            hold();
            start(MisfirePolicy.SKIP);
            long before = System.nanoTime();
            fireTick();
            assertEquals(1, elections.size());
            UUID unknown = elections.get(0).id();

            fireTick();
            assertEquals(1, elections.size(), "the guard is held while the election is within its deadline");

            eventually(() -> revoked.contains(unknown), "the hung election's reservation was not revoked");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before);
            assertTrue(elapsedMs >= 1_900L, "revoked before the deadline, after " + elapsedMs + "ms");
            drain();
            assertEquals(1, elections.size(), "an unknown election is not retried");
            assertTrue(activations.isEmpty());
            verify(repository, never()).release(anyString(), any());

            fireTick();
            assertEquals(2, elections.size(), "the next tick must be able to elect");
            assertNotEquals(unknown, elections.get(1).id());
        }

        @Test
        @DisplayName("a win answered after the deadline is revoked again, not sent, and leaves the next guard held")
        void lateWinIsRevokedAgainAndNotDispatched() throws Exception {
            Promise<TickOutcome> late = hold();
            start(MisfirePolicy.SKIP);
            fireTick();
            UUID unknown = elections.get(0).id();
            eventually(() -> revoked.contains(unknown), "the hung election's reservation was not revoked");
            drain();
            assertEquals(1, Collections.frequency(revoked, unknown));

            hold();
            fireTick();
            assertEquals(2, elections.size());

            run(foreign, () -> late.complete(TickOutcome.ELECTED));
            eventually(() -> Collections.frequency(revoked, unknown) == 2, "a late win must be revoked again");
            drain();
            assertTrue(activations.isEmpty());

            fireTick();
            assertEquals(2, elections.size(), "a late win must not clear the newer election's guard");
        }

        @Test
        @DisplayName("a failure answered after the deadline leaves the newer election's guard held")
        void lateFailureLeavesTheNextElectionsGuard() throws Exception {
            Promise<TickOutcome> late = hold();
            start(MisfirePolicy.SKIP);
            fireTick();
            UUID unknown = elections.get(0).id();
            eventually(() -> revoked.contains(unknown), "the hung election's reservation was not revoked");
            drain();

            hold();
            fireTick();
            assertEquals(2, elections.size());

            run(foreign, () -> late.fail(new IllegalStateException("connection lost")));
            drain();

            fireTick();
            assertEquals(2, elections.size(), "a late failure must not clear the newer election's guard");
            assertTrue(activations.isEmpty());
        }

        @Test
        @DisplayName("a hung election of a missed fire is not retried, and a later timer tick can elect")
        void hungRecoveryElectionIsNotRetried() throws Exception {
            hold();
            reads.add(Future.succeededFuture(Optional.of(oneMissedFire())));
            start(MisfirePolicy.FIRE_NOW);
            eventually(() -> elections.size() == 1, "the missed fire was not elected");
            UUID unknown = elections.get(0).id();

            eventually(() -> revoked.contains(unknown), "the hung election's reservation was not revoked");
            // Several of recovery's initial retry delays, so a wrongly deferred fire would have come back.
            Thread.sleep(600);
            drain();
            assertEquals(1, elections.size(), "an unknown election is not retried");
            assertTrue(activations.isEmpty());

            fireTick();
            assertEquals(2, elections.size());
        }
    }

    @Nested
    @DisplayName("answers completed off the scheduler's context")
    class OffContext {

        @Test
        @DisplayName("a win is dispatched on the scheduler's context")
        void winIsDispatchedOnTheSchedulerContext() throws Exception {
            Promise<TickOutcome> answer = hold();
            start(MisfirePolicy.SKIP);
            fireTick();
            UUID won = elections.get(0).id();

            run(foreign, () -> answer.complete(TickOutcome.ELECTED));

            eventually(() -> !activations.isEmpty(), "the won tick was not dispatched");
            drain();
            assertEquals(List.of(new Activation(won, owner)), List.copyOf(activations));
        }

        @Test
        @DisplayName("a failure changes no guard until the scheduler's context handles it")
        void failureFreesTheGuardOnlyOnceHandled() throws Exception {
            Promise<TickOutcome> answer = hold();
            start(MisfirePolicy.SKIP);
            fireTick();
            UUID failed = elections.get(0).id();

            arriveAheadOf(() -> answer.fail(new IllegalStateException("connection lost")), () -> {
                tickNow();
                assertEquals(1, elections.size(), "the guard was released off the scheduler's context");
            });

            assertTrue(revoked.contains(failed));
            fireTick();
            assertEquals(2, elections.size(), "the handled failure must free the guard");
            assertTrue(activations.isEmpty());
        }

        @Test
        @DisplayName("a win that arrived before a restart but is handled after it is revoked and not dispatched")
        void winHandledAfterRestartIsNotDispatched() throws Exception {
            Promise<TickOutcome> answer = hold();
            start(MisfirePolicy.SKIP);
            fireTick();
            UUID stale = elections.get(0).id();

            arriveAheadOf(() -> answer.complete(TickOutcome.ELECTED), () -> restartNow(MisfirePolicy.SKIP));

            eventually(() -> revoked.contains(stale), "the stale win was not revoked");
            drain();
            assertTrue(activations.isEmpty());
        }

        @Test
        @DisplayName("a failure that arrived before a restart but is handled after it leaves the new start's guard")
        void failureHandledAfterRestartLeavesTheNewGuard() throws Exception {
            Promise<TickOutcome> answer = hold();
            start(MisfirePolicy.SKIP);
            fireTick();
            UUID stale = elections.get(0).id();

            arriveAheadOf(() -> answer.fail(new IllegalStateException("connection lost")), () -> {
                restartNow(MisfirePolicy.SKIP);
                hold();
                tickNow();
                assertEquals(2, elections.size());
            });

            eventually(() -> revoked.contains(stale), "the failed election was not revoked");
            fireTick();
            assertEquals(2, elections.size(), "a stale failure must not clear the new start's guard");
        }

        @Test
        @DisplayName("a schedule read for recovery elects its missed fire on the scheduler's context")
        void recoveryReadElectsOnTheSchedulerContext() throws Exception {
            Promise<Optional<CronJobSchedule>> read = holdRead();
            start(MisfirePolicy.FIRE_NOW);

            run(foreign, () -> read.complete(Optional.of(oneMissedFire())));

            eventually(() -> elections.size() == 1, "the missed fire was not elected");
            assertSame(owner, elections.get(0).context());
        }

        @Test
        @DisplayName("a schedule read that arrived before a restart but is handled after it elects nothing")
        void recoveryReadHandledAfterRestartElectsNothing() throws Exception {
            Promise<Optional<CronJobSchedule>> read = holdRead();
            start(MisfirePolicy.FIRE_NOW);

            arriveAheadOf(() -> read.complete(Optional.of(oneMissedFire())), () -> restartNow(MisfirePolicy.FIRE_NOW));

            assertTrue(elections.isEmpty());
            assertTrue(activations.isEmpty());
        }

        @Test
        @DisplayName("a timely not-ready answer retries the same missed fire on the scheduler's context")
        void timelyNotReadyIsRetriedOnTheSchedulerContext() throws Exception {
            Promise<TickOutcome> first = hold();
            answers.add(Future.succeededFuture(TickOutcome.ELECTED));
            reads.add(Future.succeededFuture(Optional.of(oneMissedFire())));
            start(MisfirePolicy.FIRE_NOW);
            eventually(() -> elections.size() == 1, "the missed fire was not elected");

            run(foreign, () -> first.complete(TickOutcome.NOT_READY));

            eventually(() -> elections.size() == 2 && activations.size() == 1, "the missed fire was not retried");
            Election refused = elections.get(0);
            Election retry = elections.get(1);
            assertEquals(refused.execution().scheduledAt(), retry.execution().scheduledAt());
            assertNotEquals(refused.id(), retry.id());
            assertSame(owner, retry.context());
            assertEquals(List.of(new Activation(retry.id(), owner)), List.copyOf(activations));
            assertFalse(revoked.contains(refused.id()));
        }

        @Test
        @DisplayName("a timely not-ready answer handed to the scheduler after the deadline retries the same fire")
        void timelyNotReadySurvivesADelayedHandoff() throws Exception {
            Promise<TickOutcome> first = hold();
            answers.add(Future.succeededFuture(TickOutcome.ELECTED));
            reads.add(Future.succeededFuture(Optional.of(oneMissedFire())));
            start(MisfirePolicy.FIRE_NOW);
            eventually(() -> elections.size() == 1, "the missed fire was not elected");

            CountDownLatch occupied = new CountDownLatch(1);
            CountDownLatch queued = new CountDownLatch(1);
            CountDownLatch delayed = new CountDownLatch(3);
            owner.runOnContext(ignored -> {
                occupied.countDown();
                awaitQuietly(queued);
            });
            assertTrue(occupied.await(5, TimeUnit.SECONDS), "the scheduler's event loop was not occupied");
            try {
                // Over two seconds in total, in tasks that each stay well under the blocked-thread threshold.
                for (int i = 0; i < 3; i++) {
                    owner.runOnContext(ignored -> {
                        sleepQuietly(720L);
                        delayed.countDown();
                    });
                }
                // Answered in time. Its handoff is queued behind the delaying tasks.
                run(foreign, () -> first.complete(TickOutcome.NOT_READY));
            } finally {
                queued.countDown();
            }
            assertTrue(delayed.await(10, TimeUnit.SECONDS), "the delaying tasks did not run");

            eventually(() -> elections.size() == 2 && activations.size() == 1, "the missed fire was not retried");
            Election refused = elections.get(0);
            Election retry = elections.get(1);
            assertEquals(refused.execution().scheduledAt(), retry.execution().scheduledAt());
            assertNotEquals(refused.id(), retry.id());
            assertEquals(List.of(new Activation(retry.id(), owner)), List.copyOf(activations));
            assertFalse(revoked.contains(refused.id()));
        }
    }

    @Nested
    @DisplayName("answers already completed on the scheduler's context")
    class Completed {

        @Test
        @DisplayName("a win is dispatched before the tick returns")
        void winIsDispatchedInline() throws Exception {
            answers.add(Future.succeededFuture(TickOutcome.ELECTED));
            start(MisfirePolicy.SKIP);

            run(owner, () -> {
                tickNow();
                assertEquals(1, activations.size());
            });
        }

        @Test
        @DisplayName("a failure frees the guard before the tick returns")
        void failureFreesTheGuardInline() throws Exception {
            answers.add(Future.failedFuture(new IllegalStateException("connection lost")));
            start(MisfirePolicy.SKIP);

            run(owner, () -> {
                tickNow();
                assertEquals(List.of(elections.get(0).id()), List.copyOf(revoked));
                tickNow();
                assertEquals(2, elections.size());
            });
        }
    }

    // --- Scheduler control ---

    private void start(MisfirePolicy policy) throws Exception {
        run(owner, () -> startNow(policy));
    }

    /** Must run on {@link #owner}. */
    private void startNow(MisfirePolicy policy) {
        scheduler.register(new CronJobDefinition(
                JOB,
                new CronExpression("0 0 * * * *"),
                new CronTargetReference.EventBusTarget(ADDRESS),
                ADDRESS,
                ExecutionMode.SINGLE_INSTANCE,
                ZoneId.of("UTC"),
                null,
                OverlapPolicy.SKIP,
                true,
                Map.of(),
                policy));
        assertTrue(scheduler.start().succeeded());
    }

    /** Must run on {@link #owner}. */
    private void restartNow(MisfirePolicy policy) {
        scheduler.stop();
        startNow(policy);
    }

    /** Fires the armed tick timer. Must run on {@link #owner}. */
    private void tickNow() {
        nextTick.get().handle(0L);
    }

    private void fireTick() throws Exception {
        run(owner, this::tickNow);
    }

    private Promise<TickOutcome> hold() {
        Promise<TickOutcome> answer = Promise.promise();
        answers.add(answer.future());
        return answer;
    }

    private Promise<Optional<CronJobSchedule>> holdRead() {
        Promise<Optional<CronJobSchedule>> read = Promise.promise();
        reads.add(read.future());
        return read;
    }

    private static CronJobSchedule oneMissedFire() {
        return new CronJobSchedule(
                JOB,
                "0 0 * * * *",
                ADDRESS,
                "eventbus:" + ADDRESS,
                "SINGLE_INSTANCE",
                "UTC",
                true,
                "SKIP",
                true,
                Instant.now().truncatedTo(ChronoUnit.HOURS).minus(1, ChronoUnit.HOURS),
                null,
                null,
                null);
    }

    // --- Context control ---

    /**
     * Runs {@code arrival} on the foreign context while the scheduler's event loop is occupied, then
     * {@code beforeHandoff} on the scheduler's context, ahead of anything the arrival queued there. Returns once that
     * queued work has run.
     */
    private void arriveAheadOf(Runnable arrival, Runnable beforeHandoff) throws Exception {
        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch arrived = new CountDownLatch(1);
        CompletableFuture<Void> ran = new CompletableFuture<>();
        owner.runOnContext(ignored -> {
            occupied.countDown();
            try {
                assertTrue(arrived.await(5, TimeUnit.SECONDS), "the answer did not arrive");
                beforeHandoff.run();
                ran.complete(null);
            } catch (Throwable t) {
                ran.completeExceptionally(t);
            }
        });
        assertTrue(occupied.await(5, TimeUnit.SECONDS), "the scheduler's event loop was not occupied");
        try {
            run(foreign, arrival);
        } finally {
            arrived.countDown();
        }
        ran.get(5, TimeUnit.SECONDS);
        drain();
    }

    /** Waits for work already queued on the scheduler's context, and for one further hop it may queue. */
    private void drain() throws Exception {
        run(owner, () -> {});
        run(owner, () -> {});
    }

    private Context contextFromNewThread() throws Exception {
        CompletableFuture<Context> created = new CompletableFuture<>();
        new Thread(() -> created.complete(vertx.getOrCreateContext())).start();
        return created.get(5, TimeUnit.SECONDS);
    }

    private static <T> T on(Context context, Callable<T> action) throws Exception {
        CompletableFuture<T> result = new CompletableFuture<>();
        context.runOnContext(ignored -> {
            try {
                result.complete(action.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return result.get(5, TimeUnit.SECONDS);
    }

    private static void run(Context context, Runnable action) throws Exception {
        on(context, () -> {
            action.run();
            return null;
        });
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void eventually(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(10);
        }
    }
}
