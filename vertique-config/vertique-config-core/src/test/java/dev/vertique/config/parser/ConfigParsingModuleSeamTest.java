// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.config.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dev.vertique.core.config.ConfigMapper;
import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.json.Jackson2JsonProfileCodec;
import dev.vertique.json.Jackson2JsonProfiles;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Dagger seam test for {@link ConfigParsingModule}. Proves that:
 *
 * <ul>
 *   <li><strong>no override</strong> — a {@code @Component} listing only {@link ConfigParsingModule} (no
 *       {@code @ConfigMapper} provider) resolves a non-null {@link ConfigParser} — a
 *       {@link DefaultConfigParser} over the lenient default — and parses a fixture exactly as the
 *       direct lenient parser does;
 *   <li><strong>override</strong> — a second {@code @Component} that also installs an
 *       {@link OverrideModule} binding {@code @Provides @ConfigMapper JsonProfileCodec} resolves exactly
 *       one {@link ConfigParser} binding (no duplicate-binding error) and the app-specific override
 *       module is in effect.
 * </ul>
 *
 * <p>The {@code @ConfigMapper} provider in the override case is finalized in place by the seam
 * (mandatory modules + lenient policy re-layered), so its app-specific custom deserializer survives
 * while the framework guarantees still hold.
 */
class ConfigParsingModuleSeamTest {

    /** A value type the override's custom module deserializes (upper-casing the string). */
    record Marker(String value) {}

    /** Custom deserializer proving the override mapper is the one actually parsing config. */
    static final class MarkerDeserializer extends JsonDeserializer<Marker> {
        @Override
        public Marker deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            return new Marker(p.getValueAsString().toUpperCase());
        }
    }

    /** A simple record probing default behavior in the no-override case. */
    record Plain(String name, int port) {}

    /** A record carrying the override-only {@link Marker} type. */
    record WithMarker(Marker marker) {}

    // --- no @ConfigMapper provider ---

    @Singleton
    @Component(modules = ConfigParsingModule.class)
    interface DefaultComponent {
        ConfigParser configParser();
    }

    @Test
    @DisplayName("component with only ConfigParsingModule resolves the lenient default parser")
    void noOverrideResolvesLenientDefaultParser() {
        DefaultComponent component = DaggerConfigParsingModuleSeamTest_DefaultComponent.create();

        ConfigParser parser = component.configParser();

        assertNotNull(parser, "ConfigParser must resolve without any @ConfigMapper provider");
        assertInstanceOf(DefaultConfigParser.class, parser, "default binding must be a DefaultConfigParser");

        // Parses a fixture exactly as the direct lenient parser does (lenient coercion + unknown-key tolerance).
        JsonObject section =
                new JsonObject().put("name", "svc").put("port", "8080").put("extra", "ignored");
        Plain viaSeam = parser.parse(section, Plain.class);
        Plain viaDirect = new DefaultConfigParser(DefaultConfigMapper.lenient()).parse(section, Plain.class);

        assertEquals(viaDirect, viaSeam, "seam default parser must match the direct lenient parser");
        assertEquals("svc", viaSeam.name());
        assertEquals(8080, viaSeam.port(), "lenient coercion applies through the seam default");
    }

    // --- @ConfigMapper override present ---

    /**
     * Override module supplying an app-specific {@code @ConfigMapper} mapper. The mapper registers a
     * custom {@link Marker} deserializer the lenient default does not have; the seam finalizes it in
     * place, so app-specific behavior and framework guarantees coexist.
     */
    @Module
    static final class OverrideModule {
        @Provides
        @ConfigMapper
        static JsonProfileCodec configMapper() {
            SimpleModule appModule = new SimpleModule("seam-marker-module");
            appModule.addDeserializer(Marker.class, new MarkerDeserializer());
            return Jackson2JsonProfiles.of(
                    JsonProfileId.of("seam-marker"),
                    JsonMapper.builder().addModule(appModule).build());
        }
    }

    @Singleton
    @Component(modules = {ConfigParsingModule.class, OverrideModule.class})
    interface OverrideComponent {
        ConfigParser configParser();
    }

    @Test
    @DisplayName("component with a @ConfigMapper override resolves one binding with the override in effect")
    void overrideResolvesSingleBindingWithAppModule() {
        OverrideComponent component = DaggerConfigParsingModuleSeamTest_OverrideComponent.create();

        // Exactly one ConfigParser binding resolves — a duplicate binding would fail Dagger codegen,
        // so reaching this point already proves no duplicate-binding error.
        ConfigParser parser = component.configParser();

        assertNotNull(parser, "ConfigParser must resolve with the @ConfigMapper override present");
        assertInstanceOf(DefaultConfigParser.class, parser);

        // The app-specific module is in effect: the lenient default has no deserializer mapping a
        // bare JSON string to Marker, whereas the override's custom deserializer upper-cases it.
        WithMarker parsed = parser.parse(new JsonObject().put("marker", "release"), WithMarker.class);
        assertEquals(
                new Marker("RELEASE"),
                parsed.marker(),
                "the @ConfigMapper override's custom Marker deserializer must be in effect");
    }

    // --- @ConfigMapper profile ---

    /** The profile the component binds, kept so the test can inspect the mapper the parser finalized. */
    static final JsonProfileCodec PROFILE = Jackson2JsonProfiles.of(
            JsonProfileId.of("config-seam-test"),
            JsonMapper.builder()
                    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .build());

    /** Binds the config profile. */
    @Module
    static final class ProfileModule {
        @Provides
        @ConfigMapper
        static JsonProfileCodec configProfile() {
            return PROFILE;
        }
    }

    @Singleton
    @Component(modules = {ConfigParsingModule.class, ProfileModule.class})
    interface ProfileComponent {
        ConfigParser configParser();
    }

    @Test
    @DisplayName("the profile's own mapper is finalized in place when the parser is provided")
    void profileMapperIsFinalizedInPlace() {
        ObjectMapper unwrapped = Jackson2JsonProfileCodec.objectMapper(PROFILE);
        Set<Object> mandatoryIds = DefaultConfigMapper.lenient().getRegisteredModuleIds();
        assertFalse(
                unwrapped.getRegisteredModuleIds().containsAll(mandatoryIds),
                "precondition: the profile's mapper starts without the mandatory modules");

        ConfigParser parser =
                DaggerConfigParsingModuleSeamTest_ProfileComponent.create().configParser();

        assertNotNull(parser);
        Set<Object> ids = unwrapped.getRegisteredModuleIds();
        assertTrue(
                ids.containsAll(mandatoryIds),
                "the mandatory modules' ids must be registered on the unwrapped mapper: " + ids);
        assertFalse(
                unwrapped.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES),
                "the lenient policy must be applied on the instance the profile unwraps to");
    }
}
