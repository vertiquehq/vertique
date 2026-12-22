// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import java.time.Instant;

/**
 * The result of writing one outbox entry, as {@link OutboxService#publish} and {@link OutboxRepository#insert}
 * return it. Every successful write stores exactly one row and names it through {@link #entryId()}.
 *
 * <p><b>Cases.</b> There are exactly two: {@link Admitted} and {@link Expired}. The set is closed, so a switch over
 * the sealed type needs no default branch. Adding a case, or a component to a record, is a breaking change that
 * needs its own decision.
 *
 * <p><b>Construction.</b> Repository implementers construct the result through the public record constructors of
 * {@link Admitted} and {@link Expired}. Callers read the values through the accessors or match the cases.
 *
 * <p><b>Meaning is conditioned on the commit.</b> Both cases describe the row as written in the caller's
 * transaction. They hold only if that transaction commits: a rollback removes the row whichever case was returned.
 */
public sealed interface OutboxAdmission {

    /**
     * Returns the surrogate primary key of the written outbox row.
     *
     * @return the row id
     */
    long entryId();

    /**
     * Returns the effective expiry: the earlier of the entry's {@code expiresAt} and the admission time plus its
     * {@code timeToLive}.
     *
     * @return the effective expiry, or {@code null} for an entry without expiry
     */
    Instant expiresAt();

    /**
     * The row was written. If the transaction commits, the relay delivers it before its expiry or retires it.
     *
     * @param entryId    the surrogate primary key of the written row
     * @param admittedAt the database time of admission: the row's {@code created_at} for an entry without expiry,
     *                   the fresh clock sample taken after every wait of the insert for an entry with expiry
     * @param expiresAt  the effective expiry, or {@code null} for an entry without expiry
     */
    record Admitted(long entryId, Instant admittedAt, Instant expiresAt) implements OutboxAdmission {}

    /**
     * The cutoff had passed at the write. If the transaction commits, the row is stored already settled as expired
     * and is never sent.
     *
     * @param entryId   the surrogate primary key of the written, already settled row
     * @param checkedAt the database time at which the cutoff was found passed
     * @param expiresAt the effective expiry
     */
    record Expired(long entryId, Instant checkedAt, Instant expiresAt) implements OutboxAdmission {}
}
