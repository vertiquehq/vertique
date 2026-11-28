// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.vertique.core.json.JsonProfile;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.rest.jaxrs.request.BoundRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Route-level proof of what the request pipeline stashes for a route's body profile.
 *
 * <p>With {@code system} as the process profile, a route that selects {@code system} stashes
 * nothing, because its profile is the process codec, and a route that selects {@code vertique}
 * stashes the registry's {@code vertique} profile instance under
 * {@link BoundRequest#KEY_RESOLVED_BODY_PROFILE}. No routing-context entry survives under a key
 * naming a mapper.
 */
class BodyProfileStashTest {

    /** What a handler saw on its routing context: the stashed profile and any mapper-named keys. */
    private record Observation(Object stashedProfile, boolean mapperKeyPresent) {}

    private static final Map<String, Observation> OBSERVED = new ConcurrentHashMap<>();

    private ProfiledRouteHarness harness;

    @BeforeEach
    void setUp() {
        OBSERVED.clear();
        harness = new ProfiledRouteHarness();
        harness.installProcessProfile(JsonProfileId.SYSTEM);
    }

    @AfterEach
    void tearDown() {
        harness.close();
    }

    private static void observe(String route, RoutingContext rc) {
        boolean mapperKey = rc.data().keySet().stream()
                .anyMatch(key -> key.startsWith("vertique.rest.jaxrs.") && key.endsWith("Mapper"));
        OBSERVED.put(route, new Observation(rc.get(BoundRequest.KEY_RESOLVED_BODY_PROFILE), mapperKey));
    }

    /** Route selecting {@code system}, the profile the process codec runs. */
    @Path("/on-system")
    @JsonProfile("system")
    public static class SystemRoute {

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "stashOnSystem")
        public String probe(@Context RoutingContext rc) {
            observe("system", rc);
            return "ok";
        }
    }

    /** Route selecting {@code vertique}, which is not the process profile. */
    @Path("/on-vertique")
    @JsonProfile("vertique")
    public static class VertiqueRoute {

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "stashOnVertique")
        public String probe(@Context RoutingContext rc) {
            observe("vertique", rc);
            return "ok";
        }
    }

    @Test
    @DisplayName("A route on the process profile stashes nothing, and a route on another profile stashes it")
    void stashHoldsTheProfileOfARouteThatDiffersFromTheProcessProfile() {
        // Given the process profile is system, one route selecting system and one selecting vertique
        int port = harness.deploy(b -> {}, new SystemRoute(), new VertiqueRoute());

        // When each route is dispatched
        ProfiledRouteHarness.Reply onSystem = harness.get(port, "/on-system");
        ProfiledRouteHarness.Reply onVertique = harness.get(port, "/on-vertique");

        // Then both dispatched
        assertEquals(200, onSystem.status(), onSystem.raw());
        assertEquals(200, onVertique.status(), onVertique.raw());
        // And the system route has no profile entry
        assertNull(OBSERVED.get("system").stashedProfile(), "a route on the process profile stashes nothing");
        // And the vertique route's entry is the registry's vertique profile instance
        assertSame(
                harness.registry().profile(JsonProfileId.of("vertique")),
                OBSERVED.get("vertique").stashedProfile(),
                "the stash must hold the registry's vertique profile itself");
        // And no routing-context entry is stored under a key naming a mapper
        assertFalse(OBSERVED.get("system").mapperKeyPresent(), "the system route must carry no mapper key");
        assertFalse(OBSERVED.get("vertique").mapperKeyPresent(), "the vertique route must carry no mapper key");
    }
}
