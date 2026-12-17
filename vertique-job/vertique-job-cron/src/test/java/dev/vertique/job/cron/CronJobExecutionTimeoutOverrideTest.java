// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.config.parser.DefaultConfigMapper;
import dev.vertique.config.parser.DefaultConfigParser;
import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.job.CronRepository;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.cron.CronDispatchFixture.Execution;
import dev.vertique.job.cron.config.CronConfig;
import dev.vertique.job.cron.config.CronJobConfig;
import dev.vertique.services.ServiceContract;
import dev.vertique.services.ServiceContractRegistry;
import dev.vertique.services.ServiceOperation;
import dev.vertique.services.ServiceTargetResolver;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Verifies the per-job {@code executionTimeoutMs} override: its representation on {@link CronJobConfig} and
 * {@link CronJobDefinition}, its resolution by {@link CronJobRegistrar} for annotated and config-only jobs, and its
 * precedence over the global timeout when an execution is dispatched.
 */
@DisplayName("Per-job cron execution timeout")
class CronJobExecutionTimeoutOverrideTest {

    private static final String ANNOTATED_JOB = "annotated-timeout-job";
    private static final String CONFIG_JOB = "config-timeout-job";

    @ServiceContract(value = "timeout-service", namespace = "proof")
    interface TimeoutService {
        @ServiceOperation("run")
        Future<Void> run();
    }

    static class TimeoutServiceImpl implements TimeoutService {
        @CronJob(id = ANNOTATED_JOB, cron = "0 0 8 * * *", timezone = "UTC")
        @Override
        public Future<Void> run() {
            return Future.succeededFuture();
        }
    }

    private static ConfigParser configParser() {
        return new DefaultConfigParser(DefaultConfigMapper.lenient());
    }

    private static JsonObject root(String jobId, JsonObject job) {
        return new JsonObject().put("cron", new JsonObject().put("jobs", new JsonObject().put(jobId, job)));
    }

    private static JsonObject configOnlyJob() {
        return new JsonObject().put("target", "eventbus:proof/timeout").put("cron", "0 0 8 * * *");
    }

    private static CronJobDefinition definition(String jobId, Long executionTimeoutMs) {
        return new CronJobDefinition(
                jobId,
                new CronExpression("0 0 3 1 1 *"),
                new CronTargetReference.EventBusTarget(CronDispatchFixture.ADDRESS),
                CronDispatchFixture.ADDRESS,
                ExecutionMode.EVERY_INSTANCE,
                ZoneId.of("UTC"),
                null,
                OverlapPolicy.SKIP,
                true,
                Map.of(),
                MisfirePolicy.SKIP,
                executionTimeoutMs);
    }

    private static CronScheduler realScheduler(boolean persistent) {
        return new CronScheduler(
                null,
                Set.of(),
                persistent ? mock(JobRepository.class) : null,
                persistent ? mock(CronRepository.class) : null,
                mock(ServiceTargetResolver.class),
                null,
                CronScheduler.DEFAULT_MAX_CONCURRENT_JOBS,
                0L,
                0L,
                DispatchEnvelopeBuilder.forTesting(),
                "test-node");
    }

    private static CronScheduler inertScheduler(List<CronJobDefinition> registered) {
        return new CronScheduler(
                null,
                Set.of(),
                null,
                null,
                mock(ServiceTargetResolver.class),
                null,
                CronScheduler.DEFAULT_MAX_CONCURRENT_JOBS,
                0L,
                0L,
                DispatchEnvelopeBuilder.forTesting(),
                "test-node") {
            @Override
            public void register(CronJobDefinition job) {
                registered.add(job);
            }
        };
    }

    private static List<CronJobDefinition> scan(
            Set<Object> services, JsonObject root, CronRepository repository, List<CronJobDefinition> registered) {
        new CronJobRegistrar(
                        inertScheduler(registered),
                        ServiceContractRegistry.build(services, configParser()),
                        mock(ServiceTargetResolver.class),
                        CronConfig.fromConfig(root, configParser()),
                        repository)
                .scan();
        return registered;
    }

    private static CronRepository persistence() {
        CronRepository repository = mock(CronRepository.class);
        when(repository.saveSchedule(any())).thenReturn(Future.succeededFuture());
        return repository;
    }

    private static CronJobDefinition annotated(JsonObject jobConfig) {
        List<CronJobDefinition> registered = scan(
                Set.of(new TimeoutServiceImpl()), root(ANNOTATED_JOB, jobConfig), persistence(), new ArrayList<>());
        assertEquals(1, registered.size());
        return registered.get(0);
    }

