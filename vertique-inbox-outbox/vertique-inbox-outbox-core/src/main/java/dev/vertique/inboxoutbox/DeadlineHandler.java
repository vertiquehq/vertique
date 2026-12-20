// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import io.vertx.core.Future;

/**
 * INTERNAL framework seam: a destination handler for the reserved {@link DeadlineOutbox#DESTINATION_TYPE}.
 *
 * <p>The relay calls {@link #publishClaimed(OutboxEnvelope, DeadlineClaim)} for a claimed reserved entry and passes
 * the ephemeral claim to this handler only. The standalone {@link #publish(OutboxEnvelope)} fails closed: a
 * reserved entry is never delivered without its claim.
 */
public interface DeadlineHandler extends OutboxDestinationHandler {

    /** {@inheritDoc} */
    @Override
    default DestinationType destinationType() {
        return DeadlineOutbox.DESTINATION_TYPE;
    }

    /**
     * Fails closed: a reserved entry is delivered only through
     * {@link #publishClaimed(OutboxEnvelope, DeadlineClaim)}.
     *
     * @param envelope the envelope of the claimed entry
     * @return a failed future
     */
    @Override
    default Future<OutboxPublishResult> publish(OutboxEnvelope envelope) {
        return Future.failedFuture(
                new UnsupportedOperationException("A deadline entry is delivered only with its claim"));
    }

    /**
     * Delivers one claimed reserved entry.
     *
     * @param envelope the envelope of the claimed entry
     * @param claim    the ephemeral control of this claim
     * @return the attempt, skip or loss to record for the entry
     */
    Future<DeadlineResult> publishClaimed(OutboxEnvelope envelope, DeadlineClaim claim);
}
