// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.core.eventbus.Result;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobInterceptor;
import dev.vertique.job.JobInterceptors;
import dev.vertique.job.JobType;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@DisplayName("Job event meters under a failing registry")
class JobEventMetersIsolationTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    private static JobEventMeters metersThrowing(Throwable failure) {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        registry.config().meterFilter(new MeterFilter() {
            @Override
            public MeterFilterReply accept(Meter.Id id) {
                sneakyThrow(failure);
                return MeterFilterReply.NEUTRAL;
            }
        });
        return new JobEventMeters((MeterRegistry) registry, true, JobMetricsConfig.defaults());
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
    }

    private static JobDispatchContext context() {
        return new JobDispatchContext(
                "job", UUID.randomUUID(), JobType.DELAYED, 1, 5, "mail", NOW, NOW, Map.of(), Map.of());
    }

    @Test
    @DisplayName("an ordinary registry failure does not leave any callback")
    void ordinaryFailuresAreContained() {
        JobEventMeters meters = metersThrowing(new IllegalStateException("simulated"));
        JobMetricsInterceptor interceptor = new JobMetricsInterceptor(meters);

        assertDoesNotThrow(() -> interceptor.onDispatch(context()));
        assertDoesNotThrow(() -> interceptor.onComplete(context(), Result.success("ok"), NOW, NOW.plusMillis(1)));
        assertDoesNotThrow(() -> meters.transition(JobType.DELAYED, "mail", dev.vertique.job.JobState.DEAD_LETTER));
    }

    @Test
    @DisplayName("an application interceptor on the same chain still sees the reply")
    void otherObserversStillRun() {
        AtomicInteger completions = new AtomicInteger();
        JobInterceptor application = new JobInterceptor() {
            @Override
            public void onComplete(JobDispatchContext ctx, Result<?> result, Instant startTime, Instant endTime) {
                completions.incrementAndGet();
            }
        };

        JobInterceptors.fireOnComplete(
                List.of(new JobMetricsInterceptor(metersThrowing(new IllegalStateException("simulated"))), application),
                context(),
                Result.success("ok"),
                NOW,
                NOW.plusMillis(1),
                LoggerFactory.getLogger(JobEventMetersIsolationTest.class));

        assertEquals(1, completions.get());
    }

    @Test
    @DisplayName("a fatal error from the registry reaches the caller")
    void fatalErrorPropagates() {
        JobMetricsInterceptor interceptor = new JobMetricsInterceptor(metersThrowing(new NoClassDefFoundError("x")));

        assertThrows(NoClassDefFoundError.class, () -> interceptor.onDispatch(context()));
    }

    @Test
    @DisplayName("an absent type is contained")
    void absentTypeIsContained() {
        JobEventMeters meters =
                new JobEventMeters(new SimpleMeterRegistry(), true, new JobMetricsConfig(Set.of(), false, 5_000L));

        assertDoesNotThrow(() -> meters.transition(null, "mail", dev.vertique.job.JobState.FAILED));
    }
}
