// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.workflow;

import dev.vertique.codegen.RegisterIntoSet;
import dev.vertique.micrometer.MetricsConfig;
import dev.vertique.workflow.ops.ReplyOutcomeObserver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Counts reply outcomes without recording values or identifying tags. */
@Singleton
@RegisterIntoSet(ReplyOutcomeObserver.class)
public final class ReplyOutcomeMetricsObserver implements ReplyOutcomeObserver {
    /** Tag value per outcome, computed once instead of on every event. */
    private static final Map<Outcome, String> OUTCOME_TAGS = outcomeTags();

    private final boolean enabled;
    private final Meter.MeterProvider<Counter> outcomes;

    /** Creates an observer with optional metrics configuration. */
    @Inject
    public ReplyOutcomeMetricsObserver(MeterRegistry registry, Optional<MetricsConfig> config) {
        this.enabled = config.map(MetricsConfig::enabled).orElse(true);
        this.outcomes = Counter.builder("vertique.workflow.reply.outcomes").withRegistry(registry);
    }

    /** Creates an observer with explicit metrics configuration. */
    public ReplyOutcomeMetricsObserver(MeterRegistry registry, MetricsConfig config) {
        this(registry, Optional.of(config));
    }

    @Override
    public void onOutcome(Outcome outcome) {
        if (!enabled) return;
        try {
            outcomes.withTag("outcome", OUTCOME_TAGS.get(outcome)).increment();
        } catch (Throwable failure) {
            if (isFatal(failure)) {
                throw (Error) failure;
            }
            // Metrics must not affect delivery.
        }
    }

    private static Map<Outcome, String> outcomeTags() {
        Map<Outcome, String> tags = new EnumMap<>(Outcome.class);
        for (Outcome outcome : Outcome.values()) {
            tags.put(outcome, outcome.name().toLowerCase(Locale.ROOT));
        }
        return tags;
    }

    @SuppressWarnings("removal")
    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }
}
