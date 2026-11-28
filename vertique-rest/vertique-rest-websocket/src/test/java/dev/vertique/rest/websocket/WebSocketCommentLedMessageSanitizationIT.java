// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.core.input.InputValueContext;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.Jackson2JsonProfileCodec;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
import dev.vertique.sanitization.Sanitize;
import dev.vertique.sanitization.Sanitizer;
import dev.vertique.sanitization.processing.InputObjectProcessor;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.ext.web.Router;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Integration test proving that a WebSocket message led by a comment reaches the endpoint sanitized
 * under a process profile that accepts comments.
 *
 * <p>The sanitizer escapes {@code <}, so a message that reached an endpoint without passing the
 * sanitizer would show the raw {@code <x>}. The process profile is {@code system}, whose mapper
 * accepts comments, and the real sanitization engine is wired with a declared sanitizer on each
 * {@code @OnMessage} method.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class WebSocketCommentLedMessageSanitizationIT {

    private static final String OBJECT_MESSAGE = "/* c */{\"f\":\"<x>\"}";
    private static final String ARRAY_MESSAGE = "/* c */[{\"f\":\"<x>\"}]";
    private static final String SANITIZED_OBJECT = "{\"f\":\"&lt;x>\"}";
    private static final String SANITIZED_ARRAY = "[{\"f\":\"&lt;x>\"}]";

    private static int port;
    private static HttpServer server;
    private static WebSocketClient wsClient;

    /** Every value any endpoint received, as JSON text, and every error any endpoint received. */
    private static final List<String> delivered = new CopyOnWriteArrayList<>();

    private static final AtomicInteger errors = new AtomicInteger();

    /** Escapes the opening angle bracket. */
    public static final class EscapeAngleSanitizer implements Sanitizer {
        @Override
        public String sanitize(String value, InputValueContext context) {
            return value == null ? null : value.replace("<", "&lt;");
        }
    }

    /** Message type whose field the declared sanitizer escapes. */
    public record Dto(String f) {}

    @BeforeAll
    static void setUp(Vertx vertx, VertxTestContext ctx) {
        // Given system as the process profile, which accepts comments
        DefaultJsonProfileRegistry registry = new DefaultJsonProfileRegistry(Set.of());
        VertiqueJson.install(Jackson2JsonProfiles.of(
                JsonProfileId.SYSTEM, Jackson2JsonProfileCodec.objectMapper(registry.profile(JsonProfileId.SYSTEM))));

        wsClient = vertx.createWebSocketClient();
        Router router = Router.router(vertx);
        router.route("/*").handler(new RequestContextLifecycle());

        InputObjectProcessor engine = InputObjectProcessor.createDefault(
                type -> {
                    throw new AssertionError("no canonicalizer is declared by this fixture: " + type);
                },
                type -> new EscapeAngleSanitizer());
        WebSocketEndpointRegistrar registrar = new WebSocketEndpointRegistrar(
                new WebSocketMessageCodec(), null, null, null, Set.of(), null, engine, null, null, null);
        registrar.registerAll(Set.of(new BeanEndpoint(), new ListEndpoint(), new ObjectEndpoint()), router);

        vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1").onComplete(ctx.succeeding(s -> {
            server = s;
            port = s.actualPort();
            ctx.completeNow();
        }));
    }

    @AfterAll
    static void tearDown(VertxTestContext ctx) {
        VertiqueJson.resetForTests();
        Future<?> s = server != null ? server.close() : Future.succeededFuture();
        Future<?> c = wsClient != null ? wsClient.close() : Future.succeededFuture();
        Future.join(s, c).onComplete(ar -> ctx.completeNow());
    }

    @BeforeEach
    void clear() {
        delivered.clear();
        errors.set(0);
    }

    private static void send(String path, String message) throws Exception {
        WebSocket ws = wsClient.connect(new WebSocketConnectOptions()
                        .setHost("127.0.0.1")
                        .setPort(port)
                        .setURI(path))
                .toCompletionStage()
                .toCompletableFuture()
                .get(10, TimeUnit.SECONDS);
        try {
            ws.writeTextMessage(message)
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (delivered.isEmpty() && errors.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            // Allow a late second delivery to surface before the assertions run
            Thread.sleep(100);
        } finally {
            ws.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static void assertNothingRaw() {
        for (String value : delivered) {
            assertFalse(value.contains("<x>"), "a message must never reach an endpoint unsanitized: " + value);
        }
    }

    @Test
    @DisplayName("A comment-led object reaches a bean endpoint sanitized")
    void commentLedObjectReachesABeanSanitized() throws Exception {
        // When a comment-led object message is sent to the bean endpoint
        send("/ws/comment-bean", OBJECT_MESSAGE);

        // Then the bean arrives with the sanitized field and nothing raw was delivered
        assertEquals(List.of(SANITIZED_OBJECT), delivered);
        assertNothingRaw();
    }

    @Test
    @DisplayName("A comment-led array reaches a List endpoint sanitized")
    void commentLedArrayReachesAListSanitized() throws Exception {
        // When a comment-led array message is sent to the List endpoint
        send("/ws/comment-list", ARRAY_MESSAGE);

        // Then the list arrives with the sanitized element and nothing raw was delivered
        assertEquals(List.of(SANITIZED_ARRAY), delivered);
        assertNothingRaw();
    }

    @Test
    @DisplayName("A comment-led object and a comment-led array reach an Object endpoint sanitized")
    void commentLedStructuresReachAnObjectEndpointSanitized() throws Exception {
        // When a comment-led object and then a comment-led array are sent to the Object endpoint
        send("/ws/comment-object", OBJECT_MESSAGE);
        send("/ws/comment-object", ARRAY_MESSAGE);

        // Then each arrives sanitized and nothing raw was delivered
        assertEquals(List.of(SANITIZED_OBJECT, SANITIZED_ARRAY), delivered);
        assertNothingRaw();
    }

    @Test
    @DisplayName("A comment-led array sent to a bean endpoint reaches @OnError and is never delivered raw")
    void commentLedArrayToABeanReachesOnError() throws Exception {
        // When a comment-led array message is sent to the bean endpoint
        send("/ws/comment-bean", ARRAY_MESSAGE);

        // Then the shape error reaches @OnError and no value is delivered to @OnMessage
        assertEquals(1, errors.get(), "@OnError must be invoked once");
        assertTrue(delivered.isEmpty(), "no message may be delivered: " + delivered);
    }

    private static void record(Object message) {
        delivered.add(VertiqueJson.codec().encodeToString(message));
    }

    /** Endpoint taking the bean type. */
    @WebSocketEndpoint("/ws/comment-bean")
    static class BeanEndpoint {

        @OnMessage
        @Sanitize(EscapeAngleSanitizer.class)
        public void onMessage(WebSocketSession session, Dto message) {
            record(message);
        }

        @OnError
        public void onError(WebSocketSession session, Throwable error) {
            errors.incrementAndGet();
        }
    }

    /** Endpoint taking a list. */
    @WebSocketEndpoint("/ws/comment-list")
    static class ListEndpoint {

        @OnMessage
        @Sanitize(EscapeAngleSanitizer.class)
        public void onMessage(WebSocketSession session, List<?> message) {
            record(message);
        }

        @OnError
        public void onError(WebSocketSession session, Throwable error) {
            errors.incrementAndGet();
        }
    }

    /** Endpoint declaring Object. */
    @WebSocketEndpoint("/ws/comment-object")
    static class ObjectEndpoint {

        @OnMessage
        @Sanitize(EscapeAngleSanitizer.class)
        public void onMessage(WebSocketSession session, Object message) {
            record(message);
        }

        @OnError
        public void onError(WebSocketSession session, Throwable error) {
            errors.incrementAndGet();
        }
    }
}
