// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.json;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonSchemaTypeOverride;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests proving that none of the built-in profiles declares a JSON Schema type override: the
 * {@code vertique-strict} profile writes decimals as plain numbers, so a {@code BigDecimal} is described
 * as a number like under the other two profiles.
 */
class VertiqueStrictProfileOverrideTest {

    private static JsonProfileCodec strictProfile() {
        return new DefaultJsonProfileRegistry(Set.of()).profile(VertiqueStrictJsonProfileCodec.ID);
    }

    @Test
    @DisplayName("vertique-strict declares no schema override")
    void strictProfileDeclaresNoOverride() {
        // Given: the built-in vertique-strict profile.
        JsonProfileCodec profile = strictProfile();

        // When: its declared schema overrides are read.
        List<JsonSchemaTypeOverride> overrides = profile.jsonSchemaTypeOverrides();

        // Then: the list is empty.
        assertTrue(overrides.isEmpty(), "vertique-strict must declare no schema override");
    }

    @Test
    @DisplayName("vertique-strict's override list is the same stable instance on repeated calls")
    void strictProfileOverrideListStable() {
        JsonProfileCodec profile = strictProfile();

        List<JsonSchemaTypeOverride> first = profile.jsonSchemaTypeOverrides();
        List<JsonSchemaTypeOverride> second = profile.jsonSchemaTypeOverrides();

        assertSame(first, second, "the same override list instance must be returned every call");
    }

    @Test
    @DisplayName("the system and vertique built-in profiles declare no schema overrides")
    void systemAndVertiqueProfilesDeclareNoOverrides() {
        DefaultJsonProfileRegistry registry = new DefaultJsonProfileRegistry(Set.of());

        JsonProfileCodec system = registry.profile(SystemJsonProfileCodec.ID);
        JsonProfileCodec vertique = registry.profile(VertiqueJsonProfileCodec.ID);

        assertTrue(system.jsonSchemaTypeOverrides().isEmpty(), "system profile must declare no schema overrides");
        assertTrue(vertique.jsonSchemaTypeOverrides().isEmpty(), "vertique profile must declare no schema overrides");
    }
}
