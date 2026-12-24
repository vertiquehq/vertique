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

    // Timer names and outcome tag values, computed once instead of on every event.
    private static final Map<CacheOperation, String> TIMER_NAMES = timerNames();
    private static final Map<CacheOutcome, String> OUTCOME_TAGS = outcomeTags("");
    private static final Map<CacheOutcome, String> LATE_OUTCOME_TAGS = outcomeTags("late_");

    private final MeterRegistry registry;
    private final boolean enabled;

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
        this.registry = registry;
        this.enabled = metricsConfig.map(MetricsConfig::enabled).orElse(true);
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
                            TIMER_NAMES.get(completed.operation()),
                            completed.provider(),
                            completed.cacheName(),
                            OUTCOME_TAGS.get(completed.outcome()),
                            completed.elapsed());
                case CacheLateCompletion late ->
                    operation(
                            TIMER_NAMES.get(late.operation()),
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

    private void operation(String timerName, String provider, String cacheName, String outcome, Duration elapsed) {
        Timer.builder(timerName)
                .tag("provider", bounded(provider))
                .tag("cache", bounded(cacheName))
                .tag("outcome", bounded(outcome))
                .register(registry)
                .record(elapsed);
    }

    private void cleanup(CacheCleanupCompleted cleanup) {
        Tags tags = Tags.of(
                "profile", cleanup.profile(),
                "namespace", cleanup.namespace(),
                "outcome", cleanup.outcome());
        counter(CLEANUP_RUNS_COUNTER, tags).increment();
        counter(CLEANUP_SCANNED_COUNTER, tags).increment(cleanup.scanned());
        counter(CLEANUP_DELETED_COUNTER, tags).increment(cleanup.deleted());
        counter(CLEANUP_BACKLOG_COUNTER, tags).increment(cleanup.backlog());
    }

    private Counter counter(String name, Tags tags) {
        return Counter.builder(name).tags(tags).register(registry);
    }

    private static Map<CacheOperation, String> timerNames() {
        Map<CacheOperation, String> names = new EnumMap<>(CacheOperation.class);
        for (CacheOperation operation : CacheOperation.values()) {
            names.put(operation, "cache." + operation.name().toLowerCase(Locale.ROOT));
        }
        return names;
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
