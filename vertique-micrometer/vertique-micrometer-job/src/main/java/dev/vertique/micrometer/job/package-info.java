// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

/**
 * Micrometer job metrics adapter.
 *
 * <p>This package bridges job dispatch callbacks, persisted state transitions and the optional job queue probe into
 * Micrometer meters. It is observe-only and never changes what a job does.
 *
 * <p>Key classes:
 * <ul>
 *   <li>{@link dev.vertique.micrometer.job.MicrometerJobModule} — Dagger module contributing the interceptor, the
 *       transition listener and the queue sampler</li>
 *   <li>{@link dev.vertique.micrometer.job.JobMetricsConfig} — the {@code metrics.job} settings</li>
 * </ul>
 */
package dev.vertique.micrometer.job;
