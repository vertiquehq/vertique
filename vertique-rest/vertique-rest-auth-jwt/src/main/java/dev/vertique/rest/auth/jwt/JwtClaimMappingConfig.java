// SPDX-FileCopyrightText: 2027 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.rest.security.SecurityClaimMapper;
import dev.vertique.security.authz.AuthorityClaim;
import dev.vertique.security.authz.AuthorityKind;
import dev.vertique.security.authz.AuthorizationClaims;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Operator-defined authority paths and a dictionary from literal display attribute names to paths. */
record JwtClaimMappingConfig(
        String roles,
        String groups,
        String scopes,
        String permissions,
        String roleSource,
        String groupSource,
        Map<String, String> attributes) {

    JwtClaimMappingConfig {
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        if (roles == null && groups == null && scopes == null && permissions == null && attributes.isEmpty()) {
            throw new ConfigurationException("jwt.claims requires at least one mapping");
        }
        validateSource("roleSource", roleSource, roles);
        validateSource("groupSource", groupSource, groups);
    }

    private static void validateSource(String key, String source, String path) {
        if (source != null && (source.isBlank() || path == null)) {
            throw new ConfigurationException(
                    "jwt.claims." + key + " requires a non-blank source and its authority path");
        }
    }

    SecurityClaimMapper mapper() {
        List<Mapping> authorities = new ArrayList<>();
        add(authorities, AuthorityKind.ROLE, "roles", roles, roleSource);
        add(authorities, AuthorityKind.GROUP, "groups", groups, groupSource);
        add(authorities, AuthorityKind.SCOPE, "scopes", scopes, "");
        add(authorities, AuthorityKind.PERMISSION, "permissions", permissions, "");
        Map<String, Path> display = new HashMap<>();
        attributes.forEach((name, path) -> display.put(name, Path.compile("attributes." + name, path)));
        return claims -> map(claims, authorities, display);
    }

    private static void add(List<Mapping> mappings, AuthorityKind kind, String key, String path, String source) {
        if (path != null) {
            mappings.add(new Mapping(kind, Path.compile(key, path), source == null ? "" : source));
        }
    }

    private static AuthorizationClaims map(
            Map<String, Object> claims, List<Mapping> mappings, Map<String, Path> display) {
        if (claims == null) {
            return AuthorizationClaims.empty();
        }
        String issuer = claims.get("iss") instanceof String text ? text : "";
        Set<AuthorityClaim> authorities = new HashSet<>();
        for (Mapping mapping : mappings) {
            for (Object value : mapping.values(claims)) {
                if (value instanceof String text && !text.isBlank()) {
                    authorities.add(new AuthorityClaim(mapping.kind(), text, issuer, "", mapping.source(), Map.of()));
                }
            }
        }
        Map<String, Object> selected = new HashMap<>();
        display.forEach((name, path) -> {
            if (path.read(claims) instanceof String text && !text.isBlank()) {
                selected.put(name, text);
            }
        });
        return new AuthorizationClaims(authorities, selected);
    }

    private record Mapping(AuthorityKind kind, Path path, String source) {
        Iterable<?> values(Map<String, Object> claims) {
            Object value = path.read(claims);
            if (kind == AuthorityKind.SCOPE && value instanceof String text) {
                return List.of(text.split(" "));
            }
            if (value instanceof JsonArray array) {
                return array;
            }
            return value instanceof List<?> list ? list : List.of();
        }
    }

    private record Path(List<String> segments) {
        static Path compile(String key, String path) {
            List<String> segments = List.of(path.split("\\.", -1));
            for (String segment : segments) {
                if (segment.isBlank() || !segment.equals(segment.strip())) {
                    throw new ConfigurationException(
                            "jwt.claims." + key + " requires a dotted path with non-blank members");
                }
            }
            return new Path(segments);
        }

        Object read(Map<String, Object> claims) {
            Object current = claims;
            for (String member : segments) {
                if (current instanceof Map<?, ?> map) {
                    current = map.get(member);
                } else if (current instanceof JsonObject json) {
                    current = json.getValue(member);
                } else {
                    return null;
                }
            }
            return current;
        }
    }
}
