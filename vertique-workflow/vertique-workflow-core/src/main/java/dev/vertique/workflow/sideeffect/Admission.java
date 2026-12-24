// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.sideeffect;

import java.time.Instant;
import java.util.Objects;

/**
 * The result of a guarded write in the caller's transaction. Either way a row exists once that transaction commits: an
 * admitted call is waiting for delivery, and an elapsed one is already settled and is never sent.
 *
 * <p>The two cases are closed.
 */
public sealed interface Admission {

    /** Returns the identifier of the written outbox entry. */
    long entryId();

    /** Returns the exclusive cutoff for delivery and replies; never {@code null}. */
    Instant expiresAt();

    /**
     * The call was admitted before its cutoff.
     *
     * @param entryId identifier of the outbox entry
     * @param admittedAt final database time sampled after insert waits, strictly before the deadline
     * @param expiresAt exclusive cutoff for delivery and replies, the earlier of the deadline and the admission
     *     time plus the reply budget
     */
    record Admitted(long entryId, Instant admittedAt, Instant expiresAt) implements Admission {

        /**
         * Creates an admitted result.
         *
         * @throws NullPointerException if {@code admittedAt} or {@code expiresAt} is {@code null}
         */
        public Admitted {
            Objects.requireNonNull(admittedAt, "admittedAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    /**
     * The cutoff had already been reached when the write observed its clock; the written row is settled and is never
     * sent.
     *
     * @param entryId identifier of the outbox entry
     * @param checkedAt the database time of the check
     * @param expiresAt the cutoff that had been reached
     */
    record Elapsed(long entryId, Instant checkedAt, Instant expiresAt) implements Admission {

        /**
         * Creates an elapsed result.
         *
         * @throws NullPointerException if {@code checkedAt} or {@code expiresAt} is {@code null}
         */
        public Elapsed {
            Objects.requireNonNull(checkedAt, "checkedAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }
}
