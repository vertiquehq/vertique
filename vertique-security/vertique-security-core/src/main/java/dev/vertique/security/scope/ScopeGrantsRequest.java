// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.scope;

import dev.vertique.core.scope.ScopeKey;
import dev.vertique.security.SecurityContext;
import java.util.Objects;
import java.util.Optional;

/**
 * Inputs captured from a live request before asynchronous work.
 * @param security original verified context including any delegation constraints
 * @param selectedScope bound execution scope, empty when absent. Selection itself confers no access.
 */
public record ScopeGrantsRequest(SecurityContext security, Optional<ScopeKey> selectedScope) {
    /**
     * Requires both the context and the selection container.
     * @throws NullPointerException if either component is null
     */
    public ScopeGrantsRequest {
        Objects.requireNonNull(security, "security");
        Objects.requireNonNull(selectedScope, "selectedScope");
    }
}
