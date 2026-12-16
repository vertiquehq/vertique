// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>The port between cron administration and the store that serializes control changes and admissions of managed
 * cron jobs. It lets the cron scheduler and a persistence module meet without depending on each other.
 */
package dev.vertique.job.control;
