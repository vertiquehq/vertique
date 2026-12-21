// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.inboxoutbox.postgresql;

import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Promise;
import io.vertx.core.Verticle;
import java.util.function.Supplier;

/**
 * A handle on one running {@link OutboxRelay}, for the claim-path experiment.
 *
 * <p>It lives in the relay's own package because the relay's wake-up entry point is package-private. The handle wraps
 * the deployment's verticle factory, so that the relay and the context it runs on are known once the relay starts, and
 * it wakes the relay by the same entry point a database notification uses, on the relay's own context. It adds no
 * claim path: a wake-up only asks the relay's single poll loop for a pass now.
 */
public final class RelayHandle {

    private volatile OutboxRelay relay;
    private volatile Context context;

    /**
     * Wraps a relay verticle factory. The verticle the returned factory creates starts and stops the relay unchanged
     * and records the relay and its context when it starts.
     *
     * @param original the factory of the deployment, which must create an {@link OutboxRelay}
     * @return a factory for the same deployment that this handle can wake
     */
    public Supplier<Verticle> capturing(Supplier<? extends Verticle> original) {
        return () -> {
            Verticle created = original.get();
            if (!(created instanceof OutboxRelay delegate)) {
                throw new IllegalStateException("The deployment does not create an outbox relay");
            }
            return new Capturing(delegate);
        };
    }

    /** Whether a relay has started under this handle. */
    public boolean isStarted() {
        return relay != null && context != null;
    }

    /**
     * Wakes the relay as a database notification does: on the relay's own context it resets the backoff and asks the
     * poll loop for a pass now. The call returns at once and may be made from any thread.
     *
     * @throws IllegalStateException if no relay has started under this handle
     */
    public void wake() {
        OutboxRelay target = relay;
        Context on = context;
        if (target == null || on == null) {
            throw new IllegalStateException("No relay has started under this handle");
        }
        on.runOnContext(ignored -> target.onNotification());
    }

    private final class Capturing extends AbstractVerticle {
        private final OutboxRelay delegate;

        private Capturing(OutboxRelay delegate) {
            this.delegate = delegate;
        }

        @Override
        public void start(Promise<Void> startPromise) throws Exception {
            delegate.init(vertx, context);
            relay = delegate;
            RelayHandle.this.context = context;
            delegate.start(startPromise);
        }

        @Override
        public void stop(Promise<Void> stopPromise) throws Exception {
            delegate.stop(stopPromise);
        }
    }
}
