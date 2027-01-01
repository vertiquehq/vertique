// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.application.VertiqueApplicationBootstrap;
import dev.vertique.application.VertiqueApplicationComponent;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.application.VertiqueRuntime;
import dev.vertique.config.parser.ConfigParsingModule;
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
import dev.vertique.inboxoutbox.OutboxService;
import dev.vertique.inboxoutbox.postgresql.TransactionalMessagingPostgresqlModule;
import dev.vertique.inboxoutbox.services.TransactionalMessagingServiceModule;
import dev.vertique.job.JobContext;
import dev.vertique.job.JobNodeId;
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
import dev.vertique.services.DispatchModule;
import dev.vertique.services.ServiceContractContributor;
import dev.vertique.services.ServiceContractEntries;
import dev.vertique.services.ServiceContractRegistry;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import dev.vertique.workflow.postgresql.engine.BillingProbe;
import dev.vertique.workflow.postgresql.engine.BillingService;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Child-JVM application used by {@link DelayedDeploymentIT} to exercise real delayed-job wiring. */
public final class DurableNode {

    static final String HANDLER = "durable-receipt";

    private DurableNode() {}

    /** Payload delivered by the real poller and service dispatch path. */
    public record Receipt(String receiptId) {}

    @DelayedJobContract(name = HANDLER)
    interface ReceiptClient extends DelayedJobClient<Receipt> {}

    static final class ReceiptExecutor implements DelayedJobExecutor<Receipt, ReceiptClient> {
        @Override
        public Future<Void> execute(Receipt payload, JobContext context) {
            System.out.println("RECEIVED|" + payload.receiptId());
            System.out.flush();
            return Future.succeededFuture();
        }
    }

    @Module
    abstract static class ExecutorModule {
        @Provides
        @IntoSet
        @DelayedJobs
        static Object receiptExecutor() {
            return new ReceiptExecutor();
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
        @IntoSet
        @Singleton
        ServiceContractContributor destinationContributor(BillingProbe probe) {
            return new RelayServiceContributor(destination, probe);
        }
    }

