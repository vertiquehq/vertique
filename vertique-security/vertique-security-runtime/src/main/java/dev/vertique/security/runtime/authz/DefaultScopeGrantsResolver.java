// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.runtime.authz;

import dev.vertique.core.scope.ScopeKey;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.authz.AuthorizationClaims;
import dev.vertique.security.authz.AuthorizationRequest;
import dev.vertique.security.authz.Authorizer;
import dev.vertique.security.authz.AuthzReasonCodes;
import dev.vertique.security.authz.ResourceRef;
import dev.vertique.security.scope.ScopeGrantMapping;
import dev.vertique.security.scope.ScopeGrants;
import dev.vertique.security.scope.ScopeGrantsRequest;
import dev.vertique.security.scope.ScopeGrantsResolver;
import io.vertx.core.Future;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class DefaultScopeGrantsResolver implements ScopeGrantsResolver {
    private static final ResourceRef SCOPES = new ResourceRef("scope", "", Map.of());
    private static final ScopeGrants DEFAULT_ONLY = ScopeGrants.of(Set.of(ScopeKey.DEFAULT.value()));
    private final Authorizer authorizer;

    private final List<ScopeGrantMapping> mappings;

    DefaultScopeGrantsResolver(Authorizer authorizer, List<ScopeGrantMapping> mappings) {
        this.mappings = mappings;
        this.authorizer = authorizer;
    }

    @Override
    public Future<ScopeGrants> resolve(ScopeGrantsRequest request) {
        var security = request.security();
        if (security.identity().actor().type() == PrincipalType.ANONYMOUS) {
            return Future.succeededFuture(ScopeGrants.none());
        }
        var check =
                new AuthorizationRequest(security, ScopeGrantsActionContributor.ACCESS_ALL.value(), SCOPES, Map.of());
        return Future.succeededFuture()
                .compose(ignored -> Objects.requireNonNull(authorizer.authorize(check), "authorizer future"))
                .compose(decision -> {
                    if (decision.permitted()) {
                        return Future.succeededFuture(ScopeGrants.all());
                    }
                    return switch (decision.reasonCode()) {
                        case AuthzReasonCodes.INTERNAL_AUTHZ_ERROR, AuthzReasonCodes.AUTHORITY_RESOLUTION_FAILED ->
                            Future.failedFuture("Scope resolution unavailable");
                        default -> Future.succeededFuture(mappedGrants(security.authorization()));
                    };
                });
    }

    private ScopeGrants mappedGrants(AuthorizationClaims claims) {
        if (mappings.isEmpty()) {
            return DEFAULT_ONLY;
        }
        Set<String> keys = new HashSet<>();
        keys.add(ScopeKey.DEFAULT.value());
        for (ScopeGrantMapping mapping : mappings) {
            String prefix = mapping.prefix().orElse("");
            for (String value : claims.valuesOf(mapping.kind())) {
                if (value.startsWith(prefix)) {
                    try {
                        keys.add(ScopeKey.requireValid(value.substring(prefix.length())));
                    } catch (IllegalArgumentException invalid) {
                        log.warn("Skipping invalid scope key from authority mapping");
                    }
                }
            }
        }
        return ScopeGrants.of(keys);
    }
}
