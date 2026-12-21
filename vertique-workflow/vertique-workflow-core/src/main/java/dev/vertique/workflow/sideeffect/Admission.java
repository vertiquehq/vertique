// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.sideeffect;

import java.time.Instant;
import java.util.Objects;

/**
 * A guarded write in the caller's transaction. The record becomes durable when that transaction commits.
 *
 * @param entryId identifier of the outbox entry
 * @param admittedAt final database time sampled after insert waits, strictly before the deadline
 * @param expiresAt exclusive cutoff for delivery and replies, the earlier of the deadline and the admission
 *     time plus the reply budget
 */
public record Admission(long entryId, Instant admittedAt, Instant expiresAt) {

    /**
     * Creates an admission.
     *
     * @throws NullPointerException if {@code admittedAt} or {@code expiresAt} is {@code null}
     */
    public Admission {
        Objects.requireNonNull(admittedAt, "admittedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
