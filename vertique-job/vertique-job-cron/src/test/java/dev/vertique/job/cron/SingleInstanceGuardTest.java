// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.job.CronRepository;
import dev.vertique.services.dispatch.NonRecoverableDispatchFailure;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/**
 * Race proofs for {@link SingleInstanceGuard}. Every store answer and every unit of work is a promise the test
 * settles, and every timer is held until the test fires it, so each interleaving is exact. Nothing waits on a clock,
 * except the one proof that an answer is judged by elapsed time before its deadline timer has run.
 */
@DisplayName("SingleInstanceGuard")
class SingleInstanceGuardTest {

    private static final String JOB = "owned-job";
    private static final long DEADLINE_MS = 2_000L;

    private final UUID id = UUID.randomUUID();
    private final Timers timers = new Timers();
    private final Promise<Boolean> activation = Promise.promise();
    private final Promise<Object> work = Promise.promise();
    private final AtomicInteger entries = new AtomicInteger();
    private final Supplier<Future<Object>> method = () -> {
        entries.incrementAndGet();
        return work.future();
    };

    private Vertx vertx;
    private CronRepository repository;

    @BeforeEach
    void setUp() {
        vertx = mock(Vertx.class);
        when(vertx.setTimer(anyLong(), any()))
                .thenAnswer(call -> timers.set(call.<Long>getArgument(0), call.<Handler<Long>>getArgument(1)));
        when(vertx.cancelTimer(anyLong())).thenAnswer(call -> timers.cancel(call.<Long>getArgument(0)));
        repository = mock(CronRepository.class);
        when(repository.activate(JOB, id)).thenReturn(activation.future());
        when(repository.release(JOB, id)).thenReturn(Future.succeededFuture());
        when(repository.revoke(JOB, id)).thenReturn(Future.succeededFuture());
    }

    private SingleInstanceGuard guard(boolean serviceTarget) {
        return new SingleInstanceGuard(vertx, repository, JOB, id, serviceTarget);
    }

    private void assertNotReleased() {
        verify(repository, never()).release(JOB, id);
        verify(repository, never()).revoke(JOB, id);
    }

    @Nested
    @DisplayName("service target")
    class ServiceTarget {

