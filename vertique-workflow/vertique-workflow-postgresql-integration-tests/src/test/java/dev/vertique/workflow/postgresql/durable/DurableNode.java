// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.ElementsIntoSet;
import dagger.multibindings.IntoSet;
import dev.vertique.application.VertiqueApplicationBootstrap;
import dev.vertique.application.VertiqueApplicationComponent;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.application.VertiqueRuntime;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.context.ContextRuntimeModule;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.VertxModule;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.core.lifecycle.CoreLifecycleStepsModule;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.deploy.DeployerModule;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.OutboxService;
import dev.vertique.inboxoutbox.postgresql.PgInboxOutboxRepository;
import dev.vertique.inboxoutbox.postgresql.TransactionalMessagingPostgresqlModule;
import dev.vertique.inboxoutbox.services.TransactionalMessagingServiceModule;
import dev.vertique.job.JobContext;
import dev.vertique.job.JobCoordinator;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobNodeId;
import dev.vertique.job.cron.CronExpression;
import dev.vertique.job.cron.CronJob;
import dev.vertique.job.cron.CronJobDefinition;
import dev.vertique.job.cron.CronScheduler;
import dev.vertique.job.cron.CronTargetReference;
import dev.vertique.job.cron.ExecutionMode;
import dev.vertique.job.cron.MisfirePolicy;
import dev.vertique.job.cron.OverlapPolicy;
import dev.vertique.job.cron.admin.ManagedCronJob;
import dev.vertique.job.cron.dagger.CronPersistenceModule;
import dev.vertique.job.delayed.DelayedJob;
import dev.vertique.job.delayed.DelayedJobClient;
import dev.vertique.job.delayed.DelayedJobContract;
import dev.vertique.job.delayed.DelayedJobExecutor;
import dev.vertique.job.delayed.DelayedJobPoller;
import dev.vertique.job.delayed.DelayedJobService;
import dev.vertique.job.delayed.config.DelayedJobQueueConfig;
import dev.vertique.job.delayed.dagger.DelayedJobModule;
import dev.vertique.job.delayed.dagger.DelayedJobs;
import dev.vertique.job.postgresql.JobPostgresqlModule;
import dev.vertique.logging.LoggingContextModule;
import dev.vertique.services.DispatchModule;
import dev.vertique.services.ServiceContract;
import dev.vertique.services.ServiceContractContributor;
import dev.vertique.services.ServiceContractEntries;
import dev.vertique.services.ServiceContractRegistry;
import dev.vertique.services.ServiceOperation;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import dev.vertique.workflow.definition.callbacks.NamedStartStateMapper;
import dev.vertique.workflow.definition.callbacks.NamedStateReducer;
import dev.vertique.workflow.definition.callbacks.StartStateMapperContributor;
import dev.vertique.workflow.definition.callbacks.StateReducerContributor;
import dev.vertique.workflow.definition.di.WorkflowDefinitionModule;
import dev.vertique.workflow.definition.it.fixture.InventoryReservedDoc;
import dev.vertique.workflow.definition.it.fixture.OrderDocState;
import dev.vertique.workflow.definition.it.fixture.PlaceOrderDoc;
import dev.vertique.workflow.definition.parser.DocumentFormat;
import dev.vertique.workflow.definition.service.WorkflowDefinitionService;
import dev.vertique.workflow.definition.source.SourceMetadata;
import dev.vertique.workflow.di.WorkflowDefinitionsConfigModule;
import dev.vertique.workflow.di.WorkflowExecutorConfigModule;
import dev.vertique.workflow.di.WorkflowRecordingConfigModule;
import dev.vertique.workflow.ops.StartCommand;
import dev.vertique.workflow.ops.TransactionalWorkflowOperations;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.ops.WorkflowOperations;
import dev.vertique.workflow.plan.DefaultRaceSafetyTargetRegistry;
import dev.vertique.workflow.plan.WorkflowPlanValidator;
import dev.vertique.workflow.postgresql.engine.BillingProbe;
import dev.vertique.workflow.postgresql.engine.BillingService;
import dev.vertique.workflow.postgresql.engine.WorkflowPostgresqlModule;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.schema.WorkflowSchemaModule;
import dev.vertique.workflow.types.WorkflowTypeCatalog;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry;
import dev.vertique.workflow.types.WorkflowTypeCatalogEntry.Kind;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.mockito.Mockito;

/** Child-JVM application used by {@link DelayedDeploymentIT} to exercise real delayed-job wiring. */
public final class DurableNode {

    static final String HANDLER = "durable-receipt";
    private static volatile JsonObject databaseBootstrap;
    private static BufferedReader processInput;

    private DurableNode() {}

    /** Payload delivered by the real poller and service dispatch path. */
    public record Receipt(String receiptId) {}

    @DelayedJobContract(name = HANDLER)
    interface ReceiptClient extends DelayedJobClient<Receipt> {}

    static final class ReceiptExecutor implements DelayedJobExecutor<Receipt, ReceiptClient> {
        private final Map<String, String> modes = new ConcurrentHashMap<>();
        private final Map<String, Promise<Void>> held = new ConcurrentHashMap<>();
        private final Map<String, Integer> deliveries = new ConcurrentHashMap<>();

        @Override
        public Future<Void> execute(Receipt payload, JobContext context) {
            String receiptId = payload.receiptId();
            int delivery = deliveries.merge(receiptId, 1, Integer::sum);
            String mode = modes.getOrDefault(receiptId, "success");
            boolean failAfterHold = mode.equals("fail-first-hold-second") && delivery > 1;
            emit("JOB_STARTED|" + receiptId + "|" + context.attemptNumber() + "|" + context.scopeKey() + "|"
                    + Instant.now() + "|" + delivery + "|" + mode);
            if (mode.equals("hold") || failAfterHold) {
                Promise<Void> pending = Promise.promise();
                held.put(receiptId, pending);
                emit("JOB_HELD_READY|" + receiptId + "|" + context.attemptNumber() + "|" + delivery + "|"
                        + Instant.now());
                if (failAfterHold) {
                    return pending.future()
                            .compose(ignored -> Future.<Void>failedFuture(
                                    new IllegalStateException("durable delayed delivery failure")))
                            .onFailure(failure -> emit(
                                    "JOB_FAILED|" + receiptId + "|" + context.attemptNumber() + "|" + Instant.now()));
                }
                return pending.future().onSuccess(ignored -> emit("RECEIVED|" + receiptId));
            }
            if (mode.equals("fail") || mode.equals("fail-first-hold-second")) {
                emit("JOB_FAILED|" + receiptId + "|" + context.attemptNumber() + "|" + Instant.now());
                return Future.failedFuture(new IllegalStateException("durable delayed delivery failure"));
            }
            emit("RECEIVED|" + receiptId);
            return Future.succeededFuture();
        }

        void configure(JsonObject configuredModes) {
            if (configuredModes != null) {
                configuredModes.forEach(entry -> modes.put(entry.getKey(), String.valueOf(entry.getValue())));
            }
        }

        boolean release(String receiptId) {
            Promise<Void> pending = held.remove(receiptId);
            if (pending == null) {
                return false;
            }
            pending.complete();
            return true;
        }
    }

    @Module
    abstract static class ExecutorModule {
        @Provides
        @Singleton
        static ReceiptExecutor receiptExecutor() {
            return new ReceiptExecutor();
        }

        @Provides
        @IntoSet
        @DelayedJobs
        static Object receiptExecutorEntry(ReceiptExecutor executor) {
            return executor;
        }
    }

    /** Supplies a real PostgreSQL pool and mapper to the child application's Dagger graph. */
    @Module
    static final class Infrastructure {
        private final Pool pool;

        Infrastructure(Pool pool) {
            this.pool = pool;
        }

        @Provides
        @Singleton
        Pool pool() {
            return pool;
        }