    private static CronJobDefinition configOnly(JsonObject jobConfig) {
        List<CronJobDefinition> registered =
                scan(Set.of(), root(CONFIG_JOB, jobConfig), persistence(), new ArrayList<>());
        assertEquals(1, registered.size());
        return registered.get(0);
    }

    @Nested
    @DisplayName("records")
    class Records {

        @Test
        @DisplayName("the existing CronJobDefinition constructor declares no override")
        void definitionConstructorWithoutOverride() {
            assertNull(CronDispatchFixture.definition("legacy", ExecutionMode.EVERY_INSTANCE)
                    .executionTimeoutMs());
        }

        @Test
        @DisplayName("the existing CronJobConfig constructor declares no override")
        void configConstructorWithoutOverride() {
            assertNull(new CronJobConfig("legacy", true, null, null, null, null, null, null, null, null)
                    .executionTimeoutMs());
        }

        @Test
        @DisplayName("the override is the last component of both records")
        void lastComponent() {
            assertEquals(250L, definition("direct", 250L).executionTimeoutMs());
            assertEquals(
                    250L,
                    new CronJobConfig("direct", true, null, null, null, null, null, null, null, null, 250L)
                            .executionTimeoutMs());
        }

        @Test
        @DisplayName("a negative override cannot be constructed and registered directly")
        void negativeDirectDefinition() {
            CronScheduler control = realScheduler(true);
            assertDoesNotThrow(() -> control.register(definition("direct-control", 1L)));
            assertEquals(1, control.registeredJobCount());

            CronScheduler scheduler = realScheduler(true);
            assertThrows(IllegalArgumentException.class, () -> scheduler.register(definition("direct", -1L)));
            assertEquals(0, scheduler.registeredJobCount());
        }

        @Test
        void inMemoryDirectRegistrationRejectsAnExplicitOverride() {
            CronScheduler scheduler = realScheduler(false);
            assertThrows(IllegalArgumentException.class, () -> scheduler.register(definition("direct", 0L)));
            assertEquals(0, scheduler.registeredJobCount());
        }
    }

    @Nested
    @DisplayName("annotated job with persistence")
    class Annotated {

        @Test
        @DisplayName("no configured value inherits")
        void absent() {
            assertNull(annotated(new JsonObject()).executionTimeoutMs());
        }

        @Test
        @DisplayName("a configured value is carried")
        void positive() {
            assertEquals(
                    250L,
                    annotated(new JsonObject().put("executionTimeoutMs", 250)).executionTimeoutMs());
            assertEquals(
                    9_000_000_000L,
                    annotated(new JsonObject().put("executionTimeoutMs", 9_000_000_000L))
                            .executionTimeoutMs());
        }

        @Test
        @DisplayName("zero is carried as disabled, distinct from inherited")
        void zero() {
            assertEquals(
                    0L, annotated(new JsonObject().put("executionTimeoutMs", 0)).executionTimeoutMs());
        }

        @Test
        @DisplayName("a negative value is rejected and nothing is registered")
        void negative() {
            List<CronJobDefinition> registered = new ArrayList<>();
            assertThrows(
                    ConfigurationException.class,
                    () -> scan(
                            Set.of(new TimeoutServiceImpl()),
                            root(ANNOTATED_JOB, new JsonObject().put("executionTimeoutMs", -1)),
                            persistence(),
                            registered));
            assertTrue(registered.isEmpty());
        }
    }

    @Nested
    @DisplayName("config-only job with persistence")
    class ConfigOnly {

        @Test
        @DisplayName("no configured value inherits")
        void absent() {
            assertNull(configOnly(configOnlyJob()).executionTimeoutMs());
        }

        @Test
        @DisplayName("a configured value is carried")
        void positive() {
            assertEquals(
                    250L,
                    configOnly(configOnlyJob().put("executionTimeoutMs", 250)).executionTimeoutMs());
            assertEquals(
                    9_000_000_000L,
                    configOnly(configOnlyJob().put("executionTimeoutMs", 9_000_000_000L))
                            .executionTimeoutMs());
        }

        @Test
        @DisplayName("zero is carried as disabled, distinct from inherited")
        void zero() {
            assertEquals(
                    0L, configOnly(configOnlyJob().put("executionTimeoutMs", 0)).executionTimeoutMs());
        }

        @Test
        @DisplayName("a negative value is rejected and nothing is registered")
        void negative() {
            List<CronJobDefinition> registered = new ArrayList<>();
            assertThrows(
                    ConfigurationException.class,
                    () -> scan(
                            Set.of(),
                            root(CONFIG_JOB, configOnlyJob().put("executionTimeoutMs", -1)),
                            persistence(),
                            registered));
            assertTrue(registered.isEmpty());
        }
    }

