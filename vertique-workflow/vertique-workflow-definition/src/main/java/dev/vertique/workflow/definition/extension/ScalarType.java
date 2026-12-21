// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.definition.extension;

/** Exact literal types accepted by a document extension. */
public enum ScalarType {
    /** A string without interpretation. */
    STRING,
    /** A signed 64-bit integer. */
    LONG,
    /** A boolean. */
    BOOLEAN
}
