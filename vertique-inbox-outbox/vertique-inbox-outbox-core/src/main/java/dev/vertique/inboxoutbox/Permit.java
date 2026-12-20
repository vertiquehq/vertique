// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

/**
 * INTERNAL framework seam: the answer to whether a claimed deadline entry may still be delivered.
 */
public enum Permit {

    /** The entry may be delivered now. */
    SEND,

    /** The entry no longer needs delivery: its wait is closed or already answered. */
    CLOSED,

    /** The entry's expiry has passed. */
    EXPIRED,

    /** The claim no longer belongs to the caller. */
    LOST
}
