// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.config.parser.DefaultConfigMapper;
import dev.vertique.security.authz.Effect;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies defaults, deep copies and JSON compatibility of authorization configuration records.
 */
@DisplayName("Authorization configuration records")
class AuthorizationConfigTest {

    @Test
    @DisplayName("a statement without effect defaults to ALLOW")
    void omittedEffect_defaultsToAllow() throws Exception {
        String json = """
                { "policies": [ { "name": "p", "statements": [ { "actions": [ "cms.content.read" ] } ] } ] }
                """;

        AuthorizationConfig config = DefaultConfigMapper.lenient().readValue(json, AuthorizationConfig.class);

        PolicyStatementConfig statement = config.policies().get(0).statements().get(0);
        assertEquals(Effect.ALLOW, statement.effect());
        assertEquals(List.of("cms.content.read"), statement.actions());
    }

    @Test
    @DisplayName("an absent authorization section yields the defaults")
    void absentSection_yieldsDefaults() throws Exception {
        AuthorizationConfig fromEmptyObject = DefaultConfigMapper.lenient().readValue("{}", AuthorizationConfig.class);

        assertEquals(AuthorizationConfig.defaults(), fromEmptyObject);
        assertEquals(AuthorizationConfig.defaults(), AuthorizationConfig.fromJson(null, null));
        assertEquals(Map.of(), AuthorizationConfig.defaults().rolePolicies());
        assertEquals(List.of(), AuthorizationConfig.defaults().policies());
    }

    @Test
    @DisplayName("role mappings are deep-copied at construction")
    void rolePolicies_deepCopied() {
        List<String> adminPolicies = new ArrayList<>(List.of("admin-policy"));
        Map<String, List<String>> rolePolicies = new HashMap<>();
        rolePolicies.put("admin", adminPolicies);

        AuthorizationConfig config = new AuthorizationConfig(rolePolicies, List.of());
        adminPolicies.add("smuggled");
        rolePolicies.put("viewer", List.of("viewer-policy"));

        assertEquals(Map.of("admin", List.of("admin-policy")), config.rolePolicies());
    }

    @Test
    @DisplayName("Mapping modes survive JSON and defensive copies while legacy defaults remain unchanged")
    void mappingRoundTrip() throws Exception {
        var mapper = DefaultConfigMapper.lenient();
        var group = new ScopeGrantMappingConfig("GROUP", "scope:", false);
        var entitlement = new ScopeGrantMappingConfig("ENTITLEMENT", null, true);
        var entries = new ArrayList<>(List.of(group, entitlement));
        var mappings = new ScopeGrantsConfig(entries);
        var config = new AuthorizationConfig(Map.of("reader", List.of("view")), List.of(), mappings);
        entries.clear();

        var restored = mapper.readValue(mapper.writeValueAsString(config), AuthorizationConfig.class);
        assertEquals(config, restored);
        assertEquals(List.of(group, entitlement), restored.scopeGrants().mappings());
        assertThrows(
                UnsupportedOperationException.class, () -> mappings.mappings().clear());
        assertEquals(config, new AuthorizationConfig(config.rolePolicies(), config.policies(), config.scopeGrants()));

        var legacy = new AuthorizationConfig(config.rolePolicies(), config.policies());
        assertEquals(legacy, AuthorizationConfig.fromJson(config.rolePolicies(), config.policies()));
        assertThrows(NullPointerException.class, () -> new AuthorizationConfig(null, List.of()));
        assertThrows(NullPointerException.class, () -> new AuthorizationConfig(Map.of(), null));
        String explicitNulls = """
                {"rolePolicies":null,"policies":null,"scopeGrants":null}
                """;
        assertEquals(AuthorizationConfig.defaults(), mapper.readValue(explicitNulls, AuthorizationConfig.class));
        for (String json : List.of("{}", "{\"mappings\":null}")) {
            assertEquals(
                    List.of(), mapper.readValue(json, ScopeGrantsConfig.class).mappings());
        }
    }
}
