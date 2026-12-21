// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.inboxoutbox.services;

import dev.vertique.context.DispatchEnvelopeBuilder;
import dev.vertique.context.DurableContextPropagator;
import dev.vertique.inboxoutbox.DeadlineHandler;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.services.ServiceRequestSender;
import dev.vertique.services.ServiceTargetResolver;
import java.util.Optional;

/**
 * Test bridge into the package-private construction of the service destination handler and its reserved companion, so
 * an engine test can inject controlled collaborators without a second construction path in production code.
 */
public final class HandoffHandlers {

    private HandoffHandlers() {}

    /** The reserved companion of an ordinary handler, as the production set would contribute it. */
    public static DeadlineHandler bounded(ServiceOutboxDestinationHandler ordinary) {
        return ordinary.deadlineHandler();
    }

    /** An ordinary handler over the given collaborators, with the consumer wrapped as the production binding does. */
    public static ServiceOutboxDestinationHandler ordinary(
            ServiceTargetResolver resolver,
            ServiceRequestSender sender,
            DurableContextPropagator propagator,
            DispatchEnvelopeBuilder envelopeBuilder,
            OutboxOutcomeConsumer consumer) {
        return new ServiceOutboxDestinationHandler(
                resolver, sender, propagator, envelopeBuilder, Optional.of(consumer));
    }
}
