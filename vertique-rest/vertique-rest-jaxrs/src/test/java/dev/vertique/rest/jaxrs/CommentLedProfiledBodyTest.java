// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dagger.Component;
import dev.vertique.core.input.InputValueContext;
import dev.vertique.core.json.JsonProfile;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.sanitization.SanitizationModule;
import dev.vertique.sanitization.Sanitize;
import dev.vertique.sanitization.Sanitizer;
import dev.vertique.sanitization.processing.InputObjectProcessor;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.inject.Singleton;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Route-level proof that a body led by a comment binds, sanitized, under a route profile whose
 * mapper accepts comments, with and without a {@code Content-Type}, and that the same bodies bind
 * on a route that stashes nothing.
 *
 * <p>The sanitizer escapes {@code <}, so a body that bound without passing the sanitizer would show
 * the raw {@code <x>}.
 */
class CommentLedProfiledBodyTest {

    private static final String OBJECT_BODY = "/* c */{\"itemName\":\"<x>\"}";
    private static final String ARRAY_BODY = "/* c */[{\"itemName\":\"<x>\"}]";
    private static final String SANITIZED = "&lt;x>";

    /** Escapes the opening angle bracket. */
    public static final class EscapeAngleSanitizer implements Sanitizer {
        @Override
        public String sanitize(String value, InputValueContext context) {
            return value == null ? null : value.replace("<", "&lt;");
        }
    }

    /** Body type whose governed field the sanitizer escapes. */
    public record Dto(@Sanitize(EscapeAngleSanitizer.class) String itemName) {}

    /** Component that wires the real sanitization engine. */
    @Singleton
    @Component(modules = {RestModule.class, SanitizationModule.class})
    interface Wiring {

        Optional<InputObjectProcessor> inputObjectProcessor();
    }

    private static String itemName(Dto body) {
        return body == null ? "null" : body.itemName();
    }

    private static String itemNames(List<Dto> body) {
        return body == null
                ? "null"
                : body.stream().map(CommentLedProfiledBodyTest::itemName).collect(Collectors.joining(","));
    }

    /** Route selecting {@code system}, whose mapper accepts comments. */
    @Path("/system")
    @JsonProfile("system")
    public static class SystemRoute {

        @POST
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "commentLedOne")
        public String post(Dto body) {
            return itemName(body);
        }

        @POST
        @Path("/all")
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "commentLedAll")
        public String postAll(List<Dto> body) {
            return itemNames(body);
        }
    }

    private ProfiledRouteHarness harness;
    private InputObjectProcessor processor;

    @BeforeEach
    void setUp() {
        harness = new ProfiledRouteHarness();
        processor = DaggerCommentLedProfiledBodyTest_Wiring.create()
                .inputObjectProcessor()
                .orElseThrow(() -> new AssertionError("the sanitization engine must be bound"));
    }

    @AfterEach
    void tearDown() {
        harness.close();
    }

    private void assertBothBodiesBindSanitized(int port, String contentType) {
        // When the comment-led object body and the comment-led array body are posted
        ProfiledRouteHarness.Reply one = harness.post(port, "/system", contentType, OBJECT_BODY);
        ProfiledRouteHarness.Reply all = harness.post(port, "/system/all", contentType, ARRAY_BODY);

        // Then post receives a Dto and postAll a one-element list, each with the sanitized itemName
        assertEquals("200|" + SANITIZED, one.status() + "|" + one.raw(), "object body");
        assertEquals("200|" + SANITIZED, all.status() + "|" + all.raw(), "array body");
        // And neither body ever bound the raw value
        assertFalse(one.raw().contains("<x>"), one.raw());
        assertFalse(all.raw().contains("<x>"), all.raw());
    }

    @Test
    @DisplayName("A comment-led body binds on a stashed route when the request names application/json")
    void stashedRouteBindsCommentLedBodiesWithAContentType() {
        // Given vertique as the process profile and a route selecting system, whose mapper accepts comments and differs
        harness.installProcessProfile(JsonProfileId.of("vertique"));
        int port = harness.deploy(b -> b.objectProcessor(Optional.of(processor)), new SystemRoute());

        assertBothBodiesBindSanitized(port, "application/json");
    }

    @Test
    @DisplayName("A comment-led body binds on a stashed route when the request has no Content-Type")
    void stashedRouteBindsCommentLedBodiesWithoutAContentType() {
        // Given vertique as the process profile and a route selecting system, whose mapper accepts comments and differs
        harness.installProcessProfile(JsonProfileId.of("vertique"));
        int port = harness.deploy(b -> b.objectProcessor(Optional.of(processor)), new SystemRoute());

        assertBothBodiesBindSanitized(port, null);
    }

    @Test
    @DisplayName("A comment-led body binds on an unstashed route under the system process profile")
    void unstashedRouteUnderTheSystemProcessProfileBindsCommentLedBodies() {
        // Given system as the process profile and a route selecting system, so nothing is stashed
        harness.installProcessProfile(JsonProfileId.SYSTEM);
        int port = harness.deploy(b -> b.objectProcessor(Optional.of(processor)), new SystemRoute());

        assertBothBodiesBindSanitized(port, "application/json");
    }
}
