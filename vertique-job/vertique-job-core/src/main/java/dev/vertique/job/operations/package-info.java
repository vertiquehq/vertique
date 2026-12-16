// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

/**
 * Operator commands on persisted job executions: guarded cancellation and linked retry.
 *
 * <p>The commands are a trusted application API that needs no HTTP server. They consult no security context:
 * the host authorizes the caller and checks the execution's stored scope before it issues a command.
 */
package dev.vertique.job.operations;
