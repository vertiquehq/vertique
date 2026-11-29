// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.VertxJsonSupport;
import dev.vertique.rest.core.config.SseConfig;
import dev.vertique.rest.core.sse.SseEvent;
import io.vertx.core.AsyncResult;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.streams.ReadStream;
import io.vertx.ext.web.RoutingContext;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;

/**
 * Unit tests for {@link SseReadStream}.
 *
 * <p>Verifies the SSE wire-format encoding for all event field combinations, header injection
 * on the first handler attachment, and disconnect detection through multicast
 * {@link RoutingContext#addEndHandler} rather than the response's single-slot {@code closeHandler}.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class SseReadStreamTest {

    // --- Wire format ---

    @Nested
    @DisplayName("Wire format")
    class WireFormat {

        @Test
        @DisplayName("Should emit data-only event as 'data: <value>\\n\\n'")
        void shouldEmitDataOnlyEvent(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> {
                emitted.add(buf.toString());
                testContext.verify(() -> assertEquals("data: hello\n\n", emitted.get(0)));
                testContext.completeNow();
            });

            source.emit(SseEvent.of("hello"));
        }

        @Test
        @DisplayName("Should emit event with id, event type, and data")
        void shouldEmitEventWithAllFields(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> {
                emitted.add(buf.toString());
                testContext.verify(() -> assertEquals("id: 42\nevent: update\ndata: hello\n\n", emitted.get(0)));
                testContext.completeNow();
            });

            source.emit(
                    SseEvent.builder().id("42").event("update").data("hello").build());
        }

        @Test
        @DisplayName("Should emit retry field when retryMs is set")
        void shouldEmitRetryField(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> {
                emitted.add(buf.toString());
                testContext.verify(() -> assertEquals("retry: 5000\ndata: hello\n\n", emitted.get(0)));
                testContext.completeNow();
            });

            source.emit(SseEvent.builder().retryMs(5000L).data("hello").build());
        }

        @Test
        @DisplayName("Should emit comment-only event as ': <text>\\n\\n'")
        void shouldEmitCommentOnlyEvent(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> {
                emitted.add(buf.toString());
                testContext.verify(() -> assertEquals(": heartbeat\n\n", emitted.get(0)));
                testContext.completeNow();
            });

            source.emit(SseEvent.comment("heartbeat"));
        }

        @Test
        @DisplayName("Should split multi-line data across multiple data: lines")
        void shouldSplitMultiLineData(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> {
                emitted.add(buf.toString());
                testContext.verify(() -> assertEquals("data: line1\ndata: line2\n\n", emitted.get(0)));
                testContext.completeNow();
            });

            source.emit(SseEvent.of("line1\nline2"));
        }

        @Test
        @DisplayName("Should JSON-serialize structured object data")
        void shouldJsonSerializeStructuredData(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> {
                emitted.add(buf.toString());
                testContext.verify(() -> {
                    String wire = emitted.get(0);
                    assertTrue(wire.startsWith("data: {"), "Expected JSON data line, got: " + wire);
                    assertTrue(wire.contains("\"key\""), "Expected 'key' field in JSON");
                    assertTrue(wire.contains("\"value\""), "Expected 'value' field in JSON");
                    assertTrue(wire.endsWith("\n\n"), "Expected trailing blank line");
                });
                testContext.completeNow();
            });

            source.emit(SseEvent.of(new TestPayload("key", "value")));
        }

        @Test
        @DisplayName("Should emit all fields in field-order: id, event, retry, comment, data")
        void shouldEmitAllFieldsInOrder(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> {
                emitted.add(buf.toString());
                testContext.verify(() -> {
                    String wire = emitted.get(0);
                    int idPos = wire.indexOf("id: ");
                    int eventPos = wire.indexOf("event: ");
                    int retryPos = wire.indexOf("retry: ");
                    int commentPos = wire.indexOf(": note");
                    int dataPos = wire.indexOf("data: ");
                    assertTrue(idPos < eventPos, "id should come before event");
                    assertTrue(eventPos < retryPos, "event should come before retry");
                    assertTrue(retryPos < commentPos, "retry should come before comment");
                    assertTrue(commentPos < dataPos, "comment should come before data");
                });
                testContext.completeNow();
            });

            source.emit(SseEvent.builder()
                    .id("1")
                    .event("ping")
                    .retryMs(1000L)
                    .comment("note")
                    .data("payload")
                    .build());
        }
    }

    // --- Process profile ---

    /** Body type whose JSON member names depend on the installed naming strategy. */
    record Rec(String itemName, int itemCount) {}

    /** An event payload whose getter throws, so serializing it fails with text that must not be logged. */
    public static class Unserializable {
        public String getBoom() {
            throw new IllegalStateException("secret-serializer-text");
        }
    }

    @Test
    @DisplayName("Object data is encoded by the profile installed after the stream was built")
    void objectDataIsEncodedByTheProfileInstalledAfterConstruction(Vertx vertx, VertxTestContext testContext) {
        // Given a stream built before a SNAKE_CASE profile is installed as the process profile
        SimpleEventStream source = new SimpleEventStream();
        StubContext stub = stubContext();
        SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());
        VertiqueJson.resetForTests();
        try {
            VertiqueJson.install(Jackson2JsonProfiles.of(
                    JsonProfileId.SYSTEM,
                    JsonMapper.builder()
                            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                            .addModule(VertxJsonSupport.module())
                            .build()));
            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> emitted.add(buf.toString()));

            // When event data new Rec("a", 1) and event data "plain" are sent
            source.emit(SseEvent.of(new Rec("a", 1)));
            source.emit(SseEvent.of("plain"));

            // Then the data lines are the snake_case JSON and plain
            testContext.verify(() -> assertEquals(
                    List.of("data: {\"item_name\":\"a\",\"item_count\":1}\n\n", "data: plain\n\n"), emitted));
            testContext.completeNow();
        } finally {
            VertiqueJson.resetForTests();
        }
    }

    @Test
    @DisplayName("A serialization warning logs the exception class only, no throwable and no message text")
    void serializationWarningLogsNoThrowableOrMessage(Vertx vertx, VertxTestContext testContext) {
        // Given a captured log for the stream and an event whose data cannot be serialized
        Logger streamLogger = (Logger) LoggerFactory.getLogger(SseReadStream.class);
        Level previousLevel = streamLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        streamLogger.setLevel(Level.WARN);
        streamLogger.addAppender(appender);
        try {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());
            stream.handler(buf -> {});

            // When the event is sent
            source.emit(SseEvent.of(new Unserializable()));

            // Then one warning names the exception class and carries no throwable or message text
            testContext.verify(() -> {
                List<ILoggingEvent> warnings = appender.list.stream()
                        .filter(event -> event.getLevel() == Level.WARN)
                        .toList();
                assertEquals(1, warnings.size(), warnings.toString());
                ILoggingEvent warning = warnings.get(0);
                assertNull(warning.getThrowableProxy(), "the warning must not carry the throwable");
                assertFalse(
                        warning.getFormattedMessage().contains("secret-serializer-text"),
                        "the warning must not carry the exception message: " + warning.getFormattedMessage());
                assertTrue(
                        warning.getFormattedMessage().contains("JsonCodecException"),
                        "the warning must name the exception class: " + warning.getFormattedMessage());
            });
            testContext.completeNow();
        } finally {
            streamLogger.detachAppender(appender);
            appender.stop();
            streamLogger.setLevel(previousLevel);
        }
    }

    // --- Headers ---

    @Nested
    @DisplayName("Response headers")
    class ResponseHeaders {

        @Test
        @DisplayName("Should write Cache-Control and Connection headers on first handler set")
        void shouldWriteSseHeadersOnFirstHandlerSet(Vertx vertx) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            stream.handler(buf -> {});

            verify(stub.response()).putHeader("Cache-Control", "no-cache");
            verify(stub.response()).putHeader("Connection", "keep-alive");
        }

        @Test
        @DisplayName("Should enable chunked transfer encoding on first handler set")
        void shouldEnableChunkedEncoding(Vertx vertx) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            stream.handler(buf -> {});

            // HTTP/1.1 requires either Content-Length or chunked encoding for streaming responses.
            // Without this flag, every response.write(...) throws IllegalStateException.
            verify(stub.response()).setChunked(true);
        }

        @Test
        @DisplayName("Should write headers only once even if handler is called multiple times")
        void shouldWriteHeadersOnlyOnce(Vertx vertx) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            stream.handler(buf -> {});
            stream.handler(buf -> {}); // second call

            verify(stub.response(), times(1)).putHeader("Cache-Control", "no-cache");
            verify(stub.response(), times(1)).putHeader("Connection", "keep-alive");
            verify(stub.response(), times(1)).setChunked(true);
        }
    }

    // --- Keep-alive ---

    @Nested
    @DisplayName("Keep-alive")
    class KeepAlive {

        @Test
        @DisplayName("Should emit keep-alive comments at configured interval")
        void shouldEmitKeepAliveComments(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseConfig config = SseConfig.builder()
                    .keepAliveEnabled(true)
                    .keepAliveIntervalMs(50)
                    .build();
            SseReadStream stream = new SseReadStream(source, vertx, config, stub.ctx());

            List<String> emitted = new ArrayList<>();
            stream.handler(buf -> {
                emitted.add(buf.toString());
                if (emitted.stream().anyMatch(s -> s.contains(": keep-alive"))) {
                    testContext.completeNow();
                }
            });
        }
    }

    // --- End handler / disconnect ---

    @Nested
    @DisplayName("End handler")
    class EndHandlerBehavior {

        @Test
        @DisplayName("Should fire end handler when source stream ends")
        void shouldFireEndHandlerOnSourceEnd(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            stream.handler(buf -> {});
            stream.endHandler(v -> testContext.completeNow());

            source.end();
        }

        @Test
        @DisplayName("Should register disconnect detection through addEndHandler, not closeHandler")
        void shouldRegisterThroughAddEndHandlerNotCloseHandler(Vertx vertx) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            verify(stub.ctx(), times(1)).addEndHandler(any());
            verify(stub.response(), never()).closeHandler(any());
            verify(stub.response(), never()).endHandler(any());
            verify(stub.response(), never()).exceptionHandler(any());
        }

        @Test
        @DisplayName("Should cancel the source and fire end handler on a failed routing-context end")
        void shouldCancelSourceOnFailedEndHandler(Vertx vertx, VertxTestContext testContext) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());

            stream.handler(buf -> {});
            stream.endHandler(v -> {
                testContext.verify(() -> assertNull(source.dataHandler(), "source must be cancelled on disconnect"));
                testContext.completeNow();
            });

            @SuppressWarnings("unchecked")
            AsyncResult<Void> failed = mock(AsyncResult.class);
            when(failed.succeeded()).thenReturn(false);
            stub.registeredEndHandler().handle(failed);
        }

        @Test
        @DisplayName("Should still fire end handler once and return normally when source cancellation throws")
        void shouldFireEndHandlerWhenSourceCancellationThrows(Vertx vertx) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());
            stream.handler(buf -> {});
            source.throwOnCancel();

            AtomicInteger endCalls = new AtomicInteger();
            stream.endHandler(v -> endCalls.incrementAndGet());

            assertDoesNotThrow(() -> stub.registeredEndHandler().handle(failedOutcome()));
            assertDoesNotThrow(() -> stub.registeredEndHandler().handle(failedOutcome()));

            assertEquals(1, endCalls.get(), "terminal handler must run exactly once");
        }

        @Test
        @DisplayName("Should cancel keep-alive timer even when source cancellation throws")
        void shouldCancelKeepAliveWhenSourceCancellationThrows(Vertx vertx) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseConfig config = SseConfig.builder()
                    .keepAliveEnabled(true)
                    .keepAliveIntervalMs(20)
                    .build();
            SseReadStream stream = new SseReadStream(source, vertx, config, stub.ctx());
            AtomicInteger keepAlives = new AtomicInteger();
            stream.handler(buf -> keepAlives.incrementAndGet());
            source.throwOnCancel();

            assertDoesNotThrow(() -> stub.registeredEndHandler().handle(failedOutcome()));
            int afterCancel = keepAlives.get();
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            assertEquals(afterCancel, keepAlives.get(), "keep-alive timer must be cancelled");
        }

        @Test
        @DisplayName("Should isolate a throwing terminal handler so the callback returns normally")
        void shouldIsolateThrowingEndHandler(Vertx vertx) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());
            stream.handler(buf -> {});
            stream.endHandler(v -> {
                throw new IllegalStateException("terminal handler failure");
            });

            assertDoesNotThrow(() -> stub.registeredEndHandler().handle(failedOutcome()));
        }

        @Test
        @DisplayName("Should isolate a throwing terminal handler on source end")
        void shouldIsolateThrowingEndHandlerOnSourceEnd(Vertx vertx) {
            SimpleEventStream source = new SimpleEventStream();
            StubContext stub = stubContext();
            SseReadStream stream = new SseReadStream(source, vertx, noKeepAlive(), stub.ctx());
            stream.handler(buf -> {});
            stream.endHandler(v -> {
                throw new IllegalStateException("terminal handler failure");
            });

            assertDoesNotThrow(source::end);
        }
    }

    // --- Helpers ---

    /**
     * Returns a failed routing-context end outcome, as delivered on client disconnect or reset.
     *
     * @return a failed {@link AsyncResult}
     */
    @SuppressWarnings("unchecked")
    private static AsyncResult<Void> failedOutcome() {
        AsyncResult<Void> failed = mock(AsyncResult.class);
        when(failed.succeeded()).thenReturn(false);
        return failed;
    }

    /**
     * Returns an {@link SseConfig} with keep-alive disabled for deterministic tests.
     *
     * @return no-keep-alive config
     */
    private static SseConfig noKeepAlive() {
        return SseConfig.builder().keepAliveEnabled(false).build();
    }

    /**
     * Creates a stub {@link RoutingContext} whose response accepts headers and whose
     * {@code addEndHandler} captures the registered handler for disconnect proofs.
     *
     * @return the stub context and its captured end handler
     */
    private static StubContext stubContext() {
        RoutingContext ctx = mock(RoutingContext.class);
        HttpServerResponse response = mock(HttpServerResponse.class);
        AtomicReference<Handler<AsyncResult<Void>>> endHandler = new AtomicReference<>();
        when(ctx.response()).thenReturn(response);
        when(response.putHeader(anyString(), anyString())).thenReturn(response);
        when(response.setChunked(anyBoolean())).thenReturn(response);
        when(ctx.addEndHandler(any())).thenAnswer(invocation -> {
            endHandler.set(invocation.getArgument(0));
            return 0;
        });
        return new StubContext(ctx, response, endHandler);
    }

    /**
     * Captured routing-context stub used by every constructor call under test.
     *
     * @param ctx            the mocked routing context
     * @param response       the mocked HTTP response returned by {@code ctx.response()}
     * @param endHandlerRef  holder for the handler passed to {@code addEndHandler}
     */
    private record StubContext(
            RoutingContext ctx,
            HttpServerResponse response,
            AtomicReference<Handler<AsyncResult<Void>>> endHandlerRef) {

        Handler<AsyncResult<Void>> registeredEndHandler() {
            Handler<AsyncResult<Void>> handler = endHandlerRef.get();
            assertNotNull(handler, "SseReadStream must register an addEndHandler");
            return handler;
        }
    }

    // --- Test doubles ---

    /**
     * Simple in-memory {@link ReadStream}{@code <SseEvent>} for testing. Stores handlers and
     * exposes {@link #emit(SseEvent)} and {@link #end()} for test-driven data injection.
     */
    private static final class SimpleEventStream implements ReadStream<SseEvent> {

        private Handler<SseEvent> dataHandler;
        private Handler<Void> endHandler;
        private Handler<Throwable> exceptionHandler;
        private boolean throwOnCancel;

        /** Makes every subsequent {@code handler(null)} cancellation throw. */
        void throwOnCancel() {
            this.throwOnCancel = true;
        }

        /**
         * Emits a single event to the registered data handler.
         *
         * @param event the event to emit
         */
        void emit(SseEvent event) {
            if (dataHandler != null) {
                dataHandler.handle(event);
            }
        }

        /**
         * Signals end of stream to the registered end handler.
         */
        void end() {
            if (endHandler != null) {
                endHandler.handle(null);
            }
        }

        /**
         * Returns the current data handler, or {@code null} when cancelled.
         *
         * @return the data handler
         */
        Handler<SseEvent> dataHandler() {
            return dataHandler;
        }

        @Override
        public ReadStream<SseEvent> exceptionHandler(Handler<Throwable> handler) {
            this.exceptionHandler = handler;
            return this;
        }

        @Override
        public ReadStream<SseEvent> handler(Handler<SseEvent> handler) {
            if (handler == null && throwOnCancel) {
                throw new IllegalStateException("cancellation failed");
            }
            this.dataHandler = handler;
            return this;
        }

        @Override
        public ReadStream<SseEvent> pause() {
            return this;
        }

        @Override
        public ReadStream<SseEvent> resume() {
            return this;
        }

        @Override
        public ReadStream<SseEvent> fetch(long amount) {
            return this;
        }

        @Override
        public ReadStream<SseEvent> endHandler(Handler<Void> endHandler) {
            this.endHandler = endHandler;
            return this;
        }
    }

    /** Simple record used to verify JSON serialization of structured data. */
    record TestPayload(String key, String value) {}
}
