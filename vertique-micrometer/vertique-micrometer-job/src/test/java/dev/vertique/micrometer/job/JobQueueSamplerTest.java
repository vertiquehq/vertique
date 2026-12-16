// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.core.lifecycle.LifecyclePhase;
import dev.vertique.job.JobQueueBucket;
import dev.vertique.job.JobQueueProbe;
import dev.vertique.job.JobQueueSample;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("Job queue sampler")
class JobQueueSamplerTest {

    private static final Instant AS_OF = Instant.parse("2026-01-01T10:00:00Z");
    private static final JobQueueBucket EMPTY = new JobQueueBucket(0, null);
    private static final long INTERVAL_MS = 5_000L;
    private static final long TIMER_ID = 7L;

    private final Vertx vertx = mock(Vertx.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AtomicLong nanos = new AtomicLong();
    private final AtomicInteger calls = new AtomicInteger();
    private final Deque<Supplier<Future<JobQueueSample>>> reads = new ArrayDeque<>();
    private final JobQueueProbe probe = names -> {
        assertEquals(Set.of("mail"), names);
        calls.incrementAndGet();
        return reads.remove().get();
    };
    private final JobQueueSampler sampler = new JobQueueSampler(
            vertx, probe, registry, new JobMetricsConfig(Set.of("mail"), true, INTERVAL_MS), nanos::get);
    private Handler<Long> tick;

    private static JobQueueSample sample(long due, Instant oldest) {
        return new JobQueueSample(AS_OF, Map.of("mail", new JobQueueBucket(due, oldest), "other", EMPTY));
    }

    private void succeedsWith(JobQueueSample sample) {
        reads.add(() -> Future.succeededFuture(sample));
    }

    private void fails() {
        reads.add(() -> Future.failedFuture(new IllegalStateException("db down")));
    }

    @SuppressWarnings("unchecked")
    private void start() {
        ArgumentCaptor<Handler<Long>> handler = ArgumentCaptor.forClass(Handler.class);
        when(vertx.setPeriodic(anyLong(), any())).thenReturn(TIMER_ID);
        sampler.start();
        verify(vertx).setPeriodic(org.mockito.ArgumentMatchers.eq(INTERVAL_MS), handler.capture());
        tick = handler.getValue();
    }

    private void tick() {
        tick.handle(TIMER_ID);
    }

    private void advanceSeconds(long seconds) {
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    }

    private double gauge(String name, String queue) {
        return registry.get(name).tags("queue", queue).gauge().value();
    }

    private double sampleAge() {
        return registry.get("vertique.job.queue.sample.age").gauge().value();
    }

    private double failures() {
        return registry.get("vertique.job.queue.sample.failures").counter().count();
    }

    private void assertNoBacklogGauges() {
        assertNull(registry.find("vertique.job.queue.depth").gauge());
        assertNull(registry.find("vertique.job.queue.oldest.age").gauge());
        assertNull(registry.find("vertique.job.queue.sample.age").gauge());
    }

    @Test
    @DisplayName("runs in the after-start phase")
    void phase() {
        assertEquals(LifecyclePhase.AFTER_START, sampler.phase());
    }

    @Test
    @DisplayName("nothing is read or scheduled before start")
    void inertBeforeStart() {
        sampler.sample();

        assertEquals(0, calls.get());
        verifyNoInteractions(vertx);
    }

    @Test
    @DisplayName("an inactive sampler never schedules, reads or registers")
    void inactive() {
        JobQueueSampler inactive = JobQueueSampler.inactive();

        inactive.start();
        inactive.sample();
        inactive.stop();

        assertEquals(0, registry.getMeters().size());
    }

    @Test
    @DisplayName("the first read starts with the application, without waiting for an interval")
    void firstReadAtStart() {
        succeedsWith(sample(3, AS_OF.minusSeconds(90)));

        start();

        assertEquals(1, calls.get());
        assertEquals(3.0, gauge("vertique.job.queue.depth", "mail"));
        assertEquals(90.0, gauge("vertique.job.queue.oldest.age", "mail"));
        assertEquals(0.0, gauge("vertique.job.queue.depth", "other"));
        assertEquals(0.0, gauge("vertique.job.queue.oldest.age", "other"));
        assertEquals(2, registry.find("vertique.job.queue.depth").gauges().size());
        assertEquals(2, registry.find("vertique.job.queue.oldest.age").gauges().size());
        assertNull(registry.find("vertique.job.queue.sample.failures").counter());
    }

    @Test
    @DisplayName("oldest age retains fractional seconds and does not overflow for distant instants")
    void oldestAgePrecision() {
        succeedsWith(sample(1, AS_OF.minusNanos(500_000)));
        start();
        assertEquals(0.0005, gauge("vertique.job.queue.oldest.age", "mail"));

        succeedsWith(sample(1, Instant.MIN));
        tick();
        assertEquals(
                (double) (AS_OF.getEpochSecond() - Instant.MIN.getEpochSecond()),
                gauge("vertique.job.queue.oldest.age", "mail"));
    }

    @Test
    @DisplayName("a second start schedules and reads nothing more")
    void startIsIdempotent() {
        succeedsWith(sample(1, AS_OF));
        start();

        sampler.start();

        assertEquals(1, calls.get());
        verify(vertx).setPeriodic(anyLong(), any());
    }

    @Test
    @DisplayName("ticks and scrapes during a pending read start no other read")
    void overlappingTicksAreSkipped() {
        Promise<JobQueueSample> pending = Promise.promise();
        reads.add(pending::future);
        start();

        for (int i = 0; i < 3; i++) {
            registry.getMeters().forEach(meter -> meter.measure().forEach(m -> m.getValue()));
            tick();
        }
        assertEquals(1, calls.get());
        assertNoBacklogGauges();

        pending.complete(sample(1, AS_OF));
        assertEquals(1, calls.get(), "no catch-up read for the skipped ticks");

        succeedsWith(sample(2, AS_OF));
        tick();
        assertEquals(2, calls.get());
    }

    @Test
    @DisplayName("a scrape reads the last sample and never calls the probe")
    void scrapesDoNotRead() {
        succeedsWith(sample(4, AS_OF));
        start();

        for (int i = 0; i < 100; i++) {
            gauge("vertique.job.queue.depth", "mail");
            sampleAge();
        }

        assertEquals(1, calls.get());
    }

    @Test
    @DisplayName("failures keep the previous values while their age grows, and a later empty read clears them")
    void failureAndRecovery() {
        fails();
        start();
        assertNoBacklogGauges();
        assertEquals(1.0, failures());

        succeedsWith(sample(4, AS_OF.minusSeconds(30)));
        tick();
        assertEquals(4.0, gauge("vertique.job.queue.depth", "mail"));
        assertEquals(0.0, sampleAge());

        advanceSeconds(12);
        fails();
        tick();
        assertEquals(4.0, gauge("vertique.job.queue.depth", "mail"));
        assertEquals(30.0, gauge("vertique.job.queue.oldest.age", "mail"));
        assertEquals(12.0, sampleAge());
        assertEquals(2.0, failures());

        advanceSeconds(5);
        succeedsWith(sample(0, null));
        tick();
        assertEquals(0.0, gauge("vertique.job.queue.depth", "mail"));
        assertEquals(0.0, gauge("vertique.job.queue.oldest.age", "mail"));
        assertEquals(0.0, sampleAge());
    }

    @Test
    @DisplayName("sample age is measured from the start of the read")
    void ageStartsAtReadStart() {
        Promise<JobQueueSample> pending = Promise.promise();
        reads.add(pending::future);
        start();

        advanceSeconds(3);
        pending.complete(sample(1, AS_OF));

        assertEquals(3.0, sampleAge());
    }

    @Test
    @DisplayName("a read that never completes leaves the age growing")
    void stuckReadAges() {
        succeedsWith(sample(1, AS_OF));
        start();
        reads.add(Promise.<JobQueueSample>promise()::future);
        tick();

        advanceSeconds(600);
        tick();

        assertEquals(2, calls.get());
        assertEquals(600.0, sampleAge());
    }

    @Test
    @DisplayName("a probe that throws, returns null or yields no sample counts as a failed read")
    void brokenProbes() {
        reads.add(() -> {
            throw new IllegalStateException("broken");
        });
        start();
        reads.add(() -> null);
        tick();
        reads.add(Future::succeededFuture);
        tick();

        assertEquals(3, calls.get());
        assertEquals(3.0, failures());
        assertNoBacklogGauges();
    }

    @Test
    @DisplayName("a sample whose buckets are not exactly the requested ones is rejected as a whole")
    void wrongBucketSet() {
        succeedsWith(new JobQueueSample(AS_OF, Map.of("other", EMPTY)));
        start();
        succeedsWith(new JobQueueSample(AS_OF, Map.of("mail", EMPTY, "other", EMPTY, "tenant", EMPTY)));
        tick();

        assertEquals(2.0, failures());
        assertNoBacklogGauges();
    }

    @Test
    @DisplayName("a LinkageError from the probe propagates and does not block the next read")
    void linkageError() {
        succeedsWith(sample(1, AS_OF));
        start();
        reads.add(() -> {
            throw new NoClassDefFoundError("missing.Dependency");
        });

        assertThrows(NoClassDefFoundError.class, this::tick);

        succeedsWith(sample(6, AS_OF));
        tick();
        assertEquals(6.0, gauge("vertique.job.queue.depth", "mail"));
    }

    @Test
    @DisplayName("stop cancels the timer, discards the outstanding result and leaves the registry open")
    void stopDiscardsLateResults() {
        succeedsWith(sample(4, AS_OF));
        start();
        Promise<JobQueueSample> pending = Promise.promise();
        reads.add(pending::future);
        tick();

        sampler.stop();
        pending.complete(sample(99, AS_OF));
        tick();

        verify(vertx).cancelTimer(TIMER_ID);
        assertEquals(2, calls.get());
        assertEquals(4.0, gauge("vertique.job.queue.depth", "mail"));
        assertFalse(registry.isClosed());
    }

    @Test
    @DisplayName("a late failure after stop is not counted")
    void stopDiscardsLateFailures() {
        Promise<JobQueueSample> pending = Promise.promise();
        reads.add(pending::future);
        start();

        sampler.stop();
        pending.fail(new IllegalStateException("late"));

        assertNull(registry.find("vertique.job.queue.sample.failures").counter());
    }

    @Test
    @DisplayName("gauges survive garbage collection of everything but the sampler")
    void gaugeStateIsStronglyHeld() {
        succeedsWith(sample(5, AS_OF));
        start();

        System.gc();

        Gauge depth =
                registry.get("vertique.job.queue.depth").tags("queue", "mail").gauge();
        assertEquals(5.0, depth.value());
    }
}
