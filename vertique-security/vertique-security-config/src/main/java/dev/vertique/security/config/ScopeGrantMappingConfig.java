// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.config;

import jakarta.annotation.Nullable;

/**
 * An authority mapping in {@code authorization.scopeGrants.mappings}.
 * @param kind exact name of the authority kind
 * @param prefix literal non-blank prefix to strip, absent for unprefixed values
 * @param unprefixed true only when the entire authority value is a scope key
 */
public record ScopeGrantMappingConfig(String kind, @Nullable String prefix, boolean unprefixed) {}
