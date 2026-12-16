// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

/** The level of a persisted job log entry, as used to select entries. */
public enum JobLogLevel {
    /** Informational entries. */
    INFO,
    /** Warning entries. */
    WARN,
    /** Error entries. */
    ERROR
}
