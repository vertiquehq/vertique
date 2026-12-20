// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import java.util.Objects;

/**
 * INTERNAL framework seam: what a {@link DeadlineHandler} reports for one claimed deadline entry.
 *
 * <p>An {@link Attempt} carries an ordinary {@link OutboxPublishResult} and is classified as any publish result is.
 * A {@link Skip} and a {@link Lost} are not attempts: they never charge one.
 */
public sealed interface DeadlineResult {

    /**
     * A delivery attempt was made, or failed, and ends in an ordinary publish result.
     *
     * @param result the publish result, classified by the relay's usual rules
     */
    record Attempt(OutboxPublishResult result) implements DeadlineResult {

        /** Requires a result. */
        public Attempt {
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * No delivery was attempted because the entry is closed or expired.
     *
     * @param reason {@link Permit#CLOSED} or {@link Permit#EXPIRED}
     */
    record Skip(Permit reason) implements DeadlineResult {

        /** Requires {@link Permit#CLOSED} or {@link Permit#EXPIRED}. */
        public Skip {
            Objects.requireNonNull(reason, "reason");
            if (reason != Permit.CLOSED && reason != Permit.EXPIRED) {
                throw new IllegalArgumentException("A skip is closed or expired, not " + reason);
            }
        }
    }

    /** The claim no longer belongs to the relay; nothing is delivered and nothing is written. */
    record Lost() implements DeadlineResult {}
}
