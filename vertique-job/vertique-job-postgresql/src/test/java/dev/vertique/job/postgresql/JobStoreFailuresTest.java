// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.db.exception.ConnectionException;
import dev.vertique.db.exception.DataAccessException;
import dev.vertique.db.exception.DeadlockException;
import dev.vertique.db.exception.OptimisticLockingFailureException;
import dev.vertique.db.exception.PessimisticLockingFailureException;
import dev.vertique.db.exception.QueryTimeoutException;
import dev.vertique.db.exception.TransactionDeadlineExceededException;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.exception.JobPayloadTooLargeException;
import dev.vertique.job.exception.JobStoreException;
import dev.vertique.job.exception.JobStoreUnavailableException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies how {@link JobStoreFailures} classifies failures for the public job API. */
class JobStoreFailuresTest {

    private final PgDbExceptionMapper mapper = new PgDbExceptionMapper();

    @Test
    @DisplayName("transient and locking failures become unavailable, with the translated failure as cause")
    void transientFailures() {
        List<DataAccessException> failures = List.of(
                new ConnectionException("x", new RuntimeException()),
                new QueryTimeoutException("x", new RuntimeException()),
                new DeadlockException("x", new RuntimeException(), "40P01"),
                new OptimisticLockingFailureException("x", new RuntimeException(), "40001"),
                new PessimisticLockingFailureException("x", new RuntimeException(), "55P03"));

        for (DataAccessException failure : failures) {
            Throwable mapped = JobStoreFailures.translate(mapper, failure, "op");

            assertInstanceOf(JobStoreUnavailableException.class, mapped);
            assertSame(failure, mapped.getCause());
        }
    }

    @Test
    @DisplayName("other data-access failures, including a deadline, are not retryable")
    void otherFailures() {
        List<DataAccessException> failures =
                List.of(new DataAccessException("x"), new TransactionDeadlineExceededException("x"));

        for (DataAccessException failure : failures) {
            Throwable mapped = JobStoreFailures.translate(mapper, failure, "op");

            assertInstanceOf(JobStoreException.class, mapped);
            assertSame(failure, mapped.getCause());
        }
    }

    @Test
    @DisplayName("an unclassified failure is a store failure that retains it in the cause chain")
    void decodingFailure() {
        var failure = new IllegalArgumentException("bad label");

        Throwable mapped = JobStoreFailures.translate(mapper, failure, "op");

        assertInstanceOf(JobStoreException.class, mapped);
        assertSame(failure, mapped.getCause().getCause());
    }

    @Test
    @DisplayName("the public message does not repeat driver or SQL text")
    void messageIsSanitized() {
        Throwable mapped = JobStoreFailures.translate(mapper, new DataAccessException("SELECT secret FROM t"), "op");

        assertFalse(mapped.getMessage().contains("secret"));
    }

    @Test
    @DisplayName("already classified failures pass through unchanged")
    void passThrough() {
        List<Throwable> failures = List.of(
                new ValidationException("x"),
                new JobExecutionNotFoundException(),
                new JobPayloadTooLargeException(),
                new JobStoreException("x", null),
                new JobStoreUnavailableException("x", null));

        for (Throwable failure : failures) {
            assertSame(failure, JobStoreFailures.translate(mapper, failure, "op"));
        }
    }
}
