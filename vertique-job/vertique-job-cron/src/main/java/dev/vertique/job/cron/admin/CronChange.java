// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.admin;

/**
 * Outcome of a pause or resume command.
 *
 * @param control the control state after the command
 * @param changed {@code false} when the job was already in the requested state
 */
public record CronChange(CronControl control, boolean changed) {}
