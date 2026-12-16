// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.pagination.Page;
import dev.vertique.core.pagination.PageRequest;
import dev.vertique.job.exception.JobExecutionNotFoundException;
import dev.vertique.job.exception.JobPayloadTooLargeException;
import dev.vertique.job.exception.JobStoreException;
import dev.vertique.job.exception.JobStoreUnavailableException;
import io.vertx.core.Future;
import java.util.Set;
import java.util.UUID;

/**
 * Read-only queries over persisted job executions, their logs and the recorded cron schedules.
 *
 * <p>This is a trusted application API. It consults no security context or ambient scope. A host that exposes it
 * authorizes access itself: it restricts collection queries with the scope keys of their filters, and for a method
 * that takes an execution ID it first compares {@link #getScopeKey(UUID)} with the scopes the caller may access.
 *
 * <p>All arguments are required. No method throws for an operational outcome; every failure fails the returned
 * future:
 *
 * <ul>
 *   <li>{@link ValidationException} for a missing argument, a page limit over 100, or a page cursor that is
 *       malformed, backward or does not fit the listing
 *   <li>{@link JobExecutionNotFoundException} for an execution ID that does not exist, including a purged one
 *   <li>{@link JobPayloadTooLargeException} for stored input over the size limit of {@link #payload(UUID)}
 *   <li>{@link JobStoreUnavailableException} for a transient store failure
 *   <li>{@link JobStoreException} for any other persistence or result-decoding failure
 * </ul>
 *
 * <p>Listings page forward only, with 1 to 100 rows per page. Start with {@link PageRequest#first(int)} and continue
 * with {@link PageRequest#after(String, int)} and {@link Page#nextCursorToken()}, passing the same filter and order
 * again. The limit of the request sets the page size and may change between pages. A result never carries a
 * previous-page token. A token is opaque and only a position: it does not restrict or widen what a filter selects.
 */
public interface JobExecutionQueryService {

    /**
     * Lists the executions matching a filter.
     *
     * @param filter the selection
     * @param sort   the order, which must stay the same across the pages of one listing
     * @param page   the page to read
     * @return a future of the page
     */
    Future<Page<JobExecutionSummary>> list(JobExecutionFilter filter, JobExecutionSort sort, PageRequest page);

    /**
     * Counts the executions matching a filter at one database observation time.
     *
     * <p>The filter must carry both {@link JobExecutionFilter#createdFrom()} and
     * {@link JobExecutionFilter#createdBefore()}, at most 24 hours apart; otherwise the future fails with
     * {@link ValidationException} before the store is accessed. This also holds for a filter that matches nothing.
     * A query that exceeds the store's time budget fails with {@link JobStoreUnavailableException}.
     *
     * @param filter the selection, including the creation window
     * @return a future of the counts
     */
    Future<JobExecutionStats> stats(JobExecutionFilter filter);

    /**
     * Returns the stored scope of an execution, without reading anything else of it. The scope of an execution never
     * changes.
     *
     * @param executionId the execution ID
     * @return a future of the scope key
     */
    Future<String> getScopeKey(UUID executionId);

    /**
     * Returns the detail projection of an execution.
     *
     * @param executionId the execution ID
     * @return a future of the detail
     */
    Future<JobExecutionDetail> getById(UUID executionId);

    /**
     * Returns the bounded diagnostic text of an execution.
     *
     * @param executionId the execution ID
     * @return a future of the diagnostics
     */
    Future<JobDiagnostics> diagnostics(UUID executionId);

    /**
     * Returns the stored input of an execution. Input whose combined UTF-8 size exceeds 1,048,576 bytes fails with
     * {@link JobPayloadTooLargeException} and is not transferred from the store.
     *
     * @param executionId the execution ID
     * @return a future of the input
     */
    Future<JobInput> payload(UUID executionId);

    /**
     * Lists the persisted log entries of an execution, newest first. An execution without matching entries yields an
     * empty page; a missing execution fails with {@link JobExecutionNotFoundException}.
     *
     * @param executionId the execution ID
     * @param levels      the levels to include; empty includes every level
     * @param page        the page to read
     * @return a future of the page
     */
    Future<Page<JobLogItem>> logs(UUID executionId, Set<JobLogLevel> levels, PageRequest page);

    /**
     * Lists the recorded cron schedules matching a filter, by job ID ascending.
     *
     * @param filter the selection
     * @param page   the page to read
     * @return a future of the page
     */
    Future<Page<JobScheduleSummary>> schedules(JobScheduleFilter filter, PageRequest page);
}
