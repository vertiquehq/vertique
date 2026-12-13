// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.security;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
import dev.vertique.security.AuthenticationState;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.AuthorizationClaims;
import dev.vertique.security.origin.RequestOrigin;
import dev.vertique.security.scope.ScopeGrants;
import dev.vertique.security.scope.ScopeGrantsRequest;
import dev.vertique.security.scope.ScopeGrantsResolver;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Request-local {@link SecurityContext} implementation created by
 * {@link IdentityResolutionMiddleware} after resolving identity from accumulated
 * {@link dev.vertique.security.AuthenticationEvidence}.
 *
 * <p>Holds the four typed pillars of the security model:
 * <ul>
 *   <li>{@link #identity()} — who is authenticated (actor, subject, delegation, client)</li>
 *   <li>{@link #authentication()} — how identity was established (method, evidence)</li>
 *   <li>{@link #authorization()} — what is granted (typed authority claims)</li>
 *   <li>{@link #origin()} — where the request came from (network envelope; captured by
 *       {@link OriginCaptureMiddleware} before any auth handler runs)</li>
 * </ul>
 *
 * <p>Package-private — not part of the security module's public API. Applications should use
 * the {@link SecurityContext} interface.
 *
 * @param identity       the authenticated identity aggregate; must not be {@code null}
 * @param authentication the authentication state; must not be {@code null}
 * @param authorization  the authorization claims; must not be {@code null}
 * @param origin         the optional pre-auth network origin; must not be {@code null} as
 *                       an {@code Optional}
 * @param lookup optional live request lookup, excluded from identity snapshots
 */
record AuthenticatedSecurityContext(
        SecurityIdentity identity,
        AuthenticationState authentication,
        AuthorizationClaims authorization,
        Optional<RequestOrigin> origin,
        Optional<Lookup> lookup)
        implements SecurityContext {

    private static final ScopeGrants DEFAULT_ONLY = ScopeGrants.of(Set.of(ScopeKey.DEFAULT.value()));

    AuthenticatedSecurityContext(
            SecurityIdentity identity,
            AuthenticationState authentication,
            AuthorizationClaims authorization,
            Optional<RequestOrigin> origin) {
        this(identity, authentication, authorization, origin, Optional.empty());
    }

    AuthenticatedSecurityContext(
            SecurityIdentity identity,
            AuthenticationState authentication,
            AuthorizationClaims authorization,
            Optional<RequestOrigin> origin,
            ContextHolder holder,
            Optional<ScopeGrantsResolver> resolver) {
        this(identity, authentication, authorization, origin, Optional.of(new Lookup(holder, resolver)));
    }

    /**
     * Validates the request facts and optional lookup.
     */
    AuthenticatedSecurityContext {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(authentication, "authentication");
        Objects.requireNonNull(authorization, "authorization");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(lookup, "lookup");
    }

    @Override
    public Future<ScopeGrants> scopeGrants() {
        return lookup.isPresent() ? lookup.get().resolve(this) : SecurityContext.super.scopeGrants();
    }

    void registerGrantCleanup(RequestContextLifecycle.Handle lifecycle) {
        lookup.ifPresent(active -> lifecycle.onCloseRun(active::close));
    }

    private static final class Lookup {
        // Generic snapshots and service dispatch can carry this identity to another execution.
        private Context owner = Vertx.currentContext();
        private final ContextHolder holder;
        private final Optional<ScopeGrantsResolver> resolver;
        private Future<ScopeGrants> result;

        Lookup(ContextHolder holder, Optional<ScopeGrantsResolver> resolver) {
            this.holder = holder;
            this.resolver = resolver;
        }

        synchronized void close() {
            owner = null;
            result = null;
        }

        synchronized Future<ScopeGrants> resolve(SecurityContext caller) {
            if (owner == null || owner != Vertx.currentContext()) {
                return Future.failedFuture(new IllegalStateException("Scope resolution unavailable"));
            }
            if (result == null) {
                result = resolveOnce(caller);
            }
            return result;
        }

        private Future<ScopeGrants> resolveOnce(SecurityContext caller) {
            if (resolver.isEmpty()) {
                return Future.succeededFuture(
                        caller.identity().actor().type() == PrincipalType.ANONYMOUS
                                ? ScopeGrants.none()
                                : DEFAULT_ONLY);
            }
            try {
                var scope = holder.current(ScopeContext.class).map(ScopeContext::scopeKey);
                return resolver.get()
                        .resolve(new ScopeGrantsRequest(caller, scope))
                        .map(grants -> Objects.requireNonNull(grants));
            } catch (Throwable failure) {
                return Future.failedFuture(failure);
            }
        }
    }
}
