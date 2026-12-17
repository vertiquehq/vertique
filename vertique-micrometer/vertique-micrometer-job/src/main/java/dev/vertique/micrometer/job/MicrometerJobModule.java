// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.config.ConfigParser;
import dev.vertique.micrometer.MetricsConfig;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Singleton;
import java.util.Optional;

/**
 * Dagger module that contributes Micrometer job metrics: an interceptor for dispatches and handler replies and a
 * listener for persisted state transitions.
 *
 * <p>Install this module alongside the application's job modules and {@link dev.vertique.micrometer.MicrometerModule}.
 * The optional metrics configuration defaults to enabled when the core Micrometer module is not installed.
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
}
