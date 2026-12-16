// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * One observation of the due delayed work, as returned by {@link JobQueueProbe#sample(java.util.Set)}.
 *
 * @param asOf    the store timestamp the observation was made at
 * @param buckets the buckets by queue name, including {@link JobQueueProbe#OTHER}; immutable
 */
public record JobQueueSample(Instant asOf, Map<String, JobQueueBucket> buckets) {

    /**
     * Validates the sample and copies its buckets.
     *
     * @throws NullPointerException     if an argument, a key or a bucket is {@code null}
     * @throws IllegalArgumentException if the {@link JobQueueProbe#OTHER} bucket is missing or a bucket's oldest due
     *                                  time is later than {@code asOf}
     */
    public JobQueueSample {
        Objects.requireNonNull(asOf, "asOf");
        buckets = Map.copyOf(Objects.requireNonNull(buckets, "buckets"));
        if (!buckets.containsKey(JobQueueProbe.OTHER)) {
            throw new IllegalArgumentException("buckets must contain the overflow bucket");
        }
        for (JobQueueBucket bucket : buckets.values()) {
            if (bucket.oldestDueAt() != null && bucket.oldestDueAt().isAfter(asOf)) {
                throw new IllegalArgumentException("oldestDueAt must not be later than asOf");
            }
        }
    }
}
