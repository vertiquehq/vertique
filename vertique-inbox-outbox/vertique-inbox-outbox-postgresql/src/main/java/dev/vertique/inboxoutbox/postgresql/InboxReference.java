// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import jakarta.annotation.Nullable;

/**
 * The identifier column of one existing inbox row. A row without an identifier is an instance with a
 * {@code null} component, which keeps it distinct from an absent row.
 *
 * @param resultId the stored identifier, or {@code null} when the row holds SQL {@code NULL}
 */
record InboxReference(@Nullable String resultId) {

    @Override
    public String toString() {
        return "InboxReference[resultId=" + (resultId == null ? "null" : "<redacted>") + "]";
    }
}
