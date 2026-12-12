// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.runtime.authz;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.security.AuthenticationState;
import dev.vertique.security.DefaultAuthMethod;
import dev.vertique.security.DelegationContext;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityContexts;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.ActionContributor;
import dev.vertique.security.authz.ActionRef;
import dev.vertique.security.authz.ActionRegistry;
import dev.vertique.security.authz.AuthorityClaim;
import dev.vertique.security.authz.AuthorityKind;
import dev.vertique.security.authz.AuthorizationClaims;
import dev.vertique.security.authz.AuthorizationDecision;
import dev.vertique.security.authz.AuthorizationRequest;
import dev.vertique.security.authz.Authorizer;
import dev.vertique.security.authz.AuthzReasonCodes;
import dev.vertique.security.authz.ResourceRef;
import dev.vertique.security.scope.EffectiveScopeGrants;
import dev.vertique.security.scope.ScopeGrantMapping;
import dev.vertique.security.scope.ScopeGrantMappings;
import dev.vertique.security.scope.ScopeGrants;
import dev.vertique.security.scope.ScopeGrantsRequest;
import dev.vertique.security.scope.ScopeGrantsResolver;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Exercises the qualified resolver in standard and application-supplied authorization graphs. */
@ExtendWith(VertxExtension.class)
class ScopeGrantsModuleTest {

    @Test
    @DisplayName("Anonymous callers receive no grants and skip the authorizer")
    void anonymousSkipsAuthorizer() throws Exception {
        var engine = new RecordingAuthorizer(() -> Future.succeededFuture(AuthorizationDecision.permit("allowed")));
        var graph = DaggerScopeGrantsModuleTest_CustomGraph.factory().create(engine);
        var anonymous = SecurityContexts.unauthenticated(SecurityIdentity.anonymous());

        var grants = resolve(graph, new ScopeGrantsRequest(anonymous, Optional.empty()));

        assertEquals(new ScopeGrants.Only(Set.of()), grants);
        assertTrue(engine.calls.isEmpty());
    }

    @Test
    @DisplayName("The standard graph grants only default on denial, with or without a selected scope")
    void selectionIsNotAGrant(Vertx vertx) throws Exception {
        var graph = DaggerScopeGrantsModuleTest_StandardGraph.factory().create(vertx);
        var user = user();
        var expected = new ScopeGrants.Only(Set.of("default"));

        assertEquals(expected, resolve(graph, new ScopeGrantsRequest(user, Optional.of(new ScopeKey("acme")))));
        assertEquals(expected, resolve(graph, new ScopeGrantsRequest(user, Optional.empty())));
    }

    @Test
    @DisplayName("The supplied authorizer decides the registered action on the original live context")
    void accessAllUsesFinalPermit() throws Exception {
        Promise<AuthorizationDecision> decision = Promise.promise();
        var engine = new RecordingAuthorizer(decision::future);
        var graph = DaggerScopeGrantsModuleTest_CustomGraph.factory().create(engine);
        var user = user();
        assertTrue(graph.registry().contains(ActionRef.of("security", "scope", "accessall")));

        var result = graph.resolver().resolve(new ScopeGrantsRequest(user, Optional.empty()));
        assertEquals(1, engine.calls.size());
        var call = engine.calls.getFirst();
        assertSame(user, call.securityContext());
        assertEquals("security.scope.accessall", call.action());
        assertEquals(new ResourceRef("scope", "", Map.of()), call.resource());
        assertEquals(Map.of(), call.context());
        assertFalse(result.isComplete(), "Resolution must wait for the final decision");

        decision.complete(AuthorizationDecision.permit(AuthzReasonCodes.PERMITTED));
        assertInstanceOf(ScopeGrants.All.class, await(result));
        assertEquals(1, engine.calls.size());
    }

    @Test
    @DisplayName("An application resolver receives the live request and completely replaces the default")
    void replacementWins() throws Exception {
        var engine = new RecordingAuthorizer(() -> Future.succeededFuture(AuthorizationDecision.permit("allowed")));
        var requests = new ArrayList<ScopeGrantsRequest>();
        ScopeGrantsResolver replacement = request -> {
            requests.add(request);
            return Future.succeededFuture(ScopeGrants.of(Set.of("beta")));
        };
        var graph = DaggerScopeGrantsModuleTest_ReplacementGraph.factory().create(engine, replacement);
        var user = user();
        var selected = Optional.of(new ScopeKey("acme"));

        var grants = resolve(graph, new ScopeGrantsRequest(user, selected));

        assertEquals(new ScopeGrants.Only(Set.of("beta")), grants);
        assertEquals(1, requests.size());
        assertSame(user, requests.getFirst().security());
        assertEquals(selected, requests.getFirst().selectedScope());
        assertTrue(engine.calls.isEmpty());
    }

    @Test
    @DisplayName("Engine failures and missing decisions fail resolution instead of granting default")
    void failedDecisions() {
        assertFailed(() -> Future.succeededFuture(AuthorizationDecision.deny(AuthzReasonCodes.INTERNAL_AUTHZ_ERROR)));
        assertFailed(
                () -> Future.succeededFuture(AuthorizationDecision.deny(AuthzReasonCodes.AUTHORITY_RESOLUTION_FAILED)));
        assertFailed(() -> {
            throw new IllegalStateException("unavailable");
        });
        assertFailed(() -> null);
        assertFailed(() -> Future.failedFuture("unavailable"));
        assertFailed(Future::succeededFuture);
    }

