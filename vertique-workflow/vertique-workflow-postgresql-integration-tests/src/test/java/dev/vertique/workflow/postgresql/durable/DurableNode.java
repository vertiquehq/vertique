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
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.job.JobContext;
import dev.vertique.job.JobNodeId;
import dev.vertique.job.delayed.DelayedJob;
import dev.vertique.job.delayed.DelayedJobClient;
import dev.vertique.job.delayed.DelayedJobContract;
import dev.vertique.job.delayed.DelayedJobExecutor;
import dev.vertique.job.delayed.DelayedJobPoller;
import dev.vertique.job.delayed.DelayedJobService;
import dev.vertique.job.delayed.config.DelayedJobQueueConfig;
import dev.vertique.job.delayed.dagger.DelayedJobModule;
import dev.vertique.job.delayed.dagger.DelayedJobs;
import dev.vertique.services.DispatchModule;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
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
import java.util.Set;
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
        }
        return processFailed || cleanupFailed ? 1 : 0;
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
        PgConnectOptions options = new PgConnectOptions()
                .setHost(requiredEnvironment("DURABLE_DB_HOST"))
                .setPort(Integer.parseInt(requiredEnvironment("DURABLE_DB_PORT")))
                .setDatabase(requiredEnvironment("DURABLE_DB_NAME"))
                .setUser(requiredEnvironment("DURABLE_DB_USER"))
                .setPassword(requiredEnvironment("DURABLE_DB_PASSWORD"));
        options.addProperty("application_name", applicationName);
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
        String rejectedValue = malformedPollerValue(config);
        if (configurationFailure != null) {
            if (containsMessage(failure, rejectedValue)) {
                return "STARTUP_FAILED|" + configurationFailure.getClass().getName() + "|REJECTED_VALUE_ECHO";
            }
            String path = configurationPath(configurationFailure);
            if (path != null) {
                return "STARTUP_FAILED|" + configurationFailure.getClass().getName() + "|" + path + "|VALUE_NOT_ECHOED";
            }
        }
        return "STARTUP_FAILED|" + failure.getClass().getName();
    }

    private static String malformedPollerValue(JsonObject config) {
        JsonObject poller = config.getJsonObject("delayedJob");
        poller = poller == null ? null : poller.getJsonObject("poller");
        if (poller == null || !(poller.getValue("enabled") instanceof JsonObject enabled)) {
            return null;
        }
        return enabled.getString("marker");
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
            if (candidate.getMessage().contains("delayedJob.poller.enabled")) {
                return "delayedJob.poller.enabled";
            }
            if (candidate.getMessage().contains("delayedJob.poller")) {
                return "delayedJob.poller";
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
