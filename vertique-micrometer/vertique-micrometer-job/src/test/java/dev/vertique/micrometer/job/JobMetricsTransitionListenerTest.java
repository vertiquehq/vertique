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
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Job persisted-transition meters")
class JobMetricsTransitionListenerTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final JobEventMeters meters =
            new JobEventMeters(registry, true, new JobMetricsConfig(Set.of("mail"), false, 5_000L));
    private final JobMetricsTransitionListener listener = new JobMetricsTransitionListener(meters);

    private static JobExecutionStateTransitionEvent event(JobState state, String queue) {
        return new JobExecutionStateTransitionEvent(
                UUID.randomUUID(),
                "invoice-42",
                JobType.DELAYED,
                queue,
                state,
                0,
                5,
                "com.example.SecretException",
                NOW,
                NOW,
                NOW,
                NOW,
                DurableMetadata.empty(),
                "tenant-a");
    }

    private double transitions(JobState state) {
        return registry.get("vertique.job.transitions")
                .tags("type", "DELAYED", "queue", "mail", "state", state.name())
                .counter()
                .count();
    }

    @Test
    @DisplayName("each delivered state is counted once and only dead letters add to the dead-letter counter")
    void countsDeliveredStates() {
        listener.onStateTransition(event(JobState.FAILED, "mail"));
        listener.onStateTransition(event(JobState.ABANDONED, "mail"));
        listener.onStateTransition(event(JobState.DEAD_LETTER, "mail"));

        assertEquals(1.0, transitions(JobState.FAILED));
        assertEquals(1.0, transitions(JobState.ABANDONED));
        assertEquals(1.0, transitions(JobState.DEAD_LETTER));
        assertEquals(
                1.0,
                registry.get("vertique.job.dead.letter")
                        .tags("type", "DELAYED", "queue", "mail")
                        .counter()
                        .count());
        assertEquals(
                Set.of("vertique.job.transitions", "vertique.job.dead.letter"),
                registry.getMeters().stream().map(m -> m.getId().getName()).collect(Collectors.toSet()));
        assertEquals(3, registry.find("vertique.job.transitions").counters().size());
    }

    @Test
    @DisplayName("an unlisted queue collapses to other and no event detail becomes a tag")
    void unlistedQueue() {
        listener.onStateTransition(event(JobState.SUCCEEDED, "tenant-a-private"));

        assertEquals(
                Set.of(Tag.of("type", "DELAYED"), Tag.of("queue", "other"), Tag.of("state", "SUCCEEDED")),
                Set.copyOf(registry.get("vertique.job.transitions")
                        .counter()
                        .getId()
                        .getTags()));
    }

    @Test
    @DisplayName("a reply is timed on its own; without a delivered event no transition is counted")
    void replyWithoutPersistedEvent() {
        JobDispatchContext ctx = new JobDispatchContext(
                "invoice-42", UUID.randomUUID(), JobType.DELAYED, 0, 5, "mail", NOW, NOW, Map.of(), Map.of());

        new JobMetricsInterceptor(meters).onComplete(ctx, Result.success("ok"), NOW, NOW.plusMillis(250));

        assertEquals(1, registry.get("vertique.job.executions").timer().count());
        assertEquals(0, registry.find("vertique.job.transitions").counters().size());
    }

    @Test
    @DisplayName("a reply followed by a persisted success is timed once, and a timeout without a reply is only counted")
    void replyAndTimeoutAreIndependent() {
        JobDispatchContext ctx = new JobDispatchContext(
                "invoice-42", UUID.randomUUID(), JobType.DELAYED, 0, 5, "mail", NOW, NOW, Map.of(), Map.of());

        new JobMetricsInterceptor(meters).onComplete(ctx, Result.success("ok"), NOW, NOW.plusMillis(250));
        listener.onStateTransition(event(JobState.SUCCEEDED, "mail"));
        listener.onStateTransition(event(JobState.FAILED, "mail"));

        assertEquals(1, registry.get("vertique.job.executions").timer().count());
        assertEquals(1.0, transitions(JobState.SUCCEEDED));
        assertEquals(1.0, transitions(JobState.FAILED));
    }

    @Test
    @DisplayName("disabled meters register nothing")
    void disabled() {
        new JobMetricsTransitionListener(new JobEventMeters(registry, false, JobMetricsConfig.defaults()))
                .onStateTransition(event(JobState.DEAD_LETTER, "mail"));

        assertEquals(0, registry.getMeters().size());
    }
}
