// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dev.vertique.core.exception.ConflictException;
import dev.vertique.core.exception.NotFoundException;
import dev.vertique.core.exception.ValidationException;
import dev.vertique.db.exception.OptimisticLockingFailureException;
import dev.vertique.db.exception.PessimisticLockingFailureException;
import dev.vertique.db.exception.TransientDataAccessException;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.job.exception.JobStoreException;
import dev.vertique.job.exception.JobStoreUnavailableException;

/**
 * Maps the failures of the job query and command services at their API boundary.
 *
 * <p>Validation, not-found and conflict failures and already mapped store failures pass through unchanged. Any other
 * failure is first translated to the database exception hierarchy and then becomes a
 * {@link JobStoreUnavailableException} when it is transient or a locking failure, and a {@link JobStoreException}
 * otherwise, with the translated failure as the cause. The message carries only the operation and the category,
 * never SQL, driver text or stored content.
 */
final class JobStoreFailures {

    private JobStoreFailures() {}

    /**
     * Maps a failure for the public API.
     *
     * @param exceptionMapper the PostgreSQL failure mapper
     * @param failure         the failure to map
     * @param operation       a fixed name of the public operation that failed
     * @return the failure to expose
     */
    static Throwable translate(PgDbExceptionMapper exceptionMapper, Throwable failure, String operation) {
        if (failure instanceof ValidationException
                || failure instanceof NotFoundException
                || failure instanceof ConflictException
                || failure instanceof JobStoreException
                || failure instanceof JobStoreUnavailableException) {
            return failure;
        }
        Throwable translated = exceptionMapper.translate(failure, operation);
        if (translated instanceof TransientDataAccessException
                || translated instanceof OptimisticLockingFailureException
                || translated instanceof PessimisticLockingFailureException) {
            return new JobStoreUnavailableException(
                    "Job store unavailable during " + operation + " [transient]", translated);
        }
        return new JobStoreException("Job store failure during " + operation + " [persistence]", translated);
    }
}
