// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("Job queue probe contract")
class JobQueueProbeContractTest {

    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");
    private static final JobQueueBucket EMPTY = new JobQueueBucket(0, null);

    @Test
    @DisplayName("queue names are returned as an immutable snapshot of the input")
    void namesAreSnapshotted() {
        Set<String> input = new HashSet<>(Set.of("cron", "mail.v2", "Reports_1"));
        Set<String> names = JobQueueProbe.requireQueueNames(input);
        input.add("late");

        assertEquals(Set.of("cron", "mail.v2", "Reports_1"), names);
        assertThrows(UnsupportedOperationException.class, () -> names.add("more"));
    }

    @Test
    @DisplayName("at most sixteen names are accepted")
    void nameCountIsBounded() {
        Set<String> sixteen = IntStream.range(0, 16).mapToObj(i -> "q" + i).collect(Collectors.toSet());
        assertEquals(16, JobQueueProbe.requireQueueNames(sixteen).size());

        Set<String> seventeen = new HashSet<>(sixteen);
        seventeen.add("q16");
        assertThrows(IllegalArgumentException.class, () -> JobQueueProbe.requireQueueNames(seventeen));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "other",
                "",
                " ",
                "-mail",
                ".mail",
                "ma il",
                "mail/x",
                "mäil",
                "eyJhbGci",
                "AKIAEXAMPLE",
                "ghp_abc",
                "xoxb-1",
                "xoxp-1"
            })
    @DisplayName("an unsafe name is rejected with a message that does not repeat it")
    void unsafeNamesAreRejectedWithoutEcho(String name) {
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> JobQueueProbe.requireQueueNames(Set.of(name)));

        if (!name.isBlank() && !name.equals(JobQueueProbe.OTHER)) {
            assertFalse(failure.getMessage().contains(name));
        }
    }

    @Test
    @DisplayName("a name may hold 63 characters and not 64")
    void nameLengthIsBounded() {
        assertEquals(1, JobQueueProbe.requireQueueNames(Set.of("a".repeat(63))).size());
        assertThrows(IllegalArgumentException.class, () -> JobQueueProbe.requireQueueNames(Set.of("a".repeat(64))));
    }

    @Test
    @DisplayName("a bucket carries an oldest instant exactly when it counts due work")
    void bucketInvariants() {
        assertEquals(3, new JobQueueBucket(3, NOW).due());
        assertThrows(IllegalArgumentException.class, () -> new JobQueueBucket(-1, null));
        assertThrows(IllegalArgumentException.class, () -> new JobQueueBucket(0, NOW));
        assertThrows(IllegalArgumentException.class, () -> new JobQueueBucket(1, null));
    }

    @Test
    @DisplayName("a sample copies its buckets")
    void sampleIsImmutable() {
        Map<String, JobQueueBucket> input = new HashMap<>(Map.of("other", EMPTY));
        JobQueueSample sample = new JobQueueSample(NOW, input);
        input.put("late", EMPTY);

        assertEquals(Map.of("other", EMPTY), sample.buckets());
        assertThrows(UnsupportedOperationException.class, () -> sample.buckets().put("more", EMPTY));
    }

    @Test
    @DisplayName("a sample needs the overflow bucket and no due instant after its own timestamp")
    void sampleInvariants() {
        assertThrows(IllegalArgumentException.class, () -> new JobQueueSample(NOW, Map.of("mail", EMPTY)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new JobQueueSample(NOW, Map.of("other", new JobQueueBucket(1, NOW.plusMillis(1)))));
        assertEquals(
                NOW,
                new JobQueueSample(NOW, Map.of("other", new JobQueueBucket(1, NOW)))
                        .buckets()
                        .get("other")
                        .oldestDueAt());
    }
}
