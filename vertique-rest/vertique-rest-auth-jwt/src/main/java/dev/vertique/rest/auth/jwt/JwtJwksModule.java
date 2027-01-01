// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import dagger.Binds;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dev.vertique.core.VertxConfig;
import dev.vertique.core.config.ConfigParser;
import dev.vertique.core.config.JsonConfigPaths;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.ApplicationStartupStep;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.jwt.JWTAuth;
import jakarta.inject.Singleton;
import java.net.URI;
import java.util.Set;

/**
 * Supplies a verification-only JWT provider from the public key feed in {@code jwt.jwks}.
 * Install alongside {@link JwtAuthModule} in an application that runs Vertique lifecycle steps.
 * Omit this module when binding your own {@link JWTAuth}.
 */
@Module
public abstract class JwtJwksModule {
    @Binds
    abstract JWTAuth auth(ManagedJwksAuth provider);

    @Binds
    @IntoSet
    abstract ApplicationStartupStep startup(ManagedJwksAuth provider);

    @Binds
    @IntoSet
    abstract ApplicationShutdownStep shutdown(ManagedJwksAuth provider);

    @Provides
    @Singleton
    static ManagedJwksAuth provider(
            Vertx vertx, @JwtEffective JwtAuthConfig effective, @VertxConfig JsonObject root, ConfigParser parser) {
        JsonObject section = JsonConfigPaths.navigateObject(root, "jwt", "jwks");
        if (!Set.of("url", "refreshSeconds").equals(section.fieldNames())
                || !(section.getValue("url") instanceof String)
                || !String.valueOf(section.getValue("refreshSeconds")).matches("[0-9]+")) {
            throw new ConfigurationException("jwt.jwks requires url and a positive integer refreshSeconds");
        }
        Settings settings = parser.parse(section, Settings.class);
        return new ManagedJwksAuth(vertx, settings.url(), settings.refreshSeconds(), effective.validation());
    }

    record Settings(String url, int refreshSeconds) {
        Settings {
            if (refreshSeconds <= 0) {
                throw new ConfigurationException("jwt.jwks.refreshSeconds must be positive");
            }
            if (!validLocation(url)) {
                throw new ConfigurationException(
                        "jwt.jwks.url must be an HTTP(S) URL without credentials, query or fragment");
            }
        }

        private static boolean validLocation(String value) {
            try {
                URI uri = URI.create(value);
                return (value.startsWith("https://") || value.startsWith("http://"))
                        && uri.getHost() != null
                        && uri.getUserInfo() == null
                        && uri.getRawQuery() == null
                        && uri.getRawFragment() == null
                        && uri.getPort() <= 65535
                        && uri.getPort() != 0;
            } catch (IllegalArgumentException ex) {
                return false;
            }
        }
    }
}
