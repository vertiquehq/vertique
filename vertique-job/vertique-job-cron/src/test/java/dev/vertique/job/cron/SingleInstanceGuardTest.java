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

import dev.vertique.job.CronRepository;
import dev.vertique.services.dispatch.NonRecoverableDispatchFailure;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Race proofs for {@link SingleInstanceGuard}. Every store answer and every unit of work is a promise the test
 * settles, and retry timers are captured, so each interleaving is exact and nothing waits on a clock.
 */
@DisplayName("SingleInstanceGuard")
class SingleInstanceGuardTest {

    private static final String JOB = "owned-job";

    private final UUID id = UUID.randomUUID();
    private final Deque<Handler<Long>> timers = new ArrayDeque<>();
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
        when(vertx.setTimer(anyLong(), any())).thenAnswer(call -> {
            timers.add(call.getArgument(1));
            return (long) timers.size();
        });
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
            timers.poll().handle(1L);
            assertEquals(1, timers.size());
            timers.poll().handle(2L);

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

            timers.poll().handle(1L);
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

            timers.poll().handle(1L);
            assertTrue(guard.settled().succeeded());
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

    @Test
    @DisplayName("a revoke that throws does not escape")
    void revokeFailureIsContained() {
        when(repository.revoke(JOB, id)).thenThrow(new IllegalStateException("pool closed"));
        SingleInstanceGuard guard = guard(true);
        guard.close();

        assertTrue(guard.invoke(method).failed());
    }
}
