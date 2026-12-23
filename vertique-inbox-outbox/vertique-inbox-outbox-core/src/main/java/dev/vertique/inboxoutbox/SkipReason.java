// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

/**
 * Why the relay settled a claimed entry as published without handing it to a handler.
 *
 * <p>A skip is not a delivery attempt: it charges no attempt and records no failure.
 */
public enum SkipReason {

    /** The reply wait the entry belongs to is no longer open. */
    CLOSED,

    /** The entry's expiry had passed when the relay checked its claim. */
    EXPIRED
}
