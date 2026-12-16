// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dagger.Lazy;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.ApplicationStartupStep;
import dev.vertique.core.lifecycle.LifecyclePhase;
import dev.vertique.job.JobQueueProbe;
import dev.vertique.job.JobQueueSample;
import dev.vertique.micrometer.MetricsConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Reads the due delayed work on a timer and hands each complete sample to {@link JobQueueMetrics}.
 *
 * <p>The first read starts in {@link LifecyclePhase#AFTER_START}; each interval starts another one unless the
 * previous read is still running. There is no client-side timeout: a read that never completes blocks further reads,
 * and the sample-age gauge shows it. Lifecycle changes and the publication of a result are serialized on this
 * object, so a result that arrives after {@link #stop()} is discarded. The registry belongs to the host and is never
 * closed here.
 */
final class JobQueueSampler implements ApplicationStartupStep, ApplicationShutdownStep {

    private static final long NO_TIMER = -1L;

    // All four are null in an inactive sampler.
    private final Vertx vertx;
    private final JobQueueProbe probe;
    private final JobQueueMetrics metrics;
    private final LongSupplier nanoTime;

    private final Set<String> queues;
    private final long intervalMs;
    private final FailureLog failures;

    private long timerId = NO_TIMER;
    private boolean running;
    private boolean reading;
    private long generation;

    JobQueueSampler(
            Vertx vertx, JobQueueProbe probe, MeterRegistry registry, JobMetricsConfig config, LongSupplier nanoTime) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.probe = Objects.requireNonNull(probe, "probe");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.queues = config.queues();
        this.intervalMs = config.queueSampleIntervalMs();
        this.metrics = new JobQueueMetrics(registry, nanoTime);
        this.failures = new FailureLog(JobQueueSampler.class, nanoTime);
    }

    private JobQueueSampler() {
        this.vertx = null;
        this.probe = null;
        this.metrics = null;
        this.nanoTime = null;
        this.queues = Set.of();
        this.intervalMs = 0L;
        this.failures = null;
    }

    /**
     * Returns an active sampler when metrics and queue sampling are both enabled, otherwise an inactive one. The probe
     * is resolved only for an active sampler.
     *
     * @throws ConfigurationException if queue sampling is enabled and no probe is bound
     */
    static JobQueueSampler create(
            Vertx vertx,
            Optional<Lazy<JobQueueProbe>> probe,
            MeterRegistry registry,
            Optional<MetricsConfig> metricsConfig,
            JobMetricsConfig config) {
        if (!metricsConfig.map(MetricsConfig::enabled).orElse(true) || !config.queueSamplingEnabled()) {
            return inactive();
        }
        Lazy<JobQueueProbe> bound = probe.orElseThrow(() -> new ConfigurationException(
                "metrics.job.queueSamplingEnabled is true but no dev.vertique.job.JobQueueProbe binding is installed"));
        return new JobQueueSampler(vertx, bound.get(), registry, config, System::nanoTime);
    }

    /** Returns a sampler whose steps do nothing: no timer, no reads, no meters. */
    static JobQueueSampler inactive() {
        return new JobQueueSampler();
    }

    @Override
    public LifecyclePhase phase() {
        return LifecyclePhase.AFTER_START;
    }

    @Override
    public Future<Void> start() {
        synchronized (this) {
            if (probe == null || running) {
                return Future.succeededFuture();
            }
            running = true;
            // Raw timer bound to this component's lifecycle: gauge sampling, cancelled in stop().
            timerId = vertx.setPeriodic(intervalMs, id -> sample());
        }
        sample();
        return Future.succeededFuture();
    }

    @Override
    public Future<Void> stop() {
        synchronized (this) {
            running = false;
            generation++;
            if (timerId != NO_TIMER) {
                vertx.cancelTimer(timerId);
                timerId = NO_TIMER;
            }
        }
        return Future.succeededFuture();
    }

    /** Starts one read unless the sampler is stopped or a read is still running. Package-private for tests. */
    void sample() {
        long readGeneration;
        long startNanos;
        synchronized (this) {
            if (!running || reading) {
                return;
            }
            reading = true;
            readGeneration = generation;
            startNanos = nanoTime.getAsLong();
        }
        Future<JobQueueSample> read;
        boolean probed = false;
        try {
            try {
                read = Objects.requireNonNull(probe.sample(queues), "probe returned null instead of a future");
            } catch (Throwable failure) {
                FailureLog.rethrowIfFatal(failure);
                read = Future.failedFuture(failure);
            }
            probed = true;
        } finally {
            if (!probed) {
                // A fatal error propagates; the read it abandoned must not block every later read.
                synchronized (this) {
                    reading = false;
                }
            }
        }
        read.onComplete(result -> complete(readGeneration, startNanos, result.succeeded(), result.result()));
    }

    private synchronized void complete(long readGeneration, long startNanos, boolean succeeded, JobQueueSample sample) {
        reading = false;
        if (!running || readGeneration != generation) {
            return;
        }
        try {
            if (succeeded && isComplete(sample)) {
                metrics.publish(sample, startNanos);
            } else {
                failures.record(succeeded ? "invalid queue sample" : "queue read");
                metrics.readFailed();
            }
        } catch (Throwable failure) {
            FailureLog.rethrowIfFatal(failure);
            failures.record("queue meters");
        }
    }

    private boolean isComplete(JobQueueSample sample) {
        if (sample == null) {
            return false;
        }
        Set<String> expected = new HashSet<>(queues);
        expected.add(JobQueueProbe.OTHER);
        return expected.equals(sample.buckets().keySet());
    }
}
