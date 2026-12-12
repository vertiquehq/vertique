// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.runtime.authz;

import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.security.authz.ActionContributor;
import dev.vertique.security.authz.Authorizer;
import dev.vertique.security.scope.EffectiveScopeGrants;
import dev.vertique.security.scope.ScopeGrantMappings;
import dev.vertique.security.scope.ScopeGrantsResolver;
import java.util.List;
import java.util.Optional;

/**
 * Registers the scope action and selects an application resolver or the built-in policy.
 * Included by {@link SecurityAuthzModule}. Applications supplying their own authorizer and
 * registry can include this module directly and collect the action contributor.
 */
@Module
public abstract class ScopeGrantsModule {
    private ScopeGrantsModule() {}

    @BindsOptionalOf
    abstract ScopeGrantsResolver applicationResolver();

    @BindsOptionalOf
    abstract ScopeGrantMappings mappings();

    @Provides
    @IntoSet
    static ActionContributor scopeActions() {
        return new ScopeGrantsActionContributor();
    }

    @Provides
    @EffectiveScopeGrants
    static ScopeGrantsResolver resolver(
            Optional<ScopeGrantsResolver> application, Authorizer authorizer, Optional<ScopeGrantMappings> mappings) {
        return application.orElseGet(() -> new DefaultScopeGrantsResolver(
                authorizer, mappings.map(ScopeGrantMappings::mappings).orElseGet(List::of)));
    }
}
