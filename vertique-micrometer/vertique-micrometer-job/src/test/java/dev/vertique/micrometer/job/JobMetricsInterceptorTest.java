// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.vertique.core.eventbus.Result;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobType;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Job dispatch and reply meters")
class JobMetricsInterceptorTest {

    private static final Instant DUE = Instant.parse("2026-01-01T10:00:00Z");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final JobMetricsInterceptor interceptor = new JobMetricsInterceptor(
            new JobEventMeters(registry, true, new JobMetricsConfig(Set.of("mail"), false, 5_000L)));

    private static JobDispatchContext context(
            JobType type, int attempt, String queue, Instant scheduledAt, Instant startedAt) {
        return new JobDispatchContext(
                "invoice-42", UUID.randomUUID(), type, attempt, 5, queue, scheduledAt, startedAt, Map.of(), Map.of());
    }

    private static JobDispatchContext delayed(int attempt) {
        return context(JobType.DELAYED, attempt, "mail", DUE, DUE);
    }

    private double count(String name) {
        return registry.find(name).counters().stream()
                .mapToDouble(counter -> counter.count())
                .sum();
    }

    private long samples(String name) {
        return registry.find(name).timers().stream().mapToLong(Timer::count).sum();
    }

    @Test
    @DisplayName("an untracked cron dispatch and its reply record dispatch and timing only")
    void cronDispatchAndReply() {
        JobDispatchContext ctx = context(JobType.CRON, 0, "mail", DUE, DUE);

        interceptor.onDispatch(ctx);
        interceptor.onComplete(ctx, Result.success("ok"), DUE, DUE.plusMillis(250));

        assertEquals(
                Set.of("vertique.job.dispatches", "vertique.job.wait.time", "vertique.job.executions"),
                registry.getMeters().stream().map(m -> m.getId().getName()).collect(Collectors.toSet()));
    }

    @Test
    @DisplayName("wait is the time between the due instant and the handoff, excluding intentional delay")
    void waitTimeStartsAtTheDueInstant() {
        interceptor.onDispatch(context(JobType.DELAYED, 0, "mail", DUE, DUE.plusSeconds(3)));

        Timer timer = registry.get("vertique.job.wait.time")
                .tags("type", "DELAYED", "queue", "mail")
                .timer();
        assertEquals(1, timer.count());
        assertEquals(3.0, timer.totalTime(TimeUnit.SECONDS), 0.000_001);
        assertEquals(1.0, count("vertique.job.dispatches"));
    }

    @Test
    @DisplayName("a zero wait is a valid sample")
    void zeroWaitIsRecorded() {
        interceptor.onDispatch(context(JobType.DELAYED, 0, "mail", DUE, DUE));

        assertEquals(1, samples("vertique.job.wait.time"));
    }

    @Test
    @DisplayName("a missing, reversed or unrepresentable interval keeps the dispatch count and records no wait")
    void invalidWaitIntervals() {
        interceptor.onDispatch(context(JobType.DELAYED, 0, "mail", null, DUE));
        interceptor.onDispatch(context(JobType.DELAYED, 0, "mail", DUE, null));
        interceptor.onDispatch(context(JobType.DELAYED, 0, "mail", DUE, DUE.minusMillis(1)));
        interceptor.onDispatch(context(JobType.DELAYED, 0, "mail", Instant.MIN, Instant.MAX));

        assertEquals(4.0, count("vertique.job.dispatches"));
        assertEquals(0, samples("vertique.job.wait.time"));
    }

    @Test
    @DisplayName("only a delayed dispatch beyond attempt zero counts as a retry")
    void retriesAreRedispatches() {
        JobDispatchContext first = delayed(0);
        interceptor.onDispatch(first);
        interceptor.onComplete(first, Result.failure(new IllegalStateException("boom")), DUE, DUE);
        assertEquals(0.0, count("vertique.job.retries"));

        interceptor.onDispatch(delayed(1));
        assertEquals(
                1.0,
                registry.get("vertique.job.retries")
                        .tags("type", "DELAYED", "queue", "mail")
                        .counter()
                        .count());

        interceptor.onDispatch(delayed(0));
        JobDispatchContext cron = context(JobType.CRON, 1, "mail", DUE, DUE);
        interceptor.onDispatch(cron);
        interceptor.onComplete(cron, Result.failure(new IllegalStateException("boom")), DUE, DUE);
        interceptor.onDispatch(context(JobType.BATCH, 2, "mail", DUE, DUE));

        assertEquals(1.0, count("vertique.job.retries"));
    }

