// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.config.parser;

import com.fasterxml.jackson.databind.ObjectMapper;
import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dev.vertique.core.config.ConfigMapper;
import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.json.Jackson2JsonProfileCodec;
import jakarta.inject.Singleton;
import java.util.Optional;

/**
 * Dagger module wiring the framework's single {@link ConfigParser} binding. Applications include
 * this module once at the application-component layer so every boundary provider can inject the
 * canonical config parser.
 *
 * <p>The parser is backed either by the lenient default config mapper or, when the application binds
 * a {@code @ConfigMapper JsonProfileCodec} override, by that profile's mapper finalized for config
 * parsing (mandatory modules + lenient policy re-layered in place). The override is optional via
 * {@link BindsOptionalOf}, so an application that does not customize config parsing needs no extra
 * binding. The config profile is dedicated to configuration and must not also be registered as an
 * application profile, because its mapper is changed in place.
 */
@Module
public abstract class ConfigParsingModule {

    /**
     * Declares the optional application-supplied config profile override. When the application binds
     * a {@code @ConfigMapper JsonProfileCodec}, its mapper is finalized for config and used to back
     * the parser; otherwise the lenient default is used.
     *
     * @return the optional override binding declaration
     */
    @BindsOptionalOf
    @ConfigMapper
    abstract JsonProfileCodec configProfileOverride();

    /**
     * Declared only to detect a binding left over from before the qualifier moved to a
     * {@link JsonProfileCodec}; the parser's provision fails when one is present.
     *
     * @return the optional leftover binding declaration
     */
    @BindsOptionalOf
    @ConfigMapper
    abstract ObjectMapper leftoverConfigMapper();

    /**
     * Provides the framework's single {@link ConfigParser}, backed by the application's
     * {@code @ConfigMapper} profile (its mapper finalized for config) when present, or the lenient
     * default config mapper otherwise.
     *
     * @param override the optional application-supplied config profile override
     * @param leftover the optional binding left over from the previous qualified type
     * @return the singleton config parser
     * @throws IllegalStateException if a {@code @ConfigMapper ObjectMapper} is still bound
     */
    @Provides
    @Singleton
    static ConfigParser configParser(
            @ConfigMapper Optional<JsonProfileCodec> override, @ConfigMapper Optional<ObjectMapper> leftover) {
        if (leftover.isPresent()) {
            throw new IllegalStateException("@ConfigMapper now qualifies a JsonProfileCodec; replace the "
                    + "@ConfigMapper ObjectMapper binding with Jackson2JsonProfiles.of(id, mapper)");
        }
        ObjectMapper mapper = override.map(profile ->
                        DefaultConfigMapper.finalizeForConfig(Jackson2JsonProfileCodec.objectMapper(profile)))
                .orElseGet(DefaultConfigMapper::lenient);
        return new DefaultConfigParser(mapper);
    }
}
