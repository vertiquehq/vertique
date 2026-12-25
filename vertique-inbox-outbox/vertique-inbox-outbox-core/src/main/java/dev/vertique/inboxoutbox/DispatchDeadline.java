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
 * <p>The handler builds it from the row's expiry and its durable carrier. It is never
 * read from an application header, never set by an application and never propagated onward. It conveys no identity
 * and no permission: a target still authenticates and authorizes its caller and guards its own effect.
 *
 * <p>The operation id is for the target's own deduplication. {@link #toString()} masks it, so logging the whole
 * value never prints it.
 *
 * @param expiresAt   the row's effective expiry, the exclusive cutoff for authorizing an attempt
 * @param operationId the durable carrier identifier of the entry, stable for every attempt of the row
 */
@DispatchContextValue
public record DispatchDeadline(Instant expiresAt, UUID operationId) implements ContextValue {

    /**
     * Requires every field.
     *
     * @throws NullPointerException if a field is {@code null}
     */
    public DispatchDeadline {
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(operationId, "operationId");
    }

    /** Masks the operation id so that logging the whole record never prints it. */
    @Override
    public String toString() {
        return "DispatchDeadline[expiresAt=" + expiresAt + ", operationId=***]";
    }
}