        @Test
        @DisplayName("enters only after the activation is confirmed and releases when the method settles")
        void entersAfterActivation() {
            SingleInstanceGuard guard = guard(true);
            Future<Object> result = guard.invoke(method);
            assertEquals(0, entries.get());

            activation.complete(true);
            assertEquals(1, entries.get());
            assertNotReleased();

            work.complete("done");
            assertEquals("done", result.result());
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("a refused activation neither enters nor releases")
        void refusedActivation() {
            Future<Object> result = guard(true).invoke(method);
            activation.complete(false);

            assertInstanceOf(NonRecoverableDispatchFailure.class, result.cause());
            assertEquals(0, entries.get());
            assertNotReleased();
        }

        @Test
        @DisplayName("an unconfirmed activation never enters and releases the possibly running token")
        void unconfirmedActivation() {
            Future<Object> result = guard(true).invoke(method);
            activation.fail("connection reset");

            assertTrue(result.failed());
            assertEquals(0, entries.get());
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("a close that wins against a pending activation prevents entry and releases")
        void closedWhileActivating() {
            SingleInstanceGuard guard = guard(true);
            Future<Object> result = guard.invoke(method);
            guard.close();
            assertNotReleased();

            activation.complete(true);
            assertTrue(result.failed());
            assertEquals(0, entries.get());
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("a timeout, stop or policy reply while the method lives does not release")
        void livingWorkKeepsOwnership() {
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.complete(true);

            guard.close();
            guard.replied();
            guard.close();
            assertNotReleased();

            work.fail("late business failure");
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("a reply without any invocation revokes and refuses a late attempt")
        void replyBeforeInvocation() {
            SingleInstanceGuard guard = guard(true);
            guard.replied();
            verify(repository).revoke(JOB, id);

            assertTrue(guard.invoke(method).failed());
            verify(repository, never()).activate(JOB, id);
            assertEquals(0, entries.get());
        }

        @Test
        @DisplayName("a close before any invocation revokes once and refuses a late attempt")
        void closeBeforeInvocation() {
            SingleInstanceGuard guard = guard(true);
            guard.close();
            guard.close();
            guard.replied();

            assertTrue(guard.invoke(method).failed());
            verify(repository, times(1)).revoke(JOB, id);
            verify(repository, never()).activate(JOB, id);
        }

        @Test
        @DisplayName("a second attempt while the first is activating or running is refused")
        void overlappingAttempts() {
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            assertTrue(guard.invoke(method).failed());

            activation.complete(true);
            assertEquals(
                    "Cron method already invoked, retry refused",
                    guard.invoke(method).cause().getMessage());
            assertEquals(1, entries.get());
            verify(repository, times(1)).activate(JOB, id);
            assertNotReleased();
        }

        @Test
        @DisplayName("a retry after the first attempt failed is refused with that attempt's failure")
        void retryAfterFailure() {
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.complete(true);
            IllegalStateException failure = new IllegalStateException("business failure");
            work.fail(failure);

            assertSame(failure, guard.invoke(method).cause());
            assertEquals(1, entries.get());
            verify(repository, times(1)).activate(JOB, id);
            verify(repository, times(1)).release(JOB, id);
        }

        @Test
        @DisplayName("a synchronous throw from the method releases")
        void synchronousThrow() {
            IllegalStateException failure = new IllegalStateException("thrown");
            Future<Object> result = guard(true).invoke(() -> {
                throw failure;
            });
            activation.complete(true);

            assertSame(failure, result.cause());
            verify(repository).release(JOB, id);
        }
    }

    @Nested
    @DisplayName("event bus target")
    class EventBusTarget {

        private final AtomicInteger sends = new AtomicInteger();
        private final List<Exception> notSent = new ArrayList<>();

        private SingleInstanceGuard activating() {
            SingleInstanceGuard guard = guard(false);
            guard.activateThenSend(sends::incrementAndGet, notSent::add);
            return guard;
        }

        @Test
        @DisplayName("sends only after the activation is confirmed and releases on the reply")
        void releasesOnReply() {
            SingleInstanceGuard guard = activating();
            assertEquals(0, sends.get());

            activation.complete(true);
            assertEquals(1, sends.get());
            assertTrue(guard.awaitingReply());

            guard.replied();
            guard.replied();
            assertFalse(guard.awaitingReply());
            verify(repository, times(1)).release(JOB, id);
        }

        @Test
        @DisplayName("a timeout or stop after the send keeps ownership until the late reply")
        void lateReply() {
            SingleInstanceGuard guard = activating();
            activation.complete(true);

            guard.close();
            assertTrue(guard.awaitingReply());
            assertNotReleased();

            guard.replied();
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("a close while the activation is pending prevents the send and releases")
        void closedWhileActivating() {
            SingleInstanceGuard guard = activating();
            guard.close();
            activation.complete(true);

            assertEquals(0, sends.get());
            assertEquals(1, notSent.size());
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("a refused activation sends nothing and releases nothing")
        void refusedActivation() {
            activating();
            activation.complete(false);

            assertEquals(0, sends.get());
            assertEquals(1, notSent.size());
            assertNotReleased();
        }

        @Test
        @DisplayName("an unconfirmed activation sends nothing and releases")
        void unconfirmedActivation() {
            activating();
            activation.fail("timeout");

            assertEquals(0, sends.get());
            assertEquals(1, notSent.size());
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("a send that throws releases and reports the failure")
        void sendThrows() {
            SingleInstanceGuard guard = guard(false);
            IllegalStateException failure = new IllegalStateException("no codec");
            guard.activateThenSend(
                    () -> {
                        throw failure;
                    },
                    notSent::add);
            activation.complete(true);

            assertEquals(List.of(failure), notSent);
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("a service-backed consumer that replies early releases only when its method settles")
        void earlyPolicyReply() {
            SingleInstanceGuard guard = activating();
            activation.complete(true);
            guard.invoke(method);
            assertEquals(1, entries.get());
            verify(repository, times(1)).activate(JOB, id);

            guard.replied();
            assertNotReleased();

            work.complete(null);
            verify(repository, times(1)).release(JOB, id);
        }

        @Test
        @DisplayName("a service-backed consumer cannot enter after the timeout, and its reply releases")
        void lateEntry() {
            SingleInstanceGuard guard = activating();
            activation.complete(true);
            guard.close();

            assertTrue(guard.invoke(method).failed());
            assertEquals(0, entries.get());
            assertNotReleased();

            guard.replied();
            verify(repository).release(JOB, id);
        }

        @Test
        @DisplayName("an invocation before the send permit is refused")
        void invokeBeforePermit() {
            SingleInstanceGuard guard = activating();

            assertTrue(guard.invoke(method).failed());
            assertEquals(0, entries.get());
        }
    }

    @Nested
    @DisplayName("release")
    class Release {

        @Test
        @DisplayName("is retried with the same token until the store confirms it")
        void retried() {
            when(repository.release(JOB, id))
                    .thenReturn(Future.failedFuture("unavailable"))
                    .thenThrow(new IllegalStateException("pool closed"))
                    .thenReturn(Future.succeededFuture());
            SingleInstanceGuard guard = guard(true);
            Future<Object> result = guard.invoke(method);
            activation.complete(true);
            work.complete("done");

            assertEquals("done", result.result(), "the result does not wait for the release");
            assertEquals(1, timers.size());
            timers.fireOnly();
            assertEquals(1, timers.size());
            timers.fireOnly();

            assertTrue(timers.isEmpty());
            verify(repository, times(3)).release(JOB, id);
        }

        @Test
        @DisplayName("keeps retrying after a close and a late reply, without a second release loop")
        void survivesClose() {
            when(repository.release(JOB, id))
                    .thenReturn(Future.failedFuture("unavailable"))
                    .thenReturn(Future.succeededFuture());
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.complete(true);
            work.complete(null);

            guard.close();
            guard.replied();
            verify(repository, times(1)).release(JOB, id);

            timers.fireOnly();
            verify(repository, times(2)).release(JOB, id);
            assertTrue(timers.isEmpty());
        }
    }

    @Nested
    @DisplayName("lost ownership")
    class LostOwnership {

        @Test
        @DisplayName("ends a token that was never activated without writing to the store")
        void beforeActivation() {
            SingleInstanceGuard guard = guard(true);

            assertTrue(guard.ownershipLost());

            assertTrue(guard.workEnded().isComplete());
            assertTrue(guard.settled().isComplete());
            assertTrue(guard.invoke(method).failed());
            assertEquals(0, entries.get());
            assertNotReleased();
        }

        @Test
        @DisplayName("prevents entry under a pending activation, whatever it then answers")
        void whileActivating() {
            SingleInstanceGuard guard = guard(true);
            Future<Object> result = guard.invoke(method);

            assertTrue(guard.ownershipLost());
            assertFalse(guard.workEnded().isComplete());

            activation.complete(true);
            assertTrue(result.failed());
            assertEquals(0, entries.get());
            assertTrue(guard.workEnded().isComplete());
        }

        @Test
        @DisplayName("leaves entered work unfinished until the method settles, then releases only its own token")
        void whileEntered() {
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.complete(true);

            assertTrue(guard.ownershipLost());
            assertFalse(guard.ownershipLost());
            assertFalse(guard.workEnded().isComplete());
            assertNotReleased();

            work.complete("done");
            assertTrue(guard.workEnded().isComplete());
            verify(repository, times(1)).release(JOB, id);
        }

        @Test
        @DisplayName("keeps a sent message outstanding until its reply and refuses a late entry")
        void whileSent() {
            SingleInstanceGuard guard = guard(false);
            guard.activateThenSend(() -> {}, failure -> {});
            activation.complete(true);

            assertTrue(guard.ownershipLost());
            assertTrue(guard.awaitingReply());
            assertTrue(guard.invoke(method).failed());
            assertFalse(guard.workEnded().isComplete());

            guard.replied();
            assertTrue(guard.workEnded().isComplete());
        }

        @Test
        @DisplayName("is not recorded for work that has already ended")
        void afterEnd() {
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.complete(true);
            work.complete("done");

            assertFalse(guard.ownershipLost());
        }
    }

    @Nested
    @DisplayName("settlement")
    class Settlement {

        @Test
        @DisplayName("a token that never reached activation settles on close")
        void neverActivated() {
            SingleInstanceGuard guard = guard(true);
            assertFalse(guard.settled().isComplete());
            guard.close();
            assertTrue(guard.settled().succeeded());
        }

        @Test
        @DisplayName("a definitely refused activation settles")
        void refused() {
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            guard.close();
            assertFalse(guard.settled().isComplete());
            activation.complete(false);
            assertTrue(guard.settled().succeeded());
        }

        @Test
        @DisplayName("running work stays unsettled through close and reply, until its release is confirmed")
        void delayedRelease() {
            Promise<Void> release = Promise.promise();
            when(repository.release(JOB, id)).thenReturn(release.future());
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.complete(true);
            guard.close();
            guard.replied();
            assertFalse(guard.settled().isComplete());

            work.complete(null);
            assertFalse(guard.settled().isComplete());

            release.complete();
            assertTrue(guard.settled().succeeded());
        }

        @Test
        @DisplayName("a failed release settles only when a retry is confirmed")
        void retriedRelease() {
            when(repository.release(JOB, id))
                    .thenReturn(Future.failedFuture("unavailable"))
                    .thenReturn(Future.succeededFuture());
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.fail("commit reply lost");
            assertFalse(guard.settled().isComplete());

            // Both the activation deadline and the failed attempt's deadline are over: only the backoff is left.
            timers.fireOnly();
            assertTrue(guard.settled().succeeded());
            assertTrue(timers.isEmpty());
        }

        @Test
        @DisplayName("a sent message stays unsettled after a stop, until the raw reply releases it")
        void heldReply() {
            SingleInstanceGuard guard = guard(false);
            guard.activateThenSend(() -> {}, failure -> {});
            activation.complete(true);
            guard.close();
            assertFalse(guard.settled().isComplete());
            assertNotReleased();

            guard.replied();
            assertTrue(guard.settled().succeeded());
        }
    }

    @Nested
    @DisplayName("activation deadline")
    class ActivationDeadline {

        private final AtomicInteger sends = new AtomicInteger();
        private final List<Exception> notSent = new ArrayList<>();

        private SingleInstanceGuard sending() {
            SingleInstanceGuard guard = guard(false);
            guard.activateThenSend(sends::incrementAndGet, notSent::add);
            return guard;
        }

        @Test
        @DisplayName("a service activation is watched by one two-second deadline")
        void serviceActivationIsBounded() {
            guard(true).invoke(method);

            assertEquals(List.of(DEADLINE_MS), timers.delays());
        }

        @Test
        @DisplayName("an event bus activation is watched by one two-second deadline")
        void rawActivationIsBounded() {
            sending();

            assertEquals(List.of(DEADLINE_MS), timers.delays());
        }

        @Test
        @DisplayName("an unanswered service activation refuses entry, ends the work and releases the token once")
        void serviceActivationHang() {
            SingleInstanceGuard guard = guard(true);
            Future<Object> result = guard.invoke(method);
            assertNotReleased();

            timers.fire(DEADLINE_MS);

            assertTrue(result.failed());
            assertEquals(0, entries.get());
            assertTrue(guard.workEnded().isComplete());
            verify(repository, times(1)).release(JOB, id);
            assertTrue(guard.settled().succeeded());
            assertTrue(timers.isEmpty());

            assertTrue(guard.invoke(method).failed());
            guard.close();
            guard.replied();
            assertEquals(0, entries.get());
            verify(repository, times(1)).activate(JOB, id);
            verify(repository, times(1)).release(JOB, id);
            verify(repository, never()).revoke(JOB, id);
        }

        @Test
        @DisplayName("an unanswered event bus activation sends nothing, ends the work and releases the token once")
        void rawActivationHang() {
            SingleInstanceGuard guard = sending();
            assertNotReleased();

            timers.fire(DEADLINE_MS);

            assertEquals(0, sends.get());
            assertEquals(1, notSent.size());
            assertFalse(guard.awaitingReply());
            assertTrue(guard.workEnded().isComplete());
            verify(repository, times(1)).release(JOB, id);
            assertTrue(guard.settled().succeeded());
            assertTrue(timers.isEmpty());

            guard.close();
            guard.replied();
            assertEquals(1, notSent.size());
            verify(repository, times(1)).release(JOB, id);
            verify(repository, never()).revoke(JOB, id);
        }

        @Test
        @DisplayName("a close alone waits for a pending service activation, until its deadline ends it")
        void closeWaitsForServiceActivation() {
            SingleInstanceGuard guard = guard(true);
            Future<Object> result = guard.invoke(method);

            guard.close();

            assertNotReleased();
            assertFalse(guard.workEnded().isComplete());
            assertFalse(guard.settled().isComplete());

            timers.fire(DEADLINE_MS);

            assertTrue(result.failed());
            assertEquals(0, entries.get());
            assertTrue(guard.workEnded().isComplete());
            verify(repository, times(1)).release(JOB, id);
            assertTrue(guard.settled().succeeded());
        }

        @Test
        @DisplayName("a close alone waits for a pending event bus activation, until its deadline ends it")
        void closeWaitsForRawActivation() {
            SingleInstanceGuard guard = sending();

            guard.close();

            assertNotReleased();
            assertTrue(notSent.isEmpty());
            assertFalse(guard.workEnded().isComplete());
            assertFalse(guard.settled().isComplete());

            timers.fire(DEADLINE_MS);

            assertEquals(0, sends.get());
            assertEquals(1, notSent.size());
            assertTrue(guard.workEnded().isComplete());
            verify(repository, times(1)).release(JOB, id);
            assertTrue(guard.settled().succeeded());
        }

        @Test
        @DisplayName("a granted activation cancels its deadline")
        void grantCancelsDeadline() {
            guard(true).invoke(method);
            assertEquals(List.of(DEADLINE_MS), timers.delays());

            activation.complete(true);

            assertEquals(1, entries.get());
            assertTrue(timers.isEmpty());
        }

        @Test
        @DisplayName("a refused activation cancels its deadline")
        void refusalCancelsDeadline() {
            guard(true).invoke(method);
            assertEquals(List.of(DEADLINE_MS), timers.delays());

            activation.complete(false);

            assertTrue(timers.isEmpty());
            assertNotReleased();
        }

        @Test
        @DisplayName("a failed activation cancels its deadline")
        void failureCancelsDeadline() {
            guard(true).invoke(method);
            assertEquals(List.of(DEADLINE_MS), timers.delays());

            activation.fail("connection reset");

            assertTrue(timers.isEmpty());
            verify(repository, times(1)).release(JOB, id);
        }

        @Test
        @DisplayName("a running service method is not released, however many deadlines pass")
        void runningServiceMethodOutlivesDeadlines() {
            SingleInstanceGuard guard = guard(true);
            Future<Object> result = guard.invoke(method);
            Handler<Long> deadline = timers.handlerOf(DEADLINE_MS);
            activation.complete(true);
            assertEquals(1, entries.get());

            // The deadline may already have been dispatched when it was cancelled.
            deadline.handle(1L);
            guard.close();
            deadline.handle(1L);
            guard.replied();
            deadline.handle(1L);

            assertTrue(timers.isEmpty(), "nothing is watched while the method runs");
            assertFalse(result.isComplete());
            assertNotReleased();
            assertFalse(guard.workEnded().isComplete());
            assertFalse(guard.settled().isComplete());

            work.complete("done");
            assertEquals("done", result.result());
            verify(repository, times(1)).release(JOB, id);
            assertTrue(guard.settled().succeeded());
        }

        @Test
        @DisplayName("a sent message is not released, however many deadlines pass")
        void sentMessageOutlivesDeadlines() {
            SingleInstanceGuard guard = sending();
            Handler<Long> deadline = timers.handlerOf(DEADLINE_MS);
            activation.complete(true);
            assertEquals(1, sends.get());

            deadline.handle(1L);
            guard.close();
            deadline.handle(1L);
            deadline.handle(1L);

            assertTrue(timers.isEmpty(), "nothing is watched while the reply is outstanding");
            assertTrue(guard.awaitingReply());
            assertTrue(notSent.isEmpty());
            assertNotReleased();
            assertFalse(guard.workEnded().isComplete());
            assertFalse(guard.settled().isComplete());

            guard.replied();
            verify(repository, times(1)).release(JOB, id);
            assertTrue(guard.settled().succeeded());
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        @DisplayName("overdue activation answers cannot authorize entry or confirm release before the timer runs")
        void lateAnswersBeforeTheirTimersRun(boolean granted) throws InterruptedException {
            UUID rawId = UUID.randomUUID();
            Promise<Boolean> rawActivation = Promise.promise();
            Promise<Void> release = Promise.promise();
            when(repository.activate(JOB, rawId)).thenReturn(rawActivation.future());
            when(repository.release(JOB, rawId)).thenReturn(release.future());
            when(repository.release(JOB, id)).thenReturn(release.future());

            SingleInstanceGuard service = guard(true);
            Future<Object> result = service.invoke(method);
            Handler<Long> serviceDeadline = timers.handlerOf(DEADLINE_MS);
            SingleInstanceGuard raw = new SingleInstanceGuard(vertx, repository, JOB, rawId, false);
            raw.activateThenSend(sends::incrementAndGet, notSent::add);
            assertEquals(List.of(DEADLINE_MS, DEADLINE_MS), timers.delays());
            Handler<Long> rawDeadline = timers.live.get(timers.lastId).handler();

            // The guard measures elapsed time, so this is the one real wait. Both activations share it.
            Thread.sleep(DEADLINE_MS + 100);
            activation.complete(granted);
            rawActivation.complete(granted);

            assertInstanceOf(NonRecoverableDispatchFailure.class, result.cause());
            assertEquals(0, entries.get());
            assertEquals(0, sends.get());
            assertEquals(1, notSent.size());
            assertFalse(raw.awaitingReply());
            assertTrue(service.workEnded().isComplete());
            assertTrue(raw.workEnded().isComplete());
            assertFalse(service.settled().isComplete());
            assertFalse(raw.settled().isComplete());
            release.complete();
            assertTrue(service.settled().succeeded());
            assertTrue(raw.settled().succeeded());
            assertTrue(timers.isEmpty());

            // Both timers may already have been dispatched when the answers decided.
            serviceDeadline.handle(1L);
            rawDeadline.handle(2L);

            assertEquals(0, entries.get());
            assertEquals(0, sends.get());
            assertEquals(1, notSent.size());
            assertTrue(timers.isEmpty());
            verify(repository, times(1)).release(JOB, id);
            verify(repository, times(1)).release(JOB, rawId);
            verify(repository, never()).revoke(any(), any());
        }

        @Nested
        @DisplayName("an answer after the deadline, while the release is pending")
        class LateAnswer {

            private final Promise<Void> release = Promise.promise();

            @BeforeEach
            void holdRelease() {
                when(repository.release(JOB, id)).thenReturn(release.future());
            }

            private void assertServiceStaysUnsettled(Runnable answer) {
                SingleInstanceGuard guard = guard(true);
                Future<Object> result = guard.invoke(method);
                timers.fire(DEADLINE_MS);
                assertTrue(result.failed());
                verify(repository, times(1)).release(JOB, id);

                answer.run();

                assertEquals(0, entries.get());
                assertStaysUnsettledUntilReleased(guard);
            }

            private void assertRawStaysUnsettled(Runnable answer) {
                SingleInstanceGuard guard = sending();
                timers.fire(DEADLINE_MS);
                assertEquals(1, notSent.size());
                verify(repository, times(1)).release(JOB, id);

                answer.run();

                assertEquals(0, sends.get());
                assertEquals(1, notSent.size());
                assertFalse(guard.awaitingReply());
                assertStaysUnsettledUntilReleased(guard);
            }

            private void assertStaysUnsettledUntilReleased(SingleInstanceGuard guard) {
                assertFalse(guard.settled().isComplete());
                verify(repository, times(1)).release(JOB, id);
                verify(repository, never()).revoke(JOB, id);
                assertEquals(List.of(DEADLINE_MS), timers.delays(), "only the release attempt is watched");

                release.complete();
                assertTrue(guard.settled().succeeded());
                assertTrue(timers.isEmpty());
            }

            @Test
            @DisplayName("a service grant neither enters nor settles")
            void serviceGrant() {
                assertServiceStaysUnsettled(() -> activation.complete(true));
            }

            @Test
            @DisplayName("a service refusal does not settle")
            void serviceRefusal() {
                assertServiceStaysUnsettled(() -> activation.complete(false));
            }

            @Test
            @DisplayName("a service activation failure neither settles nor releases again")
            void serviceFailure() {
                assertServiceStaysUnsettled(() -> activation.fail("connection reset"));
            }

            @Test
            @DisplayName("an event bus grant neither sends nor settles")
            void rawGrant() {
                assertRawStaysUnsettled(() -> activation.complete(true));
            }

            @Test
            @DisplayName("an event bus refusal does not settle")
            void rawRefusal() {
                assertRawStaysUnsettled(() -> activation.complete(false));
            }

            @Test
            @DisplayName("an event bus activation failure neither settles nor releases again")
            void rawFailure() {
                assertRawStaysUnsettled(() -> activation.fail("connection reset"));
            }
        }
    }

    @Nested
    @DisplayName("release attempts")
    class ReleaseAttempts {

        private final List<Promise<Void>> attempts = new ArrayList<>();

        /** A service run whose method has just ended. Every release attempt stays unanswered until the test acts. */
        private SingleInstanceGuard releasing() {
            when(repository.release(JOB, id)).thenAnswer(call -> {
                Promise<Void> attempt = Promise.promise();
                attempts.add(attempt);
                return attempt.future();
            });
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.complete(true);
            assertTrue(attempts.isEmpty());
            work.complete("done");
            assertEquals(1, attempts.size());
            return guard;
        }

        private void timeOutAndRetry() {
            int issued = attempts.size();
            timers.fire(DEADLINE_MS);
            assertEquals(issued, attempts.size(), "the next attempt waits for the backoff");
            timers.fireOnly();
            assertEquals(issued + 1, attempts.size());
        }

        private SingleInstanceGuard parked() {
            SingleInstanceGuard guard = releasing();
            timeOutAndRetry();
            timeOutAndRetry();
            timers.fire(DEADLINE_MS);
            assertTrue(timers.isEmpty());
            assertEquals(3, attempts.size());
            return guard;
        }

        @Test
        @DisplayName("each attempt has its own two-second deadline, then a backoff before the next")
        void eachAttemptIsBounded() {
            SingleInstanceGuard guard = releasing();
            assertEquals(List.of(DEADLINE_MS), timers.delays());

            timeOutAndRetry();

            assertEquals(List.of(DEADLINE_MS), timers.delays());
            assertFalse(guard.settled().isComplete());
        }

        @Test
        @DisplayName("the release that follows a raw reply has the same deadline")
        void replyReleaseIsBounded() {
            Promise<Void> release = Promise.promise();
            when(repository.release(JOB, id)).thenReturn(release.future());
            SingleInstanceGuard guard = guard(false);
            guard.activateThenSend(() -> {}, failure -> {});
            activation.complete(true);
            assertTrue(timers.isEmpty());

            guard.replied();

            assertEquals(List.of(DEADLINE_MS), timers.delays());
            release.complete();
            assertTrue(guard.settled().succeeded());
            assertTrue(timers.isEmpty());
        }

        @Test
        @DisplayName("a close or a reply during an unanswered attempt issues nothing more")
        void closeAndReplyDuringAttempt() {
            SingleInstanceGuard guard = releasing();
            Handler<Long> deadline = timers.handlerOf(DEADLINE_MS);

            guard.close();
            guard.replied();

            assertEquals(1, attempts.size());
            assertSame(deadline, timers.handlerOf(DEADLINE_MS));
            assertFalse(guard.settled().isComplete());
        }

        @Test
        @DisplayName("a confirmation within the deadline settles and cancels it")
        void confirmedInTime() {
            SingleInstanceGuard guard = releasing();
            Handler<Long> deadline = timers.handlerOf(DEADLINE_MS);

            attempts.get(0).complete();

            assertTrue(guard.settled().succeeded());
            assertTrue(timers.isEmpty());
            deadline.handle(1L);
            assertTrue(timers.isEmpty());
            assertEquals(1, attempts.size());
        }

        @Test
        @DisplayName("a failure within the deadline replaces it with a single backoff")
        void failedInTime() {
            releasing();
            Handler<Long> deadline = timers.handlerOf(DEADLINE_MS);

            attempts.get(0).fail("unavailable");

            Handler<Long> backoff = timers.onlyHandler();
            deadline.handle(1L);
            assertSame(backoff, timers.onlyHandler(), "a deadline that raced the failure starts no second chain");
            assertEquals(1, attempts.size());

            timers.fireOnly();
            assertEquals(2, attempts.size());
            assertEquals(List.of(DEADLINE_MS), timers.delays());
        }

        @Test
        @DisplayName("the backoff grows with each failed attempt")
        void backoffGrows() {
            when(repository.release(JOB, id)).thenReturn(Future.failedFuture("unavailable"));
            SingleInstanceGuard guard = guard(true);
            guard.invoke(method);
            activation.complete(true);
            work.complete(null);

            long first = timers.onlyDelay();
            timers.fireOnly();
            long second = timers.onlyDelay();
            timers.fireOnly();
            long third = timers.onlyDelay();

            assertTrue(first < second && second < third, () -> first + ", " + second + ", " + third);
        }

        @Test
        @DisplayName("three unanswered attempts park the chain with no timer")
        void parksAfterThree() {
            SingleInstanceGuard guard = parked();

            assertTrue(timers.isEmpty());
            assertEquals(3, attempts.size());
            assertFalse(guard.settled().isComplete());
        }

        @Test
        @DisplayName("a failure of a parked attempt resumes one chain")
        void failureResumesParkedChain() {
            SingleInstanceGuard guard = parked();

            attempts.get(1).fail("unavailable");

            assertEquals(1, timers.size());
            assertEquals(3, attempts.size(), "the resumed attempt waits for the backoff");
            timers.fireOnly();
            assertEquals(4, attempts.size());
            assertEquals(List.of(DEADLINE_MS), timers.delays());
            assertFalse(guard.settled().isComplete());
        }

        @Test
        @DisplayName("older attempts that fail during the backoff do not start another chain")
        void olderFailuresDuringBackoff() {
            parked();
            attempts.get(2).fail("unavailable");
            Handler<Long> backoff = timers.onlyHandler();

            attempts.get(0).fail("unavailable");
            assertSame(backoff, timers.onlyHandler());
            attempts.get(1).fail("unavailable");
            assertSame(backoff, timers.onlyHandler());
            assertEquals(3, attempts.size());

            timers.fireOnly();
            assertEquals(4, attempts.size());
            assertEquals(List.of(DEADLINE_MS), timers.delays());
        }

        @Test
        @DisplayName("an older attempt that fails while a newer one is pending does not start another chain")
        void olderFailureWhileNewerPending() {
            releasing();
            timeOutAndRetry();
            Handler<Long> deadline = timers.handlerOf(DEADLINE_MS);

            attempts.get(0).fail("unavailable");

            assertSame(deadline, timers.handlerOf(DEADLINE_MS), "the newer attempt keeps its own deadline");
            assertEquals(2, attempts.size());

            attempts.get(1).fail("unavailable");
            assertEquals(1, timers.size());
            timers.fireOnly();
            assertEquals(3, attempts.size());
            assertEquals(List.of(DEADLINE_MS), timers.delays());
        }

        @Test
        @DisplayName("a resumed chain parks again at three unanswered attempts")
        void resumedChainParksAgain() {
            Logger logger = (Logger) LoggerFactory.getLogger(SingleInstanceGuard.class);
            ListAppender<ILoggingEvent> logs = new ListAppender<>();
            logs.start();
            logger.addAppender(logs);
            try {
                parked();
                attempts.get(0).fail("unavailable");
                timers.fireOnly();
                assertEquals(4, attempts.size());
                timers.fire(DEADLINE_MS);
            } finally {
                logger.detachAppender(logs);
                logs.stop();
            }

            assertEquals(
                    1,
                    logs.list.stream()
                            .map(ILoggingEvent::getFormattedMessage)
                            .filter(message -> message.contains("release paused") && message.contains(id.toString()))
                            .count());
            assertTrue(timers.isEmpty());
            assertEquals(4, attempts.size());
        }

        @Test
        @DisplayName("the limit counts unanswered attempts, not attempts made")
        void answeredAttemptsFreeTheirSlot() {
            releasing();
            timeOutAndRetry();
            attempts.get(1).fail("unavailable");
            timers.fireOnly();
            assertEquals(3, attempts.size(), "attempts 1 and 3 are unanswered");

            timeOutAndRetry();
            assertEquals(4, attempts.size(), "attempts 1, 3 and 4 are unanswered");

            timers.fire(DEADLINE_MS);
            assertTrue(timers.isEmpty());
            assertEquals(4, attempts.size());
        }

        @Test
        @DisplayName("a late confirmation while the next attempt is pending settles and cancels its deadline")
        void lateConfirmationWhileNextPending() {
            SingleInstanceGuard guard = releasing();
            timeOutAndRetry();
            Handler<Long> deadline = timers.handlerOf(DEADLINE_MS);

            attempts.get(0).complete();

            assertTrue(guard.settled().succeeded());
            assertTrue(timers.isEmpty());
            deadline.handle(1L);
            attempts.get(1).fail("unavailable");
            assertTrue(timers.isEmpty());
            assertEquals(2, attempts.size());
        }

        @Test
        @DisplayName("a late confirmation during the backoff settles and cancels the backoff")
        void lateConfirmationDuringBackoff() {
            SingleInstanceGuard guard = releasing();
            timers.fire(DEADLINE_MS);
            Handler<Long> backoff = timers.onlyHandler();

            attempts.get(0).complete();

            assertTrue(guard.settled().succeeded());
            assertTrue(timers.isEmpty());
            backoff.handle(1L);
            assertEquals(1, attempts.size(), "a backoff that raced the confirmation issues nothing");
            assertTrue(timers.isEmpty());
        }

        @Test
        @DisplayName("a confirmation of a parked attempt settles without another attempt")
        void confirmationWhileParked() {
            SingleInstanceGuard guard = parked();

            attempts.get(1).complete();

            assertTrue(guard.settled().succeeded());
            attempts.get(0).fail("unavailable");
            attempts.get(2).fail("unavailable");
            assertTrue(timers.isEmpty());
            assertEquals(3, attempts.size());
        }

        @Test
        @DisplayName("only the first confirmation settles, and later answers change nothing")
        void firstConfirmationSettlesOnce() {
            SingleInstanceGuard guard = parked();
            AtomicInteger settlements = new AtomicInteger();
            guard.settled().onComplete(outcome -> settlements.incrementAndGet());

            attempts.get(2).complete();
            attempts.get(0).complete();
            attempts.get(1).fail("unavailable");

            assertEquals(1, settlements.get());
            assertTrue(guard.settled().succeeded());
            assertTrue(timers.isEmpty());
            assertEquals(3, attempts.size());
        }
    }

    @Test
    @DisplayName("a revoke that throws does not escape")
    void revokeFailureIsContained() {
        when(repository.revoke(JOB, id)).thenThrow(new IllegalStateException("pool closed"));
        SingleInstanceGuard guard = guard(true);
        guard.close();

        assertTrue(guard.invoke(method).failed());
    }

    /** Timers the test fires by hand. A cancelled timer is gone, so it can be neither selected nor fired. */
    private static final class Timers {

        private final Map<Long, Armed> live = new LinkedHashMap<>();
        private long lastId;

        long set(long delayMs, Handler<Long> handler) {
            live.put(++lastId, new Armed(delayMs, handler));
            return lastId;
        }

        boolean cancel(long timerId) {
            return live.remove(timerId) != null;
        }

        int size() {
            return live.size();
        }

        boolean isEmpty() {
            return live.isEmpty();
        }

        List<Long> delays() {
            return live.values().stream().map(Armed::delayMs).toList();
        }

        long onlyDelay() {
            return only().getValue().delayMs();
        }

        /** The only live timer's handler. Kept by a test to replay a firing that raced the timer's cancellation. */
        Handler<Long> onlyHandler() {
            return only().getValue().handler();
        }

        /** As {@link #onlyHandler()}, and the only live timer must have the given delay. */
        Handler<Long> handlerOf(long delayMs) {
            assertEquals(List.of(delayMs), delays());
            return onlyHandler();
        }

        void fireOnly() {
            Map.Entry<Long, Armed> timer = only();
            long timerId = timer.getKey();
            Handler<Long> handler = timer.getValue().handler();
            live.remove(timerId);
            handler.handle(timerId);
        }

        void fire(long delayMs) {
            assertEquals(List.of(delayMs), delays());
            fireOnly();
        }

        private Map.Entry<Long, Armed> only() {
            assertEquals(1, live.size(), () -> "live timer delays: " + delays());
            return live.entrySet().iterator().next();
        }

        private record Armed(long delayMs, Handler<Long> handler) {}
    }
}
