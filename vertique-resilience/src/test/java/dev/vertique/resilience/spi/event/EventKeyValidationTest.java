// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.resilience.spi.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Proof that event keys accept exactly the derived-key grammar {@code [a-z0-9:-]{1,64}:[0-9a-f]{64}}. */
class EventKeyValidationTest {

    private static final Pattern GRAMMAR = Pattern.compile("[a-z0-9:-]{1,64}:[0-9a-f]{64}");
    private static final String DIGEST = "0123456789abcdef".repeat(4);
    private static final String MESSAGE = "key must be a derived resilience key";

    @ParameterizedTest
    @ValueSource(
            strings = {
                "a:",
                "application:operation:",
                "http-client:request:",
                "0:",
                "::",
                "--:",
            })
    @DisplayName("Accepts keys with a valid prefix and digest")
    void acceptsDerivedKeys(String prefix) {
        String key = prefix + DIGEST;

        assertEquals(key, new AttemptStarted(key, 1L, 1).operationKey());
    }

    @Test
    @DisplayName("Accepts a 64-character prefix")
    void acceptsTheLongestPrefix() {
        String key = "a".repeat(64) + ":" + DIGEST;

        assertEquals(key, new AttemptStarted(key, 1L, 1).operationKey());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                ":" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "a" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "a:" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde",
                "a:" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef0",
                "a:" + "0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef",
                "a:" + "0123456789abcdeg0123456789abcdef0123456789abcdef0123456789abcdef",
                "A:" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "a_b:" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "a.b:" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "\u00e4:" + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "a: " + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde",
                "",
            })
    @DisplayName("Rejects keys outside the grammar with the unchanged message")
    void rejectsKeysOutsideTheGrammar(String key) {
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> new AttemptStarted(key, 1L, 1));

        assertEquals(MESSAGE, failure.getMessage());
    }

    @Test
    @DisplayName("Rejects a 65-character prefix")
    void rejectsAPrefixOneCharacterTooLong() {
        String key = "a".repeat(65) + ":" + DIGEST;

        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> new AttemptStarted(key, 1L, 1));

        assertEquals(MESSAGE, failure.getMessage());
    }

    @Test
    @DisplayName("Rejects a null key")
    void rejectsANullKey() {
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> new AttemptStarted(null, 1L, 1));

        assertEquals(MESSAGE, failure.getMessage());
    }

    @Test
    @DisplayName("Validates the state key and the triggering key too")
    void validatesEveryKeyOfAnEvent() {
        String key = "a:" + DIGEST;

        IllegalArgumentException stateKey = assertThrows(
                IllegalArgumentException.class,
                () -> new CircuitCallRejected(key, 1L, "A:" + DIGEST, CircuitState.OPEN));
        IllegalArgumentException triggeringKey = assertThrows(
                IllegalArgumentException.class,
                () -> new CircuitStateChanged(
                        key, CircuitState.CLOSED, CircuitState.OPEN, 1, Optional.of("bad"), OptionalLong.of(1L)));

        assertEquals(MESSAGE, stateKey.getMessage());
        assertEquals(MESSAGE, triggeringKey.getMessage());
    }

    /** Compares the check with the grammar over keys built near every boundary of the grammar. */
    @Test
    @DisplayName("Agrees with the grammar on generated keys")
    void agreesWithTheGrammarOnGeneratedKeys() {
        Random random = new Random(20_261_223L);
        String alphabet = "az09:-AZgfG_. /@[`{\u00e4";
        int accepted = 0;
        for (int sample = 0; sample < 50_000; sample++) {
            int prefixLength = random.nextInt(67);
            int digestLength = 62 + random.nextInt(5);
            StringBuilder key = new StringBuilder();
            for (int index = 0; index < prefixLength; index++) {
                key.append(
                        random.nextInt(24) == 0
                                ? alphabet.charAt(random.nextInt(alphabet.length()))
                                : "abz09:-".charAt(random.nextInt(7)));
            }
            key.append(random.nextInt(10) == 0 ? alphabet.charAt(random.nextInt(alphabet.length())) : ':');
            for (int index = 0; index < digestLength; index++) {
                key.append(
                        random.nextInt(200) == 0
                                ? alphabet.charAt(random.nextInt(alphabet.length()))
                                : "0123456789abcdef".charAt(random.nextInt(16)));
            }
            String candidate = key.toString();

            boolean expected = GRAMMAR.matcher(candidate).matches();
            assertEquals(expected, accepts(candidate), candidate);
            accepted += expected ? 1 : 0;
        }
        assertTrue(accepted > 1_000, "too few valid samples to compare: " + accepted);
    }

    private static boolean accepts(String key) {
        try {
            new AttemptStarted(key, 1L, 1);
            return true;
        } catch (IllegalArgumentException rejected) {
            return false;
        }
    }
}
