// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.exception.ConflictException;
import dev.vertique.core.exception.NotFoundException;
import dev.vertique.core.exception.TechnicalException;
import dev.vertique.core.exception.UnavailableException;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.exception.JobOperationConflictException;
import dev.vertique.job.exception.JobPayloadTooLargeException;
import dev.vertique.job.exception.JobStoreException;
import dev.vertique.job.exception.JobStoreUnavailableException;
import dev.vertique.job.operations.JobConflictReason;
import java.time.Instant;
import java.util.EnumMap;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies the query result values with behavior and the semantic roots of the job exceptions. */
class JobQueryValuesTest {

    @Test
    @DisplayName("statistics snapshot their counts and expose them immutably")
    void statsCountsAreImmutable() {
        var counts = new EnumMap<JobState, Long>(JobState.class);
        counts.put(JobState.FAILED, 2L);
        var stats = new JobExecutionStats(Instant.EPOCH, counts, 0, 0, null);

        counts.put(JobState.FAILED, 9L);

        assertEquals(2L, stats.counts().get(JobState.FAILED));
        assertThrows(UnsupportedOperationException.class, () -> stats.counts().put(JobState.FAILED, 1L));
    }

    @Test
    @DisplayName("detail exposes the scope of its summary")
    void detailDelegatesScope() {
        var summary = new JobExecutionSummary(
                UUID.randomUUID(),
                "eu/shop",
                "job",
                JobType.DELAYED,
                "handler",
                "queue",
                JobState.ENQUEUED,
                0,
                5,
                0,
                Instant.EPOCH,
                null,
                null,
                null,
                null);
        var detail = new JobExecutionDetail(
                summary, Instant.EPOCH, new JobProgressCounts(0, 0, 0), null, null, false, false);

        assertEquals("eu/shop", detail.scopeKey());
    }

    @Test
    @DisplayName("store failures carry their retryability and keep their cause")
    void storeFailures() {
        var cause = new IllegalStateException("boom");
        var unavailable = new JobStoreUnavailableException("unavailable", cause);
        var failure = new JobStoreException("failed", cause);

        assertInstanceOf(UnavailableException.class, unavailable);
        assertInstanceOf(TechnicalException.class, failure);
        assertTrue(unavailable.retryable());
        assertFalse(failure.retryable());
        assertSame(cause, unavailable.getCause());
        assertSame(cause, failure.getCause());
    }

    @Test
    @DisplayName("domain failures extend their semantic roots")
    void domainFailures() {
        assertInstanceOf(NotFoundException.class, new JobExecutionNotFoundException());
        assertInstanceOf(ConflictException.class, new JobPayloadTooLargeException());
        var conflict = new JobOperationConflictException(JobConflictReason.KEY_IN_USE);
        assertInstanceOf(ConflictException.class, conflict);
        assertEquals(JobConflictReason.KEY_IN_USE, conflict.reason());
    }
}
