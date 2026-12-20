// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.time.Instant;
import java.util.UUID;

/**
 * INTERNAL framework seam: the ephemeral relay control of one claim of a reserved deadline entry.
 *
 * <p>The relay projects a claim from the columns of the row it has just claimed and hands it only to a
 * {@link DeadlineHandler}. It is never stored, never given to a publish observer and never written to delivery
 * JSON. Implementations keep their control values out of {@link Object#toString()}.
 */
public interface DeadlineClaim {

    /**
     * The identifier of the claimed entry.
     *
     * @return the entry id
     */
    long entryId();

    /**
     * The durable row-carrier identity of the claimed entry.
     *
     * @return the carrier id
     */
    UUID carrierId();

    /**
     * The token of this claim, distinct for every claim of the entry.
     *
     * @return the claim generation
     */
    UUID generation();

    /**
     * The scope key of the claimed entry.
     *
     * @return the normalized scope key
     */
    String scopeKey();

    /**
     * The destination (target) of the claimed entry.
     *
     * @return the target
     */
    String target();

    /**
     * The cutoff of the entry.
     *
     * @return the deadline
     */
    Instant deadline();

    /**
     * The time after which the entry is no longer delivered.
     *
     * @return the expiry
     */
    Instant expiresAt();

    /**
     * Checks inside the caller's transaction whether this claim may still deliver.
     *
     * @param tx         the open transaction to read and lock in
     * @param unanswered whether the caller has established that the wait the entry belongs to is still unanswered
     * @return the permission
     */
    Future<Permit> check(SqlClient tx, boolean unanswered);
}
