// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience;

import static dev.vertique.resilience.ResilienceTestSupport.await;
import static dev.vertique.resilience.ResilienceTestSupport.awaitCondition;
import static dev.vertique.resilience.ResilienceTestSupport.awaitFailure;
import static dev.vertique.resilience.ResilienceTestSupport.flush;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.resilience.exception.ResilienceClosedException;
import dev.vertique.resilience.exception.ResilienceTimeoutException;
import dev.vertique.resilience.spi.ResilienceObserver;
import dev.vertique.resilience.spi.event.AttemptCompleted;
import dev.vertique.resilience.spi.event.AttemptStarted;
import dev.vertique.resilience.spi.event.ExecutionCompleted;
import dev.vertique.resilience.spi.event.ResilienceEvent;
import dev.vertique.resilience.spi.event.TimeoutTriggered;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Proof for the timeout and retry attempt loop's timers and callbacks: close cancels pending timers
 * and a timer that is already due cannot start more work, including after the owning context closed,
 * a fatal error from the retry policy on any attempt settles the execution, completions from other
 * threads are handled on the execution context, timers are cancelled once they are no longer needed,
 * an attempt that timed out can neither decide the result nor time out again, an operation's own
 * timeout counts as its attempt's timeout, and an attempt that ends after the execution settled only
 * reports its end.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class AttemptTimerLifecycleTest {

    private final List<Recorded> events = new CopyOnWriteArrayList<>();
    private final ResilienceObserver recorder = event -> events.add(new Recorded(event, Vertx.currentContext()));

    private Resilience resilience;

    @AfterEach
    void closeRuntime() throws Exception {
        if (resilience != null) {
            await(resilience.close());
        }
    }

    @Test
    @DisplayName("close during a retry delay cancels the delay, and no attempt runs when it would have fired")
    void closeDuringRetryDelayCancelsTheDelay(Vertx vertx) throws Exception {
        // Given a pipeline that retries once after 100 ms and an operation that always fails
        RecordingTimerScheduler timers = new RecordingTimerScheduler(vertx);
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("close-during-delay")
                .retry(retry -> retry.maxRetries(1).backoff(RetryBackoff.fixed(100L)))
                .build();
        AtomicInteger attempts = new AtomicInteger();
        Future<String> result = pipeline.execute(() -> {
            attempts.incrementAndGet();
            return Future.failedFuture(new IllegalStateException("fails"));
        });

        // When the runtime closes while the retry delay is pending on the runtime's timers
        awaitCondition(() -> !timers.started().isEmpty());
        await(resilience.close());

        // Then the execution fails closed, the delay is cancelled, and no attempt runs after it
        assertInstanceOf(ResilienceClosedException.class, awaitFailure(result));
        await(vertx.timer(300L, TimeUnit.MILLISECONDS));
        assertEquals(1, attempts.get(), "close must prevent the scheduled retry attempt");
        assertTrue(timers.cancelled().containsAll(timers.started()), "close must cancel the retry delay");
    }

    @Test
    @DisplayName("a retry delay that is already due when close is requested starts no attempt")
    void dueRetryTimerStartsNoAttemptAfterClose(Vertx vertx) throws Exception {
        // Given a pipeline whose retry delay is waiting on a timer the test fires
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("due-retry-timer")
                .retry(retry -> retry.maxRetries(1).backoff(RetryBackoff.fixed(1_000L)))
                .build();
        AtomicInteger attempts = new AtomicInteger();
        Context context = vertx.getOrCreateContext();
        Future<String> result = executeOn(
                context,
                () -> pipeline.execute(() -> {
                    attempts.incrementAndGet();
                    return Future.failedFuture(new IllegalStateException("fails"));
                }));
        awaitCondition(() -> timers.pendingCount() == 1);

        // When close is requested and the due timer fires before close's own work runs
        runOn(context, () -> {
            resilience.close();
            timers.fireAll();
        });

        // Then the execution fails closed and the operation is not called again
        assertInstanceOf(ResilienceClosedException.class, awaitFailure(result));
        flush(context);
        assertEquals(1, attempts.get(), "a retry timer that fires after close must not start an attempt");
    }

    @Test
    @DisplayName("an attempt timeout that is already due when close is requested reports no timeout")
    void dueTimeoutTimerReportsNoTimeoutAfterClose(Vertx vertx) throws Exception {
        // Given a timeout pipeline whose operation never completes and whose timer the test fires
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("due-timeout-timer")
                .timeout(timeout -> timeout.duration(Duration.ofSeconds(1)))
                .build();
        Context context = vertx.getOrCreateContext();
        Future<String> result = executeOn(
                context, () -> pipeline.execute(() -> Promise.<String>promise().future()));
        awaitCondition(() -> timers.pendingCount() == 1);

        // When close is requested and the due timeout fires before close's own work runs
        runOn(context, () -> {
            resilience.close();
            timers.fireAll();
        });

        // Then close wins: the execution fails closed and no timeout is reported
        assertInstanceOf(ResilienceClosedException.class, awaitFailure(result));
        flush(context);
        assertTrue(
                events.stream().noneMatch(recorded -> recorded.event() instanceof TimeoutTriggered),
                "a timeout that fires after close must not be reported");
    }

    @Test
    @DisplayName("a fatal error from the retry policy on an attempt started by the retry timer settles the execution")
    void fatalErrorOnTimerStartedAttemptSettlesTheExecution(Vertx vertx) throws Exception {
        // When every attempt throws synchronously, the second one started from the retry delay's timer
        assertFatalPolicyErrorSettlesTheExecution(vertx, 2, 1L, () -> {
            throw new IllegalStateException("fails");
        });
    }

    @Test
    @DisplayName("a fatal error from the retry policy after an asynchronous attempt failure settles the execution")
    void fatalErrorAfterAsynchronousFailureSettlesTheExecution(Vertx vertx) throws Exception {
        // When every attempt fails later, from a timer of its own
        assertFatalPolicyErrorSettlesTheExecution(vertx, 2, 0L, () -> {
            Promise<String> outcome = Promise.promise();
            vertx.setTimer(1L, ignored -> outcome.fail(new IllegalStateException("fails")));
            return outcome.future();
        });
    }

    @Test
    @DisplayName("a retry whose operation completes on another thread runs its callbacks on the execution context")
    void retryHandlesForeignCompletionOnTheExecutionContext(Vertx vertx) throws Exception {
        assertCallbacksStayOnTheExecutionContext(vertx, false);
    }

    @Test
    @DisplayName(
            "a timed retry whose operation completes on another thread runs its callbacks on the execution context")
    void timedRetryHandlesForeignCompletionOnTheExecutionContext(Vertx vertx) throws Exception {
        assertCallbacksStayOnTheExecutionContext(vertx, true);
    }

    @Test
    @DisplayName("an operation that fails after close reports its attempt's end and leads to no retry decision")
    void lateCompletionAfterCloseIsIgnored(Vertx vertx) throws Exception {
        // Given a retry pipeline whose operation is still running
        resilience = Resilience.create(vertx, Set.of(recorder));
        AtomicInteger policyCalls = new AtomicInteger();
        ResiliencePipeline pipeline = resilience
                .pipeline("late-completion")
                .retry(retry -> retry.maxRetries(1)
                        .backoff(RetryBackoff.fixed(0L))
                        .fallbackPolicy((error, count) -> {
                            policyCalls.incrementAndGet();
                            return true;
                        }))
                .build();
        Promise<String> inFlight = Promise.promise();
        Context context = vertx.getOrCreateContext();
        Future<String> result = executeOn(context, () -> pipeline.execute(inFlight::future));
        awaitCondition(() -> events.stream().anyMatch(recorded -> recorded.event() instanceof AttemptStarted));

        // When the runtime closes and the operation then fails
        await(resilience.close());
        assertInstanceOf(ResilienceClosedException.class, awaitFailure(result));
        flush(context);
        int settledEvents = events.size();
        assertInstanceOf(ExecutionCompleted.class, events.get(settledEvents - 1).event());
        runOn(context, () -> inFlight.fail(new IllegalStateException("late")));
        flush(context);

        // Then only the attempt's end is reported after the execution completed, and no retry is decided
        List<ResilienceEvent> late = events.subList(settledEvents, events.size()).stream()
                .map(Recorded::event)
                .toList();
        assertEquals(1, late.size(), () -> "late events " + late);
        assertInstanceOf(AttemptCompleted.class, late.get(0));
        assertEquals(0, policyCalls.get(), "a late failure must not be evaluated for retry");
    }

    @Test
    @DisplayName("a timed attempt that fails cancels its timeout before the retry delay starts")
    void failedTimedAttemptCancelsItsTimeout(Vertx vertx) throws Exception {
        // Given a timed retry pipeline whose timers the test controls
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("timed-attempt-fails")
                .timeout(timeout -> timeout.duration(Duration.ofSeconds(1)))
                .retry(retry -> retry.maxRetries(1).backoff(RetryBackoff.fixed(1_000L)))
                .build();
        Context context = vertx.getOrCreateContext();

        // When the first attempt fails before its timeout
        Future<String> result = executeOn(
                context, () -> pipeline.execute(() -> Future.failedFuture(new IllegalStateException("fails"))));

        // Then only the retry delay is pending: the attempt's own timeout was cancelled
        awaitCondition(() -> timers.cancelled().size() == 1);
        flush(context);
        assertEquals(1, timers.pendingCount(), "only the retry delay may be pending");
        assertFalse(result.isComplete());
    }

    @Test
    @DisplayName("cancelling an execution cancels its pending retry delay")
    void cancellationCancelsThePendingRetryDelay(Vertx vertx) throws Exception {
        // Given a retry pipeline waiting on its retry delay
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("cancel-retry-delay")
                .retry(retry -> retry.maxRetries(1).backoff(RetryBackoff.fixed(1_000L)))
                .build();
        ResilienceCancellation cancellation = ResilienceCancellation.create();
        IllegalStateException reason = new IllegalStateException("stop");
        Context context = vertx.getOrCreateContext();
        Future<String> result = executeOn(
                context,
                () -> pipeline.execute(() -> Future.failedFuture(new IllegalStateException("fails")), cancellation));
        awaitCondition(() -> timers.pendingCount() == 1);

        // When the caller cancels the execution
        cancellation.cancel(reason);

        // Then the execution fails with the reason and the retry delay is cancelled
        assertSame(reason, awaitFailure(result));
        flush(context);
        assertEquals(0, timers.pendingCount(), "cancellation must cancel the retry delay");
    }

    @Test
    @DisplayName("a fatal error from the retry policy on the first attempt settles the execution")
    void fatalErrorOnTheFirstAttemptSettlesTheExecution(Vertx vertx) throws Exception {
        // When the first attempt throws synchronously while the execution starts
        assertFatalPolicyErrorSettlesTheExecution(vertx, 1, 0L, () -> {
            throw new IllegalStateException("fails");
        });
    }

    @Test
    @DisplayName("a timed-out attempt that later succeeds does not end the execution while its retry is pending")
    void lateSuccessOfATimedOutAttemptDoesNotEndTheExecution(Vertx vertx) throws Exception {
        // Given a timed retry pipeline whose first attempt timed out and whose retry delay is pending
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        Promise<String> first = Promise.promise();
        Context context = vertx.getOrCreateContext();
        Future<String> result = executeOn(context, () -> timedRetryPipeline("late-success")
                .execute(attemptsReturning(first.future(), Future.succeededFuture("second"))));
        timeOutFirstAttempt(context, timers);

        // When the timed-out attempt succeeds after all
        runOn(context, () -> first.complete("late"));
        flush(context);

        // Then the execution keeps waiting for its retry, which decides the result
        assertFalse(result.isComplete(), "a timed-out attempt must not decide the result");
        runOn(context, timers::fireAll);
        assertEquals("second", await(result));
    }

    @Test
    @DisplayName("a timed-out attempt that later reports a timeout of its own schedules no second retry")
    void lateTimeoutOfATimedOutAttemptSchedulesNoSecondRetry(Vertx vertx) throws Exception {
        // Given a timed retry pipeline whose first attempt timed out and whose retry delay is pending
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        Promise<String> first = Promise.promise();
        Context context = vertx.getOrCreateContext();
        Future<String> result = executeOn(context, () -> timedRetryPipeline("late-timeout")
                .execute(attemptsReturning(first.future(), Future.succeededFuture("second"))));
        timeOutFirstAttempt(context, timers);

        // When the timed-out attempt then fails with a timeout of its own
        runOn(context, () -> first.fail(new TimeoutException("late")));
        flush(context);

        // Then the attempt's timeout is reported once and only the one retry delay is pending
        assertEquals(1, countOf(TimeoutTriggered.class), "the attempt timed out once");
        assertEquals(1, timers.pendingCount(), "only the first retry delay may be pending");
        runOn(context, timers::fireAll);
        assertEquals("second", await(result));
    }

    @Test
    @DisplayName("an operation that fails with a timeout under a timeout concern reports its attempt's timeout")
    void supplierTimeoutIsReportedAsTheAttemptTimeout(Vertx vertx) throws Exception {
        // Given a timeout pipeline whose own timer the test never fires
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("supplier-timeout")
                .timeout(timeout -> timeout.duration(Duration.ofSeconds(1)))
                .build();
        Context context = vertx.getOrCreateContext();

        // When the operation fails with a timeout
        Future<String> result =
                executeOn(context, () -> pipeline.execute(() -> Future.failedFuture(new TimeoutException("io"))));

        // Then the execution fails with the pipeline's timeout and the attempt reports a timeout
        assertInstanceOf(ResilienceTimeoutException.class, awaitFailure(result));
        flush(context);
        assertEquals(1, countOf(TimeoutTriggered.class), "the attempt must report its timeout");
    }

    @Test
    @DisplayName("an operation that throws a timeout under a timeout concern fails with the pipeline's timeout")
    void thrownSupplierTimeoutFailsWithThePipelinesTimeout(Vertx vertx) throws Exception {
        // Given a timeout pipeline whose own timer the test never fires
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("thrown-supplier-timeout")
                .timeout(timeout -> timeout.duration(Duration.ofSeconds(1)))
                .build();
        Context context = vertx.getOrCreateContext();

        // When the operation throws a timeout instead of returning a future
        Future<String> result = executeOn(
                context,
                () -> pipeline.execute(() -> {
                    throw io.vertx.circuitbreaker.TimeoutException.INSTANCE;
                }));

        // Then the execution fails with the pipeline's timeout
        assertInstanceOf(ResilienceTimeoutException.class, awaitFailure(result));
    }

    @Test
    @DisplayName("cancelling an execution cancels the running attempt's timeout")
    void cancellationCancelsTheRunningAttemptsTimeout(Vertx vertx) throws Exception {
        // Given a timeout pipeline whose operation never completes
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of(recorder));
        ResiliencePipeline pipeline = resilience
                .pipeline("cancel-attempt-timeout")
                .timeout(timeout -> timeout.duration(Duration.ofSeconds(1)))
                .build();
        ResilienceCancellation cancellation = ResilienceCancellation.create();
        IllegalStateException reason = new IllegalStateException("stop");
        Context context = vertx.getOrCreateContext();
        Future<String> result = executeOn(
                context, () -> pipeline.execute(() -> Promise.<String>promise().future(), cancellation));
        awaitCondition(() -> timers.pendingCount() == 1);

        // When the caller cancels the execution
        cancellation.cancel(reason);

        // Then the execution fails with the reason and the attempt's timeout is cancelled
        assertSame(reason, awaitFailure(result));
        flush(context);
        assertEquals(0, timers.pendingCount(), "cancellation must cancel the attempt's timeout");
    }

    @Test
    @DisplayName("a retry delay that fires after the owning context closed starts no attempt and fails closed")
    void retryDelayAfterTheContextClosedFailsClosed(Vertx vertx) throws Exception {
        // Given an execution bound to an open context and waiting on its retry delay
        ManualTimerScheduler timers = new ManualTimerScheduler();
        resilience = new Resilience(vertx, timers, () -> 0.5d, Set.of());
        AtomicBoolean contextOpen = new AtomicBoolean(true);
        AtomicInteger attempts = new AtomicInteger();
        RetryConfig retry = RetryConfig.builder()
                .maxRetries(1)
                .backoff(RetryBackoff.fixed(1_000L))
                .build();
        Context context = vertx.getOrCreateContext();
        Future<String> result = executeOn(
                context,
                () -> resilience.executeTimeoutRetry(
                        ResilienceIdentity.applicationOperationKey("context-closed"),
                        null,
                        retry,
                        () -> {
                            attempts.incrementAndGet();
                            return Future.failedFuture(new IllegalStateException("fails"));
                        },
                        null,
                        contextOpen::get,
                        null));
        awaitCondition(() -> timers.pendingCount() == 1);

        // When the context closes and the retry delay fires
        contextOpen.set(false);
        runOn(context, timers::fireAll);

        // Then the execution fails closed without another attempt
        assertInstanceOf(ResilienceClosedException.class, awaitFailure(result));
        assertEquals(1, attempts.get(), "no attempt may start after the context closed");
    }

    private ResiliencePipeline timedRetryPipeline(String name) {
        return resilience
                .pipeline(name)
                .timeout(timeout -> timeout.duration(Duration.ofSeconds(1)))
                .retry(retry -> retry.maxRetries(1).backoff(RetryBackoff.fixed(1_000L)))
                .build();
    }

    @SafeVarargs
    private static Supplier<Future<String>> attemptsReturning(Future<String>... outcomes) {
        AtomicInteger attempt = new AtomicInteger();
        return () -> outcomes[attempt.getAndIncrement()];
    }

    /** Fires the first attempt's timeout and waits until only the retry delay is pending. */
    private void timeOutFirstAttempt(Context context, ManualTimerScheduler timers) throws Exception {
        awaitCondition(() -> timers.pendingCount() == 1);
        runOn(context, timers::fireAll);
        flush(context);
        assertEquals(1, countOf(TimeoutTriggered.class), "the first attempt timed out");
        assertEquals(1, timers.pendingCount(), "the retry delay is pending");
    }

    private long countOf(Class<? extends ResilienceEvent> type) {
        return events.stream()
                .filter(recorded -> type.isInstance(recorded.event()))
                .count();
    }

    private void assertFatalPolicyErrorSettlesTheExecution(
            Vertx vertx, int fatalCall, long retryDelayMs, Supplier<Future<String>> operation) throws Exception {
        // Given a pipeline whose retry policy throws a fatal error when asked about the given failure
        resilience = Resilience.create(vertx, Set.of(recorder));
        FatalFailure fatal = new FatalFailure();
        AtomicInteger policyCalls = new AtomicInteger();
        ResiliencePipeline pipeline = resilience
                .pipeline("fatal-on-retry")
                .retry(retry -> retry.maxRetries(2)
                        .backoff(RetryBackoff.fixed(retryDelayMs))
                        .fallbackPolicy((error, count) -> {
                            if (policyCalls.incrementAndGet() == fatalCall) {
                                throw fatal;
                            }
                            return true;
                        }))
                .build();
        AtomicReference<Throwable> observed = new AtomicReference<>();
        CountDownLatch handled = new CountDownLatch(1);
        Context context = vertx.getOrCreateContext();
        context.exceptionHandler(error -> {
            observed.set(error);
            handled.countDown();
        });

        Future<String> result = executeOn(context, () -> pipeline.execute(operation));

        // Then the execution fails with the fatal error, the context sees it, and close completes
        assertSame(fatal, awaitFailure(result));
        assertTrue(handled.await(10, TimeUnit.SECONDS));
        assertSame(fatal, observed.get());
        await(resilience.close());
    }

    private void assertCallbacksStayOnTheExecutionContext(Vertx vertx, boolean timed) throws Exception {
        // Given a retry pipeline, optionally timed, whose policy and backoff record where they run
        resilience = Resilience.create(vertx, Set.of(recorder));
        List<Context> callbackContexts = new CopyOnWriteArrayList<>();
        ResiliencePipeline.Builder builder = resilience
                .pipeline(timed ? "foreign-timed" : "foreign-retry")
                .retry(retry -> retry.maxRetries(1)
                        .backoff(RetryBackoff.custom(retryCount -> {
                            callbackContexts.add(Vertx.currentContext());
                            return 0L;
                        }))
                        .fallbackPolicy((error, count) -> {
                            callbackContexts.add(Vertx.currentContext());
                            return true;
                        }));
        if (timed) {
            builder.timeout(timeout -> timeout.duration(Duration.ofSeconds(5)));
        }
        ResiliencePipeline pipeline = builder.build();
        ExecutorService foreign = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger attempts = new AtomicInteger();
            Supplier<Future<String>> operation = () -> {
                Promise<String> outcome = Promise.promise();
                int attempt = attempts.incrementAndGet();
                foreign.execute(() -> {
                    if (attempt == 1) {
                        outcome.fail(new IllegalStateException("first"));
                    } else {
                        outcome.complete("done");
                    }
                });
                return outcome.future();
            };
            Context context = vertx.getOrCreateContext();
            AtomicReference<Context> resultContext = new AtomicReference<>();

            // When the first attempt fails and the second succeeds, both on a thread outside Vert.x
            Future<String> result = executeOn(context, () -> pipeline.execute(operation)
                    .onComplete(ignored -> resultContext.set(Vertx.currentContext())));

            // Then the result, the retry callbacks and every event are on the execution context
            assertEquals("done", await(result));
            awaitCondition(() -> resultContext.get() != null);
            assertSame(context, resultContext.get());
            assertEquals(2, callbackContexts.size());
            assertTrue(callbackContexts.stream().allMatch(callback -> callback == context), "retry callbacks");
            assertFalse(events.isEmpty());
            for (Recorded recorded : events) {
                assertSame(context, recorded.context(), () -> "event " + recorded.event());
            }
        } finally {
            foreign.shutdownNow();
        }
    }

    private static <T> Future<T> executeOn(Context context, Supplier<Future<T>> call) throws Exception {
        CompletableFuture<Future<T>> submitted = new CompletableFuture<>();
        context.runOnContext(ignored -> submitted.complete(call.get()));
        return submitted.get(10, TimeUnit.SECONDS);
    }

    private static void runOn(Context context, Runnable action) throws Exception {
        CompletableFuture<Void> done = new CompletableFuture<>();
        context.runOnContext(ignored -> {
            action.run();
            done.complete(null);
        });
        done.get(10, TimeUnit.SECONDS);
    }

    private record Recorded(ResilienceEvent event, Context context) {}

    private static final class FatalFailure extends VirtualMachineError {}
}
