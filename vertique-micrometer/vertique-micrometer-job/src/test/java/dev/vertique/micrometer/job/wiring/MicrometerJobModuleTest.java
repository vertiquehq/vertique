// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.multibindings.Multibinds;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.ApplicationStartupStep;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobExecutionStateTransitionListener;
import dev.vertique.job.JobInterceptor;
import dev.vertique.job.JobQueueProbe;
import dev.vertique.job.JobType;
import dev.vertique.micrometer.MicrometerModule;
import dev.vertique.micrometer.job.JobMetricsConfig;
import dev.vertique.micrometer.job.MicrometerJobModule;
import io.micrometer.core.instrument.MeterRegistry;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Wires the module from a package other than its own, as an application component does. */
@DisplayName("MicrometerJobModule")
class MicrometerJobModuleTest {

    private final Vertx vertx = mock(Vertx.class);

    private WithoutProbe component(JsonObject config) {
        return DaggerMicrometerJobModuleTest_WithoutProbe.factory().create(config, vertx);
    }

    private static JsonObject job(String key, Object value) {
        return new JsonObject().put("metrics", new JsonObject().put("job", new JsonObject().put(key, value)));
    }

    @Test
    @DisplayName("contributes the interceptor, the transition listener and one object for both lifecycle steps")
    void contributions() {
        WithoutProbe component = component(new JsonObject());

        assertEquals(1, component.interceptors().size());
        assertEquals(1, component.listeners().size());
        assertEquals(1, component.startupSteps().size());
        assertSame(
                component.startupSteps().iterator().next(),
                component.shutdownSteps().iterator().next());
    }

    @Test
    @DisplayName("defaults are no named queues, sampling off and a five second interval")
    void defaults() {
        JobMetricsConfig config = component(new JsonObject()).config();

        assertEquals(Set.of(), config.queues());
        assertFalse(config.queueSamplingEnabled());
        assertEquals(5_000L, config.queueSampleIntervalMs());
    }

    @Test
    @DisplayName("reads the settings from metrics.job and ignores unknown keys")
    void readsSettings() {
        JsonObject config = new JsonObject()
                .put(
                        "metrics",
                        new JsonObject()
                                .put(
                                        "job",
                                        new JsonObject()
                                                .put(
                                                        "queues",
                                                        new JsonArray()
                                                                .add("cron")
                                                                .add("mail"))
                                                .put("queueSampleIntervalMs", 15000)
                                                .put("somethingElse", true)));

        JobMetricsConfig parsed = component(config).config();

        assertEquals(Set.of("cron", "mail"), parsed.queues());
        assertEquals(15_000L, parsed.queueSampleIntervalMs());
    }

    @Test
    @DisplayName("accepts the string forms that environment substitution produces")
    void substitutedScalars() {
        assertEquals(
                2_500L, component(job("queueSampleIntervalMs", "2500")).config().queueSampleIntervalMs());
        assertFalse(component(job("queueSamplingEnabled", "false")).config().queueSamplingEnabled());
    }

    @Test
    @DisplayName("without sampling, starting the adapter schedules no timer")
    void noTimerWithoutSampling() {
        WithoutProbe component = component(new JsonObject());

        component.startupSteps().iterator().next().start();

        verifyNoInteractions(vertx);
    }

    @Test
    @DisplayName("sampling without a probe binding fails startup and names the binding")
    void missingProbe() {
        WithoutProbe component = component(job("queueSamplingEnabled", true));

        ConfigurationException failure = assertThrows(ConfigurationException.class, component::startupSteps);

        assertTrue(failure.getMessage().contains("metrics.job.queueSamplingEnabled"));
        assertTrue(failure.getMessage().contains("JobQueueProbe"));
        verifyNoInteractions(vertx);
    }

    @Test
    @DisplayName("sampling with a probe binding composes")
    void withProbe() {
        JobQueueProbe probe = mock(JobQueueProbe.class);
        WithProbe component = DaggerMicrometerJobModuleTest_WithProbe.factory()
                .create(job("queueSamplingEnabled", true), vertx, probe);

        assertEquals(1, component.startupSteps().size());
        verifyNoInteractions(vertx, probe);
    }

