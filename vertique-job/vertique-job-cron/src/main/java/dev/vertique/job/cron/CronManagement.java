// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import dev.vertique.job.cron.admin.ManagedCronJob;
import java.util.Set;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>The cron administration settings a {@link CronScheduler} is built with: the application's job selections. The
 * control state of the selected jobs is read and written through the scheduler's own
 * {@link dev.vertique.job.CronRepository}. Applications include
 * {@code dev.vertique.job.cron.dagger.CronAdministrationModule} instead of constructing this.
 *
 * @param selections the selected jobs; may be empty
 */
public record CronManagement(Set<ManagedCronJob> selections) {

    /** Copies the selections. */
    public CronManagement {
        selections = Set.copyOf(selections);
    }
}
