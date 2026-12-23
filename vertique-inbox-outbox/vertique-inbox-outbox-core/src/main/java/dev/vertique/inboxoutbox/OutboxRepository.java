// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Data access contract for the outbox table, covering the full relay lifecycle.
 *
 * <p>Methods follow a claim-and-mark protocol: the relay claims a batch of entries via
 * {@link #claimBatch}, attempts delivery, then marks each entry with the appropriate outcome
 * ({@link #markPublished}, {@link #markRetry}, {@link #markDeadLetter}, or
 * {@link #markUnresolvable}). Stale claims are reclaimed by {@link #reclaimStale} to handle
 * crashed relay workers.
 *
 * <p>Every claim carries a token that every settlement must present, so the settlement of a claim that was
 * lost and taken again changes nothing. Implementations and decorators must adopt the changed {@code insert} return
 * type and override the four tokened settlements, {@link #checkClaim} and the {@link SkipReason} form of
 * {@link #markSkipped}; the defaults fail, and untokened settlement no longer exists.
 *
 * <p>Implementations are provided by the persistence-specific sub-modules
 * (e.g., {@code vertique-inbox-outbox-postgresql}).
 */
public interface OutboxRepository {

    /**
     * Inserts a new outbox entry in {@link OutboxEntryState#PENDING} state within the provided
     * transaction.
     *
     * <p>The {@code metadata} document carries the durable propagation context captured at publish
     * time. It is stored in the {@code metadata} JSONB column and restored by relay destination
     * handlers when the entry is delivered.
     *
     * <p>{@code carrierId} is persisted into the first-class, {@code NOT NULL UNIQUE} {@code
     * carrier_id} column — never into the app-writable {@code metadata} JSONB — so a durable identity
     * snapshot signed for this exact row can be verified against a carrier
     * reproduced from a column the relay controls, not from attacker-writable metadata.
     *
     * @param entry     the outbox entry to insert; caller-supplied headers are stored as-is
     * @param metadata  the structured metadata document (durable context + delivery control) to
     *                  persist alongside the entry; must not be {@code null}
     * @param carrierId the framework-generated per-row durable carrier identity allocated by the
     *                  producer before this call; persisted into the first-class {@code carrier_id}
     *                  column; must not be {@code null}
     * @param tx        open database transaction to use for the insert
     * @return a {@link Future} that completes with the {@link OutboxAdmission} naming the inserted row: an
     *         {@link OutboxAdmission.Admitted} carrying the row id and its {@code created_at} for an entry without
     *         expiry; for an entry with expiry the guarded write of {@link OutboxService#publish} decides between
     *         {@link OutboxAdmission.Admitted} and {@link OutboxAdmission.Expired}
     */
    Future<OutboxAdmission> insert(OutboxEntry entry, OutboxMetadata metadata, UUID carrierId, SqlClient tx);

    /**
     * INTERNAL framework seam: inserts an entry of the reserved {@link DeadlineOutbox#DESTINATION_TYPE} only if the
     * database clock, read again after every wait the insert can incur, is before {@code deadline}.
     *
     * <p>The write runs inside a nested savepoint of the caller's transaction. On admission the savepoint is
     * released and the row, with its notification, belongs to the caller's transaction, and the returned times are
     * the stored ones. When the deadline has passed at any reading, or the write fails, the savepoint is rolled back
     * and released, so no row and no notification remain and the caller's other work is untouched. A failure is
     * reported as a failed future and never as an elapsed deadline; that includes a row that is missing or changed
     * when the write settles and a reading that is missing or earlier than the one before it.
     *
     * <p>The default implementation fails the returned future: a store that does not provide the guarded write
     * cannot admit a deadline entry, and an existing implementation of this interface stays valid unchanged.
     *
     * @param entry        the entry to insert, already validated by the caller
     * @param metadata     the structured metadata document to persist alongside the entry
     * @param carrierId    the framework-generated per-row durable carrier identity
     * @param deadline     the cutoff, a whole number of microseconds within the years 0001 to 9999 UTC
     * @param budgetMillis the delivery budget after admission, in milliseconds, at least 1
     * @param tx           open database transaction to use for the insert
     * @return the admitted row's identifier and times, or empty when the deadline had passed and nothing was written
     */
    default Future<Optional<DeadlineWrite>> insertBefore(
            OutboxEntry entry,
            OutboxMetadata metadata,
            UUID carrierId,
            Instant deadline,
            long budgetMillis,
            SqlClient tx) {
        return Future.failedFuture(new UnsupportedOperationException("Deadline admission is not supported"));
    }

    /**
     * Atomically claims up to {@code batchSize} eligible pending entries for relay processing.
     *
     * <p>An entry is eligible if its state is {@link OutboxEntryState#PENDING} and its
     * {@code availableAt} timestamp is in the past. Capability filtering is applied as follows:
     * <ul>
     *   <li>Only entries whose {@link DestinationType} has a registered {@link ClaimScope} in
     *       {@link RelayCapabilities#byType()} are considered — destination types with no entry
     *       in the map are never claimed.</li>
     *   <li>For a type mapped to {@link ClaimScope.All}, every eligible row of that type is
     *       admitted.</li>
     *   <li>For a type mapped to {@link ClaimScope.Destinations}, the supplier is evaluated at
     *       claim time and only rows whose {@code destination} column value is in the resulting
     *       set are admitted. An empty set admits nothing for that type.</li>
     * </ul>
     *
     * <p>Claimed entries are transitioned to {@link OutboxEntryState#PROCESSING} and stamped with
     * the relay worker's identity and a fresh claim token, carried in {@link OutboxRecord#claimToken()}.
     *
     * @param batchSize    maximum number of entries to claim in one operation
     * @param claimedBy    identity of the relay worker claiming the entries
     * @param capabilities mapping of destination types to claim scopes for this relay worker;
     *                     types absent from the map are not claimed
     * @return a {@link Future} that completes with the list of claimed entries
     */
    Future<List<OutboxRecord>> claimBatch(int batchSize, String claimedBy, RelayCapabilities capabilities);

    /**
     * Marks the entry as published, fenced by the token of the claim the caller holds.
     *
     * <p>Transitions the entry from {@link OutboxEntryState#PROCESSING} to {@link OutboxEntryState#PUBLISHED} only
     * when the id, the owner and the token all match the current claim.
     *
     * <p>The default implementation fails closed: a backend that does not fence claims by token settles nothing
     * here.
     *
     * @param entryId    surrogate primary key of the outbox entry
     * @param claimedBy  identity of the relay worker that published the entry
     * @param token      token of the claim the caller holds
     * @return {@code true} if the entry was updated
     */
    default Future<Boolean> markPublished(long entryId, String claimedBy, UUID token) {
        return unsupportedToken();
    }

    /**
     * INTERNAL framework seam: settles a claimed deadline entry without a delivery attempt, for a reason that is
     * {@link Permit#CLOSED} or {@link Permit#EXPIRED}.
     *
     * <p>The default implementation fails closed, as {@link #markPublished(long, String, UUID)} does.
     *
     * @param entryId    surrogate primary key of the outbox entry
     * @param claimedBy  identity of the relay worker that holds the claim
     * @param token      token of the claim the caller holds
     * @param reason     why the entry is not delivered
     * @return {@code true} if the entry was updated
     */
    default Future<Boolean> markSkipped(long entryId, String claimedBy, UUID token, Permit reason) {
        return unsupportedToken();
    }

    /**
     * Settles a claimed entry as published without a delivery attempt, fenced by the token of the claim the caller
     * holds, and records why.
     *
     * <p>Transitions the entry from {@link OutboxEntryState#PROCESSING} to {@link OutboxEntryState#PUBLISHED} with
     * the given skip reason, charging no attempt and recording no failure, only when the id, the owner and the token
     * all match the current claim.
     *
     * <p>The default implementation fails closed, as {@link #markPublished(long, String, UUID)} does, and writes
     * nothing.
     *
     * @param entryId    surrogate primary key of the outbox entry
     * @param claimedBy  identity of the relay worker that holds the claim
     * @param token      token of the claim the caller holds
     * @param reason     why the entry is not delivered
     * @return {@code true} if the entry was updated
     */
    default Future<Boolean> markSkipped(long entryId, String claimedBy, UUID token, SkipReason reason) {
        return unsupportedToken();
    }

    /**
     * Checks, in one statement and without locking the entry, whether the claim the caller holds is still current and
     * whether the entry's expiry is still ahead.
     *
     * <p>The default implementation fails closed, as {@link #markPublished(long, String, UUID)} does, and writes
     * nothing.
     *
     * @param entryId    surrogate primary key of the outbox entry
     * @param claimedBy  identity of the relay worker that holds the claim
     * @param token      token of the claim the caller holds
     * @return {@link ClaimStatus#CURRENT} when the entry may be delivered, {@link ClaimStatus#EXPIRED} when its expiry
     *         has passed, {@link ClaimStatus#LOST} when the claim is no longer the caller's
     */
    default Future<ClaimStatus> checkClaim(long entryId, String claimedBy, UUID token) {
        return unsupportedToken();
    }

    /**
     * Marks the entry for retry, fenced by the token of the claim the caller holds.
     *
     * <p>The default implementation fails closed, as {@link #markPublished(long, String, UUID)} does.
     *
     * @param entryId      surrogate primary key of the outbox entry
     * @param claimedBy    identity of the relay worker that attempted delivery
     * @param token        token of the claim the caller holds
     * @param newAttempt   the updated attempt counter after this failure
     * @param availableAt  earliest time at which this entry may be re-claimed
     * @param lastError    human-readable error message from this failure
     * @param errorType    exception class name from this failure
     * @return {@code true} if the entry was updated
     */
    default Future<Boolean> markRetry(
            long entryId,
            String claimedBy,
            UUID token,
            int newAttempt,
            Instant availableAt,
            String lastError,
            String errorType) {
        return unsupportedToken();
    }

    /**
     * Marks the entry as dead-lettered, fenced by the token of the claim the caller holds.
     *
     * <p>The default implementation fails closed, as {@link #markPublished(long, String, UUID)} does.
     *
     * @param entryId    surrogate primary key of the outbox entry
     * @param claimedBy  identity of the relay worker that made the final attempt
     * @param token      token of the claim the caller holds
     * @param lastError  human-readable error message from the final failure
     * @param errorType  exception class name from the final failure
     * @return {@code true} if the entry was updated
     */
    default Future<Boolean> markDeadLetter(
            long entryId, String claimedBy, UUID token, String lastError, String errorType) {
        return unsupportedToken();
    }

    /**
     * Marks the entry as unresolvable, fenced by the token of the claim the caller holds.
     *
     * <p>The default implementation fails closed, as {@link #markPublished(long, String, UUID)} does.
     *
     * @param entryId    surrogate primary key of the outbox entry
     * @param claimedBy  identity of the relay worker that found the entry unresolvable
     * @param token      token of the claim the caller holds
     * @param delay      duration to wait before the entry becomes eligible for re-claiming
     * @return {@code true} if the entry was updated
     */
    default Future<Boolean> markUnresolvable(long entryId, String claimedBy, UUID token, Duration delay) {
        return unsupportedToken();
    }

    /**
     * Resets stale {@link OutboxEntryState#PROCESSING} entries back to
     * {@link OutboxEntryState#PENDING} so they can be re-claimed by another relay worker.
     *
     * <p>An entry is considered stale if it has been in PROCESSING state for longer than
     * {@code leaseTimeout}. This handles relay worker crashes without leaving entries
     * permanently stuck.
     *
     * @param leaseTimeout maximum duration an entry may remain in PROCESSING before being reset
     * @return a {@link Future} that completes when the reclaim operation finishes
     */
    Future<Void> reclaimStale(Duration leaseTimeout);

    /**
     * Settles pending entries of any destination type whose expiry has passed, as skipped with
     * {@link SkipReason#EXPIRED} and without a delivery attempt.
     *
     * <p>At most {@code batchSize} entries are retired per call, earliest expiry first, whatever their availability or
     * their place in an aggregate's order. An entry another transaction holds is left for a later call, and a claimed
     * entry is never taken. The default implementation retires nothing, as a backend without expiring entries has
     * none to retire.
     *
     * @param batchSize maximum number of pending entries to examine in one call
     * @return a {@link Future} that completes with the number of entries retired as expired
     */
    default Future<Integer> sweepExpired(int batchSize) {
        return Future.succeededFuture(0);
    }

    /**
     * Deletes published outbox entries older than the given retention period.
     *
     * <p>Records are deleted in batches to avoid long-running transactions.
     *
     * @param retentionDays number of days to retain published outbox entries
     * @param batchSize     maximum number of records to delete in a single operation
     * @return a {@link Future} that completes with the number of records deleted
     */
    Future<Integer> cleanupPublished(int retentionDays, int batchSize);

    /**
     * Deletes dead-letter outbox entries older than the given retention period.
     *
     * <p>Records are deleted in batches to avoid long-running transactions.
     *
     * @param retentionDays number of days to retain dead-letter outbox entries
     * @param batchSize     maximum number of records to delete in a single operation
     * @return a {@link Future} that completes with the number of records deleted
     */
    Future<Integer> cleanupDeadLetter(int retentionDays, int batchSize);

    /**
     * Deletes discarded outbox entries older than the given retention period, measured from the moment they
     * were discarded.
     *
     * <p>Records are deleted in batches to avoid long-running transactions. A row that an operator brought back
     * in the meantime is not deleted.
     *
     * @param retentionDays number of days to retain discarded outbox entries
     * @param batchSize     maximum number of records to delete in a single operation
     * @return a {@link Future} that completes with the number of records deleted
     */
    Future<Integer> cleanupDiscarded(int retentionDays, int batchSize);

    /**
     * The failure of a settlement by token on a backend that does not fence claims by token.
     *
     * @param <T> the result type of the settlement
     * @return a failed future with a constant message
     */
    private static <T> Future<T> unsupportedToken() {
        return Future.failedFuture(new UnsupportedOperationException("Claim tokens are not supported"));
    }
}
