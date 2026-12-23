// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

/**
 * The result of checking a claim before delivery: whether the claim is still the caller's and, for an entry with
 * an expiry, whether the expiry is still ahead.
 */
public enum ClaimStatus {

    /** The claim is current and the entry may be delivered. */
    CURRENT,

    /** The claim is current but the entry's expiry has passed. */
    EXPIRED,

    /** The claim is no longer the caller's: the entry is not being processed, belongs to another claim or owner. */
    LOST
}
