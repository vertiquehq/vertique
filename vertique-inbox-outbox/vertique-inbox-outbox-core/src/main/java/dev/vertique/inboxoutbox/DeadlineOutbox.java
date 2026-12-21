// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * INTERNAL framework seam — consumed by sibling framework modules; not an application contract and outside the
 * maturity promise. Applications use {@link OutboxService}.
 *
 * <p>An {@link OutboxService} that can also record an entry only while a deadline has not passed.
 *
 * <p>Implementations decide admission inside the caller's transaction using database time after the
 * insert has finished waiting. Commit may finish later. Each delivery attempt still needs a fresh check.
 * Only {@link #publishBefore} accepts the reserved {@link #DESTINATION_TYPE}.
 */
public interface DeadlineOutbox extends OutboxService {

    /** The destination type reserved for entries written by {@link #publishBefore}. */
    DestinationType DESTINATION_TYPE = DestinationType.of("WF_DEADLINE_V1");

    /**
     * Records the entry in the caller's transaction only if {@code deadline} has not passed.
     *
     * <p>The entry must have {@link #DESTINATION_TYPE} and an immediate {@link OutboxReplyControl}.
     * The handle joins the instance UUID and the wait UUID with one colon. Both use canonical lowercase
     * text. The wait UUID must be version 4 with the RFC variant. Omit {@code scheduledAt},
     * {@code availableAt} and delayed-job control. Headers, scope
     * and attempt limit follow {@link #publish}. A request that breaks a rule, or whose {@code deadline} is
     * not a whole number of microseconds in the years 0001 to 9999 UTC, or whose {@code budget} is not a
     * positive whole number of milliseconds that fits a {@code long}, fails the returned future and writes
     * nothing.
     *
     * <p>The admission time is a database clock reading taken after the write has stopped waiting, and the expiry
     * is the earlier of {@code deadline} and the admission time plus {@code budget}. A reading at or after
     * {@code deadline} leaves no row or notification.
     *
     * @param tx       open database transaction to use for the outbox insert
     * @param entry    the outbox entry describing the side effect to be delivered
     * @param deadline the instant before which the entry must be admitted
     * @param budget   maximum time after admission to await a reply
     * @return a {@link Future} that completes with the admission, or empty when the deadline had
     *         passed and nothing was written; a database error, or a result that is not exactly the
     *         admission or the elapsed outcome, fails the future and is never reported as an elapsed deadline
     */
    Future<Optional<DeadlineWrite>> publishBefore(SqlClient tx, OutboxEntry entry, Instant deadline, Duration budget);
}
