// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.engine;

import dev.vertique.workflow.config.WorkflowRecordingConfig;
import dev.vertique.workflow.engine.executor.ParkedSignals;
import dev.vertique.workflow.engine.executor.StepLimitExceededException;
import dev.vertique.workflow.engine.history.DecisionLog;
import dev.vertique.workflow.engine.spi.RecordedTimer;
import dev.vertique.workflow.engine.spi.TimerCommandSpec;
import dev.vertique.workflow.engine.spi.TimerCommandSpec.FireTime;
import dev.vertique.workflow.engine.spi.WorkflowCommandRepository;
import dev.vertique.workflow.engine.spi.WorkflowHistoryRepository;
import dev.vertique.workflow.engine.spi.WorkflowInstanceRepository;
import dev.vertique.workflow.events.WorkflowEventType;
import dev.vertique.workflow.exception.WorkflowConflictException;
import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.exception.WorkflowInvalidPayloadException;
import dev.vertique.workflow.exception.WorkflowSubjectVersionUnavailableException;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.plan.CompensationNode;
import dev.vertique.workflow.plan.CompleteNode;
import dev.vertique.workflow.plan.DecisionNode;
import dev.vertique.workflow.plan.FailNode;
import dev.vertique.workflow.plan.HumanTaskNode;
import dev.vertique.workflow.plan.ServiceDispatchNode;
import dev.vertique.workflow.plan.TimerNode;
import dev.vertique.workflow.plan.TimerSpec;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.plan.WorkflowNode;
import dev.vertique.workflow.registry.RuntimeWorkflow;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.sideeffect.Admission;
import dev.vertique.workflow.sideeffect.IntentKind;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent;
import dev.vertique.workflow.state.WaitType;
import dev.vertique.workflow.state.WorkflowEntryType;
import dev.vertique.workflow.state.WorkflowHistoryEntry;
import dev.vertique.workflow.state.WorkflowInstance;
import dev.vertique.workflow.state.WorkflowStatus;
import dev.vertique.workflow.tasks.TaskAssignment;
import dev.vertique.workflow.tasks.TaskDecisionDescriptor;
import dev.vertique.workflow.tasks.TaskRecord;
import dev.vertique.workflow.tasks.TaskStore;
import dev.vertique.workflow.timer.TimerPurpose;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.Json;
import io.vertx.sqlclient.SqlClient;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Package-private collaborator owning the core state-machine transition driver.
 *
 * <p>This class is extracted from {@link WorkflowEngine}. It owns the mutually recursive
 * transition loop and the per-node handlers for the single-path plan nodes:
 * <ul>
 *   <li>{@link #driveTransitions} / {@link #driveTransitionsStep} — the {@code Future.compose}
 *       recursion that advances {@code currentStepId} until a wait, terminal, or error state.</li>
 *   <li>{@link #handleServiceDispatch}, {@link #handleWaitSignal} (+timeout),
 *       {@link #handleDecision}, {@link #handleComplete}, {@link #handleFail},
 *       {@link #handleTimerNode}, {@link #handleHumanTaskNode} (+due-date) — the per-node
 *       handlers.</li>
 * </ul>
 *
 * <p><b>Mutual recursion / cycle-break (driver ↔ fork/join).</b> The driver dispatches a
 * {@link dev.vertique.workflow.plan.ForkNode} to {@link ForkJoinCoordinator#handleForkNode}, and the
 * coordinator drives the parent instance back into {@link #driveTransitionsStep} after a join
 * decides. To break the Dagger constructor cycle, the driver injects the coordinator
 * <em>eagerly</em> while the coordinator injects a {@link Provider}{@code <}{@link
 * WorkflowTransitionDriver}{@code >} <em>lazily</em> (the lazy
 * {@code Provider} is on the {@link ForkJoinCoordinator} side; the driver is eager).
 *
 * <p><b>Task back-edge.</b> {@link #handleHumanTaskNode} (+due-date) needs the task-creation
 * helpers {@code resolveAssignment} and {@code appendTaskCreatedHistory}, which live on
 * {@link TaskLifecycleService}. The driver reaches them through a lazy
 * {@link Provider}{@code <}{@link TaskLifecycleService}{@code >}; this lazy {@code Provider} also
 * breaks the driver↔task constructor cycle (the service injects the driver eagerly). The static
 * {@link TaskLifecycleService#buildTaskRecord} helper is invoked statically (no back-edge needed).
 *
 * <p><b>Timer back-edge.</b> The timer-bearing handlers
 * ({@link #handleTimerNode}, {@link #handleWaitSignalWithTimeout}, {@link #handleHumanTaskNodeWithDueDate})
 * depend on {@link TimerLifecycleService#resolveFireAt}. The driver reaches it through a lazy
 * {@link Provider}{@code <}{@link TimerLifecycleService}{@code >}; this lazy {@code Provider} breaks
 * the driver↔timer constructor cycle (the timer service injects the driver eagerly to drive
 * transitions after a timer fires). The driver does not reference the engine facade.
 *
 * <p>Instances are {@code @Singleton} and constructed by Dagger via {@code @Inject}.
 */
@Singleton
final class WorkflowTransitionDriver {

    // --- Dependencies ---

    private final WorkflowInstanceRepository<SqlClient> instances;
    private final WorkflowHistoryRepository<SqlClient> history;
    private final RecorderRouter recorders;
    private final WorkflowCommandRepository<SqlClient> commands;
    private final TaskStore<SqlClient> taskStore;
    private final WorkflowEventEmitter eventEmitter;
    private final ReminderScheduler reminderScheduler;
    private final CompensationService compensationService;
    private final ForkJoinCoordinator forkJoin;
    private final Clock clock;
    private final DecisionLog decisions;
    private final SignalWaits signalWaits;
    private final RecordTimePayloadValidator recordValidator;

    /**
     * Lazy back-edge to {@link TimerLifecycleService} for the {@code resolveFireAt} helper used by
     * the timer-bearing node handlers ({@link #handleTimerNode},
     * {@link #handleWaitSignalWithTimeout}, {@link #handleHumanTaskNodeWithDueDate}). The
     * {@code Provider} is lazy so the driver↔timer constructor cycle does not form (the timer
     * service injects the driver eagerly); it is dereferenced only at runtime, inside the node
     * handlers, by which point construction is complete.
     */
    private final Provider<TimerLifecycleService> timerPvd;

    /**
     * Lazy back-edge to {@link TaskLifecycleService} for the task-creation helpers
     * ({@code resolveAssignment}, {@code appendTaskCreatedHistory}) used by
     * {@link #handleHumanTaskNode}. The {@code Provider} is lazy so the driver↔task constructor cycle
     * does not form (the service injects the driver eagerly); it is dereferenced only at runtime,
     * inside the node handlers, by which point construction is complete.
     */
    private final Provider<TaskLifecycleService> taskPvd;

    /** The application of parked signals at the end of a drive; connected by the signal handler, absent in legacy tests. */
    private volatile ParkedSignals parkedSignals;

    /**
     * The step counters of the segments that run with a step cap, keyed by the segment's transaction handle by
     * identity. A drive on a handle with no counter is not capped.
     */
    private final Map<SqlClient, StepCounter> stepCounters = Collections.synchronizedMap(new IdentityHashMap<>());

    /** Counts the nodes one segment executes against its cap. */
    private static final class StepCounter {
        private final int cap;
        private int steps;

        StepCounter(int cap) {
            this.cap = cap;
        }

        boolean overrun() {
            return ++steps > cap;
        }
    }

    /**
     * Constructs a new transition driver.
     *
     * @param instances the instance repository used for optimistic-concurrency state transitions
     * @param history the history repository used to read prior entries and append lifecycle entries
     * @param recorders the recorder router used to route side-effect intents (service)
     * @param commands the command repository that records the timers of timed waits
     * @param taskStore the task store used to insert task rows for human-task nodes
     * @param eventEmitter the event emitter used to emit lifecycle events on state transitions
     * @param reminderScheduler the reminder scheduler used to schedule task-reminder timers
     * @param compensationService the single-path compensation service invoked from the fail handler
     * @param forkJoin the fork/join coordinator dispatched to for {@code ForkNode}; injected eagerly
     *     (the coordinator holds the lazy {@code Provider<WorkflowTransitionDriver>} back-edge)
     * @param clock the clock used to timestamp entries and state updates
     * @param decisions the decision log that records each step the driver takes
     * @param signalWaits the open wait records written when an instance enters a signal wait that declares a key
     * @param recording the recording bounds a declared output is held to when its instance completes; the defaults
     *     when absent
     * @param timerPvd lazy provider of the timer-lifecycle service, used for the {@code resolveFireAt}
     *     helper when handling a timer node, a wait-signal node with a timeout, or a human-task node
     *     with a due date; lazy to break the driver↔timer constructor cycle, dereferenced only at
     *     runtime
     * @param taskPvd lazy provider of the task-lifecycle service, used for the task-creation helpers
     *     ({@code resolveAssignment}, {@code appendTaskCreatedHistory}) when handling a human-task
     *     node; lazy to break the driver↔task constructor cycle, dereferenced only at runtime
     */
    @Inject
    WorkflowTransitionDriver(
            WorkflowInstanceRepository<SqlClient> instances,
            WorkflowHistoryRepository<SqlClient> history,
            RecorderRouter recorders,
            WorkflowCommandRepository<SqlClient> commands,
            TaskStore<SqlClient> taskStore,
            WorkflowEventEmitter eventEmitter,
            ReminderScheduler reminderScheduler,
            CompensationService compensationService,
            ForkJoinCoordinator forkJoin,
            Clock clock,
            DecisionLog decisions,
            SignalWaits signalWaits,
            Optional<WorkflowRecordingConfig> recording,
            Provider<TimerLifecycleService> timerPvd,
            Provider<TaskLifecycleService> taskPvd) {
        this.recordValidator = new RecordTimePayloadValidator(recording.orElseGet(WorkflowRecordingConfig::defaults));
        this.instances = instances;
        this.history = history;
        this.recorders = recorders;
        this.commands = commands;
        this.taskStore = taskStore;
        this.eventEmitter = eventEmitter;
        this.reminderScheduler = reminderScheduler;
        this.compensationService = compensationService;
        this.forkJoin = forkJoin;
        this.clock = clock;
        this.decisions = decisions;
        this.signalWaits = signalWaits;
        this.timerPvd = timerPvd;
        this.taskPvd = taskPvd;
    }

    // --- State machine driver ---

    /**
     * Drives the state machine forward from the instance's {@code currentStepId} until a wait,
     * terminal, or error state is reached.
     *
     * <p>Implemented as mutual recursion via {@code Future.compose} to avoid blocking.
     *
     * @param inst the current instance snapshot (version already incremented before this call)
     * @param rw the resolved runtime workflow
     * @param tx the active transaction
     * @return a {@link Future} that completes when the engine reaches a stable state
     */
    Future<Void> driveTransitions(WorkflowInstance inst, RuntimeWorkflow rw, SqlClient tx) {
        return driveTransitionsStep(inst, rw, tx).compose(done -> afterInlineDrive(inst.id(), tx));
    }

    /**
     * Applies the parked signals that the waits a drive has just reached accept. It runs at the end of a top-level drive,
     * after everything the drive wrote, so a parked signal's application never sees a half-written instance; a transaction
     * whose caller drains itself (an executor segment, or a drain that is running) is left alone.
     *
     * @param id the instance the drive moved
     * @param tx the active transaction
     * @return a future that completes when the parked signals are applied
     */
    Future<Void> afterInlineDrive(WorkflowInstanceId id, SqlClient tx) {
        ParkedSignals parked = parkedSignals;
        return parked == null ? Future.succeededFuture() : parked.afterDrive(id, tx);
    }

    /**
     * Connects the parked-signal application that the drive calls at the end of a drive.
     *
     * @param parked the parked-signal application
     */
    void attachParkedSignals(ParkedSignals parked) {
        this.parkedSignals = parked;
    }

    /**
     * Runs a segment's work with a cap on the nodes it executes: every node the driver steps through on the
     * segment's transaction handle counts, and the node past the cap fails with a {@link StepLimitExceededException}.
     * The counter is dropped when the work completes.
     *
     * @param tx   the segment's transaction handle
     * @param cap  the most nodes the segment may execute; {@link Integer#MAX_VALUE} for no cap
     * @param work the segment's work
     * @param <T>  the result type of the work
     * @return the future of the work
     */
    <T> Future<T> withStepCap(SqlClient tx, int cap, Supplier<Future<T>> work) {
        if (cap == Integer.MAX_VALUE) {
            return work.get();
        }
        stepCounters.put(tx, new StepCounter(cap));
        Future<T> result;
        try {
            result = work.get();
        } catch (RuntimeException e) {
            stepCounters.remove(tx);
            throw e;
        }
        return result.onComplete(ignored -> stepCounters.remove(tx));
    }

    /**
     * The nodes the capped segment on this transaction handle has executed so far.
     *
     * @param tx the segment's transaction handle
     * @return the count, {@code 0} when the segment is not capped
     */
    int stepsUsed(SqlClient tx) {
        StepCounter counter = stepCounters.get(tx);
        return counter == null ? 0 : counter.steps;
    }

    /**
     * The most nodes the segment on this transaction handle may execute.
     *
     * @param tx the segment's transaction handle
     * @return the cap, {@link Integer#MAX_VALUE} when the segment is not capped
     */
    int stepCap(SqlClient tx) {
        StepCounter counter = stepCounters.get(tx);
        return counter == null ? Integer.MAX_VALUE : counter.cap;
    }

    /** Counts every executed node, including a reply wait entered directly by its dispatch. */
    private @Nullable StepLimitExceededException countStep(SqlClient tx) {
        StepCounter counter = stepCounters.get(tx);
        return counter != null && counter.overrun() ? new StepLimitExceededException(counter.cap) : null;
    }

    /**
     * Executes one step of the state machine, then recurses via {@code Future.compose} for
     * non-terminal, non-waiting transitions.
     *
     * <p>{@link ForkJoinCoordinator#advanceInstanceAfterJoin} continues the parent instance through
     * this method after a join decides, via the coordinator's lazy
     * {@code Provider<WorkflowTransitionDriver>} back-edge.
     *
     * @param inst the current instance snapshot
     * @param rw the resolved runtime workflow
     * @param tx the active transaction
     * @return a {@link Future} that completes when the engine settles
     */
    Future<Void> driveTransitionsStep(WorkflowInstance inst, RuntimeWorkflow rw, SqlClient tx) {
        StepLimitExceededException limit = countStep(tx);
        if (limit != null) {
            return Future.failedFuture(limit);
        }
        WorkflowNode node = rw.nodeById().get(inst.currentStepId());
        if (node == null) {
            return Future.failedFuture(new WorkflowDefinitionException(
                    "Step '" + inst.currentStepId() + "' not found in plan '" + inst.definitionId() + "'"));
        }

        WorkflowDefinitionException refused = mainPathRefusal(node, rw);
        if (refused != null) {
            return Future.failedFuture(refused);
        }

        return switch (node) {
            case ServiceDispatchNode sdn -> handleServiceDispatch(inst, sdn, rw, tx);
            case WaitSignalNode wsn -> handleWaitSignal(inst, wsn, rw, tx);
            case DecisionNode dn -> handleDecision(inst, dn, rw, tx);
            case CompleteNode cn -> handleComplete(inst, cn, rw, tx);
            case FailNode fn -> handleFail(inst, fn, rw, tx);
            case CompensationNode cn ->
                Future.failedFuture(new WorkflowDefinitionException("CompensationNode '" + cn.stepId()
                        + "' reached via forward flow; compensation nodes only run from compensate(...)"));
            case TimerNode tn -> handleTimerNode(inst, tn, rw, tx);
            case HumanTaskNode hn -> handleHumanTaskNode(inst, hn, rw, tx);
            case dev.vertique.workflow.plan.ForkNode fn -> forkJoin.handleForkNode(inst, fn, rw, tx);
            // JoinNode is reached only via evaluateJoin; direct execution is a definition error.
            case dev.vertique.workflow.plan.JoinNode jn ->
                Future.failedFuture(new WorkflowDefinitionException("JoinNode '" + jn.stepId()
                        + "' reached via forward flow; joins advance via branch-token completion only"));
        };
    }

    /**
     * Refuses a node of a bounded call on the main path unless it is the call itself and the recorder that owns
     * service intents can admit a call before its cutoff. The generated wait is never entered by a drive: the
     * dispatch enters it directly, so any other arrival, such as an opaque decision naming it, is refused.
     */
    private @Nullable WorkflowDefinitionException mainPathRefusal(WorkflowNode node, RuntimeWorkflow rw) {
        if (node instanceof ServiceDispatchNode call
                && call.deadline() != null
                && recorders.supportsDeadline(IntentKind.SERVICE)) {
            return null;
        }
        return boundedCallRefusal(node, rw);
    }

    /**
     * Rejects both entry points before recording anything. An opaque decision can name the
     * generated wait directly, so checking only the dispatch would still allow an orphan timer.
     *
     * @param node the node about to execute
     * @param rw the resolved runtime workflow
     * @return the definition failure to fail the step with, or {@code null} for any other node
     */
    static @Nullable WorkflowDefinitionException boundedCallRefusal(WorkflowNode node, RuntimeWorkflow rw) {
        ServiceDispatchNode call = boundedCallFor(node, rw);
        if (call == null) {
            return null;
        }
        return new WorkflowDefinitionException("Step '" + node.stepId() + "' belongs to the call '" + call.stepId()
                + "', which requires deadline support");
    }

    /**
     * Finds the bounded dispatch for a call or its generated reply wait in the pinned plan.
     *
     * @param node the node being executed
     * @param rw the resolved runtime workflow
     * @return the dispatch, or {@code null} if the node does not belong to a bounded call
     */
    static @Nullable ServiceDispatchNode boundedCallFor(WorkflowNode node, RuntimeWorkflow rw) {
        ServiceDispatchNode call = null;
        if (node instanceof ServiceDispatchNode dispatch) {
            call = dispatch;
        } else if (node instanceof WaitSignalNode wait
                && wait.reply() != null
                && rw.nodeById().get(wait.reply().callStepId()) instanceof ServiceDispatchNode dispatch) {
            call = dispatch;
        }
        return call != null && call.deadline() != null ? call : null;
    }

    /**
     * Handles a {@link ServiceDispatchNode}: builds and routes the intent, persists history, then
     * advances {@code currentStepId} and continues the state machine.
     *
     * @param inst the current instance
     * @param sdn the node to process
     * @param rw the resolved runtime workflow
     * @param tx the active transaction
     * @return a {@link Future} that continues the state machine after the intent is recorded
     */
    private Future<Void> handleServiceDispatch(
            WorkflowInstance inst, ServiceDispatchNode sdn, RuntimeWorkflow rw, SqlClient tx) {
        Object stateObj = Json.decodeValue(Buffer.buffer(inst.stateJson()), rw.stateType());
        if (sdn.deadline() != null) {
            return handleBoundedServiceDispatch(inst, sdn, stateObj, rw, tx);
        }
        Object payload;
        try {
            payload = payloadOf(sdn, stateObj, rw);
        } catch (WorkflowDefinitionException e) {
            return Future.failedFuture(e);
        }

        WaitSignalNode replyWait = replyWaitFor(sdn, rw);
        java.util.UUID waitId = replyWait == null ? null : java.util.UUID.randomUUID();
        Future<Void> opened =
                replyWait == null ? Future.succeededFuture() : signalWaits.openReply(inst, replyWait, rw, waitId, tx);
        return opened.compose(ignored -> history.nextSequence(inst.id(), tx)).compose(seq -> {
            WorkflowSideEffectIntent intent = serviceIntent(inst, sdn, payload, seq, waitId, replyWait);

            return recorders
                    .route(intent, tx)
                    .compose(result -> appendSideEffectRecorded(inst, sdn, seq, tx))
                    .compose(v -> advanceToNext(inst, sdn, rw, tx));
        });
    }

    /**
     * Runs the payload factory of a dispatch against the decoded state.
     *
     * @throws WorkflowDefinitionException if the factory throws
     */
    private static Object payloadOf(ServiceDispatchNode sdn, Object stateObj, RuntimeWorkflow rw) {
        try {
            @SuppressWarnings("unchecked")
            var factory = (java.util.function.Function<Object, Object>)
                    (java.util.function.Function<?, ?>) rw.callbacks().payloadFactory(sdn.payloadCallbackId());
            return factory.apply(stateObj);
        } catch (Exception e) {
            if (sdn.deadline() != null) {
                throw new WorkflowDefinitionException("The payload factory of step '" + sdn.stepId() + "' failed");
            }
            throw new WorkflowDefinitionException(
                    "payloadFactory threw for step '" + sdn.stepId() + "': " + e.getMessage());
        }
    }

    private static WorkflowSideEffectIntent serviceIntent(
            WorkflowInstance inst,
            ServiceDispatchNode sdn,
            Object payload,
            long seq,
            @Nullable UUID waitId,
            @Nullable WaitSignalNode replyWait) {
        return new WorkflowSideEffectIntent(
                IntentKind.SERVICE,
                sdn.targetId(),
                payload,
                Map.of(),
                new WorkflowSideEffectIntent.Correlation(
                        inst.id(),
                        seq,
                        inst.definitionId(),
                        inst.definitionScopeKey(),
                        inst.scopeKey(),
                        sdn.stepId(),
                        null,
                        null,
                        null,
                        replyWait == null
                                ? null
                                : new WorkflowSideEffectIntent.Correlation.Reply(
                                        waitId, replyWait.reply().completesLater())));
    }

    private Future<Void> appendSideEffectRecorded(
            WorkflowInstance inst, ServiceDispatchNode sdn, long seq, SqlClient tx) {
        String histPayload = Json.encode(SideEffectRecordedHistoryPayload.of(sdn.stepId(), sdn.targetId()));
        return history.append(
                new WorkflowHistoryEntry(
                        inst.id(), seq, WorkflowEntryType.SIDE_EFFECT_RECORDED, histPayload, clock.instant()),
                tx);
    }

    /** Moves the instance to the step after a recorded dispatch, logs the decision and continues the drive. */
    private Future<Void> advanceToNext(
            WorkflowInstance inst, ServiceDispatchNode sdn, RuntimeWorkflow rw, SqlClient tx) {
        return advanceAfterDispatch(inst, sdn, sdn.nextStepId(), "intent", tx)
                .compose(advanced -> driveTransitionsStep(advanced, rw, tx));
    }

    private Future<WorkflowInstance> advanceAfterDispatch(
            WorkflowInstance inst, ServiceDispatchNode sdn, String toStepId, String decision, SqlClient tx) {
        long prevVersion = inst.version();
        WorkflowInstance advanced = inst.withVersion(prevVersion + 1)
                .withCurrentStepId(toStepId)
                .withWait(null, null)
                .withError(null, null)
                .withUpdatedAt(clock.instant());
        return instances.updateOptimistic(advanced, prevVersion, tx).compose(rowCount -> {
            if (rowCount == 0) {
                return Future.failedFuture(
                        new WorkflowConflictException("Optimistic concurrency conflict for instance '"
                                + inst.id().value() + "' at step '" + sdn.stepId() + "'"));
            }
            return decisions.record(inst, advanced, sdn.stepId(), decision, tx).map(logged -> advanced);
        });
    }

    /**
     * Handles a call whose admission is decided by a cutoff: the recorder admits the intent only while the cutoff has
     * not passed and returns the instants it fixed, and the reply wait is opened and timed from them.
     *
     * <p>The cutoff is read from the persisted state. When the recorder reports that the cutoff had already passed,
     * nothing was written and the instance moves to the elapsed step with its state unchanged. Otherwise the instance
     * opens exactly one reply wait that expires at the admitted expiry, records the intent and enters the wait with a
     * timer that fires at that expiry.
     */
    private Future<Void> handleBoundedServiceDispatch(
            WorkflowInstance inst, ServiceDispatchNode sdn, Object stateObj, RuntimeWorkflow rw, SqlClient tx) {
        Object payload;
        Instant deadline;
        Duration budget;
        WaitSignalNode replyWait;
        try {
            deadline = resolveDeadline(sdn, stateObj, rw);
            replyWait = replyWaitOf(sdn, rw);
            budget = replyBudget(sdn, replyWait);
            payload = payloadOf(sdn, stateObj, rw);
        } catch (WorkflowDefinitionException e) {
            return Future.failedFuture(e);
        }
        UUID waitId = UUID.randomUUID();
        return history.nextSequence(inst.id(), tx).compose(seq -> {
            WorkflowSideEffectIntent intent = serviceIntent(inst, sdn, payload, seq, waitId, replyWait);
            return recorders.routeBefore(intent, deadline, budget, tx).compose(admission -> {
                // A recorder is an extension point; one that completes with no decision is refused, not trusted.
                if (Objects.isNull(admission)) {
                    return Future.failedFuture(new IllegalStateException(
                            "The recorder returned no admission decision for step '" + sdn.stepId() + "'"));
                }
                if (admission.isEmpty()) {
                    return advanceAfterDispatch(inst, sdn, sdn.deadline().elapsedStepId(), "elapsed", tx)
                            .compose(advanced -> driveTransitionsStep(advanced, rw, tx));
                }
                Admission admitted = admission.get();
                if (admitted.expiresAt().isAfter(deadline)) {
                    return Future.failedFuture(new IllegalStateException(
                            "The admission of step '" + sdn.stepId() + "' expires after its cutoff"));
                }
                StepLimitExceededException limit = countStep(tx);
                if (limit != null) {
                    return Future.failedFuture(limit);
                }
                return signalWaits
                        .openReply(inst, replyWait, rw, waitId, admitted.expiresAt(), tx)
                        .compose(opened -> appendSideEffectRecorded(inst, sdn, seq, tx))
                        .compose(v -> advanceAfterDispatch(inst, sdn, sdn.nextStepId(), "intent", tx))
                        .compose(advanced ->
                                handleWaitSignalWithTimeout(advanced, replyWait, rw, admitted.expiresAt(), tx));
            });
        });
    }

    /**
     * Reads the cutoff of a call from the persisted state, without rounding.
     *
     * @throws WorkflowDefinitionException if the resolver is missing, throws or returns nothing, or the instant is
     *     outside the years 0001 to 9999 or has more than microsecond precision; the message carries no text of the
     *     cause
     */
    private static Instant resolveDeadline(ServiceDispatchNode sdn, Object stateObj, RuntimeWorkflow rw) {
        Instant resolved;
        try {
            @SuppressWarnings("unchecked")
            var resolver = (java.util.function.Function<Object, Instant>) (java.util.function.Function<?, ?>)
                    rw.callbacks().timerResolver(sdn.deadline().resolver());
            resolved = resolver.apply(stateObj);
        } catch (Exception e) {
            throw new WorkflowDefinitionException("The cutoff resolver of step '" + sdn.stepId() + "' failed");
        }
        if (resolved == null
                || resolved.isBefore(EARLIEST_CUTOFF)
                || resolved.isAfter(LATEST_CUTOFF)
                || resolved.getNano() % 1_000 != 0) {
            throw new WorkflowDefinitionException("The cutoff resolver of step '" + sdn.stepId()
                    + "' returned no instant of microsecond precision between the years 0001 and 9999");
        }
        return resolved;
    }

    private static final Instant EARLIEST_CUTOFF = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant LATEST_CUTOFF = Instant.parse("9999-12-31T23:59:59.999999Z");

    private static @Nullable WaitSignalNode replyWaitFor(ServiceDispatchNode sdn, RuntimeWorkflow rw) {
        var next = rw.nodeById().get(sdn.nextStepId());
        return next instanceof WaitSignalNode wait
                        && wait.reply() != null
                        && wait.reply().callStepId().equals(sdn.stepId())
                ? wait
                : null;
    }

    private static WaitSignalNode replyWaitOf(ServiceDispatchNode sdn, RuntimeWorkflow rw) {
        WaitSignalNode wait = replyWaitFor(sdn, rw);
        if (wait != null && wait.timeout() != null) {
            return wait;
        }
        throw new WorkflowDefinitionException(
                "Step '" + sdn.stepId() + "' requires its own timed reply wait as the next step");
    }

    private static Duration replyBudget(ServiceDispatchNode sdn, WaitSignalNode wait) {
        if (wait.timeout().timeout() instanceof TimerSpec.After after) {
            return after.delay();
        }
        throw new WorkflowDefinitionException("Step '" + sdn.stepId() + "' requires a relative reply timeout");
    }

    /**
     * Handles a {@link WaitSignalNode}: transitions the instance to {@code WAITING} and returns.
     *
     * <p>When the node has a {@link WaitSignalNode.TimeoutBranch}, a {@code TIMEOUT} timer command
     * is recorded first. The timer id is stored in {@code waitAuxId} so
     * the engine can cancel the timer if the expected signal arrives before the deadline.
     *
     * <p>When the node declares a correlation key, its open wait record is written in the same transaction, after
     * the instance reaches {@code WAITING}.
     *
     * @param inst the current instance
     * @param wsn the node to process
     * @param rw the resolved runtime workflow (needed for timer-resolver callbacks)
     * @param tx the active transaction
     * @return a {@link Future} that completes after the WAITING state is persisted
     */
    private Future<Void> handleWaitSignal(WorkflowInstance inst, WaitSignalNode wsn, RuntimeWorkflow rw, SqlClient tx) {
        if (wsn.timeout() != null) {
            return handleWaitSignalWithTimeout(inst, wsn, rw, null, tx);
        }
        // No timeout — simple SIGNAL wait.
        long prevVersion = inst.version();
        WorkflowInstance waiting = inst.withVersion(prevVersion + 1)
                .withStatus(WorkflowStatus.WAITING)
                .withCurrentStepId(wsn.stepId())
                .withWait(WaitType.SIGNAL, wsn.signalName())
                .withError(null, null)
                .withUpdatedAt(clock.instant());

        return instances.updateOptimistic(waiting, prevVersion, tx).compose(rowCount -> {
            if (rowCount == 0) {
                return Future.failedFuture(
                        new WorkflowConflictException("Optimistic concurrency conflict for instance '"
                                + inst.id().value() + "' at WaitSignalNode '" + wsn.stepId() + "'"));
            }
            return signalWaits
                    .open(inst, wsn, rw, tx)
                    .compose(opened -> decisions.record(inst, waiting, wsn.stepId(), "wait-signal", tx));
        });
    }

    /**
     * Handles a {@link WaitSignalNode} that has a {@link WaitSignalNode.TimeoutBranch}: records a
     * {@code TIMEOUT} timer command, then transitions the instance to
     * {@code WAITING} with {@code wait_type=SIGNAL}, {@code wait_key=signalName}, and
     * {@code wait_aux_id=timerId}.
     *
     * @param inst the current instance
     * @param wsn the node to process; must have a non-null {@code timeout()} branch
     * @param rw the resolved runtime workflow
     * @param replyExpiresAt the admitted expiry of a bounded service reply wait, at which the timer fires exactly;
     *     {@code null} for an ordinary timed wait
     * @param tx the active transaction
     * @return a {@link Future} that completes after the WAITING state is persisted
     */
    private Future<Void> handleWaitSignalWithTimeout(
            WorkflowInstance inst,
            WaitSignalNode wsn,
            RuntimeWorkflow rw,
            @Nullable Instant replyExpiresAt,
            SqlClient tx) {
        TimerCommandSpec timer = new TimerCommandSpec(
                inst.id(),
                TimerPurpose.SIGNAL_TIMEOUT,
                wsn.stepId(),
                null,
                null,
                null,
                null,
                replyExpiresAt == null
                        ? TimerFireTimes.of(wsn.timeout().timeout(), () -> timerPvd.get()
                                .resolveFireAt(wsn.timeout().timeout(), inst, rw))
                        : new FireTime.At(replyExpiresAt),
                wsn.acceptedSignalNames());

        Future<RecordedTimer> timerRecorded = replyExpiresAt == null
                ? commands.recordTimer(timer, tx)
                : commands.recordReplyTimer(timer, replyExpiresAt, tx);
        return timerRecorded.compose(recorded -> {
            UUID timerId = recorded.timerId();
            return history.nextSequence(inst.id(), tx)
                    .compose(seq -> {
                        String histPayload = Json.encode(new TimerScheduledHistoryPayload(
                                wsn.stepId(), timerId, recorded.fireAt(), TimerPurpose.SIGNAL_TIMEOUT));
                        return history.append(
                                new WorkflowHistoryEntry(
                                        inst.id(),
                                        seq,
                                        WorkflowEntryType.TIMER_SCHEDULED,
                                        histPayload,
                                        clock.instant()),
                                tx);
                    })
                    .compose(v -> {
                        long prevVersion = inst.version();
                        WorkflowInstance waiting = inst.withVersion(prevVersion + 1)
                                .withStatus(WorkflowStatus.WAITING)
                                .withCurrentStepId(wsn.stepId())
                                .withWait(WaitType.SIGNAL, wsn.signalName(), timerId)
                                .withError(null, null)
                                .withUpdatedAt(clock.instant());

                        return instances
                                .updateOptimistic(waiting, prevVersion, tx)
                                .compose(rowCount -> {
                                    if (rowCount == 0) {
                                        return Future.failedFuture(new WorkflowConflictException(
                                                "Optimistic concurrency conflict for instance '"
                                                        + inst.id().value()
                                                        + "' at WaitSignalNode '"
                                                        + wsn.stepId() + "' (timeout branch)"));
                                    }
                                    return signalWaits
                                            .open(inst, wsn, rw, tx)
                                            .compose(opened ->
                                                    decisions.record(inst, waiting, wsn.stepId(), "wait-signal", tx));
                                });
                    });
        });
    }

    /**
     * Handles a {@link DecisionNode}: resolves the next step via the registered callback and
     * continues the state machine.
     *
     * @param inst the current instance
     * @param dn the node to process
     * @param rw the resolved runtime workflow
     * @param tx the active transaction
     * @return a {@link Future} that continues the state machine after the decision is resolved
     */
    private Future<Void> handleDecision(WorkflowInstance inst, DecisionNode dn, RuntimeWorkflow rw, SqlClient tx) {
        Object stateObj = Json.decodeValue(Buffer.buffer(inst.stateJson()), rw.stateType());
        String nextStepId;
        try {
            @SuppressWarnings("unchecked")
            var resolver = (java.util.function.Function<Object, String>) (java.util.function.Function<?, ?>)
                    rw.callbacks().decisionResolver(dn.nextStepResolverCallbackId());
            nextStepId = resolver.apply(stateObj);
        } catch (Exception e) {
            return Future.failedFuture(new WorkflowDefinitionException(
                    "decisionResolver threw for step '" + dn.stepId() + "': " + e.getMessage()));
        }

        long prevVersion = inst.version();
        WorkflowInstance advanced = inst.withVersion(prevVersion + 1)
                .withCurrentStepId(nextStepId)
                .withWait(null, null)
                .withError(null, null)
                .withUpdatedAt(clock.instant());

        return instances.updateOptimistic(advanced, prevVersion, tx).compose(rowCount -> {
            if (rowCount == 0) {
                return Future.failedFuture(
                        new WorkflowConflictException("Optimistic concurrency conflict for instance '"
                                + inst.id().value() + "' at DecisionNode '" + dn.stepId() + "'"));
            }
            return decisions
                    .record(inst, advanced, dn.stepId(), nextStepId, tx)
                    .compose(logged -> driveTransitionsStep(advanced, rw, tx));
        });
    }

    /**
     * Handles a {@link CompleteNode}: transitions the instance to {@code COMPLETED} (terminal).
     *
     * <p>When the pinned plan declares an output, the mapper runs first, before any write, and its encoded value is
     * stored with {@code COMPLETED} in the same optimistic update and carried by the {@code WORKFLOW_COMPLETED} event.
     * A mapper that throws, returns {@code null} or produces a value over the recording bounds fails the segment with a
     * {@link WorkflowDefinitionException}, a deterministic failure the driving command settles as it does any
     * throwing callback.
     *
     * @param inst the current instance
     * @param cn the node to process
     * @param rw the resolved runtime workflow
     * @param tx the active transaction
     * @return a {@link Future} that completes after the COMPLETED state is persisted
     */
    private Future<Void> handleComplete(WorkflowInstance inst, CompleteNode cn, RuntimeWorkflow rw, SqlClient tx) {
        String outputJson = null;
        String outputTypeName = rw.plan().outputTypeName();
        Map<String, Object> eventAttributes = Map.of();
        if (outputTypeName != null) {
            try {
                outputJson = computeOutput(recordValidator, inst, cn, rw);
            } catch (WorkflowDefinitionException e) {
                return Future.failedFuture(e);
            }
            eventAttributes = Map.of("output", Json.decodeValue(Buffer.buffer(outputJson), Object.class));
        }
        Map<String, Object> completedAttributes = eventAttributes;
        long prevVersion = inst.version();
        WorkflowInstance completed = inst.withVersion(prevVersion + 1)
                .withStatus(WorkflowStatus.COMPLETED)
                .withCurrentStepId(cn.stepId())
                .withWait(null, null)
                .withError(null, null)
                .withOutput(outputJson, outputJson == null ? null : outputTypeName)
                .withUpdatedAt(clock.instant());

        return instances
                .updateOptimistic(completed, prevVersion, tx)
                .compose(rowCount -> WorkflowPayloads.requireRowUpdated(
                        rowCount, "instance '" + inst.id().value() + "' at CompleteNode '" + cn.stepId() + "'"))
                // The instance ends: no wait record outlives it, the records of branches left open included.
                .compose(v -> signalWaits.closeAll(inst.id(), tx))
                .compose(v -> decisions.record(inst, completed, cn.stepId(), "completed", tx))
                .compose(v -> history.nextSequence(inst.id(), tx))
                .compose(seq -> {
                    String histPayload = Json.encode(new CompletedHistoryPayload(cn.stepId()));
                    return history.append(
                                    new WorkflowHistoryEntry(
                                            inst.id(), seq, WorkflowEntryType.COMPLETED, histPayload, clock.instant()),
                                    tx)
                            .compose(v2 -> eventEmitter.emitEvent(
                                    inst,
                                    WorkflowEventType.WORKFLOW_COMPLETED,
                                    seq,
                                    null,
                                    null,
                                    completedAttributes,
                                    tx));
                });
    }

    /**
     * Runs the plan's output mapper over the final state and encodes the result with the codec the engine uses for
     * state, within the recording bounds.
     *
     * <p>Every failure message names the definition, its version and the step, plus the bound that was crossed and its
     * limit; none carries the value or the text of the cause.
     *
     * @return the encoded output; never {@code null}
     * @throws WorkflowDefinitionException if the state cannot be decoded, the mapper throws or returns {@code null},
     *     or the encoded value crosses a bound
     */
    static String computeOutput(
            RecordTimePayloadValidator recordValidator, WorkflowInstance inst, CompleteNode cn, RuntimeWorkflow rw) {
        String where = "definition '" + inst.definitionId() + "' v" + inst.definitionVersion() + " at step '"
                + cn.stepId() + "'";
        Object output;
        try {
            Object stateObj = Json.decodeValue(Buffer.buffer(inst.stateJson()), rw.stateType());
            output = rw.callbacks()
                    .<Object>outputMapper(rw.plan().outputMapperCallbackId())
                    .apply(stateObj);
        } catch (Exception e) {
            throw new WorkflowDefinitionException(
                    "output mapper failed with " + e.getClass().getName() + " for " + where);
        }
        if (output == null) {
            throw new WorkflowDefinitionException("output mapper returned null for " + where);
        }
        try {
            recordValidator.validate(output);
        } catch (WorkflowInvalidPayloadException e) {
            throw new WorkflowDefinitionException("output of " + where + " is refused: " + e.getMessage());
        }
        String json = Json.encode(output);
        if ("null".equals(json)) {
            throw new WorkflowDefinitionException("output mapper returned null for " + where);
        }
        return json;
    }

    /**
     * Handles a {@link FailNode}: transitions the instance to {@code FAILED}, appends history, then
     * initiates compensation.
     *
     * @param inst the current instance
     * @param fn the node to process
     * @param rw the resolved runtime workflow
     * @param tx the active transaction
     * @return a {@link Future} that completes after the FAILED state and compensation are persisted
     */
    private Future<Void> handleFail(WorkflowInstance inst, FailNode fn, RuntimeWorkflow rw, SqlClient tx) {
        Object stateObj = Json.decodeValue(Buffer.buffer(inst.stateJson()), rw.stateType());
        String errorMessage;
        try {
            @SuppressWarnings("unchecked")
            var factory = (java.util.function.Function<Object, String>) (java.util.function.Function<?, ?>)
                    rw.callbacks().failMessageFactory(fn.messageFactoryCallbackId());
            errorMessage = factory.apply(stateObj);
        } catch (Exception e) {
            errorMessage = "failMessageFactory threw " + e.getClass().getName();
        }

        long prevVersion = inst.version();
        String finalErrorMessage = errorMessage;
        WorkflowInstance failed = inst.withVersion(prevVersion + 1)
                .withStatus(WorkflowStatus.FAILED)
                .withCurrentStepId(fn.stepId())
                .withWait(null, null)
                .withError(fn.errorType(), errorMessage)
                .withUpdatedAt(clock.instant());

        return instances
                .updateOptimistic(failed, prevVersion, tx)
                .compose(rowCount -> WorkflowPayloads.requireRowUpdated(
                        rowCount, "instance '" + inst.id().value() + "' at FailNode '" + fn.stepId() + "'"))
                .compose(v -> decisions.record(inst, failed, fn.stepId(), "failed", tx))
                .compose(v -> history.nextSequence(inst.id(), tx))
                .compose(seq -> {
                    String histPayload = Json.encode(new FailedHistoryPayload(
                            fn.stepId(),
                            fn.errorType(),
                            decisions.redactReason(
                                    new DefinitionKey(
                                            inst.definitionScopeKey(), inst.definitionId(), inst.definitionVersion()),
                                    finalErrorMessage,
                                    null,
                                    inst.stateJson(),
                                    tx)));
                    return history.append(
                                    new WorkflowHistoryEntry(
                                            inst.id(), seq, WorkflowEntryType.FAILED, histPayload, clock.instant()),
                                    tx)
                            .compose(v2 -> eventEmitter.emitEvent(
                                    inst,
                                    WorkflowEventType.WORKFLOW_FAILED,
                                    seq,
                                    null,
                                    null,
                                    WorkflowEventEmitter.attrs(
                                            "errorType", failed.errorType(), "errorMessage", failed.errorMessage()),
                                    tx));
                })
                .compose(v -> compensationService.compensate(failed, rw, tx));
    }

    // --- Timer node handler ---

    /**
     * Handles a {@link TimerNode}: records a {@code FIRE} timer command,
     * appends a {@code TIMER_SCHEDULED} history entry with {@link TimerPurpose#STANDALONE}, and
     * transitions the instance to {@code WAITING} with {@code wait_type=TIMER} and
     * {@code wait_key=timerId.toString()}.
     *
     * @param inst the current instance
     * @param tn the timer node to process
     * @param rw the resolved runtime workflow
     * @param tx the active transaction
     * @return a {@link Future} that completes after the WAITING state is persisted
     */
    private Future<Void> handleTimerNode(WorkflowInstance inst, TimerNode tn, RuntimeWorkflow rw, SqlClient tx) {
        TimerCommandSpec timer = new TimerCommandSpec(
                inst.id(),
                TimerPurpose.STANDALONE,
                tn.stepId(),
                null,
                null,
                null,
                null,
                TimerFireTimes.of(tn.spec(), () -> timerPvd.get().resolveFireAt(tn.spec(), inst, rw)),
                List.of());

        return commands.recordTimer(timer, tx).compose(recorded -> {
            UUID timerId = recorded.timerId();
            return history.nextSequence(inst.id(), tx)
                    .compose(seq -> {
                        String histPayload = Json.encode(new TimerScheduledHistoryPayload(
                                tn.stepId(), timerId, recorded.fireAt(), TimerPurpose.STANDALONE));
                        return history.append(
                                new WorkflowHistoryEntry(
                                        inst.id(),
                                        seq,
                                        WorkflowEntryType.TIMER_SCHEDULED,
                                        histPayload,
                                        clock.instant()),
                                tx);
                    })
                    .compose(v -> {
                        long prevVersion = inst.version();
                        WorkflowInstance waiting = inst.withVersion(prevVersion + 1)
                                .withStatus(WorkflowStatus.WAITING)
                                .withCurrentStepId(tn.stepId())
                                .withWait(WaitType.TIMER, timerId.toString())
                                .withError(null, null)
                                .withUpdatedAt(clock.instant());

                        return instances
                                .updateOptimistic(waiting, prevVersion, tx)
                                .compose(rowCount -> {
                                    if (rowCount == 0) {
                                        return Future.failedFuture(new WorkflowConflictException(
                                                "Optimistic concurrency conflict for instance '"
                                                        + inst.id().value()
                                                        + "' at TimerNode '"
                                                        + tn.stepId() + "'"));
                                    }
                                    return decisions.record(inst, waiting, tn.stepId(), "wait-timer", tx);
                                });
                    });
        });
    }

    // --- HumanTaskNode handler ---

    /**
     * Handles a {@link HumanTaskNode}: resolves the assignment spec, optionally schedules a
     * due-date timer, inserts the task row, transitions the instance to {@code WAITING} with
     * {@code wait_type=TASK}, and appends a {@code TASK_CREATED} history entry.
     *
     * @param inst the current instance
     * @param htn  the node to process
     * @param rw   the resolved runtime workflow
     * @param tx   the active transaction
     * @return a {@link Future} that completes after the WAITING state is persisted
     */
    private Future<Void> handleHumanTaskNode(
            WorkflowInstance inst, HumanTaskNode htn, RuntimeWorkflow rw, SqlClient tx) {
        // Resolve AssignmentSpec to a literal TaskAssignment.
        TaskAssignment assignment;
        try {
            assignment = taskPvd.get().resolveAssignment(htn.assignment(), inst, rw);
        } catch (Exception e) {
            return Future.failedFuture(e);
        }

        UUID taskId = UUID.randomUUID();
        List<TaskDecisionDescriptor> descriptors = taskPvd.get().decisionSnapshot(htn, rw);

        // Snapshot subject version for every task regardless of requireVersionStability (audit value).
        String subjectVersionAtCreation =
                (inst.subjectRef() == null) ? null : inst.subjectRef().version();

        // Per-task stability guard: fail early so the tx rolls back before any row mutations.
        if (htn.requireVersionStability() && subjectVersionAtCreation == null) {
            return Future.failedFuture(new WorkflowSubjectVersionUnavailableException("Workflow '" + inst.definitionId()
                    + "' reaches stability-required task '" + htn.stepId() + "' without a versioned subject ref"));
        }

        // Optionally record a due-date timer command.
        if (htn.dueDate() != null) {
            return handleHumanTaskNodeWithDueDate(
                    inst, htn, rw, tx, assignment, taskId, descriptors, subjectVersionAtCreation);
        }

        // No due-date — simple task wait.
        Instant now = clock.instant();
        TaskRecord record = TaskLifecycleService.buildTaskRecord(
                taskId, inst, htn, assignment, descriptors, null, null, subjectVersionAtCreation, now);

        return taskStore.insertOpen(record, tx).compose(v -> {
            long prevVersion = inst.version();
            WorkflowInstance waiting = inst.withVersion(prevVersion + 1)
                    .withStatus(WorkflowStatus.WAITING)
                    .withCurrentStepId(htn.stepId())
                    .withWait(WaitType.TASK, taskId.toString())
                    .withError(null, null)
                    .withUpdatedAt(now);
            return instances.updateOptimistic(waiting, prevVersion, tx).compose(rowCount -> {
                if (rowCount == 0) {
                    return Future.<Void>failedFuture(
                            new WorkflowConflictException("Optimistic concurrency conflict for instance '"
                                    + inst.id().value() + "' at HumanTaskNode '" + htn.stepId() + "'"));
                }
                return decisions
                        .record(inst, waiting, htn.stepId(), "wait-task", tx)
                        .compose(logged -> taskPvd.get()
                                .appendTaskCreatedHistory(inst, htn.stepId(), taskId, assignment, null, tx))
                        // Anchor initial reminders to the same `now` Instant captured at task-row
                        // construction (the row's created_at and updated_at also use this instant),
                        // so OneShotOffsets fire at exactly `created_at + offset` and the first
                        // recurring fire is at exactly `created_at + interval` — no drift from
                        // intermediate work between task insert and reminder scheduling.
                        .compose(v2 -> reminderScheduler.scheduleReminderTimers(inst, htn, taskId, now, tx));
            });
        });
    }

    /**
     * Variant of {@link #handleHumanTaskNode} that also records a {@code DUE} timer
     * command before inserting the task row.
     *
     * @param inst                     the current instance
     * @param htn                      the node with a non-null {@code dueDate()} triplet
     * @param rw                       the resolved runtime workflow
     * @param tx                       the active transaction
     * @param assignment               the resolved literal task assignment
     * @param taskId                   the new task UUID
     * @param descriptors              the decision descriptors to snapshot
     * @param subjectVersionAtCreation snapshot of the subject version at task creation, or
     *                                 {@code null} when the instance has no versioned subject ref
     * @return a {@link Future} that completes after the WAITING state is persisted
     */
    private Future<Void> handleHumanTaskNodeWithDueDate(
            WorkflowInstance inst,
            HumanTaskNode htn,
            RuntimeWorkflow rw,
            SqlClient tx,
            TaskAssignment assignment,
            UUID taskId,
            List<TaskDecisionDescriptor> descriptors,
            @Nullable String subjectVersionAtCreation) {
        TimerCommandSpec timer = new TimerCommandSpec(
                inst.id(),
                TimerPurpose.TASK_DUE,
                htn.stepId(),
                taskId,
                null,
                null,
                null,
                TimerFireTimes.of(htn.dueDate(), () -> timerPvd.get().resolveFireAt(htn.dueDate(), inst, rw)),
                List.of());

        return commands.recordTimer(timer, tx).compose(recorded -> {
            UUID dueDateTimerId = recorded.timerId();
            Instant fireAt = recorded.fireAt();
            Instant now = clock.instant();

            return history.nextSequence(inst.id(), tx)
                    .compose(seq -> {
                        String histPayload = Json.encode(new TimerScheduledHistoryPayload(
                                htn.stepId(), dueDateTimerId, fireAt, TimerPurpose.TASK_DUE));
                        return history.append(
                                new WorkflowHistoryEntry(
                                        inst.id(), seq, WorkflowEntryType.TIMER_SCHEDULED, histPayload, now),
                                tx);
                    })
                    .compose(v -> {
                        TaskRecord record = TaskLifecycleService.buildTaskRecord(
                                taskId,
                                inst,
                                htn,
                                assignment,
                                descriptors,
                                fireAt,
                                dueDateTimerId,
                                subjectVersionAtCreation,
                                now);
                        return taskStore.insertOpen(record, tx);
                    })
                    .compose(v -> {
                        long prevVersion = inst.version();
                        WorkflowInstance waiting = inst.withVersion(prevVersion + 1)
                                .withStatus(WorkflowStatus.WAITING)
                                .withCurrentStepId(htn.stepId())
                                .withWait(WaitType.TASK, taskId.toString(), dueDateTimerId)
                                .withError(null, null)
                                .withUpdatedAt(now);
                        return instances
                                .updateOptimistic(waiting, prevVersion, tx)
                                .compose(rowCount -> {
                                    if (rowCount == 0) {
                                        return Future.<Void>failedFuture(new WorkflowConflictException(
                                                "Optimistic concurrency conflict for instance '"
                                                        + inst.id().value()
                                                        + "' at HumanTaskNode '"
                                                        + htn.stepId() + "' (due-date branch)"));
                                    }
                                    return decisions
                                            .record(inst, waiting, htn.stepId(), "wait-task", tx)
                                            .compose(logged -> taskPvd.get()
                                                    .appendTaskCreatedHistory(
                                                            inst, htn.stepId(), taskId, assignment, fireAt, tx))
                                            // Anchor initial reminders to the same `now` Instant captured at task-row
                                            // construction time (used as both created_at and updated_at on the task
                                            // row).
                                            .compose(v2 -> reminderScheduler.scheduleReminderTimers(
                                                    inst, htn, taskId, now, tx));
                                });
                    });
        });
    }
}
