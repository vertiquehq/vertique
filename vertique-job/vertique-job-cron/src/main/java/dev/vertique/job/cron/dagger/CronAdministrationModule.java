// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.dagger;

import dagger.Module;
import dagger.Provides;
import dagger.multibindings.Multibinds;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.job.cron.CronManagement;
import dev.vertique.job.cron.CronScheduler;
import dev.vertique.job.cron.admin.CronAdministration;
import dev.vertique.job.cron.admin.ManagedCronJob;
import jakarta.inject.Singleton;
import java.util.Optional;
import java.util.Set;

/**
 * Dagger module that enables {@link CronAdministration} for the jobs an application selects.
 *
 * <p>Include it next to {@link CronPersistenceModule}, which takes the {@link dev.vertique.job.CronRepository} that
 * holds the control state from a persistence module (such as one from
 * {@code dev.vertique:vertique-job-postgresql}), and contribute one {@link ManagedCronJob} per job:
 *
 * <pre>{@code
 * @Provides @IntoSet
 * static ManagedCronJob invoiceReminders() {
 *     return new ManagedCronJob("invoice-reminders", true);
 * }
 * }</pre>
 *
 * <p>No job is selected by default. A selection that cannot be honored fails scheduler startup.
 */
@Module(includes = CronBaseModule.class)
public abstract class CronAdministrationModule {

    /**
     * Declares the selection multibinding, empty unless the application contributes to it.
     *
     * @return the selected jobs
     */
    @Multibinds
    abstract Set<ManagedCronJob> managedCronJobs();

    /**
     * Provides the settings the scheduler providers enable administration with.
     *
     * @param holder the live caller context when installed
     * @param selections the selected jobs
     * @return the administration settings
     */
    @Provides
    @Singleton
    static CronManagement cronManagement(Set<ManagedCronJob> selections, Optional<ContextHolder> holder) {
        return new CronManagement(selections, holder.orElse(null));
    }

    /**
     * Provides the administration API of the application's cron scheduler.
     *
     * @param scheduler the cron scheduler, built with the settings above
     * @return the administration API
     */
    @Provides
    @Singleton
    static CronAdministration cronAdministration(CronScheduler scheduler) {
        return scheduler.administration();
    }
}
