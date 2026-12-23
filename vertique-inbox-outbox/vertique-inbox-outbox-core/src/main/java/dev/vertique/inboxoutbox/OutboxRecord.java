// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import dev.vertique.core.scope.ScopeKey;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Full database row representation of an outbox entry, including all relay lifecycle fields.
 *
 * <p>Instances are returned by {@link OutboxRepository} query methods and passed to the
 * relay pipeline. All fields map 1:1 to columns in the {@code outbox_entries} table, with the
 * exception of {@link #metadata()} which is read from the {@code metadata} JSONB column.
 *
 * @param id              surrogate primary key assigned by the database on insert
 * @param carrierId       framework-generated durable row-carrier identity, allocated by the producer
 *                        before insert and stored in the first-class {@code carrier_id} column (never
 *                        the app-writable {@code metadata} JSONB); backs the per-row carrier
 *                        binding defense so a durable identity snapshot
 *                        signed for this row cannot be transplanted onto another; never {@code null}
 * @param aggregateType   optional domain aggregate type that produced the event
 * @param aggregateId     optional identifier of the specific aggregate instance
 * @param eventType       logical event type name (e.g., {@code "order.placed"})
 * @param destination     specific destination address within the destination type
 * @param destinationType category of the destination system
 * @param payload         event payload as read from JSONB storage; destination handlers use
 *                        {@link PayloadCodec#decode(io.vertx.core.json.JsonObject, Class)} to
 *                        deserialize it to the expected type
 * @param headers         application/transport headers only (no framework keys); durable
 *                        propagation context and delivery control live in {@link #metadata()}. Text
 *                        only, unique keys, no ordering guarantee once stored. The record holds an
 *                        unmodifiable copy taken at construction; {@code null} means none and reads
 *                        back as an empty map
 * @param metadata        structured metadata document holding the durable propagation context
 *                        ({@code context}) and delivery control ({@code delivery}); never {@code null}
 * @param scheduledAt     optional earliest wall-clock time at which the entry may be delivered
 * @param availableAt     earliest time at which the entry may be claimed after a failed attempt
 * @param state           current lifecycle state of the entry
 * @param attempt         number of delivery attempts made so far (zero-based)
 * @param maxAttempts     maximum number of delivery attempts allowed before dead-lettering
 * @param claimedAt       time at which the current worker claimed this entry, or {@code null}
 * @param claimedBy       identity of the relay worker currently holding the entry, or {@code null}
 * @param publishedAt     time at which the entry was successfully delivered, or {@code null}
 * @param lastError       human-readable error message from the most recent failed attempt, or {@code null}
 * @param errorType       exception class name from the most recent failed attempt, or {@code null}
 * @param createdAt       time at which the entry was inserted into the outbox table
 * @param updatedAt       time at which the entry was last modified
 * @param scopeKey        the scope this entry belongs to, a partition label chosen when the entry was
 *                        published; {@code null} is read as {@link ScopeKey#DEFAULT}, so the accessor
 *                        never returns {@code null}. The text is stored exactly as supplied and is not
 *                        validated here; publish validates it as a {@link ScopeKey}
 * @param deadlineClaim   INTERNAL framework seam: the ephemeral control of the claim the relay holds on a
 *                        reserved deadline entry, or {@code null} for every other entry and for any entry read
 *                        outside a claim; it is part of neither the stored row nor any delivery document
 * @param claimToken      INTERNAL framework seam: the token of the claim the relay holds on this entry,
 *                        set while the entry is {@code PROCESSING} and {@code null} otherwise; every
 *                        settlement is fenced by it
 * @param expiresAt       the entry's expiry cutoff, or {@code null} when it has none
 */
public record OutboxRecord(
        long id,
        UUID carrierId,
        String aggregateType,
        String aggregateId,
        String eventType,
        String destination,
        DestinationType destinationType,
        Object payload,
        Map<String, String> headers,
        OutboxMetadata metadata,
        Instant scheduledAt,
        Instant availableAt,
        OutboxEntryState state,
        int attempt,
        int maxAttempts,
        Instant claimedAt,
        String claimedBy,
        Instant publishedAt,
        String lastError,
        String errorType,
        Instant createdAt,
        Instant updatedAt,
        @Nullable String scopeKey,
        @Nullable DeadlineClaim deadlineClaim,
        @Nullable UUID claimToken,
        @Nullable Instant expiresAt) {

    /**
     * Creates a record without a claim token or expiry cutoff.
     *
     * <p>This is the constructor shape that predates {@code claimToken} and {@code expiresAt}.
     *
     * @param id              surrogate primary key assigned by the database on insert
     * @param carrierId       framework-generated durable row-carrier identity
     * @param aggregateType   optional domain aggregate type that produced the event
     * @param aggregateId     optional identifier of the specific aggregate instance
     * @param eventType       logical event type name
     * @param destination     specific destination address within the destination type
     * @param destinationType category of the destination system
     * @param payload         event payload as read from JSONB storage
     * @param headers         application/transport headers; {@code null} means none
     * @param metadata        structured metadata document
     * @param scheduledAt     optional earliest wall-clock time at which the entry may be delivered
     * @param availableAt     earliest time at which the entry may be claimed
     * @param state           current lifecycle state of the entry
     * @param attempt         number of delivery attempts made so far
     * @param maxAttempts     maximum number of delivery attempts allowed
     * @param claimedAt       time at which the current worker claimed this entry, or {@code null}
     * @param claimedBy       identity of the relay worker currently holding the entry, or {@code null}
     * @param publishedAt     time at which the entry was delivered, or {@code null}
     * @param lastError       message from the most recent failed attempt, or {@code null}
     * @param errorType       exception class name from the most recent failed attempt, or {@code null}
     * @param createdAt       time at which the entry was inserted
     * @param updatedAt       time at which the entry was last modified
     * @param scopeKey        the scope this entry belongs to; {@code null} is read as {@link ScopeKey#DEFAULT}
     * @param deadlineClaim   the ephemeral control of the claim the relay holds, or {@code null}
     */
    public OutboxRecord(
            long id,
            UUID carrierId,
            String aggregateType,
            String aggregateId,
            String eventType,
            String destination,
            DestinationType destinationType,
            Object payload,
            Map<String, String> headers,
            OutboxMetadata metadata,
            Instant scheduledAt,
            Instant availableAt,
            OutboxEntryState state,
            int attempt,
            int maxAttempts,
            Instant claimedAt,
            String claimedBy,
            Instant publishedAt,
            String lastError,
            String errorType,
            Instant createdAt,
            Instant updatedAt,
            @Nullable String scopeKey,
            @Nullable DeadlineClaim deadlineClaim) {
        this(
                id,
                carrierId,
                aggregateType,
                aggregateId,
                eventType,
                destination,
                destinationType,
                payload,
                headers,
                metadata,
                scheduledAt,
                availableAt,
                state,
                attempt,
                maxAttempts,
                claimedAt,
                claimedBy,
                publishedAt,
                lastError,
                errorType,
                createdAt,
                updatedAt,
                scopeKey,
                deadlineClaim,
                null,
                null);
    }

    /**
     * Creates a record in the default scope, without a deadline claim.
     *
     * <p>This is the constructor shape that predates {@code scopeKey}; it passes {@code null}, which
     * the canonical constructor reads as {@link ScopeKey#DEFAULT}.
     *
     * @param id              surrogate primary key assigned by the database on insert
     * @param carrierId       framework-generated durable row-carrier identity
     * @param aggregateType   optional domain aggregate type that produced the event
     * @param aggregateId     optional identifier of the specific aggregate instance
     * @param eventType       logical event type name
     * @param destination     specific destination address within the destination type
     * @param destinationType category of the destination system
     * @param payload         event payload as read from JSONB storage
     * @param headers         application/transport headers; {@code null} means none
     * @param metadata        structured metadata document
     * @param scheduledAt     optional earliest wall-clock time at which the entry may be delivered
     * @param availableAt     earliest time at which the entry may be claimed
     * @param state           current lifecycle state of the entry
     * @param attempt         number of delivery attempts made so far
     * @param maxAttempts     maximum number of delivery attempts allowed
     * @param claimedAt       time at which the current worker claimed this entry, or {@code null}
     * @param claimedBy       identity of the relay worker currently holding the entry, or {@code null}
     * @param publishedAt     time at which the entry was delivered, or {@code null}
     * @param lastError       message from the most recent failed attempt, or {@code null}
     * @param errorType       exception class name from the most recent failed attempt, or {@code null}
     * @param createdAt       time at which the entry was inserted
     * @param updatedAt       time at which the entry was last modified
     */
    public OutboxRecord(
            long id,
            UUID carrierId,
            String aggregateType,
            String aggregateId,
            String eventType,
            String destination,
            DestinationType destinationType,
            Object payload,
            Map<String, String> headers,
            OutboxMetadata metadata,
            Instant scheduledAt,
            Instant availableAt,
            OutboxEntryState state,
            int attempt,
            int maxAttempts,
            Instant claimedAt,
            String claimedBy,
            Instant publishedAt,
            String lastError,
            String errorType,
            Instant createdAt,
            Instant updatedAt) {
        this(
                id,
                carrierId,
                aggregateType,
                aggregateId,
                eventType,
                destination,
                destinationType,
                payload,
                headers,
                metadata,
                scheduledAt,
                availableAt,
                state,
                attempt,
                maxAttempts,
                claimedAt,
                claimedBy,
                publishedAt,
                lastError,
                errorType,
                createdAt,
                updatedAt,
                null,
                null);
    }

    /**
     * Creates a record without a deadline claim.
     *
     * <p>This is the constructor shape that predates {@code deadlineClaim}.
     *
     * @param id              surrogate primary key assigned by the database on insert
     * @param carrierId       framework-generated durable row-carrier identity
     * @param aggregateType   optional domain aggregate type that produced the event
     * @param aggregateId     optional identifier of the specific aggregate instance
     * @param eventType       logical event type name
     * @param destination     specific destination address within the destination type
     * @param destinationType category of the destination system
     * @param payload         event payload as read from JSONB storage
     * @param headers         application/transport headers; {@code null} means none
     * @param metadata        structured metadata document
     * @param scheduledAt     optional earliest wall-clock time at which the entry may be delivered
     * @param availableAt     earliest time at which the entry may be claimed
     * @param state           current lifecycle state of the entry
     * @param attempt         number of delivery attempts made so far
     * @param maxAttempts     maximum number of delivery attempts allowed
     * @param claimedAt       time at which the current worker claimed this entry, or {@code null}
     * @param claimedBy       identity of the relay worker currently holding the entry, or {@code null}
     * @param publishedAt     time at which the entry was delivered, or {@code null}
     * @param lastError       message from the most recent failed attempt, or {@code null}
     * @param errorType       exception class name from the most recent failed attempt, or {@code null}
     * @param createdAt       time at which the entry was inserted
     * @param updatedAt       time at which the entry was last modified
     * @param scopeKey        the scope this entry belongs to; {@code null} is read as {@link ScopeKey#DEFAULT}
     */
    public OutboxRecord(
            long id,
            UUID carrierId,
            String aggregateType,
            String aggregateId,
            String eventType,
            String destination,
            DestinationType destinationType,
            Object payload,
            Map<String, String> headers,
            OutboxMetadata metadata,
            Instant scheduledAt,
            Instant availableAt,
            OutboxEntryState state,
            int attempt,
            int maxAttempts,
            Instant claimedAt,
            String claimedBy,
            Instant publishedAt,
            String lastError,
            String errorType,
            Instant createdAt,
            Instant updatedAt,
            @Nullable String scopeKey) {
        this(
                id,
                carrierId,
                aggregateType,
                aggregateId,
                eventType,
                destination,
                destinationType,
                payload,
                headers,
                metadata,
                scheduledAt,
                availableAt,
                state,
                attempt,
                maxAttempts,
                claimedAt,
                claimedBy,
                publishedAt,
                lastError,
                errorType,
                createdAt,
                updatedAt,
                scopeKey,
                null);
    }

    /**
     * Takes an unmodifiable copy of {@code headers}, so a later change to the given map does not
     * reach the record and the map {@link #headers()} returns rejects mutation, and maps a
     * {@code null} {@code scopeKey} to {@link ScopeKey#DEFAULT}.
     *
     * @param headers  the application headers; may be {@code null} (treated as empty)
     * @param scopeKey the scope label; may be {@code null} (treated as the default scope)
     */
    public OutboxRecord {
        headers = OutboxEntry.unmodifiableCopy(headers);
        scopeKey = ScopeKey.orDefault(scopeKey);
    }
}
