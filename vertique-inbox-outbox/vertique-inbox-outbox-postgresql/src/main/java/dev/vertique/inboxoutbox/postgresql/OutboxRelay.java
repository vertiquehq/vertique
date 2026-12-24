// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dev.vertique.core.extension.ObserverFailureReporter;
import dev.vertique.core.extension.OrderedExtension;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.ClaimStatus;
import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.DeadlineHandler;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineResult;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxBackoff;
import dev.vertique.inboxoutbox.OutboxDeliveryMetadata;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEntryDisposition;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishObserver;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.inboxoutbox.OutboxRecord;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxRelayControl;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.Permit;
import dev.vertique.inboxoutbox.RelayCapabilities;
import dev.vertique.inboxoutbox.RelayStrategy;
import dev.vertique.inboxoutbox.SkipReason;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgConnection;
import jakarta.annotation.Nullable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Vert.x verticle that polls the outbox table, claims eligible pending entries, and delivers
 * them to their configured destinations via registered {@link OutboxDestinationHandler}s.
 *
 * <p>The relay supports two detection strategies controlled by {@link OutboxRelayConfig#strategy()}:
 * <ul>
 *   <li>{@link RelayStrategy#POLLING} — a recurring one-shot timer wakes up every
 *       {@link OutboxRelayConfig#pollingIntervalMs()} milliseconds and claims a batch</li>
 *   <li>{@link RelayStrategy#LISTEN_NOTIFY} — a dedicated PostgreSQL connection listens on
 *       {@code transactional_outbox_channel} for low-latency wake-ups; polling is retained as a
 *       safety net in case the LISTEN connection is lost or slow to reconnect</li>
 * </ul>
 *
 * <p><b>Adaptive backoff:</b> When a poll cycle returns no records, the poll delay doubles up
 * to four times the base interval (capped at 60 seconds). The delay resets when entries are found.
 *
 * <p><b>Draining a backlog:</b> a claim that filled the capacity it asked for is followed by another
 * almost at once, and so is a freed slot after a cycle that found more work than it could take, so a
 * backlog drains at the speed of the handlers rather than one claim per interval. A claim that came
 * back short or empty keeps the interval pacing, and the empty claim's backoff is unchanged. There
 * is exactly one pending poll at any time: a notification, a freed slot and the interval timer all
 * replace it, and none overlaps a claim in flight.
 *
 * <p><b>Concurrency control:</b> An {@link AtomicInteger} tracks the number of in-flight
 * entries across all handlers. When the in-flight count reaches {@link OutboxRelayConfig#batchSize()},
 * claim cycles are skipped. Each entry occupies one slot from the moment the relay starts to
 * process it until the relay has asked the repository to record its outcome; the slot does not wait
 * for that repository call to settle. An entry whose envelope cannot be built, or whose processing
 * is left by an {@link Error} the relay does not handle, gives its slot back at once. An entry whose
 * handler future never settles keeps its slot.
 *
 * <p><b>Poll loop:</b> every poll cycle schedules the next one, whatever happens in it: a claim
 * that throws, returns {@code null} or completes with a {@code null} list, and a record whose
 * processing throws, all leave the loop running.
 *
 * <p><b>Publish observers:</b> After each attempt the relay asks the repository to record what
 * happens to the entry next. When that call has settled — or failed, or thrown — every registered
 * {@link OutboxPublishObserver} is notified once, in {@link OrderedExtension#comparator()} order,
 * with the facts of the attempt and the envelope the relay built. The in-flight slot is released and
 * the next poll is scheduled without waiting for the repository call; only the notification waits
 * for it. Observers are always called on this verticle's own context: when the repository call
 * settles on another context or thread, the relay hops back before it notifies. An observer that
 * throws changes neither the state transition nor the relay loop. Each claim that completed is also reported
 * to every observer, on this verticle's context, with the time it took and the number of entries it returned.
 *
 * <p><b>Delivery gate:</b> before a handler is called or an envelope is built, a claimed entry that has an expiry or
 * a reply handle passes one gate. A reply entry with no outcome consumer bound is deferred unsent, as the service
 * handler defers it; otherwise the consumer's {@code awaits} says whether the wait is still open, and a closed wait
 * settles the entry as skipped with {@link SkipReason#CLOSED}. The relay then asks the repository to check the claim:
 * a lost claim writes nothing and notifies nobody, an expired entry settles as skipped with
 * {@link SkipReason#EXPIRED}, and a current claim is sent through the handler. A skip charges no attempt and notifies
 * the observers once, with its reason, when the repository has recorded it. A check that throws, fails, or answers
 * nothing sends nothing and charges one retryable attempt with the fixed text {@code "Delivery permission check
 * failed"} and only the class of its cause; on the last attempt the entry is dead-lettered like any exhausted
 * retryable failure. The entry's slot is held through the gate. The gate's wait (the outcome consumer's read and the
 * claim check) is part of the in-flight attempt: a send answered after a stop still calls the handler, as other
 * in-flight attempts are not interrupted. An entry with neither an expiry nor a reply handle skips the gate.
 *
 * <p><b>Reserved deadline entries:</b> an entry of the reserved {@link DeadlineOutbox#DESTINATION_TYPE} is
 * delivered only through a {@link DeadlineHandler}, which receives the ephemeral {@link DeadlineClaim} of the claim
 * and nothing else does; registration refuses any other handler for the type. Every write for such an entry,
 * including the release after a stop, carries the claim's generation. A skip settles the entry without an attempt, a
 * lost claim writes nothing, and a handler that throws, fails or answers nothing defers the entry without an attempt.
 * Each of these returns the entry's slot once and reaches the observers as an ordinary completed attempt.
 *
 * <p><b>Stale lease recovery and cleanup</b> are no longer owned by this verticle — they run as
 * cluster-singleton cron jobs in
 * {@code OutboxMaintenanceCron} (see
 * {@code dev.vertique.inboxoutbox.postgresql.maintenance}). The verticle keeps only per-node
 * data-plane mechanics (poll loop and LISTEN/NOTIFY wakeup) per the framework's scheduling rule.
 *
 * <p><b>Graceful shutdown:</b> On {@link #stop(Promise)}, the poll timer is cancelled and any
 * open LISTEN connection is closed. In-flight delivery attempts are not interrupted — they
 * complete independently but their outcome callbacks may run after the verticle is stopped. A
 * claim that is still in flight when the relay stops delivers nothing: the entries it returns are
 * released back to {@code PENDING}, available at once and with their attempt count unchanged.
 *
 * <p><b>Threading model:</b> Each verticle instance runs on a single Vert.x event loop context.
 * Timer callbacks, event bus handlers, and the in-flight counter are single-threaded within one
 * instance. Do not deploy with {@code ThreadingModel.WORKER}.
 */
@Slf4j
public class OutboxRelay extends AbstractVerticle {

    // --- Constants ---

    /** PostgreSQL LISTEN channel name; must match the trigger DDL. */
    private static final String NOTIFY_CHANNEL = "transactional_outbox_channel";

    /** The pause before a pass that follows a full claim, a freed slot or a notification, in milliseconds. */
    private static final long IMMEDIATE_MS = 1L;

    /** Unresolvable entries are backed off for 60 seconds before re-claiming. */
    private static final Duration UNRESOLVABLE_BACKOFF = Duration.ofSeconds(60);

    /** The stored text of a delivery permission check that failed; never the cause's own message. */
    private static final String GATE_FAILURE = "Delivery permission check failed";

    /** The constant message of the cause recorded when a permission check answers with nothing. */
    private static final String GATE_ANSWER_MISSING = "The delivery permission check gave no answer";

    /** The result the service handler gives a reply entry when no outcome consumer is bound. */
    private static final String NO_OUTCOME_CONSUMER = "No outcome consumer";

    /** The constant refusal of a claimed entry that carries no claim token; the argument is the repository class. */
    private static final String REFUSED_UNTOKENED_CLAIM =
            "OutboxRelay: refused a claimed entry without a claim token from repository {}; the entry stays claimed"
                    + " until stale-lease recovery";

    // --- Dependencies ---

    private final OutboxRelayConfig config;
    private final OutboxRepository outboxRepository;
    private final Map<DestinationType, OutboxDestinationHandler> handlerMap;
    private final RelayCapabilities capabilities;
    private final PgConnectOptions connectOptions;
    private final String nodeId;

    /** The consumer that says whether a reply wait is still open; empty when none is bound. */
    private final Optional<OutboxOutcomeConsumer> outcomeConsumer;

    /** Registered publish observers, sorted once at construction (observer-only). */
    private final List<OutboxPublishObserver> observers;

    // --- Runtime state ---

    /**
     * This verticle's own context, captured at start; observers are notified on it. {@code null}
     * until the verticle is started.
     */
    private volatile Context relayContext;

    /** Reports the swallowed failures of publish observers. */
    private final ObserverFailureReporter observerFailureReporter =
            new ObserverFailureReporter(log, "Outbox publish observer");

    /** Current adaptive poll delay in milliseconds. */
    private long currentPollDelay;

    private long pollTimerId = -1L;
    private volatile boolean running;

    /** {@code true} while the pending poll timer is the immediate one a full claim, freed slot or wake-up set. */
    private boolean passDue;

    /** {@code true} from the moment a poll cycle starts until it has scheduled the next one. */
    private boolean polling;

    /** Set by a wake-up that arrives during a claim, which may not have seen the row it announces. */
    private boolean wakeRequested;

    /**
     * {@code true} while the last cycle found more eligible work than it could take: a claim that
     * filled the capacity it asked for, or a cycle that found no free slot. A freed slot asks for a
     * pass only then; a relay that last came back short or empty keeps its interval pacing.
     */
    private volatile boolean saturated;

    /** The capacity the claim in flight asked for. */
    private int claimCapacity;

    /**
     * Dedicated PostgreSQL connection for LISTEN/NOTIFY; non-null only when
     * {@link RelayStrategy#LISTEN_NOTIFY} is active and the connection is established.
     */
    private PgConnection listenConnection;

    /** Tracks the number of entries currently being processed across all handlers. */
    private final AtomicInteger inFlight = new AtomicInteger();

    // --- Constructor ---

    /**
     * Creates a new outbox relay verticle with no publish observers.
     *
     * @param config           relay configuration (polling interval, batch size, lease timeout, etc.)
     * @param outboxRepository the outbox repository for claiming and state updates
     * @param handlerMap       map from destination type to its handler implementation
     * @param capabilities     describes which destination types and targets this relay can handle
     * @param connectOptions   PostgreSQL connect options used for the LISTEN/NOTIFY connection
     * @param nodeId           stable identity of this relay instance (used as {@code claimed_by})
     */
    OutboxRelay(
            OutboxRelayConfig config,
            OutboxRepository outboxRepository,
            Map<DestinationType, OutboxDestinationHandler> handlerMap,
            RelayCapabilities capabilities,
            PgConnectOptions connectOptions,
            String nodeId) {
        this(config, outboxRepository, handlerMap, capabilities, connectOptions, nodeId, List.of());
    }

    /**
     * Creates a new outbox relay verticle that notifies the given publish observers.
     *
     * @param config           relay configuration (polling interval, batch size, lease timeout, etc.)
     * @param outboxRepository the outbox repository for claiming and state updates
     * @param handlerMap       map from destination type to its handler implementation
     * @param capabilities     describes which destination types and targets this relay can handle
     * @param connectOptions   PostgreSQL connect options used for the LISTEN/NOTIFY connection
     * @param nodeId           stable identity of this relay instance (used as {@code claimed_by})
     * @param observers        the publish observers to notify after every attempt; copied and sorted
     *                         by {@link OrderedExtension#comparator()} here, once
     */
    OutboxRelay(
            OutboxRelayConfig config,
            OutboxRepository outboxRepository,
            Map<DestinationType, OutboxDestinationHandler> handlerMap,
            RelayCapabilities capabilities,
            PgConnectOptions connectOptions,
            String nodeId,
            List<OutboxPublishObserver> observers) {
        this(config, outboxRepository, handlerMap, capabilities, connectOptions, nodeId, observers, Optional.empty());
    }

    /**
     * Creates a new outbox relay verticle that notifies the given publish observers and may consult an outcome
     * consumer.
     *
     * @param config           relay configuration (polling interval, batch size, lease timeout, etc.)
     * @param outboxRepository the outbox repository for claiming and state updates
     * @param handlerMap       map from destination type to its handler implementation
     * @param capabilities     describes which destination types and targets this relay can handle
     * @param connectOptions   PostgreSQL connect options used for the LISTEN/NOTIFY connection
     * @param nodeId           stable identity of this relay instance (used as {@code claimed_by})
     * @param observers        the publish observers to notify after every attempt; copied and sorted
     *                         by {@link OrderedExtension#comparator()} here, once
     * @param outcomeConsumer  the consumer that says whether a reply wait is still open, when one is bound
     */
    OutboxRelay(
            OutboxRelayConfig config,
            OutboxRepository outboxRepository,
            Map<DestinationType, OutboxDestinationHandler> handlerMap,
            RelayCapabilities capabilities,
            PgConnectOptions connectOptions,
            String nodeId,
            List<OutboxPublishObserver> observers,
            Optional<OutboxOutcomeConsumer> outcomeConsumer) {
        List<OutboxPublishObserver> sorted = new ArrayList<>(observers);
        sorted.sort(OrderedExtension.comparator());
        this.observers = Collections.unmodifiableList(sorted);
        handlerMap.forEach(OutboxRelay::requireCompatible);
        this.config = config;
        this.outboxRepository = outboxRepository;
        this.handlerMap = handlerMap;
        this.capabilities = capabilities;
        this.connectOptions = connectOptions;
        this.nodeId = nodeId;
        this.outcomeConsumer = Objects.requireNonNull(outcomeConsumer, "outcomeConsumer");
    }

    // --- Verticle lifecycle ---

    /**
     * Starts the relay by scheduling the poll loop. When the configured strategy is
     * {@link RelayStrategy#LISTEN_NOTIFY}, also opens a dedicated PostgreSQL connection and issues
     * a {@code LISTEN} command. Stale-lease recovery and table cleanup are owned by the
     * cluster-singleton {@code OutboxMaintenanceService} and are not scheduled here.
     *
     * @param startPromise the startup promise to complete when the verticle is ready
     */
    @Override
    public void start(Promise<Void> startPromise) {
        running = true;
        relayContext = context;
        currentPollDelay = config.pollingIntervalMs();

        schedulePoll();

        if (config.strategy() == RelayStrategy.LISTEN_NOTIFY) {
            openListenConnection()
                    .onSuccess(v -> {
                        log.info(
                                "OutboxRelay started (LISTEN_NOTIFY) nodeId={} batchSize={}",
                                nodeId,
                                config.batchSize());
                        startPromise.complete();
                    })
                    .onFailure(err -> {
                        // Fall back to polling-only if LISTEN setup fails; do not fail the verticle
                        log.warn(
                                "OutboxRelay: LISTEN/NOTIFY connection failed, falling back to polling. Reason: {}",
                                err.getMessage());
                        log.info(
                                "OutboxRelay started (POLLING fallback) nodeId={} batchSize={}",
                                nodeId,
                                config.batchSize());
                        startPromise.complete();
                    });
        } else {
            log.info("OutboxRelay started (POLLING) nodeId={} batchSize={}", nodeId, config.batchSize());
            startPromise.complete();
        }
    }

    /**
     * Stops the relay by cancelling all timers and closing the LISTEN connection if open.
     *
     * @param stopPromise the shutdown promise to complete when cleanup is done
     */
    @Override
    public void stop(Promise<Void> stopPromise) {
        running = false;
        cancelTimer(pollTimerId);

        if (listenConnection != null) {
            listenConnection.close().onComplete(ar -> {
                listenConnection = null;
                log.info("OutboxRelay stopped nodeId={}", nodeId);
                stopPromise.complete();
            });
        } else {
            log.info("OutboxRelay stopped nodeId={}", nodeId);
            stopPromise.complete();
        }
    }

    // --- Poll loop ---

    /**
     * Schedules the next poll cycle at the current adaptive delay using a one-shot timer so that
     * the polling interval is measured from the end of the previous cycle.
     */
    private void schedulePoll() {
        schedulePoll(currentPollDelay);
    }

    /**
     * Schedules the one pending poll cycle after the given delay. A caller that replaces a pending
     * timer cancels it first, so there is never more than one.
     */
    private void schedulePoll(long delayMs) {
        if (!running) {
            return;
        }
        passDue = delayMs <= IMMEDIATE_MS;
        // raw timer: adaptive data-plane poll loop (next delay computed from prior batch result)
        pollTimerId = vertx.setTimer(delayMs, id -> {
            passDue = false;
            if (running) {
                poll();
            }
        });
    }

    /**
     * Asks for a pass now rather than at the interval: cancels the pending timer and re-arms it
     * almost at once. A pass that is already due absorbs the request, and a claim in flight is not
     * overlapped. When {@code duringClaim} is {@code true}, the claim may have missed what prompted
     * the request, so the claim's own completion schedules the follow-up even if it comes back short.
     *
     * @param duringClaim {@code true} when a claim in flight must be followed by a pass
     */
    private void requestPass(boolean duringClaim) {
        if (!running) {
            return;
        }
        if (polling) {
            wakeRequested |= duringClaim;
            return;
        }
        if (passDue) {
            return;
        }
        cancelTimer(pollTimerId);
        schedulePoll(IMMEDIATE_MS);
    }

    /**
     * Executes one poll cycle: checks available capacity, claims eligible entries from the
     * repository, dispatches each one, and reschedules.
     *
     * <p>The next poll is always scheduled, exactly once per cycle: after the claim has settled and
     * its entries have been dispatched, or at once when no claim is made. It follows after the
     * interval (backed off on an empty claim) unless the claim filled the capacity it asked for and a
     * slot is free, or a notification arrived during the claim, when it follows almost at once. With
     * no free slot there is nothing to claim with, so the interval stays as the fallback and the next
     * freed slot asks for the pass. A claim that throws synchronously, or returns {@code null}
     * instead of a future, is a failed poll. A claim that completes with a {@code null} list is an
     * empty batch. An {@link Error} this method does not handle still propagates, after the next poll
     * has been scheduled.
     */
    private void poll() {
        polling = true;
        wakeRequested = false;
        long claimStartedNanos = System.nanoTime();
        Future<List<OutboxRecord>> claimed;
        try {
            int capacity = config.batchSize() - inFlight.get();
            if (capacity <= 0) {
                log.debug("OutboxRelay nodeId={}: all slots in use, skipping poll", nodeId);
                polling = false;
                saturated = true;
                schedulePoll();
                return;
            }
            claimCapacity = capacity;
            claimed = Objects.requireNonNull(
                    outboxRepository.claimBatch(capacity, nodeId, capabilities),
                    "OutboxRepository.claimBatch() returned null instead of a future");
        } catch (Exception | LinkageError | AssertionError e) {
            claimed = Future.failedFuture(e);
        } catch (Throwable t) {
            polling = false;
            schedulePoll();
            throw t;
        }

        // A repository future can settle on any thread; the poll state and the next timer belong to the
        // relay's own context.
        claimed.onComplete(ar -> runOnRelayContext(() -> {
            boolean full = false;
            try {
                if (ar.succeeded()) {
                    List<OutboxRecord> records = ar.result() != null ? ar.result() : List.of();
                    full = records.size() >= claimCapacity;
                    Duration claimDuration = Duration.ofNanos(System.nanoTime() - claimStartedNanos);
                    // The entries are dispatched first: an error that escapes an observer must not strand a
                    // claimed batch until its lease expires.
                    if (running) {
                        dispatchClaimed(records);
                    } else {
                        releaseClaimedAfterStop(records);
                    }
                    notifyClaimCompleted(claimDuration, records.size());
                } else {
                    log.warn(
                            "OutboxRelay nodeId={}: poll failed: {}",
                            nodeId,
                            ar.cause().getMessage(),
                            ar.cause());
                }
            } finally {
                polling = false;
                saturated = full;
                boolean again = wakeRequested || (full && inFlight.get() < config.batchSize());
                schedulePoll(again ? IMMEDIATE_MS : currentPollDelay);
            }
        }));
    }

    /**
     * Gives back the entries of a claim that settled after {@link #stop(Promise)} ran. A stopped relay
     * delivers nothing: the entries return to {@code PENDING}, available at once and with their attempt
     * count unchanged, so the relay that runs next, or another node, takes them. A release that fails
     * leaves the entry {@code PROCESSING} until stale lease recovery resets it.
     *
     * @param records the entries the late claim returned; may be empty
     */
    private void releaseClaimedAfterStop(List<OutboxRecord> records) {
        if (records.isEmpty()) {
            return;
        }
        log.info(
                "OutboxRelay nodeId={}: stopped before {} claimed entries were dispatched; releasing them",
                nodeId,
                records.size());
        for (OutboxRecord record : records) {
            try {
                // markUnresolvable resets an owned entry to PENDING without counting an attempt.
                releaseAfterStop(record)
                        .onFailure(e -> log.warn(
                                "OutboxRelay nodeId={}: could not release entryId={} after stop; stale lease recovery will: {}",
                                nodeId,
                                record.id(),
                                e.getMessage()));
            } catch (Exception | LinkageError | AssertionError e) {
                log.warn(
                        "OutboxRelay nodeId={}: could not release entryId={} after stop; stale lease recovery will: {}",
                        nodeId,
                        record.id(),
                        e.getMessage());
            }
        }
    }

    /**
     * Adapts the poll delay to the size of a claimed batch and processes each of its entries. An
     * empty batch doubles the delay up to its cap; a non-empty one resets it.
     *
     * @param records the claimed entries; may be empty
     */
    private void dispatchClaimed(List<OutboxRecord> records) {
        if (records.isEmpty()) {
            currentPollDelay = delayAfterEmptyClaim(currentPollDelay, config.pollingIntervalMs());
            return;
        }
        currentPollDelay = config.pollingIntervalMs();
        log.debug("OutboxRelay nodeId={}: claimed {} entries", nodeId, records.size());
        for (OutboxRecord record : records) {
            inFlight.incrementAndGet();
            processRecord(record);
        }
    }

    /**
     * The poll delay after an empty claim: doubled, up to four times the base interval and never
     * over 60 seconds.
     *
     * @param currentMs the delay the empty claim was made at
     * @param baseMs    the configured {@link OutboxRelayConfig#pollingIntervalMs()}
     * @return the delay before the next claim
     */
    static long delayAfterEmptyClaim(long currentMs, long baseMs) {
        return Math.min(currentMs * 2, Math.min(baseMs * 4, 60_000L));
    }

    /**
     * Gives one in-flight slot back. When the last cycle found more work than it could take, the
     * freed slot asks for a pass at once instead of leaving the relay to wait out the interval;
     * repeated releases coalesce into the one pending pass, and a release during a claim leaves the
     * claim's own completion to look at the free capacity. A handler or repository future can settle
     * on any thread, so the request is made on the relay's own context, where the poll state lives.
     * Never throws, so a release inside a {@code finally} cannot hide the error that is already
     * propagating.
     */
    private void releaseSlot() {
        inFlight.decrementAndGet();
        if (saturated) {
            try {
                runOnRelayContext(() -> {
                    if (saturated) {
                        requestPass(false);
                    }
                });
            } catch (RuntimeException e) {
                log.debug("OutboxRelay nodeId={}: no pass could be scheduled", nodeId, e);
            }
        }
    }

    // --- Entry processing ---

    /**
     * Delivers a single claimed outbox entry to its registered destination handler.
     *
     * <p>The envelope is built first, so every path below has one to hand to the publish observers.
     * The handler is selected by {@link DestinationType}. If no handler is registered for the
     * entry's destination type, the entry is returned to {@code PENDING} via
     * {@link OutboxPublishResult.Unresolvable}. Exceptions from the handler are treated as
     * retryable failures. So is an {@link AssertionError}, a {@link LinkageError} or a
     * {@link StackOverflowError} thrown synchronously by the handler, a handler that returns
     * {@code null} instead of a future, and a handler future that succeeds with {@code null}: each is
     * a failed attempt of that one entry, so the entry's in-flight slot is released and the caller
     * goes on with the rest of the claimed batch.
     *
     * <p>An {@link Exception}, {@link LinkageError} or {@link AssertionError} thrown while the
     * envelope is built does not leave this method either: it releases the slot and leaves the entry
     * claimed, to be returned to {@code PENDING} by stale-lease recovery; with no envelope there is
     * no attempt to report, so observers are not notified.
     *
     * <p>Any other {@link Error} — an {@link OutOfMemoryError}, or a {@link StackOverflowError} from
     * anywhere but the handler's publish call — does leave this method. The entry's slot is released
     * first unless the outcome handling already owns it, the entry stays claimed until stale-lease
     * recovery, and the caller schedules the next poll before the error propagates.
     *
     * @param record the claimed outbox entry to deliver
     */
    private void processRecord(OutboxRecord record) {
        // The slot belongs to this method until the outcome handling takes it over; handleResult
        // releases it itself, so it must not be released here as well.
        boolean[] slotHandedOver = {false};
        try {
            processRecord(record, slotHandedOver);
        } finally {
            if (!slotHandedOver[0]) {
                releaseSlot();
            }
        }
    }

    /**
     * Does the work of {@link #processRecord(OutboxRecord)}.
     *
     * @param record         the claimed outbox entry to deliver
     * @param slotHandedOver set to {@code true} just before the outcome handling takes over the
     *                       entry's in-flight slot; while it is {@code false} the caller releases
     *                       the slot
     */
    private void processRecord(OutboxRecord record, boolean[] slotHandedOver) {
        if (record.claimToken() == null) {
            // A claim without a token cannot be settled under a fence; the entry stays claimed until stale-lease
            // recovery returns it. The caller releases the slot.
            log.error(REFUSED_UNTOKENED_CLAIM, outboxRepository.getClass().getSimpleName());
            return;
        }
        DeadlineClaim claim = record.deadlineClaim();
        if (claim == null && DeadlineOutbox.DESTINATION_TYPE.equals(record.destinationType())) {
            // A reserved entry is delivered only with its claim, never through the ordinary publish. Without the
            // claim there is nothing to settle it under, so the entry stays claimed until stale-lease recovery.
            log.error(
                    "OutboxRelay: reserved entryId={} was claimed without its claim; it stays claimed until"
                            + " stale-lease recovery",
                    record.id());
            return;
        }
        if (claim == null && needsGate(record)) {
            // The gate owns the slot from here: it hands the entry to deliver, or settles it, or lets it go.
            slotHandedOver[0] = true;
            gate(record);
            return;
        }
        deliver(record, slotHandedOver);
    }

    /**
     * Builds the envelope of a claimed entry and hands it to its destination handler.
     *
     * @param record         the claimed outbox entry to deliver
     * @param slotHandedOver set to {@code true} just before the outcome handling takes over the entry's in-flight
     *                       slot
     */
    private void deliver(OutboxRecord record, boolean[] slotHandedOver) {
        DeadlineClaim claim = record.deadlineClaim();
        final OutboxEnvelope envelope = envelopeOrNull(record);
        if (envelope == null) {
            return;
        }

        OutboxDestinationHandler handler = handlerMap.get(record.destinationType());
        if (handler == null) {
            log.warn(
                    "OutboxRelay: no handler registered for destinationType={} entryId={}",
                    record.destinationType(),
                    record.id());
            slotHandedOver[0] = true;
            handleResult(
                    record,
                    envelope,
                    OutboxPublishResult.unresolvable("No handler for: " + record.destinationType()),
                    Duration.ZERO);
            return;
        }

        if (claim != null) {
            slotHandedOver[0] = true;
            if (handler instanceof DeadlineHandler deadlineHandler) {
                publishClaimed(record, envelope, claim, deadlineHandler);
            } else {
                // Registration refuses this pairing; a reserved entry never reaches an ordinary publish.
                log.warn("OutboxRelay: the handler of entryId={} cannot take a deadline claim", record.id());
                settle(record, envelope, () -> classify(record, deferral()), Duration.ZERO);
            }
            return;
        }

        long publishStartedNanos = System.nanoTime();
        Future<OutboxPublishResult> publishResult;
        try {
            publishResult = Objects.requireNonNull(
                    handler.publish(envelope), "OutboxDestinationHandler.publish() returned null instead of a future");
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            // A broken handler must cost one attempt of this entry only. Letting the throwable out of
            // here would leave the batch loop early: the remaining claimed entries would wait for
            // lease recovery.
            log.warn(
                    "OutboxRelay: synchronous exception from handler for entryId={}: {}",
                    record.id(),
                    e.getMessage(),
                    e);
            publishResult = Future.succeededFuture(
                    OutboxPublishResult.retryable("Synchronous adapter failure: " + e.getMessage(), e));
        }
        slotHandedOver[0] = true;
        publishResult
                .recover(err -> {
                    log.warn(
                            "OutboxRelay: unexpected exception from handler for entryId={}: {}",
                            record.id(),
                            err.getMessage(),
                            err);
                    return Future.succeededFuture(
                            OutboxPublishResult.retryable("Unexpected adapter failure: " + err.getMessage(), err));
                })
                .onSuccess(result -> handleResult(
                        record, envelope, result, Duration.ofNanos(System.nanoTime() - publishStartedNanos)));
    }

    /**
     * Builds the envelope of a claimed entry, or logs why it could not be built.
     *
     * @param record the claimed outbox entry
     * @return the envelope, or {@code null} when it could not be built; the entry then stays claimed until stale-lease
     *         recovery and the caller releases the slot
     */
    @Nullable
    private OutboxEnvelope envelopeOrNull(OutboxRecord record) {
        try {
            return buildEnvelope(record);
        } catch (Exception | LinkageError | AssertionError e) {
            // Letting the throwable out of here would leave the batch loop early: the remaining
            // claimed entries would wait for lease recovery. The caller releases the slot.
            log.error(
                    "OutboxRelay: could not build the envelope for entryId={}; the entry stays claimed until"
                            + " stale-lease recovery: {}",
                    record.id(),
                    e.getMessage(),
                    e);
            return null;
        }
    }

    // --- Delivery gate ---

    /** What the gate decided for one claimed entry. */
    private enum GateOutcome {
        /** The entry may be handed to its handler. */
        SEND,
        /** The wait of a reply entry is closed; the entry is skipped. */
        CLOSED,
        /** The claim is no longer this relay's; nothing is written. */
        LOST,
        /** The entry's expiry has passed; the entry is skipped. */
        EXPIRED,
        /** A reply entry has no outcome consumer to ask; the entry is deferred unsent. */
        NO_CONSUMER
    }

    /**
     * Whether a claimed entry passes the delivery gate: it has an expiry or a reply handle. A record that cannot be
     * read passes the gate too, so that the failure is reported there.
     *
     * @param record the claimed, non-reserved entry
     * @return {@code true} when the gate runs before the handler
     */
    private static boolean needsGate(OutboxRecord record) {
        try {
            return record.expiresAt() != null || replyHandle(record) != null;
        } catch (RuntimeException unreadable) {
            // Fail closed: the gate reads the record again, and its failure takes the charged gate-failure path.
            return true;
        }
    }

    @Nullable
    private static String replyHandle(OutboxRecord record) {
        return record.metadata()
                .delivery()
                .reply()
                .map(control -> control.handle())
                .orElse(null);
    }

    /**
     * Runs the gate for a claimed entry whose slot the gate owns, then sends, skips, defers, drops or charges it. The
     * slot is released exactly once on every path.
     *
     * @param record the claimed entry
     */
    private void gate(OutboxRecord record) {
        Future<GateOutcome> decided;
        try {
            decided = present(decideGate(record));
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            decided = Future.failedFuture(e);
        }
        // The answer can settle on any thread; what follows belongs to the relay's own context.
        decided.onComplete(ar -> runOnRelayContext(() -> afterGate(record, ar)));
    }

    /**
     * Asks, in order, the outcome consumer whether the wait of a reply entry is open and the repository whether the
     * claim is current and unexpired.
     *
     * @param record the claimed entry
     * @return what the gate decided
     */
    private Future<GateOutcome> decideGate(OutboxRecord record) {
        String handle = replyHandle(record);
        if (handle == null) {
            return checkClaim(record);
        }
        if (outcomeConsumer.isEmpty()) {
            return Future.succeededFuture(GateOutcome.NO_CONSUMER);
        }
        Future<Boolean> open = present(outcomeConsumer.get().awaits(handle));
        return open.compose(
                isOpen -> present(isOpen) ? checkClaim(record) : Future.succeededFuture(GateOutcome.CLOSED));
    }

    private Future<GateOutcome> checkClaim(OutboxRecord record) {
        Future<ClaimStatus> status = present(outboxRepository.checkClaim(record.id(), nodeId, record.claimToken()));
        return status.map(checked -> switch (present(checked)) {
            case CURRENT -> GateOutcome.SEND;
            case EXPIRED -> GateOutcome.EXPIRED;
            case LOST -> GateOutcome.LOST;
        });
    }

    /**
     * Answers a value a permission check gave, or fails with a fixed cause when it gave nothing.
     *
     * @param value what the check returned
     * @param <T>   the type of the value
     * @return the value
     * @throws IllegalStateException if the value is {@code null}
     */
    private static <T> T present(@Nullable T value) {
        if (value == null) {
            throw new IllegalStateException(GATE_ANSWER_MISSING);
        }
        return value;
    }

    /**
     * Acts on the gate's decision, on the relay's context.
     *
     * @param record the claimed entry
     * @param answer the decision, or the failure of the check
     */
    private void afterGate(OutboxRecord record, AsyncResult<GateOutcome> answer) {
        if (answer.failed()) {
            // Only the class of the cause is kept: its message may carry a handle, a wait id or a callback message.
            Throwable cause = answer.cause() != null ? answer.cause() : new IllegalStateException(GATE_ANSWER_MISSING);
            log.warn(
                    "OutboxRelay: the delivery permission check of entryId={} failed with {}",
                    record.id(),
                    cause.getClass().getName());
            settleGated(record, () -> classify(record, OutboxPublishResult.retryable(GATE_FAILURE, cause)));
            return;
        }
        switch (answer.result()) {
            case SEND -> deliverAfterGate(record);
            case CLOSED -> settleGated(record, () -> skipped(SkipReason.CLOSED));
            case EXPIRED -> settleGated(record, () -> skipped(SkipReason.EXPIRED));
            case NO_CONSUMER ->
                settleGated(record, () -> classify(record, OutboxPublishResult.unresolvable(NO_OUTCOME_CONSUMER)));
            case LOST -> {
                log.debug("OutboxRelay: the claim of entryId={} is lost; nothing is written", record.id());
                releaseSlot();
            }
        }
    }

    /**
     * Hands a permitted entry to its handler, outside any transaction and without another wait in between.
     *
     * @param record the entry the gate permitted
     */
    private void deliverAfterGate(OutboxRecord record) {
        boolean[] slotHandedOver = {false};
        try {
            deliver(record, slotHandedOver);
        } finally {
            if (!slotHandedOver[0]) {
                releaseSlot();
            }
        }
    }

    /**
     * Settles an entry the gate did not send: records the decided state change and releases the slot, whether or not
     * the envelope for the observers can be built. The envelope is built only for the notice, after the repository
     * call has settled.
     *
     * @param record the claimed entry
     * @param decide decides what happens to the entry
     */
    private void settleGated(OutboxRecord record, Supplier<Transition> decide) {
        settle(record, null, decide, Duration.ZERO);
    }

    /**
     * The transition of an entry the gate skipped: published without an attempt, with the reason.
     *
     * @param reason why the entry is not delivered
     * @return the transition to record
     */
    private static Transition skipped(SkipReason reason) {
        return new Transition(
                OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, null, null, null, false, reason);
    }

    /**
     * Builds the delivery {@link OutboxEnvelope} for a claimed record.
     *
     * <p>The envelope {@code headers} carry only application/transport headers from the stored
     * outbox row — no framework control keys ({@code x-message-id}, {@code eventType},
     * {@code aggregateType}, {@code aggregateId}) are injected. Relay-control values are instead
     * projected into {@link OutboxDeliveryMetadata#outbox()} as an {@link OutboxRelayControl}
     * built from the record's first-class columns. The persisted {@code delayedJob} delivery
     * section (if present) is carried through from {@link OutboxRecord#metadata()} unchanged.
     *
     * @param record the claimed outbox record
     * @return the envelope to pass to the destination handler
     */
    OutboxEnvelope buildEnvelope(OutboxRecord record) {
        OutboxRelayControl relayControl = new OutboxRelayControl(
                record.id(),
                record.carrierId(),
                record.eventType(),
                record.aggregateType(),
                record.aggregateId(),
                record.maxAttempts(),
                record.expiresAt());
        OutboxDeliveryMetadata delivery = new OutboxDeliveryMetadata(
                java.util.Optional.of(relayControl),
                record.metadata().delivery().delayedJob(),
                record.metadata().delivery().reply());
        OutboxMetadata envelopeMetadata = new OutboxMetadata(record.metadata().context(), delivery);
        return new OutboxEnvelope(
                record.id(),
                record.aggregateType(),
                record.aggregateId(),
                record.eventType(),
                record.destination(),
                record.payload(),
                record.headers(),
                envelopeMetadata,
                record.scheduledAt(),
                record.attempt(),
                record.createdAt(),
                record.scopeKey());
    }

    /**
     * Handles a delivery outcome for a record whose envelope the caller does not hold: builds the
     * envelope and delegates to
     * {@link #handleResult(OutboxRecord, OutboxEnvelope, OutboxPublishResult, Duration)} with a zero
     * elapsed time.
     *
     * @param record the outbox record that was processed
     * @param result the publish result from the handler
     */
    void handleResult(OutboxRecord record, OutboxPublishResult result) {
        handleResult(record, buildEnvelope(record), result, Duration.ZERO);
    }

    /**
     * Handles the delivery outcome from a destination handler: asks the repository to record the
     * entry's next state, releases the in-flight slot, and notifies the publish observers once the
     * repository call has settled.
     *
     * <p>The slot is released as soon as the repository call has been made, not when it settles, so
     * the poll loop never waits for it. Only the observer notification waits.
     *
     * <p>A throw from the backoff computation or from the repository call does not leave this
     * method: it is handled as a repository call that failed, so the slot is released and the
     * observers are told that the state change was not recorded. So is a repository method that
     * returns {@code null} instead of a future.
     *
     * @param record   the outbox record that was processed
     * @param envelope the envelope built for the record
     * @param result   the publish result from the handler; {@code null} is a retryable failure
     * @param elapsed  the time the publish call took, or zero when none was made
     */
    private void handleResult(
            OutboxRecord record, OutboxEnvelope envelope, @Nullable OutboxPublishResult result, Duration elapsed) {
        settle(record, envelope, () -> classify(record, result != null ? result : nullResult(record)), elapsed);
    }

    /**
     * Records the decided state change of one attempt, releases the in-flight slot once and notifies the observers
     * when the repository call has settled. See
     * {@link #handleResult(OutboxRecord, OutboxEnvelope, OutboxPublishResult, Duration)}.
     *
     * @param record   the outbox record that was processed
     * @param envelope the envelope built for the record, or {@code null} to build it only for the notice
     * @param decide   decides what happens to the entry; a throw is handled as a failed repository call
     * @param elapsed  the time the publish call took, or zero when none was made
     */
    private void settle(
            OutboxRecord record, @Nullable OutboxEnvelope envelope, Supplier<Transition> decide, Duration elapsed) {
        Transition decided = null;
        Instant computedNextAttemptAt = null;
        Future<Boolean> recorded;
        try {
            decided = decide.get();
            computedNextAttemptAt = nextAttemptAt(record, decided.disposition());
            recorded = Objects.requireNonNull(
                    recordTransition(record, decided, computedNextAttemptAt),
                    "OutboxRepository returned null instead of a future");
        } catch (Exception | LinkageError | AssertionError e) {
            recorded = Future.failedFuture(e);
        } finally {
            releaseSlot();
        }

        Transition transition = decided;
        Instant nextAttemptAt = computedNextAttemptAt;
        recorded.onComplete(ar -> {
            if (ar.failed() && record.deadlineClaim() != null) {
                log.warn(
                        "OutboxRelay: failed to settle reserved entryId={}: {}",
                        record.id(),
                        ar.cause().getClass().getName());
            } else if (ar.failed()) {
                log.warn(
                        "OutboxRelay: failed to record the outcome of entryId={}{}: {}",
                        record.id(),
                        transition != null ? " as " + transition.disposition() : "",
                        ar.cause().getMessage(),
                        ar.cause());
            }
            if (transition != null) {
                if (transition.skipReason() != null && ar.succeeded() && Boolean.FALSE.equals(ar.result())) {
                    // No row was updated: the claim was lost before the skip, and the entry is not this relay's to
                    // report.
                    log.debug("OutboxRelay: the claim of entryId={} was lost before its skip", record.id());
                    return;
                }
                boolean dispositionRecorded = ar.succeeded() && Boolean.TRUE.equals(ar.result());
                OutboxEnvelope notice = envelope != null ? envelope : noticeEnvelope(record);
                if (notice == null) {
                    return;
                }
                runOnRelayContext(
                        () -> notifyObservers(record, notice, transition, dispositionRecorded, nextAttemptAt, elapsed));
            }
        });
    }

    /**
     * Builds the envelope for an observer notice of a settlement that is already written.
     *
     * @param record the settled entry
     * @return the envelope, or {@code null} when it could not be built; nobody is then notified
     */
    @Nullable
    private OutboxEnvelope noticeEnvelope(OutboxRecord record) {
        try {
            return buildEnvelope(record);
        } catch (Exception | LinkageError | AssertionError e) {
            log.error(
                    "OutboxRelay: could not build the envelope for an observer notice: {}",
                    e.getClass().getName());
            return null;
        }
    }

    /**
     * Runs an action on this verticle's own context: directly when the caller is already on it,
     * otherwise through {@link Context#runOnContext}. A repository future may complete on another
     * context or on a thread that has none; observers are promised the relay's context either way.
     * Before the verticle is started there is no context to hop to and the action runs directly.
     *
     * @param action the action to run
     */
    private void runOnRelayContext(Runnable action) {
        Context relay = relayContext;
        if (relay == null || relay == Vertx.currentContext()) {
            action.run();
        } else {
            relay.runOnContext(ignored -> action.run());
        }
    }

    /**
     * The relay's decision for one attempt: how the attempt ended and what happens to the entry.
     *
     * @param outcome     the classified handler result
     * @param disposition the state change to ask the repository for
     * @param lastError   the failure message to store with the entry, or {@code null}
     * @param errorType   the class name of the failure's cause, or {@code null}
     * @param skip        why a claimed reserved entry is settled without an attempt, or {@code null}
     * @param lost        {@code true} when the claim of a reserved entry is gone and nothing is written
     * @param skipReason  why the delivery gate settled the entry without calling its handler, or {@code null}
     */
    private record Transition(
            OutboxPublishOutcome outcome,
            OutboxEntryDisposition disposition,
            @Nullable String lastError,
            @Nullable String errorType,
            @Nullable Permit skip,
            boolean lost,
            @Nullable SkipReason skipReason) {

        Transition(
                OutboxPublishOutcome outcome,
                OutboxEntryDisposition disposition,
                @Nullable String lastError,
                @Nullable String errorType,
                @Nullable Permit skip,
                boolean lost) {
            this(outcome, disposition, lastError, errorType, skip, lost, null);
        }

        Transition(
                OutboxPublishOutcome outcome,
                OutboxEntryDisposition disposition,
                @Nullable String lastError,
                @Nullable String errorType) {
            this(outcome, disposition, lastError, errorType, null, false);
        }
    }

    /**
     * Builds the retryable failure that stands in for a handler future that succeeded with
     * {@code null}.
     *
     * @param record the outbox record that was processed
     * @return a retryable failure whose cause is a {@link NullPointerException}
     */
    private static OutboxPublishResult nullResult(OutboxRecord record) {
        NullPointerException cause =
                new NullPointerException("OutboxDestinationHandler.publish() completed with a null result");
        log.warn("OutboxRelay: handler for entryId={} completed with a null result", record.id());
        return OutboxPublishResult.retryable("Unexpected adapter failure: " + cause.getMessage(), cause);
    }

    /**
     * Decides what happens to an entry after an attempt: published on success, retried on a
     * retryable failure while attempts are left and dead-lettered once they are used up,
     * dead-lettered on a permanent failure, deferred when unresolvable.
     *
     * @param record the outbox record that was processed
     * @param result the publish result from the handler
     * @return the outcome of the attempt and the state change to record
     */
    private static Transition classify(OutboxRecord record, OutboxPublishResult result) {
        return switch (result) {
            case OutboxPublishResult.Success ignored -> {
                log.debug("OutboxRelay: published entryId={} destination={}", record.id(), record.destination());
                yield new Transition(OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, null, null);
            }
            case OutboxPublishResult.RetryableFailure failure -> {
                String message =
                        record.deadlineClaim() == null ? failure.message() : "Deadline delivery retryable failure";
                boolean exhausted = OutboxRelayControl.lastAttempt(record.attempt(), record.maxAttempts());
                if (exhausted) {
                    log.warn(
                            "OutboxRelay: entryId={} exhausted {} attempts, dead-lettering. Error: {}",
                            record.id(),
                            record.maxAttempts(),
                            message);
                }
                yield new Transition(
                        OutboxPublishOutcome.RETRYABLE_FAILURE,
                        exhausted ? OutboxEntryDisposition.DEAD_LETTERED : OutboxEntryDisposition.RETRY_SCHEDULED,
                        message,
                        typeName(failure.cause()));
            }
            case OutboxPublishResult.PermanentFailure failure -> {
                String message =
                        record.deadlineClaim() == null ? failure.message() : "Deadline delivery permanent failure";
                log.warn(
                        "OutboxRelay: permanent failure for entryId={}, dead-lettering. Error: {}",
                        record.id(),
                        message);
                yield new Transition(
                        OutboxPublishOutcome.PERMANENT_FAILURE,
                        OutboxEntryDisposition.DEAD_LETTERED,
                        message,
                        typeName(failure.cause()));
            }
            case OutboxPublishResult.Unresolvable unresolvable -> {
                String message =
                        record.deadlineClaim() == null ? unresolvable.message() : "Deadline delivery unresolvable";
                log.warn(
                        "OutboxRelay: entryId={} is unresolvable, backing off {}s. Reason: {}",
                        record.id(),
                        UNRESOLVABLE_BACKOFF.toSeconds(),
                        message);
                yield new Transition(OutboxPublishOutcome.UNRESOLVABLE, OutboxEntryDisposition.DEFERRED, null, null);
            }
        };
    }

    /**
     * Computes the earliest time of the entry's next attempt: the backoff time for a scheduled
     * retry, now plus the unresolvable deferral for a deferred entry.
     *
     * @param record      the outbox record that was processed
     * @param disposition the state change being recorded
     * @return the next attempt time, or {@code null} when the entry will not be attempted again
     */
    @Nullable
    private Instant nextAttemptAt(OutboxRecord record, OutboxEntryDisposition disposition) {
        return switch (disposition) {
            case RETRY_SCHEDULED ->
                OutboxBackoff.computeNextAvailableAt(
                        record.attempt() + 1, config.backoffBaseDelayMs(), config.backoffMaxDelayMs());
            case DEFERRED -> Instant.now().plus(UNRESOLVABLE_BACKOFF);
            case PUBLISHED, DEAD_LETTERED -> null;
        };
    }

    /**
     * Asks the repository to record the decided state change.
     *
     * @param record        the outbox record that was processed
     * @param transition    the decided state change
     * @param nextAttemptAt the next attempt time of a scheduled retry; unused otherwise
     * @return the repository's future: {@code true} when the entry was updated, {@code false} when
     *     this relay no longer owned it
     */
    private Future<Boolean> recordTransition(
            OutboxRecord record, Transition transition, @Nullable Instant nextAttemptAt) {
        UUID token = record.claimToken();
        if (transition.lost()) {
            // The claim is no longer the relay's: nothing is written and the settlement is reported as not recorded.
            return Future.succeededFuture(false);
        }
        if (transition.skip() != null) {
            return outboxRepository.markSkipped(
                    record.id(), nodeId, Objects.requireNonNull(token, "token"), transition.skip());
        }
        if (transition.skipReason() != null) {
            return outboxRepository.markSkipped(
                    record.id(), nodeId, Objects.requireNonNull(token, "token"), transition.skipReason());
        }
        return switch (transition.disposition()) {
            case PUBLISHED -> outboxRepository.markPublished(record.id(), nodeId, token);
            case RETRY_SCHEDULED -> {
                int newAttempt = record.attempt() + 1;
                log.debug(
                        "OutboxRelay: retrying entryId={} attempt={}/{} availableAt={}",
                        record.id(),
                        newAttempt,
                        record.maxAttempts(),
                        nextAttemptAt);
                yield outboxRepository.markRetry(
                        record.id(),
                        nodeId,
                        token,
                        newAttempt,
                        nextAttemptAt,
                        transition.lastError(),
                        transition.errorType());
            }
            case DEAD_LETTERED ->
                outboxRepository.markDeadLetter(
                        record.id(), nodeId, token, transition.lastError(), transition.errorType());
            case DEFERRED -> outboxRepository.markUnresolvable(record.id(), nodeId, token, UNRESOLVABLE_BACKOFF);
        };
    }

    /**
     * Releases a claimed entry that was never dispatched, without counting an attempt.
     *
     * @param record the claimed entry
     * @return the future of the release write
     */
    private Future<Boolean> releaseAfterStop(OutboxRecord record) {
        UUID token = record.claimToken();
        if (token == null) {
            // Nothing to settle it under: stale-lease recovery returns the entry.
            return Future.succeededFuture(false);
        }
        return outboxRepository.markUnresolvable(record.id(), nodeId, token, Duration.ZERO);
    }

    /**
     * Starts one delivery attempt of a claimed reserved entry and settles it under the claim's generation. The
     * handler's {@link DeadlineResult} decides the settlement: an attempt is classified as any publish result is, a
     * skip settles the entry without an attempt, and a loss writes nothing. A handler that throws, returns no future,
     * fails or yields no result costs no attempt: the entry is deferred and nothing is inferred about delivery. The
     * claim reaches no one but the handler, and the slot belongs to the settlement from here on.
     *
     * @param record   the claimed reserved entry
     * @param envelope the envelope of the entry
     * @param claim    the ephemeral claim of the entry
     * @param handler  the handler registered for the reserved destination type
     */
    private void publishClaimed(
            OutboxRecord record, OutboxEnvelope envelope, DeadlineClaim claim, DeadlineHandler handler) {
        long publishStartedNanos = System.nanoTime();
        Future<DeadlineResult> answer;
        try {
            answer = Objects.requireNonNull(
                    handler.publishClaimed(envelope, claim),
                    "DeadlineHandler.publishClaimed() returned null instead of a future");
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            log.warn(
                    "OutboxRelay: synchronous failure from the deadline handler for entryId={}: {}",
                    record.id(),
                    e.getClass().getName());
            answer = Future.failedFuture(e);
        }
        answer.onComplete(ar -> {
            DeadlineResult result = ar.succeeded() ? ar.result() : null;
            if (ar.failed()) {
                log.warn(
                        "OutboxRelay: the deadline handler future of entryId={} failed: {}",
                        record.id(),
                        ar.cause().getClass().getName());
            }
            settle(
                    record,
                    envelope,
                    () -> decide(record, result),
                    Duration.ofNanos(System.nanoTime() - publishStartedNanos));
        });
    }

    /**
     * Decides what happens to a claimed reserved entry after its handler answered.
     *
     * @param record the claimed reserved entry
     * @param result what the handler reported, or {@code null} when it reported nothing usable
     * @return the transition to record
     */
    private static Transition decide(OutboxRecord record, @Nullable DeadlineResult result) {
        return switch (result) {
            case null -> classify(record, deferral());
            case DeadlineResult.Attempt attempt -> classify(record, attempt.result());
            case DeadlineResult.Skip skip -> {
                log.debug("OutboxRelay: skipping entryId={} as {}", record.id(), skip.reason());
                yield new Transition(
                        OutboxPublishOutcome.SUCCESS,
                        OutboxEntryDisposition.PUBLISHED,
                        null,
                        null,
                        skip.reason(),
                        false);
            }
            case DeadlineResult.Lost ignored -> {
                log.debug("OutboxRelay: the claim of entryId={} is lost; nothing is written", record.id());
                yield new Transition(
                        OutboxPublishOutcome.SUCCESS, OutboxEntryDisposition.PUBLISHED, null, null, null, true);
            }
        };
    }

    /**
     * The result that stands in for a reserved handler that did not answer: deferred without an attempt.
     *
     * @return an unresolvable result with a fixed message
     */
    private static OutboxPublishResult deferral() {
        return OutboxPublishResult.unresolvable("The deadline handler gave no usable result");
    }

    // --- Publish observers ---

    /**
     * Notifies every registered {@link OutboxPublishObserver} of one completed attempt, in sorted
     * order. Called on the relay's context. An {@link Exception}, {@link LinkageError},
     * {@link AssertionError} or {@link StackOverflowError} from one observer does not stop the
     * remaining observers and never reaches the caller; it is reported through the
     * {@link ObserverFailureReporter}: a {@link LinkageError}, which means the observer cannot run at
     * all and would repeat for every attempt, at error level at a limited rate per observer class,
     * the others at warn level each time, by class name. Any other {@link Error} propagates.
     *
     * @param record              the outbox record that was processed
     * @param envelope            the envelope built for the record
     * @param transition          the outcome of the attempt and the state change asked for
     * @param dispositionRecorded whether the repository confirmed the state change
     * @param nextAttemptAt       the next attempt time, or {@code null}
     * @param elapsed             the time the publish call took, or zero when none was made
     */
    private void notifyObservers(
            OutboxRecord record,
            OutboxEnvelope envelope,
            Transition transition,
            boolean dispositionRecorded,
            @Nullable Instant nextAttemptAt,
            Duration elapsed) {
        if (observers.isEmpty()) {
            return;
        }
        final OutboxPublishCompletedEvent event;
        try {
            event = new OutboxPublishCompletedEvent(
                    String.valueOf(record.id()),
                    record.destinationType(),
                    envelope.destination(),
                    envelope.attempt(),
                    record.maxAttempts(),
                    transition.outcome(),
                    transition.disposition(),
                    dispositionRecorded,
                    nextAttemptAt,
                    transition.errorType(),
                    elapsed,
                    Instant.now(),
                    transition.skipReason());
        } catch (RuntimeException e) {
            log.warn(
                    "OutboxRelay: could not build the publish event for entryId={}; observers are not notified: {}",
                    record.id(),
                    e.getMessage(),
                    e);
            return;
        }
        for (OutboxPublishObserver observer : observers) {
            try {
                observer.onPublishCompleted(event, envelope);
            } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
                observerFailureReporter.report(observer.getClass(), "onPublishCompleted", e);
            }
        }
    }

    /**
     * Tells every registered {@link OutboxPublishObserver} that a claim completed, in sorted order, with the time it
     * took and the number of entries it returned. Called on the relay's context; a failure of one observer is
     * contained exactly as in {@link #notifyObservers}.
     *
     * @param duration the time from asking for the batch to its completion
     * @param claimed  the number of entries the claim returned
     */
    private void notifyClaimCompleted(Duration duration, int claimed) {
        for (OutboxPublishObserver observer : observers) {
            try {
                observer.onClaimCompleted(duration, claimed);
            } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
                observerFailureReporter.report(observer.getClass(), "onClaimCompleted", e);
            }
        }
    }

    // --- LISTEN/NOTIFY ---

    /**
     * Opens a dedicated PostgreSQL connection and issues a {@code LISTEN} command on
     * {@link #NOTIFY_CHANNEL}. When a notification arrives, triggers an immediate poll.
     * If the connection is lost, the verticle continues in polling-only mode.
     *
     * @return a future that completes when the LISTEN command is issued
     */
    private Future<Void> openListenConnection() {
        return PgConnection.connect(vertx, connectOptions).compose(conn -> {
            conn.notificationHandler(notification -> {
                if (NOTIFY_CHANNEL.equals(notification.getChannel()) && running) {
                    log.trace("OutboxRelay: received NOTIFY on channel={}, triggering poll", NOTIFY_CHANNEL);
                    onNotification();
                }
            });
            conn.closeHandler(v -> {
                listenConnection = null;
                log.warn("OutboxRelay: LISTEN connection closed, falling back to polling-only nodeId={}", nodeId);
            });
            // Assign listenConnection only after LISTEN succeeds to avoid resource leak
            return conn.query("LISTEN " + NOTIFY_CHANNEL)
                    .execute()
                    .mapEmpty()
                    .map(v -> {
                        listenConnection = conn;
                        return (Void) null;
                    })
                    .recover(err -> {
                        conn.close();
                        return Future.failedFuture(err);
                    });
        });
    }

    /**
     * Takes a wake-up from the LISTEN connection: resets the backoff and asks for a pass now. A
     * notification that arrives during a claim may announce a row the claim did not see, so that
     * claim is followed by a pass whatever it returns. Must run on the relay's own context.
     */
    void onNotification() {
        currentPollDelay = config.pollingIntervalMs();
        requestPass(true);
    }

    // --- Helpers ---

    /**
     * Cancels a Vert.x timer by ID. No-ops when the timer ID is {@code -1L}.
     *
     * @param timerId the timer ID to cancel
     */
    private void cancelTimer(long timerId) {
        if (timerId != -1L) {
            vertx.cancelTimer(timerId);
        }
    }

    /**
     * Returns the simple class name of the cause's class, or {@code null} if {@code cause} is
     * {@code null}.
     *
     * @param cause the throwable, or {@code null}
     * @return the class name string, or {@code null}
     */
    private static String typeName(Throwable cause) {
        return cause != null ? cause.getClass().getName() : null;
    }

    /**
     * Builds a handler map from a set of {@link OutboxDestinationHandler} instances, keyed
     * by {@link DestinationType}.
     *
     * @param handlers the set of handlers to index
     * @return an immutable map from destination type to handler
     */
    static Map<DestinationType, OutboxDestinationHandler> buildHandlerMap(
            java.util.Set<OutboxDestinationHandler> handlers) {
        Map<DestinationType, OutboxDestinationHandler> map = new HashMap<>();
        for (OutboxDestinationHandler handler : handlers) {
            requireCompatible(handler.destinationType(), handler);
            OutboxDestinationHandler previous = map.put(handler.destinationType(), handler);
            if (previous != null) {
                throw new IllegalStateException(
                        "Duplicate OutboxDestinationHandler for type " + handler.destinationType());
            }
        }
        return Map.copyOf(map);
    }

    /**
     * Refuses a handler that cannot serve its destination type: the reserved deadline type is served only by a
     * {@link DeadlineHandler}, because a reserved entry is never delivered without its claim, and a
     * {@link DeadlineHandler} serves nothing else.
     *
     * @param type    the destination type the handler is registered for
     * @param handler the handler
     * @throws IllegalStateException if the handler and the type do not match
     */
    private static void requireCompatible(DestinationType type, OutboxDestinationHandler handler) {
        boolean reserved = DeadlineOutbox.DESTINATION_TYPE.equals(type);
        if (reserved && !(handler instanceof DeadlineHandler)) {
            throw new IllegalStateException("The handler for destination type " + type.id()
                    + " must be a DeadlineHandler, because its entries are delivered only with a claim");
        }
        if (!reserved && handler instanceof DeadlineHandler) {
            throw new IllegalStateException("A DeadlineHandler serves only destination type "
                    + DeadlineOutbox.DESTINATION_TYPE.id() + ", not " + type.id());
        }
    }

    /**
     * Derives the relay's per-type claim scopes from the deduped handler map.
     *
     * <p>Iterates each entry in the handler map, calls {@link OutboxDestinationHandler#claimScope()}
     * on the handler, and collects the results into a {@link RelayCapabilities} instance keyed by
     * the same {@link DestinationType} that the dispatch path uses. The resulting capabilities are
     * passed to {@link OutboxRepository#claimBatch} so the claim query admits only rows this relay
     * node is capable of delivering.
     *
     * <p>Fails fast with a {@link NullPointerException} if any handler returns {@code null} from
     * {@link OutboxDestinationHandler#claimScope()}, naming the offending destination type in the
     * message. A {@code null} scope is a programming error in the handler implementation; failing
     * at startup rather than silently over-claiming or under-claiming is the safe default.
     *
     * @param handlerMap the deduped map of destination types to handlers, as returned by
     *                   {@link #buildHandlerMap(java.util.Set)}
     * @return a {@link RelayCapabilities} whose {@code byType} map contains one entry per handler,
     *         keyed by the same {@link DestinationType} the dispatch path uses for lookup
     * @throws NullPointerException if any handler's {@link OutboxDestinationHandler#claimScope()}
     *                              returns {@code null}; the message names the offending type id
     */
    static RelayCapabilities deriveCapabilities(Map<DestinationType, OutboxDestinationHandler> handlerMap) {
        Map<DestinationType, ClaimScope> byType = new HashMap<>();
        for (Map.Entry<DestinationType, OutboxDestinationHandler> entry : handlerMap.entrySet()) {
            ClaimScope scope = entry.getValue().claimScope();
            Objects.requireNonNull(
                    scope,
                    "OutboxDestinationHandler.claimScope() returned null for destination type '"
                            + entry.getKey().id() + "'");
            byType.put(entry.getKey(), scope);
        }
        return new RelayCapabilities(byType);
    }
}
