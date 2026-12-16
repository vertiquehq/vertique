// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

import jakarta.annotation.Nullable;
import java.util.Objects;
import java.util.UUID;

/**
 * The bounded diagnostic text of one job execution. Each text is cut at 4,096 Unicode code points and is otherwise
 * unredacted application content.
 *
 * @param executionId             the execution ID
 * @param scopeKey                the stored scope of the execution
 * @param errorMessage            the stored error message, possibly cut, or {@code null}
 * @param errorMessageTruncated   whether the stored error message is longer than the returned one
 * @param progressStatus          the stored progress status text, possibly cut, or {@code null}
 * @param progressStatusTruncated whether the stored status text is longer than the returned one
 */
public record JobDiagnostics(
        UUID executionId,
        String scopeKey,
        @Nullable String errorMessage,
        boolean errorMessageTruncated,
        @Nullable String progressStatus,
        boolean progressStatusTruncated) {

    /** Requires the components that are always present. */
    public JobDiagnostics {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(scopeKey, "scopeKey");
    }
}
