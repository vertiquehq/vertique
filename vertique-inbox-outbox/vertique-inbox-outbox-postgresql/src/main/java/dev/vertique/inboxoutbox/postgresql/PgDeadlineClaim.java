// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.Permit;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.SqlClient;
import java.time.Instant;
import java.util.UUID;

/**
 * The claim of one reserved deadline entry, projected from the columns of the row the relay has just claimed.
 *
 * <p>Besides the control the interface exposes, the claim keeps the owner, the event type, the admission time and the
 * delivery metadata of the row as claimed, so that {@link #check(SqlClient, boolean)} can tell a row that still is the
 * one it claimed from a row that was changed. None of these values appears in {@link #toString()}.
 *
 * @param entryId    the identifier of the claimed entry
 * @param carrierId  the durable row-carrier identity
 * @param generation the token of this claim
 * @param scopeKey   the normalized scope key
 * @param target     the destination of the entry
 * @param deadline   the cutoff
 * @param expiresAt  the time after which the entry is no longer delivered
 * @param claimedBy  the identity of the relay worker that holds the claim
 * @param eventType  the stored event type, which names the service operation
 * @param admittedAt the database time at which the guarded write admitted the entry
 * @param metadata   the delivery metadata of the entry as claimed, including its reply handle
 * @param checks     the statements and failure translation of the check
 */
record PgDeadlineClaim(
        long entryId,
        UUID carrierId,
        UUID generation,
        String scopeKey,
        String target,
        Instant deadline,
        Instant expiresAt,
        String claimedBy,
        String eventType,
        Instant admittedAt,
        JsonObject metadata,
        DeadlineClaimChecks checks)
        implements DeadlineClaim {

    @Override
    public Future<Permit> check(SqlClient tx, boolean unanswered) {
        return checks.check(this, tx, unanswered);
    }

    @Override
    public String toString() {
        return "DeadlineClaim[redacted]";
    }
}
