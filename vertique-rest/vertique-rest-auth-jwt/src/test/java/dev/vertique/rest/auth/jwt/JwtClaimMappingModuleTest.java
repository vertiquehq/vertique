// SPDX-FileCopyrightText: 2027 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.config.parser.DefaultConfigMapper;
import dev.vertique.config.parser.DefaultConfigParser;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.rest.security.SecurityClaimMapper;
import dev.vertique.security.authz.AuthorityClaim;
import dev.vertique.security.authz.AuthorityKind;
import dev.vertique.security.authz.AuthorizationClaims;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Exercises the configured claim mapper with both Vert.x and decoded JSON principals. */
class JwtClaimMappingModuleTest {
    private static SecurityClaimMapper mapper(String section) {
        JsonObject config = new JsonObject().put("jwt", new JsonObject().put("claims", new JsonObject(section)));
        return JwtClaimMappingModule.mapper(config, new DefaultConfigParser(DefaultConfigMapper.lenient()));
    }

    @Nested
    class Mapping {
        @Test
        @DisplayName("maps only selected paths and preserves issuer, sources and literal display keys")
        void mapsExplicitClaims() {
            SecurityClaimMapper mapper = mapper("""
                    {
                        "roles": "realm_access.roles", "roleSource": "realm",
                        "groups": "groups", "groupSource": "memberships",
                        "attributes": {"display.username": "profile.preferred_username"}
                    }
                    """);
            AuthorizationClaims result = mapper.map(Map.of(
                    "iss", "issuer",
                    "roles", List.of("admin"),
                    "realm_access",
                            new JsonObject()
                                    .put(
                                            "roles",
                                            new JsonArray()
                                                    .add("user")
                                                    .add("user")
                                                    .add(false)),
                    "groups", List.of("finance", "", "  ", 2),
                    "scope", "forbidden",
                    "permissions", List.of("all"),
                    "profile", Map.of("preferred_username", "alex", "email", "private")));
            assertEquals(
                    Set.of(
                            new AuthorityClaim(AuthorityKind.ROLE, "user", "issuer", "", "realm", Map.of()),
                            new AuthorityClaim(AuthorityKind.GROUP, "finance", "issuer", "", "memberships", Map.of())),
                    result.claims());
            assertEquals(Map.of("display.username", "alex"), result.attributes());
        }

        @Test
        @DisplayName("preserves kind and splits space-delimited scopes only")
        void mapsScopesAndPermissions() {
            SecurityClaimMapper mapper = mapper("""
                    {"roles":"nested.roles","groups":"group","permissions":"access.permissions","scopes":"scp"}
                    """);
            AuthorizationClaims result = mapper.map(Map.of(
                    "nested", Map.of("roles", List.of("agent")),
                    "group", new JsonArray().add("west"),
                    "access", Map.of("permissions", List.of("all stores")),
                    "scp", "  read   write  "));
            assertEquals(Set.of("read", "write"), result.valuesOf(AuthorityKind.SCOPE));
            assertEquals(Set.of("all stores"), result.valuesOf(AuthorityKind.PERMISSION));
            assertEquals(Set.of("agent"), result.valuesOf(AuthorityKind.ROLE));
            assertEquals(Set.of("west"), result.valuesOf(AuthorityKind.GROUP));
            assertTrue(result.claims().stream()
                    .allMatch(c -> c.issuer().isEmpty() && c.source().isEmpty()));
            assertEquals(
                    Set.of("both stores"),
                    mapper.map(Map.of("scp", List.of("both stores"))).valuesOf(AuthorityKind.SCOPE));
        }

        @Test
        @DisplayName("never widens access from malformed claims, dotted names or missing paths")
        void ignoresMalformedClaims() {
            SecurityClaimMapper mapper = mapper("""
                    {"roles":"nested.roles","groups":"group","permissions":"permissions","scopes":"scope",
                     "attributes":{"display":"name","other":"label"}}
                    """);
            assertEquals(AuthorizationClaims.empty(), mapper.map(null));
            assertEquals(AuthorizationClaims.empty(), mapper.map(Map.of()));
            assertEquals(
                    AuthorizationClaims.empty(),
                    mapper.map(Map.of(
                            "nested",
                            "admin",
                            "nested.roles",
                            List.of("admin"),
                            "group",
                            "admin staff",
                            "permissions",
                            "write",
                            "scope",
                            42,
                            "name",
                            " ",
                            "label",
                            List.of("name"))));
            assertEquals(AuthorizationClaims.empty(), mapper.map(Map.of("nested", Map.of("roles", "admin staff"))));
        }

        @Test
        @DisplayName("an attribute-only configuration does not import any authority")
        void attributesOnly() {
            SecurityClaimMapper mapper = mapper("""
                    {"attributes":{"display.username":"preferred_username"}}
                    """);
            assertEquals(
                    new AuthorizationClaims(Set.of(), Map.of("display.username", "alex")),
                    mapper.map(Map.of("preferred_username", "alex", "roles", List.of("admin"))));
        }
    }

    @Nested
    class Configuration {
        @ParameterizedTest
        @DisplayName("invalid configuration fails at binding with a stable path")
        @ValueSource(
                strings = {
                    "{}",
                    "{\"unknown\":\"roles\"}",
                    "{\"roles\":\"a..b\"}",
                    "{\"roles\":\".a\"}",
                    "{\"groups\":\"a.\"}",
                    "{\"permissions\":\" \"}",
                    "{\"scopes\":\"a. b\"}",
                    "{\"roles\":12}",
                    "{\"roles\":null}",
                    "{\"roleSource\":\"realm\"}",
                    "{\"groupSource\":\"team\",\"roles\":\"roles\"}",
                    "{\"roles\":\"r\",\"roleSource\":\" \"}",
                    "{\"attributes\":{\"\":\"name\"}}",
                    "{\"attributes\":{\"display\":\".name\"}}",
                    "{\"attributes\":{\"display\":1}}",
                    "{\"attributes\":[]}"
                })
        void rejectsInvalidConfig(String section) {
            ConfigurationException failure = assertThrows(ConfigurationException.class, () -> mapper(section));
            assertTrue(failure.getMessage().contains("jwt.claims"), failure::getMessage);
        }
    }
}
