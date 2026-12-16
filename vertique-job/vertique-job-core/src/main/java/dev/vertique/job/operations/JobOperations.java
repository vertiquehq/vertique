// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.operations;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.exception.JobOperationConflictException;
import dev.vertique.job.exception.JobStoreException;
import dev.vertique.job.exception.JobStoreUnavailableException;
import io.vertx.core.Future;
import java.util.UUID;

/**
 * Operator commands on persisted job executions.
 *
 * <p>This is a trusted application API. It consults no security context or ambient scope: a host that exposes it
 * authorizes the caller, including a check of the execution's stored scope, before it issues a command.
 *
 * <p>Each command names one execution and the zero-based attempt number the caller observed, so it never acts on a
 * later attempt. Every failure fails the returned future:
 *
 * <ul>
 *   <li>{@link ValidationException} for a missing ID or a negative attempt number
 *   <li>{@link JobExecutionNotFoundException} for an execution that does not exist, including a purged one
 *   <li>{@link JobOperationConflictException} for a command the execution's current row does not permit
 *   <li>{@link JobStoreUnavailableException} for a transient store failure, after which the commit outcome can be
 *       unknown
 *   <li>{@link JobStoreException} for any other persistence or result-decoding failure
 * </ul>
 */
public interface JobOperations {

    /**
     * Cancels the processing attempt of a delayed execution. Repeating the command for an attempt that is already
     * cancelled succeeds without a change.
     *
     * <p>The cancellation is durable when the future succeeds. Stopping the running handler is cooperative and not
     * guaranteed.
     *
     * @param executionId           the execution ID
     * @param expectedAttemptNumber the zero-based attempt number the caller observed
     * @return a future of the outcome
     */
    Future<JobCancellation> cancel(UUID executionId, int expectedAttemptNumber);

    /**
     * Retries a dead-lettered delayed execution by enqueueing a new execution with the same input. The source stays
     * dead-lettered and records the successor's ID; repeating the command while the source exists returns that ID
     * without enqueueing again.
     *
     * @param executionId           the ID of the dead-lettered execution
     * @param expectedAttemptNumber the zero-based attempt number the caller observed
     * @return a future of the outcome
     */
    Future<JobRetry> retry(UUID executionId, int expectedAttemptNumber);
}