    @Test
    @DisplayName("A delegated denial maps only the service actor's live authorities without config")
    void actorMappingsWhenDelegated() throws Exception {
        var actor = new PrincipalRef(PrincipalType.SERVICE, "worker", Map.of());
        var subject = new PrincipalRef(PrincipalType.USER, "alice", Map.of("groups", List.of("scope:beta")));
        var delegation = new DelegationContext("on-behalf-of", "grant", Optional.empty(), Map.of());
        var identity = new SecurityIdentity(actor, Optional.of(subject), Optional.of(delegation), Optional.empty());
        var claim = new AuthorityClaim(AuthorityKind.GROUP, "scope:acme", "", "", "test", Map.of());
        var context = SecurityContexts.assemble(
                identity, user().authentication(), new AuthorizationClaims(Set.of(claim), Map.of()), Optional.empty());
        var engine = new RecordingAuthorizer(
                () -> Future.succeededFuture(AuthorizationDecision.deny(AuthzReasonCodes.ACTION_NOT_ALLOWED)));
        var source = new ArrayList<>(List.of(new ScopeGrantMapping(AuthorityKind.GROUP, Optional.of("scope:"))));
        var mappings = new ScopeGrantMappings(source);
        source.clear();
        var graph = DaggerScopeGrantsModuleTest_MappedGraph.factory().create(engine, mappings);

        var grants = resolve(graph, new ScopeGrantsRequest(context, Optional.of(new ScopeKey("beta"))));

        assertEquals(new ScopeGrants.Only(Set.of("default", "acme")), grants);
        assertEquals(1, engine.calls.size());
        assertSame(context, engine.calls.getFirst().securityContext());
        assertThrows(
                UnsupportedOperationException.class, () -> mappings.mappings().clear());
    }

    private static void assertFailed(Supplier<Future<AuthorizationDecision>> decision) {
        var engine = new RecordingAuthorizer(decision);
        var graph = DaggerScopeGrantsModuleTest_CustomGraph.factory().create(engine);
        var result = graph.resolver().resolve(new ScopeGrantsRequest(user(), Optional.empty()));

        assertThrows(ExecutionException.class, () -> await(result));
        assertEquals(1, engine.calls.size());
    }

    private static ScopeGrants resolve(Graph graph, ScopeGrantsRequest request) throws Exception {
        return await(graph.resolver().resolve(request));
    }

    private static ScopeGrants await(Future<ScopeGrants> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static SecurityContext user() {
        return SecurityContexts.assemble(
                SecurityIdentity.user(new PrincipalRef(PrincipalType.USER, "alice", Map.of())),
                new AuthenticationState(
                        DefaultAuthMethod.jwt(), List.of(), Optional.empty(), Optional.empty(), Map.of()),
                AuthorizationClaims.empty(),
                Optional.empty());
    }

    private static final class RecordingAuthorizer implements Authorizer {
        final List<AuthorizationRequest> calls = new ArrayList<>();
        private final Supplier<Future<AuthorizationDecision>> decision;

        RecordingAuthorizer(Supplier<Future<AuthorizationDecision>> decision) {
            this.decision = decision;
        }

        @Override
        public Future<AuthorizationDecision> authorize(AuthorizationRequest request) {
            calls.add(request);
            return decision.get();
        }

        @Override
        public Future<AuthorizationDecision> authorize(SecurityContext ctx, ActionRef action, ResourceRef resource) {
            throw new AssertionError("Expected the request overload");
        }
    }

    @Singleton
    @Component(modules = ScopeGrantsModule.class)
    interface MappedGraph extends Graph {
        @Component.Factory
        interface Factory {
            MappedGraph create(@BindsInstance Authorizer authorizer, @BindsInstance ScopeGrantMappings mappings);
        }
    }

    interface Graph {
        @EffectiveScopeGrants
        ScopeGrantsResolver resolver();
    }

    @Singleton
    @Component(modules = SecurityAuthzModule.class)
    interface StandardGraph extends Graph {
        @Component.Factory
        interface Factory {
            StandardGraph create(@BindsInstance Vertx vertx);
        }
    }

    @Module
    interface ApplicationRegistry {
        @Provides
        static ActionRegistry registry(Set<ActionContributor> contributors) {
            return new DefaultActionRegistry(contributors);
        }
    }

    @Singleton
    @Component(modules = {ScopeGrantsModule.class, ApplicationRegistry.class})
    interface CustomGraph extends Graph {
        ActionRegistry registry();

        @Component.Factory
        interface Factory {
            CustomGraph create(@BindsInstance Authorizer authorizer);
        }
    }

    @Singleton
    @Component(modules = {ScopeGrantsModule.class, ApplicationRegistry.class})
    interface ReplacementGraph extends Graph {
        @Component.Factory
        interface Factory {
            ReplacementGraph create(
                    @BindsInstance Authorizer authorizer, @BindsInstance ScopeGrantsResolver replacement);
        }
    }
}
