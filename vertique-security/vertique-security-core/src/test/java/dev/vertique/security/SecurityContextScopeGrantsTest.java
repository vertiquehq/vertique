// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.security.authz.AuthorityClaim;
import dev.vertique.security.authz.AuthorityKind;
import dev.vertique.security.authz.AuthorizationClaims;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies the scope grant default outside a live request. */
class SecurityContextScopeGrantsTest {

    @Test
    @DisplayName("Standalone contexts cannot infer scope grants from an admin role or OAuth scope")
    void standaloneContextCannotInferGrants() {
        var identity = SecurityIdentity.user(new PrincipalRef(PrincipalType.USER, "user-1", Map.of()));
        var authentication = new AuthenticationState(
                DefaultAuthMethod.jwt(), List.of(), Optional.empty(), Optional.empty(), Map.of());
        var claims = new AuthorizationClaims(
                Set.of(
                        new AuthorityClaim(AuthorityKind.ROLE, "admin", "", "", "test", Map.of()),
                        new AuthorityClaim(AuthorityKind.SCOPE, "acme", "", "", "test", Map.of())),
                Map.of());
        var security = SecurityContexts.assemble(identity, authentication, claims, Optional.empty());

        var grants = security.scopeGrants();

        assertTrue(grants.failed());
    }
}
