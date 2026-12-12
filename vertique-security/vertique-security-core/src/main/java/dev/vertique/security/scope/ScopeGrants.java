// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.scope;

import dev.vertique.core.scope.ScopeKey;
import java.util.Set;

/**
 * Immutable scope membership for one caller. A grant never supplies permission to perform an operation.
 * Keys are exact and case sensitive. No key is a wildcard.
 */
public sealed interface ScopeGrants permits ScopeGrants.All, ScopeGrants.Only {
    /** @return access to every valid scope */
    static ScopeGrants all() {
        return new All();
    }

    /** @return access to no scopes */
    static ScopeGrants none() {
        return of(Set.of());
    }

    /**
     * @param scopeKeys exact scope keys to snapshot
     * @return finite membership, empty when the input is empty
     * @throws IllegalArgumentException if a key is null or invalid
     */
    static ScopeGrants of(Set<String> scopeKeys) {
        return new Only(scopeKeys);
    }

    /**
     * @param scopeKey exact key to check
     * @return whether the key belongs to these grants
     * @throws IllegalArgumentException if the key is null or invalid
     */
    boolean permits(String scopeKey);

    /** Membership includes any valid key, including keys created after resolution. */
    record All() implements ScopeGrants {
        @Override
        public boolean permits(String scopeKey) {
            ScopeKey.requireValid(scopeKey);
            return true;
        }
    }

    /**
     * Finite membership. An empty set permits nothing.
     * @param scopeKeys immutable snapshot of valid keys
     */
    record Only(Set<String> scopeKeys) implements ScopeGrants {
        /**
         * Validates before copying to report invalid elements consistently with lookup.
         * @throws IllegalArgumentException if any key is null or invalid
         */
        public Only {
            scopeKeys.forEach(ScopeKey::requireValid);
            scopeKeys = Set.copyOf(scopeKeys);
        }

        @Override
        public boolean permits(String scopeKey) {
            return scopeKeys.contains(ScopeKey.requireValid(scopeKey));
        }
    }
}
