// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.cache;

import dev.vertique.cache.spi.CacheObserver;
import dev.vertique.cache.spi.event.CacheCleanupCompleted;
import dev.vertique.cache.spi.event.CacheEvent;
import dev.vertique.cache.spi.event.CacheLateCompletion;
import dev.vertique.cache.spi.event.CacheOperation;
import dev.vertique.cache.spi.event.CacheOperationCompleted;
import dev.vertique.cache.spi.event.CacheOutcome;
import dev.vertique.codegen.RegisterIntoSet;
import dev.vertique.micrometer.MetricsConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Records sealed cache events as bounded Micrometer timers and cleanup counters. */
@Singleton
@RegisterIntoSet(CacheObserver.class)
public final class CacheMetricsObserver implements CacheObserver {
    private static final String CLEANUP_RUNS_COUNTER = "cache.cleanup.runs";
    private static final String CLEANUP_SCANNED_COUNTER = "cache.cleanup.scanned";
    private static final String CLEANUP_DELETED_COUNTER = "cache.cleanup.deleted";
    private static final String CLEANUP_BACKLOG_COUNTER = "cache.cleanup.backlog";

    // Outcome tag values, computed once instead of on every event.
    private static final Map<CacheOutcome, String> OUTCOME_TAGS = outcomeTags("");
    private static final Map<CacheOutcome, String> LATE_OUTCOME_TAGS = outcomeTags("late_");

    private final boolean enabled;
    private final Map<CacheOperation, Meter.MeterProvider<Timer>> operationTimers;
    private final Meter.MeterProvider<Counter> cleanupRuns;
    private final Meter.MeterProvider<Counter> cleanupScanned;
    private final Meter.MeterProvider<Counter> cleanupDeleted;
    private final Meter.MeterProvider<Counter> cleanupBacklog;

    /**
     * Creates the observer with the application meter registry and optional metrics configuration.
     *
     * <p>When the optional configuration is absent, cache metrics are enabled by default.
     *
     * @param registry the application-wide meter registry; never {@code null}
     * @param metricsConfig optional metrics configuration; empty means enabled
     */
    @Inject
    public CacheMetricsObserver(MeterRegistry registry, Optional<MetricsConfig> metricsConfig) {
        this.enabled = metricsConfig.map(MetricsConfig::enabled).orElse(true);
        this.operationTimers = operationTimers(registry);
        this.cleanupRuns = Counter.builder(CLEANUP_RUNS_COUNTER).withRegistry(registry);
        this.cleanupScanned = Counter.builder(CLEANUP_SCANNED_COUNTER).withRegistry(registry);
        this.cleanupDeleted = Counter.builder(CLEANUP_DELETED_COUNTER).withRegistry(registry);
        this.cleanupBacklog = Counter.builder(CLEANUP_BACKLOG_COUNTER).withRegistry(registry);
    }

    /**
     * Creates the observer with an explicit metrics configuration.
     *
     * <p>This overload preserves direct construction for callers that already have a concrete
     * configuration; Dagger uses the optional-configuration constructor above.
     *
     * @param registry the application-wide meter registry; never {@code null}
     * @param config the metrics configuration; never {@code null}
     */
    public CacheMetricsObserver(MeterRegistry registry, MetricsConfig config) {
        this(registry, Optional.of(config));
    }

    @Override
    public void onEvent(CacheEvent event) {
        if (!enabled) {
            return;
        }
        try {
            switch (event) {
                case CacheOperationCompleted completed ->
                    operation(
                            completed.operation(),
                            completed.provider(),
                            completed.cacheName(),
                            OUTCOME_TAGS.get(completed.outcome()),
                            completed.elapsed());
                case CacheLateCompletion late ->
                    operation(
                            late.operation(),
                            late.provider(),
                            late.cacheName(),
                            LATE_OUTCOME_TAGS.get(late.outcome()),
                            late.elapsed());
                case CacheCleanupCompleted cleanup -> cleanup(cleanup);
            }
        } catch (Throwable failure) {
            if (isFatal(failure)) {
                throw (Error) failure;
            }
            // Telemetry must never alter cache behavior.
        }
    }

    @SuppressWarnings("removal")
    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    private void operation(
            CacheOperation operation, String provider, String cacheName, String outcome, Duration elapsed) {
        operationTimers
                .get(operation)
                .withTags("provider", bounded(provider), "cache", bounded(cacheName), "outcome", bounded(outcome))
                .record(elapsed);
    }

    private void cleanup(CacheCleanupCompleted cleanup) {
        Tags tags = Tags.of(
                "profile", cleanup.profile(),
                "namespace", cleanup.namespace(),
                "outcome", cleanup.outcome());
        cleanupRuns.withTags(tags).increment();
        cleanupScanned.withTags(tags).increment(cleanup.scanned());
        cleanupDeleted.withTags(tags).increment(cleanup.deleted());
        cleanupBacklog.withTags(tags).increment(cleanup.backlog());
    }

    private static Map<CacheOperation, Meter.MeterProvider<Timer>> operationTimers(MeterRegistry registry) {
        Map<CacheOperation, Meter.MeterProvider<Timer>> timers = new EnumMap<>(CacheOperation.class);
        for (CacheOperation operation : CacheOperation.values()) {
            timers.put(
                    operation,
                    Timer.builder("cache." + operation.name().toLowerCase(Locale.ROOT))
                            .withRegistry(registry));
        }
        return timers;
    }

    private static Map<CacheOutcome, String> outcomeTags(String prefix) {
        Map<CacheOutcome, String> tags = new EnumMap<>(CacheOutcome.class);
        for (CacheOutcome outcome : CacheOutcome.values()) {
            tags.put(outcome, prefix + outcome.name().toLowerCase(Locale.ROOT));
        }
        return tags;
    }

    private static String bounded(String value) {
        return value.length() <= 64 ? value : value.substring(0, 64);
    }
}
