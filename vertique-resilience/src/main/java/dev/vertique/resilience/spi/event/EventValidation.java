// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.resilience.spi.event;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

final class EventValidation {
    private static final int MAX_PREFIX_LENGTH = 64;
    private static final int DIGEST_LENGTH = 64;

    private EventValidation() {}

    /**
     * Accepts exactly the keys matching {@code [a-z0-9:-]{1,64}:[0-9a-f]{64}}. The check is written out
     * because it runs for every event: a regular expression would allocate a matcher each time.
     */
    static String key(String value) {
        return isDerivedKey(value) ? value : invalid("key");
    }

    private static boolean isDerivedKey(String value) {
        if (value == null) {
            return false;
        }
        int prefixLength = value.length() - DIGEST_LENGTH - 1;
        if (prefixLength < 1 || prefixLength > MAX_PREFIX_LENGTH || value.charAt(prefixLength) != ':') {
            return false;
        }
        for (int index = 0; index < prefixLength; index++) {
            char character = value.charAt(index);
            if (!(isLowerAlphanumeric(character) || character == ':' || character == '-')) {
                return false;
            }
        }
        for (int index = prefixLength + 1; index < value.length(); index++) {
            char character = value.charAt(index);
            if (!((character >= '0' && character <= '9') || (character >= 'a' && character <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLowerAlphanumeric(char character) {
        return (character >= 'a' && character <= 'z') || (character >= '0' && character <= '9');
    }

    static long positive(long value, String name) {
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    static int positive(int value, String name) {
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }

    static int nonNegative(int value, String name) {
        if (value < 0) throw new IllegalArgumentException(name + " must not be negative");
        return value;
    }

    static long nonNegative(long value, String name) {
        if (value < 0) throw new IllegalArgumentException(name + " must not be negative");
        return value;
    }

    static <T> T required(T value, String name) {
        return Objects.requireNonNull(value, name);
    }

    static Set<ResilienceConcern> concerns(Set<ResilienceConcern> value) {
        return Set.copyOf(required(value, "enabledConcerns"));
    }

    static Optional<String> optionalKey(Optional<String> value) {
        return required(value, "triggeringOperationKey").map(EventValidation::key);
    }

    static OptionalLong optionalId(OptionalLong value) {
        return required(value, "triggeringExecutionId");
    }

    private static <T> T invalid(String name) {
        throw new IllegalArgumentException(name + " must be a derived resilience key");
    }
}
