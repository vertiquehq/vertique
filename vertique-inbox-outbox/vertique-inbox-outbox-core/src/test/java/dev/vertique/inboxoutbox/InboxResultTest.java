// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link InboxResult} sealed hierarchy — {@link InboxResult.Processed} and
 * {@link InboxResult.Duplicate} variants, convenience methods, and pattern matching.
 */
@DisplayName("InboxResult")
class InboxResultTest {

    @Nested
    @DisplayName("Processed(value)")
    class ProcessedVariant {

        @Test
        @DisplayName("isProcessed() returns true")
        void isProcessedReturnsTrue() {
            InboxResult<String> result = new InboxResult.Processed<>("hello");
            assertTrue(result.isProcessed());
        }

        @Test
        @DisplayName("isDuplicate() returns false")
        void isDuplicateReturnsFalse() {
            InboxResult<String> result = new InboxResult.Processed<>("hello");
            assertFalse(result.isDuplicate());
        }

        @Test
        @DisplayName("value() returns the processed value")
        void valueReturnsProcessedValue() {
            InboxResult<String> result = new InboxResult.Processed<>("hello");
            assertEquals("hello", result.value());
        }

        @Test
        @DisplayName("value() returns null when value is null")
        void valueCanBeNull() {
            InboxResult<String> result = new InboxResult.Processed<>(null);
            assertEquals(null, result.value());
        }

        @Test
        @DisplayName("works with non-String type parameter")
        void worksWithIntegerType() {
            InboxResult<Integer> result = new InboxResult.Processed<>(42);
            assertEquals(42, result.value());
        }
    }

    @Nested
    @DisplayName("Duplicate()")
    class DuplicateVariant {

        @Test
        @DisplayName("isProcessed() returns false")
        void isProcessedReturnsFalse() {
            InboxResult<String> result = new InboxResult.Duplicate<>();
            assertFalse(result.isProcessed());
        }

        @Test
        @DisplayName("isDuplicate() returns true")
        void isDuplicateReturnsTrue() {
            InboxResult<String> result = new InboxResult.Duplicate<>();
            assertTrue(result.isDuplicate());
        }

        @Test
        @DisplayName("value() throws IllegalStateException")
        void valueThrowsIllegalStateException() {
            InboxResult<String> result = new InboxResult.Duplicate<>();
            assertThrows(IllegalStateException.class, result::value);
        }

        @Test
        @DisplayName("value() exception message mentions duplicate")
        void valueExceptionMessageMentionsDuplicate() {
            InboxResult<String> result = new InboxResult.Duplicate<>();
            IllegalStateException ex = assertThrows(IllegalStateException.class, result::value);
            assertTrue(ex.getMessage().toLowerCase().contains("duplicate"));
        }
    }

    @Nested
    @DisplayName("pattern matching with switch")
    class PatternMatching {

        @Test
        @DisplayName("switch routes Processed to first branch")
        void switchRoutesProcessedToFirstBranch() {
            InboxResult<String> result = new InboxResult.Processed<>("response");
            String outcome =
                    switch (result) {
                        case InboxResult.Processed<String> p -> "processed:" + p.value();
                        case InboxResult.Duplicate<String> ignored -> "duplicate";
                    };
            assertEquals("processed:response", outcome);
        }

        @Test
        @DisplayName("switch routes Duplicate to second branch")
        void switchRoutesDuplicateToBranch() {
            InboxResult<String> result = new InboxResult.Duplicate<>();
            String outcome =
                    switch (result) {
                        case InboxResult.Processed<String> ignored -> "processed";
                        case InboxResult.Duplicate<String> ignored -> "duplicate";
                    };
            assertEquals("duplicate", outcome);
        }
    }

    @Nested
    @DisplayName("resultId component")
    class ResultIdComponent {

        @Test
        @DisplayName("the previous-arity constructors leave resultId null")
        void previousConstructorsLeaveResultIdNull() {
            InboxResult<String> processed = new InboxResult.Processed<>("hello");
            InboxResult<String> duplicate = new InboxResult.Duplicate<>();

            assertNull(processed.resultId());
            assertNull(duplicate.resultId());
            assertEquals(new InboxResult.Processed<>("hello", null), processed);
            assertEquals(new InboxResult.Duplicate<String>(null), duplicate);
        }

        @Test
        @DisplayName("both variants expose resultId through InboxResult")
        void bothVariantsExposeResultId() {
            InboxResult<String> processed = new InboxResult.Processed<>("hello", "order-1");
            InboxResult<String> duplicate = new InboxResult.Duplicate<>("order-2");

            assertEquals("order-1", processed.resultId());
            assertEquals("order-2", duplicate.resultId());
        }

