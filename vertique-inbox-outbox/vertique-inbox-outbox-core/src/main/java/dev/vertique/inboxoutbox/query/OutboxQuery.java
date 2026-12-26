// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.query;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxEntryState;
import dev.vertique.security.scope.ScopeGrants;
import jakarta.annotation.Nullable;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;
import lombok.Builder;

/**
 * The filters and order of an outbox entry listing.
 *
 * <p>At least one state is required, and every other filter is optional and narrows the result. Listings of
 * {@code DEAD_LETTER} and {@code DISCARDED} entries are served by indexes. {@code PUBLISHED} entries cannot be listed:
 * they are the largest set and no index serves their listing; {@code OutboxQueryService#getById} still reads one. Time ranges are inclusive at the start and exclusive at the end. A text
 * filter matches the whole stored value exactly.
 *
 * <p>The query filters on an entry's scope key only through its {@link #visibleTo()} restriction; results carry the
 * scope key as a label. Code that acts for a caller sets {@code visibleTo} from the caller's resolved grants, and a
 * caller that has not resolved its scopes must not pass {@code null} expecting scoping. Code that needs no caller
 * grants selects scopes with {@link #withScopeKey(String)} or {@link #withScopeKeys(Set)}, which read and write the
 * same restriction.
 *
 * @param states          the states to list; at least one, never {@link OutboxEntryState#PUBLISHED}, held as an
 *                        unmodifiable set
 * @param destinationType only entries for this destination type, or {@code null} for all
 * @param destination     only entries for this destination, or {@code null} for all; at most 255 characters
 * @param eventType       only entries of this event type, or {@code null} for all; at most 255 characters
 * @param aggregateType   only entries of this aggregate type, or {@code null} for all; at most 255 characters
 * @param aggregateId     only entries of this aggregate, or {@code null} for all; at most 255 characters
 * @param createdFrom     only entries created at or after this instant, or {@code null}
 * @param createdBefore   only entries created before this instant, or {@code null}
 * @param updatedFrom     only entries last changed at or after this instant, or {@code null}
 * @param updatedBefore   only entries last changed before this instant, or {@code null}
 * @param sort            the order; {@code null} reads as {@link OutboxSort#UPDATED_AT_DESC}
 * @param visibleTo       the scope restriction of the listing: resolved grants or an in-process scope selection.
 *                        Empty grants match nothing. Explicit all or an omitted restriction matches every scope. A
 *                        request value may narrow resolved grants and must never add a scope to them.
 */
