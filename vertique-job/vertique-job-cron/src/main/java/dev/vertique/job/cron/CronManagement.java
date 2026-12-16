// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron;

import dev.vertique.job.control.CronControlStore;
import dev.vertique.job.cron.admin.ManagedCronJob;
import jakarta.annotation.Nullable;
import java.util.Set;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>The cron administration settings a {@link CronScheduler} is built with: the application's job selections and the
 * control store, if one is bound. Applications include
 * {@code dev.vertique.job.cron.dagger.CronAdministrationModule} instead of constructing this.
 *
 * @param selections the selected jobs; may be empty
 * @param store      the bound control store, or {@code null} if none is bound; required when a job is selected
 */
public record CronManagement(
        Set<ManagedCronJob> selections, @Nullable CronControlStore store) {

    /** Copies the selections. */
    public CronManagement {
        selections = Set.copyOf(selections);
    }
}
