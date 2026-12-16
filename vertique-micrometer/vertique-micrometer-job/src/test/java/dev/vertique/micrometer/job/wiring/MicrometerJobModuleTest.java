// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.multibindings.Multibinds;
import dev.vertique.config.parser.ConfigParsingModule;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobExecutionStateTransitionListener;
import dev.vertique.job.JobInterceptor;
import dev.vertique.job.JobType;
import dev.vertique.micrometer.MicrometerModule;
import dev.vertique.micrometer.job.JobMetricsConfig;
import dev.vertique.micrometer.job.MicrometerJobModule;
import io.micrometer.core.instrument.MeterRegistry;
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

    private static TestComponent component(JsonObject config) {
        return DaggerMicrometerJobModuleTest_TestComponent.factory().create(config);
    }

    private static JsonObject job(String key, Object value) {
        return new JsonObject().put("metrics", new JsonObject().put("job", new JsonObject().put(key, value)));
    }

    @Test
    @DisplayName("contributes the interceptor and the transition listener")
    void contributions() {
        TestComponent component = component(new JsonObject());

        assertEquals(1, component.interceptors().size());
        assertEquals(1, component.listeners().size());
    }

    @Test
    @DisplayName("defaults are no named queues")
    void defaults() {
        assertEquals(Set.of(), component(new JsonObject()).config().queues());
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
                                                .put("somethingElse", true)));

        assertEquals(Set.of("cron", "mail"), component(config).config().queues());
    }

    @Test
    @DisplayName("with metrics disabled nothing is validated or registered")
    void globalDisablement() {
        JsonObject config = new JsonObject()
                .put(
                        "metrics",
                        new JsonObject()
                                .put("enabled", false)
                                .put("job", new JsonObject().put("queues", "not-a-list")));
        TestComponent component = component(config);
        int before = component.registry().getMeters().size();
        Instant now = Instant.now();
        JobDispatchContext ctx = new JobDispatchContext(
                "job", UUID.randomUUID(), JobType.DELAYED, 1, 5, "mail", now, now, Map.of(), Map.of());

        JobInterceptor interceptor = component.interceptors().iterator().next();
        interceptor.onDispatch(ctx);

        assertEquals(before, component.registry().getMeters().size());
        assertTrue(
                component.registry().find("vertique.job.dispatches").counters().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "other",
                "",
                " ",
                "-mail",
                ".mail",
                "ma il",
                "mail/x",
                "mäil",
                "eyJsecret",
                "AKIAsecret",
                "ghp_secret",
                "xoxb-secret",
                "xoxp-secret"
            })
    @DisplayName("an unsafe queue name fails binding naming the property and not the value")
    void unsafeQueueNames(String name) {
        ConfigurationException failure = rejected(job("queues", new JsonArray().add(name)));

        assertTrue(failure.getMessage().contains("metrics.job.queues"));
        if (name.contains("secret")) {
            assertFalse(failure.getMessage().contains(name));
        }
    }

    @Test
    @DisplayName("duplicate queue names fail binding")
    void duplicateQueueNames() {
        ConfigurationException failure =
                rejected(job("queues", new JsonArray().add("mail").add("mail")));

        assertTrue(failure.getMessage().contains("metrics.job.queues"));
    }

    @Test
    @DisplayName("more than sixteen queue names fail binding")
    void tooManyQueueNames() {
        JsonArray names = new JsonArray();
        for (int i = 0; i < 17; i++) {
            names.add("q" + i);
        }

        assertTrue(rejected(job("queues", names)).getMessage().contains("metrics.job.queues"));
    }

    @Test
    @DisplayName("sixteen queue names are accepted")
    void sixteenQueueNames() {
        JsonArray names = new JsonArray();
        for (int i = 0; i < 16; i++) {
            names.add("q" + i);
        }

        assertEquals(16, component(job("queues", names)).config().queues().size());
    }

    @Test
    @DisplayName("a queue name may hold 63 characters and not 64")
    void queueNameLength() {
        String longest = "a".repeat(63);

        assertEquals(
                Set.of(longest),
                component(job("queues", new JsonArray().add(longest))).config().queues());
        assertTrue(rejected(job("queues", new JsonArray().add("a".repeat(64))))
                .getMessage()
                .contains("metrics.job.queues"));
    }

    @Test
    @DisplayName("queue settings of the wrong type fail binding")
    void wrongQueueTypes() {
        assertTrue(rejected(job("queues", "mail")).getMessage().contains("metrics.job.queues"));
        assertTrue(rejected(job("queues", new JsonArray().add(5))).getMessage().contains("metrics.job.queues"));
    }

    private static ConfigurationException rejected(JsonObject config) {
        TestComponent component = component(config);
        return assertThrows(ConfigurationException.class, component::interceptors);
    }

    @Singleton
    @Component(
            modules = {
                MicrometerModule.class,
                MicrometerJobModule.class,
                ConfigParsingModule.class,
                TestSetsModule.class
            })
    interface TestComponent {
        Set<JobInterceptor> interceptors();

        Set<JobExecutionStateTransitionListener> listeners();

        JobMetricsConfig config();

        MeterRegistry registry();

        @Component.Factory
        interface Factory {
            TestComponent create(@BindsInstance @VertxConfig JsonObject config);
        }
    }

    @Module
    abstract static class TestSetsModule {
        @Multibinds
        abstract Set<JobInterceptor> interceptors();

        @Multibinds
        abstract Set<JobExecutionStateTransitionListener> listeners();
    }
}
