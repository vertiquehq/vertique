// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.config.JsonConfigPaths;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.micrometer.MetricsConfig;
import io.vertx.core.json.JsonObject;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validated settings of the jobs metrics adapter, read from the {@code metrics.job} section of the application
 * config.
 *
 * @param queues the queues reported under their own name; every other queue is reported as {@code other}
 */
public record JobMetricsConfig(Set<String> queues) {

    /** The label value for every queue not listed by name; reserved, never a valid listed name. */
    static final String OTHER = "other";

    /** The largest number of queues that can be listed by name. */
    static final int MAX_NAMED_QUEUES = 16;

    private static final String QUEUES_PROPERTY = "metrics.job.queues";

    /**
     * Validates the settings.
     *
     * @throws ConfigurationException naming the property, never its value, when a setting is invalid
     */
    public JobMetricsConfig {
        try {
            queues = requireQueueNames(queues);
        } catch (IllegalArgumentException e) {
            throw new ConfigurationException(QUEUES_PROPERTY + " is invalid: " + e.getMessage());
        }
    }

    /**
     * Returns the settings used when nothing is configured: no named queues.
     *
     * @return the default settings
     */
    public static JobMetricsConfig defaults() {
        return new JobMetricsConfig(Set.of());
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

    /** Builds the settings from the raw section values, rejecting values of the wrong type. */
    static JobMetricsConfig from(Section section) {
        return new JobMetricsConfig(queueNames(section.queues()));
    }

    private static Set<String> queueNames(Object value) {
        if (value == null) {
            return Set.of();
        }
        if (!(value instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            throw new ConfigurationException(QUEUES_PROPERTY + " must be a list of strings");
        }
        Set<String> names = new HashSet<>(strings(list));
        if (names.size() != list.size()) {
            throw new ConfigurationException(QUEUES_PROPERTY + " must not contain duplicates");
        }
        return names;
    }

    private static List<String> strings(Collection<?> values) {
        return values.stream().map(String.class::cast).toList();
    }

    /**
     * Validates queue names for use as label values and returns an immutable snapshot of them. The exception message
     * never contains a supplied name.
     */
    private static Set<String> requireQueueNames(Set<String> namedQueues) {
        Set<String> names = Set.copyOf(Objects.requireNonNull(namedQueues, "namedQueues"));
        if (names.size() > MAX_NAMED_QUEUES) {
            throw new IllegalArgumentException("at most " + MAX_NAMED_QUEUES + " queue names are allowed");
        }
        Pattern syntax = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,62}");
        List<String> credentialPrefixes = List.of("eyJ", "AKIA", "ghp_", "xoxb-", "xoxp-");
        for (String name : names) {
            if (!syntax.matcher(name).matches()) {
                throw new IllegalArgumentException("a queue name must match " + syntax.pattern());
            }
            if (OTHER.equals(name)) {
                throw new IllegalArgumentException("a queue name is reserved for the overflow bucket");
            }
            if (credentialPrefixes.stream().anyMatch(name::startsWith)) {
                throw new IllegalArgumentException("a queue name starts with a credential-shaped prefix");
            }
        }
        return names;
    }

    /**
     * The {@code metrics.job} section as parsed, before validation. The component is untyped so that a value of the
     * wrong type is rejected with a message that names the property and does not repeat the value.
     */
    record Section(Object queues) {}
}
