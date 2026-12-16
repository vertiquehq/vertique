// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

/**
 * Read-only administration queries over persisted job executions, their logs and the recorded cron schedules.
 *
 * <p>The services are a trusted application API that needs no HTTP server. They consult no security context:
 * the host decides who may read what, restricts collection queries with scope keys and checks an execution's
 * stored scope before it reads or commands that execution.
 */
package dev.vertique.job.query;
