// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.config.parser;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dev.vertique.core.config.ConfigMapper;
import dev.vertique.core.config.ConfigParser;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves that an application still binding {@code @ConfigMapper ObjectMapper}, which nothing would
 * otherwise consume, fails when the {@link ConfigParser} is requested instead of silently losing its
 * configuration modules.
 */
class ConfigMapperLeftoverBindingTest {

    /** Binds the superseded {@code @ConfigMapper ObjectMapper} and no profile. */
    @Module
    static final class LeftoverModule {
        @Provides
        @ConfigMapper
        static ObjectMapper configMapper() {
            return JsonMapper.builder().build();
        }
    }

    @Singleton
    @Component(modules = {ConfigParsingModule.class, LeftoverModule.class})
    interface LeftoverComponent {
        ConfigParser configParser();
    }

    @Test
    @DisplayName("a leftover @ConfigMapper ObjectMapper binding fails with a migration message")
    void leftoverObjectMapperBindingFailsWithMigrationMessage() {
        LeftoverComponent component = DaggerConfigMapperLeftoverBindingTest_LeftoverComponent.create();

        IllegalStateException thrown = assertThrows(IllegalStateException.class, component::configParser);

        String message = thrown.getMessage();
        assertTrue(
                message.contains("@ConfigMapper ObjectMapper"), "message must name the leftover binding: " + message);
        assertTrue(message.contains("Jackson2JsonProfiles.of"), "message must name the replacement: " + message);
    }
}
