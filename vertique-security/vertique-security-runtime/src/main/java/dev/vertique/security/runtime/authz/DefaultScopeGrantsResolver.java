// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.runtime.authz;

import dev.vertique.core.scope.ScopeKey;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.authz.AuthorizationRequest;
import dev.vertique.security.authz.Authorizer;
import dev.vertique.security.authz.AuthzReasonCodes;
import dev.vertique.security.authz.ResourceRef;
import dev.vertique.security.scope.ScopeGrants;
import dev.vertique.security.scope.ScopeGrantsRequest;
import dev.vertique.security.scope.ScopeGrantsResolver;
import io.vertx.core.Future;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class DefaultScopeGrantsResolver implements ScopeGrantsResolver {
    private static final ResourceRef SCOPES = new ResourceRef("scope", "", Map.of());
    private static final ScopeGrants DEFAULT_ONLY = ScopeGrants.of(Set.of(ScopeKey.DEFAULT.value()));
    private final Authorizer authorizer;

    DefaultScopeGrantsResolver(Authorizer authorizer) {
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
                        default -> Future.succeededFuture(DEFAULT_ONLY);
                    };
                });
    }
}
