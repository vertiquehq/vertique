// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.vertique.core.json.JsonProfile;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.VertxJsonSupport;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Route-level proof that an application profile whose mapper tolerates trailing tokens no longer
 * accepts a body with content after the value.
 */
class LenientProfileTrailingContentTest {

    /** Body type of the route under test. */
    public record Rec(String itemName, int itemCount) {}

    /** Route selecting the application profile {@code lenient}. */
    @Path("/lenient")
    @JsonProfile("lenient")
    public static class LenientRoute {

        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "lenientTail")
        public String post(Rec body) {
            return body.itemName() + "|" + body.itemCount();
        }
    }

    private ProfiledRouteHarness harness;

    @BeforeEach
    void setUp() {
        JsonMapper lenientMapper = JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .addModule(VertxJsonSupport.module())
                .build();
        harness = new ProfiledRouteHarness(Jackson2JsonProfiles.of(JsonProfileId.of("lenient"), lenientMapper));
    }

    @AfterEach
    void tearDown() {
        harness.close();
    }

    @Test
    @DisplayName("A lenient application profile rejects a body with a tail and binds the same body without it")
    void lenientApplicationProfileRejectsABodyWithATail() {
        // Given an application profile lenient whose mapper has FAIL_ON_TRAILING_TOKENS off, selected for a route
        int port = harness.deploy(b -> {}, new LenientRoute());

        // When the request body with a tail is posted
        ProfiledRouteHarness.Reply withTail =
                harness.post(port, "/lenient", "application/json", "{\"itemName\":\"a\",\"itemCount\":1} x");

        // Then the response is 400 whose problem detail is exactly the constant message
        assertEquals(400, withTail.status(), withTail.raw());
        assertEquals("Request body rejected by JSON profile", withTail.json().getString("detail"), withTail.raw());

        // When the same body without the tail is posted
        ProfiledRouteHarness.Reply withoutTail =
                harness.post(port, "/lenient", "application/json", "{\"itemName\":\"a\",\"itemCount\":1}");

        // Then it binds Rec("a", 1)
        assertEquals("200|a|1", withoutTail.status() + "|" + withoutTail.raw());
    }
}
