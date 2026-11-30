// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

/**
 * INTERNAL framework seam, public only for use across framework modules; outside the maturity promise and
 * subject to change without notice. Applications never reference it.
 *
 * <p>The six read limits a protocol JSON setup applies to the document it reads. Each maps to the Jackson
 * {@code StreamReadConstraints} limit of the same name.
 *
 * @param maxNestingDepth the deepest object and array nesting accepted
 * @param maxNumberLength the longest numeric token accepted, in characters
 * @param maxStringLength the longest string value accepted, in characters
 * @param maxNameLength the longest object field name accepted, in characters
 * @param maxDocumentLength the longest document accepted, in bytes
 * @param maxTokenCount the most tokens one document may contain
 */
public record JsonReadLimits(
        int maxNestingDepth,
        int maxNumberLength,
        int maxStringLength,
        int maxNameLength,
        long maxDocumentLength,
        long maxTokenCount) {

    /**
     * Validates that every limit is positive.
     *
     * @throws IllegalArgumentException if any limit is zero or negative
     */
    public JsonReadLimits {
        if (maxNestingDepth <= 0
                || maxNumberLength <= 0
                || maxStringLength <= 0
                || maxNameLength <= 0
                || maxDocumentLength <= 0
                || maxTokenCount <= 0) {
            throw new IllegalArgumentException("every JSON read limit must be positive");
        }
    }
}
