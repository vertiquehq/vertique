// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.dagger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.job.control.CronControlStore;
import dev.vertique.job.cron.CronManagement;
import dev.vertique.job.cron.CronScheduler;
import dev.vertique.job.cron.admin.CronAdministration;
import dev.vertique.job.cron.admin.ManagedCronJob;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Tests the providers of {@link CronAdministrationModule} and the validation of {@link ManagedCronJob}. */
@DisplayName("Cron administration wiring")
class CronAdministrationModuleTest {

    @Test
    @DisplayName("the settings carry the selections and the bound store")
    void settingsWithStore() {
        Set<ManagedCronJob> selections = Set.of(new ManagedCronJob("job", true));
        CronControlStore store = mock(CronControlStore.class);

        CronManagement settings = CronAdministrationModule.cronManagement(selections, Optional.of(store));

        assertEquals(selections, settings.selections());
        assertSame(store, settings.store());
    }

    @Test
    @DisplayName("a missing store is carried as absent for the scheduler to reject at startup")
    void settingsWithoutStore() {
        assertNull(CronAdministrationModule.cronManagement(Set.of(), Optional.empty())
                .store());
    }

    @Test
    @DisplayName("the administration API is the scheduler's own")
    void administrationComesFromScheduler() {
        CronScheduler scheduler = mock(CronScheduler.class);
        CronAdministration administration = mock(CronAdministration.class);
        when(scheduler.administration()).thenReturn(administration);

        assertSame(administration, CronAdministrationModule.cronAdministration(scheduler));
    }

    @Test
    @DisplayName("a selection rejects a job id that cannot identify a job")
    void invalidSelection() {
        assertThrows(IllegalArgumentException.class, () -> new ManagedCronJob(" "));
        assertThrows(IllegalArgumentException.class, () -> new ManagedCronJob("a\nb"));
        assertThrows(IllegalArgumentException.class, () -> new ManagedCronJob("x".repeat(256)));
    }
}
