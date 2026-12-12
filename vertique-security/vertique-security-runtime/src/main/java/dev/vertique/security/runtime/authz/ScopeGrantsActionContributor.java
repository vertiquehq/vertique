// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.runtime.authz;

import dev.vertique.security.authz.ActionContributor;
import dev.vertique.security.authz.ActionDefinition;
import dev.vertique.security.authz.ActionRef;
import java.util.List;

final class ScopeGrantsActionContributor implements ActionContributor {
    static final ActionRef ACCESS_ALL = ActionRef.of("security", "scope", "accessall");

    @Override
    public List<ActionDefinition> actions() {
        return List.of(new ActionDefinition(ACCESS_ALL));
    }
}
