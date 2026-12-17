// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql.maintenance;

import dev.vertique.job.JobContext;
import dev.vertique.job.postgresql.PgJobRepository;
import io.vertx.core.Future;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes finished job executions once they are older than the configured retention. Scheduled as a
 * {@code SINGLE_INSTANCE} cron job by {@link JobMaintenanceCron}.
 *
 * <p>One run deletes in batches of {@link JobRetentionConfig#batchSize()}, each its own short
 * transaction, and stops at the first batch that comes back short (nothing more qualified that no other
 * transaction held) or
 * after {@link #MAX_BATCHES_PER_RUN} batches, whichever is first. The cap keeps one run from
 * working for hours after a long gap; the next run continues. At the default batch size a run
 * removes at most 100 000 executions, and the default cadence of 15 minutes allows about nine
 * million a day.
 *
 * <p>A failed batch fails the run, so the cron tracking record shows it, and the next run starts
 * again from the oldest qualifying execution.
 *
 * <p>When the run belongs to a cron execution it reports to that execution's {@link JobContext}: every
 * finished batch adds its count to the progress, the run stops before the next batch once cancellation
 * is requested (a batch already running finishes first, and the next scheduled run continues), and one log
 * line says how the run ended.
 */
@Singleton
public final class JobRetentionService {

    /** The most batches one run deletes before it leaves the rest to the next run. */
    static final int MAX_BATCHES_PER_RUN = 100;

    private static final Logger log = LoggerFactory.getLogger(JobRetentionService.class);

    private final PgJobRepository repository;
    private final JobRetentionConfig config;

    /**
     * Creates the retention service.
     *
     * @param repository the PostgreSQL job repository that owns the delete
     * @param config     the retention age and batch size
     */
    @Inject
    public JobRetentionService(PgJobRepository repository, JobRetentionConfig config) {
        this.repository = repository;
        this.config = config.validate();
    }

    /**
     * Runs one retention pass.
     *
     * @return a future that completes when the pass is done; fails with the repository's cause if a
     *         batch fails
     */
    public Future<Void> purgeFinishedExecutions() {
        return purgeFinishedExecutions(null);
    }

    /**
     * Runs one retention pass for a cron execution.
     *
     * @param job the execution to report progress and logs to and to check for cancellation, or
     *            {@code null} for a run outside one
     * @return a future that completes when the pass is done, or when it stopped on cancellation; fails with
     *         the repository's cause if a batch fails
     */
    Future<Void> purgeFinishedExecutions(@Nullable JobContext job) {
        return purgeBatches(job, 0, 0L);
    }

    private Future<Void> purgeBatches(@Nullable JobContext job, int batches, long deleted) {
        if (job != null && job.isCancelled()) {
            return finishCancelled(job, batches, deleted);
        }
        Future<Integer> batch;
        try {
            batch = repository.purgeTerminalExecutions(
                    Duration.ofSeconds(config.retentionSeconds()), config.batchSize());
        } catch (RuntimeException e) {
            batch = Future.failedFuture(e);
        }
        return batch.compose(removed -> {
            int count = removed == null ? 0 : removed;
            long total = deleted + count;
            int done = batches + 1;
            report(job, done, count, total);
            if (count >= config.batchSize() && done < MAX_BATCHES_PER_RUN) {
                return purgeBatches(job, done, total);
            }
            boolean capped = count >= config.batchSize();
            if (total > 0) {
                log.info(
                        "Job execution retention removed {} finished executions in {} batches{}",
                        total,
                        done,
                        capped ? " (run cap reached; the next run continues)" : "");
                note(
                        job,
                        "Removed " + total + " finished executions in " + done + " batches"
                                + (capped ? " (run cap reached; the next run continues)" : ""));
            } else {
                log.debug("Job execution retention removed 0 executions");
            }
            return Future.succeededFuture();
        });
    }

    private Future<Void> finishCancelled(JobContext job, int batches, long deleted) {
        String message = "Retention stopped on cancellation after " + batches + " batches and " + deleted
                + " removed executions; the next run continues";
        log.info("Job execution retention stopped on cancellation after {} batches ({} removed)", batches, deleted);
        job.progress().setStatus(message);
        note(job, message);
        return Future.succeededFuture();
    }

    // Counts only, and never a failure: a context that cannot take a report must not fail the purge.
    private void report(@Nullable JobContext job, int batchNumber, int count, long total) {
        if (job == null) {
            return;
        }
        try {
            job.progress().incrementSucceeded(count);
            job.progress()
                    .setStatus(
                            "Batch " + batchNumber + " removed " + count + " executions (" + total + " in this run)");
        } catch (RuntimeException e) {
            log.debug(
                    "Job execution retention could not report progress ({})",
                    e.getClass().getName());
        }
    }

    private void note(@Nullable JobContext job, String message) {
        if (job == null) {
            return;
        }
        try {
            job.logger().info(message);
        } catch (RuntimeException e) {
            log.debug(
                    "Job execution retention could not write the job log ({})",
                    e.getClass().getName());
        }
    }
}