    @Test
    @DisplayName("with metrics disabled nothing is validated, read, scheduled or registered")
    void globalDisablement() {
        JsonObject config = new JsonObject()
                .put(
                        "metrics",
                        new JsonObject()
                                .put("enabled", false)
                                .put(
                                        "job",
                                        new JsonObject()
                                                .put("queues", "not-a-list")
                                                .put("queueSamplingEnabled", true)
                                                .put("queueSampleIntervalMs", 1)));
        JobQueueProbe probe = mock(JobQueueProbe.class);
        WithProbe component = DaggerMicrometerJobModuleTest_WithProbe.factory().create(config, vertx, probe);
        int before = component.registry().getMeters().size();
        Instant now = Instant.now();
        JobDispatchContext ctx = new JobDispatchContext(
                "job", UUID.randomUUID(), JobType.DELAYED, 1, 5, "mail", now, now, Map.of(), Map.of());

        component.startupSteps().iterator().next().start();
        JobInterceptor interceptor = component.interceptors().iterator().next();
        interceptor.onDispatch(ctx);

        assertEquals(before, component.registry().getMeters().size());
        assertTrue(
                component.registry().find("vertique.job.dispatches").counters().isEmpty());
        verifyNoInteractions(vertx, probe);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "other",
                "",
                "-mail",
                "ma il",
                "eyJsecret",
                "AKIAsecret",
                "ghp_secret",
                "xoxb-secret",
                "xoxp-secret"
            })
    @DisplayName("an unsafe queue name fails startup naming the property and not the value")
    void unsafeQueueNames(String name) {
        ConfigurationException failure = rejected(job("queues", new JsonArray().add(name)));

        assertTrue(failure.getMessage().contains("metrics.job.queues"));
        if (name.contains("secret")) {
            assertFalse(failure.getMessage().contains(name));
        }
    }

    @Test
    @DisplayName("duplicate queue names fail startup")
    void duplicateQueueNames() {
        ConfigurationException failure =
                rejected(job("queues", new JsonArray().add("mail").add("mail")));

        assertTrue(failure.getMessage().contains("metrics.job.queues"));
    }

    @Test
    @DisplayName("more than sixteen queue names fail startup")
    void tooManyQueueNames() {
        JsonArray names = new JsonArray();
        for (int i = 0; i < 17; i++) {
            names.add("q" + i);
        }

        assertTrue(rejected(job("queues", names)).getMessage().contains("metrics.job.queues"));
    }

    @Test
    @DisplayName("queue settings of the wrong type fail startup")
    void wrongQueueTypes() {
        assertTrue(rejected(job("queues", "mail")).getMessage().contains("metrics.job.queues"));
        assertTrue(rejected(job("queues", new JsonArray().add(5))).getMessage().contains("metrics.job.queues"));
    }

    @Test
    @DisplayName("a sampling switch of the wrong type fails startup")
    void wrongSwitchType() {
        assertTrue(rejected(job("queueSamplingEnabled", "sometimes"))
                .getMessage()
                .contains("metrics.job.queueSamplingEnabled"));
        assertTrue(rejected(job("queueSamplingEnabled", 1)).getMessage().contains("metrics.job.queueSamplingEnabled"));
    }

    @Test
    @DisplayName("an interval outside one second to one hour, or not an integer, fails startup")
    void invalidIntervals() {
        for (Object value : new Object[] {999, 3_600_001, -1, 1500.5, "soon", true}) {
            assertTrue(rejected(job("queueSampleIntervalMs", value))
                    .getMessage()
                    .contains("metrics.job.queueSampleIntervalMs"));
        }
        assertEquals(
                1_000L, component(job("queueSampleIntervalMs", 1000)).config().queueSampleIntervalMs());
        assertEquals(
                3_600_000L,
                component(job("queueSampleIntervalMs", 3_600_000)).config().queueSampleIntervalMs());
    }

    private ConfigurationException rejected(JsonObject config) {
        WithoutProbe component = component(config);
        ConfigurationException failure = assertThrows(ConfigurationException.class, component::startupSteps);
        verifyNoInteractions(vertx);
        return failure;
    }

    @Singleton
    @Component(
            modules = {
                MicrometerModule.class,
                MicrometerJobModule.class,
                ConfigParsingModule.class,
                TestSetsModule.class
            })
    interface WithoutProbe {
        Set<JobInterceptor> interceptors();

        Set<JobExecutionStateTransitionListener> listeners();

        Set<ApplicationStartupStep> startupSteps();

        Set<ApplicationShutdownStep> shutdownSteps();

        JobMetricsConfig config();

        @Component.Factory
        interface Factory {
            WithoutProbe create(@BindsInstance @VertxConfig JsonObject config, @BindsInstance Vertx vertx);
        }
    }

    @Singleton
    @Component(
            modules = {
                MicrometerModule.class,
                MicrometerJobModule.class,
                ConfigParsingModule.class,
                TestSetsModule.class
            })
    interface WithProbe {
        Set<JobInterceptor> interceptors();

        Set<ApplicationStartupStep> startupSteps();

        MeterRegistry registry();

        @Component.Factory
        interface Factory {
            WithProbe create(
                    @BindsInstance @VertxConfig JsonObject config,
                    @BindsInstance Vertx vertx,
                    @BindsInstance JobQueueProbe probe);
        }
    }

    @Module
    abstract static class TestSetsModule {
        @Multibinds
        abstract Set<JobInterceptor> interceptors();

        @Multibinds
        abstract Set<JobExecutionStateTransitionListener> listeners();

        @Multibinds
        abstract Set<ApplicationStartupStep> startupSteps();

        @Multibinds
        abstract Set<ApplicationShutdownStep> shutdownSteps();
    }
}
