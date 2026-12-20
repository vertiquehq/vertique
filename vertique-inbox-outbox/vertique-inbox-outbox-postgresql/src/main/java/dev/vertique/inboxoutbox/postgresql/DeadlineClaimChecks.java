// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dev.vertique.core.scope.ScopeKey;
import dev.vertique.inboxoutbox.OutboxEntryState;
import dev.vertique.inboxoutbox.Permit;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.function.Function;

/**
 * The check of a {@link PgDeadlineClaim}: whether the claim still owns its row and may still deliver.
 *
 * <p>The check runs on the caller's transaction, which the caller has already used to lock whatever decides whether
 * the entry is still wanted, and takes the lock of the row after it. Three statements follow, each after the one
 * before it completed. The first locks the row and waits for any holder, bounded by the {@code lock_timeout} the
 * caller set. The second reads the row afresh, so the answer reflects the committed row the lock now protects, not a
 * snapshot from before the wait. The third reads {@code clock_timestamp()}, after every wait and after the control of
 * the row was compared with the claim. The check writes nothing, calls no service and logs nothing.
 *
 * <p>The answer is {@link Permit#LOST} for a row that is gone, no longer processing, or held by another owner or
 * generation, whatever the time. Otherwise the claimed control must be intact: a row whose control is invalid or
 * differs from the claim fails the check, and so never permits a send. An intact claim answers
 * {@link Permit#EXPIRED} at or after its expiry, and before it {@link Permit#SEND} for an unanswered wait and
 * {@link Permit#CLOSED} for any other.
 */
final class DeadlineClaimChecks {

    /** The constant failure of a check whose row no longer carries the control it was claimed with. */
    private static final String CONTROL_CHANGED = "A deadline claim no longer matches its entry";

    private static final String COL_SAMPLED_AT = "sampled_at";

    private final String sqlLock;
    private final String sqlRead;
    private final Function<Throwable, Throwable> translate;

    /**
     * Creates the checks for one outbox table.
     *
     * @param outbox    the table reference, qualified with its schema when the placement has one
     * @param translate maps a failure of a statement to the failure the caller sees
     */
    DeadlineClaimChecks(String outbox, Function<Throwable, Throwable> translate) {
        this.sqlLock = "SELECT id FROM " + outbox + " WHERE id = $1 FOR UPDATE";
        this.sqlRead = "SELECT state, claimed_by, claim_generation, " + DeadlineControl.COLUMNS + " FROM " + outbox
                + " WHERE id = $1";
        this.translate = translate;
    }

    /**
     * Checks a claim on the caller's transaction.
     *
     * @param claim      the claim to check
     * @param tx         the open transaction to lock and read in
     * @param unanswered whether the caller has established that the wait of the entry is still unanswered
     * @return the permission; a failed future when the statements fail or the control of the row changed
     */
    Future<Permit> check(PgDeadlineClaim claim, SqlClient tx, boolean unanswered) {
        Tuple id = Tuple.of(claim.entryId());
        return query(tx, sqlLock, id)
                .compose(locked -> query(tx, sqlRead, id))
                .compose(rows -> decide(claim, tx, rows, unanswered));
    }

    private Future<Permit> decide(PgDeadlineClaim claim, SqlClient tx, RowSet<Row> rows, boolean unanswered) {
        try {
            if (rows.size() == 0) {
                return Future.succeededFuture(Permit.LOST);
            }
            Row row = rows.iterator().next();
            if (!holds(claim, row)) {
                return Future.succeededFuture(Permit.LOST);
            }
            if (!DeadlineControl.valid(row) || !unchanged(claim, row)) {
                return Future.failedFuture(new IllegalStateException(CONTROL_CHANGED));
            }
        } catch (RuntimeException unreadable) {
            return Future.failedFuture(new IllegalStateException(CONTROL_CHANGED));
        }
        return permit(claim, tx, unanswered);
    }

    /** Reads the clock last, after the row is known to be the claimed one, and decides by it. */
    private Future<Permit> permit(PgDeadlineClaim claim, SqlClient tx, boolean unanswered) {
        return query(tx, "SELECT clock_timestamp() AS " + COL_SAMPLED_AT, Tuple.tuple())
                .compose(clock -> {
                    OffsetDateTime sampled = clock.iterator().next().getOffsetDateTime(COL_SAMPLED_AT);
                    if (sampled == null) {
                        return Future.<Permit>failedFuture(new IllegalStateException(CONTROL_CHANGED));
                    }
                    if (!sampled.toInstant().isBefore(claim.expiresAt())) {
                        return Future.succeededFuture(Permit.EXPIRED);
                    }
                    return Future.succeededFuture(unanswered ? Permit.SEND : Permit.CLOSED);
                });
    }

    /** Whether the row is still processing under the owner and generation of the claim. */
    private static boolean holds(PgDeadlineClaim claim, Row row) {
        return OutboxEntryState.PROCESSING.name().equals(row.getString(OutboxRecordMapper.COL_STATE))
                && Objects.equals(claim.claimedBy(), row.getString(OutboxRecordMapper.COL_CLAIMED_BY))
                && claim.generation().equals(row.getUUID(OutboxRecordMapper.COL_CLAIM_GENERATION));
    }

    /** Whether the immutable identity and control of the row are those the claim was made with. */
    private static boolean unchanged(PgDeadlineClaim claim, Row row) {
        JsonObject metadata = row.getJsonObject(OutboxRecordMapper.COL_METADATA);
        return claim.carrierId().equals(row.getUUID(OutboxRecordMapper.COL_CARRIER_ID))
                && claim.scopeKey().equals(ScopeKey.orDefault(row.getString(OutboxRecordMapper.COL_SCOPE_KEY)))
                && claim.target().equals(row.getString(OutboxRecordMapper.COL_DESTINATION))
                && claim.eventType().equals(row.getString(OutboxRecordMapper.COL_EVENT_TYPE))
                && claim.deadline()
                        .equals(OutboxRecordMapper.toInstant(row.getOffsetDateTime(OutboxRecordMapper.COL_DEADLINE_AT)))
                && claim.expiresAt()
                        .equals(OutboxRecordMapper.toInstant(row.getOffsetDateTime(OutboxRecordMapper.COL_EXPIRES_AT)))
                && claim.admittedAt()
                        .equals(OutboxRecordMapper.toInstant(row.getOffsetDateTime(OutboxRecordMapper.COL_ADMITTED_AT)))
                && claim.metadata().equals(metadata);
    }

    private Future<RowSet<Row>> query(SqlClient tx, String sql, Tuple params) {
        return tx.preparedQuery(sql).execute(params).recover(t -> Future.failedFuture(translate.apply(t)));
    }
}