        @Test
        @DisplayName("a processed result keeps the identical value instance, including null")
        void processedKeepsValue() {
            Object value = new Object();

            assertSame(value, new InboxResult.Processed<>(value, "id").value());
            assertNull(new InboxResult.Processed<>(null, "id").value());
        }

        @Test
        @DisplayName("value() on a duplicate with an ID still throws, mentioning a duplicate")
        void duplicateWithIdStillThrows() {
            InboxResult<String> result = new InboxResult.Duplicate<>("order-1");

            IllegalStateException ex = assertThrows(IllegalStateException.class, result::value);
            assertTrue(ex.getMessage().toLowerCase().contains("duplicate"));
            assertFalse(ex.getMessage().contains("order-1"));
        }

        @Test
        @DisplayName("an empty resultId is rejected by both variants")
        void emptyResultIdRejected() {
            assertThrows(IllegalArgumentException.class, () -> new InboxResult.Processed<>("hello", ""));
            assertThrows(IllegalArgumentException.class, () -> new InboxResult.Duplicate<String>(""));
        }

        @Test
        @DisplayName("whitespace and case are kept as given")
        void noNormalization() {
            assertEquals(" MiXed Id ", new InboxResult.Duplicate<String>(" MiXed Id ").resultId());
            assertEquals(" ", new InboxResult.Processed<>("v", " ").resultId());
        }

        @Test
        @DisplayName("equality and hashing include every component")
        void equalityIncludesAllComponents() {
            assertEquals(new InboxResult.Processed<>("v", "a"), new InboxResult.Processed<>("v", "a"));
            assertEquals(
                    new InboxResult.Processed<>("v", "a").hashCode(), new InboxResult.Processed<>("v", "a").hashCode());
            assertNotEquals(new InboxResult.Processed<>("v", "a"), new InboxResult.Processed<>("v", "b"));
            assertNotEquals(new InboxResult.Processed<>("v", "a"), new InboxResult.Processed<>("v"));
            assertNotEquals(new InboxResult.Processed<>("v", "a"), new InboxResult.Processed<>("w", "a"));
            assertEquals(new InboxResult.Duplicate<String>("a"), new InboxResult.Duplicate<String>("a"));
            assertEquals(
                    new InboxResult.Duplicate<String>("a").hashCode(),
                    new InboxResult.Duplicate<String>("a").hashCode());
            assertNotEquals(new InboxResult.Duplicate<String>("a"), new InboxResult.Duplicate<String>("b"));
            assertNotEquals(new InboxResult.Duplicate<String>("a"), new InboxResult.Duplicate<String>());
        }

        @Test
        @DisplayName("positional record patterns match with the additional final component")
        void positionalPatterns() {
            assertEquals("v/a", describe(new InboxResult.Processed<>("v", "a")));
            assertEquals("duplicate/b", describe(new InboxResult.Duplicate<>("b")));
        }

        private String describe(InboxResult<String> result) {
            return switch (result) {
                case InboxResult.Processed<String>(var value, var id) -> value + "/" + id;
                case InboxResult.Duplicate<String>(var id) -> "duplicate/" + id;
            };
        }
    }

    @Nested
    @DisplayName("string representation")
    class StringRepresentation {

        private static final String VALUE_MARKER = "work-value-marker-7f31";
        private static final String ID_MARKER = "result-id-marker-9c42";

        @Test
        @DisplayName("Processed.toString() contains neither the work value nor the ID")
        void processedIsRedacted() {
            String text = new InboxResult.Processed<>(VALUE_MARKER, ID_MARKER).toString();

            assertFalse(text.contains(VALUE_MARKER), text);
            assertFalse(text.contains(ID_MARKER), text);
        }

        @Test
        @DisplayName("Processed.toString() hides the value without an ID as well")
        void processedWithoutIdIsRedacted() {
            String text = new InboxResult.Processed<>(VALUE_MARKER).toString();

            assertFalse(text.contains(VALUE_MARKER), text);
        }

        @Test
        @DisplayName("Duplicate.toString() does not contain the ID")
        void duplicateIsRedacted() {
            String text = new InboxResult.Duplicate<String>(ID_MARKER).toString();

            assertFalse(text.contains(ID_MARKER), text);
        }

        @Test
        @DisplayName("toString() never calls toString() on the work value")
        void valueIsNotStringified() {
            Object value = new Object() {
                @Override
                public String toString() {
                    return VALUE_MARKER;
                }
            };

            assertFalse(new InboxResult.Processed<>(value, "id").toString().contains(VALUE_MARKER));
        }
    }
}
