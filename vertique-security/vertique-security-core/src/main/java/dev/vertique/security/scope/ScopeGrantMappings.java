// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.scope;

import java.util.List;

/**
 * Optional configuration for the default resolver, independent of the configuration source.
 * @param mappings immutable mapping rules, empty to keep default-only resolution on ordinary denial
 */
public record ScopeGrantMappings(List<ScopeGrantMapping> mappings) {
    /** Snapshots the rules. */
    public ScopeGrantMappings {
        mappings = List.copyOf(mappings);
    }
}