        @Provides
        @Singleton
        PgDbExceptionMapper pgDbExceptionMapper() {
            return new PgDbExceptionMapper();
        }
    }

    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                ConfigParsingModule.class,
                CoreLifecycleStepsModule.class,
                DispatchModule.class,
                DelayedJobModule.class,
                ExecutorModule.class,
                Infrastructure.class
            })
    interface Application extends VertiqueApplicationComponent {
        DelayedJobService delayedJobService();

        Pool pool();

        ReceiptExecutor receiptExecutor();

        Set<VerticleDeployment> deployments();

        @JobNodeId
        String jobNodeId();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(Infrastructure module);

            Application build();
        }
    }

    /** Supplies the real pool, driver options, and mapper to the combined child graph. */
    @Module
    static final class RelayInfrastructure {
        private final Pool pool;
        private final PgConnectOptions connectOptions;

        RelayInfrastructure(Pool pool, PgConnectOptions connectOptions) {
            this.pool = pool;
            this.connectOptions = connectOptions;
        }

        @Provides
        @Singleton
        Pool pool() {
            return pool;
        }

        @Provides
        @Singleton
        PgConnectOptions connectOptions() {
            return connectOptions;
        }

        @Provides
        @Singleton
        PgDbExceptionMapper pgDbExceptionMapper() {
            return new PgDbExceptionMapper();
        }
    }

    /** Registers the local service destination supported by this child. */
    @Module
    static final class RelayDestinationModule {
        private final String destination;

        RelayDestinationModule(String destination) {
            this.destination = destination;
        }

        @Provides
        @Singleton
        ControlledBillingService controlledBillingService(BillingProbe probe) {
            return new ControlledBillingService(probe);
        }

        @Provides
        @IntoSet
        @Singleton
        ServiceContractContributor destinationContributor(ControlledBillingService service) {
            return new RelayServiceContributor(destination, service);
        }
    }

    /** A local service decorator whose outcomes are controlled by the parent test process. */
    static final class ControlledBillingService implements BillingService {
        private final BillingProbe delegate;
        private final Map<String, String> modes = new ConcurrentHashMap<>();
        private final Map<String, Promise<Void>> held = new ConcurrentHashMap<>();
        private final Map<String, Integer> deliveries = new ConcurrentHashMap<>();

        ControlledBillingService(BillingProbe delegate) {
            this.delegate = delegate;
        }

        @Override
        public Future<Void> charge(BillingService.ChargeRequest request) {
            String id = request.ref();
            int delivery = deliveries.merge(id, 1, Integer::sum);
            String mode = modes.getOrDefault(id, "success");
            boolean failAfterHold = mode.equals("fail-first-hold-second");
            emit("BILLING_STARTED|" + id + "|" + delivery + "|" + mode + "|" + Instant.now());
            if (mode.equals("hold") || failAfterHold) {
                Promise<Void> pending = Promise.promise();
                held.put(id, pending);
                emit((failAfterHold
                                ? (delivery == 1 ? "BILLING_FAIL_READY|" : "BILLING_HELD_READY|")
                                : "BILLING_HELD_READY|")
                        + id + "|" + delivery + "|" + Instant.now());
                if (failAfterHold) {
                    return pending.future()
                            .compose(ignored -> Future.<Void>failedFuture(
                                    new IllegalStateException("durable relay delivery failure")))
                            .onFailure(failure -> emit("BILLING_FAILED|" + id + "|" + delivery + "|" + Instant.now()));
                }
                return pending.future()
                        .compose(ignored -> delegate.charge(request))
                        .onSuccess(ignored -> emit("BILLING_SUCCEEDED|" + id + "|" + Instant.now()));
            }
            if (mode.equals("fail") || mode.equals("fail-first-hold-second")) {
                emit("BILLING_FAILED|" + id + "|" + delivery + "|" + Instant.now());
                return Future.failedFuture(new IllegalStateException("durable relay delivery failure"));
            }
            return delegate.charge(request).onSuccess(ignored -> emit("BILLING_SUCCEEDED|" + id + "|" + Instant.now()));
        }

        void configure(JsonObject configuredModes) {
            if (configuredModes != null) {
                configuredModes.forEach(entry -> modes.put(entry.getKey(), String.valueOf(entry.getValue())));
            }
        }

        boolean release(String id) {
            Promise<Void> pending = held.remove(id);
            if (pending == null) {
                return false;
            }
            pending.complete();
            return true;
        }
    }

    /** Forwards real Vert.x timers and can hold their first callback until every child is ready. */
    private static final class CronTimerSpy {
        private final Vertx delegate;
        private final boolean holdUntilReleased;
        private final AtomicReference<CronScheduler> scheduler = new AtomicReference<>();
        private final Set<Long> observedTimerIds = ConcurrentHashMap.newKeySet();
        private final List<HeldTimer> heldTimers = new ArrayList<>();
        private final AtomicReference<Boolean> released;
        private final AtomicReference<Long> releasedAtMs = new AtomicReference<>(0L);
        private final Vertx forwardingVertx;

        private CronTimerSpy(Vertx delegate, boolean holdUntilReleased) {
            this.delegate = delegate;
            this.holdUntilReleased = holdUntilReleased;
            this.released = new AtomicReference<>(!holdUntilReleased);
            this.forwardingVertx = Mockito.spy(delegate);
            Mockito.doAnswer(invocation -> {
                        if (!isCronTickRegistration()) {
                            return invocation.callRealMethod();
                        }
                        long delayMs = invocation.getArgument(0);
                        @SuppressWarnings("unchecked")
                        io.vertx.core.Handler<Long> callback = invocation.getArgument(1);
                        Context owner = delegate.getOrCreateContext();
                        io.vertx.core.Handler<Long> observed = id -> {
                            long timerFiredAtMs = System.currentTimeMillis();
                            if (holdUntilReleased && !released.get()) {
                                synchronized (heldTimers) {
                                    heldTimers.add(new HeldTimer(id, callback, owner, timerFiredAtMs));
                                }
                                emit("CRON_TIMER_HELD|" + id + "|" + timerFiredAtMs);
                            } else {
                                fire(id, callback, timerFiredAtMs);
                            }
                        };
                        long timerId = delegate.setTimer(delayMs, observed);
                        observedTimerIds.add(timerId);
                        emit("CRON_TIMER_SET|" + timerId + "|" + delayMs);
                        return timerId;
                    })
                    .when(forwardingVertx)
                    .setTimer(Mockito.anyLong(), Mockito.any());
            Mockito.doAnswer(invocation -> {
                        long timerId = invocation.getArgument(0);
                        boolean cancelled = (boolean) invocation.callRealMethod();
                        if (observedTimerIds.contains(timerId)) {
                            emit("CRON_TIMER_CANCELLED|" + timerId + "|" + cancelled);
                        }
                        return cancelled;
                    })
                    .when(forwardingVertx)
                    .cancelTimer(Mockito.anyLong());
        }

        private Vertx forwardingVertx() {
            return forwardingVertx;
        }

        private void scheduler(CronScheduler value) {
            scheduler.set(value);
        }

        private int releaseHeld() {
            releasedAtMs.set(System.currentTimeMillis());
            released.set(true);
            List<HeldTimer> releasing;
            synchronized (heldTimers) {
                releasing = List.copyOf(heldTimers);
                heldTimers.clear();
            }
            releasing.forEach(timer ->
                    timer.context().runOnContext(ignored -> fire(timer.id(), timer.handler(), timer.firedAtMs())));
            return releasing.size();
        }

        private long releasedAtMs() {
            return releasedAtMs.get();
        }

        private static boolean isCronTickRegistration() {
            return StackWalker.getInstance()
                    .walk(frames ->
                            frames.anyMatch(frame -> frame.getClassName().equals(CronScheduler.class.getName())
                                    && frame.getMethodName().equals("scheduleNext")));
        }

        private void fire(Long id, io.vertx.core.Handler<Long> callback, long timerFiredAtMs) {
            emit("CRON_TIMER_FIRED|" + id + "|" + timerFiredAtMs + "|" + activeTimerSnapshot(scheduler.get()));
            callback.handle(id);
            emit("CRON_TIMER_RETURNED|" + id + "|" + System.currentTimeMillis() + "|"
                    + activeTimerSnapshot(scheduler.get()));
        }

        private record HeldTimer(Long id, io.vertx.core.Handler<Long> handler, Context context, long firedAtMs) {}
    }

    private static String registeredJobSnapshot(CronScheduler scheduler) {
        if (scheduler == null) {
            return "";
        }
        try {
            Field registeredJobs = CronScheduler.class.getDeclaredField("jobs");
            registeredJobs.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<CronJobDefinition> jobs = (List<CronJobDefinition>) registeredJobs.get(scheduler);
            return jobs.stream()
                    .sorted(Comparator.comparing(CronJobDefinition::id))
                    .map(job -> String.join(
                            "~",
                            job.id(),
                            job.cronExpression().expression(),
                            job.mode().name(),
                            job.timezone().getId(),
                            job.overlapPolicy().name(),
                            job.misfirePolicy().name()))
                    .collect(Collectors.joining(";"));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not inspect registered cron definitions", failure);
        }
    }

    private static String activeTimerSnapshot(CronScheduler scheduler) {
        if (scheduler == null) {
            return "";
        }
        try {
            Field activeTimers = CronScheduler.class.getDeclaredField("activeTimers");
            activeTimers.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, Long> timers = (Map<String, Long>) activeTimers.get(scheduler);
            return new TreeMap<>(timers)
                    .entrySet().stream()
                            .map(entry -> entry.getKey() + "=" + entry.getValue())
                            .collect(Collectors.joining(","));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not inspect active cron timer identities", failure);
        }
    }

    /** A real Dagger graph with delayed jobs, persistent cron, and transactional service messaging. */
    interface RelayGraph extends VertiqueApplicationComponent {
        DelayedJobService delayedJobService();

        OutboxService outboxService();

        OutboxRelayConfig relayConfig();

        BillingProbe billingProbe();

        ControlledBillingService controlledBillingService();

        OutboxRepository outboxRepository();

        PgInboxOutboxRepository pgInboxOutboxRepository();

        ReceiptExecutor receiptExecutor();

        CronScheduler cronScheduler();

        JobCoordinator jobCoordinator();

        CronTickProbe cronTickProbe();

        Pool pool();

        Set<VerticleDeployment> deployments();

        @JobNodeId
        String jobNodeId();
    }

    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                ConfigParsingModule.class,
                DeployerModule.class,
                CoreLifecycleStepsModule.class,
                DispatchModule.class,
                DelayedJobModule.class,
                ExecutorModule.class,
                TransactionalMessagingPostgresqlModule.class,
                TransactionalMessagingServiceModule.class,
                CronPersistenceModule.class,
                JobPostgresqlModule.class,
                RelayInfrastructure.class,
                RelayDestinationModule.class,
                CronFixtureModule.class,
                dev.vertique.job.cron.dagger.CronAdministrationModule.class
            })
    interface RelayApplication extends RelayGraph {
        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder relayInfrastructure(RelayInfrastructure module);

            Builder relayDestinationModule(RelayDestinationModule module);

            RelayApplication build();
        }
    }

    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                ConfigParsingModule.class,
                DeployerModule.class,
                CoreLifecycleStepsModule.class,
                DispatchModule.class,
                DelayedJobModule.class,
                ExecutorModule.class,
                TransactionalMessagingPostgresqlModule.class,
                TransactionalMessagingServiceModule.class,
                CronPersistenceModule.class,
                JobPostgresqlModule.class,
                RelayInfrastructure.class,
                RelayDestinationModule.class,
                CronFixtureModule.class,
                dev.vertique.job.cron.dagger.CronAdministrationModule.class
            })
    interface BApplication extends RelayGraph {
        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder relayInfrastructure(RelayInfrastructure module);

            Builder relayDestinationModule(RelayDestinationModule module);

            BApplication build();
        }
    }

    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                ConfigParsingModule.class,
                DeployerModule.class,
                CoreLifecycleStepsModule.class,
                DispatchModule.class,
                DelayedJobModule.class,
                ExecutorModule.class,
                TransactionalMessagingPostgresqlModule.class,
                TransactionalMessagingServiceModule.class,
                CronPersistenceModule.class,
                JobPostgresqlModule.class,
                FullInfrastructure.class,
                RelayDestinationModule.class,
                CronFixtureModule.class,
                dev.vertique.job.cron.dagger.CronAdministrationModule.class,
                WorkflowDefinitionsConfigModule.class,
                WorkflowExecutorConfigModule.class,
                WorkflowRecordingConfigModule.class,
                WorkflowPostgresqlModule.class,
                WorkflowDefinitionModule.class,
                ContextRuntimeModule.class,
                LoggingContextModule.class,
                WorkflowDefinitionFixtureModule.class,
                WorkflowSchemaModule.class,
                dev.vertique.workflow.postgresql.registry.ManagedDefinitionDatabase.SchemaBindings.class,
                WorkflowTypeCatalogFixtureModule.class
            })
    interface FullApplication extends RelayGraph {
        WorkflowOperations workflowOperations();

        TransactionalWorkflowOperations<SqlClient> transactionalWorkflowOperations();

        WorkflowDefinitionService workflowDefinitionService();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder fullInfrastructure(FullInfrastructure module);

            Builder relayDestinationModule(RelayDestinationModule module);

            FullApplication build();
        }
    }

    @Module
    static final class WorkflowDefinitionFixtureModule {
        @Provides
        @IntoSet
        static StartStateMapperContributor startStateMapper() {
            return builder -> builder.register(new NamedStartStateMapper<>(
                    "doc.order.fromPlaceOrder", PlaceOrderDoc.class, OrderDocState.class, OrderDocState::fromPayload));
        }

        @Provides
        @IntoSet
        @SuppressWarnings({"rawtypes", "unchecked"})
        static StateReducerContributor stateReducers() {
            return builder -> builder.register(new NamedStateReducer<>(
                    "doc.order.applyInventoryReserved",
                    OrderDocState.class,
                    (state, signal) -> OrderDocState.applyInventoryReserved(
                            (OrderDocState) state,
                            signal instanceof InventoryReservedDoc reserved
                                    ? reserved
                                    : io.vertx.core.json.Json.decodeValue(
                                            io.vertx.core.json.Json.encode(signal), InventoryReservedDoc.class))));
        }
    }

    @Module
    static final class WorkflowTypeCatalogFixtureModule {
        @Provides
        @IntoSet
        static WorkflowTypeCatalog workflowTypeCatalog() {
            List<WorkflowTypeCatalogEntry> entries = List.of(
                    new WorkflowTypeCatalogEntry(
                            Kind.CONTRACT,
                            dev.vertique.workflow.postgresql.registry.RecordingOnlyNodeIT.DocumentContract.class
                                    .getName(),
                            dev.vertique.workflow.postgresql.registry.RecordingOnlyNodeIT.DocumentContract.class),
                    new WorkflowTypeCatalogEntry(Kind.TYPE, PlaceOrderDoc.class.getName(), PlaceOrderDoc.class),
                    new WorkflowTypeCatalogEntry(Kind.TYPE, OrderDocState.class.getName(), OrderDocState.class),
                    new WorkflowTypeCatalogEntry(
                            Kind.TYPE, InventoryReservedDoc.class.getName(), InventoryReservedDoc.class));
            return () -> entries;
        }
    }

    @Module
    static final class FullInfrastructure {
        private final Pool pool;
        private final PgConnectOptions connectOptions;

        FullInfrastructure(Pool pool, PgConnectOptions connectOptions) {
            this.pool = pool;
            this.connectOptions = connectOptions;
        }

        @Provides
        @Singleton
        Pool pool() {
            return pool;
        }

        @Provides
        @Singleton
        PgConnectOptions connectOptions() {
            return connectOptions;
        }

        @Provides
        @Singleton
        Clock clock() {
            return Clock.systemUTC();
        }

        @Provides
        @Singleton
        WorkflowPlanValidator planValidator() {
            return new WorkflowPlanValidator(new DefaultRaceSafetyTargetRegistry(Set.of()));
        }

        @Provides
        @Singleton
        PgDbExceptionMapper pgDbExceptionMapper() {
            return new PgDbExceptionMapper();
        }
    }

    @ServiceContract(value = "cron-tick-service", namespace = "durable")
    interface CronTickService {
        @ServiceOperation("pulse")
        Future<Void> pulse(JobDispatchContext context);

        @ServiceOperation("sweep")
        Future<Void> sweep(JobDispatchContext context);

        @ServiceOperation("configured")
        Future<Void> configured(JobDispatchContext context);

        @ServiceOperation("annotatedDisabled")
        Future<Void> annotatedDisabled(JobDispatchContext context);

        @ServiceOperation("configDisabled")
        Future<Void> configDisabled(JobDispatchContext context);

        @ServiceOperation("direct")
        Future<Void> direct(JobDispatchContext context);
    }

    /** Test-only cron targets expose the nominal fire instant and synchronous completion marker. */
    static final class CronTickProbe implements CronTickService {
        @Override
        @CronJob(id = "pulse", cron = "* * * * * *", mode = ExecutionMode.EVERY_INSTANCE)
        public Future<Void> pulse(JobDispatchContext context) {
            return complete("pulse", context);
        }

        @Override
        @CronJob(id = "sweep", cron = "* * * * * *", mode = ExecutionMode.SINGLE_INSTANCE)
        public Future<Void> sweep(JobDispatchContext context) {
            return complete("sweep", context);
        }

        @Override
        @CronJob(id = "annotated-disabled", cron = "* * * * * *", mode = ExecutionMode.EVERY_INSTANCE)
        public Future<Void> annotatedDisabled(JobDispatchContext context) {
            return complete("annotated-disabled", context);
        }

        @Override
        public Future<Void> configured(JobDispatchContext context) {
            return complete("configured", context);
        }

        @Override
        public Future<Void> configDisabled(JobDispatchContext context) {
            return complete("config-disabled", context);
        }

        @Override
        public Future<Void> direct(JobDispatchContext context) {
            return complete("direct-every", context);
        }

        private Future<Void> complete(String jobId, JobDispatchContext context) {
            emit("CRON_EFFECT|" + jobId + "|" + context.scheduledAt());
            emit("CRON_COMPLETE|" + jobId + "|" + context.scheduledAt());
            return Future.succeededFuture();
        }
    }

    @Module
    static final class CronFixtureModule {
        @Provides
        @Singleton
        static CronTickProbe cronTickProbe() {
            return new CronTickProbe();
        }

        private static java.lang.reflect.Method method(String name) {
            try {
                return CronTickService.class.getMethod(name, JobDispatchContext.class);
            } catch (NoSuchMethodException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }

        @Provides
        @ElementsIntoSet
        static Set<ManagedCronJob> missingManagedSelection(@VertxConfig JsonObject config) {
            JsonObject fixture = config.getJsonObject("durableCron");
            return fixture != null && fixture.getBoolean("managedMissing", false)
                    ? Set.of(new ManagedCronJob("unregistered-managed-job", true))
                    : Set.of();
        }

        @Provides
        @IntoSet
        @Singleton
        static ServiceContractContributor cronTicks(CronTickProbe probe) {
            return config -> {
                JsonObject fixture = config.getJsonObject("durableCron");
                if (fixture == null || !fixture.getBoolean("enabled", false)) {
                    return List.of();
                }
                return List.of(ServiceContractEntries.deployable()
                        .contract(CronTickService.class)
                        .serviceInstance(probe)
                        .namespace("durable")
                        .name("cron-tick-service")
                        .operation("pulse")
                        .method(method("pulse"))
                        .returnType(Void.class)
                        .param("context", ParamSource.DISPATCH_CONTEXT, JobDispatchContext.class)
                        .done()
                        .operation("sweep")
                        .method(method("sweep"))
                        .returnType(Void.class)
                        .param("context", ParamSource.DISPATCH_CONTEXT, JobDispatchContext.class)
                        .done()
                        .operation("configured")
                        .method(method("configured"))
                        .returnType(Void.class)
                        .param("context", ParamSource.DISPATCH_CONTEXT, JobDispatchContext.class)
                        .done()
                        .operation("annotatedDisabled")
                        .method(method("annotatedDisabled"))
                        .returnType(Void.class)
                        .param("context", ParamSource.DISPATCH_CONTEXT, JobDispatchContext.class)
                        .done()
                        .operation("configDisabled")
                        .method(method("configDisabled"))
                        .returnType(Void.class)
                        .param("context", ParamSource.DISPATCH_CONTEXT, JobDispatchContext.class)
                        .done()
                        .operation("direct")
                        .method(method("direct"))
                        .returnType(Void.class)
                        .param("context", ParamSource.DISPATCH_CONTEXT, JobDispatchContext.class)
                        .done()
                        .build());
            };
        }
    }

    /** Contributes the same BillingProbe operation under one stable, node-local service target. */
    private static final class RelayServiceContributor implements ServiceContractContributor {
        private static final java.lang.reflect.Method CHARGE = chargeMethod();
        private final String destination;
        private final BillingService service;

        private RelayServiceContributor(String destination, BillingService service) {
            this.destination = destination;
            this.service = service;
        }

        @Override
        public List<ServiceContractRegistry.ContractEntry<?>> contribute(JsonObject config) {
            return List.of(ServiceContractEntries.deployable()
                    .contract(BillingService.class)
                    .serviceInstance(service)
                    .name(destination)
                    .operation("charge")
                    .method(CHARGE)
                    .payloadType(BillingService.ChargeRequest.class)
                    .returnType(Void.class)
                    .param("payload", ParamSource.PAYLOAD, BillingService.ChargeRequest.class)
                    .done()
                    .deploymentOptions(config, "services", destination)
                    .build());
        }

        private static java.lang.reflect.Method chargeMethod() {
            try {
                return BillingService.class.getMethod("charge", BillingService.ChargeRequest.class);
            } catch (NoSuchMethodException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }

    /** Starts the node, reads its private database bootstrap frame, and serves test commands. */
    public static void main(String[] args) {
        exitAfter(runFromBootstrap(false));
    }

    /** Separate JVM entry point for the compatible B application. */
    public static final class ApplicationBMain {
        private ApplicationBMain() {}

        public static void main(String[] args) {
            exitAfter(runFromBootstrap(true));
        }
    }

    private static void exitAfter(int result) {
        if (result != 0) {
            System.exit(result);
        }
    }

    private static int runFromBootstrap(boolean applicationB) {
        try {
            processInput = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String frame = processInput.readLine();
            if (frame == null || !frame.startsWith("DURABLE_BOOTSTRAP|")) {
                throw new IllegalStateException("Missing durable process bootstrap frame");
            }
            databaseBootstrap = new JsonObject(frame.substring("DURABLE_BOOTSTRAP|".length()));
            return applicationB
                    ? runB(requiredEnvironment("DURABLE_MODE"), new JsonObject(requiredEnvironment("DURABLE_CONFIG")))
                    : run();
        } catch (Throwable failure) {
            emit("STARTUP_FAILED|" + failure.getClass().getName() + "|BOOTSTRAP_NOT_AVAILABLE");
            return 1;
        }
    }

    private static int run() {
        String mode = requiredEnvironment("DURABLE_MODE");
        String applicationName = requiredEnvironment("DURABLE_APPLICATION_NAME");
        JsonObject config = new JsonObject(requiredEnvironment("DURABLE_CONFIG"));
        if (Boolean.parseBoolean(System.getenv("DURABLE_WORKFLOW_GRAPH"))) {
            return runFull(mode, config);
        }
        if (Boolean.parseBoolean(System.getenv("DURABLE_RELAY_GRAPH"))) {
            return runRelay(mode, config);
        }
        Vertx vertx = null;
        Pool pool = null;
        VertiqueApplicationHandle<Application> handle = null;
        boolean ready = false;
        boolean processFailed = false;
        boolean cleanupFailed = false;

        try {
            vertx = Vertx.vertx();
            pool = newPool(vertx, applicationName);
            Application application = DaggerDurableNode_Application.builder()
                    .vertxModule(new VertxModule(vertx, config))
                    .infrastructure(new Infrastructure(pool))
                    .build();
            application
                    .receiptExecutor()
                    .configure(
                            config.getJsonObject("durableTest") == null
                                    ? null
                                    : config.getJsonObject("durableTest").getJsonObject("jobModes"));
            Set<VerticleDeployment> deployments = application.deployments();
            String nodeId = requireNodeIdentity(application.jobNodeId());
            String descriptors = deploymentEvidence(deployments);
            String defaultsEvidence = "";
            if (Boolean.parseBoolean(System.getenv("DURABLE_ASSERT_DEFAULTS"))) {
                verifyDefaultQueueSupplier(deployments);
                defaultsEvidence = "DEFAULTS_OK";
            }
            handle = await(
                    VertiqueApplicationBootstrap.start(VertiqueRuntime.of(vertx, config), ignored -> application));
            ready = true;
            emit("READY|" + mode + "|" + ProcessHandle.current().pid() + "|" + nodeId + "|" + descriptors + "|"
                    + defaultsEvidence);
            serveCommands(mode, application.delayedJobService(), application.pool(), application.receiptExecutor());
        } catch (Throwable failure) {
            processFailed = ready;
            emit(ready ? "PROCESS_FAILED|" + failure.getClass().getName() : startupFailureMarker(failure, config));
        } finally {
            cleanupFailed = shutdown(handle, pool, vertx, ready);
        }
        return processFailed || cleanupFailed ? 1 : 0;
    }

    private static int runRelay(String mode, JsonObject config) {
        String applicationName = requiredEnvironment("DURABLE_APPLICATION_NAME");
        String destination = requiredEnvironment("DURABLE_DESTINATION");
        Vertx vertx = null;
        Pool pool = null;
        VertiqueApplicationHandle<RelayApplication> handle = null;
        CronTimerSpy timerSpy = null;
        boolean ready = false;
        boolean processFailed = false;
        boolean cleanupFailed = false;
        try {
            vertx = Vertx.vertx();
            timerSpy = new CronTimerSpy(vertx, Boolean.parseBoolean(System.getenv("DURABLE_CRON_HOLD_TIMERS")));
            Vertx applicationVertx = timerSpy.forwardingVertx();
            PgConnectOptions connectOptions = newConnectOptions(applicationName);
            pool = forwardingPool(PgBuilder.pool()
                    .with(new PoolOptions().setMaxSize(8))
                    .connectingTo(connectOptions)
                    .using(vertx)
                    .build());
            RelayApplication application = DaggerDurableNode_RelayApplication.builder()
                    .vertxModule(new VertxModule(applicationVertx, config))
                    .relayInfrastructure(new RelayInfrastructure(pool, connectOptions))
                    .relayDestinationModule(new RelayDestinationModule(destination))
                    .build();
            CronScheduler cronScheduler = application.cronScheduler();
            timerSpy.scheduler(cronScheduler);
            JsonObject durableTest = config.getJsonObject("durableTest");
            application.receiptExecutor().configure(durableTest == null ? null : durableTest.getJsonObject("jobModes"));
            application
                    .controlledBillingService()
                    .configure(durableTest == null ? null : durableTest.getJsonObject("billingModes"));
            if (Boolean.parseBoolean(System.getenv("DURABLE_CRON_DIRECT"))) {
                cronScheduler.register(new CronJobDefinition(
                        "direct-every",
                        new CronExpression("* * * * * *"),
                        new CronTargetReference.ServiceTarget("durable.cron-tick-service.direct"),
                        null,
                        ExecutionMode.EVERY_INSTANCE,
                        ZoneId.of("UTC"),
                        null,
                        OverlapPolicy.SKIP,
                        true,
                        Map.of(),
                        MisfirePolicy.SKIP));
            }
            Set<VerticleDeployment> deployments = application.deployments();
            String nodeId = requireNodeIdentity(application.jobNodeId());
            String descriptors = deploymentEvidence(deployments);
            String defaultsEvidence = "";
            if (Boolean.parseBoolean(System.getenv("DURABLE_ASSERT_RELAY_DEFAULTS"))) {
                int expectedMaxAttempts = Integer.parseInt(requiredEnvironment("DURABLE_EXPECT_RELAY_MAX_ATTEMPTS"));
                verifyDefaultRelaySettings(application.relayConfig(), expectedMaxAttempts);
                defaultsEvidence = "RELAY_DEFAULTS_OK";
            }
            handle = await(
                    VertiqueApplicationBootstrap.start(VertiqueRuntime.of(vertx, config), ignored -> application));
            ready = true;
            emit("READY|" + mode + "|" + ProcessHandle.current().pid() + "|" + nodeId + "|" + descriptors + "||"
                    + defaultsEvidence);
            emit("CRON_READY|" + cronScheduler.registeredJobCount() + "|" + registeredJobSnapshot(cronScheduler) + "|"
                    + activeTimerSnapshot(cronScheduler));
            serveRelayCommands(
                    mode,
                    application,
                    timerSpy,
                    application.receiptExecutor(),
                    application.controlledBillingService(),
                    null);
        } catch (Throwable failure) {
            processFailed = ready;
            emit(ready ? "PROCESS_FAILED|" + failure.getClass().getName() : startupFailureMarker(failure, config));
        } finally {
            cleanupFailed = shutdown(handle, pool, vertx, ready);
        }
        return processFailed || cleanupFailed ? 1 : 0;
    }

    private static int runB(String mode, JsonObject config) {
        String applicationName = requiredEnvironment("DURABLE_APPLICATION_NAME");
        String destination = requiredEnvironment("DURABLE_DESTINATION");
        Vertx vertx = null;
        Pool pool = null;
        VertiqueApplicationHandle<BApplication> handle = null;
        CronTimerSpy timerSpy = null;
        boolean ready = false;
        boolean processFailed = false;
        boolean cleanupFailed = false;
        try {
            vertx = Vertx.vertx();
            timerSpy = new CronTimerSpy(vertx, Boolean.parseBoolean(System.getenv("DURABLE_CRON_HOLD_TIMERS")));
            PgConnectOptions connectOptions = newConnectOptions(applicationName);
            pool = forwardingPool(PgBuilder.pool()
                    .with(new PoolOptions().setMaxSize(8))
                    .connectingTo(connectOptions)
                    .using(vertx)
                    .build());
            BApplication application = DaggerDurableNode_BApplication.builder()
                    .vertxModule(new VertxModule(timerSpy.forwardingVertx(), config))
                    .relayInfrastructure(new RelayInfrastructure(pool, connectOptions))
                    .relayDestinationModule(new RelayDestinationModule(destination))
                    .build();
            timerSpy.scheduler(application.cronScheduler());
            JsonObject durableTest = config.getJsonObject("durableTest");
            application.receiptExecutor().configure(durableTest == null ? null : durableTest.getJsonObject("jobModes"));
            application
                    .controlledBillingService()
                    .configure(durableTest == null ? null : durableTest.getJsonObject("billingModes"));
            if (Boolean.parseBoolean(System.getenv("DURABLE_CRON_DIRECT"))) {
                application
                        .cronScheduler()
                        .register(new CronJobDefinition(
                                "direct-every",
                                new CronExpression("* * * * * *"),
                                new CronTargetReference.ServiceTarget("durable.cron-tick-service.direct"),
                                null,
                                ExecutionMode.EVERY_INSTANCE,
                                ZoneId.of("UTC"),
                                null,
                                OverlapPolicy.SKIP,
                                true,
                                Map.of(),
                                MisfirePolicy.SKIP));
            }
            Set<VerticleDeployment> deployments = application.deployments();
            handle = await(
                    VertiqueApplicationBootstrap.start(VertiqueRuntime.of(vertx, config), ignored -> application));
            ready = true;
            emit("READY|" + mode + "|" + ProcessHandle.current().pid() + "|"
                    + requireNodeIdentity(application.jobNodeId()) + "|" + deploymentEvidence(deployments) + "||");
            emit("CRON_READY|" + application.cronScheduler().registeredJobCount() + "|"
                    + registeredJobSnapshot(application.cronScheduler()) + "|"
                    + activeTimerSnapshot(application.cronScheduler()));
            serveRelayCommands(
                    mode,
                    application,
                    timerSpy,
                    application.receiptExecutor(),
                    application.controlledBillingService(),
                    null);
        } catch (Throwable failure) {
            processFailed = ready;
            emit(ready ? "PROCESS_FAILED|" + failure.getClass().getName() : startupFailureMarker(failure, config));
        } finally {
            cleanupFailed = shutdown(handle, pool, vertx, ready);
        }
        return processFailed || cleanupFailed ? 1 : 0;
    }

    private static int runFull(String mode, JsonObject config) {
        String applicationName = requiredEnvironment("DURABLE_APPLICATION_NAME");
        String destination = requiredEnvironment("DURABLE_DESTINATION");
        Vertx vertx = null;
        Pool pool = null;
        VertiqueApplicationHandle<FullApplication> handle = null;
        CronTimerSpy timerSpy = null;
        boolean ready = false;
        boolean processFailed = false;
        boolean cleanupFailed = false;
        try {
            vertx = Vertx.vertx();
            timerSpy = new CronTimerSpy(vertx, Boolean.parseBoolean(System.getenv("DURABLE_CRON_HOLD_TIMERS")));
            PgConnectOptions connectOptions = newConnectOptions(applicationName);
            pool = forwardingPool(PgBuilder.pool()
                    .with(new PoolOptions().setMaxSize(8))
                    .connectingTo(connectOptions)
                    .using(vertx)
                    .build());
            FullApplication application = DaggerDurableNode_FullApplication.builder()
                    .vertxModule(new VertxModule(timerSpy.forwardingVertx(), config))
                    .fullInfrastructure(new FullInfrastructure(pool, connectOptions))
                    .relayDestinationModule(new RelayDestinationModule(destination))
                    .build();
            emit("RELAY_BASE|" + application.pgInboxOutboxRepository().nodeId());
            CronScheduler cronScheduler = application.cronScheduler();
            timerSpy.scheduler(cronScheduler);
            JsonObject durableTest = config.getJsonObject("durableTest");
            application.receiptExecutor().configure(durableTest == null ? null : durableTest.getJsonObject("jobModes"));
            application
                    .controlledBillingService()
                    .configure(durableTest == null ? null : durableTest.getJsonObject("billingModes"));
            Set<VerticleDeployment> deployments = application.deployments();
            handle = await(
                    VertiqueApplicationBootstrap.start(VertiqueRuntime.of(vertx, config), ignored -> application));
            ready = true;
            emit("READY|" + mode + "|" + ProcessHandle.current().pid() + "|"
                    + requireNodeIdentity(application.jobNodeId()) + "|" + deploymentEvidence(deployments) + "||");
            emit("CRON_READY|" + cronScheduler.registeredJobCount() + "|" + registeredJobSnapshot(cronScheduler) + "|"
                    + activeTimerSnapshot(cronScheduler));
            serveRelayCommands(
                    mode,
                    application,
                    timerSpy,
                    application.receiptExecutor(),
                    application.controlledBillingService(),
                    application);
        } catch (Throwable failure) {
            processFailed = ready;
            emit(ready ? "PROCESS_FAILED|" + failure.getClass().getName() : startupFailureMarker(failure, config));
        } finally {
            cleanupFailed = shutdown(handle, pool, vertx, ready);
        }
        return processFailed || cleanupFailed ? 1 : 0;
    }

    static void seedActiveDocument(
            Vertx vertx, Pool pool, PgConnectOptions connectOptions, JsonObject config, String id) throws Exception {
        FullApplication observer = DaggerDurableNode_FullApplication.builder()
                .vertxModule(new VertxModule(vertx, config))
                .fullInfrastructure(new FullInfrastructure(pool, connectOptions))
                .relayDestinationModule(new RelayDestinationModule("red"))
                .build();
        byte[] source = ("""
                definitionId: %s
                definitionVersion: 1
                stateType: %s
                contract: %s
                startPayloadType: %s
                initialStateMapper: doc.order.fromPlaceOrder
                initialStep: wait-paid
                steps:
                  - id: wait-paid
                    type: wait-signal
                    signal: inventory.reserved
                    payloadType: %s
                    stateReducer: doc.order.applyInventoryReserved
                    next: done
                  - id: done
                    type: complete
                """)
                .formatted(
                        id,
                        OrderDocState.class.getName(),
                        dev.vertique.workflow.postgresql.registry.RecordingOnlyNodeIT.DocumentContract.class.getName(),
                        PlaceOrderDoc.class.getName(),
                        InventoryReservedDoc.class.getName())
                .getBytes(StandardCharsets.UTF_8);
        SourceMetadata metadata =
                new SourceMetadata("durable-test", "durable-placement", null, null, null, Instant.now());
        var reference =
                await(observer.workflowDefinitionService().load("default", source, DocumentFormat.YAML, metadata));
        DefinitionKey key = new DefinitionKey("default", reference.definitionId(), reference.definitionVersion());
        await(observer.workflowDefinitionService().publish(key));
        await(observer.workflowDefinitionService().activate("default", id, "default", reference.definitionVersion()));
    }

    private static void serveRelayCommands(
            String mode,
            RelayGraph application,
            CronTimerSpy timerSpy,
            ReceiptExecutor receiptExecutor,
            ControlledBillingService billingService,
            FullApplication fullApplication)
            throws Exception {
        Map<String, Promise<Boolean>> pendingTransactions = new ConcurrentHashMap<>();
        BufferedReader input = processInput;
        String command;
        while ((command = input.readLine()) != null) {
            if (command.equals("STOP")) {
                pendingTransactions.values().forEach(gate -> gate.complete(false));
                return;
            }
            String[] parts = command.split("\\|", -1);
            if (parts[0].equals("JOB_RELEASE") && parts.length == 2) {
                emit("JOB_RELEASED|" + parts[1] + "|" + receiptExecutor.release(parts[1]));
                continue;
            }
            if (parts[0].equals("BILLING_RELEASE") && parts.length == 2) {
                emit("BILLING_RELEASED|" + parts[1] + "|" + billingService.release(parts[1]));
                continue;
            }
            if (parts[0].equals("MARK_DEAD_LETTER") && parts.length == 4) {
                boolean updated = await(application
                        .outboxRepository()
                        .markDeadLetter(
                                Long.parseLong(parts[1]),
                                parts[2],
                                java.util.UUID.fromString(parts[3]),
                                "stale token proof",
                                "StaleTokenProofException"));
                emit("DEAD_LETTER_RESULT|" + parts[1] + "|" + updated);
                continue;
            }
            if (command.equals("CRON_STATUS")) {
                CronScheduler scheduler = application.cronScheduler();
                emit("CRON_STATUS|" + application.jobCoordinator().hasFreshHeartbeat() + "|"
                        + scheduler.registeredJobCount() + "|" + registeredJobSnapshot(scheduler) + "|"
                        + activeTimerSnapshot(scheduler));
                continue;
            }
            if (command.equals("CRON_RELEASE")) {
                int released = timerSpy.releaseHeld();
                emit("CRON_RELEASED|" + released + "|" + timerSpy.releasedAtMs());
                continue;
            }
            if (command.equals("CRON_STOPPING")) {
                emit("CRON_STOPPING|" + activeTimerSnapshot(application.cronScheduler()));
                continue;
            }
            if (parts[0].equals("CHECK_RECEIPT") && parts.length == 2) {
                boolean received = application.billingProbe().withoutContext().contains(parts[1]);
                emit("RECEIPT|" + parts[1] + "|" + received);
                continue;
            }
            if (parts[0].equals("ENQUEUE") && (parts.length == 3 || parts.length == 5) && mode.equals("api")) {
                try {
                    int maxAttempts = parts.length == 5 ? Integer.parseInt(parts[3]) : 1;
                    String scopeKey = parts.length == 5 ? parts[4] : "default";
                    DelayedJob job = DelayedJob.builder()
                            .handler(HANDLER)
                            .payload(new Receipt(parts[1]))
                            .queue(parts[2])
                            .maxAttempts(maxAttempts)
                            .scopeKey(scopeKey)
                            .build();
                    var executionId = await(application.pool().withTransaction(connection -> application
                            .delayedJobService()
                            .enqueue(job, connection)));
                    emit("ENQUEUED|" + parts[1] + "|" + executionId);
                } catch (Throwable failure) {
                    emit("COMMAND_FAILED|" + failure.getClass().getName());
                }
                continue;
            }
            if (!mode.equals("api")) {
                emit("COMMAND_REJECTED");
                continue;
            }
            if (parts[0].equals("PUBLISH_PENDING") && parts.length == 4) {
                beginOutboxPublish(application, pendingTransactions, parts[1], parts[2], parts[3]);
                continue;
            }
            if (parts[0].equals("RECORD_PENDING") && parts.length == 5 && fullApplication != null) {
                beginFullWrite(fullApplication, pendingTransactions, parts[1], parts[2], parts[3], parts[4]);
                continue;
            }
            if (parts[0].equals("WORKFLOW_START") && parts.length == 5 && fullApplication != null) {
                try {
                    WorkflowInstanceId instance = await(fullApplication
                            .workflowOperations()
                            .start(startCommand(parts[1], parts[2], parts[3], parts[4])));
                    emit("WORKFLOW_STARTED|" + parts[1] + "|" + instance.value());
                } catch (Throwable failure) {
                    emit("WORKFLOW_START_FAILED|" + parts[1] + "|"
                            + failure.getClass().getName());
                }
                continue;
            }
            if (parts[0].equals("WORKFLOW_SIGNAL") && parts.length == 4 && fullApplication != null) {
                try {
                    WorkflowInstanceId instance = new WorkflowInstanceId(java.util.UUID.fromString(parts[1]));
                    await(fullApplication
                            .workflowOperations()
                            .signal(instance, "inventory.reserved", new InventoryReservedDoc(parts[2]), parts[3]));
                    emit("WORKFLOW_SIGNALLED|" + parts[1]);
                } catch (Throwable failure) {
                    emit("WORKFLOW_SIGNAL_FAILED|" + parts[1] + "|"
                            + failure.getClass().getName());
                }
                continue;
            }
            if ((parts[0].equals("COMMIT") || parts[0].equals("ROLLBACK")) && parts.length == 2) {
                Promise<Boolean> pending = pendingTransactions.get(parts[1]);
                if (pending == null) {
                    emit("TRANSACTION_FAILED|" + parts[1]);
                } else {
                    pending.complete(parts[0].equals("COMMIT"));
                }
                continue;
            }
            if (parts[0].equals("PUBLISH_PAIR") && parts.length == 7) {
                try {
                    Integer firstMaxAttempts = parts[5].equals("-") ? null : Integer.valueOf(parts[5]);
                    Integer secondMaxAttempts = parts[6].equals("-") ? null : Integer.valueOf(parts[6]);
                    List<OutboxAdmission> admissions = await(publishOutboxPair(
                            application.pool(),
                            application.outboxService(),
                            parts[1],
                            parts[2],
                            parts[3],
                            parts[4],
                            firstMaxAttempts,
                            secondMaxAttempts));
                    emit("PUBLISH_COMMITTED|" + parts[1] + "|"
                            + admissions.get(0).entryId());
                    emit("PUBLISH_COMMITTED|" + parts[2] + "|"
                            + admissions.get(1).entryId());
                } catch (Throwable failure) {
                    emit("PUBLISH_FAILED|" + parts[1]);
                    emit("PUBLISH_FAILED|" + parts[2]);
                }
                continue;
            }
            if (parts[0].equals("PUBLISH") && parts.length == 5) {
                try {
                    Integer maxAttempts = parts[4].equals("-") ? null : Integer.valueOf(parts[4]);
                    OutboxAdmission admission = await(publishOutbox(
                            application.pool(),
                            application.outboxService(),
                            parts[1],
                            parts[2],
                            parts[3],
                            maxAttempts));
                    emit("PUBLISH_COMMITTED|" + parts[1] + "|" + admission.entryId());
                } catch (Throwable failure) {
                    emit("PUBLISH_FAILED|" + parts[1]);
                }
                continue;
            }
            emit("COMMAND_REJECTED");
        }
    }

    private static void beginOutboxPublish(
            RelayGraph application,
            Map<String, Promise<Boolean>> pendingTransactions,
            String aggregateId,
            String destination,
            String scopeKey) {
        Promise<Boolean> gate = Promise.promise();
        Future<OutboxAdmission> transaction = application.pool().withTransaction(connection -> connection
                .preparedQuery("INSERT INTO durable_business_rows (id, destination) VALUES ($1, $2)")
                .execute(Tuple.of(aggregateId, destination))
                .compose(ignored -> application
                        .outboxService()
                        .publish(connection, outboxEntry(aggregateId, destination, scopeKey, null)))
                .compose(admission -> {
                    pendingTransactions.put(aggregateId, gate);
                    emit("PUBLISH_PENDING|" + aggregateId + "|" + admission.entryId());
                    return gate.future()
                            .compose(commit -> commit
                                    ? Future.succeededFuture(admission)
                                    : Future.failedFuture(new IllegalStateException("test transaction rollback")));
                }));
        transaction.onComplete(result -> {
            pendingTransactions.remove(aggregateId);
            if (result.succeeded()) {
                emit("PUBLISH_COMMITTED|" + aggregateId + "|" + result.result().entryId());
            } else if (gate.future().isComplete()
                    && Boolean.FALSE.equals(gate.future().result())) {
                emit("PUBLISH_ROLLED_BACK|" + aggregateId);
            } else {
                emit("PUBLISH_FAILED|" + aggregateId);
            }
        });
    }

    private record FullWrite(WorkflowInstanceId workflowId, java.util.UUID jobId, long outboxId) {}

    private static void beginFullWrite(
            FullApplication application,
            Map<String, Promise<Boolean>> pendingTransactions,
            String aggregateId,
            String destination,
            String scopeKey,
            String definitionId) {
        Promise<Boolean> gate = Promise.promise();
        DelayedJob delayedJob = DelayedJob.builder()
                .handler(HANDLER)
                .payload(new Receipt(aggregateId + "-job"))
                .queue("default")
                .maxAttempts(1)
                .scopeKey(scopeKey)
                .build();
        Future<FullWrite> transaction = application.pool().withTransaction(connection -> connection
                .preparedQuery("INSERT INTO durable_business_rows (id, destination) VALUES ($1, $2)")
                .execute(Tuple.of(aggregateId, destination))
                .compose(ignored -> application
                        .transactionalWorkflowOperations()
                        .start(startCommand(definitionId, aggregateId, scopeKey, aggregateId), connection))
                .compose(workflowId -> application
                        .delayedJobService()
                        .enqueue(delayedJob, connection)
                        .map(jobId -> new FullWrite(workflowId, jobId, -1L)))
                .compose(partial -> application
                        .outboxService()
                        .publish(connection, outboxEntry(aggregateId, destination, scopeKey, null))
                        .map(admission -> new FullWrite(partial.workflowId(), partial.jobId(), admission.entryId())))
                .compose(write -> {
                    pendingTransactions.put(aggregateId, gate);
                    emit("RECORD_PENDING|" + aggregateId + "|"
                            + write.workflowId().value() + "|" + write.jobId() + "|" + write.outboxId());
                    return gate.future()
                            .compose(commit -> commit
                                    ? Future.succeededFuture(write)
                                    : Future.failedFuture(new IllegalStateException("test transaction rollback")));
                }));
        transaction.onComplete(result -> {
            pendingTransactions.remove(aggregateId);
            if (result.succeeded()) {
                FullWrite write = result.result();
                emit("RECORD_COMMITTED|" + aggregateId + "|"
                        + write.workflowId().value() + "|" + write.jobId() + "|" + write.outboxId());
            } else if (gate.future().isComplete()
                    && Boolean.FALSE.equals(gate.future().result())) {
                emit("RECORD_ROLLED_BACK|" + aggregateId);
            } else {
                emit("RECORD_FAILED|" + aggregateId);
            }
        });
    }

    private static StartCommand startCommand(
            String definitionId, String idempotencyKey, String scopeKey, String orderId) {
        return new StartCommand(
                definitionId,
                dev.vertique.workflow.postgresql.registry.RecordingOnlyNodeIT.DocumentContract.class.getName(),
                new PlaceOrderDoc(orderId),
                "start-" + idempotencyKey,
                null,
                null,
                null,
                scopeKey,
                null);
    }

    private static Future<OutboxAdmission> publishOutbox(
            Pool pool,
            OutboxService service,
            String aggregateId,
            String destination,
            String scopeKey,
            Integer maxAttempts) {
        return pool.withTransaction(connection -> connection
                .preparedQuery("INSERT INTO durable_business_rows (id, destination) VALUES ($1, $2)")
                .execute(Tuple.of(aggregateId, destination))
                .compose(ignored ->
                        service.publish(connection, outboxEntry(aggregateId, destination, scopeKey, maxAttempts))));
    }

    private static Future<List<OutboxAdmission>> publishOutboxPair(
            Pool pool,
            OutboxService service,
            String firstAggregateId,
            String secondAggregateId,
            String destination,
            String scopeKey,
            Integer firstMaxAttempts,
            Integer secondMaxAttempts) {
        return pool.withTransaction(connection -> connection
                .preparedQuery("INSERT INTO durable_business_rows (id, destination) VALUES ($1, $2)")
                .execute(Tuple.of(firstAggregateId, destination))
                .compose(ignored -> connection
                        .preparedQuery("INSERT INTO durable_business_rows (id, destination) VALUES ($1, $2)")
                        .execute(Tuple.of(secondAggregateId, destination)))
                .compose(ignored -> service.publish(
                        connection, outboxEntry(firstAggregateId, destination, scopeKey, firstMaxAttempts)))
                .compose(first -> service.publish(
                                connection, outboxEntry(secondAggregateId, destination, scopeKey, secondMaxAttempts))
                        .map(second -> List.of(first, second))));
    }

    private static OutboxEntry outboxEntry(
            String aggregateId, String destination, String scopeKey, Integer maxAttempts) {
        OutboxEntry.OutboxEntryBuilder builder = OutboxEntry.builder()
                .aggregateType("durable-test")
                .aggregateId(aggregateId)
                .eventType("durable.receipt")
                .destinationType(DestinationType.SERVICE)
                .destination(destination + ".charge")
                .payload(new BillingService.ChargeRequest(aggregateId))
                .scopeKey(scopeKey);
        if (maxAttempts != null) {
            builder.maxAttempts(maxAttempts);
        }
        return builder.build();
    }

    private static PgConnectOptions newConnectOptions(String applicationName) {
        JsonObject settings = databaseBootstrap;
        if (settings == null) {
            throw new IllegalStateException("Missing durable process database settings");
        }
        PgConnectOptions options = new PgConnectOptions()
                .setHost(settings.getString("host"))
                .setPort(settings.getInteger("port"))
                .setDatabase(settings.getString("database"))
                .setUser(settings.getString("user"))
                .setPassword(settings.getString("password"));
        options.addProperty("application_name", applicationName);
        return options;
    }

    private static void verifyDefaultRelaySettings(OutboxRelayConfig config, int expectedMaxAttempts) {
        require(config.pollingIntervalMs() == 1_000L, "Unexpected default relay poll interval");
        require(config.batchSize() == 50, "Unexpected default relay batch size");
        require(config.leaseTimeoutMs() == 30_000L, "Unexpected default relay lease timeout");
        require(config.maxAttempts() == expectedMaxAttempts, "Unexpected configured relay attempt limit");
        require(config.backoffBaseDelayMs() == 1_000L, "Unexpected default relay backoff base");
        require(config.backoffMaxDelayMs() == 300_000L, "Unexpected default relay backoff cap");
        require(config.strategy().name().equals("LISTEN_NOTIFY"), "Unexpected default relay strategy");
        require(config.instances() == 1, "Unexpected default relay instance count");
    }

    private static boolean shutdown(VertiqueApplicationHandle<?> handle, Pool pool, Vertx vertx, boolean ready) {
        boolean cleanupFailed = false;
        if (handle != null) {
            try {
                await(handle.shutdown());
            } catch (Throwable ignored) {
                cleanupFailed = true;
            }
        }
        if (pool != null) {
            try {
                await(pool.close());
            } catch (Throwable ignored) {
                cleanupFailed = true;
            }
        }
        if (vertx != null) {
            try {
                await(vertx.close());
            } catch (Throwable ignored) {
                cleanupFailed = true;
            }
        }
        if (cleanupFailed) {
            emit("CLEANUP_FAILED");
        } else if (ready) {
            emit("STOPPED");
        }
        return cleanupFailed;
    }

    private static void serveCommands(String mode, DelayedJobService service, Pool pool, ReceiptExecutor executor)
            throws Exception {
        BufferedReader input = processInput;
        String command;
        while ((command = input.readLine()) != null) {
            if (command.equals("STOP")) {
                return;
            }
            if (!mode.equals("api")) {
                emit("COMMAND_REJECTED");
                continue;
            }
            String[] parts = command.split("\\|", -1);
            if (parts[0].equals("JOB_RELEASE") && parts.length == 2) {
                emit("JOB_RELEASED|" + parts[1] + "|" + executor.release(parts[1]));
                continue;
            }
            if (!mode.equals("api") || !parts[0].equals("ENQUEUE") || (parts.length != 3 && parts.length != 5)) {
                emit("COMMAND_REJECTED");
                continue;
            }
            Receipt payload = new Receipt(parts[1]);
            try {
                DelayedJob job = DelayedJob.builder()
                        .handler(HANDLER)
                        .payload(payload)
                        .queue(parts[2])
                        .maxAttempts(parts.length == 5 ? Integer.parseInt(parts[3]) : 1)
                        .scopeKey(parts.length == 5 ? parts[4] : "default")
                        .build();
                var executionId = await(pool.withTransaction(connection -> service.enqueue(job, connection)));
                emit("ENQUEUED|" + parts[1] + "|" + executionId);
            } catch (Throwable failure) {
                emit("COMMAND_FAILED|" + failure.getClass().getName());
            }
        }
    }

    private static Pool newPool(Vertx vertx, String applicationName) {
        PgConnectOptions options = newConnectOptions(applicationName);
        return forwardingPool(PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(5))
                .connectingTo(options)
                .using(vertx)
                .build());
    }

    /** Forwards every real pool operation and timestamps the retry statements at execute submission. */
    private static Pool forwardingPool(Pool delegate) {
        return (Pool) Proxy.newProxyInstance(
                Pool.class.getClassLoader(), new Class<?>[] {Pool.class}, (proxy, method, args) -> {
                    Object[] forwardedArgs = args;
                    if ((method.getName().equals("withTransaction")
                                    || method.getName().equals("withConnection"))
                            && args != null
                            && args.length > 0
                            && args[0] instanceof Function<?, ?>) {
                        forwardedArgs = args.clone();
                        Function<?, ?> callback = (Function<?, ?>) args[0];
                        forwardedArgs[0] = (Function<SqlConnection, Future<?>>) connection -> {
                            @SuppressWarnings("unchecked")
                            Function<SqlConnection, Future<?>> typed = (Function<SqlConnection, Future<?>>) callback;
                            return typed.apply(forwardingConnection(connection));
                        };
                    }
                    Object result = invoke(method, delegate, forwardedArgs);
                    if (method.getName().equals("preparedQuery")
                            && args != null
                            && args.length > 0
                            && args[0] instanceof String sql) {
                        return forwardingPreparedQuery((PreparedQuery<?>) result, sql);
                    }
                    return result;
                });
    }

    private static SqlConnection forwardingConnection(SqlConnection delegate) {
        return (SqlConnection) Proxy.newProxyInstance(
                SqlConnection.class.getClassLoader(), new Class<?>[] {SqlConnection.class}, (proxy, method, args) -> {
                    Object result = invoke(method, delegate, args);
                    if (method.getName().equals("preparedQuery")
                            && args != null
                            && args.length > 0
                            && args[0] instanceof String sql) {
                        return forwardingPreparedQuery((PreparedQuery<?>) result, sql);
                    }
                    return result;
                });
    }

    private static PreparedQuery<?> forwardingPreparedQuery(PreparedQuery<?> delegate, String sql) {
        String retryKind = retryWriteKind(sql);
        if (retryKind == null) {
            return delegate;
        }
        return (PreparedQuery<?>) Proxy.newProxyInstance(
                PreparedQuery.class.getClassLoader(), new Class<?>[] {PreparedQuery.class}, (proxy, method, args) -> {
                    if (method.getName().equals("execute")) {
                        emit(retryKind + "_RETRY_WRITE_SUBMITTED|" + Instant.now());
                    }
                    return invoke(method, delegate, args);
                });
    }

    private static String retryWriteKind(String sql) {
        String normalized =
                sql.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (normalized.startsWith("update job_executions set state = 'enqueued'")
                && normalized.contains("where id = $1 and state in ('failed', 'abandoned')")) {
            return "JOB";
        }
        if (normalized.startsWith("update outbox set state = 'pending', attempt = $4")) {
            return "OUTBOX";
        }
        return null;
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static void verifyDefaultQueueSupplier(Set<VerticleDeployment> deployments)
            throws ReflectiveOperationException {
        var pollers = deployments.stream()
                .filter(deployment -> deployment.name().startsWith("delayed-job-poller-"))
                .toList();
        require(pollers.size() == 1, "Expected one default poller deployment");
        VerticleDeployment deployment = pollers.get(0);
        require(deployment.name().equals("delayed-job-poller-default"), "Unexpected default poller name");
        require(deployment.phase().name().equals("SERVICES"), "Unexpected default poller phase");
        require(deployment.priority() == 100, "Unexpected default poller priority");
        require(deployment.options().getInstances() == 1, "Unexpected default poller instance count");

        DelayedJobPoller poller = (DelayedJobPoller) deployment.supplier().get();
        Field configField = DelayedJobPoller.class.getDeclaredField("config");
        configField.setAccessible(true);
        DelayedJobQueueConfig config = (DelayedJobQueueConfig) configField.get(poller);
        require(config.name().equals("default"), "Unexpected synthesized queue name");
        require(config.sleepDelayMs() == 5_000L, "Unexpected default poll delay");
        require(config.maxConcurrentJobs() == 5, "Unexpected default concurrency");
        require(config.backoffStrategy().equals("LINEAR"), "Unexpected default backoff strategy");
        require(config.backoffBaseDelayMs() == 30_000L, "Unexpected default backoff base");
        require(config.backoffMaxDelayMs() == 3_600_000L, "Unexpected default backoff cap");
        require(config.instances() == 1, "Unexpected default queue instance count");
    }

    private static String deploymentEvidence(Set<VerticleDeployment> deployments) {
        return deployments.stream()
                .sorted(Comparator.comparing(VerticleDeployment::name))
                .map(deployment -> "%s:%s:%d:%d"
                        .formatted(
                                deployment.name(),
                                deployment.phase().name(),
                                deployment.options().getInstances(),
                                deployment.priority()))
                .collect(Collectors.joining(","));
    }

    private static String requireNodeIdentity(String nodeId) {
        require(nodeId != null && !nodeId.isBlank(), "Missing job node identity");
        return nodeId;
    }

    private static String startupFailureMarker(Throwable failure, JsonObject config) {
        Throwable configurationFailure = configurationFailure(failure);
        String rejectedValue = malformedSwitchValue(config);
        if (configurationFailure != null) {
            String path = configurationPath(configurationFailure);
            if (containsMessage(failure, rejectedValue)) {
                return "STARTUP_FAILED|" + configurationFailure.getClass().getName() + "|"
                        + (path == null ? "CONFIGURATION_PATH_UNAVAILABLE" : path) + "|REJECTED_VALUE_ECHO";
            }
            if (path != null) {
                return "STARTUP_FAILED|" + configurationFailure.getClass().getName() + "|" + path + "|VALUE_NOT_ECHOED";
            }
        }
        Throwable diagnostic = failure;
        while (diagnostic.getCause() != null && diagnostic.getCause() != diagnostic) {
            diagnostic = diagnostic.getCause();
        }
        StackTraceElement[] frames = diagnostic.getStackTrace();
        String frame = frames.length == 0 ? "NO_FRAME" : frames[0].getClassName() + "#" + frames[0].getMethodName();
        return "STARTUP_FAILED|" + diagnostic.getClass().getName() + "|" + frame;
    }

    private static String malformedSwitchValue(JsonObject config) {
        JsonObject delayed = config.getJsonObject("delayedJob");
        JsonObject poller = delayed == null ? null : delayed.getJsonObject("poller");
        if (poller != null && poller.getValue("enabled") instanceof JsonObject enabled) {
            return enabled.getString("marker");
        }
        JsonObject cron = config.getJsonObject("cron");
        for (String section : List.of("perInstanceJobs", "clusterJobs")) {
            JsonObject cronSection = cron == null ? null : cron.getJsonObject(section);
            if (cronSection != null && cronSection.getValue("enabled") instanceof JsonObject enabled) {
                return enabled.getString("marker");
            }
        }
        JsonObject inboxOutbox = config.getJsonObject("inboxOutbox");
        JsonObject relay = inboxOutbox == null ? null : inboxOutbox.getJsonObject("relay");
        if (relay != null && relay.getValue("enabled") instanceof JsonObject enabled) {
            return enabled.getString("marker");
        }
        return null;
    }

    private static Throwable configurationFailure(Throwable failure) {
        return failureTree(failure).stream()
                .filter(ConfigurationException.class::isInstance)
                .findFirst()
                .orElse(null);
    }

    private static String configurationPath(Throwable failure) {
        for (Throwable candidate : failureTree(failure)) {
            if (!(candidate instanceof ConfigurationException) || candidate.getMessage() == null) {
                continue;
            }
            for (String path : List.of(
                    "cron.perInstanceJobs.enabled",
                    "cron.clusterJobs.enabled",
                    "delayedJob.poller.enabled",
                    "delayedJob.poller",
                    "inboxOutbox.relay.enabled",
                    "inboxOutBox.relay",
                    "inboxOutbox.relay.maxAttempts")) {
                if (candidate.getMessage().contains(path)) {
                    return path;
                }
            }
        }
        return null;
    }

    private static boolean containsMessage(Throwable root, String marker) {
        return marker != null
                && failureTree(root).stream()
                        .map(Throwable::getMessage)
                        .anyMatch(message -> message != null && message.contains(marker));
    }

    private static List<Throwable> failureTree(Throwable root) {
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Throwable> result = new java.util.ArrayList<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            Throwable current = pending.removeFirst();
            if (!visited.add(current)) {
                continue;
            }
            result.add(current);
            if (current.getCause() != null) {
                pending.addLast(current.getCause());
            }
            for (Throwable suppressed : current.getSuppressed()) {
                pending.addLast(suppressed);
            }
        }
        return result;
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new IllegalStateException(reason);
        }
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing child process setting " + name);
        }
        return value;
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private static void emit(String marker) {
        System.out.println(marker);
        System.out.flush();
    }
}
