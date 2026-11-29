// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.openapi.docs.fixture.responses.it;

import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.rest.core.dagger.JaxRsResources;
import dev.vertique.rest.jaxrs.runtime.GeneratedRestApplicationRegistration;
import java.util.List;

/**
 * Registers the application {@code wrappers}, declared by {@link WrapperApi}, exactly as the
 * generated registration module would, and contributes its resource.
 */
@Module
public final class WrapperApplicationModule {

    private WrapperApplicationModule() {}

    /**
     * Registers {@link WrapperApi}.
     *
     * @return the registration
     */
    @Provides
    @IntoSet
    static GeneratedRestApplicationRegistration registration() {
        return ResponseApplicationModules.register(
                WrapperApi.class, WrapperApi.NAME, WrapperApi.PATH, List.of(WrapperResource.class));
    }

    /**
     * Contributes {@link WrapperResource}.
     *
     * @return a new resource instance
     */
    @Provides
    @IntoSet
    @JaxRsResources
    static Object wrapperResource() {
        return new WrapperResource();
    }
}
