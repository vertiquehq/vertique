// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.outbox;

import dev.vertique.codegen.RegisterIntoSet;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishObserver;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.micrometer.MetricsConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Locale;
import java.util.Optional;

/**
 * Counts outbox publish attempts and skips as bounded Micrometer counters.
 *
 * <p>Three counters, each incremented once per handler call, tagged with the entry's destination type
 * (lower-case kebab-case, at most 32 characters) and nothing else that varies by entry: no
 * destination, aggregate id, entry id, header, payload, error type or message. {@code failures} adds
 * the attempt outcome, and {@code outcomes} the relay's disposition.
 *
 * <p>A notice that carries a skip reason is not an attempt: the relay settled the entry without calling its
 * handler. It increments only {@code skips}, tagged with the destination type and the {@code reason}
 * ({@code closed} or {@code expired}, or {@code unrecorded} when the repository did not confirm the skip), and
 * leaves the three counters above untouched. The counters count notices, not entries: a skip that was not
 * confirmed and the entry's later settlement count once each.
 *
 * <p>The observer is fail-open: no exception leaves {@link #onPublishCompleted}, and it reads
 * nothing from the envelope.
 */
@Singleton
@RegisterIntoSet(OutboxPublishObserver.class)
final class OutboxPublishMetricsObserver implements OutboxPublishObserver {

    static final String ATTEMPTS = "vertique.outbox.publish.attempts";
    static final String FAILURES = "vertique.outbox.publish.failures";
    static final String OUTCOMES = "vertique.outbox.publish.outcomes";
    static final String SKIPS = "vertique.outbox.publish.skips";
    static final String UNRECORDED = "unrecorded";

    /** Tag value per enum constant, computed once per enum type instead of on every event. */
    private static final ClassValue<String[]> ENUM_TAG_VALUES = new ClassValue<>() {
        @Override
        protected String[] computeValue(Class<?> type) {
            Object[] constants = type.getEnumConstants();
            String[] values = new String[constants.length];
            for (int i = 0; i < constants.length; i++) {
                values[i] = kebab(((Enum<?>) constants[i]).name());
            }
            return values;
        }
    };

    private final boolean enabled;
    private final Meter.MeterProvider<Counter> attempts;
    private final Meter.MeterProvider<Counter> failures;
    private final Meter.MeterProvider<Counter> outcomes;
    private final Meter.MeterProvider<Counter> skips;

    /**
     * Creates the observer with the application meter registry and optional metrics configuration.
     *
     * @param registry      the application-wide meter registry; never {@code null}
     * @param metricsConfig optional metrics configuration; empty means enabled
     */
    @Inject
    OutboxPublishMetricsObserver(MeterRegistry registry, Optional<MetricsConfig> metricsConfig) {
        this.enabled = metricsConfig.map(MetricsConfig::enabled).orElse(true);
        this.attempts = Counter.builder(ATTEMPTS).withRegistry(registry);
        this.failures = Counter.builder(FAILURES).withRegistry(registry);
        this.outcomes = Counter.builder(OUTCOMES).withRegistry(registry);
        this.skips = Counter.builder(SKIPS).withRegistry(registry);
    }

    @Override
    public void onPublishCompleted(OutboxPublishCompletedEvent event, OutboxEnvelope envelope) {
        if (!enabled) {
            return;
        }
        try {
            String destinationType = kebab(event.destinationType().id());
            if (event.skipReason() != null) {
                String reason =
                        event.dispositionRecorded() ? kebab(event.skipReason().name()) : UNRECORDED;
                skips.withTags("destination.type", destinationType, "reason", reason)
                        .increment();
                return;
            }
            attempts.withTag("destination.type", destinationType).increment();
            if (event.outcome() != OutboxPublishOutcome.SUCCESS) {
                failures.withTags("destination.type", destinationType, "outcome", enumValue(event.outcome()))
                        .increment();
            }
            String disposition = event.dispositionRecorded() ? enumValue(event.disposition()) : UNRECORDED;
            outcomes.withTags("destination.type", destinationType, "outcome", disposition)
                    .increment();
        } catch (Throwable failure) {
            if (isFatal(failure)) {
                throw (Error) failure;
            }
            // Telemetry must never alter relay behaviour.
        }
    }

    @SuppressWarnings("removal")
    private static boolean isFatal(Throwable failure) {
        return failure instanceof VirtualMachineError
                || failure instanceof ThreadDeath
                || failure instanceof LinkageError;
    }

    private static String enumValue(Enum<?> value) {
        return ENUM_TAG_VALUES.get(value.getDeclaringClass())[value.ordinal()];
    }

    private static String kebab(String value) {
        return value.toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
