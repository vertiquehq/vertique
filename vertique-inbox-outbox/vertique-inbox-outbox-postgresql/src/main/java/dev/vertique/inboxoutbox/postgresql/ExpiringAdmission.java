// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.PayloadCodec;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.UUID;

/**
 * The guarded write of an outbox entry that expires, for any destination type: the statements and the decision of
 * {@link PgInboxOutboxRepository#insert} for an entry with an expiry.
 *
 * <p>The write runs on one transaction connection, inside a savepoint of its own, in three statements. It takes
 * {@code ROW EXCLUSIVE} on the outbox table, the lock of an ordinary insert. A provisional insert always writes the
 * row. The insert can wait after its first clock reading, so a conditional update of the same private row then reads
 * the clock again, after every wait, and decides from that one reading A. For a reading before the effective expiry
 * the row stays pending with the expiry and an availability time derived from A. For a reading at or after it the same
 * update settles the row as published with the skip reason {@code EXPIRED} and A as its publication time, so no relay
 * ever claims it. The expiry is the earlier of the absolute limit and the reading plus the lifetime; either may be
 * absent. Each result carries the reading and the counts of written and present rows, so a schedule at or after the
 * expiry is told apart from a failure, and every other combination fails closed.
 *
 * <p>The savepoint is released when a row was written, whether admitted or settled as expired, and rolled back, then
 * released, when the schedule was refused or the write failed, so no row and no notification survive either. Only a
 * refused schedule leaves the caller's transaction usable: a failed statement ends the whole transaction, so after a
 * database error the savepoint rollback fails too and the caller's other work in that transaction is lost.
 *
 * <p>A {@link Pool} runs the write in a transaction of its own; any other client is the caller's transaction, on which
 * the write never begins or commits anything.
 */
final class ExpiringAdmission {

    private static final String SQL_SAVEPOINT = "SAVEPOINT vertique_expiring_write";
    private static final String SQL_ROLLBACK = "ROLLBACK TO SAVEPOINT vertique_expiring_write";
    private static final String SQL_RELEASE = "RELEASE SAVEPOINT vertique_expiring_write";

    private final String sqlLock;
    private final String sqlInsert;
    private final String sqlFinalize;

    /**
     * Creates the write for one outbox table.
     *
     * @param outbox the outbox table name, qualified as the repository qualifies it
     */
    ExpiringAdmission(String outbox) {
        this.sqlLock = "LOCK TABLE " + outbox + " IN ROW EXCLUSIVE MODE";
        // Parameters: $1 carrier, $2 aggregate type, $3 aggregate id, $4 event type, $5 destination, $6 destination
        // type, $7 payload, $8 headers, $9 metadata, $10 attempt limit, $11 scope, $12 scheduled time, $13 absolute
        // expiry, $14 lifetime in microseconds, $15 availability time. The row is always written; the finalising update
        // decides, and the row is private to the transaction until then.
        String expiry = expirySql("$13", "$14");
        this.sqlInsert = spanSql("$13", "$14")
                + ", w AS (INSERT INTO " + outbox
                + " (carrier_id, aggregate_type, aggregate_id, event_type, destination, destination_type, payload,"
                + " headers, metadata, scheduled_at, available_at, max_attempts, scope_key, expires_at)"
                + " SELECT CAST($1 AS uuid), CAST($2 AS varchar), CAST($3 AS varchar), CAST($4 AS varchar),"
                + " CAST($5 AS varchar), CAST($6 AS varchar), CAST($7 AS jsonb), CAST($8 AS jsonb),"
                + " CAST($9 AS jsonb), CAST($12 AS timestamptz), GREATEST(p.read_at, CAST($15 AS timestamptz), CAST($12 AS timestamptz)),"
                + " CAST($10 AS integer), CAST($11 AS varchar), " + expiry
                + " FROM span p"
                + " RETURNING id, state, available_at, expires_at, published_at)"
                + resultSql("CAST(NULL AS bigint)", "CAST(0 AS bigint)");
        // Parameters: $1 row id, $2 carrier, $3 absolute expiry, $4 lifetime in microseconds, $5 availability time. The
        // update waits for nothing: the row is private to the transaction and the insert trigger does not fire on an
        // update. One reading decides both outcomes: before the expiry the row stays pending, at or after it the row is
        // settled as expired.
        String expiryFinal = expirySql("$3", "$4");
        String row = "o.id = CAST($1 AS bigint) AND o.carrier_id = CAST($2 AS uuid) AND o.state = 'PENDING'";
        String live = "p.read_at < " + expiryFinal;
        this.sqlFinalize = spanSql("$3", "$4")
                + ", w AS (UPDATE " + outbox + " o SET expires_at = " + expiryFinal
                + ", state = CASE WHEN " + live + " THEN 'PENDING' ELSE 'PUBLISHED' END"
                + ", skip_reason = CASE WHEN " + live + " THEN NULL ELSE 'EXPIRED' END"
                + ", published_at = CASE WHEN " + live + " THEN NULL ELSE p.read_at END"
                + ", available_at = CASE WHEN " + live
                + " THEN GREATEST(p.read_at, CAST($5 AS timestamptz), o.scheduled_at) ELSE o.available_at END"
                + " FROM span p WHERE " + row
                + " AND (NOT (" + live + ") OR o.scheduled_at IS NULL OR o.scheduled_at < " + expiryFinal + ")"
                + " RETURNING o.id, o.state, o.available_at, o.expires_at, o.published_at)"
                + resultSql(
                        "(SELECT count(*) FROM " + outbox + " o WHERE " + row + ")",
                        "(SELECT count(*) FROM " + outbox + " o CROSS JOIN span p WHERE " + row + " AND " + live
                                + " AND o.scheduled_at >= " + expiryFinal + ")");
    }

