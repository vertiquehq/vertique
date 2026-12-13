// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.db;

import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.db.exception.InvalidDataAccessUsageException;
import dev.vertique.db.query.Condition;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
}