@Builder(toBuilder = true)
public record OutboxQuery(
        Set<OutboxEntryState> states,
        @Nullable DestinationType destinationType,
        @Nullable String destination,
        @Nullable String eventType,
        @Nullable String aggregateType,
        @Nullable String aggregateId,
        @Nullable Instant createdFrom,
        @Nullable Instant createdBefore,
        @Nullable Instant updatedFrom,
        @Nullable Instant updatedBefore,
        @Nullable OutboxSort sort,
        @Nullable ScopeGrants visibleTo) {

    /** Longest accepted text filter, in characters; the width of the stored columns. */
    public static final int MAX_TEXT_LENGTH = 255;

    /**
     * Creates a query without a visibility constraint. Retained so existing callers keep compiling; equivalent to
     * the canonical constructor with a {@code null} {@code visibleTo}.
     *
     * @param states          the states to list
     * @param destinationType only this destination type, or {@code null}
     * @param destination     only this destination, or {@code null}
     * @param eventType       only this event type, or {@code null}
     * @param aggregateType   only this aggregate type, or {@code null}
     * @param aggregateId     only this aggregate, or {@code null}
     * @param createdFrom     only entries created at or after this instant, or {@code null}
     * @param createdBefore   only entries created before this instant, or {@code null}
     * @param updatedFrom     only entries last changed at or after this instant, or {@code null}
     * @param updatedBefore   only entries last changed before this instant, or {@code null}
     * @param sort            the order, or {@code null} for the default
     * @throws ValidationException as the canonical constructor does
     */
    public OutboxQuery(
            Set<OutboxEntryState> states,
            @Nullable DestinationType destinationType,
            @Nullable String destination,
            @Nullable String eventType,
            @Nullable String aggregateType,
            @Nullable String aggregateId,
            @Nullable Instant createdFrom,
            @Nullable Instant createdBefore,
            @Nullable Instant updatedFrom,
            @Nullable Instant updatedBefore,
            @Nullable OutboxSort sort) {
        this(
                states,
                destinationType,
                destination,
                eventType,
                aggregateType,
                aggregateId,
                createdFrom,
                createdBefore,
                updatedFrom,
                updatedBefore,
                sort,
                null);
    }

    /**
     * Creates a validated query.
     *
     * @throws ValidationException if no state is given, a state is {@code null} or {@code PUBLISHED}, a text filter is blank, too long
     *                             or holds a control character, an instant is out of range, or a range start is
     *                             not before its end
     */
    public OutboxQuery {
        QueryChecks.required(states, "states");
        if (states.isEmpty()) {
            throw new ValidationException("states must not be empty");
        }
        for (OutboxEntryState state : states) {
            QueryChecks.required(state, "states element");
            if (state == OutboxEntryState.PUBLISHED) {
                throw new ValidationException("PUBLISHED entries cannot be listed");
            }
        }
        states = Collections.unmodifiableSet(EnumSet.copyOf(states));
        QueryChecks.optionalText(destination, "destination", MAX_TEXT_LENGTH);
        QueryChecks.optionalText(eventType, "eventType", MAX_TEXT_LENGTH);
        QueryChecks.optionalText(aggregateType, "aggregateType", MAX_TEXT_LENGTH);
        QueryChecks.optionalText(aggregateId, "aggregateId", MAX_TEXT_LENGTH);
        QueryChecks.instant(createdFrom, "createdFrom");
        QueryChecks.instant(createdBefore, "createdBefore");
        QueryChecks.instant(updatedFrom, "updatedFrom");
        QueryChecks.instant(updatedBefore, "updatedBefore");
        QueryChecks.ordered(createdFrom, createdBefore, "createdFrom", "createdBefore");
        QueryChecks.ordered(updatedFrom, updatedBefore, "updatedFrom", "updatedBefore");
        if (sort == null) {
            sort = OutboxSort.UPDATED_AT_DESC;
        }
    }

    /**
     * Creates a query for the given states with no other filter and the default order.
     *
     * @param states the states to list; at least one
     * @return the query
     * @throws ValidationException if no state is given
     */
    public static OutboxQuery inStates(OutboxEntryState... states) {
        QueryChecks.required(states, "states");
        return new OutboxQuery(
                new LinkedHashSet<>(Arrays.asList(states)),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    /**
     * Returns a copy of this query restricted to one exact scope. Every other component is unchanged.
     *
     * <p><b>This replaces the current restriction and does not intersect with it.</b> Grants set earlier through
     * {@link #visibleTo()} are discarded, and {@code null} removes them, so the copy can list scopes the original
     * could not. Code that holds caller grants must compute the effective selection first and set that result;
     * it must never apply this method with client input to a query that carries grants.
     *
     * @param scopeKey the exact, case-sensitive scope key, or {@code null} to remove the scope restriction
     * @return the restricted copy
     * @throws ValidationException if {@code scopeKey} is not a valid scope key; the message does not repeat it
     */
    public OutboxQuery withScopeKey(@Nullable String scopeKey) {
        return toBuilder()
                .visibleTo(scopeKey == null ? null : ScopeGrants.of(Set.of(QueryChecks.scopeKey(scopeKey))))
                .build();
    }

    /**
     * Returns a copy of this query restricted to the given exact scopes. Every other component is unchanged, and
     * later changes to the given set do not reach the copy.
     *
     * <p><b>This replaces the current restriction and does not intersect with it.</b> Grants set earlier through
     * {@link #visibleTo()} are discarded, and {@code null} removes them, so the copy can list scopes the original
     * could not. Code that holds caller grants must compute the effective selection first and set that result;
     * it must never apply this method with client input to a query that carries grants.
     *
     * @param scopeKeys the exact, case-sensitive scope keys; empty matches nothing, and {@code null} removes the
     *                  scope restriction
     * @return the restricted copy
     * @throws ValidationException if a member is {@code null} or not a valid scope key; the message does not repeat it
     */
    public OutboxQuery withScopeKeys(@Nullable Set<String> scopeKeys) {
        if (scopeKeys == null) {
            return toBuilder().visibleTo(null).build();
        }
        Set<String> snapshot = new LinkedHashSet<>(scopeKeys);
        snapshot.forEach(QueryChecks::scopeKey);
        return toBuilder().visibleTo(ScopeGrants.of(snapshot)).build();
    }

    /**
     * Returns the finite scope restriction of this query, whether it was set as a selection or as grants.
     *
     * @return the exact scope keys as an unmodifiable set, empty when nothing matches, or {@code null} when every
     *     scope matches because the restriction is absent or grants all scopes
     */
    public @Nullable Set<String> scopeKeys() {
        return visibleTo instanceof ScopeGrants.Only only ? only.scopeKeys() : null;
    }
}
