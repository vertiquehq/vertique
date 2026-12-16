// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

/**
 * The progress counters last stored for a job execution. All three are zero when no progress was stored. An
 * automatic retry can retain the counters of an earlier attempt.
 *
 * @param total     the number of items the handler reported in total
 * @param succeeded the number of items the handler reported as succeeded
 * @param failed    the number of items the handler reported as failed
 */
public record JobProgressCounts(long total, long succeeded, long failed) {}
