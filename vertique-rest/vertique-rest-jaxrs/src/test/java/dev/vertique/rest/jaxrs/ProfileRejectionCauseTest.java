// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.exception.ValidationException;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.JsonProfile;
import dev.vertique.rest.core.interceptor.ErrorInterceptor;
import io.swagger.v3.oas.annotations.Operation;
import io.vertx.core.Future;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Route-level proof that a body refused by the route's profile is reported with a constant,
 * value-free message and a neutral codec exception as its cause.
 */
class ProfileRejectionCauseTest {

    /** Body type of the route under test. */
    public record Rec(String itemName) {}

    /** Route selecting {@code vertique-strict}, which refuses unknown properties. */
    @Path("/strict")
    @JsonProfile("vertique-strict")
    public static class StrictRoute {

        @POST
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "strictRejection")
        public String post(Rec body) {
            return "bound";
        }
    }

    /** Records every throwable that enters the error pipeline. */
    private static final class Capture implements ErrorInterceptor {

        final List<Throwable> seen = new CopyOnWriteArrayList<>();

        @Override
        public Future<Throwable> beforeMapping(RoutingContext rc, Throwable throwable) {
            seen.add(throwable);
            return Future.succeededFuture(throwable);
        }
    }

    private ProfiledRouteHarness harness;

    @BeforeEach
    void setUp() {
        harness = new ProfiledRouteHarness();
    }

    @AfterEach
    void tearDown() {
        harness.close();
    }

    @Test
    @DisplayName("A profile rejection keeps the constant message with a neutral codec cause")
    void profileRejectionKeepsTheConstantMessageWithANeutralCause() {
        // Given a route whose effective profile is vertique-strict, and an interceptor that records failures
        Capture capture = new Capture();
        int port = harness.deploy(b -> b.errorInterceptors(Set.of(capture)), new StrictRoute());

        // When a body with an unknown property is posted
        ProfiledRouteHarness.Reply reply =
                harness.post(port, "/strict", "application/json", "{\"itemName\":\"a\",\"unknown\":\"secret-text\"}");

        // Then the response is 400 whose problem detail is the constant message, without the value
        assertEquals(400, reply.status(), reply.raw());
        assertEquals("Request body rejected by JSON profile", reply.json().getString("detail"), reply.raw());
        assertFalse(reply.raw().contains("secret-text"), "the rejected value must not be echoed: " + reply.raw());
        // And the ValidationException raised has a JsonCodecException cause
        ValidationException rejection = capture.seen.stream()
                .filter(ValidationException.class::isInstance)
                .map(ValidationException.class::cast)
                .findFirst()
                .orElse(null);
        assertTrue(rejection != null, "a ValidationException must enter the error pipeline: " + capture.seen);
        assertEquals("Request body rejected by JSON profile", rejection.getMessage());
        assertInstanceOf(
                JsonCodecException.class,
                rejection.getCause(),
                "the cause must be the neutral codec exception, not a Jackson type");
    }
}