    /** A real Dagger graph with delayed jobs, persistent cron, and transactional service messaging. */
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
                RelayDestinationModule.class
            })
    interface RelayApplication extends VertiqueApplicationComponent {
        DelayedJobService delayedJobService();

        OutboxService outboxService();

        OutboxRelayConfig relayConfig();

        BillingProbe billingProbe();

        Pool pool();

        Set<VerticleDeployment> deployments();

        @JobNodeId
        String jobNodeId();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder relayInfrastructure(RelayInfrastructure module);

            Builder relayDestinationModule(RelayDestinationModule module);

            RelayApplication build();
        }
    }

    /** Contributes the same BillingProbe operation under one stable, node-local service target. */
    private static final class RelayServiceContributor implements ServiceContractContributor {
        private static final java.lang.reflect.Method CHARGE = chargeMethod();
        private final String destination;
        private final BillingProbe probe;

        private RelayServiceContributor(String destination, BillingProbe probe) {
            this.destination = destination;
            this.probe = probe;
        }

        @Override
        public List<ServiceContractRegistry.ContractEntry<?>> contribute(JsonObject config) {
            return List.of(ServiceContractEntries.deployable()
                    .contract(BillingService.class)
                    .serviceInstance(probe)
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

    /** Starts the node, serves test commands on stdin, and exits only after planned shutdown. */
    public static void main(String[] args) {
        int result = run();
        if (result != 0) {
            System.exit(result);
        }
    }

    private static int run() {
        String mode = requiredEnvironment("DURABLE_MODE");
        String applicationName = requiredEnvironment("DURABLE_APPLICATION_NAME");
        JsonObject config = new JsonObject(requiredEnvironment("DURABLE_CONFIG"));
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
            serveCommands(mode, application.delayedJobService(), application.pool());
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
        boolean ready = false;
        boolean processFailed = false;
        boolean cleanupFailed = false;
        try {
            vertx = Vertx.vertx();
            PgConnectOptions connectOptions = newConnectOptions(applicationName);
            pool = PgBuilder.pool()
                    .with(new PoolOptions().setMaxSize(8))
                    .connectingTo(connectOptions)
                    .using(vertx)
                    .build();
            RelayApplication application = DaggerDurableNode_RelayApplication.builder()
                    .vertxModule(new VertxModule(vertx, config))
                    .relayInfrastructure(new RelayInfrastructure(pool, connectOptions))
                    .relayDestinationModule(new RelayDestinationModule(destination))
                    .build();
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
            serveRelayCommands(mode, application);
        } catch (Throwable failure) {
            processFailed = ready;
            emit(ready ? "PROCESS_FAILED|" + failure.getClass().getName() : startupFailureMarker(failure, config));
        } finally {
            cleanupFailed = shutdown(handle, pool, vertx, ready);
        }
        return processFailed || cleanupFailed ? 1 : 0;
    }

    private static void serveRelayCommands(String mode, RelayApplication application) throws Exception {
        Map<String, Promise<Void>> pendingCommits = new ConcurrentHashMap<>();
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String command;
            while ((command = input.readLine()) != null) {
                if (command.equals("STOP")) {
                    return;
                }
                String[] parts = command.split("\\|", -1);
                if (parts[0].equals("CHECK_RECEIPT") && parts.length == 2) {
                    boolean received =
                            application.billingProbe().withoutContext().contains(parts[1]);
                    emit("RECEIPT|" + parts[1] + "|" + received);
                    continue;
                }
                if (!mode.equals("api")) {
                    emit("COMMAND_REJECTED");
                    continue;
                }
                if (parts[0].equals("PUBLISH_PENDING") && parts.length == 4) {
                    beginOutboxPublish(application, pendingCommits, parts[1], parts[2], parts[3]);
                    continue;
                }
                if (parts[0].equals("COMMIT") && parts.length == 2) {
                    Promise<Void> pending = pendingCommits.get(parts[1]);
                    if (pending == null) {
                        emit("PUBLISH_FAILED|" + parts[1]);
                    } else {
                        pending.complete();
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
    }

    private static void beginOutboxPublish(
            RelayApplication application,
            Map<String, Promise<Void>> pendingCommits,
            String aggregateId,
            String destination,
            String scopeKey) {
        Promise<Void> gate = Promise.promise();
        Future<OutboxAdmission> transaction = application.pool().withTransaction(connection -> connection
                .preparedQuery("INSERT INTO durable_business_rows (id, destination) VALUES ($1, $2)")
                .execute(Tuple.of(aggregateId, destination))
                .compose(ignored -> application
                        .outboxService()
                        .publish(connection, outboxEntry(aggregateId, destination, scopeKey, null)))
                .compose(admission -> {
                    pendingCommits.put(aggregateId, gate);
                    emit("PUBLISH_PENDING|" + aggregateId + "|" + admission.entryId());
                    return gate.future().map(admission);
                }));
        transaction.onComplete(result -> {
            pendingCommits.remove(aggregateId);
            if (result.succeeded()) {
                emit("PUBLISH_COMMITTED|" + aggregateId + "|" + result.result().entryId());
            } else {
                emit("PUBLISH_FAILED|" + aggregateId);
            }
        });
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
        PgConnectOptions options = new PgConnectOptions()
                .setHost(requiredEnvironment("DURABLE_DB_HOST"))
                .setPort(Integer.parseInt(requiredEnvironment("DURABLE_DB_PORT")))
                .setDatabase(requiredEnvironment("DURABLE_DB_NAME"))
                .setUser(requiredEnvironment("DURABLE_DB_USER"))
                .setPassword(requiredEnvironment("DURABLE_DB_PASSWORD"));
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

    private static void serveCommands(String mode, DelayedJobService service, Pool pool) throws Exception {
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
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
                if (parts.length != 3 || !parts[0].equals("ENQUEUE")) {
                    emit("COMMAND_REJECTED");
                    continue;
                }
                Receipt payload = new Receipt(parts[1]);
                try {
                    DelayedJob job = DelayedJob.builder()
                            .handler(HANDLER)
                            .payload(payload)
                            .queue(parts[2])
                            .maxAttempts(1)
                            .build();
                    var executionId = await(pool.withTransaction(connection -> service.enqueue(job, connection)));
                    emit("ENQUEUED|" + parts[1] + "|" + executionId);
                } catch (Throwable failure) {
                    emit("COMMAND_FAILED|" + failure.getClass().getName());
                }
            }
        }
    }

    private static Pool newPool(Vertx vertx, String applicationName) {
        PgConnectOptions options = newConnectOptions(applicationName);
        return PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(5))
                .connectingTo(options)
                .using(vertx)
                .build();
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
        return "STARTUP_FAILED|" + failure.getClass().getName();
    }

    private static String malformedSwitchValue(JsonObject config) {
        JsonObject delayed = config.getJsonObject("delayedJob");
        JsonObject poller = delayed == null ? null : delayed.getJsonObject("poller");
        if (poller != null && poller.getValue("enabled") instanceof JsonObject enabled) {
            return enabled.getString("marker");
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