    /**
     * Runs the guarded write: in a transaction of its own on a {@link Pool}, on the given connection otherwise.
     *
     * @param entry     the validated entry, carrying {@code expiresAt}, {@code timeToLive} or both
     * @param metadata  the metadata document to store
     * @param carrierId the row's carrier
     * @param tx        the caller's transaction, or a pool
     * @return the admission or the expired result naming the written row; failed with an
     *         {@link IllegalArgumentException} when the schedule is at or after the effective expiry
     */
    Future<OutboxAdmission> insert(OutboxEntry entry, OutboxMetadata metadata, UUID carrierId, SqlClient tx) {
        if (tx instanceof Pool pool) {
            return pool.withTransaction(connection -> write(entry, metadata, carrierId, connection));
        }
        return write(entry, metadata, carrierId, tx);
    }

    private Future<OutboxAdmission> write(OutboxEntry entry, OutboxMetadata metadata, UUID carrierId, SqlClient tx) {
        Limits limits = Limits.of(entry);
        JsonObject headers = entry.headers().isEmpty() ? null : new JsonObject(new LinkedHashMap<>(entry.headers()));
        Tuple params = Tuple.tuple()
                .addValue(carrierId)
                .addValue(entry.aggregateType())
                .addValue(entry.aggregateId())
                .addValue(entry.eventType())
                .addValue(entry.destination())
                .addValue(entry.destinationType().id())
                .addValue(PayloadCodec.encode(entry.payload()))
                .addValue(headers)
                .addValue(metadata.toJson())
                .addValue(entry.maxAttempts())
                .addValue(entry.scopeKey())
                .addValue(offset(entry.scheduledAt()))
                .addValue(offset(limits.cutoff()))
                .addValue(limits.lifetimeMicros())
                .addValue(offset(entry.availableAt()));
        return tx.query(SQL_SAVEPOINT)
                .execute()
                .compose(ignored -> tx.query(sqlLock).execute())
                .compose(ignored -> tx.preparedQuery(sqlInsert).execute(params))
                .compose(this::provisional)
                .compose(provisional -> finalizeAdmission(tx, carrierId, provisional, limits, entry))
                .compose(admission -> close(tx, false).map(admission), failure -> abandon(tx, failure));
    }

    /** The row the provisional insert wrote and the reading it was written at. */
    private record Provisional(long id, Instant sampledAt) {}

    /** Reads the provisional insert's one result row; anything but exactly one written row fails closed. */
    private Future<Provisional> provisional(RowSet<Row> rows) {
        if (rows.size() != 1) {
            return unexpected();
        }
        Row row = rows.iterator().next();
        OffsetDateTime sampledAt = row.getOffsetDateTime("sampled_at");
        Long written = row.getLong("written");
        Long id = row.getLong("id");
        if (sampledAt == null || id == null || !Long.valueOf(1L).equals(written)) {
            return unexpected();
        }
        return Future.succeededFuture(new Provisional(id, sampledAt.toInstant()));
    }

