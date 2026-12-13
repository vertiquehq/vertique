// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.vertique.context.ContextValues;
import dev.vertique.context.DefaultContextHolder;
import dev.vertique.core.context.DispatchBoundary;
import dev.vertique.core.context.ServiceDispatchDecodeContext;
import dev.vertique.core.context.ServiceDispatchEncodeContext;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
import dev.vertique.rest.security.dispatch.SecurityContextServiceDispatchDecoder;
import dev.vertique.rest.security.dispatch.SecurityContextServiceDispatchEncoder;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.InvocationOrigin;
import dev.vertique.security.runtime.events.SecurityEventEmitter;
import dev.vertique.security.scope.ScopeGrants;
import dev.vertique.security.scope.ScopeGrantsRequest;
import dev.vertique.security.scope.ScopeGrantsResolver;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.internal.ContextInternal;
import io.vertx.ext.web.RoutingContext;
import io.vertx.junit5.VertxExtension;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Checks that carrying a REST caller to another execution never carries its live grant lookup. */
@ExtendWith(VertxExtension.class)
class ScopeGrantsLifecycleTest {

    private final HolderBackedSecurityRuntime runtime =
            new HolderBackedSecurityRuntime(mock(JaxRsSecurityContextFactory.class));
    private final SecurityIdentity identity =
            SecurityIdentity.user(new PrincipalRef(PrincipalType.USER, "alice", Map.of()));
    private final List<ScopeGrantsRequest> requests = new ArrayList<>();
    private final Promise<ScopeGrants> pending = Promise.promise();
    private ContextInternal owner;
    private ContextInternal other;

    @BeforeEach
    void contexts(Vertx vertx) {
        var root = (ContextInternal) vertx.getOrCreateContext();
        owner = root.duplicate();
        other = root.duplicate();
    }

    enum Transfer {
        SNAPSHOT,
        SERVICE
    }

    @ParameterizedTest
    @EnumSource(Transfer.class)
    @DisplayName("An identity transfer cannot start, join or reuse the request's grant lookup")
    void transferredCallerCannotReadGrants(Transfer transfer) throws Exception {
        var lifecycle = on(owner, this::openRequest);
        try {
            var caller = on(owner, runtime::current);
            var snapshot = on(owner, ContextValues::snapshot);
            var encoded = on(owner, () -> new SecurityContextServiceDispatchEncoder()
                    .encode(caller, new ServiceDispatchEncodeContext("service-dispatch")));
            Supplier<Future<ScopeGrants>> transferredRead = () -> {
                try (var binding =
                        switch (transfer) {
                            case SNAPSHOT -> ContextValues.bindSnapshot(snapshot);
                            case SERVICE ->
                                runtime.bindCurrent(new SecurityContextServiceDispatchDecoder()
                                        .decode(encoded, new ServiceDispatchDecodeContext("service-dispatch"))
                                        .value()
                                        .orElseThrow());
                        }) {
                    assertSame(caller, runtime.current());
                    assertEquals(identity, runtime.current().identity());
                    return runtime.current().scopeGrants();
                }
            };

            assertTrue(on(other, transferredRead).failed());
            assertTrue(requests.isEmpty());

            var selected = new ScopeKey("acme");
            var first = on(owner, () -> {
                try (var scope = ContextValues.bind(ScopeContext.class, new ScopeContext(selected))) {
                    return caller.scopeGrants();
                }
            });
            assertFalse(first.isComplete());
            assertTrue(on(other, transferredRead).failed());
            pending.complete(ScopeGrants.all());
            assertEquals(ScopeGrants.all(), first.result());
            assertTrue(on(other, transferredRead).failed());
            assertEquals(ScopeGrants.all(), on(owner, caller::scopeGrants).result());
            assertEquals(1, requests.size());
            assertSame(caller, requests.getFirst().security());
            assertEquals(Optional.of(selected), requests.getFirst().selectedScope());
        } finally {
            on(owner, () -> {
                lifecycle.completeNow();
                return null;
            });
        }
    }

    @Test
    @DisplayName("Default grants stay on the live REST request even when its identity is transferred")
    void defaultGrantsAreRequestLocal() throws Exception {
        var lifecycle = on(
                owner,
                () -> openRequest(
                        mock(RoutingContext.class),
                        Future.succeededFuture(Optional.of(identity)),
                        Optional.empty(),
                        IdentityResolutionMiddleware.REST_ORIGIN));
        var caller = on(owner, runtime::current);
        var snapshot = on(owner, ContextValues::snapshot);
        try {
            assertEquals(identity, caller.identity());
            Supplier<Future<ScopeGrants>> restoredRead = () -> {
                try (var binding = ContextValues.bindSnapshot(snapshot)) {
                    assertSame(caller, runtime.current());
                    return runtime.current().scopeGrants();
                }
            };
            assertTrue(on(other, restoredRead).failed());
            assertEquals(
                    ScopeGrants.of(Set.of("default")),
                    on(owner, caller::scopeGrants).result());
            assertTrue(on(other, restoredRead).failed());
        } finally {
            on(owner, () -> {
                lifecycle.completeNow();
                return null;
            });
        }
        assertTrue(on(owner, caller::scopeGrants).failed());
    }

