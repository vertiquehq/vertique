// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;

/**
 * Service for recording outbound side effects in the outbox table within a database transaction.
 *
 * <p>The outbox pattern ensures that side effects (such as publishing events or triggering
 * downstream workflows) are written atomically with the business operation that produces them.
 * The relay then delivers the recorded entries asynchronously, guaranteeing at-least-once
 * delivery without the risk of lost events on application crash or network failure.
 *
 * <p>Example usage within a transactional business operation:
 * <pre>{@code
 * Future<Void> placeOrder(Order order, SqlClient tx) {
 *     return orderRepository.save(order, tx)
 *         .compose(ignored -> outboxService.publish(tx, OutboxEntry.builder()
 *             .eventType("order.placed")
 *             .destinationType(DestinationType.SERVICE)
 *             .destination("inventory/reserve")
 *             .payload(new JsonObject().put("orderId", order.id()))
 *             .build()))
 *         .mapEmpty();
 * }
 * }</pre>
 */
public interface OutboxService {

    /**
     * Records the given outbox entry in the outbox table within the provided transaction.
     *
     * <p>The entry is inserted as {@link OutboxEntryState#PENDING} and will be picked up by
     * the relay after the transaction commits. The insert and the caller's business operation
     * must share the same {@code tx} to guarantee atomicity.
     *
     * <p>An entry that carries {@code expiresAt} or {@code timeToLive} is written by a guarded write. If the effective
     * expiry has not passed at the write, the result is {@link OutboxAdmission.Admitted}. If it has passed, the row is
     * stored already settled as expired, is never sent, and the result is {@link OutboxAdmission.Expired}; either way
     * exactly one row is written. A {@code scheduledAt} at or after the effective expiry fails with an
     * {@link IllegalArgumentException} and writes no row. Given a {@link io.vertx.sqlclient.Pool}, an entry with expiry
     * is written in a transaction of its own and so gives no atomicity with other work; an entry with expiry written
     * on a connection with no open transaction fails and writes nothing.
     *
     * @param tx    open database transaction to use for the outbox insert
     * @param entry the outbox entry describing the side effect to be delivered
     * @return a {@link Future} that completes with the {@link OutboxAdmission} naming the newly inserted outbox
     *         row; an entry without expiry always yields {@link OutboxAdmission.Admitted} with a null expiry
     */
    Future<OutboxAdmission> publish(SqlClient tx, OutboxEntry entry);
}
