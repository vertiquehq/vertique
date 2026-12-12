// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.scope;

import dev.vertique.security.authz.AuthorityKind;
import java.util.Objects;
import java.util.Optional;

/**
 * One literal mapping from actor authorities to scope keys.
 * @param kind exact authority kind
 * @param prefix prefix to remove once, or empty to deliberately use entire values
 */
public record ScopeGrantMapping(AuthorityKind kind, Optional<String> prefix) {
    /**
     * Validates the mode without normalizing the prefix.
     * @throws IllegalArgumentException if a present prefix is blank
     */
    public ScopeGrantMapping {
        Objects.requireNonNull(kind, "kind");
        if (prefix.isPresent() && prefix.get().isBlank()) {
            throw new IllegalArgumentException("A scope mapping prefix must not be blank");
        }
    }
}
