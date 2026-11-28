// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.vertique.core.json.JsonProfile;
import dev.vertique.core.json.JsonProfileId;
import io.swagger.v3.oas.annotations.Operation;
import io.vertx.core.json.JsonObject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Route-level proof that a resource method declaring an {@code Object} body receives the profile's
 * {@link JsonObject} for an object body, and {@code null} for an array body.
 */
class ObjectBodyParameterTest {

    private static String describe(Object body) {
        if (body == null) {
            return "null";
        }
        String shape = body instanceof JsonObject
                ? "JsonObject"
                : body instanceof Map ? "Map" : body.getClass().getName();
        String a = body instanceof JsonObject json ? json.getJsonArray("a").encode() : "?";
        return shape + "|" + a;
    }

    /** Route on {@code vertique}, which is not the process profile, so the route stashes it. */
    @Path("/on-vertique")
    @JsonProfile("vertique")
    public static class VertiqueRoute {

        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "objectOnVertique")
        public String post(Object body) {
            return describe(body);
        }
    }

    /** Route on {@code system}, the process profile, so the route stashes nothing. */
    @Path("/on-system")
    @JsonProfile("system")
    public static class SystemRoute {

        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "objectOnSystem")
        public String post(Object body) {
            return describe(body);
        }
    }

    private ProfiledRouteHarness harness;

    @BeforeEach
    void setUp() {
        harness = new ProfiledRouteHarness();
        harness.installProcessProfile(JsonProfileId.SYSTEM);
    }

    @AfterEach
    void tearDown() {
        harness.close();
    }

    @Test
    @DisplayName("An Object body parameter receives a JsonObject for an object body and null for an array")
    void objectBodyReceivesAJsonObject() {
        // Given system as the process profile, one route on vertique and one on system
        int port = harness.deploy(b -> {}, new VertiqueRoute(), new SystemRoute());

        // When the object body {"a":[1,2]} is posted to each route
        ProfiledRouteHarness.Reply stashed = harness.post(port, "/on-vertique", "application/json", "{\"a\":[1,2]}");
        ProfiledRouteHarness.Reply unstashed = harness.post(port, "/on-system", "application/json", "{\"a\":[1,2]}");

        // Then each method receives a JsonObject, not a Map, whose a value holds 1 and 2
        assertAll(
                () -> assertEquals("200|JsonObject|[1,2]", stashed.status() + "|" + stashed.raw(), "route on vertique"),
                () -> assertEquals(
                        "200|JsonObject|[1,2]", unstashed.status() + "|" + unstashed.raw(), "route on system"));

        // When the array body [1,2] is posted to each route
        ProfiledRouteHarness.Reply stashedArray = harness.post(port, "/on-vertique", "application/json", "[1,2]");
        ProfiledRouteHarness.Reply unstashedArray = harness.post(port, "/on-system", "application/json", "[1,2]");

        // Then each method receives null, as before
        assertAll(
                () -> assertEquals("200|null", stashedArray.status() + "|" + stashedArray.raw(), "array on vertique"),
                () -> assertEquals(
                        "200|null", unstashedArray.status() + "|" + unstashedArray.raw(), "array on system"));
    }
}