    /** Re-reads the clock after every wait of the insert and settles the provisional row against the expiry. */
    private Future<OutboxAdmission> finalizeAdmission(
            SqlClient tx, UUID carrierId, Provisional provisional, Limits limits, OutboxEntry entry) {
        Tuple params = Tuple.of(
                provisional.id(),
                carrierId,
                offset(limits.cutoff()),
                limits.lifetimeMicros(),
                offset(entry.availableAt()));
        return tx.preparedQuery(sqlFinalize)
                .execute(params)
                .compose(rows -> decide(rows, limits, delayed(entry), provisional));
    }

    /**
     * The one clock reading, and the exact microsecond arithmetic the expiry needs. {@code remaining_us} is the time
     * left to the absolute limit and {@code budget_us} the lifetime, both exact numerics, so no lifetime, however
     * large, can overflow here; each is NULL when its limit is absent.
     */
    private static String spanSql(String cutoff, String lifetime) {
        return "WITH sample AS MATERIALIZED (SELECT clock_timestamp() AS read_at),"
                + " span AS MATERIALIZED (SELECT s.read_at,"
                + " (EXTRACT(EPOCH FROM CAST(" + cutoff + " AS timestamptz)) - EXTRACT(EPOCH FROM s.read_at))"
                + " * 1000000 AS remaining_us,"
                + " CAST(CAST(" + lifetime + " AS bigint) AS numeric) AS budget_us FROM sample s)";
    }

    /**
     * The effective expiry: the absolute limit when there is no lifetime or the lifetime reaches it, compared as
     * numerics, otherwise the reading plus the lifetime as an interval of hours, minutes and seconds only. It has no
     * day or month component, so the sum does not depend on the session time zone. A missing limit never makes a
     * comparison NULL, because each branch tests for it first; the caller checks the stored expiry against exact
     * integer arithmetic.
     */
    private static String expirySql(String cutoff, String lifetime) {
        return "CASE WHEN p.budget_us IS NULL OR (p.remaining_us IS NOT NULL AND p.budget_us >= p.remaining_us)"
                + " THEN CAST(" + cutoff + " AS timestamptz)"
                + " ELSE p.read_at + make_interval("
                + "hours => CAST(div(p.budget_us, 3600000000) AS integer),"
                + " mins => CAST(div(mod(p.budget_us, 3600000000), 60000000) AS integer),"
                + " secs => CAST(mod(p.budget_us, 60000000) AS double precision) / 1000000) END";
    }

    /**
     * The result of both statements, always one row: the reading, the id and times of the row the CTE {@code w}
     * wrote (null when it wrote none), the count of rows it wrote, the {@code present} count and the {@code refused}
     * count of rows whose schedule is at or after the expiry.
     */
    private static String resultSql(String present, String refused) {
        return " SELECT s.read_at AS sampled_at, w.id, w.state, w.available_at, w.expires_at,"
                + " w.published_at,"
                + " (SELECT count(*) FROM w) AS written, " + present + " AS present, " + refused + " AS refused"
                + " FROM sample s LEFT JOIN w ON true";
    }

    /**
     * Reads the finalising update's one result row and decides between admission, a row settled as expired and a
     * refused schedule. Anything else fails: a row count other than one, a missing or backwards reading, a row that is
     * not the provisional one or is in a state its reading does not allow, or stored times that differ from the exact
     * ones.
     */
    private static Future<OutboxAdmission> decide(
            RowSet<Row> rows, Limits limits, boolean delayed, Provisional provisional) {
        if (rows.size() != 1) {
            return unexpected();
        }
        Row row = rows.iterator().next();
        OffsetDateTime sampledAt = row.getOffsetDateTime("sampled_at");
        Long written = row.getLong("written");
        if (sampledAt == null || written == null) {
            return unexpected();
        }
        Instant sampled = sampledAt.toInstant();
        if (sampled.isBefore(provisional.sampledAt())) {
            return unexpected();
        }
        boolean elapsed = limits.elapsedAt(sampled);
        Long id = row.getLong("id");
        if (written == 0L) {
            if (id != null
                    || elapsed
                    || !Long.valueOf(1L).equals(row.getLong("present"))
                    || !Long.valueOf(1L).equals(row.getLong("refused"))) {
                return unexpected();
            }
            return Future.failedFuture(new ScheduleRefused());
        }
        OffsetDateTime availableAt = row.getOffsetDateTime("available_at");
        OffsetDateTime expiresAt = row.getOffsetDateTime("expires_at");
        String state = row.getString("state");
        if (written != 1L
                || id == null
                || id != provisional.id()
                || availableAt == null
                || expiresAt == null
                || state == null) {
            return unexpected();
        }
        Instant expires = expiresAt.toInstant();
        if (!expires.equals(limits.expiryFrom(sampled))) {
            return unexpected();
        }
        if (elapsed) {
            OffsetDateTime publishedAt = row.getOffsetDateTime("published_at");
            boolean settled = "PUBLISHED".equals(state)
                    && !sampled.isBefore(expires)
                    && publishedAt != null
                    && publishedAt.toInstant().equals(sampled);
            return settled ? Future.succeededFuture(new OutboxAdmission.Expired(id, sampled, expires)) : unexpected();
        }
        Instant available = availableAt.toInstant();
        boolean availableFits = !delayed ? available.equals(sampled) : !available.isBefore(sampled);
        if (!"PENDING".equals(state)
                || row.getOffsetDateTime("published_at") != null
                || !availableFits
                || !sampled.isBefore(expires)) {
            return unexpected();
        }
        return Future.succeededFuture(new OutboxAdmission.Admitted(id, sampled, expires));
    }

