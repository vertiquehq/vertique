// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dev.vertique.job.JobQueueBucket;
import dev.vertique.job.JobQueueSample;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Holds the latest complete queue sample and the gauges that read it.
 *
 * <p>The gauges are registered on the first published sample. They only read the held reference, so a scrape does no
 * I/O, and all buckets change together when a new sample replaces the reference.
 */
final class JobQueueMetrics {

    static final String DEPTH = "vertique.job.queue.depth";
    static final String OLDEST_AGE = "vertique.job.queue.oldest.age";
    static final String SAMPLE_AGE = "vertique.job.queue.sample.age";
    static final String SAMPLE_FAILURES = "vertique.job.queue.sample.failures";

    private final MeterRegistry registry;
    private final LongSupplier nanoTime;
    private final AtomicReference<Observation> latest = new AtomicReference<>();
    private boolean registered;

    JobQueueMetrics(MeterRegistry registry, LongSupplier nanoTime) {
        this.registry = registry;
        this.nanoTime = nanoTime;
    }

    /** Replaces the held sample and registers the gauges when this is the first one. */
    void publish(JobQueueSample sample, long startNanos) {
        latest.set(new Observation(sample, startNanos));
        if (registered) {
            return;
        }
        // Registering an existing id returns the existing gauge, so a retry after a failure is safe.
        for (String queue : sample.buckets().keySet()) {
            Gauge.builder(
                            DEPTH,
                            latest,
                            ref -> ref.get().sample().buckets().get(queue).due())
                    .description("Delayed job executions that are due")
                    .tag("queue", queue)
                    .strongReference(true)
                    .register(registry);
            Gauge.builder(OLDEST_AGE, latest, ref -> ref.get().oldestAgeSeconds(queue))
                    .description("How long the oldest due delayed job execution had been due when sampled")
                    .baseUnit("seconds")
                    .tag("queue", queue)
                    .strongReference(true)
                    .register(registry);
        }
        Gauge.builder(
                        SAMPLE_AGE,
                        latest,
                        ref -> (nanoTime.getAsLong() - ref.get().startNanos()) / 1e9)
                .description("Time since the start of the last successful job queue sample")
                .baseUnit("seconds")
                .strongReference(true)
                .register(registry);
        registered = true;
    }

    /** Counts one failed read. */
    void readFailed() {
        registry.counter(SAMPLE_FAILURES).increment();
    }

    private record Observation(JobQueueSample sample, long startNanos) {

        double oldestAgeSeconds(String queue) {
            JobQueueBucket bucket = sample.buckets().get(queue);
            Instant oldest = bucket.oldestDueAt();
            if (oldest == null) {
                return 0.0;
            }
            Duration elapsed = Duration.between(oldest, sample.asOf());
            return elapsed.getSeconds() + elapsed.getNano() / 1_000_000_000.0;
        }
    }
}