    @Test
    @DisplayName("a successful reply is timed once, from the callback instants")
    void successfulReply() {
        interceptor.onComplete(delayed(0), Result.success("ok"), DUE, DUE.plusMillis(250));

        Timer timer = registry.get("vertique.job.executions")
                .tags("type", "DELAYED", "queue", "mail", "outcome", "success", "error.type", "none")
                .timer();
        assertEquals(1, timer.count());
        assertEquals(250.0, timer.totalTime(TimeUnit.MILLISECONDS), 0.001);
        assertEquals(1, samples("vertique.job.executions"));
    }

    @Test
    @DisplayName("a failed reply and a missing result get their own classification; a reversed interval gets none")
    void anomalousReplies() {
        interceptor.onComplete(delayed(0), Result.failure(new IllegalStateException("boom")), DUE, DUE.plusMillis(5));
        interceptor.onComplete(delayed(0), null, DUE, DUE.plusMillis(5));
        interceptor.onComplete(delayed(0), Result.success("ok"), DUE, DUE.minusMillis(5));
        interceptor.onComplete(delayed(0), Result.success("ok"), null, DUE);
        interceptor.onComplete(delayed(0), Result.success("ok"), DUE, null);

        assertEquals(2, samples("vertique.job.executions"));
        assertEquals(
                1,
                registry.get("vertique.job.executions")
                        .tags("outcome", "failure", "error.type", "handler")
                        .timer()
                        .count());
        assertEquals(
                1,
                registry.get("vertique.job.executions")
                        .tags("outcome", "unknown", "error.type", "invalid_reply")
                        .timer()
                        .count());
    }

    @Test
    @DisplayName("thousands of distinct inputs produce only the declared tags and the configured vocabulary")
    void tagsAreBounded() {
        for (int i = 0; i < 10_000; i++) {
            String queue = i % 2 == 0 ? "mail" : "tenant-" + i;
            JobDispatchContext ctx = new JobDispatchContext(
                    "job-" + i,
                    UUID.randomUUID(),
                    JobType.DELAYED,
                    1,
                    5,
                    queue,
                    DUE,
                    DUE,
                    Map.of("param", "value-" + i),
                    Map.of("attribute", "value-" + i),
                    "scope-" + i);
            interceptor.onDispatch(ctx);
            interceptor.onComplete(ctx, Result.failure(new IllegalStateException("message-" + i)), DUE, DUE);
        }
        interceptor.onDispatch(context(JobType.DELAYED, 0, null, DUE, DUE));
        interceptor.onDispatch(context(JobType.DELAYED, 0, "other", DUE, DUE));

        Set<String> tags = registry.getMeters().stream()
                .flatMap(meter -> meter.getId().getTags().stream())
                .map(tag -> tag.getKey() + "=" + tag.getValue())
                .collect(Collectors.toSet());
        assertEquals(
                Set.of("type=DELAYED", "queue=mail", "queue=other", "outcome=failure", "error.type=handler"), tags);
        for (Meter meter : registry.getMeters()) {
            Set<String> expected = meter.getId().getName().equals("vertique.job.executions")
                    ? Set.of("type", "queue", "outcome", "error.type")
                    : Set.of("type", "queue");
            assertEquals(
                    expected, meter.getId().getTags().stream().map(Tag::getKey).collect(Collectors.toSet()));
        }
    }

    @Test
    @DisplayName("disabled meters register nothing")
    void disabled() {
        JobMetricsInterceptor inert =
                new JobMetricsInterceptor(new JobEventMeters(registry, false, JobMetricsConfig.defaults()));

        inert.onDispatch(delayed(1));
        inert.onComplete(delayed(1), Result.success("ok"), DUE, DUE.plusMillis(1));

        assertEquals(0, registry.getMeters().size());
    }
}