    /** Tells whether the entry asks for a later availability, by its schedule or its availability time. */
    private static boolean delayed(OutboxEntry entry) {
        return entry.scheduledAt() != null || entry.availableAt() != null;
    }

    /** The caller's schedule is at or after the effective expiry; a validation failure, not a database failure. */
    static final class ScheduleRefused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        ScheduleRefused() {
            super("scheduledAt must be before the effective expiry of the entry");
        }
    }

    private static <T> Future<T> unexpected() {
        return Future.failedFuture(new IllegalStateException("Expiring outbox insert returned an unexpected result"));
    }

    /** Releases the savepoint, after undoing it when {@code undo} is set. */
    private static Future<Void> close(SqlClient tx, boolean undo) {
        Future<Void> undone = undo ? tx.query(SQL_ROLLBACK).execute().mapEmpty() : Future.succeededFuture();
        return undone.compose(ignored -> tx.query(SQL_RELEASE).execute()).mapEmpty();
    }

    /**
     * Undoes the savepoint after a failure so the failed statement leaves nothing, then reports the original failure.
     * A failure of the undo itself, such as a savepoint that was never created, does not replace it.
     */
    private static Future<OutboxAdmission> abandon(SqlClient tx, Throwable failure) {
        return close(tx, true).transform(ignored -> Future.failedFuture(failure));
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    /**
     * The limits of an entry as the statements use them: the absolute expiry and the lifetime in whole microseconds,
     * each cut down toward the earlier value, so the stored expiry is never later than asked. A lifetime too long for
     * a {@code long} of microseconds is held at the largest one, which no stored expiry can reach.
     *
     * @param cutoff         the absolute expiry, or {@code null}
     * @param lifetimeMicros the lifetime, or {@code null}
     */
    private record Limits(Instant cutoff, Long lifetimeMicros) {

        static Limits of(OutboxEntry entry) {
            Instant cutoff =
                    entry.expiresAt() == null ? null : entry.expiresAt().truncatedTo(ChronoUnit.MICROS);
            Long micros = null;
            Duration ttl = entry.timeToLive();
            if (ttl != null) {
                Duration whole = ttl.truncatedTo(ChronoUnit.MICROS);
                try {
                    micros =
                            Math.addExact(Math.multiplyExact(whole.getSeconds(), 1_000_000L), whole.getNano() / 1_000L);
                } catch (ArithmeticException tooLong) {
                    micros = Long.MAX_VALUE;
                }
            }
            return new Limits(cutoff, micros);
        }

        /** Tells whether a reading is at or after the effective expiry; a lifetime of zero expires at the reading. */
        boolean elapsedAt(Instant reading) {
            return (cutoff != null && !reading.isBefore(cutoff)) || (lifetimeMicros != null && lifetimeMicros == 0L);
        }

        /**
         * The earlier of the absolute expiry and the reading plus the lifetime, in exact arithmetic that cannot
         * overflow: the lifetime reaches the expiry when it is at least the microseconds left to it.
         */
        Instant expiryFrom(Instant reading) {
            if (lifetimeMicros == null) {
                return cutoff;
            }
            if (cutoff != null && lifetimeMicros >= ChronoUnit.MICROS.between(reading, cutoff)) {
                return cutoff;
            }
            return reading.plus(lifetimeMicros, ChronoUnit.MICROS);
        }
    }
}
