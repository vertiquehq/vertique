// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.durable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.testing.compile.Compilation;
import com.google.testing.compile.Compiler;
import com.google.testing.compile.JavaFileObjects;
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
import dev.vertique.core.VertxModule;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.core.lifecycle.CoreLifecycleStepsModule;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.delayedjob.TransactionalDelayedJobPublisher;
import dev.vertique.inboxoutbox.delayedjob.TransactionalMessagingDelayedJobModule;
import dev.vertique.inboxoutbox.postgresql.TransactionalMessagingPostgresqlModule;
import dev.vertique.inboxoutbox.services.TransactionalMessagingServiceModule;
import dev.vertique.inboxoutbox.services.TransactionalServiceClientFactory;
import dev.vertique.job.JobContext;
import dev.vertique.job.cron.CronJobRegistrar;
import dev.vertique.job.cron.CronScheduler;
import dev.vertique.job.cron.dagger.CronPersistenceMarker;
import dev.vertique.job.cron.dagger.CronPersistenceModule;
import dev.vertique.job.delayed.DelayedJob;
import dev.vertique.job.delayed.DelayedJobClient;
import dev.vertique.job.delayed.DelayedJobContract;
import dev.vertique.job.delayed.DelayedJobExecutor;
import dev.vertique.job.delayed.DelayedJobHandlerMethod;
import dev.vertique.job.delayed.DelayedJobHandlerRegistrar;
import dev.vertique.job.delayed.DelayedJobService;
import dev.vertique.job.delayed.dagger.DelayedJobModule;
import dev.vertique.job.delayed.dagger.DelayedJobs;
import dev.vertique.services.DispatchModule;
import dev.vertique.services.ServiceContract;
import dev.vertique.services.ServiceContractContributor;
import dev.vertique.services.ServiceContractEntries;
import dev.vertique.services.ServiceContractRegistry;
import dev.vertique.services.ServiceOperation;
import dev.vertique.services.Services;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.tools.Diagnostic;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/** Verifies that consumer exclusion preserves delayed and outbox writer validation. */
@ExtendWith({DatabaseExtension.class, io.vertx.junit5.VertxExtension.class})
@Timeout(value = 150, unit = TimeUnit.SECONDS)
@DisplayName("Durable writer validation")
public class WriterValidationIT {

    private static final Duration CHILD_TIMEOUT = Duration.ofSeconds(12);
    private static final String JOB_HISTORY = "flyway_writer_validation_job_history";
    private static final String OUTBOX_HISTORY = "flyway_writer_validation_outbox_history";

    static final PostgresContainer database =
            new PostgresContainer("postgres:16-alpine").withDatabaseName("durable_writer_validation_it");

