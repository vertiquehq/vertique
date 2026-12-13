// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.registry.store;

import jakarta.annotation.Nullable;
import java.util.Set;

/**
 * Selection of definition records by scope, definition id and status; a {@code null} component selects every value.
 *
 * @param definitionId the exact definition id to select, or {@code null} for every id
 * @param statuses the statuses to select, or {@code null} for every status
 * @param scopeKeys selected definition scopes, empty for no rows or {@code null} to omit this condition
 */
public record DefinitionFilter(
        @Nullable String definitionId,
        @Nullable Set<DefinitionStatus> statuses,
        @Nullable Set<String> scopeKeys) {
    public DefinitionFilter {
        if (definitionId != null) DefinitionValues.text(definitionId, "definitionId", 255, true);
        if (scopeKeys != null) {
            scopeKeys = Set.copyOf(scopeKeys);
            for (String key : scopeKeys) DefinitionValues.text(key, "scopeKey", 255, true);
        }
        if (statuses != null) statuses = Set.copyOf(statuses);
    }
}
