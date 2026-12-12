// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.config;

import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.security.authz.AuthorityKind;
import java.util.List;

/**
 * Application settings for the default scope resolver.
 * @param mappings ordered mapping settings, empty when absent
 */
public record ScopeGrantsConfig(List<ScopeGrantMappingConfig> mappings) {
    /** Defaults an absent list to empty and snapshots the entries. */
    public ScopeGrantsConfig {
        if (mappings == null) {
            mappings = List.of();
        }
        for (int i = 0; i < mappings.size(); i++) {
            var rule = mappings.get(i);
            String path = "authorization.scopeGrants.mappings[" + i + "]";
            if (rule == null || rule.kind() == null) {
                throw new ConfigurationException(path + ".kind is required");
            }
            try {
                AuthorityKind.valueOf(rule.kind());
            } catch (IllegalArgumentException unknown) {
                throw new ConfigurationException(path + ".kind must name an authority kind");
            }
            String prefix = rule.prefix();
            if (rule.unprefixed() ? prefix != null : prefix == null || prefix.isBlank()) {
                throw new ConfigurationException(path + " requires either a non-blank prefix or unprefixed=true");
            }
        }
        mappings = List.copyOf(mappings);
    }
}