    @Nested
    @DisplayName("in-memory registrar")
    class InMemory {

        @Test
        @DisplayName("registers annotated and config-only jobs that specify no override")
        void withoutOverride() {
            assertEquals(
                    2,
                    scan(Set.of(new TimeoutServiceImpl()), root(CONFIG_JOB, configOnlyJob()), null, new ArrayList<>())
                            .size());
        }

        @Test
        @DisplayName("rejects an annotated job that specifies a timeout")
        void annotatedPositive() {
            assertRejected(
                    Set.of(new TimeoutServiceImpl()), ANNOTATED_JOB, new JsonObject().put("executionTimeoutMs", 250));
        }

        @Test
        @DisplayName("rejects an annotated job that specifies zero")
        void annotatedZero() {
            assertRejected(
                    Set.of(new TimeoutServiceImpl()), ANNOTATED_JOB, new JsonObject().put("executionTimeoutMs", 0));
        }

        @Test
        @DisplayName("rejects a config-only job that specifies a timeout")
        void configOnlyPositive() {
            assertRejected(Set.of(), CONFIG_JOB, configOnlyJob().put("executionTimeoutMs", 250));
        }

        @Test
        @DisplayName("rejects a config-only job that specifies zero")
        void configOnlyZero() {
            assertRejected(Set.of(), CONFIG_JOB, configOnlyJob().put("executionTimeoutMs", 0));
        }

        private void assertRejected(Set<Object> services, String jobId, JsonObject jobConfig) {
            List<CronJobDefinition> registered = new ArrayList<>();
            ConfigurationException rejection = assertThrows(
                    ConfigurationException.class, () -> scan(services, root(jobId, jobConfig), null, registered));
            assertTrue(rejection.getMessage().contains(jobId), rejection.getMessage());
            assertTrue(registered.isEmpty());
        }
    }

    @Nested
    @DisplayName("dispatch")
    @ExtendWith(VertxExtension.class)
    class Dispatch {

        private static final long GLOBAL_MS = 7_000L;
        private static final long SHORT_MS = 250L;

        @Test
        @DisplayName("a short override expires beside an inherited and a disabled job")
        void shortBesideInheritedAndDisabled(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, GLOBAL_MS, 0L);
            Execution shortRun = fixture.dispatch(definition("short", SHORT_MS));
            Execution inherited = fixture.dispatch(definition("inherited", null));
            Execution disabled = fixture.dispatch(definition("disabled", 0L));

            fixture.fire(SHORT_MS);

            assertTrue(shortRun.context().isCancelled());
            assertFalse(inherited.context().isCancelled());
            assertFalse(disabled.context().isCancelled());
            verify(fixture.repository)
                    .completeExecution(eq(shortRun.id()), eq(JobState.ABANDONED), any(), any(), any());
            verify(fixture.repository, times(1)).completeExecution(any(), any(), any(), any(), any());

            fixture.fire(GLOBAL_MS);

            assertTrue(inherited.context().isCancelled());
            assertFalse(disabled.context().isCancelled());
            verify(fixture.repository)
                    .completeExecution(eq(inherited.id()), eq(JobState.ABANDONED), any(), any(), any());
            verify(fixture.repository, never()).completeExecution(eq(disabled.id()), any(), any(), any(), any());
        }

        @Test
        @DisplayName("zero arms no execution timeout although the global timeout is set")
        void zeroDisables(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, GLOBAL_MS, 0L);
            fixture.dispatch(definition("disabled", 0L));

            assertFalse(fixture.isArmed(GLOBAL_MS));
            assertFalse(fixture.isArmed(0L));
        }

        @Test
        @DisplayName("an override replaces the global timeout, also when it is longer")
        void longerOverride(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, GLOBAL_MS, 0L);
            Execution execution = fixture.dispatch(definition("long", 19_000L));

            fixture.fire(GLOBAL_MS);
            assertFalse(execution.context().isCancelled());

            fixture.fire(19_000L);
            assertTrue(execution.context().isCancelled());
        }

        @Test
        @DisplayName("an override applies although the global timeout is disabled")
        void overrideWithGlobalDisabled(Vertx vertx) {
            CronDispatchFixture fixture = new CronDispatchFixture(vertx, 0L, 0L);
            Execution overridden = fixture.dispatch(definition("short", SHORT_MS));
            Execution inherited = fixture.dispatch(definition("inherited", null));

            fixture.fire(SHORT_MS);

            assertTrue(overridden.context().isCancelled());
            assertFalse(inherited.context().isCancelled());
            verify(fixture.repository, times(1)).completeExecution(any(), any(), any(), any(), any());
        }
    }
}
