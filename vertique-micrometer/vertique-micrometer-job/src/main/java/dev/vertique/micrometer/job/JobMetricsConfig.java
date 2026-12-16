// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.config.JsonConfigPaths;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.job.JobQueueProbe;
import dev.vertique.micrometer.MetricsConfig;
import io.vertx.core.json.JsonObject;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Validated settings of the jobs metrics adapter, read from the {@code metrics.job} section of the application
 * config.
 *
 * @param queues                the queues reported under their own name; every other queue is reported as
 *                              {@value dev.vertique.job.JobQueueProbe#OTHER}
 * @param queueSamplingEnabled  whether the due delayed work is read on a timer
 * @param queueSampleIntervalMs time between two reads, in milliseconds
 */
public record JobMetricsConfig(Set<String> queues, boolean queueSamplingEnabled, long queueSampleIntervalMs) {

    /** The default sampling interval, in milliseconds. */
    public static final long DEFAULT_QUEUE_SAMPLE_INTERVAL_MS = 5_000L;

    /** The shortest sampling interval, in milliseconds. */
    public static final long MIN_QUEUE_SAMPLE_INTERVAL_MS = 1_000L;

    /** The longest sampling interval, in milliseconds. */
    public static final long MAX_QUEUE_SAMPLE_INTERVAL_MS = 3_600_000L;

    private static final String QUEUES = "metrics.job.queues";
    private static final String SAMPLING_ENABLED = "metrics.job.queueSamplingEnabled";
    private static final String INTERVAL = "metrics.job.queueSampleIntervalMs";

    /**
     * Validates the settings.
     *
     * @throws ConfigurationException naming the property, never its value, when a setting is invalid
     */
    public JobMetricsConfig {
        try {
            queues = JobQueueProbe.requireQueueNames(queues);
        } catch (IllegalArgumentException e) {
            throw new ConfigurationException(QUEUES + " is invalid: " + e.getMessage());
        }
        if (queueSampleIntervalMs < MIN_QUEUE_SAMPLE_INTERVAL_MS
                || queueSampleIntervalMs > MAX_QUEUE_SAMPLE_INTERVAL_MS) {
            throw intervalError();
        }
    }

    /**
     * Returns the settings used when nothing is configured: no named queues, sampling off.
     *
     * @return the default settings
     */
    public static JobMetricsConfig defaults() {
        return new JobMetricsConfig(Set.of(), false, DEFAULT_QUEUE_SAMPLE_INTERVAL_MS);
    }

    /**
     * Reads the {@code metrics.job} section of the application config, or returns the defaults without reading it when
     * metrics are disabled.
     */
    static JobMetricsConfig load(Optional<MetricsConfig> metricsConfig, JsonObject config, ConfigParser parser) {
        if (!metricsConfig.map(MetricsConfig::enabled).orElse(true)) {
            return defaults();
        }
        return from(parser.parse(JsonConfigPaths.navigateObject(config, "metrics", "job"), Section.class));
    }

    /**
     * Builds the settings from the raw section values, rejecting values of the wrong type. A boolean or an integer
     * may also arrive as its string form, which is what placeholder substitution produces.
     */
    static JobMetricsConfig from(Section section) {
        return new JobMetricsConfig(
                queueNames(section.queues()),
                samplingEnabled(section.queueSamplingEnabled()),
                intervalMs(section.queueSampleIntervalMs()));
    }

    private static Set<String> queueNames(Object value) {
        if (value == null) {
            return Set.of();
        }
        if (!(value instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            throw new ConfigurationException(QUEUES + " must be a list of strings");
        }
        Set<String> names = new HashSet<>(strings(list));
        if (names.size() != list.size()) {
            throw new ConfigurationException(QUEUES + " must not contain duplicates");
        }
        return names;
    }

    private static List<String> strings(Collection<?> values) {
        return values.stream().map(String.class::cast).toList();
    }

    private static boolean samplingEnabled(Object value) {
        return switch (value) {
            case null -> false;
            case Boolean flag -> flag;
            case String text when text.equals("true") || text.equals("false") -> Boolean.parseBoolean(text);
            default -> throw new ConfigurationException(SAMPLING_ENABLED + " must be true or false");
        };
    }

    private static long intervalMs(Object value) {
        return switch (value) {
            case null -> DEFAULT_QUEUE_SAMPLE_INTERVAL_MS;
            case Integer number -> number;
            case Long number -> number;
            case String text -> {
                try {
                    yield Long.parseLong(text);
                } catch (NumberFormatException e) {
                    throw intervalError();
                }
            }
            default -> throw intervalError();
        };
    }

    private static ConfigurationException intervalError() {
        return new ConfigurationException(INTERVAL + " must be an integer between " + MIN_QUEUE_SAMPLE_INTERVAL_MS
                + " and " + MAX_QUEUE_SAMPLE_INTERVAL_MS);
    }

    /**
     * The {@code metrics.job} section as parsed, before validation. The components are untyped so that a value of
     * the wrong type is rejected with a message that names the property and does not repeat the value.
     */
    record Section(Object queues, Object queueSamplingEnabled, Object queueSampleIntervalMs) {}
}
