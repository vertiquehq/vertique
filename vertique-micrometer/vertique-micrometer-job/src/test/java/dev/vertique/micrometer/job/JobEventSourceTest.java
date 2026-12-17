// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.eventbus.Result;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobExecutionStateTransitionEvent;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Job meters are sourced from runtime callbacks only")
class JobEventSourceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    private static JobEventMeters meters(SimpleMeterRegistry registry) {
        return new JobEventMeters(registry, true, new JobMetricsConfig(Set.of("mail")));
    }

    private static JobDispatchContext context(int attempt) {
        return new JobDispatchContext(
                "invoice-42", UUID.randomUUID(), JobType.DELAYED, attempt, 5, "mail", NOW, NOW, Map.of(), Map.of());
    }

    private static void runCallbacks(SimpleMeterRegistry registry) {
        JobEventMeters meters = meters(registry);
        JobMetricsInterceptor interceptor = new JobMetricsInterceptor(meters);
        JobDispatchContext ctx = context(1);
        interceptor.onDispatch(ctx);
        interceptor.onComplete(ctx, Result.failure(new IllegalStateException("boom")), NOW, NOW.plusMillis(5));
        new JobMetricsTransitionListener(meters)
                .onStateTransition(new JobExecutionStateTransitionEvent(
                        ctx.executionId(),
                        "invoice-42",
                        JobType.DELAYED,
                        "mail",
                        JobState.DEAD_LETTER,
                        1,
                        5,
                        null,
                        NOW,
                        NOW,
                        NOW,
                        NOW,
                        DurableMetadata.empty(),
                        null));
    }

    private static Set<String> names(SimpleMeterRegistry registry) {
        return registry.getMeters().stream()
                .map(meter -> meter.getId().getName())
                .collect(Collectors.toSet());
    }

    private static Map<Meter.Id, List<Double>> read(SimpleMeterRegistry registry) {
        Map<Meter.Id, List<Double>> values = new HashMap<>();
        for (Meter meter : registry.getMeters()) {
            List<Double> measurements = new ArrayList<>();
            meter.measure().forEach(measurement -> measurements.add(measurement.getValue()));
            values.put(meter.getId(), measurements);
        }
        return values;
    }

    @Test
    @DisplayName("interceptor and listener callbacks produce exactly the six documented meters")
    void exactlyTheDocumentedMeters() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        runCallbacks(registry);

        assertEquals(
                Set.of(
                        "vertique.job.dispatches",
                        "vertique.job.wait.time",
                        "vertique.job.retries",
                        "vertique.job.executions",
                        "vertique.job.transitions",
                        "vertique.job.dead.letter"),
                names(registry));
    }

    @Test
    @DisplayName("a registry created after a restart holds only what its own callbacks observed")
    void restartReconstructsNothing() {
        runCallbacks(new SimpleMeterRegistry());
        SimpleMeterRegistry restarted = new SimpleMeterRegistry();
        JobEventMeters meters = meters(restarted);
        JobMetricsInterceptor interceptor = new JobMetricsInterceptor(meters);

        assertEquals(Set.of(), names(restarted));

        interceptor.onDispatch(context(0));

        // Exact names: no earlier retries, replies or transitions, and no queue depth or backlog-age gauge.
        assertEquals(Set.of("vertique.job.dispatches", "vertique.job.wait.time"), names(restarted));
        assertEquals(1.0, restarted.get("vertique.job.dispatches").counter().count());
        assertEquals(1, restarted.get("vertique.job.wait.time").timer().count());
    }

    @Test
    @DisplayName("reading the meters repeatedly adds no meters or observations")
    void readsDoNotObserve() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        runCallbacks(registry);
        Map<Meter.Id, List<Double>> first = read(registry);

        for (int i = 0; i < 3; i++) {
            assertEquals(first, read(registry));
        }

        assertEquals(1.0, registry.get("vertique.job.dispatches").counter().count());
        assertEquals(1.0, registry.get("vertique.job.retries").counter().count());
        assertEquals(1, registry.get("vertique.job.wait.time").timer().count());
        assertEquals(1, registry.get("vertique.job.executions").timer().count());
        assertEquals(1.0, registry.get("vertique.job.transitions").counter().count());
        assertEquals(1.0, registry.get("vertique.job.dead.letter").counter().count());
    }
}
