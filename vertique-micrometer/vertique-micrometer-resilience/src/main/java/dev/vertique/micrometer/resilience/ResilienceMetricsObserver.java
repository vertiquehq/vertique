// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.resilience;

import dev.vertique.codegen.RegisterIntoSet;
import dev.vertique.micrometer.MetricsConfig;
import dev.vertique.resilience.spi.ResilienceObserver;
import dev.vertique.resilience.spi.event.AttemptCompleted;
import dev.vertique.resilience.spi.event.BulkheadAdmitted;
import dev.vertique.resilience.spi.event.BulkheadQueueTimedOut;
import dev.vertique.resilience.spi.event.BulkheadRejected;
import dev.vertique.resilience.spi.event.CircuitCallRejected;
import dev.vertique.resilience.spi.event.CircuitStateChanged;
import dev.vertique.resilience.spi.event.ExecutionCompleted;
import dev.vertique.resilience.spi.event.ResilienceEvent;
import dev.vertique.resilience.spi.event.RetryScheduled;
import dev.vertique.resilience.spi.event.TimeoutTriggered;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;

/** Records the frozen Micrometer meter vocabulary for common resilience events. */
@Slf4j
@Singleton
@RegisterIntoSet(ResilienceObserver.class)
final class ResilienceMetricsObserver implements ResilienceObserver {

    static final String EXECUTION_METER = "vertique.resilience.execution";
    static final String ATTEMPT_METER = "vertique.resilience.attempt";
    static final String RETRIES_METER = "vertique.resilience.retries";
    static final String TIMEOUTS_METER = "vertique.resilience.timeouts";
    static final String CIRCUIT_TRANSITIONS_METER = "vertique.resilience.circuit.transitions";
    static final String CIRCUIT_REJECTIONS_METER = "vertique.resilience.circuit.rejections";
    static final String BULKHEAD_REJECTIONS_METER = "vertique.resilience.bulkhead.rejections";
    static final String BULKHEAD_QUEUE_WAIT_METER = "vertique.resilience.bulkhead.queue.wait";

    static final String OPERATION_TAG = "operation";
    static final String OUTCOME_TAG = "outcome";
    static final String CIRCUIT_TAG = "circuit";
    static final String FROM_TAG = "from";
    static final String TO_TAG = "to";
    static final String STATE_TAG = "state";
    static final String MODE_TAG = "mode";

    /** Tag value per enum constant, computed once per enum type instead of on every event. */
    private static final ClassValue<String[]> ENUM_TAG_VALUES = new ClassValue<>() {
        @Override
        protected String[] computeValue(Class<?> type) {
            return Arrays.stream(type.getEnumConstants())
                    .map(constant ->
                            ((Enum<?>) constant).name().toLowerCase(Locale.ROOT).replace('_', '-'))
                    .toArray(String[]::new);
        }
    };

    private final boolean enabled;
    private final Meter.MeterProvider<Timer> executions;
    private final Meter.MeterProvider<Timer> attempts;
    private final Meter.MeterProvider<Counter> retries;
    private final Meter.MeterProvider<Counter> timeouts;
    private final Meter.MeterProvider<Counter> circuitTransitions;
    private final Meter.MeterProvider<Counter> circuitRejections;
    private final Meter.MeterProvider<Counter> bulkheadRejections;
    private final Meter.MeterProvider<Timer> bulkheadQueueWait;

    @Inject
    ResilienceMetricsObserver(MeterRegistry registry, Optional<MetricsConfig> metricsConfig) {
        this.enabled = metricsConfig.map(MetricsConfig::enabled).orElse(true);
        this.executions = Timer.builder(EXECUTION_METER).withRegistry(registry);
        this.attempts = Timer.builder(ATTEMPT_METER).withRegistry(registry);
        this.retries = Counter.builder(RETRIES_METER).withRegistry(registry);
        this.timeouts = Counter.builder(TIMEOUTS_METER).withRegistry(registry);
        this.circuitTransitions = Counter.builder(CIRCUIT_TRANSITIONS_METER).withRegistry(registry);
        this.circuitRejections = Counter.builder(CIRCUIT_REJECTIONS_METER).withRegistry(registry);
        this.bulkheadRejections = Counter.builder(BULKHEAD_REJECTIONS_METER).withRegistry(registry);
        this.bulkheadQueueWait = Timer.builder(BULKHEAD_QUEUE_WAIT_METER).withRegistry(registry);
    }

    @Override
    public void onEvent(ResilienceEvent event) {
        if (!enabled) {
            return;
        }
        try {
            switch (event) {
                case ExecutionCompleted completed ->
                    executions
                            .withTags(
                                    OPERATION_TAG,
                                    completed.operationKey(),
                                    OUTCOME_TAG,
                                    enumValue(completed.outcome()))
                            .record(Duration.ofMillis(completed.elapsedMs()));
                case AttemptCompleted completed ->
                    attempts.withTags(
                                    OPERATION_TAG,
                                    completed.operationKey(),
                                    OUTCOME_TAG,
                                    enumValue(completed.outcome()))
                            .record(Duration.ofMillis(completed.elapsedMs()));
                case RetryScheduled scheduled ->
                    retries.withTag(OPERATION_TAG, scheduled.operationKey()).increment();
                case TimeoutTriggered timeout ->
                    timeouts.withTag(OPERATION_TAG, timeout.operationKey()).increment();
                case CircuitStateChanged transition ->
                    circuitTransitions
                            .withTags(
                                    CIRCUIT_TAG,
                                    transition.stateKey(),
                                    FROM_TAG,
                                    enumValue(transition.oldState()),
                                    TO_TAG,
                                    enumValue(transition.newState()))
                            .increment();
                case CircuitCallRejected rejection ->
                    circuitRejections
                            .withTags(
                                    OPERATION_TAG,
                                    rejection.operationKey(),
                                    CIRCUIT_TAG,
                                    rejection.stateKey(),
                                    STATE_TAG,
                                    enumValue(rejection.currentState()))
                            .increment();
                case BulkheadRejected rejection ->
                    bulkheadRejections
                            .withTags(OPERATION_TAG, rejection.operationKey(), MODE_TAG, enumValue(rejection.mode()))
                            .increment();
                case BulkheadAdmitted admitted ->
                    bulkheadQueueWait
                            .withTags(OPERATION_TAG, admitted.operationKey(), OUTCOME_TAG, "admitted")
                            .record(Duration.ofMillis(admitted.queueWaitMs()));
                case BulkheadQueueTimedOut timedOut ->
                    bulkheadQueueWait
                            .withTags(OPERATION_TAG, timedOut.operationKey(), OUTCOME_TAG, "timed-out")
                            .record(Duration.ofMillis(timedOut.queueWaitMs()));
                default -> {
                    // Events without a frozen meter mapping are intentionally ignored.
                }
            }
        } catch (Exception e) {
            log.warn("ResilienceMetricsObserver failed: {}", e.getClass().getName());
        }
    }

    private static String enumValue(Enum<?> value) {
        return ENUM_TAG_VALUES.get(value.getDeclaringClass())[value.ordinal()];
    }
}
