// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.dagger;

import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.Multibinds;
import dev.vertique.job.control.CronControlStore;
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
 * <p>Include it next to {@link CronPersistenceModule} together with a module that provides the cron control store
 * ({@code CronControlPostgresqlModule} from {@code dev.vertique:vertique-job-postgresql}), and contribute one
 * {@link ManagedCronJob} per job:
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
     * Declares the control store as optional, so a missing persistence module is reported as a startup error that
     * names the selection.
     *
     * @return the optional control store
     */
    @BindsOptionalOf
    abstract CronControlStore cronControlStore();

    /**
     * Provides the settings the scheduler providers enable administration with.
     *
     * @param selections the selected jobs
     * @param store      the control store, if one is bound
     * @return the administration settings
     */
    @Provides
    @Singleton
    static CronManagement cronManagement(Set<ManagedCronJob> selections, Optional<CronControlStore> store) {
        return new CronManagement(selections, store.orElse(null));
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
