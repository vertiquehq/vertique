// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import java.time.Instant;

/**
 * INTERNAL framework seam — consumed by sibling framework modules; not an application contract and outside the
 * maturity promise.
 *
 * <p>The outcome of a deadline-guarded outbox write that was admitted, as
 * {@link DeadlineOutbox#publishBefore} returns it.
 *
 * <p><b>Record evolution.</b> Components may be added in a later release without notice. Read the values through
 * the accessors and let only the framework construct the record: code that constructs it, or deconstructs it with
 * a record pattern, breaks when a component is added.
 *
 * @param entryId    the surrogate primary key of the inserted outbox entry
 * @param admittedAt the database time at which the write was admitted, read after the write stopped waiting
 * @param expiresAt  exclusive cutoff for new delivery permissions and first replies, at or before the deadline
 */
public record DeadlineWrite(long entryId, Instant admittedAt, Instant expiresAt) {}
