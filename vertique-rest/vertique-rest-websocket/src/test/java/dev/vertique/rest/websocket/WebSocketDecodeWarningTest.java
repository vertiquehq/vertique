// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.websocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.core.input.InputValueContext;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

/**
 * Proves what the registrar logs when a message cannot be decoded: the message type and the
 * exception class name, never the throwable and never text of the message, which a client shaped.
 * The exception still reaches {@code @OnError}.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class WebSocketDecodeWarningTest {

    private static final String SECRET = "SECRET-PAYLOAD-7431";

    private static int port;
    private static HttpServer server;
    private static WebSocketClient wsClient;
    private static final AtomicInteger errors = new AtomicInteger();

    /** Message type the endpoints declare. */
    public record Note(String text) {}

    /** Leaves every value unchanged, so the engine walks the message without altering it. */
    public static final class PassThroughSanitizer implements Sanitizer {
        @Override
        public String sanitize(String value, InputValueContext context) {
            return value;
        }
    }

    private Logger registrarLogger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeAll
    static void setUp(Vertx vertx, VertxTestContext ctx) {
        wsClient = vertx.createWebSocketClient();
        Router router = Router.router(vertx);
        router.route("/*").handler(new RequestContextLifecycle());

        InputObjectProcessor engine = InputObjectProcessor.createDefault(
                type -> {
                    throw new AssertionError("no canonicalizer is declared by this fixture: " + type);
                },
                type -> new PassThroughSanitizer());
        // Two-phase: a registrar carrying the sanitization engine
        new WebSocketEndpointRegistrar(
                        new WebSocketMessageCodec(), null, null, null, Set.of(), null, engine, null, null, null)
                .registerAll(Set.of(new TwoPhaseEndpoint()), router);
        // Direct: a registrar without one
        new WebSocketEndpointRegistrar(
                        new WebSocketMessageCodec(), null, null, null, Set.of(), null, null, null, null, null)
                .registerAll(Set.of(new DirectEndpoint()), router);

        vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1").onComplete(ctx.succeeding(s -> {
            server = s;
            port = s.actualPort();
            ctx.completeNow();
        }));
    }

    @AfterAll
    static void tearDown(VertxTestContext ctx) {
        Future<?> s = server != null ? server.close() : Future.succeededFuture();
        Future<?> c = wsClient != null ? wsClient.close() : Future.succeededFuture();
        Future.join(s, c).onComplete(ar -> ctx.completeNow());
    }

    @BeforeEach
    void captureRegistrarLogs() {
        errors.set(0);
        registrarLogger = (Logger) LoggerFactory.getLogger(WebSocketEndpointRegistrar.class);
        previousLevel = registrarLogger.getLevel();
        registrarLogger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        registrarLogger.addAppender(appender);
    }

    @AfterEach
    void releaseRegistrarLogs() {
        registrarLogger.detachAppender(appender);
        appender.stop();
        registrarLogger.setLevel(previousLevel);
    }

    private void sendAndAwaitError(String path, String message) throws Exception {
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
            while (errors.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
        } finally {
            ws.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private ILoggingEvent decodeWarning() {
        List<ILoggingEvent> warnings = appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN)
                .filter(e -> e.getFormattedMessage().contains("deserialize"))
                .toList();
        assertEquals(1, warnings.size(), "exactly one decode warning is logged: " + warnings);
        return warnings.get(0);
    }

    private void assertWarningIsFreeOfThrowableAndText(String path, String message) throws Exception {
        // When a message that cannot be decoded to Note is sent
        sendAndAwaitError(path, message);

        // Then the exception reaches @OnError
        assertEquals(1, errors.get(), "@OnError must receive the exception");
        // And the warning carries no throwable
        ILoggingEvent warning = decodeWarning();
        assertNull(warning.getThrowableProxy(), "the warning must not log the throwable");
        // And names the message type and the exception class, without any text of the message
        assertTrue(warning.getFormattedMessage().contains("Note"), warning.getFormattedMessage());
        assertFalse(warning.getFormattedMessage().contains(SECRET), warning.getFormattedMessage());
        assertTrue(
                warning.getFormattedMessage().contains("Exception"),
                "the warning names the exception class: " + warning.getFormattedMessage());
    }

    @Test
    @DisplayName("decodeWarningLogsNoThrowableOrMessage: malformed text on the two-phase path")
    void decodeWarningLogsNoThrowableOrMessage() throws Exception {
        // Given an endpoint behind the sanitization engine
        // And malformed JSON that quotes a secret
        assertWarningIsFreeOfThrowableAndText("/ws/warn-two-phase", "{\"text\":\"" + SECRET + "\"");
    }

    @Test
    @DisplayName("decodeWarningLogsNoThrowableOrMessage: malformed text on the direct path")
    void decodeWarningLogsNoThrowableOrMessageOnTheDirectPath() throws Exception {
        // Given an endpoint without the sanitization engine
        // And malformed JSON that quotes a secret
        assertWarningIsFreeOfThrowableAndText("/ws/warn-direct", "{\"text\":\"" + SECRET + "\"");
    }

    @Test
    @DisplayName("decodeWarningLogsNoThrowableOrMessage: a shape the type cannot take on the two-phase path")
    void decodeWarningLogsNoThrowableOrMessageForAShapeMismatch() throws Exception {
        // Given an endpoint behind the sanitization engine
        // And a well-formed array, which Note cannot take, quoting a secret
        assertWarningIsFreeOfThrowableAndText("/ws/warn-two-phase", "[\"" + SECRET + "\"]");
    }

    /** Endpoint behind the sanitization engine. */
    @WebSocketEndpoint("/ws/warn-two-phase")
    static class TwoPhaseEndpoint {

        @OnMessage
        public void onMessage(WebSocketSession session, Note message) {
            // never reached: the decode fails
        }

        @OnError
        public void onError(WebSocketSession session, Throwable error) {
            errors.incrementAndGet();
        }
    }

    /** Endpoint without the sanitization engine. */
    @WebSocketEndpoint("/ws/warn-direct")
    static class DirectEndpoint {

        @OnMessage
        public void onMessage(WebSocketSession session, Note message) {
            // never reached: the decode fails
        }

        @OnError
        public void onError(WebSocketSession session, Throwable error) {
            errors.incrementAndGet();
        }
    }
}
