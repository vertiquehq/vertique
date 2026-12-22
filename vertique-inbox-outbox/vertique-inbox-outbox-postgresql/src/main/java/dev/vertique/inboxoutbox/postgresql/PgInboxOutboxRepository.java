// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineWrite;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.InboxRepository;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.OutboxQueueProbe;
import dev.vertique.inboxoutbox.OutboxQueueSample;
import dev.vertique.inboxoutbox.OutboxRecord;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.PayloadCodec;
import dev.vertique.inboxoutbox.Permit;
import dev.vertique.inboxoutbox.RelayCapabilities;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * PostgreSQL-backed implementation of both {@link InboxRepository} and {@link OutboxRepository}.
 *
 * <p>All SQL operations use the Vert.x reactive PostgreSQL client. The inbox uses
 * {@code INSERT ... ON CONFLICT DO NOTHING} to provide atomic, transactional deduplication.
 * The outbox claim uses a CTE with {@code FOR UPDATE SKIP LOCKED} inside a short transaction so
 * that no two relay workers claim the same entry and database locks are released before destination
 * I/O begins.
 *
 * <p>Node identity ({@link #nodeId}) is built from the hostname and a random suffix so that
 * multiple JVM instances on the same host are distinguishable in the {@code claimed_by} column.
 *
 * <p>This class is bound by {@link InboxPostgresqlModule}, which also binds {@link InboxRepository}
 * to it. {@link TransactionalMessagingPostgresqlModule} includes that module and adds the
 * {@link OutboxRepository} binding.
 */
@Slf4j
@Singleton
public class PgInboxOutboxRepository extends PgSqlRepository
        implements InboxRepository, OutboxRepository, OutboxQueueProbe {

    // --- SQL statements ---
    //
    // The statements are built once at construction because every table reference is qualified with
    // the schema mapped for the inbox-outbox instance (when there is one), so the text depends on the
    // configured placement rather than being a compile-time constant. Column qualifiers such as
    // inbox.message_id and outbox.id stay bare: they name the table in the statement, not its schema.

    // Inbox

    private final String sqlInboxTryInsert;
    private final String sqlInboxCleanup;
    private final String sqlInboxSetResultId;
    private final String sqlInboxFindResultId;

    // Outbox

    private final String sqlOutboxInsert;

    /** The guarded write of an entry that expires. */
    private final ExpiringAdmission expiringAdmission;

    /**
     * Table lock taken by a guarded deadline insert before its clock reading: the lock an ordinary insert takes, and
     * nothing stronger, so unrelated writers are not serialized.
     */
    private final String sqlLockOutboxForInsert;

    /**
     * The provisional insert of a deadline entry, one statement that reads {@code clock_timestamp()} once. The row is
     * written only for a reading before the cutoff, with that reading as its admission and availability time and the
     * exact expiry of {@link #deadlineExpirySql}. Another statement, {@link #sqlOutboxAdmitFinal}, then replaces those
     * times, because the insert can wait after its first reading (a unique-index or trigger wait) for any length.
     * Parameters: {@code $1} carrier, {@code $2} aggregate type, {@code $3} aggregate id, {@code $4} event type,
     * {@code $5} destination, {@code $6} payload, {@code $7} headers, {@code $8} metadata, {@code $9} attempt limit,
     * {@code $10} scope, {@code $11} cutoff, {@code $12} budget in milliseconds. The result has the shape of
     * {@link #deadlineResultSql}.
     */
    private final String sqlOutboxInsertBefore;

    /**
     * The finalization of the provisional row, one conditional statement that reads {@code clock_timestamp()} once,
     * after every wait of the insert. It rewrites the admission time, the availability time and the expiry of the one
     * row that still has the expected id, carrier, reserved type, pending state and cutoff, and only for a reading
     * before the cutoff. The result has the shape of {@link #deadlineResultSql}, with the count of rows that match
     * the expectation, whatever the reading, as {@code present}, so a cutoff that passed is told apart from a row
     * that is gone or changed. Parameters: {@code $1} row id, {@code $2} carrier, {@code $3} cutoff, {@code $4}
     * budget in milliseconds. The row is private to the transaction and the insert trigger does not fire on an
     * update, so the rewrite sends no second notification.
     */
    private final String sqlOutboxAdmitFinal;

    /**
     * Prefix of the dynamic claim query, up to and including the {@code AND (} that opens the
     * destination-type eligibility predicate group. The prefix fixes {@code $1} (batchSize) and
     * {@code $2} (claimedBy); dynamic parameters start at {@code $3}.
     *
     * <p>Eligibility criteria covered by the prefix:
     * <ul>
     *   <li>{@code state = 'PENDING'} and {@code available_at <= NOW()}</li>
     *   <li>{@code scheduled_at} is null or in the past</li>
     *   <li>the opening {@code AND (} for the destination-type disjunction</li>
     * </ul>
     */
    private final String sqlOutboxClaimPrefix;

    /**
     * Suffix of the dynamic claim query, from the {@code )} that closes the destination predicate
     * group onward. Includes the head-of-line subquery, ORDER BY, LIMIT $1, FOR UPDATE SKIP LOCKED,
     * and the UPDATE…RETURNING clause.
     */
    private final String sqlOutboxClaimSuffix;

    // --- Maintenance statement bound ---

    /**
     * Longest time one maintenance statement (stale-lease recovery and the four cleanups) may run, in
     * milliseconds.
     */
    private static final long MAINTENANCE_STATEMENT_TIMEOUT_MS = 60_000L;

    /**
     * Longest time a maintenance transaction may sit idle between its statements, in milliseconds. It
     * ends a transaction whose client was lost before the commit, which would otherwise keep its row
     * locks.
     */
    private static final long MAINTENANCE_IDLE_TIMEOUT_MS = 10_000L;

    /**
     * Sets transaction-local limits for the statement that follows. {@code LEAST} ignores {@code NULL}, so
     * an unset ({@code 0}) server limit yields the new limit and a stricter limit the connection already
     * has is kept. The settings are local to the transaction, so a pooled connection is returned unchanged.
     */
    private static final String SQL_MAINTENANCE_TIMEOUTS =
            "SELECT set_config('statement_timeout', LEAST(" + MAINTENANCE_STATEMENT_TIMEOUT_MS
                    + ", NULLIF(s.setting::bigint, 0))::text, true),"
                    + " set_config('idle_in_transaction_session_timeout', LEAST(" + MAINTENANCE_IDLE_TIMEOUT_MS
                    + ", NULLIF(i.setting::bigint, 0))::text, true)"
                    + " FROM pg_settings s, pg_settings i"
                    + " WHERE s.name = 'statement_timeout' AND i.name = 'idle_in_transaction_session_timeout'";

    // --- Claim-scope validation limits ---

    /**
     * Maximum number of claimable target IDs that a {@link ClaimScope.Destinations} supplier may
     * return in a single claim cycle. Prevents runaway query generation or pathological bind-param
     * lists from mis-configured handlers.
     */
    private static final int MAX_CLAIM_TARGETS = 10_000;

    /**
     * Maximum length of a single destination target string, matching the {@code destination}
     * column definition of {@code VARCHAR(255)}.
     */
    private static final int MAX_TARGET_LENGTH = 255;

    /** Savepoint that scopes one guarded deadline insert inside the caller's transaction. */
    private static final String SQL_DEADLINE_SAVEPOINT = "SAVEPOINT vertique_deadline_write";

    private static final String SQL_DEADLINE_ROLLBACK = "ROLLBACK TO SAVEPOINT vertique_deadline_write";
    private static final String SQL_DEADLINE_RELEASE = "RELEASE SAVEPOINT vertique_deadline_write";

    /** The reserved destination type as a SQL literal, so that the partial indexes of the type apply. */
    private static final String RESERVED_TYPE_SQL = "'" + DeadlineOutbox.DESTINATION_TYPE.id() + "'";

    /** Excludes the reserved type from a statement that fences by owner alone. */
    private static final String EXCLUDE_RESERVED = " AND destination_type <> " + RESERVED_TYPE_SQL;

    /** Ends the claim of a reserved row: the owner, the lease time and the generation. */
    private static final String SQL_RELEASE_CLAIM = "claimed_at = NULL, claimed_by = NULL, claim_token = NULL";

    /** The skip reason of a quarantined row. */
    private static final String SKIP_INVALID_CONTROL = "INVALID_CONTROL";

    private final String sqlMarkPublished;
    private final String sqlMarkRetry;
    private final String sqlMarkDeadLetter;
    private final String sqlMarkUnresolvable;

    // The settlements of a reserved deadline entry. Each is guarded by the id, the processing state, the owner and the
    // generation of the claim, and each releases the claim, so a write of an obsolete claim of the same owner changes
    // nothing and a settled entry holds no claim.
    private final String sqlSettlePublished;
    private final String sqlSettleSkipped;
    private final String sqlSettleRetry;
    private final String sqlSettleDeadLetter;
    private final String sqlSettleUnresolvable;

    /** Quarantines a row claimed with invalid control, in the claim's own transaction. */
    private final String sqlQuarantineClaimed;

    /** Selects and locks the expired pending reserved rows of one sweep pass. */
    private final String sqlExpiredCandidates;

    /** Retires locked expired rows without a delivery attempt. */
    private final String sqlRetireExpired;

    /** Quarantines locked expired rows whose control is invalid. */
    private final String sqlQuarantineExpired;

    /** The checks a reserved claim runs, bound to this repository's table and failure mapping. */
    private final DeadlineClaimChecks deadlineChecks;

    private final String sqlReclaimStale;
    private final String sqlCleanupPublished;
    private final String sqlCleanupDeadLetter;
    private final String sqlCleanupDiscarded;
    private final String sqlQueueSample;

    // --- Node identity ---

    /**
     * Stable identifier for this repository instance, used as {@code claimed_by} during outbox
     * claim. Constructed from the hostname and a random suffix to differentiate multiple JVM
     * instances running on the same host.
     */
    private final String nodeId;

    // --- Constructor ---

    /**
     * Creates a new PostgreSQL inbox/outbox repository whose tables are not schema-qualified, so
     * they resolve through the connection's default schema.
     *
     * @param pool          the PostgreSQL connection pool
     * @param exceptionMapper the PostgreSQL failure mapper for exception translation
     */
    @Inject
    public PgInboxOutboxRepository(Pool pool, PgDbExceptionMapper exceptionMapper) {
        this(pool, exceptionMapper, DbSchemas.empty());
    }

    /**
     * Creates a new PostgreSQL inbox/outbox repository that qualifies every table reference with
     * the schema mapped to the {@code inbox-outbox} instance, when {@code schemas} holds one.
     * Without a mapping the statements are identical to those of the two-argument constructor.
     *
     * @param pool          the PostgreSQL connection pool
     * @param exceptionMapper the PostgreSQL failure mapper for exception translation
     * @param schemas       the schema placement; an empty mapping leaves table names unqualified
     * @throws IllegalArgumentException if the mapped schema name is not a valid single-segment
     *                                  PostgreSQL identifier
     */
    public PgInboxOutboxRepository(Pool pool, PgDbExceptionMapper exceptionMapper, DbSchemas schemas) {
        super(pool, exceptionMapper);
        this.nodeId = resolveNodeId();

        String inbox = PgTableNames.qualify(schemas, InboxOutboxMigrationsModule.INSTANCE_NAME, "inbox");
        String outbox = PgTableNames.qualify(schemas, InboxOutboxMigrationsModule.INSTANCE_NAME, "outbox");

        this.sqlInboxTryInsert =
                "INSERT INTO " + inbox + " (message_id, source) VALUES ($1, $2) ON CONFLICT DO NOTHING";

        // The stored value is returned so the caller can detect a value PostgreSQL changed on assignment: excess
        // trailing spaces beyond the column length are cut without an error.
        this.sqlInboxSetResultId = "UPDATE " + inbox + " SET result_id = $3"
                + " WHERE message_id = $1 AND source = $2 AND result_id IS NULL RETURNING result_id";

        this.sqlInboxFindResultId = "SELECT result_id FROM " + inbox + " WHERE message_id = $1 AND source = $2";

        this.sqlInboxCleanup = "WITH batch AS (SELECT message_id, source FROM " + inbox
                + " WHERE processed_at < NOW() - ($1 * interval '1 day')"
                + " LIMIT $2) DELETE FROM " + inbox + " USING batch"
                + " WHERE inbox.message_id = batch.message_id AND inbox.source = batch.source";

        // available_at is the later of the supplied availability (NOW() when absent) and scheduled_at, so a row
        // scheduled for later sorts after every row that can be claimed now and the claim's index range on
        // available_at stops before it instead of walking and filtering it. GREATEST ignores a NULL scheduled_at.
        // The claim keeps its scheduled_at predicate, so rows stored before this change stay correct.
        this.sqlOutboxInsert = "INSERT INTO " + outbox
                + " (carrier_id, aggregate_type, aggregate_id, event_type, destination,"
                + " destination_type, payload, headers, metadata, scheduled_at, available_at, max_attempts, scope_key)"
                + " VALUES ($1, $2, $3, $4, $5, $6, $7::jsonb, $8::jsonb, $9::jsonb, $10, GREATEST(COALESCE($11, NOW()), $10), $12, $13)"
                + " RETURNING id, created_at";

        this.expiringAdmission = new ExpiringAdmission(outbox);

        this.sqlLockOutboxForInsert = "LOCK TABLE " + outbox + " IN ROW EXCLUSIVE MODE";

        this.sqlOutboxInsertBefore = deadlineSpanSql("$11", "$12")
                + ", w AS (INSERT INTO " + outbox
                + " (carrier_id, aggregate_type, aggregate_id, event_type, destination, destination_type, payload,"
                + " headers, metadata, available_at, max_attempts, scope_key, admitted_at, expires_at, deadline_at)"
                + " SELECT CAST($1 AS uuid), CAST($2 AS varchar), CAST($3 AS varchar), CAST($4 AS varchar),"
                + " CAST($5 AS varchar), '" + DeadlineOutbox.DESTINATION_TYPE.id() + "', CAST($6 AS jsonb),"
                + " CAST($7 AS jsonb), CAST($8 AS jsonb), p.read_at, CAST($9 AS integer), CAST($10 AS varchar),"
                + " p.read_at, " + deadlineExpirySql("$11") + ", CAST($11 AS timestamptz)"
                + " FROM span p WHERE p.read_at < CAST($11 AS timestamptz)"
                + " RETURNING id, admitted_at, expires_at)"
                + deadlineResultSql("CAST(NULL AS bigint)");

        String provisionalRow = "o.id = CAST($1 AS bigint) AND o.carrier_id = CAST($2 AS uuid)"
                + " AND o.destination_type = '" + DeadlineOutbox.DESTINATION_TYPE.id() + "'"
                + " AND o.state = 'PENDING' AND o.deadline_at = CAST($3 AS timestamptz)";
        this.sqlOutboxAdmitFinal = deadlineSpanSql("$3", "$4")
                + ", w AS (UPDATE " + outbox + " o SET admitted_at = p.read_at, available_at = p.read_at,"
                + " expires_at = " + deadlineExpirySql("$3")
                + " FROM span p WHERE " + provisionalRow + " AND p.read_at < CAST($3 AS timestamptz)"
                + " RETURNING o.id, o.admitted_at, o.expires_at)"
                + deadlineResultSql("(SELECT count(*) FROM " + outbox + " o WHERE " + provisionalRow + ")");

        this.sqlOutboxClaimPrefix = "WITH eligible AS ("
                + "SELECT o.id FROM " + outbox + " o"
                + " WHERE o.state = 'PENDING'"
                + "   AND o.available_at <= NOW()"
                + "   AND (o.scheduled_at IS NULL OR o.scheduled_at <= NOW())"
                + "   AND (";

        this.sqlOutboxClaimSuffix = ")"
                + "   AND ("
                + "       o.aggregate_id IS NULL"
                + "       OR CASE WHEN (o.metadata -> 'delivery' -> 'reply' ->> 'handle') IS NULL"
                + "       THEN o.id = ("
                + "           SELECT MIN(head.id) FROM " + outbox + " head"
                + "           WHERE head.aggregate_id = o.aggregate_id"
                + "             AND head.state IN ('PENDING', 'PROCESSING')"
                + "       ) ELSE NOT EXISTS ("
                + "           SELECT 1 FROM " + outbox + " head"
                + "           WHERE head.aggregate_id = o.aggregate_id AND head.id < o.id"
                + "             AND head.state IN ('PENDING', 'PROCESSING')"
                + "             AND (head.metadata -> 'delivery' -> 'reply' ->> 'handle') IS NULL"
                + "       ) END"
                + "   )"
                + " ORDER BY o.available_at ASC, o.id ASC"
                + " LIMIT $1"
                + " FOR UPDATE SKIP LOCKED"
                + ")"
                + " UPDATE " + outbox
                + " SET state = 'PROCESSING', claimed_at = NOW(), claimed_by = $2, updated_at = NOW(),"
                // A reserved deadline row gets a fresh generation for every claim; every other row stays without one.
                + " claim_token = CASE WHEN destination_type = " + RESERVED_TYPE_SQL
                + " THEN gen_random_uuid() END"
                + " FROM eligible WHERE outbox.id = eligible.id"
                + " RETURNING outbox.*";

        this.sqlMarkPublished = "UPDATE " + outbox
                + " SET state = 'PUBLISHED', published_at = NOW(), updated_at = NOW()"
                + " WHERE id = $1 AND state = 'PROCESSING' AND claimed_by = $2" + EXCLUDE_RESERVED;

        this.sqlMarkRetry = "UPDATE " + outbox + " SET state = 'PENDING', attempt = $3, available_at = $4,"
                + " last_error = $5, error_type = $6, claimed_at = NULL, claimed_by = NULL, updated_at = NOW()"
                + " WHERE id = $1 AND state = 'PROCESSING' AND claimed_by = $2" + EXCLUDE_RESERVED;

        this.sqlMarkDeadLetter = "UPDATE " + outbox
                + " SET state = 'DEAD_LETTER', last_error = $3, error_type = $4, updated_at = NOW()"
                + " WHERE id = $1 AND state = 'PROCESSING' AND claimed_by = $2" + EXCLUDE_RESERVED;

        this.sqlMarkUnresolvable = "UPDATE " + outbox + " SET state = 'PENDING',"
                + " available_at = NOW() + ($3 * interval '1 millisecond'),"
                + " claimed_at = NULL, claimed_by = NULL, updated_at = NOW()"
                + " WHERE id = $1 AND state = 'PROCESSING' AND claimed_by = $2" + EXCLUDE_RESERVED;

        String fenced = " WHERE id = $1 AND state = 'PROCESSING' AND claimed_by = $2 AND claim_token = $3"
                + " AND destination_type = " + RESERVED_TYPE_SQL;
        this.sqlSettlePublished = "UPDATE " + outbox
                + " SET state = 'PUBLISHED', published_at = NOW(), updated_at = NOW(), " + SQL_RELEASE_CLAIM + fenced;
        // A skip is no attempt and no failure: it keeps the attempt count and leaves no diagnostic of an earlier try.
        this.sqlSettleSkipped = "UPDATE " + outbox
                + " SET state = 'PUBLISHED', published_at = NOW(), skip_reason = $4, last_error = NULL,"
                + " error_type = NULL, updated_at = NOW(), " + SQL_RELEASE_CLAIM + fenced;
        this.sqlSettleRetry = "UPDATE " + outbox + " SET state = 'PENDING', attempt = $4, available_at = $5,"
                + " last_error = $6, error_type = $7, updated_at = NOW(), " + SQL_RELEASE_CLAIM + fenced;
        this.sqlSettleDeadLetter = "UPDATE " + outbox
                + " SET state = 'DEAD_LETTER', last_error = $4, error_type = $5, updated_at = NOW(), "
                + SQL_RELEASE_CLAIM + fenced;
        this.sqlSettleUnresolvable = "UPDATE " + outbox + " SET state = 'PENDING',"
                + " available_at = NOW() + ($4 * interval '1 millisecond'), updated_at = NOW(), "
                + SQL_RELEASE_CLAIM + fenced;

        // A quarantine charges no attempt, takes no part in the order of the aggregate (a dead letter is not pending)
        // and records a constant diagnostic: no value of the row it quarantines reaches a column, log or exception.
        String quarantine = " SET state = 'DEAD_LETTER', skip_reason = '" + SKIP_INVALID_CONTROL + "',"
                + " last_error = '" + DeadlineControl.INVALID_CONTROL_MESSAGE
                + "', error_type = NULL, updated_at = NOW(), "
                + SQL_RELEASE_CLAIM;
        this.sqlQuarantineClaimed = "UPDATE " + outbox + quarantine + fenced;
        this.sqlQuarantineExpired = "UPDATE " + outbox + quarantine
                + " WHERE id = ANY($1) AND state = 'PENDING' AND destination_type = " + RESERVED_TYPE_SQL
                + " AND expires_at <= statement_timestamp()";

        // The sweep reads the time once per statement, at its start, so a row is retired only when its expiry is behind
        // a time already seen, and its predicates imply those of the partial index on pending rows that expire. SKIP
        // LOCKED leaves rows another transaction holds, and the update restates every predicate under the lock.
        this.sqlExpiredCandidates =
                "SELECT id, " + DeadlineControl.COLUMNS + " FROM " + outbox + " WHERE state = 'PENDING'"
                        + " AND destination_type = " + RESERVED_TYPE_SQL + " AND expires_at <= statement_timestamp()"
                        + " ORDER BY expires_at ASC, id ASC LIMIT $1 FOR UPDATE SKIP LOCKED";
        this.sqlRetireExpired = "UPDATE " + outbox
                + " SET state = 'PUBLISHED', published_at = NOW(), skip_reason = 'EXPIRED', last_error = NULL,"
                + " error_type = NULL, updated_at = NOW(), " + SQL_RELEASE_CLAIM
                + " WHERE id = ANY($1) AND state = 'PENDING' AND destination_type = " + RESERVED_TYPE_SQL
                + " AND expires_at <= statement_timestamp()";

        this.deadlineChecks =
                new DeadlineClaimChecks(outbox, t -> exceptionMapper.translate(t, "outbox deadline check"));

        this.sqlReclaimStale = "UPDATE " + outbox
                + " SET state = 'PENDING', claimed_at = NULL, claimed_by = NULL, claim_token = NULL,"
                + " updated_at = NOW()"
                + " WHERE state = 'PROCESSING' AND claimed_at < NOW() - ($1 * interval '1 millisecond')";

        this.sqlCleanupPublished = "WITH batch AS (SELECT id FROM " + outbox + " WHERE state = 'PUBLISHED'"
                + " AND published_at < NOW() - ($1 * interval '1 day') LIMIT $2)"
                + " DELETE FROM " + outbox + " WHERE id IN (SELECT id FROM batch)";

        // The candidates are locked and locked rows are skipped, so a cleanup never waits for a row an
        // administrative command holds. No ORDER BY: sorting the whole expired backlog for every batch would cost
        // more than the batch, and SKIP LOCKED already avoids lock-order waits. The delete re-checks state and age, so
        // a row that stopped being an
        // expired dead letter (for example one an administration command requeued) is never removed.
        this.sqlCleanupDeadLetter = "WITH batch AS (SELECT id FROM " + outbox + " WHERE state = 'DEAD_LETTER'"
                + " AND updated_at < NOW() - ($1 * interval '1 day') LIMIT $2 FOR UPDATE SKIP LOCKED)"
                + " DELETE FROM " + outbox + " WHERE id IN (SELECT id FROM batch)"
                + " AND state = 'DEAD_LETTER' AND updated_at < NOW() - ($1 * interval '1 day')";

        // Same shape for discarded rows: updated_at is the moment of the discard, and an entry an operator brought
        // back to PENDING no longer matches the recheck.
        this.sqlCleanupDiscarded = "WITH batch AS (SELECT id FROM " + outbox + " WHERE state = 'DISCARDED'"
                + " AND updated_at < NOW() - ($1 * interval '1 day') LIMIT $2 FOR UPDATE SKIP LOCKED)"
                + " DELETE FROM " + outbox + " WHERE id IN (SELECT id FROM batch)"
                + " AND state = 'DISCARDED' AND updated_at < NOW() - ($1 * interval '1 day')";

        // One statement, one NOW(). An entry is due under the claim's own time predicate, one aggregate scan over
        // the pending partial index; the dead-letter partial index serves the second count. The cost follows the
        // backlog, not the table.
        this.sqlQueueSample = "SELECT COUNT(*) AS due_count,"
                + " COALESCE(FLOOR(EXTRACT(EPOCH FROM (NOW() - MIN(available_at))) * 1000), 0)::bigint AS oldest_due_ms,"
                + " (SELECT COUNT(*) FROM " + outbox + " WHERE state = 'DEAD_LETTER') AS dead_letter_count"
                + " FROM " + outbox
                + " WHERE state = 'PENDING' AND available_at <= NOW()"
                + " AND (scheduled_at IS NULL OR scheduled_at <= NOW())";
    }

    /**
     * Returns the stable node identifier for this repository instance.
     *
     * @return the node id string (e.g., {@code "hostname-a1b2c3d4"})
     */
    public String nodeId() {
        return nodeId;
    }

    /**
     * Generates a node identifier from the hostname and a short random suffix.
     * Falls back to {@code "unknown"} if hostname resolution fails.
     *
     * @return a stable node identifier for this JVM instance
     */
    private static String resolveNodeId() {
        String hostname;
        try {
            hostname = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            hostname = "unknown";
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return hostname + "-" + suffix;
    }

    // --- InboxRepository ---

    /**
     * {@inheritDoc}
     *
     * <p>Executes on the provided {@link SqlClient} so the insert participates in the caller's
     * transaction. Uses {@code ON CONFLICT DO NOTHING} to make the check-and-insert atomic.
     * Returns {@code true} when a new row was inserted, or {@code false} when a conflict
     * was detected (duplicate message).
     */
    @Override
    public Future<Boolean> tryInsert(String messageId, String source, SqlClient tx) {
        return tx.preparedQuery(sqlInboxTryInsert)
                .execute(Tuple.of(messageId, source))
                .map(rs -> rs.rowCount() > 0)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "inbox tryInsert")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Deletes records in a single batched CTE to avoid holding long-running locks.
     */
    @Override
    public Future<Integer> cleanup(int retentionDays, int batchSize) {
        return bounded(sqlInboxCleanup, Tuple.of(retentionDays, batchSize))
                .map(rs -> rs.rowCount())
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "inbox cleanup")));
    }

    // --- Inbox result references ---

    /**
     * Sets the identifier of the inbox row for the pair, on the given client, if the row has none yet.
     *
     * @param messageId the message identifier of the row
     * @param source    the source of the row
     * @param resultId  the identifier to store
     * @param tx        the transaction client that inserted the row
     * @return the identifiers as stored by the updated rows; empty when no row was updated
     */
    Future<List<String>> setInboxResultId(String messageId, String source, String resultId, SqlClient tx) {
        return tx.preparedQuery(sqlInboxSetResultId)
                .execute(Tuple.of(messageId, source, resultId))
                .map(rs -> {
                    List<String> stored = new ArrayList<>(1);
                    for (Row row : rs) {
                        stored.add(row.getString("result_id"));
                    }
                    return stored;
                })
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "inbox setResultId")));
    }

    /**
     * Reads the identifier of the inbox row for the pair, on the given client.
     *
     * @param messageId the message identifier of the row
     * @param source    the source of the row
     * @param tx        the transaction client to read on
     * @return the row's identifier column, or an empty optional when no row exists
     */
    Future<Optional<InboxReference>> findInboxResultId(String messageId, String source, SqlClient tx) {
        return tx.preparedQuery(sqlInboxFindResultId)
                .execute(Tuple.of(messageId, source))
                .map(rs -> {
                    var rows = rs.iterator();
                    return rows.hasNext()
                            ? Optional.of(new InboxReference(rows.next().getString("result_id")))
                            : Optional.<InboxReference>empty();
                })
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "inbox findResultId")));
    }

    // --- OutboxRepository ---

    private static JsonObject headersJson(OutboxEntry entry) {
        return entry.headers().isEmpty() ? null : new JsonObject(new LinkedHashMap<>(entry.headers()));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Executes on the provided {@link SqlClient} so the insert participates in the caller's
     * transaction. The {@code metadata} document is serialized via {@link OutboxMetadata#toJson()}
     * and stored in the {@code metadata} JSONB column. {@code carrierId} is persisted into the
     * first-class, {@code NOT NULL UNIQUE} {@code carrier_id} column — never
     * into {@code metadata} — so it cannot be forged via application-writable input. Returns the
     * surrogate primary key and the {@code created_at} time assigned by the database via {@code RETURNING id, created_at}, as an
     * {@link OutboxAdmission.Admitted} with a null expiry.
     *
     * <p>An entry that carries {@code expiresAt} or {@code timeToLive} takes the guarded write instead: inside a
     * savepoint of its own, a provisional insert, then one conditional update of the same private row from a fresh
     * database reading A taken after every wait of the insert. The stored expiry is the earlier of the entry's
     * {@code expiresAt} and A plus its {@code timeToLive}, both cut down to whole microseconds. For A before the
     * expiry the row stays pending, available at the latest of A, {@code availableAt} and {@code scheduledAt}, and the
     * result is {@link OutboxAdmission.Admitted}. For A at or after it the same update settles the row as
     * {@code PUBLISHED} with skip reason {@code EXPIRED} and A as its publication time, with no attempt, and the result
     * is {@link OutboxAdmission.Expired}. A {@code scheduledAt} at or after the effective expiry fails with an
     * {@link IllegalArgumentException} and leaves no row. A {@link Pool} runs the write in a transaction of its own;
     * any other client is the caller's transaction, where a connection with no open transaction makes the savepoint
     * fail and writes nothing. A database error fails the future and is never reported as expired.
     */
    @Override
    public Future<OutboxAdmission> insert(OutboxEntry entry, OutboxMetadata metadata, UUID carrierId, SqlClient tx) {
        if (entry.expiresAt() != null || entry.timeToLive() != null) {
            return expiringAdmission
                    .insert(entry, metadata, carrierId, tx)
                    .recover(t -> t instanceof ExpiringAdmission.ScheduleRefused
                            ? Future.failedFuture(t)
                            : Future.failedFuture(exceptionMapper.translate(t, "outbox insert")));
        }
        JsonObject headersJson = headersJson(entry);
        OffsetDateTime scheduledAt = toOffsetDateTime(entry.scheduledAt());
        OffsetDateTime availableAt = toOffsetDateTime(entry.availableAt());

        return tx.preparedQuery(sqlOutboxInsert)
                .execute(Tuple.of(
                        carrierId,
                        entry.aggregateType(),
                        entry.aggregateId(),
                        entry.eventType(),
                        entry.destination(),
                        entry.destinationType().id(),
                        PayloadCodec.encode(entry.payload()),
                        headersJson,
                        metadata.toJson(),
                        scheduledAt,
                        availableAt,
                        entry.maxAttempts(),
                        entry.scopeKey()))
                .map(rs -> {
                    Row row = rs.iterator().next();
                    return (OutboxAdmission) new OutboxAdmission.Admitted(
                            row.getLong("id"),
                            row.getOffsetDateTime("created_at").toInstant(),
                            null);
                })
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox insert")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Runs on the caller's transaction connection, inside a savepoint of its own, in three statements. It takes
     * {@code ROW EXCLUSIVE} on the outbox table, the lock of an ordinary insert. A provisional insert then reads the
     * database clock once and writes the row only for a reading before {@code deadline}. The insert can wait after
     * that reading, so a conditional update of the same row then reads the clock again, after every wait, and
     * rewrites the admission time and the expiry only for a reading still before {@code deadline}. The stored
     * admission time is that last reading, and the stored expiry is the cutoff or the reading plus
     * {@code budgetMillis}, whichever is earlier, computed in exact microseconds and checked again here in exact
     * arithmetic. Each result carries the reading and the count of written rows, so a cutoff that has passed is told
     * apart from a failure, and every other combination fails closed: a missing, changed or extra row, a missing or
     * backwards reading, and a stored time that is not the exact one.
     *
     * <p>The savepoint is released when a row was admitted and rolled back, then released, when the cutoff had
     * passed or the write failed, so no row and no notification survive either, and the caller's other work in the
     * transaction is untouched. A failure is never reported as an elapsed cutoff.
     */
    @Override
    public Future<Optional<DeadlineWrite>> insertBefore(
            OutboxEntry entry,
            OutboxMetadata metadata,
            UUID carrierId,
            Instant deadline,
            long budgetMillis,
            SqlClient tx) {
        JsonObject headersJson = headersJson(entry);
        Tuple params = Tuple.of(
                carrierId,
                entry.aggregateType(),
                entry.aggregateId(),
                entry.eventType(),
                entry.destination(),
                PayloadCodec.encode(entry.payload()),
                headersJson,
                metadata.toJson(),
                entry.maxAttempts(),
                entry.scopeKey(),
                toOffsetDateTime(deadline),
                budgetMillis);
        return tx.query(SQL_DEADLINE_SAVEPOINT)
                .execute()
                .compose(ignored -> tx.query(sqlLockOutboxForInsert).execute())
                .compose(ignored -> tx.preparedQuery(sqlOutboxInsertBefore).execute(params))
                .compose(rows -> decideAdmission(rows, deadline, budgetMillis, null, null))
                .compose(provisional -> provisional.isEmpty()
                        ? Future.succeededFuture(Optional.<DeadlineWrite>empty())
                        : finalizeAdmission(tx, carrierId, provisional.get(), deadline, budgetMillis))
                .compose(
                        write -> closeDeadlineSavepoint(tx, write.isEmpty()).map(write),
                        failure -> abandonDeadlineSavepoint(tx, failure))
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox insertBefore")));
    }

    /** Re-reads the clock after every wait of the insert and settles the provisional row against the cutoff. */
    private Future<Optional<DeadlineWrite>> finalizeAdmission(
            SqlClient tx, UUID carrierId, DeadlineWrite provisional, Instant deadline, long budgetMillis) {
        Tuple params = Tuple.of(provisional.entryId(), carrierId, toOffsetDateTime(deadline), budgetMillis);
        return tx.preparedQuery(sqlOutboxAdmitFinal)
                .execute(params)
                .compose(rows ->
                        decideAdmission(rows, deadline, budgetMillis, provisional.entryId(), provisional.admittedAt()));
    }

    /**
     * The clock reading and exact budget arithmetic that both deadline statements share. {@code sample} reads
     * {@code clock_timestamp()} once, unqualified and materialized; {@code span} derives from it the time left to the
     * cutoff and the budget as exact microsecond numerics, so no budget, however large, can overflow.
     */
    private static String deadlineSpanSql(String cutoff, String budget) {
        return "WITH sample AS MATERIALIZED (SELECT clock_timestamp() AS read_at),"
                + " span AS MATERIALIZED (SELECT s.read_at,"
                + " (EXTRACT(EPOCH FROM CAST(" + cutoff + " AS timestamptz)) - EXTRACT(EPOCH FROM s.read_at))"
                + " * 1000000 AS remaining_us,"
                + " CAST(CAST(" + budget + " AS bigint) AS numeric) * 1000 AS budget_us FROM sample s)";
    }

    /**
     * The expiry: the cutoff when the budget reaches it, compared as numerics, otherwise the reading plus the budget
     * as an interval of hours, minutes and seconds only. It has no day or month component, so the sum does not depend
     * on the session time zone, and no interval is scaled by a float. The one float is the seconds part, below 60 s
     * and rounded to the microsecond by {@code make_interval}; the caller checks the stored expiry against exact
     * integer arithmetic.
     */
    private static String deadlineExpirySql(String cutoff) {
        return "CASE WHEN p.budget_us >= p.remaining_us THEN CAST(" + cutoff + " AS timestamptz)"
                + " ELSE p.read_at + make_interval("
                + "hours => CAST(div(p.budget_us, 3600000000) AS integer),"
                + " mins => CAST(div(mod(p.budget_us, 3600000000), 60000000) AS integer),"
                + " secs => CAST(mod(p.budget_us, 60000000) AS double precision) / 1000000) END";
    }

    /**
     * The result of both deadline statements, always one row: the reading, the id and times of the row the CTE
     * {@code w} wrote (null when it wrote none), the count of rows it wrote and the {@code present} count.
     */
    private static String deadlineResultSql(String present) {
        return " SELECT s.read_at AS sampled_at, w.id, w.admitted_at, w.expires_at,"
                + " (SELECT count(*) FROM w) AS written, " + present + " AS present"
                + " FROM sample s LEFT JOIN w ON true";
    }

    /**
     * Reads the one result row of a deadline statement and decides between admission and an elapsed cutoff; an empty
     * result is the elapsed cutoff and nothing else. Anything that is neither fails: a row count other than one, a
     * missing reading, a reading earlier than {@code notBefore}, a row written at or after the cutoff, no row before
     * it, a row that is not the expected one, or stored times that differ from the reading or from the exact expiry.
     * {@code expectedId} is null for the insert, which has no row to compare with; with an id the elapsed outcome also
     * requires that exactly that row is still in place.
     */
    private static Future<Optional<DeadlineWrite>> decideAdmission(
            RowSet<Row> rows, Instant deadline, long budgetMillis, Long expectedId, Instant notBefore) {
        if (rows.size() != 1) {
            return unexpectedDeadlineWrite();
        }
        Row row = rows.iterator().next();
        OffsetDateTime sampledAt = row.getOffsetDateTime("sampled_at");
        Long written = row.getLong("written");
        if (sampledAt == null || written == null) {
            return unexpectedDeadlineWrite();
        }
        Instant sampled = sampledAt.toInstant();
        if (notBefore != null && sampled.isBefore(notBefore)) {
            return unexpectedDeadlineWrite();
        }
        Long id = row.getLong("id");
        if (written == 0L) {
            boolean placed = expectedId == null || Long.valueOf(1L).equals(row.getLong("present"));
            return id == null && placed && !sampled.isBefore(deadline)
                    ? Future.succeededFuture(Optional.empty())
                    : unexpectedDeadlineWrite();
        }
        OffsetDateTime admittedAt = row.getOffsetDateTime("admitted_at");
        OffsetDateTime expiresAt = row.getOffsetDateTime("expires_at");
        if (written != 1L
                || id == null
                || (expectedId != null && !expectedId.equals(id))
                || admittedAt == null
                || expiresAt == null
                || !sampled.isBefore(deadline)) {
            return unexpectedDeadlineWrite();
        }
        Instant admitted = admittedAt.toInstant();
        Instant expires = expiresAt.toInstant();
        if (!admitted.equals(sampled)
                || !admitted.isBefore(expires)
                || !expires.equals(exactExpiry(admitted, deadline, budgetMillis))) {
            return unexpectedDeadlineWrite();
        }
        return Future.succeededFuture(Optional.of(new DeadlineWrite(id, admitted, expires)));
    }

    /**
     * The earlier of the cutoff and the admission time plus the budget, in exact arithmetic that cannot overflow: the
     * budget reaches the cutoff when it is at least the whole milliseconds, rounded up, left until it, and only a
     * smaller budget is added. The admission time must be before the cutoff.
     */
    private static Instant exactExpiry(Instant admitted, Instant deadline, long budgetMillis) {
        long remainingMicros = ChronoUnit.MICROS.between(admitted, deadline);
        long remainingMillisCeil = Math.floorDiv(remainingMicros + 999L, 1_000L);
        return budgetMillis >= remainingMillisCeil ? deadline : admitted.plusMillis(budgetMillis);
    }

    private static Future<Optional<DeadlineWrite>> unexpectedDeadlineWrite() {
        return Future.failedFuture(new IllegalStateException("Guarded outbox insert returned an unexpected result"));
    }

    /** Keeps the row of an admission, or undoes the savepoint of an elapsed cutoff; the savepoint is gone after. */
    private static Future<Void> closeDeadlineSavepoint(SqlClient tx, boolean elapsed) {
        Future<Void> undone =
                elapsed ? tx.query(SQL_DEADLINE_ROLLBACK).execute().mapEmpty() : Future.succeededFuture();
        return undone.compose(ignored -> tx.query(SQL_DEADLINE_RELEASE).execute())
                .mapEmpty();
    }

    /**
     * Undoes the savepoint after a failure so the failed statement leaves nothing, then reports the original failure.
     * A failure of the undo itself, such as a savepoint that was never created, does not replace it.
     */
    private static Future<Optional<DeadlineWrite>> abandonDeadlineSavepoint(SqlClient tx, Throwable failure) {
        return closeDeadlineSavepoint(tx, true).transform(ignored -> Future.failedFuture(failure));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Runs in a short transaction with {@code FOR UPDATE SKIP LOCKED} to prevent competing
     * relay workers from claiming the same entries. Only entries whose destination type and
     * target identity match the relay's {@link RelayCapabilities} are eligible. An entry waits for earlier pending or processing entries of the same aggregate, except
     * that two entries carrying a reply handle do not block each other.
     *
     * <p>The destination-eligibility disjunction in the claim query is built dynamically from
     * {@link RelayCapabilities#byType()} via {@link #buildClaimEligibility(RelayCapabilities, Tuple)}.
     * If that method detects an invalid {@link ClaimScope.Destinations} supplier result it returns a
     * failed future wrapping a {@link ClaimScopeException} — that exception is propagated directly
     * without routing through the {@code exceptionMapper}, because it is a configuration fault, not
     * a database error.
     */
    @Override
    public Future<List<OutboxRecord>> claimBatch(int batchSize, String claimedBy, RelayCapabilities capabilities) {
        Tuple params = Tuple.tuple();
        params.addInteger(batchSize);
        params.addString(claimedBy);

        String disjunction;
        try {
            disjunction = buildClaimEligibility(capabilities, params);
        } catch (ClaimScopeException e) {
            return Future.failedFuture(e);
        }

        String sql = sqlOutboxClaimPrefix + disjunction + sqlOutboxClaimSuffix;

        return pool.withTransaction(
                        conn -> conn.preparedQuery(sql).execute(params).compose(rs -> admitClaimed(conn, rs)))
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox claimBatch")));
    }

    /**
     * Maps the rows a claim returned. A reserved row is mapped only after its control was decoded and found valid; a
     * reserved row with invalid control is quarantined in the claim's own transaction and left out of the result, so
     * it never reaches a handler and never interrupts the rest of the batch.
     *
     * @param conn the connection of the claim's transaction
     * @param rs   the claimed rows
     * @return the records of the rows that may be delivered, in claim order
     */
    private Future<List<OutboxRecord>> admitClaimed(SqlConnection conn, RowSet<Row> rs) {
        List<OutboxRecord> records = new ArrayList<>(rs.size());
        List<Row> invalid = new ArrayList<>();
        for (Row row : rs) {
            if (!DeadlineControl.reserved(row)) {
                records.add(OutboxRecordMapper.fromRow(row));
            } else if (DeadlineControl.valid(row)) {
                records.add(OutboxRecordMapper.fromRow(row, deadlineChecks));
            } else {
                invalid.add(row);
            }
        }
        Future<Void> quarantined = Future.succeededFuture();
        for (Row row : invalid) {
            Tuple entry = Tuple.of(
                    row.getLong(OutboxRecordMapper.COL_ID),
                    row.getString(OutboxRecordMapper.COL_CLAIMED_BY),
                    row.getUUID(OutboxRecordMapper.COL_CLAIM_TOKEN));
            quarantined = quarantined.compose(ignored ->
                    conn.preparedQuery(sqlQuarantineClaimed).execute(entry).mapEmpty());
        }
        if (!invalid.isEmpty()) {
            log.warn("Quarantined {} claimed outbox entries with invalid delivery control", invalid.size());
        }
        return quarantined.map(records);
    }

    /**
     * Builds the SQL destination-eligibility disjunction fragment and appends the corresponding
     * bind parameters to {@code params}, starting at parameter index {@code $3} (after the fixed
     * {@code $1}=batchSize and {@code $2}=claimedBy parameters).
     *
     * <p>Each entry in {@link RelayCapabilities#byType()} contributes one predicate clause:
     * <ul>
     *   <li>{@link ClaimScope.All} — appends {@code (o.destination_type = $n)} and binds the
     *       type name as a string parameter.</li>
     *   <li>{@link ClaimScope.Destinations} — evaluates the supplier once, validates the snapshot,
     *       and appends {@code (o.destination_type = $n AND o.destination = ANY($m))} with the
     *       type name and target array bound as parameters. An empty snapshot contributes no
     *       predicate (claims nothing for that type). An invalid snapshot throws
     *       {@link ClaimScopeException}.</li>
     * </ul>
     *
     * <p>If no predicate is contributed (empty map, or all {@code Destinations} scopes returned
     * empty sets), the returned fragment is the literal {@code FALSE} so the query claims nothing.
     *
     * <p>All destination-type strings and target values are bound as prepared-statement parameters
     * ({@code $n} / {@code ANY($m)}) — never concatenated into the SQL string.
     *
     * <p><strong>Validation rules for {@link ClaimScope.Destinations} snapshots:</strong>
     * <ul>
     *   <li>Supplier <em>or its returned set</em> throws (during {@code get()}/{@code iterator()}/etc.) →
     *       {@link ClaimScopeException} (message names type + "supplier or its result failed")</li>
     *   <li>Supplier returns {@code null} → {@link ClaimScopeException} (message names type + "produced a null target set")</li>
     *   <li>Any element is {@code null} or blank after trim → {@link ClaimScopeException}</li>
     *   <li>Any element length exceeds {@link #MAX_TARGET_LENGTH} → {@link ClaimScopeException}</li>
     *   <li>More than {@link #MAX_CLAIM_TARGETS} elements → {@link ClaimScopeException}</li>
     *   <li>Empty set → no predicate contributed, no exception</li>
     * </ul>
     *
     * @param capabilities the relay capabilities describing which destination types and scopes apply
     * @param params       the mutable {@link Tuple} to append bind parameters to; must already
     *                     contain {@code $1} (batchSize) and {@code $2} (claimedBy)
     * @return the SQL disjunction fragment (e.g. {@code "(o.destination_type = $3)"}, or
     *         multiple OR-joined clauses, or {@code "FALSE"} when nothing is claimable)
     * @throws ClaimScopeException if a {@link ClaimScope.Destinations} supplier produces an invalid
     *                             snapshot; the message names only the type and reason category
     */
    private String buildClaimEligibility(RelayCapabilities capabilities, Tuple params) {
        // Dynamic parameter index: $1 (batchSize) and $2 (claimedBy) are already bound.
        int paramIdx = 2;
        List<String> predicates = new ArrayList<>();

        for (Map.Entry<DestinationType, ClaimScope> entry :
                capabilities.byType().entrySet()) {
            String typeName = entry.getKey().id();
            switch (entry.getValue()) {
                case ClaimScope.All ignored -> {
                    int n = ++paramIdx;
                    params.addString(typeName);
                    predicates.add("(o.destination_type = $" + n + ")");
                }
                case ClaimScope.Destinations destinations -> {
                    // validateClaimTargets returns a safe defensive copy built inside its fail-closed
                    // guard, so the (possibly hostile) supplier-returned Set is never touched here.
                    String[] targets = validateClaimTargets(typeName, destinations.claimableTargets());
                    if (targets.length == 0) {
                        // Empty set: claims nothing for this type — contribute no predicate.
                        continue;
                    }
                    int n = ++paramIdx;
                    int m = ++paramIdx;
                    params.addString(typeName);
                    // Bind the original (un-trimmed) target values: the `destination` column is stored
                    // verbatim on write, so trimming here would fail to match legitimately-stored targets.
                    params.addArrayOfString(targets);
                    predicates.add("(o.destination_type = $" + n + " AND o.destination = ANY($" + m + "))");
                }
            }
        }

        return predicates.isEmpty() ? "FALSE" : String.join(" OR ", predicates);
    }

    /**
     * Evaluates and validates a {@link ClaimScope.Destinations} target supplier, returning the
     * snapshot to bind into the claim query.
     *
     * <p>Fails closed with a {@link ClaimScopeException} whose message names only the destination
     * type and the reason category — never the offending target value, and with no cause attached —
     * so a misbehaving supplier cannot leak target ids through the relay's failure log. The supplier
     * <em>and</em> its returned {@link Set} are exercised entirely inside one guard: a hostile set
     * whose {@code size()}/{@code iterator()}/{@code toArray()} throws still fails closed (sanitized)
     * rather than escaping {@code claimBatch} as a raw synchronous exception and breaking the relay
     * poll loop's failed-{@link io.vertx.core.Future} contract.
     *
     * @param typeName the destination type id, used only for the sanitized message
     * @param supplier the claim-time target supplier to evaluate
     * @return a defensive copy of the validated targets (possibly empty — an empty array claims
     *         nothing for the type), safe to bind without touching the supplier's set again
     * @throws ClaimScopeException if the supplier or its returned set throws, the set is {@code null},
     *                             or it yields a null/blank/over-{@value #MAX_TARGET_LENGTH}-character
     *                             element or more than {@value #MAX_CLAIM_TARGETS} elements
     */
    private String[] validateClaimTargets(String typeName, Supplier<Set<String>> supplier) {
        try {
            Set<String> snapshot = supplier.get();
            if (snapshot == null) {
                throw new ClaimScopeException(
                        "claim scope for destination type '" + typeName + "' produced a null target set");
            }
            // Validate AND copy in a SINGLE pass over the supplier-returned set, counting independently
            // rather than trusting size(). The set is read exactly once: a second traversal (e.g.
            // toArray()) could yield different, unvalidated values from a hostile or concurrently-mutated
            // set, slipping null/blank/over-length/over-cap targets past these guards.
            List<String> validated = new ArrayList<>();
            for (String target : snapshot) {
                if (target == null || target.isBlank()) {
                    throw new ClaimScopeException(
                            "claim scope for destination type '" + typeName + "' contains a null or blank element");
                }
                if (target.length() > MAX_TARGET_LENGTH) {
                    throw new ClaimScopeException("claim scope for destination type '" + typeName
                            + "' element exceeds maximum length of " + MAX_TARGET_LENGTH);
                }
                if (validated.size() >= MAX_CLAIM_TARGETS) {
                    throw new ClaimScopeException("claim scope for destination type '" + typeName
                            + "' target set exceeds limit of " + MAX_CLAIM_TARGETS);
                }
                validated.add(target);
            }
            // toArray() on our own local list — never on the supplier-returned set.
            return validated.toArray(String[]::new);
        } catch (ClaimScopeException sanitized) {
            throw sanitized;
        } catch (RuntimeException ex) {
            // Supplier threw, or its returned set threw during size()/iteration/toArray(). Fail closed,
            // logging only the destination type + exception CLASS — never the supplier's message/trace
            // or any target id (honours the no-leak contract).
            log.warn(
                    "ClaimScope supplier for destination type '{}' failed with {}; suppressing detail to avoid leaking target ids",
                    typeName,
                    ex.getClass().getName());
            throw new ClaimScopeException(
                    "claim scope for destination type '" + typeName + "' supplier or its result failed");
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by both {@code id} and {@code claimed_by} to ensure that only
     * the owning relay worker can mark an entry as published.
     */
    @Override
    public Future<Boolean> markPublished(long entryId, String claimedBy) {
        return pool.preparedQuery(sqlMarkPublished)
                .execute(Tuple.of(entryId, claimedBy))
                .map(rs -> rs.rowCount() > 0)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox markPublished")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by both {@code id} and {@code claimed_by} to ensure that only
     * the owning relay worker can schedule a retry.
     */
    @Override
    public Future<Boolean> markRetry(
            long entryId, String claimedBy, int newAttempt, Instant availableAt, String lastError, String errorType) {
        return pool.preparedQuery(sqlMarkRetry)
                .execute(Tuple.of(entryId, claimedBy, newAttempt, toOffsetDateTime(availableAt), lastError, errorType))
                .map(rs -> rs.rowCount() > 0)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox markRetry")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by both {@code id} and {@code claimed_by} to ensure that only
     * the owning relay worker can dead-letter an entry.
     */
    @Override
    public Future<Boolean> markDeadLetter(long entryId, String claimedBy, String lastError, String errorType) {
        return pool.preparedQuery(sqlMarkDeadLetter)
                .execute(Tuple.of(entryId, claimedBy, lastError, errorType))
                .map(rs -> rs.rowCount() > 0)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox markDeadLetter")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by both {@code id} and {@code claimed_by}. The delay is passed
     * in milliseconds so that the SQL expression {@code NOW() + ($3 * interval '1 millisecond')}
     * produces the correct backoff time.
     */
    @Override
    public Future<Boolean> markUnresolvable(long entryId, String claimedBy, Duration delay) {
        return pool.preparedQuery(sqlMarkUnresolvable)
                .execute(Tuple.of(entryId, claimedBy, delay.toMillis()))
                .map(rs -> rs.rowCount() > 0)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox markUnresolvable")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by the id, the processing state, the owner and the generation of the claim, and it
     * releases the claim.
     */
    @Override
    public Future<Boolean> markPublished(long entryId, String claimedBy, UUID generation) {
        return settle(sqlSettlePublished, Tuple.of(entryId, claimedBy, generation), "outbox markPublished");
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by the id, the processing state, the owner and the generation of the claim. It
     * publishes the entry with the skip reason, keeps the attempt count and releases the claim. A reason other than
     * {@link Permit#CLOSED} or {@link Permit#EXPIRED} fails without a write.
     */
    @Override
    public Future<Boolean> markSkipped(long entryId, String claimedBy, UUID generation, Permit reason) {
        if (reason != Permit.CLOSED && reason != Permit.EXPIRED) {
            return Future.failedFuture(new IllegalArgumentException("A skip is closed or expired"));
        }
        return settle(sqlSettleSkipped, Tuple.of(entryId, claimedBy, generation, reason.name()), "outbox markSkipped");
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by the id, the processing state, the owner and the generation of the claim, and it
     * releases the claim.
     */
    @Override
    public Future<Boolean> markRetry(
            long entryId,
            String claimedBy,
            UUID generation,
            int newAttempt,
            Instant availableAt,
            String lastError,
            String errorType) {
        return settle(
                sqlSettleRetry,
                Tuple.of(
                        entryId,
                        claimedBy,
                        generation,
                        newAttempt,
                        toOffsetDateTime(availableAt),
                        lastError,
                        errorType),
                "outbox markRetry");
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by the id, the processing state, the owner and the generation of the claim, and it
     * releases the claim.
     */
    @Override
    public Future<Boolean> markDeadLetter(
            long entryId, String claimedBy, UUID generation, String lastError, String errorType) {
        return settle(
                sqlSettleDeadLetter,
                Tuple.of(entryId, claimedBy, generation, lastError, errorType),
                "outbox markDeadLetter");
    }

    /**
     * {@inheritDoc}
     *
     * <p>The update is guarded by the id, the processing state, the owner and the generation of the claim, and it
     * releases the claim; with a zero delay it is the release of a stopping relay.
     */
    @Override
    public Future<Boolean> markUnresolvable(long entryId, String claimedBy, UUID generation, Duration delay) {
        return settle(
                sqlSettleUnresolvable,
                Tuple.of(entryId, claimedBy, generation, delay.toMillis()),
                "outbox markUnresolvable");
    }

    /**
     * Runs one guarded settlement of a reserved entry.
     *
     * @param sql        the guarded statement
     * @param parameters its bindings
     * @param context    the operation named in a translated failure
     * @return {@code true} if the claim was current and the entry settled
     */
    private Future<Boolean> settle(String sql, Tuple parameters, String context) {
        return pool.preparedQuery(sql)
                .execute(parameters)
                .map(rs -> rs.rowCount() > 0)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, context)));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The lease timeout is passed in milliseconds so that the SQL expression
     * {@code claimed_at < NOW() - ($1 * interval '1 millisecond')} identifies entries that have
     * been in {@code PROCESSING} state for longer than the configured timeout.
     */
    @Override
    public Future<Void> reclaimStale(Duration leaseTimeout) {
        return bounded(sqlReclaimStale, Tuple.of(leaseTimeout.toMillis()))
                .map(rs -> {
                    int count = rs.rowCount();
                    if (count > 0) {
                        log.warn("Reclaimed {} stale outbox entries", count);
                    }
                    return (Void) null;
                })
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox reclaimStale")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>One short transaction selects up to {@code batchSize} expired pending reserved rows in expiry order, whatever
     * their availability or their place in an aggregate, and locks them with {@code SKIP LOCKED}. A row whose control
     * is valid is published with the skip reason {@code EXPIRED}; a row whose control is invalid is quarantined as a
     * dead letter. Both statements restate their predicates under the lock, charge no attempt and never touch a row
     * that is processing. Only the count of expired rows is returned.
     */
    @Override
    public Future<Integer> sweepExpired(int batchSize) {
        if (batchSize < 1) {
            return Future.failedFuture(new IllegalArgumentException("The sweep batch size must be positive"));
        }
        return pool.withTransaction(conn -> conn.query(SQL_MAINTENANCE_TIMEOUTS)
                        .execute()
                        .compose(ignored ->
                                conn.preparedQuery(sqlExpiredCandidates).execute(Tuple.of(batchSize)))
                        .compose(rows -> retireExpired(conn, rows)))
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox sweepExpired")));
    }

    /**
     * Settles the locked candidates of one sweep pass.
     *
     * @param conn the connection of the sweep's transaction
     * @param rows the locked expired pending reserved rows
     * @return the number of rows retired as expired
     */
    private Future<Integer> retireExpired(SqlConnection conn, RowSet<Row> rows) {
        List<Long> expired = new ArrayList<>(rows.size());
        List<Long> invalid = new ArrayList<>();
        for (Row row : rows) {
            (DeadlineControl.valid(row) ? expired : invalid).add(row.getLong(OutboxRecordMapper.COL_ID));
        }
        Future<Void> quarantined = invalid.isEmpty()
                ? Future.succeededFuture()
                : conn.preparedQuery(sqlQuarantineExpired)
                        .execute(Tuple.tuple().addArrayOfLong(invalid.toArray(new Long[0])))
                        .mapEmpty();
        if (!invalid.isEmpty()) {
            log.warn("Quarantined {} expired outbox entries with invalid delivery control", invalid.size());
        }
        return quarantined.compose(ignored -> expired.isEmpty()
                ? Future.succeededFuture(0)
                : conn.preparedQuery(sqlRetireExpired)
                        .execute(Tuple.tuple().addArrayOfLong(expired.toArray(new Long[0])))
                        .map(RowSet::rowCount));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Deletes published records in a single batched CTE to avoid holding long-running locks.
     */
    @Override
    public Future<Integer> cleanupPublished(int retentionDays, int batchSize) {
        return bounded(sqlCleanupPublished, Tuple.of(retentionDays, batchSize))
                .map(rs -> rs.rowCount())
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox cleanupPublished")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Deletes dead-letter records in a single batched CTE to avoid holding long-running locks. The
     * candidates are locked with {@code FOR UPDATE SKIP LOCKED}, so rows another transaction holds are left for
     * a later run, and the delete re-checks the {@code DEAD_LETTER} state and the age cutoff.
     */
    @Override
    public Future<Integer> cleanupDeadLetter(int retentionDays, int batchSize) {
        return bounded(sqlCleanupDeadLetter, Tuple.of(retentionDays, batchSize))
                .map(rs -> rs.rowCount())
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox cleanupDeadLetter")));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Deletes discarded records the same way as {@link #cleanupDeadLetter(int, int)}: candidates are locked
     * with {@code FOR UPDATE SKIP LOCKED} and the delete re-checks the {@code DISCARDED} state and the age
     * cutoff, so an entry that an operator brought back in the meantime is never removed.
     */
    @Override
    public Future<Integer> cleanupDiscarded(int retentionDays, int batchSize) {
        return bounded(sqlCleanupDiscarded, Tuple.of(retentionDays, batchSize))
                .map(rs -> rs.rowCount())
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox cleanupDiscarded")));
    }

    // --- OutboxQueueProbe ---

    /**
     * {@inheritDoc}
     *
     * <p>Counts the due entries, finds how long the oldest of them has been due, and counts the
     * dead-lettered entries, in one read-only statement. Handler capabilities and aggregate order are
     * not applied.
     */
    @Override
    public Future<OutboxQueueSample> sample() {
        return pool.preparedQuery(sqlQueueSample)
                .execute()
                .map(rs -> {
                    Row row = rs.iterator().next();
                    return new OutboxQueueSample(
                            row.getLong("due_count"),
                            Duration.ofMillis(row.getLong("oldest_due_ms")),
                            row.getLong("dead_letter_count"));
                })
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "outbox sample")));
    }

    // --- Internal helpers ---

    /**
     * Runs a maintenance statement in its own short transaction on a pooled connection, with the
     * transaction-local limits of {@link #SQL_MAINTENANCE_TIMEOUTS}. The transaction commits right after
     * the statement, so no lock outlives it, and the connection goes back to the pool with its settings
     * unchanged.
     *
     * @param sql        the statement
     * @param parameters its bindings
     * @return the statement's result
     */
    private Future<RowSet<Row>> bounded(String sql, Tuple parameters) {
        return pool.withTransaction(
                conn -> conn.query(SQL_MAINTENANCE_TIMEOUTS).execute().compose(ignored -> conn.preparedQuery(sql)
                        .execute(parameters)));
    }

    /**
     * Converts an {@link Instant} to an {@link OffsetDateTime} at UTC for use in
     * {@code TIMESTAMPTZ} parameters. The Vert.x pg-client requires {@link OffsetDateTime} for
     * timestamp-with-timezone columns. Returns {@code null} when {@code instant} is {@code null}.
     *
     * @param instant the instant to convert, or {@code null}
     * @return the UTC {@link OffsetDateTime}, or {@code null}
     */
    private static OffsetDateTime toOffsetDateTime(Instant instant) {
        return instant != null ? instant.atOffset(ZoneOffset.UTC) : null;
    }
}