    @BeforeAll
    static void migrate() throws Exception {
        migrate("classpath:db/migration/job", JOB_HISTORY);
        migrate("classpath:db/migration/inbox-outbox", OUTBOX_HISTORY);
        try (Connection connection =
                        DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "CREATE TABLE durable_business_rows (id VARCHAR(255) PRIMARY KEY, destination VARCHAR(255) NOT NULL)");
        }
    }

    @Test
    @DisplayName("invalid queue configuration still fails while local polling is disabled")
    void validatesQueuesWhenIdle(Vertx vertx) throws Exception {
        JsonObject config = new JsonObject()
                .put(
                        "delayedJob",
                        new JsonObject()
                                .put("poller", new JsonObject().put("enabled", false))
                                .put("queues", new JsonObject().put("red", new JsonObject().put("instances", 0))));

        WriterGraph graph = DaggerWriterValidationIT_ApiGraph.builder()
                .vertxModule(new VertxModule(vertx, config))
                .infrastructure(new WriterInfrastructure(mock(Pool.class), new PgConnectOptions()))
                .build();
        // Given local polling is disabled and red has zero instances
        // When the generated graph collects deployment descriptors
        // Then validation still identifies the invalid queue setting
        assertThatThrownBy(graph::deployments)
                .isInstanceOf(ConfigurationException.class)
                .hasMessageContaining("red")
                .hasMessageContaining("instances");

        try (DurableProcesses processes = new DurableProcesses(database)) {
            // And the same invalid queue reaches a child application with local polling excluded
            DurableProcesses.Child api = processes.start("api", "writer-invalid-queue", config, false);

            // When startup collects the deployment graph
            // Then configuration fails before a poller can be deployed
            assertThat(api.statusLine())
                    .startsWith("STARTUP_FAILED|")
                    .contains(ConfigurationException.class.getSimpleName())
                    .contains("DelayedJobQueueConfig#validate");
            api.awaitExit(Duration.ofSeconds(5));
        }
    }

    @Test
    @DisplayName("an API rejects a handler registered only by its worker and commits no job row")
    void rejectsUnknownLocalHandler() throws Exception {
        String suffix = UUID.randomUUID().toString();
        String businessId = "writer-unknown-business-" + suffix;
        String jobId = "writer-unknown-job-" + suffix;

        try (WriterChildProcess worker = WriterChildProcess.start(database, "worker");
                WriterChildProcess api = WriterChildProcess.start(database, "api")) {
            // Given W uses normal defaults and registers handlers while A has both consumers disabled
            assertThat(worker.readyLine())
                    .contains("delayed-job-poller-default", "outbox-relay")
                    .contains("pollers=1", "relays=1", "handlers=archive,writer-receipt")
                    .contains("service=true");
            assertThat(api.readyLine()).contains("pollers=0").contains("relays=0");

            // When A catches the rejection inside a transaction and commits an unrelated business row
            String result = api.command("UNKNOWN|" + businessId + "|" + jobId, "UNKNOWN_RESULT|");

            // Then archive is rejected locally and the committed transaction has no archive job row
            assertThat(result).contains("REJECTED|java.lang.IllegalArgumentException|handler=archive");
            assertThat(businessRowCount(businessId)).isEqualTo(1);
            assertThat(jobRowCount(jobId, "archive")).isZero();
        }
    }

    @Test
    @DisplayName("outbox composition requires persistent cron with relay exclusion")
    void requiresPersistentCronAtCompileTime() {
        // Given one full component shape that requests both deployments and compose validators
        Compilation withoutCron = compileCronGraph("MissingCronGraph", "");
        Compilation withInMemoryCron =
                compileCronGraph("InMemoryCronGraph", "dev.vertique.job.cron.dagger.CronModule.class,");
        Compilation withPersistentCron =
                compileCronGraph("PersistentCronGraph", "dev.vertique.job.cron.dagger.CronPersistenceModule.class,");

        // When the real Dagger processor validates absent, in-memory, and persistent cron variants
        List<String> missingErrors = errors(withoutCron);
        List<String> inMemoryErrors = errors(withInMemoryCron);
        List<String> persistentErrors = errors(withPersistentCron);

        // Then only persistent cron satisfies the compose validator's marker binding
        assertThat(withoutCron.status()).isEqualTo(Compilation.Status.FAILURE);
        assertOnlyMissingBindings(
                missingErrors,
                Set.of(
                        CronJobRegistrar.class.getName(),
                        CronScheduler.class.getName(),
                        CronPersistenceMarker.class.getName()));
        assertThat(withInMemoryCron.status()).isEqualTo(Compilation.Status.FAILURE);
        assertOnlyMissingBindings(inMemoryErrors, Set.of(CronPersistenceMarker.class.getName()));
        assertThat(withPersistentCron.status())
                .as("Persistent cron graph compilation errors: %s", persistentErrors)
                .isEqualTo(Compilation.Status.SUCCESS);
        assertThat(persistentErrors).isEmpty();
    }

    @Test
    @DisplayName("typed delayed and service targets resolve locally before any outbox insert")
    void resolvesTypedTargetsLocally() throws Exception {
        String suffix = UUID.randomUUID().toString();
        String businessId = "writer-unresolved-business-" + suffix;
        String marker = "writer-target-" + suffix;

        try (WriterChildProcess worker = WriterChildProcess.start(database, "worker");
                WriterChildProcess api = WriterChildProcess.start(database, "api");
                WriterChildProcess mappedApi = WriterChildProcess.start(database, "mapped-api")) {
            // Given W is fully available, A has no local mappings, and a separate A has valid mappings
            assertThat(worker.readyLine())
                    .contains("delayed-job-poller-default", "outbox-relay")
                    .contains("pollers=1", "relays=1", "handlers=archive,writer-receipt")
                    .contains("service=true");
            assertThat(api.readyLine()).contains("pollers=0").contains("relays=0");
            assertThat(mappedApi.readyLine())
                    .contains("pollers=0", "relays=0", "handlers=archive,writer-receipt", "service=true");
            long before = outboxRowCount();

            // When A attempts both typed writes and catches each local resolution failure
            String missing = api.command("UNRESOLVED|" + businessId + "|" + marker, "UNRESOLVED_RESULT|");

            // Then both fail before insertion, while A's unrelated business row commits
            assertThat(missing)
                    .contains("DELAYED_REJECTED|java.lang.IllegalArgumentException")
                    .contains("SERVICE_REJECTED|java.lang.IllegalArgumentException");
            assertThat(businessRowCount(businessId)).isEqualTo(1);
            assertThat(outboxRowCount()).isEqualTo(before);

            // And a mapped A writes valid targets while W is available, preserving the scheduling snapshot
            String valid = mappedApi.command("VALID|" + marker, "VALID_RESULT|");
            long delayedEntryId = Long.parseLong(valid.substring("VALID_RESULT|".length()));
            DelayedSnapshot snapshot = delayedSnapshot(delayedEntryId);
            assertThat(snapshot.destinationType()).isEqualTo("DELAYED_JOB");
            assertThat(snapshot.destination()).isEqualTo("writer-receipt");
            assertThat(snapshot.queue()).isEqualTo("blue");
            assertThat(snapshot.priority()).isEqualTo(17);
            assertThat(snapshot.maxAttempts()).isEqualTo(8);
            assertThat(serviceRowCount(marker)).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("duplicate destination handlers remain invalid when the relay is excluded")
    void rejectsDuplicateDestinations(Vertx vertx) {
        OutboxDestinationHandler first = handler("red", ClaimScope.all());
        OutboxDestinationHandler second = handler("red", ClaimScope.all());
        RelayValidationGraph graph = relayValidationGraph(vertx, Set.of(first, second));

        // Given two local handlers for red and a disabled relay
        // When deployment descriptors are collected
        // Then duplicate handler validation still fails before relay exclusion
        assertThatThrownBy(graph::deployments)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("red");
    }

    @Test
    @DisplayName("null claim scope remains invalid when the relay is excluded")
    void rejectsNullClaimScope(Vertx vertx) {
        RelayValidationGraph graph = relayValidationGraph(vertx, Set.of(handler("red", null)));

        // Given a red destination handler with no claim scope and a disabled relay
        // When deployment descriptors are collected
        // Then capability derivation names red and fails before relay exclusion
        assertThatThrownBy(graph::deployments)
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("red");
    }

    @Test
    @DisplayName("disabled descriptor collection stays lazy until writer construction scans handlers")
    void scansWhenConstructingWriter(Vertx vertx) {
        JsonObject config = new JsonObject()
                .put("delayedJob", new JsonObject().put("poller", new JsonObject().put("enabled", false)));
        DelayedOnlyGraph graph = DaggerWriterValidationIT_DelayedOnlyGraph.builder()
                .vertxModule(new VertxModule(vertx, config))
                .infrastructure(new WriterInfrastructure(mock(Pool.class), new PgConnectOptions()))
                .build();

        // Given two distinct service operations declare the same delayed handler name
        // When polling is disabled and deployment descriptors are collected
        Set<VerticleDeployment> deployments = graph.deployments();

        // Then descriptor collection does not force the lazy scan, but writer construction does
        assertThat(deployments).noneMatch(deployment -> deployment.name().startsWith("delayed-job-poller-"));
        assertThatThrownBy(graph::delayedJobService)
                .isInstanceOf(dev.vertique.job.delayed.exception.DelayedJobRegistrationException.class)
                .hasMessageContaining("archive");
    }

    private static void migrate(String location, String historyTable) {
        Flyway.configure()
                .dataSource(database.jdbcUrl(), database.username(), database.password())
                .locations(location)
                .table(historyTable)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    private static RelayValidationGraph relayValidationGraph(Vertx vertx, Set<OutboxDestinationHandler> handlers) {
        JsonObject config = new JsonObject()
                .put("inboxOutbox", new JsonObject().put("relay", new JsonObject().put("enabled", false)));
        return DaggerWriterValidationIT_RelayValidationGraph.builder()
                .vertxModule(new VertxModule(vertx, config))
                .infrastructure(new WriterInfrastructure(mock(Pool.class), new PgConnectOptions()))
                .handlersModule(new HandlersModule(handlers))
                .build();
    }

    private static OutboxDestinationHandler handler(String type, ClaimScope scope) {
        OutboxDestinationHandler handler = mock(OutboxDestinationHandler.class);
        when(handler.destinationType()).thenReturn(DestinationType.of(type));
        when(handler.claimScope()).thenReturn(scope);
        return handler;
    }

    private static Compilation compileCronGraph(String componentName, String cronModule) {
        String source = """
                package dev.vertique.workflow.postgresql.durable;
                @dagger.Component(modules = {
                    dev.vertique.core.VertxModule.class,
                    dev.vertique.config.parser.ConfigParsingModule.class,
                    dev.vertique.services.DispatchModule.class,
                    dev.vertique.job.delayed.dagger.DelayedJobModule.class,
                    dev.vertique.inboxoutbox.postgresql.TransactionalMessagingPostgresqlModule.class,
                    dev.vertique.inboxoutbox.services.TransactionalMessagingServiceModule.class,
                    dev.vertique.inboxoutbox.delayedjob.TransactionalMessagingDelayedJobModule.class,
                    WriterValidationIT.CompileInfrastructure.class,
                    %s
                })
                @jakarta.inject.Singleton
                interface %s {
                    java.util.Set<dev.vertique.deploy.VerticleDeployment> deployments();
                    java.util.Set<dev.vertique.core.lifecycle.ComposeValidator> composeValidators();
                    @dagger.Component.Builder
                    interface Builder {
                        Builder vertxModule(dev.vertique.core.VertxModule module);
                        %s build();
                    }
                }
                """.formatted(cronModule, componentName, componentName);
        return Compiler.javac()
                .withProcessors(new dagger.internal.codegen.ComponentProcessor())
                .withOptions("--release", "21")
                .compile(JavaFileObjects.forSourceString(
                        "dev.vertique.workflow.postgresql.durable." + componentName, source));
    }

    private static List<String> errors(Compilation compilation) {
        return compilation.diagnostics().stream()
                .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                .map(diagnostic -> diagnostic.getMessage(null))
                .toList();
    }

    private static void assertOnlyMissingBindings(List<String> diagnostics, Set<String> expectedTypes) {
        String prefix = "[Dagger/MissingBinding] ";
        assertThat(diagnostics).isNotEmpty().allSatisfy(message -> {
            assertThat(message).startsWith(prefix).contains("InboxOutboxPostgresqlComposeValidator");
            String missingType = message.substring(prefix.length()).split("\\s", 2)[0];
            assertThat(expectedTypes).contains(missingType);
        });
        assertThat(diagnostics.stream()
                        .map(message -> message.substring(prefix.length()).split("\\s", 2)[0])
                        .collect(Collectors.toSet()))
                .containsExactlyInAnyOrderElementsOf(expectedTypes);
    }

    private static long businessRowCount(String id) throws Exception {
        try (Connection connection = observerConnection();
                PreparedStatement query =
                        connection.prepareStatement("SELECT count(*) FROM durable_business_rows WHERE id = ?")) {
            query.setString(1, id);
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private static long jobRowCount(String jobId, String handler) throws Exception {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT count(*) FROM job_executions WHERE job_id = ? AND handler = ?")) {
            query.setString(1, jobId);
            query.setString(2, handler);
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private static long outboxRowCount() throws Exception {
        try (Connection connection = observerConnection();
                Statement query = connection.createStatement();
                ResultSet result = query.executeQuery("SELECT count(*) FROM outbox")) {
            result.next();
            return result.getLong(1);
        }
    }

    private static long serviceRowCount(String marker) throws Exception {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT count(*) FROM outbox WHERE payload @> ?::jsonb AND destination_type = 'SERVICE'")) {
            query.setString(1, new JsonObject().put("ref", marker).encode());
            try (ResultSet result = query.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private static DelayedSnapshot delayedSnapshot(long id) throws Exception {
        try (Connection connection = observerConnection();
                PreparedStatement query = connection.prepareStatement(
                        "SELECT destination_type, destination, metadata #>> '{delivery,delayedJob,queue}', "
                                + "(metadata #>> '{delivery,delayedJob,priority}')::INTEGER, "
                                + "(metadata #>> '{delivery,delayedJob,maxAttempts}')::INTEGER "
                                + "FROM outbox WHERE id = ?")) {
            query.setLong(1, id);
            try (ResultSet result = query.executeQuery()) {
                assertThat(result.next()).isTrue();
                return new DelayedSnapshot(
                        result.getString(1),
                        result.getString(2),
                        result.getString(3),
                        result.getInt(4),
                        result.getInt(5));
            }
        }
    }

    private static Connection observerConnection() throws Exception {
        return DriverManager.getConnection(database.jdbcUrl(), database.username(), database.password());
    }

    private static JsonObject childConfig() {
        return new JsonObject()
                .put("delayedJob", new JsonObject().put("poller", new JsonObject().put("enabled", false)))
                .put("inboxOutbox", new JsonObject().put("relay", new JsonObject().put("enabled", false)));
    }

    private static JsonObject childConfig(String role) {
        if (role.equals("worker")) {
            return new JsonObject();
        }
        if (role.equals("api") || role.equals("mapped-api")) {
            return childConfig();
        }
        throw new IllegalArgumentException("Unknown writer validation child role: " + role);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static <T> T await(Future<T> future, Duration timeout) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static void emit(PrintStream controlOutput, String line) {
        controlOutput.println(line);
        controlOutput.flush();
    }

    private record DelayedSnapshot(
            String destinationType, String destination, String queue, int priority, int maxAttempts) {}

    @ServiceContract(namespace = "writer-validation", value = "writer")
    interface WriterService {
        @ServiceOperation("send")
        Future<Void> send(WriterMessage message);
    }

    record WriterMessage(String ref) {}

    @DelayedJobContract(name = "archive")
    interface ArchiveClient extends DelayedJobClient<ArchivePayload> {}

    record ArchivePayload(String ref) {}

    static final class ArchiveExecutor implements DelayedJobExecutor<ArchivePayload, ArchiveClient> {
        @Override
        public Future<Void> execute(ArchivePayload payload, JobContext context) {
            return Future.succeededFuture();
        }
    }

    @DelayedJobContract(name = "writer-receipt", queue = "blue", priority = 17, maxAttempts = 8)
    interface WriterReceiptClient extends DelayedJobClient<WriterReceipt> {}

    record WriterReceipt(String receiptId) {}

    static final class WriterReceiptExecutor implements DelayedJobExecutor<WriterReceipt, WriterReceiptClient> {
        @Override
        public Future<Void> execute(WriterReceipt payload, JobContext context) {
            return Future.succeededFuture();
        }
    }

    static final class WriterServiceEndpoint implements WriterService {
        @Override
        public Future<Void> send(WriterMessage message) {
            return Future.succeededFuture();
        }
    }

    private static final class WriterServiceContributor implements ServiceContractContributor {
        private static final Method SEND = sendMethod();

        @Override
        public List<dev.vertique.services.ServiceContractRegistry.ContractEntry<?>> contribute(JsonObject config) {
            return List.of(ServiceContractEntries.deployable()
                    .contract(WriterService.class)
                    .serviceInstance(new WriterServiceEndpoint())
                    .namespace("writer-validation")
                    .name("writer")
                    .operation("send")
                    .method(SEND)
                    .payloadType(WriterMessage.class)
                    .returnType(Void.class)
                    .param(
                            "message",
                            dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource.PAYLOAD,
                            WriterMessage.class)
                    .done()
                    .deploymentOptions(config, "services", "writer")
                    .build());
        }

        private static Method sendMethod() {
            try {
                return WriterService.class.getMethod("send", WriterMessage.class);
            } catch (NoSuchMethodException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }

    @Module
    static final class WriterJobsModule {
        @Provides
        @IntoSet
        @DelayedJobs
        static Object archiveExecutor() {
            return new ArchiveExecutor();
        }

        @Provides
        @IntoSet
        @DelayedJobs
        static Object writerReceiptExecutor() {
            return new WriterReceiptExecutor();
        }
    }

    @Module
    static final class WriterServiceModule {
        @Provides
        @IntoSet
        static ServiceContractContributor writerService() {
            return new WriterServiceContributor();
        }
    }

    @Module
    static final class WriterInfrastructure {
        private final Pool pool;
        private final PgConnectOptions connectOptions;

        WriterInfrastructure(Pool pool, PgConnectOptions connectOptions) {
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

    @Module
    static final class CompileInfrastructure {
        @Provides
        @Singleton
        static Pool pool() {
            return mock(Pool.class);
        }

        @Provides
        @Singleton
        static PgConnectOptions connectOptions() {
            return new PgConnectOptions();
        }

        @Provides
        @Singleton
        static PgDbExceptionMapper pgDbExceptionMapper() {
            return new PgDbExceptionMapper();
        }
    }

    @Module
    static final class HandlersModule {
        private final Set<OutboxDestinationHandler> handlers;

        HandlersModule(Set<OutboxDestinationHandler> handlers) {
            this.handlers = Set.copyOf(handlers);
        }

        @Provides
        @ElementsIntoSet
        Set<OutboxDestinationHandler> handlers() {
            return handlers;
        }
    }

    interface WriterGraph extends VertiqueApplicationComponent {
        Set<VerticleDeployment> deployments();

        DelayedJobService delayedJobService();

        DelayedJobHandlerRegistrar delayedJobHandlerRegistrar();

        TransactionalDelayedJobPublisher delayedJobPublisher();

        TransactionalServiceClientFactory serviceClientFactory();

        ServiceContractRegistry serviceContractRegistry();

        Pool pool();
    }

    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                ConfigParsingModule.class,
                CoreLifecycleStepsModule.class,
                DispatchModule.class,
                DelayedJobModule.class,
                TransactionalMessagingPostgresqlModule.class,
                TransactionalMessagingServiceModule.class,
                TransactionalMessagingDelayedJobModule.class,
                CronPersistenceModule.class,
                WriterInfrastructure.class
            })
    interface ApiGraph extends WriterGraph {
        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(WriterInfrastructure module);

            ApiGraph build();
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
                WriterJobsModule.class,
                TransactionalMessagingPostgresqlModule.class,
                TransactionalMessagingServiceModule.class,
                TransactionalMessagingDelayedJobModule.class,
                CronPersistenceModule.class,
                WriterServiceModule.class,
                WriterInfrastructure.class
            })
    interface WorkerGraph extends WriterGraph {
        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(WriterInfrastructure module);

            WorkerGraph build();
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
                TransactionalMessagingPostgresqlModule.class,
                TransactionalMessagingServiceModule.class,
                TransactionalMessagingDelayedJobModule.class,
                CronPersistenceModule.class,
                WriterInfrastructure.class,
                HandlersModule.class
            })
    interface RelayValidationGraph {
        Set<VerticleDeployment> deployments();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(WriterInfrastructure module);

            Builder handlersModule(HandlersModule module);

            RelayValidationGraph build();
        }
    }

    @ServiceContract("archive-one")
    interface ArchiveServiceOne {
        @ServiceOperation("archive")
        Future<Void> archive(ArchivePayload payload);
    }

    @ServiceContract("archive-two")
    interface ArchiveServiceTwo {
        @ServiceOperation("archive")
        Future<Void> archive(ArchivePayload payload);
    }

    static final class ArchiveServiceOneImpl implements ArchiveServiceOne {
        @Override
        @DelayedJobHandlerMethod("archive")
        public Future<Void> archive(ArchivePayload payload) {
            return Future.succeededFuture();
        }
    }

    static final class ArchiveServiceTwoImpl implements ArchiveServiceTwo {
        @Override
        @DelayedJobHandlerMethod("archive")
        public Future<Void> archive(ArchivePayload payload) {
            return Future.succeededFuture();
        }
    }

    @Module
    static final class DuplicateArchiveHandlersModule {
        @Provides
        @IntoSet
        @Services
        static Object archiveOne() {
            return new ArchiveServiceOneImpl();
        }

        @Provides
        @IntoSet
        @Services
        static Object archiveTwo() {
            return new ArchiveServiceTwoImpl();
        }
    }

    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                ConfigParsingModule.class,
                DispatchModule.class,
                DelayedJobModule.class,
                DuplicateArchiveHandlersModule.class,
                WriterInfrastructure.class
            })
    interface DelayedOnlyGraph {
        Set<VerticleDeployment> deployments();

        DelayedJobService delayedJobService();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(WriterInfrastructure module);

            DelayedOnlyGraph build();
        }
    }

    /** A child JVM with a bootstrapped Dagger graph and a real PostgreSQL pool for writer assertions. */
    public static final class WriterNodeMain {
        private WriterNodeMain() {}

        public static void main(String[] args) {
            PrintStream controlOutput = System.out;
            System.setOut(System.err);
            String role = args[0];
            BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            Vertx vertx = null;
            Pool pool = null;
            VertiqueApplicationHandle<WriterGraph> handle = null;
            boolean ready = false;
            boolean stopRequested = false;
            boolean failed = false;
            try {
                JsonObject database = readBootstrap(input);
                vertx = Vertx.vertx();
                PgConnectOptions connectOptions = new PgConnectOptions()
                        .setHost(database.getString("host"))
                        .setPort(database.getInteger("port"))
                        .setDatabase(database.getString("database"))
                        .setUser(database.getString("user"))
                        .setPassword(database.getString("password"));
                connectOptions.addProperty(
                        "application_name",
                        "writer-validation-" + role + "-"
                                + ProcessHandle.current().pid());
                pool = PgBuilder.pool()
                        .with(new PoolOptions().setMaxSize(4))
                        .connectingTo(connectOptions)
                        .using(vertx)
                        .build();
                WriterInfrastructure infrastructure = new WriterInfrastructure(pool, connectOptions);
                JsonObject config = childConfig(role);
                VertxModule vertxModule = new VertxModule(vertx, config);
                WriterGraph graph = role.equals("worker") || role.equals("mapped-api")
                        ? DaggerWriterValidationIT_WorkerGraph.builder()
                                .vertxModule(vertxModule)
                                .infrastructure(infrastructure)
                                .build()
                        : DaggerWriterValidationIT_ApiGraph.builder()
                                .vertxModule(vertxModule)
                                .infrastructure(infrastructure)
                                .build();
                Set<VerticleDeployment> deployments = graph.deployments();
                handle = await(VertiqueApplicationBootstrap.start(VertiqueRuntime.of(vertx, config), ignored -> graph));
                String handlers = graph.delayedJobHandlerRegistrar().handlerAddresses().keySet().stream()
                        .sorted()
                        .collect(Collectors.joining(","));
                boolean serviceRegistered = graph.serviceContractRegistry().entries().stream()
                        .anyMatch(entry -> entry.contract().equals(WriterService.class));
                long pollers = deployments.stream()
                        .filter(deployment -> deployment.name().startsWith("delayed-job-poller-"))
                        .count();
                long relays = deployments.stream()
                        .filter(deployment -> deployment.name().equals("outbox-relay"))
                        .count();
                String deploymentNames = deployments.stream()
                        .map(VerticleDeployment::name)
                        .sorted()
                        .collect(Collectors.joining(","));
                emit(
                        controlOutput,
                        "READY|" + role + "|pollers=" + pollers + "|relays=" + relays + "|deployments="
                                + deploymentNames + "|handlers=" + handlers + "|service=" + serviceRegistered);
                ready = true;

                String line;
                while ((line = input.readLine()) != null) {
                    if (line.equals("STOP")) {
                        stopRequested = true;
                        break;
                    }
                    String[] parts = line.split("\\|", -1);
                    if (parts[0].equals("UNKNOWN") && parts.length == 3) {
                        String result = unknownHandler(graph, parts[1], parts[2]);
                        emit(controlOutput, "UNKNOWN_RESULT|" + result);
                    } else if (parts[0].equals("UNRESOLVED") && parts.length == 3) {
                        String result = unresolvedTargets(graph, parts[1], parts[2]);
                        emit(controlOutput, "UNRESOLVED_RESULT|" + result);
                    } else if (parts[0].equals("VALID") && parts.length == 2) {
                        long delayedId = publishValidTargets(graph, parts[1]);
                        emit(controlOutput, "VALID_RESULT|" + delayedId);
                    } else {
                        emit(controlOutput, "COMMAND_REJECTED");
                    }
                }
                if (!stopRequested) {
                    failed = true;
                    emit(controlOutput, "CHILD_FAILED|stop-not-requested");
                }
            } catch (Throwable failure) {
                failed = true;
                emit(controlOutput, "CHILD_FAILED|" + failure.getClass().getName());
            } finally {
                boolean cleanupFailed = false;
                if (handle != null) {
                    try {
                        await(handle.shutdown(), Duration.ofSeconds(5));
                    } catch (Throwable ignored) {
                        cleanupFailed = true;
                    }
                }
                if (pool != null) {
                    try {
                        await(pool.close(), Duration.ofSeconds(5));
                    } catch (Throwable ignored) {
                        cleanupFailed = true;
                    }
                }
                if (vertx != null) {
                    try {
                        await(vertx.close(), Duration.ofSeconds(5));
                    } catch (Throwable ignored) {
                        cleanupFailed = true;
                    }
                }
                try {
                    input.close();
                } catch (IOException ignored) {
                    cleanupFailed = true;
                }
                if (cleanupFailed) {
                    failed = true;
                    emit(controlOutput, "CLEANUP_FAILED");
                } else if (ready && stopRequested && !failed) {
                    emit(controlOutput, "STOPPED");
                }
            }
            if (failed) {
                System.exit(1);
            }
        }

        private static JsonObject readBootstrap(BufferedReader input) throws IOException {
            String line = input.readLine();
            if (line == null || !line.startsWith("BOOTSTRAP|")) {
                throw new IllegalStateException("Missing writer validation bootstrap frame");
            }
            JsonObject database = new JsonObject(line.substring("BOOTSTRAP|".length()));
            for (String required : List.of("host", "port", "database", "user", "password")) {
                if (database.getValue(required) == null) {
                    throw new IllegalStateException("Missing writer validation bootstrap setting " + required);
                }
            }
            return database;
        }

        private static String unknownHandler(WriterGraph graph, String businessId, String jobId) throws Exception {
            return await(graph.pool().withTransaction(connection -> connection
                    .preparedQuery("INSERT INTO durable_business_rows (id, destination) VALUES ($1, $2)")
                    .execute(Tuple.of(businessId, "unknown-handler"))
                    .compose(ignored -> graph.delayedJobService()
                            .enqueue(
                                    DelayedJob.builder()
                                            .handler("archive")
                                            .jobId(jobId)
                                            .payload(new ArchivePayload(businessId))
                                            .build(),
                                    connection)
                            .map(id -> "ACCEPTED|" + id)
                            .recover(failure -> Future.succeededFuture(
                                    "REJECTED|" + failure.getClass().getName() + "|handler=archive")))));
        }

        private static String unresolvedTargets(WriterGraph graph, String businessId, String marker) throws Exception {
            return await(graph.pool().withTransaction(connection -> connection
                    .preparedQuery("INSERT INTO durable_business_rows (id, destination) VALUES ($1, $2)")
                    .execute(Tuple.of(businessId, "unresolved-targets"))
                    .compose(ignored -> attempt("DELAYED", () -> graph.delayedJobPublisher()
                            .publish(WriterReceiptClient.class, new WriterReceipt(marker), connection)))
                    .compose(delayed -> attempt("SERVICE", () -> graph.serviceClientFactory()
                                    .create(WriterService.class, connection)
                                    .send(new WriterMessage(marker)))
                            .map(service -> delayed + "|" + service))));
        }

        private static long publishValidTargets(WriterGraph graph, String marker) throws Exception {
            return await(graph.pool().withTransaction(connection -> graph.delayedJobPublisher()
                    .publish(WriterReceiptClient.class, new WriterReceipt(marker), connection)
                    .compose(id -> graph.serviceClientFactory()
                            .create(WriterService.class, connection)
                            .send(new WriterMessage(marker))
                            .map(id))));
        }

        private static Future<String> attempt(String label, java.util.function.Supplier<Future<?>> action) {
            try {
                return action.get()
                        .map(ignored -> label + "_ACCEPTED")
                        .recover(failure -> Future.succeededFuture(
                                label + "_REJECTED|" + failure.getClass().getName()));
            } catch (Throwable failure) {
                return Future.succeededFuture(
                        label + "_REJECTED|" + failure.getClass().getName());
            }
        }
    }

    private static final class WriterChildProcess implements AutoCloseable {
        private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(20);
        private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(20);
        private final Process process;
        private final BufferedWriter input;
        private final BlockingQueue<String> output = new LinkedBlockingQueue<>();
        private final Thread controlReader;
        private final Thread diagnosticsReader;
        private final String readyLine;

        private WriterChildProcess(PostgresContainer postgres, String role) throws Exception {
            String java =
                    Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath, WriterNodeMain.class.getName(), role);
            builder.redirectErrorStream(false);
            this.process = builder.start();
            this.input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            this.controlReader = new Thread(() -> readControl(process, output), "writer-validation-control-" + role);
            this.controlReader.setDaemon(true);
            this.controlReader.start();
            this.diagnosticsReader = new Thread(
                    () -> drainDiagnostics(process.getErrorStream()), "writer-validation-diagnostics-" + role);
            this.diagnosticsReader.setDaemon(true);
            this.diagnosticsReader.start();
            String observedReady;
            try {
                JsonObject database = new JsonObject()
                        .put("host", postgres.toPoolConfig().host())
                        .put("port", postgres.toPoolConfig().port())
                        .put("database", postgres.toPoolConfig().database())
                        .put("user", postgres.toPoolConfig().user())
                        .put("password", postgres.toPoolConfig().password());
                input.write("BOOTSTRAP|" + database.encode());
                input.newLine();
                input.flush();
                observedReady = awaitPrefix("READY|", STARTUP_TIMEOUT);
                if (!observedReady.startsWith("READY|" + role + "|")) {
                    throw new AssertionError("Unexpected child readiness: " + observedReady);
                }
            } catch (Throwable failure) {
                try {
                    terminateAndReap();
                } catch (Throwable cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                rethrow(failure);
                throw new AssertionError("Unreachable child startup path");
            }
            this.readyLine = observedReady;
        }

        static WriterChildProcess start(PostgresContainer postgres, String role) throws Exception {
            return new WriterChildProcess(postgres, role);
        }

        String readyLine() {
            return readyLine;
        }

        String command(String command, String responsePrefix) throws Exception {
            input.write(command);
            input.newLine();
            input.flush();
            return awaitPrefix(responsePrefix, CHILD_TIMEOUT);
        }

        private String awaitPrefix(String prefix, Duration timeout) throws Exception {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                String line = output.poll(100, TimeUnit.MILLISECONDS);
                if (line == null) {
                    if (!process.isAlive()) {
                        throw new AssertionError(
                                "Writer child exited before " + prefix + " (exit=" + process.exitValue() + ")");
                    }
                    continue;
                }
                if (line.startsWith("CHILD_FAILED|") || line.equals("CLEANUP_FAILED")) {
                    throw new AssertionError("Writer child failed: " + line);
                }
                if (line.startsWith(prefix)) {
                    return line;
                }
            }
            throw new AssertionError("Timed out waiting for child response " + prefix);
        }

        private static void readControl(Process process, BlockingQueue<String> output) {
            try (BufferedReader reader =
                    new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (isControlFrame(line)) {
                        output.add(line);
                    }
                }
            } catch (IOException ignored) {
                // The process exit code and timeout are enough to diagnose missing control acknowledgments.
            }
        }

        private static boolean isControlFrame(String line) {
            return line.startsWith("READY|")
                    || line.startsWith("UNKNOWN_RESULT|")
                    || line.startsWith("UNRESOLVED_RESULT|")
                    || line.startsWith("VALID_RESULT|")
                    || line.startsWith("CHILD_FAILED|")
                    || line.equals("CLEANUP_FAILED")
                    || line.equals("STOPPED")
                    || line.equals("COMMAND_REJECTED");
        }

        private static void drainDiagnostics(InputStream diagnostics) {
            try (InputStream input = diagnostics) {
                byte[] buffer = new byte[8_192];
                while (input.read(buffer) != -1) {
                    // Drain without retaining diagnostic output in the test process.
                }
            } catch (IOException ignored) {
                // The control channel and exit code carry the assertions; raw diagnostics are discarded.
            }
        }

        @Override
        public void close() throws Exception {
            Throwable failure = null;
            try {
                if (!process.isAlive()) {
                    throw new AssertionError(
                            "Writer child exited before STOP acknowledgment (exit=" + process.exitValue() + ")");
                }
                input.write("STOP");
                input.newLine();
                input.flush();
                String acknowledgment = awaitPrefix("STOPPED", SHUTDOWN_TIMEOUT);
                if (!acknowledgment.equals("STOPPED")) {
                    throw new AssertionError("Unexpected STOP acknowledgment: " + acknowledgment);
                }
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Writer child timed out after STOP acknowledgment");
                }
                if (process.exitValue() != 0) {
                    throw new AssertionError("Writer child exited after STOP with status " + process.exitValue());
                }
            } catch (Throwable closeFailure) {
                failure = closeFailure;
            } finally {
                try {
                    input.close();
                } catch (IOException closeInputFailure) {
                    failure = attach(failure, closeInputFailure);
                }
                if (process.isAlive()) {
                    try {
                        terminateAndReap();
                    } catch (Throwable cleanupFailure) {
                        failure = attach(failure, cleanupFailure);
                    }
                }
                try {
                    joinReader(controlReader, Duration.ofSeconds(1));
                } catch (Throwable readerFailure) {
                    failure = attach(failure, readerFailure);
                }
                try {
                    joinReader(diagnosticsReader, Duration.ofSeconds(1));
                } catch (Throwable readerFailure) {
                    failure = attach(failure, readerFailure);
                }
            }
            rethrow(failure);
        }

        private void terminateAndReap() throws IOException, InterruptedException {
            try {
                input.close();
            } catch (IOException ignored) {
                // Continue terminating even when the child already closed stdin.
            }
            if (process.isAlive()) {
                process.destroyForcibly();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    throw new AssertionError("Writer child remained alive after forced termination");
                }
            }
            joinReader(controlReader, Duration.ofSeconds(1));
            joinReader(diagnosticsReader, Duration.ofSeconds(1));
        }

        private static void joinReader(Thread reader, Duration timeout) throws InterruptedException {
            reader.join(timeout.toMillis());
            if (reader.isAlive()) {
                throw new AssertionError("Writer child stream reader did not stop");
            }
        }

        private static Throwable attach(Throwable failure, Throwable cleanupFailure) {
            if (failure == null) {
                return cleanupFailure;
            }
            failure.addSuppressed(cleanupFailure);
            return failure;
        }

        private static void rethrow(Throwable failure) throws Exception {
            if (failure instanceof Exception exception) {
                throw exception;
            }
            if (failure instanceof Error error) {
                throw error;
            }
        }
    }
}
