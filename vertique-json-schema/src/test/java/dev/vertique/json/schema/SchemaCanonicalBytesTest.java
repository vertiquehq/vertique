// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.json.DefaultJsonProfileRegistry;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pins the canonical schema text the generator publishes for every fixture type of the generator tests,
 * in the default mode and in the strict and decimal-override profile modes, including the Swagger
 * {@code ##default} sentinel case and decimal bounds that keep their written digits. The expected bytes
 * were captured from the canonicalizer before the canonical writer was consolidated and must never be
 * re-baselined; a difference is a defect in the canonicalizer.
 *
 * <p>A corpus entry is named {@code <mode>/<type>}: the mode is {@code default}, {@code input-strict},
 * {@code output-strict}, {@code input-decimal} or {@code output-decimal}; the type is a nested fixture
 * class of this package ({@code Fixtures$Nested}) or a static {@link Type} constant
 * ({@code Fixtures#CONSTANT}).
 */
class SchemaCanonicalBytesTest {

    private static final String CORPUS = "schema-canonical-bytes.json";

    /** Carries decimal bounds whose written trailing zeros must survive canonicalization. */
    static final class DecimalBoundDto {

        /** Lower bound written with trailing zeros. */
        @DecimalMin("0.1000")
        public double ratio;

        /** Upper bound written with trailing zeros. */
        @DecimalMax("99.5000")
        public double share;

        /** A decimal amount whose profile form is a string. */
        @DecimalMin("0.1000")
        public BigDecimal amount;
    }

    static Stream<Arguments> corpus() throws IOException {
        List<Arguments> entries = new ArrayList<>();
        try (InputStream in = SchemaCanonicalBytesTest.class.getResourceAsStream(CORPUS)) {
            JsonArray array = new JsonArray(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            for (Object element : array) {
                JsonObject entry = (JsonObject) element;
                entries.add(Arguments.of(entry.getString("subject"), entry.getString("expected")));
            }
        }
        return entries.stream();
    }

    /** Generates the canonical text of one corpus subject through the generator's public entry point. */
    static String generate(String subject) throws ReflectiveOperationException {
        int slash = subject.indexOf('/');
        String mode = subject.substring(0, slash);
        Type type = resolve(subject.substring(slash + 1));
        return generator(mode).generateCanonical(type);
    }

    private static AnnotationJsonSchemaGenerator generator(String mode) {
        return switch (mode) {
            case "default" -> AnnotationJsonSchemaGenerator.withVictoolsDefaults();
            case "input-strict" -> AnnotationJsonSchemaGenerator.forInputProfile(strict());
            case "output-strict" -> AnnotationJsonSchemaGenerator.forOutputProfile(strict());
            case "input-decimal" ->
                AnnotationJsonSchemaGenerator.forInputProfile(HardeningFixtures.decimalOverrideProfile());
            case "output-decimal" ->
                AnnotationJsonSchemaGenerator.forOutputProfile(HardeningFixtures.decimalOverrideProfile());
            default -> throw new IllegalArgumentException("unknown mode " + mode);
        };
    }

    private static JsonProfileCodec strict() {
        return new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of("vertique-strict"));
    }

    private static Type resolve(String type) throws ReflectiveOperationException {
        int hash = type.indexOf('#');
        if (hash < 0) {
            return Class.forName(SchemaCanonicalBytesTest.class.getPackageName() + "." + type);
        }
        Class<?> owner = Class.forName(SchemaCanonicalBytesTest.class.getPackageName() + "." + type.substring(0, hash));
        Field constant = owner.getDeclaredField(type.substring(hash + 1));
        constant.setAccessible(true);
        return (Type) constant.get(null);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("corpus")
    @DisplayName("every fixture schema is published as its stored canonical bytes")
    void publishesStoredCanonicalBytes(String subject, String expected) throws ReflectiveOperationException {
        // Given: a fixture type, a generator mode and the canonical bytes stored for them
        // When: the generator publishes the canonical schema
        String actual = generate(subject);

        // Then: the bytes are identical to the stored bytes
        assertEquals(expected, actual, subject);
    }

    @Test
    @DisplayName("the Swagger default sentinel is dropped and a real default survives, in the stored bytes")
    void sentinelDefaultIsDroppedInStoredBytes() throws IOException {
        // Given: the stored canonical bytes of the body DTO with a sentinel default and a real default
        String stored = corpus().filter(a -> "default/ProofFixtures$SentinelDto".equals(a.get()[0]))
                .map(a -> (String) a.get()[1])
                .findFirst()
                .orElseThrow();

        // When / Then: the sentinel text is absent and the real default is present
        assertTrue(!stored.contains("##default"), stored);
        assertTrue(stored.contains("\"default\":\"eur\""), stored);
    }

    @Test
    @DisplayName("a decimal bound keeps its written digits in the stored bytes")
    void decimalBoundKeepsWrittenDigitsInStoredBytes() throws IOException {
        // Given: the stored canonical bytes of the DTO with decimal bounds written as 0.1000 and 99.5000
        String stored = corpus().filter(a -> "default/SchemaCanonicalBytesTest$DecimalBoundDto".equals(a.get()[0]))
                .map(a -> (String) a.get()[1])
                .findFirst()
                .orElseThrow();

        // When / Then: the digits are kept as written
        assertTrue(stored.contains("0.1000"), stored);
        assertTrue(stored.contains("99.5000"), stored);
    }
}
