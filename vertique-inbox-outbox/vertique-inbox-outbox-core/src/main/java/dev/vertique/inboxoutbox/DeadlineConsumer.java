// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import io.vertx.core.Future;
import jakarta.inject.Qualifier;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * INTERNAL framework seam: an {@link OutboxOutcomeConsumer} that can also authorize one delivery attempt of a claimed
 * reserved deadline entry.
 *
 * <p>The answer must be the outcome of a committed check of the entry's wait and of the claim. A failed future, a
 * {@code null} future or answer, and a check whose commit is uncertain give no permission; a caller treats each of
 * them as no attempt. The handle is a bearer value and the claim carries control values: an implementation keeps
 * both, and anything derived from them, out of logs, messages and failures.
 *
 * <p>A stack that supplies a {@code DeadlineConsumer} can serve the reserved destination type; a stack that does not
 * serves ordinary entries only.
 */
public interface DeadlineConsumer extends OutboxOutcomeConsumer {

    /**
     * Decides whether the claimed entry may deliver one attempt now.
     *
     * @param handle the protected reply handle of the entry
     * @param claim  the ephemeral control of the claim
     * @return the permission; {@link Permit#SEND} is good for exactly one attempt, and a later attempt of the same
     *         entry asks again
     */
    Future<Permit> authorize(String handle, DeadlineClaim claim);

    /**
     * INTERNAL framework seam: qualifies the set of {@link DeadlineHandler}s that the framework itself supplies for
     * the reserved destination type.
     *
     * <p>The relay deployment accepts a handler for the reserved type only when it is, by reference, a member of
     * this set. An application does not contribute to this set; a deadline handler it registers as an ordinary
     * {@link OutboxDestinationHandler} is refused at startup.
     */
    @Qualifier
    @Retention(RetentionPolicy.RUNTIME)
    @interface Framework {}
}
