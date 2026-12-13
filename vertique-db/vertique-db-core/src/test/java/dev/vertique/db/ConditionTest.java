// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.db.exception.InvalidDataAccessUsageException;
import dev.vertique.db.query.Condition;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/** Verifies structural validation when callers create conditions, before any SQL is built. */
class ConditionTest {

    @Test
    @DisplayName("Groups and where reject empty arguments, null arrays and null children immediately")
    void rejectsEmptyAndNullChildren() {
        var omitted = Condition.omit();
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.and());
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.or());
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.and((Condition[]) null));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.or((Condition[]) null));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.and(omitted, null));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.or(null, omitted));

        var builder = QueryTest.StubQuery.builder();
        assertThrows(InvalidDataAccessUsageException.class, () -> builder.where());
        assertThrows(InvalidDataAccessUsageException.class, () -> builder.where((Condition[]) null));
        assertThrows(InvalidDataAccessUsageException.class, () -> builder.where(omitted, null));
    }

    @Test
    @DisplayName("Only optional membership accepts a missing collection and neither form permits null members")
    void rejectsNullCollectionAndNullMembers() {
        var withNull = Arrays.asList("east", null);

        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.in("scope", null));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.in("scope", withNull));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.inIfPresent("scope", withNull));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.inIfPresent("t..scope", null));
    }

    @Test
    @DisplayName("Invalid condition paths become usage errors without exposing the original validator input")
    void adaptsIdentifierErrors() {
        for (String path : Arrays.asList(null, "t..name")) {
            var required = assertThrows(InvalidDataAccessUsageException.class, () -> Condition.eq(path, "value"));
            var optional = assertThrows(InvalidDataAccessUsageException.class, () -> Condition.eqIfPresent(path, null));
            var identifier = assertThrows(InvalidDataAccessUsageException.class, () -> Condition.identifier(path));

            for (var failure : List.of(required, optional, identifier)) {
                assertPrivate(failure, "t..name");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"items[1", "items]", "(items[1)]", "items[(1])"})
    @DisplayName("An unmatched or crossed subscript delimiter fails at template construction")
    void rejectsUnbalancedTemplateDelimiters(String expression) {
        var failure = assertThrows(
                InvalidDataAccessUsageException.class,
                () -> Condition.sql("privateColumn = " + expression + " AND name = {0}", "privateArgument"));
        assertPrivate(failure, "privateColumn", "privateArgument");
    }

    @Test
    @DisplayName("Array casts and subscripts accept nested expressions and ignore protected delimiters")
    void acceptsArraysAndProtectedBrackets() {
        assertDoesNotThrow(() -> Condition.sql("name = ANY({0}::varchar[])", (Object) new String[] {"Alice"}));
        assertDoesNotThrow(() -> Condition.sql("(items[({0} + 1)]) = {1}", 1, "Alice"));
        assertDoesNotThrow(() -> Condition.sql("""
                "name]" = '[' AND note = $q$ [( $q$ /* ] */
                AND items[{0}] = {1} -- [
                """, 1, "Alice"));
    }

    @Test
    @DisplayName("Templates reject malformed slots, protected regions and argument mismatches at construction")
    void rejectsMalformedExpressionsPrivately() {
        var logger = (Logger) LoggerFactory.getLogger("dev.vertique.db");
        var previous = logger.getLevel();
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            logger.setLevel(Level.TRACE);
            Condition.sql("{0} = {1}", Condition.identifier("t.privateColumn"), "privateArgument");
            assertThrows(InvalidDataAccessUsageException.class, () -> Condition.identifier("t..privateColumn"));
            checkMalformedTemplates();
        } finally {
            logger.setLevel(previous);
            logger.detachAppender(events);
            events.stop();
        }
        for (var event : events.list) {
            assertNoMarkers(event.getFormattedMessage(), "privateColumn", "privateArgument");
            for (var cause = event.getThrowableProxy(); cause != null; cause = cause.getCause()) {
                assertNoMarkers(String.valueOf(cause.getMessage()), "privateColumn", "privateArgument");
            }
        }
    }

    private static void checkMalformedTemplates() {
        String argument = "privateArgument";
        for (String expression : List.of(
                "{0",
                "{0}}",
                "{}",
                "{ 0}",
                "{00}",
                "{-1}",
                "{x}",
                "{2147483648}",
                "{99999999999999999999}",
                "{1}",
                "{0} + $1",
                "{0};",
                "({0}",
                "{0})",
                "{0} /*",
                "{0} + '",
                "{0} + \"",
                "{0} + $q$unfinished",
                "'{0}'",
                "{0} + {1}")) {
            String template = "privateColumn = " + expression;
            var failure = assertThrows(
                    InvalidDataAccessUsageException.class, () -> Condition.sql(template, argument), expression);
            assertPrivate(failure, "privateColumn", argument, "2147483648", "99999999999999999999");
        }
        var unused = assertThrows(
                InvalidDataAccessUsageException.class, () -> Condition.sql("privateColumn = {0}", 1, argument));
        assertPrivate(unused, "privateColumn", argument);
        for (var omitted : List.of(Condition.omit(), Condition.and(Condition.eqIfPresent("id", null)))) {
            var failure = assertThrows(
                    InvalidDataAccessUsageException.class,
                    () -> Condition.sql("{0} AND privateColumn = {1}", omitted, argument));
            assertPrivate(failure, "privateColumn", argument);
        }
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.sql(null));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.sql(" "));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.sql("/* {0} */ -- ignored"));
        assertThrows(InvalidDataAccessUsageException.class, () -> Condition.sql("TRUE", (Object[]) null));
    }

    private static void assertPrivate(Throwable failure, String... markers) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertNoMarkers(cause.toString(), markers);
        }
    }

    private static void assertNoMarkers(String text, String... markers) {
        for (String marker : markers) {
            assertFalse(text.contains(marker), "Composition diagnostics must not disclose inputs");
        }
    }
}
