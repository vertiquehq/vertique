// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dagger.BindsOptionalOf;
import dagger.Lazy;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.ApplicationStartupStep;
import dev.vertique.job.JobQueueProbe;
import dev.vertique.micrometer.MetricsConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Singleton;
import java.util.Optional;

/**
 * Dagger module that contributes Micrometer job metrics: an interceptor for dispatches and handler replies, a
 * listener for persisted state transitions and, when enabled, a timer that samples the due delayed work.
 *
 * <p>Install this module alongside the application's job modules and {@link dev.vertique.micrometer.MicrometerModule}.
 * The optional metrics configuration defaults to enabled when the core Micrometer module is not installed. A
 * {@link JobQueueProbe} binding is needed only when {@code metrics.job.queueSamplingEnabled} is {@code true}.
 */
@Module(includes = GeneratedRegistrationsModule.class)
public abstract class MicrometerJobModule {

    private MicrometerJobModule() {}

    /**
     * Declares {@link MetricsConfig} as an optional binding for the enablement check.
     *
     * @return declared; never called directly
     */
    @BindsOptionalOf
    abstract MetricsConfig metricsConfig();

    /**
     * Declares {@link JobQueueProbe} as an optional binding; only queue sampling needs it.
     *
     * @return declared; never called directly
     */
    @BindsOptionalOf
    abstract JobQueueProbe jobQueueProbe();

    /**
     * Provides the validated {@code metrics.job} settings. When metrics are disabled the section is not read at all.
     *
     * @param metricsConfig optional metrics configuration; empty means enabled
     * @param config        the application configuration root
     * @param parser        the injected config parser
     * @return the job metrics settings
     */
    @Provides
    @Singleton
    static JobMetricsConfig jobMetricsConfig(
            Optional<MetricsConfig> metricsConfig, @VertxConfig JsonObject config, ConfigParser parser) {
        return JobMetricsConfig.load(metricsConfig, config, parser);
    }

    /**
     * Provides the queue sampler, or an inactive one when metrics or queue sampling are disabled. The probe is
     * resolved only for an active sampler.
     *
     * @param vertx         the Vert.x instance that owns the timer
     * @param probe         the optional queue probe
     * @param registry      the application-wide meter registry
     * @param metricsConfig optional metrics configuration; empty means enabled
     * @param config        the job metrics settings
     * @return the sampler, which is both a startup and a shutdown step
     * @throws ConfigurationException if queue sampling is enabled and no {@link JobQueueProbe} is bound
     */
    @Provides
    @Singleton
    static JobQueueSampler jobQueueSampler(
            Vertx vertx,
            Optional<Lazy<JobQueueProbe>> probe,
            MeterRegistry registry,
            Optional<MetricsConfig> metricsConfig,
            JobMetricsConfig config) {
        return JobQueueSampler.create(vertx, probe, registry, metricsConfig, config);
    }

    /**
     * Contributes the sampler's start into the startup steps.
     *
     * @param sampler the sampler
     * @return the sampler as a startup step
     */
    @Provides
    @IntoSet
    static ApplicationStartupStep jobQueueSamplerStartup(JobQueueSampler sampler) {
        return sampler;
    }

    /**
     * Contributes the sampler's stop into the shutdown steps.
     *
     * @param sampler the sampler
     * @return the sampler as a shutdown step
     */
    @Provides
    @IntoSet
    static ApplicationShutdownStep jobQueueSamplerShutdown(JobQueueSampler sampler) {
        return sampler;
    }
}
