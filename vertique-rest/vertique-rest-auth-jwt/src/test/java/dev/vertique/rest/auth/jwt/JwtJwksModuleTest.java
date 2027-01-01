// SPDX-FileCopyrightText: 2027 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.config.parser.DefaultConfigMapper;
import dev.vertique.config.parser.DefaultConfigParser;
import dev.vertique.core.exception.ConfigurationException;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Checks the managed verifier's real configuration binding without starting the network client. */
@ExtendWith(VertxExtension.class)
class JwtJwksModuleTest {
    private static ManagedJwksAuth provider(Vertx vertx, JsonObject root) {
        return JwtJwksModule.provider(
                vertx, JwtAuthConfig.defaults(), root, new DefaultConfigParser(DefaultConfigMapper.lenient()));
    }

    private static JsonObject root(JsonObject section) {
        return new JsonObject().put("jwt", new JsonObject().put("jwks", section));
    }

    private static JsonObject section() {
        return new JsonObject().put("url", "https://issuer.example/keys").put("refreshSeconds", 300);
    }

    @Test
    @DisplayName("HTTP and HTTPS feeds accept positive integer intervals and numeric configuration strings")
    void acceptsValidFeeds(Vertx vertx) {
        for (JsonObject config :
                List.of(section(), section().put("url", "http://127.0.0.1/keys").put("refreshSeconds", "60"))) {
            ManagedJwksAuth auth = provider(vertx, root(config));
            assertNotNull(auth);
            auth.close();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"jwt\":{}}",
                "{\"jwt\":{\"jwks\":false}}",
                "{\"jwt\":{\"jwks\":{\"refreshSeconds\":1}}}",
                "{\"jwt\":{\"jwks\":{\"url\":\"https://issuer.example/keys\"}}}"
            })
    @DisplayName("A missing or malformed JWKS section or required setting fails configuration")
    void rejectsIncompleteConfiguration(String json, Vertx vertx) {
        assertThrows(ConfigurationException.class, () -> provider(vertx, new JsonObject(json)));
    }

    @Test
    @DisplayName("A misspelled setting fails even with a lenient configuration parser")
    void rejectsUnknownSetting(Vertx vertx) {
        JsonObject config = root(section().put("refreshSecond", 10));
        assertThrows(ConfigurationException.class, () -> provider(vertx, config));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "file:///tmp/keys",
                "classpath:keys",
                "https:/keys",
                "https://bad host/keys",
                "https://user:password@issuer.example/keys",
                "https://issuer.example/keys#fragment",
                "https://issuer.example/keys?query=value"
            })
    @DisplayName("Only absolute HTTP(S) URLs without credentials, fragments and queries are accepted")
    void rejectsInvalidUrl(String url, Vertx vertx) {
        JsonObject config = root(section().put("url", url));
        assertThrows(ConfigurationException.class, () -> provider(vertx, config));
    }

    @Test
    @DisplayName("The refresh interval must fit in a positive integer number of seconds")
    void rejectsInvalidIntervals(Vertx vertx) {
        for (Object value : List.of(0, -1, 1.5, 2147483648L, "0", "1.5", "later", true)) {
            JsonObject config = root(section().put("refreshSeconds", value));
            assertThrows(ConfigurationException.class, () -> provider(vertx, config), "refreshSeconds = " + value);
        }
    }
}
