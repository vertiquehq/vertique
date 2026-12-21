// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import dev.vertique.core.context.ContextValue;
import dev.vertique.core.eventbus.DispatchContextValue;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The bounded-call timing of one delivery attempt, injectable into a service handler like
 * {@link TransactionalMessageContext}.
 *
 * <p>The relay builds it from the validated control of a reserved deadline entry and its durable carrier. It is never
 * read from an application header, never set by an application and never propagated onward. It conveys no identity
 * and no permission: a target still authenticates and authorizes its caller and guards its own effect.
 *
 * <p>The operation id is for the target's own deduplication. {@link #toString()} masks it, so logging the whole
 * value never prints it.
 *
 * @param deadline    the cutoff of the call
 * @param expiresAt   the exclusive cutoff for authorizing an attempt, at or before {@code deadline}
 * @param operationId the durable carrier identifier of the entry, stable for every attempt of the row
 */
@DispatchContextValue
public record DispatchDeadline(Instant deadline, Instant expiresAt, UUID operationId) implements ContextValue {

    /**
     * Requires every field and an expiry that is not after the deadline.
     *
     * @throws NullPointerException     if a field is {@code null}
     * @throws IllegalArgumentException if {@code expiresAt} is after {@code deadline}
     */
    public DispatchDeadline {
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(operationId, "operationId");
        if (expiresAt.isAfter(deadline)) {
            throw new IllegalArgumentException("The expiry must not be after the deadline");
        }
    }

    /** Masks the operation id so that logging the whole record never prints it. */
    @Override
    public String toString() {
        return "DispatchDeadline[deadline=" + deadline + ", expiresAt=" + expiresAt + ", operationId=***]";
    }
}
