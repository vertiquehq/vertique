// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import jakarta.annotation.Nullable;

/**
 * Result returned by {@link InboxService#processOnce} after attempting to process an inbound
 * message exactly once.
 *
 * <p>The sealed hierarchy models two outcomes:
 * <ul>
 *   <li>{@link Processed} — the message was processed for the first time and carries the
 *       result produced by the supplied work function</li>
 *   <li>{@link Duplicate} — the message was already processed; the work function was not
 *       invoked and no work value is available</li>
 * </ul>
 *
 * <p>Both variants carry a nullable {@link #resultId()}: the identifier that was recorded for the
 * message when it was processed with a reference extractor. String representations of both variants
 * redact the identifier and the work value. Equality and hashing include every component.
 *
 * <p>Callers can branch on the result type with pattern matching:
 * <pre>{@code
 * InboxResult<MyResponse> result = await(inboxService.processOnce(id, source, tx, work));
 * return switch (result) {
 *     case InboxResult.Processed<MyResponse> p -> p.value();
 *     case InboxResult.Duplicate<MyResponse> ignored -> cachedResponse();
 * };
 * }</pre>
 *
 * @param <T> the type of value produced by the work function when the message is new
 */
public sealed interface InboxResult<T> {

    /**
     * Returns the identifier recorded for the message.
     *
     * @return the identifier, or {@code null} when the call used no reference extractor or the
     *         recorded message has no identifier
     */
    @Nullable
    String resultId();

    /**
     * Indicates that the message was new and successfully processed.
     *
     * @param <T>      the type of the result value
     * @param value    the value returned by the work function
     * @param resultId the identifier recorded for the message, or {@code null} when none was recorded
     */
    record Processed<T>(T value, @Nullable String resultId) implements InboxResult<T> {

        /**
         * Validates the identifier.
         *
         * @throws IllegalArgumentException if {@code resultId} is the empty string
         */
        public Processed {
            requireNotEmpty(resultId);
        }

        /**
         * Creates a result without a recorded identifier.
         *
         * @param value the value returned by the work function
         */
        public Processed(T value) {
            this(value, null);
        }

        @Override
        public String toString() {
            return "Processed[value=<redacted>, resultId=" + redact(resultId) + "]";
        }
    }

    /**
     * Indicates that the message was a duplicate and was not processed again.
     *
     * @param <T>      the type that would have been produced by the work function
     * @param resultId the identifier recorded by the original processing, or {@code null} when none
     *                 is available
     */
    record Duplicate<T>(@Nullable String resultId) implements InboxResult<T> {

        /**
         * Validates the identifier.
         *
         * @throws IllegalArgumentException if {@code resultId} is the empty string
         */
        public Duplicate {
            requireNotEmpty(resultId);
        }

        /** Creates a result without a recorded identifier. */
        public Duplicate() {
            this(null);
        }

        @Override
        public String toString() {
            return "Duplicate[resultId=" + redact(resultId) + "]";
        }
    }

    private static void requireNotEmpty(String resultId) {
        if (resultId != null && resultId.isEmpty()) {
            throw new IllegalArgumentException("resultId must not be empty");
        }
    }

    private static String redact(String resultId) {
        return resultId == null ? "null" : "<redacted>";
    }

    // --- Convenience Methods ---

    /**
     * Returns {@code true} if this result represents a successfully processed message.
     *
     * @return {@code true} when this is a {@link Processed} result
     */
    default boolean isProcessed() {
        return this instanceof Processed;
    }

    /**
     * Returns {@code true} if this result represents a duplicate message that was skipped.
     *
     * @return {@code true} when this is a {@link Duplicate} result
     */
    default boolean isDuplicate() {
        return this instanceof Duplicate;
    }

    /**
     * Returns the value from a processed result.
     *
     * @return the value produced by the work function
     * @throws IllegalStateException if this is a {@link Duplicate} result
     */
    default T value() {
        if (this instanceof Processed<T> p) {
            return p.value();
        }
        throw new IllegalStateException("Cannot get value from a duplicate InboxResult");
    }
}
