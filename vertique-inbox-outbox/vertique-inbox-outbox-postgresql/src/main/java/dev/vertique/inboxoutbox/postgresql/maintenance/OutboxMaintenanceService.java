// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql.maintenance;

import dev.vertique.inboxoutbox.InboxOutboxCleanupConfig;
import dev.vertique.inboxoutbox.InboxRepository;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.job.JobContext;
import io.vertx.core.CompositeFuture;
import io.vertx.core.Future;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INTERNAL framework seam — the maintenance logic the framework's cron job runs; not an
 * application contract and outside the maturity promise.
 *
 * <p>Cluster-wide maintenance operations for the inbox/outbox tables. Scheduled as
 * {@code SINGLE_INSTANCE} cron jobs by {@link OutboxMaintenanceCron}.
 *
 * <ol>
 *   <li>{@link #recoverStaleLeases()} — resets entries stuck in {@code PROCESSING} state beyond
 *       the configured lease timeout, then retires up to one relay batch of expired pending reserved
 *       deadline entries. Idempotent; safe under any cron cadence.</li>
 *   <li>{@link #cleanup()} — deletes old published, dead-letter, discarded and inbox rows in batches
 *       according to the configured retention windows.</li>
 * </ol>
 *
 * <h2>Cleanup failure contract</h2>
 *
 * <p>{@link #cleanup()} performs four independent operations and reports a single composite
 * outcome to the cron timeline:
 * <ul>
 *   <li>Starts all four cleanups concurrently and <strong>never short-circuits</strong> — all
 *       four repository calls always run (subject to whatever the repository's synchronous
 *       contract permits).</li>
 *   <li>Returns success only when all four succeed.</li>
 *   <li>Returns failure with an {@link OutboxMaintenanceException} carrying every underlying
 *       cause as a suppressed exception when one or more fail.</li>
 * </ul>
 *
 * <p>This makes the cron tracking record accurately reflect partial failures — silently logging
 * and returning success would mark failed maintenance as successful in {@code cron_execution}.
 *
 * <h2>Job context</h2>
 *
 * <p>The cron entry point passes the {@link JobContext} of its execution to the package-private
 * overloads; the public methods run without one. With a context, each operation first checks
 * {@link JobContext#isCancelled()} and fails with a {@link CancellationException} without touching
 * the database when cancellation was already requested. Operations already started always run to
 * completion and are awaited, because they are bounded single statements. Progress counts operations
 * as they settle, and the job log receives one non-sensitive summary line per call: counts, labels
 * and exception class names only.
 */
@Singleton
public final class OutboxMaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(OutboxMaintenanceService.class);

    private static final String[] LABELS = {"published", "deadLetter", "discarded", "inbox"};

    private final OutboxRepository outboxRepository;
    private final InboxRepository inboxRepository;
    private final OutboxRelayConfig relayConfig;
    private final InboxOutboxCleanupConfig cleanupConfig;

    /**
     * Creates a new maintenance service.
     *
     * @param outboxRepository repository for outbox-side maintenance (reclaimStale, cleanupPublished,
     *                         cleanupDeadLetter, cleanupDiscarded)
     * @param inboxRepository  repository for inbox-side maintenance (cleanup)
     * @param relayConfig      relay configuration (used for {@link OutboxRelayConfig#leaseTimeoutMs()}
     *                         when resetting stale leases)
     * @param cleanupConfig    cleanup configuration (retention windows and batch size)
     */
    @Inject
    public OutboxMaintenanceService(
            OutboxRepository outboxRepository,
            InboxRepository inboxRepository,
            OutboxRelayConfig relayConfig,
            InboxOutboxCleanupConfig cleanupConfig) {
        this.outboxRepository = outboxRepository;
        this.inboxRepository = inboxRepository;
        this.relayConfig = relayConfig;
        this.cleanupConfig = cleanupConfig;
    }

    /**
     * Resets outbox entries stuck in {@code PROCESSING} beyond the configured lease timeout, then retires
     * expired pending entries of the reserved deadline destination type.
     *
     * <p>Every pass runs the retirement after the reclaim, whether or not the reclaim succeeded, for at most one
     * configured relay batch ({@link OutboxRelayConfig#batchSize()}). It does not depend on a relay, a handler, free
     * capacity or an eligible head, so expired entries cannot keep later work waiting. Only the number of retired
     * entries is observed.
     *
     * @return a future that completes when the pass is done; fails with the cause of the reclaim, or else of the
     *         retirement, on error
     */
    public Future<Void> recoverStaleLeases() {
        return recoverStaleLeases(null);
    }

    /**
     * Runs {@link #recoverStaleLeases()} for one job execution.
     *
     * @param context the execution's context, or {@code null} when there is none
     * @return the outcome of the reclaim, or a failure with a {@link CancellationException} when the
     *         execution was already cancelled and nothing ran
     */
    Future<Void> recoverStaleLeases(JobContext context) {
        if (isCancelled(context)) {
            return cancelled(context, "Outbox stale lease recovery");
        }
        report(context, c -> c.progress().setTotal(1));
        return outboxRepository
                .reclaimStale(Duration.ofMillis(relayConfig.leaseTimeoutMs()))
                .transform(reclaimed -> sweepExpired().transform(swept -> {
                    if (reclaimed.failed()) {
                        return Future.<Integer>failedFuture(reclaimed.cause());
                    }
                    if (swept.failed()) {
                        return Future.<Integer>failedFuture(swept.cause());
                    }
                    Integer count = swept.result();
                    return Future.succeededFuture(count == null ? 0 : count);
                }))
                .andThen(ar -> report(context, c -> {
                    if (ar.succeeded()) {
                        c.progress().incrementSucceeded();
                        c.progress().setStatus("Stale lease recovery finished");
                        String message = "Outbox stale lease recovery finished";
                        if (ar.result() > 0) {
                            message += ", retired " + ar.result() + " expired entries";
                        }
                        c.logger().info(message);
                    } else {
                        c.progress().incrementFailed();
                        c.progress().setStatus("Stale lease recovery failed");
                        c.logger()
                                .warn("Outbox stale lease recovery failed: "
                                        + ar.cause().getClass().getSimpleName());
                    }
                }))
                .mapEmpty();
    }

    /** Starts the retirement of one batch of expired entries; a throw or a missing future is a failed one. */
    private Future<Integer> sweepExpired() {
        try {
            Future<Integer> swept = outboxRepository.sweepExpired(relayConfig.batchSize());
            return swept != null
                    ? swept
                    : Future.failedFuture(new IllegalStateException("Expired entry retirement returned no future"));
        } catch (RuntimeException failure) {
            return Future.failedFuture(failure);
        }
    }

    /**
     * Runs one cleanup cycle across published, dead-letter, discarded and inbox rows. See the
     * class-level "Cleanup failure contract" for outcome semantics.
     *
     * @return a future that succeeds when all four cleanups succeed; otherwise fails with an
     *         {@link OutboxMaintenanceException} carrying every underlying cause as a suppressed
     *         exception
     */
    public Future<Void> cleanup() {
        return cleanup(null);
    }

    /**
     * Runs {@link #cleanup()} for one job execution.
     *
     * @param context the execution's context, or {@code null} when there is none
     * @return the composite outcome of the four cleanups, or a failure with a
     *         {@link CancellationException} when the execution was already cancelled and none of them
     *         ran
     */
    Future<Void> cleanup(JobContext context) {
        if (isCancelled(context)) {
            return cancelled(context, "Outbox cleanup");
        }
        report(context, c -> c.progress().setTotal(LABELS.length));
        AtomicInteger settled = new AtomicInteger();
        Future<Integer> published = tracked(
                () -> outboxRepository.cleanupPublished(
                        cleanupConfig.publishedRetentionDays(), cleanupConfig.cleanupBatchSize()),
                context,
                settled);
        Future<Integer> deadLetter = tracked(
                () -> outboxRepository.cleanupDeadLetter(
                        cleanupConfig.deadLetterRetentionDays(), cleanupConfig.cleanupBatchSize()),
                context,
                settled);
        Future<Integer> discarded = tracked(
                () -> outboxRepository.cleanupDiscarded(
                        cleanupConfig.discardedRetentionDays(), cleanupConfig.cleanupBatchSize()),
                context,
                settled);
        Future<Integer> inbox = tracked(
                () -> inboxRepository.cleanup(cleanupConfig.inboxRetentionDays(), cleanupConfig.cleanupBatchSize()),
                context,
                settled);

        CompositeFuture joined = Future.join(published, deadLetter, discarded, inbox);
        return joined.transform(ar -> {
            List<Throwable> failures = new ArrayList<>();
            List<String> failedLabels = new ArrayList<>();
            long removed = 0;
            for (int idx = 0; idx < joined.size(); idx++) {
                Throwable cause = joined.cause(idx);
                if (cause != null) {
                    log.warn("Outbox cleanup '{}' failed: {}", LABELS[idx], cause.getMessage());
                    failures.add(cause);
                    failedLabels.add(LABELS[idx]);
                } else {
                    Integer rows = joined.resultAt(idx);
                    if (rows != null && rows > 0) {
                        removed += rows;
                        log.info("Outbox cleanup '{}' removed {} rows", LABELS[idx], rows);
                    } else {
                        log.debug("Outbox cleanup '{}' removed 0 rows", LABELS[idx]);
                    }
                }
            }
            long total = removed;
            if (failures.isEmpty()) {
                report(context, c -> c.logger().info("Outbox cleanup finished, removed " + total + " rows"));
                return Future.succeededFuture();
            }
            report(context, c -> c.logger()
                    .warn("Outbox cleanup failed for [" + String.join(", ", failedLabels) + "] ("
                            + failures.size() + " of " + LABELS.length + "), removed " + total + " rows: "
                            + failures.stream()
                                    .map(t -> t.getClass().getSimpleName())
                                    .toList()));
            // Wire the first failure as the primary cause so log formatters and the cron tracking
            // record's error_type column surface a concrete repository error rather than only the
            // composite wrapper. Remaining failures attach as suppressed.
            String labelList = String.join(", ", failedLabels);
            OutboxMaintenanceException composite = new OutboxMaintenanceException(
                    "outbox cleanup failed for [" + labelList + "] (" + failures.size() + " of 4): "
                            + failures.get(0).getMessage(),
                    failures.get(0));
            for (int i = 1; i < failures.size(); i++) {
                composite.addSuppressed(failures.get(i));
            }
            return Future.failedFuture(composite);
        });
    }

    /** Counts one cleanup operation into the execution's progress when it settles; the outcome is unchanged. */
    private static Future<Integer> tracked(Supplier<Future<Integer>> start, JobContext context, AtomicInteger settled) {
        // A synchronous throw must not bypass the join or prevent another cleanup from starting.
        Future<Integer> operation;
        try {
            operation = start.get();
        } catch (RuntimeException failure) {
            operation = Future.failedFuture(failure);
        }
        return operation.andThen(ar -> report(context, c -> {
            if (ar.succeeded()) {
                c.progress().incrementSucceeded();
            } else {
                c.progress().incrementFailed();
            }
            c.progress().setStatus("Cleanup: " + settled.incrementAndGet() + " of " + LABELS.length + " settled");
        }));
    }

    private static boolean isCancelled(JobContext context) {
        if (context == null) {
            return false;
        }
        try {
            return context.isCancelled();
        } catch (RuntimeException e) {
            log.debug(
                    "Reading the job cancellation flag failed: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    private static <T> Future<T> cancelled(JobContext context, String operation) {
        report(context, c -> {
            c.progress().setStatus(operation + " cancelled before it started");
            c.logger().warn(operation + " cancelled before it started");
        });
        return Future.failedFuture(new CancellationException(operation + " cancelled before it started"));
    }

    /** Reports to the job context, if any; reporting never changes the maintenance outcome. */
    private static void report(JobContext context, Consumer<JobContext> action) {
        if (context == null) {
            return;
        }
        try {
            action.accept(context);
        } catch (RuntimeException e) {
            log.debug("Reporting to the job context failed: {}", e.getClass().getSimpleName());
        }
    }
}
