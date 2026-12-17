// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import jakarta.annotation.Nullable;
import java.util.Objects;
import java.util.UUID;

/**
 * The stored input of one job execution, as JSON text. It is unredacted application content.
 *
 * @param executionId    the execution ID
 * @param scopeKey       the stored scope of the execution
 * @param payloadJson    the stored payload as JSON text, which can be a scalar, or {@code null} when none is stored
 * @param parametersJson the stored parameters as JSON text, or {@code null} when none are stored
 */
public record JobInput(
        UUID executionId,
        String scopeKey,
        @Nullable String payloadJson,
        @Nullable String parametersJson) {

    /** Requires the components that are always present. */
    public JobInput {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(scopeKey, "scopeKey");
    }
}
