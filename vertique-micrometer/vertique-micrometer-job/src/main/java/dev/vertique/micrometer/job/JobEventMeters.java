// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dev.vertique.core.eventbus.Result;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.micrometer.MetricsConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Records the event meters of the jobs adapter: dispatches, wait time, retries, reply time and persisted
 * transitions.
 *
 * <p>Meters are resolved in the registry on every observation; nothing about an observation is retained. Tags carry
 * the job type, a queue from the configured vocabulary and closed classifications only. Every method is fail-open:
 * an ordinary failure is contained, a fatal error propagates.
 */
@Singleton
final class JobEventMeters {

    static final String DISPATCHES = "vertique.job.dispatches";
    static final String WAIT_TIME = "vertique.job.wait.time";
    static final String RETRIES = "vertique.job.retries";
    static final String EXECUTIONS = "vertique.job.executions";
    static final String TRANSITIONS = "vertique.job.transitions";
    static final String DEAD_LETTER = "vertique.job.dead.letter";

    private static final Duration MAX_TIMER_INTERVAL = Duration.ofNanos(Long.MAX_VALUE);

    private final boolean enabled;
    private final JobMetricsConfig config;
    private final Meter.MeterProvider<Counter> dispatches;
    private final Meter.MeterProvider<Counter> retries;
    private final Meter.MeterProvider<Timer> waitTime;
    private final Meter.MeterProvider<Timer> executions;
    private final Meter.MeterProvider<Counter> transitions;
    private final Meter.MeterProvider<Counter> deadLetter;
    private final FailureLog failures = new FailureLog(JobEventMeters.class, System::nanoTime);

    @Inject
    JobEventMeters(MeterRegistry registry, Optional<MetricsConfig> metricsConfig, JobMetricsConfig config) {
        this(registry, metricsConfig.map(MetricsConfig::enabled).orElse(true), config);
    }

    JobEventMeters(MeterRegistry registry, boolean enabled, JobMetricsConfig config) {
        this.enabled = enabled;
        this.config = config;
        this.dispatches = Counter.builder(DISPATCHES).withRegistry(registry);
        this.retries = Counter.builder(RETRIES).withRegistry(registry);
        this.waitTime = Timer.builder(WAIT_TIME).withRegistry(registry);
        this.executions = Timer.builder(EXECUTIONS).withRegistry(registry);
        this.transitions = Counter.builder(TRANSITIONS).withRegistry(registry);
        this.deadLetter = Counter.builder(DEAD_LETTER).withRegistry(registry);
    }

    void dispatch(JobDispatchContext ctx) {
        if (!enabled) {
            return;
        }
        try {
            Tags tags = tags(ctx.jobType(), ctx.queue());
            dispatches.withTags(tags).increment();
            if (ctx.jobType() == JobType.DELAYED && ctx.attemptNumber() > 0) {
                retries.withTags(tags).increment();
            }
            Duration wait = interval(ctx.scheduledAt(), ctx.startedAt());
            if (wait != null) {
                waitTime.withTags(tags).record(wait);
            }
        } catch (Throwable failure) {
            contain(failure, "dispatch");
        }
    }

    void reply(JobDispatchContext ctx, Result<?> result, Instant startTime, Instant endTime) {
        if (!enabled) {
            return;
        }
        try {
            Duration elapsed = interval(startTime, endTime);
            if (elapsed == null) {
                return;
            }
            Tags tags = tags(ctx.jobType(), ctx.queue());
            if (result == null) {
                tags = tags.and("outcome", "unknown", "error.type", "invalid_reply");
            } else if (result.isSuccess()) {
                tags = tags.and("outcome", "success", "error.type", "none");
            } else {
                tags = tags.and("outcome", "failure", "error.type", "handler");
            }
            executions.withTags(tags).record(elapsed);
        } catch (Throwable failure) {
            contain(failure, "reply");
        }
    }

    void transition(JobType type, String queue, JobState newState) {
        if (!enabled) {
            return;
        }
        try {
            Tags tags = tags(type, queue);
            transitions.withTags(tags.and("state", newState.name())).increment();
            if (newState == JobState.DEAD_LETTER) {
                deadLetter.withTags(tags).increment();
            }
        } catch (Throwable failure) {
            contain(failure, "transition");
        }
    }

    private Tags tags(JobType type, String queue) {
        // The vocabulary is an immutable set, which rejects a null lookup.
        String bucket = queue != null && config.queues().contains(queue) ? queue : JobMetricsConfig.OTHER;
        return Tags.of("type", type.name(), "queue", bucket);
    }

    /** Returns the elapsed time, or {@code null} when it is missing, negative or does not fit in nanoseconds. */
    private static Duration interval(Instant start, Instant end) {
        if (start == null || end == null || end.isBefore(start)) {
            return null;
        }
        Duration elapsed = Duration.between(start, end);
        return elapsed.compareTo(MAX_TIMER_INTERVAL) <= 0 ? elapsed : null;
    }

    private void contain(Throwable failure, String category) {
        FailureLog.rethrowIfFatal(failure);
        failures.record(category);
    }
}