    @Test
    @DisplayName("An exhausted REST identity chain receives no grants without a resolver")
    void anonymousCallerHasNoDefaultGrant() throws Exception {
        on(owner, () -> {
            var lifecycle = openRequest(
                    mock(RoutingContext.class),
                    Future.succeededFuture(Optional.empty()),
                    Optional.empty(),
                    IdentityResolutionMiddleware.REST_ORIGIN);
            try {
                assertEquals(SecurityIdentity.anonymous(), runtime.current().identity());
                assertEquals(ScopeGrants.none(), runtime.current().scopeGrants().result());
            } finally {
                lifecycle.completeNow();
            }
            return null;
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Non-REST callers cannot read grants with or without a resolver")
    void nonRestCallerCannotReadGrants(boolean configured) throws Exception {
        on(owner, () -> {
            var lifecycle = openRequest(
                    mock(RoutingContext.class),
                    Future.succeededFuture(Optional.of(identity)),
                    configured ? Optional.of(this::resolve) : Optional.empty(),
                    InvocationOrigin.of(DispatchBoundary.MCP));
            try {
                assertEquals(identity, runtime.current().identity());
                assertTrue(runtime.current().scopeGrants().failed());
                assertTrue(requests.isEmpty());
            } finally {
                lifecycle.completeNow();
            }
            return null;
        });
    }

    @Test
    @DisplayName("A retained caller cannot initiate a lookup outside Vert.x")
    void outsideVertxCannotReadGrants() throws Exception {
        var lifecycle = on(owner, this::openRequest);
        try {
            var caller = on(owner, runtime::current);
            assertNull(Vertx.currentContext());
            assertTrue(caller.scopeGrants().failed());
            assertTrue(requests.isEmpty());
        } finally {
            on(owner, () -> {
                lifecycle.completeNow();
                return null;
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Closing the request revokes first and cached reads even when the owner restores its snapshot")
    void closedRequestCannotReadGrants(boolean cached) throws Exception {
        on(owner, () -> {
            var lifecycle = openRequest();
            var caller = runtime.current();
            var snapshot = ContextValues.snapshot();
            try {
                if (cached) {
                    pending.complete(ScopeGrants.all());
                    assertEquals(ScopeGrants.all(), caller.scopeGrants().result());
                }
            } finally {
                lifecycle.completeNow();
            }
            assertNull(runtime.current());
            try (var binding = ContextValues.bindSnapshot(snapshot)) {
                assertSame(caller, runtime.current());
                assertTrue(caller.scopeGrants().failed());
                assertEquals(cached ? 1 : 0, requests.size());
            }
            return null;
        });
    }

    @Test
    @DisplayName("Identity resolution finishing after request close cannot bind a caller or advance the route")
    void lateIdentityCannotBindCaller() throws Exception {
        var routing = mock(RoutingContext.class);
        Promise<Optional<SecurityIdentity>> delayed = Promise.promise();
        on(owner, () -> {
            var lifecycle = openRequest(routing, delayed.future());
            assertNull(runtime.current());
            lifecycle.completeNow();
            delayed.complete(Optional.of(identity));
            return null;
        });

        assertNull(on(owner, runtime::current));
        assertTrue(requests.isEmpty());
        verify(routing).next(); // Only RequestContextLifecycle advanced the route.
    }

    private RequestContextLifecycle.Handle openRequest() {
        var lifecycle = openRequest(mock(RoutingContext.class), Future.succeededFuture(Optional.of(identity)));
        assertEquals(identity, runtime.current().identity());
        return lifecycle;
    }

    private RequestContextLifecycle.Handle openRequest(
            RoutingContext routing, Future<Optional<SecurityIdentity>> resolution) {
        return openRequest(routing, resolution, Optional.of(this::resolve), IdentityResolutionMiddleware.REST_ORIGIN);
    }

    private Future<ScopeGrants> resolve(ScopeGrantsRequest request) {
        requests.add(request);
        return pending.future();
    }

    private RequestContextLifecycle.Handle openRequest(
            RoutingContext routing,
            Future<Optional<SecurityIdentity>> resolution,
            Optional<ScopeGrantsResolver> resolver,
            InvocationOrigin origin) {
        Map<String, Object> data = new HashMap<>();
        when(routing.request()).thenReturn(mock(HttpServerRequest.class));
        when(routing.get(anyString())).thenAnswer(call -> data.get(call.getArgument(0)));
        when(routing.put(anyString(), any())).thenAnswer(call -> {
            data.put(call.getArgument(0), call.getArgument(1));
            return routing;
        });
        new RequestContextLifecycle().handle(routing);
        var lifecycle = RequestContextLifecycle.fromRoutingContext(routing);
        var middleware = new IdentityResolutionMiddleware(
                Set.of(ctx -> resolution),
                Optional.empty(),
                new SecurityEventEmitter(Set.of()),
                runtime,
                new DefaultContextHolder(),
                Optional.empty(),
                Optional.empty(),
                resolver);
        if (IdentityResolutionMiddleware.REST_ORIGIN.equals(origin)) {
            middleware.handle(routing);
        } else {
            middleware.handlerFor(origin).handle(routing);
        }
        return lifecycle;
    }

    // Only the JUnit thread waits. Both duplicates share one event loop.
    private static <T> T on(ContextInternal context, Supplier<T> action) throws Exception {
        var task = new FutureTask<T>(action::get);
        context.runOnContext(ignored -> task.run());
        return task.get(5, TimeUnit.SECONDS);
    }
}
