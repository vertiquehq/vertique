// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.security.AuthenticationState;
import dev.vertique.security.DefaultAuthMethod;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.AuthorizationClaims;
import dev.vertique.security.scope.ScopeGrants;
import dev.vertique.security.scope.ScopeGrantsRequest;
import dev.vertique.security.scope.ScopeGrantsResolver;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Verifies lazy request-local scope resolution, including failures. */
@ExtendWith(VertxExtension.class)
class AuthenticatedSecurityContextScopeGrantsTest {

    private final ContextHolder holder = mock(ContextHolder.class);
    private final List<ScopeGrantsRequest> requests = new ArrayList<>();

    @Test
    @DisplayName("Only the first grant read captures the live security context and current scope")
    void firstReadCapturesScopeAndSharesPendingAndCompletedResolution(Vertx vertx, VertxTestContext ctx) {
        onRequest(vertx, ctx, () -> {
            Promise<ScopeGrants> pending = Promise.promise();
            var security = contextWith(request -> pending.future());
            security.snapshot();
            assertTrue(requests.isEmpty());

            var selected = new ScopeKey("acme");
            when(holder.current(ScopeContext.class)).thenReturn(Optional.of(new ScopeContext(selected)));
            var first = security.scopeGrants();
            assertEquals(1, requests.size());
            assertSame(security, requests.getFirst().security());
            assertEquals(Optional.of(selected), requests.getFirst().selectedScope());

            when(holder.current(ScopeContext.class)).thenReturn(Optional.empty());
            var second = security.scopeGrants();
            assertFalse(first.isComplete());
            assertFalse(second.isComplete());
            var grants = ScopeGrants.of(Set.of("beta"));
            pending.complete(grants);

            assertEquals(grants, first.result());
            assertEquals(grants, second.result());
            assertEquals(grants, security.scopeGrants().result());
            assertEquals(1, requests.size());
        });
    }

    @Test
    @DisplayName("Two requests for the same actor resolve separately and preserve absent scope")
    void sameActorHasIndependentRequests(Vertx vertx, VertxTestContext ctx) {
        onRequest(vertx, ctx, () -> {
            ScopeGrantsResolver resolver =
                    request -> Future.succeededFuture(requests.size() == 1 ? ScopeGrants.all() : ScopeGrants.none());
            var first = contextWith(resolver);
            var second = contextWith(resolver);

            assertEquals(ScopeGrants.all(), first.scopeGrants().result());
            assertEquals(ScopeGrants.none(), second.scopeGrants().result());
            assertEquals(ScopeGrants.all(), first.scopeGrants().result());
            assertEquals(2, requests.size());
            assertSame(first, requests.getFirst().security());
            assertSame(second, requests.getLast().security());
            assertEquals(Optional.empty(), requests.getFirst().selectedScope());
            assertEquals(Optional.empty(), requests.getLast().selectedScope());
        });
    }

    @Test
    @DisplayName("A failed lookup reaches pending and later readers without retry")
    void sharesFailedResolution(Vertx vertx, VertxTestContext ctx) {
        onRequest(vertx, ctx, () -> {
            Promise<ScopeGrants> pending = Promise.promise();
            var security = contextWith(request -> pending.future());
            var first = security.scopeGrants();
            var second = security.scopeGrants();

            pending.fail(new IllegalStateException("unavailable"));

            assertTrue(first.failed());
            assertTrue(second.failed());
            assertTrue(security.scopeGrants().failed());
            assertEquals(1, requests.size());
        });
    }

    @Test
    @DisplayName("A resolver throwing synchronously produces a cached failed future")
    void resolverThrows(Vertx vertx, VertxTestContext ctx) {
        onRequest(vertx, ctx, () -> {
            var security = contextWith(request -> {
                throw new IllegalStateException("unavailable");
            });

            assertCachedFailure(security);
        });
    }

    @Test
    @DisplayName("A null resolver future produces a cached failed future")
    void nullFuture(Vertx vertx, VertxTestContext ctx) {
        onRequest(vertx, ctx, () -> {
            assertCachedFailure(contextWith(request -> null));
        });
    }

    @Test
    @DisplayName("A successful future containing null produces a cached failed future")
    void nullGrants(Vertx vertx, VertxTestContext ctx) {
        onRequest(vertx, ctx, () -> {
            assertCachedFailure(contextWith(request -> Future.succeededFuture()));
        });
    }

    @Test
    @DisplayName("Without a resolver an authenticated caller receives only default despite selecting acme")
    void missingResolver(Vertx vertx, VertxTestContext ctx) {
        onRequest(vertx, ctx, () -> {
            when(holder.current(ScopeContext.class)).thenReturn(Optional.of(new ScopeContext(new ScopeKey("acme"))));
            var security = context(Optional.empty());

            assertEquals(
                    ScopeGrants.of(Set.of("default")), security.scopeGrants().result());
        });
    }

    @Test
    @DisplayName("A manually assembled context without a live REST lookup cannot read grants")
    void detachedContextCannotReadGrants(Vertx vertx, VertxTestContext ctx) {
        onRequest(vertx, ctx, () -> {
            var live = context(Optional.empty());
            var detached = new AuthenticatedSecurityContext(
                    live.identity(), live.authentication(), live.authorization(), live.origin());

            assertTrue(detached.scopeGrants().failed());
        });
    }

    private static void onRequest(Vertx vertx, VertxTestContext ctx, Runnable assertions) {
        var request = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        request.runOnContext(ignored -> ctx.verify(() -> {
            assertions.run();
            ctx.completeNow();
        }));
    }

    private void assertCachedFailure(SecurityContext security) {
        assertTrue(security.scopeGrants().failed());
        assertTrue(security.scopeGrants().failed());
        assertEquals(1, requests.size());
    }

    private SecurityContext contextWith(ScopeGrantsResolver resolver) {
        return context(Optional.of(request -> {
            requests.add(request);
            return resolver.resolve(request);
        }));
    }

    private SecurityContext context(Optional<ScopeGrantsResolver> resolver) {
        return new AuthenticatedSecurityContext(
                SecurityIdentity.user(new PrincipalRef(PrincipalType.USER, "user-1", Map.of())),
                new AuthenticationState(
                        DefaultAuthMethod.jwt(), List.of(), Optional.empty(), Optional.empty(), Map.of()),
                new AuthorizationClaims(Set.of(), Map.of()),
                Optional.empty(),
                holder,
                resolver);
    }
}
