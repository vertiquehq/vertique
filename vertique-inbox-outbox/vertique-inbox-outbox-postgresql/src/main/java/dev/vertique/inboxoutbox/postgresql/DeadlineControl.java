// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dev.vertique.core.scope.ScopeKey;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Decides whether an outbox row of the reserved deadline destination type still carries the delivery control it was
 * admitted with.
 *
 * <p>The table constraints check the shape and the timing of such a row, not what its reply handle or metadata mean.
 * This decoder is the one definition of valid control: the administrative retry, the claim, the expiry sweep and the
 * claim check all use it, so no path delivers, requeues or settles a row that another path would call corrupt.
 *
 * <p>The decision reads only the control of the row: the destination type, carrier, target, event type, scope, the
 * delivery metadata and the three timing columns. The lifecycle state, the lease, the claim generation, the attempt
 * counters and the skip reason are not part of it, so a row is valid or invalid whatever state it is in. Any value that
 * cannot be read or decoded makes the row invalid. The decoder logs nothing, keeps no cause and never returns a value
 * of the row.
 */
final class DeadlineControl {

    /** Columns read by the delivery control decoder. Callers add the identity and lease fields they need. */
    static final String COLUMNS = "carrier_id, destination_type, destination, event_type, scope_key, metadata,"
            + " scheduled_at, admitted_at, deadline_at, expires_at";

    /** Fixed text for both quarantine and refused retry. */
    static final String INVALID_CONTROL_MESSAGE = "Invalid outbox delivery control";

    private static final String RESERVED_TYPE = DeadlineOutbox.DESTINATION_TYPE.id();

    /** Length of a canonical text form of a UUID. */
    private static final int UUID_LENGTH = 36;

    /** The earliest instant the table stores for a timing column, as the guarded write enforces it. */
    private static final Instant EARLIEST = Instant.parse("0001-01-01T00:00:00Z");

    /** The first instant after the latest the table stores for a timing column, as the guarded write enforces it. */
    private static final Instant LATEST_EXCLUSIVE = Instant.parse("+10000-01-01T00:00:00Z");

    private DeadlineControl() {}

    /**
     * Tells whether a row is of the reserved deadline destination type.
     *
     * @param row the outbox row; must contain the {@code destination_type} column
     * @return {@code true} for a reserved row, {@code false} for any other destination type
     */
    static boolean reserved(Row row) {
        return RESERVED_TYPE.equals(row.getString(OutboxRecordMapper.COL_DESTINATION_TYPE));
    }

    /**
     * Tells whether a row of the reserved deadline destination type carries valid delivery control.
     *
     * <p>Valid control is: the reserved destination type; a carrier; a non-blank target and event type; a valid scope;
     * delivery metadata that decodes and holds an immediate reply control whose handle is a canonical instance id and
     * wait id joined by a colon, and no delayed-job control; no scheduled time; and admission, expiry and deadline
     * times that are finite, within the stored range and in the order admission before expiry, expiry not after the
     * deadline.
     *
     * @param row the complete outbox row, with the columns named above
     * @return {@code true} if the control is valid; {@code false} for invalid control, for a row that is not of the
     *         reserved type and for a row that cannot be read or decoded
     */
    static boolean valid(Row row) {
        try {
            return reserved(row) && validControl(row);
        } catch (RuntimeException undecodable) {
            return false;
        }
    }

    private static boolean validControl(Row row) {
        if (row.getUUID(OutboxRecordMapper.COL_CARRIER_ID) == null) {
            return false;
        }
        if (blank(row.getString(OutboxRecordMapper.COL_DESTINATION))
                || blank(row.getString(OutboxRecordMapper.COL_EVENT_TYPE))) {
            return false;
        }
        // A reserved row is never scheduled; the guarded write refuses a scheduled time.
        if (row.getOffsetDateTime(OutboxRecordMapper.COL_SCHEDULED_AT) != null) {
            return false;
        }
        ScopeKey.requireValid(ScopeKey.orDefault(row.getString(OutboxRecordMapper.COL_SCOPE_KEY)));
        return validMetadata(row.getJsonObject(OutboxRecordMapper.COL_METADATA)) && validTiming(row);
    }

    private static boolean validMetadata(JsonObject metadata) {
        if (metadata == null) {
            return false;
        }
        OutboxMetadata decoded = OutboxMetadata.fromJson(metadata);
        if (decoded.delivery().delayedJob().isPresent()) {
            return false;
        }
        OutboxReplyControl reply = decoded.delivery().reply().orElse(null);
        return reply != null && !reply.completesLater() && canonicalHandle(reply.handle());
    }

    /**
     * Checks both UUIDs for canonical lowercase text and the wait UUID for version 4 and the RFC variant.
     * A keyed signal wait cannot identify a service reply. Discard parser errors because they quote the input.
     *
     * @param handle the non-null reply handle
     * @return {@code true} for a canonical handle
     */
    static boolean canonicalHandle(String handle) {
        if (handle.length() != 2 * UUID_LENGTH + 1 || handle.charAt(UUID_LENGTH) != ':') {
            return false;
        }
        String instance = handle.substring(0, UUID_LENGTH);
        String wait = handle.substring(UUID_LENGTH + 1);
        try {
            UUID waitId = UUID.fromString(wait);
            return waitId.version() == 4
                    && waitId.variant() == 2
                    && waitId.toString().equals(wait)
                    && UUID.fromString(instance).toString().equals(instance);
        } catch (IllegalArgumentException notUuid) {
            return false;
        }
    }

    private static boolean validTiming(Row row) {
        Instant admitted = stored(row.getOffsetDateTime(OutboxRecordMapper.COL_ADMITTED_AT));
        Instant expires = stored(row.getOffsetDateTime(OutboxRecordMapper.COL_EXPIRES_AT));
        Instant deadline = stored(row.getOffsetDateTime(OutboxRecordMapper.COL_DEADLINE_AT));
        return admitted != null
                && expires != null
                && deadline != null
                && admitted.isBefore(expires)
                && !expires.isAfter(deadline);
    }

    /** The instant of a timing column, or {@code null} when it is missing or not a finite, stored time. */
    private static Instant stored(OffsetDateTime value) {
        if (value == null) {
            return null;
        }
        Instant instant = value.toInstant();
        return instant.isBefore(EARLIEST) || !instant.isBefore(LATEST_EXCLUSIVE) ? null : instant;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
