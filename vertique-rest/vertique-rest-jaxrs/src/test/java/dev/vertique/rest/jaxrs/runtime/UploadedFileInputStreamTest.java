// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Promise;
import io.vertx.core.ThreadingModel;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * Unit tests for {@link UploadedFileInputStream}.
 *
 * <p>Verifies that file content is streamed intact on the reading thread and that a reader never
 * involves the event loop. Tests run on the JUnit thread (not the event loop).
 */
@ExtendWith(VertxExtension.class)
class UploadedFileInputStreamTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("readAllBytes() returns full file content")
    void shouldReadFullContent() throws Exception {
        Path file = tempDir.resolve("test.txt");
        String expected = "hello async world";
        Files.writeString(file, expected);

        try (InputStream in = new UploadedFileInputStream(file.toString())) {
            byte[] bytes = in.readAllBytes();
            assertEquals(expected, new String(bytes, StandardCharsets.UTF_8));
        }
    }

    @Test
    @DisplayName("read() returns bytes one at a time and -1 at EOF")
    void shouldReadSingleBytes() throws Exception {
        Path file = tempDir.resolve("tiny.txt");
        Files.writeString(file, "AB");

        try (InputStream in = new UploadedFileInputStream(file.toString())) {
            assertEquals('A', in.read());
            assertEquals('B', in.read());
            assertEquals(-1, in.read());
        }
    }

    @Test
    @DisplayName("read(byte[], off, len) fills the buffer correctly")
    void shouldReadIntoBuffer() throws Exception {
        Path file = tempDir.resolve("buf.txt");
        String content = "buffer test data";
        Files.writeString(file, content);

        try (InputStream in = new UploadedFileInputStream(file.toString())) {
            byte[] buf = new byte[1024];
            int totalRead = 0;
            int n;
            while ((n = in.read(buf, totalRead, buf.length - totalRead)) != -1) {
                totalRead += n;
            }
            assertEquals(content, new String(buf, 0, totalRead, StandardCharsets.UTF_8));
        }
    }

    @Test
    @DisplayName("reads large file content correctly")
    void shouldReadLargeFile() throws Exception {
        Path file = tempDir.resolve("large.bin");
        byte[] expected = new byte[32 * 1024];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) (i % 256);
        }
        Files.write(file, expected);

        try (InputStream in = new UploadedFileInputStream(file.toString())) {
            byte[] actual = in.readAllBytes();
            assertArrayEquals(expected, actual);
        }
    }

    @Test
    @DisplayName("a held reader never blocks the event loop, and the content arrives intact")
    void heldReaderDoesNotBlockTheEventLoop() throws Exception {
        // Given a single event loop, so every callback below shares the thread that serves the file,
        // and a file many times larger than any internal buffer
        Vertx singleLoop = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(1));
        ExecutorService readers = Executors.newSingleThreadExecutor();
        CountDownLatch firstReadDone = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        try {
            Path file = tempDir.resolve("held.bin");
            byte[] expected = new byte[256 * 1024];
            new Random(7).nextBytes(expected);
            Files.write(file, expected);

            // When a reader outside the event loop reads 1 KiB and then holds
            Future<byte[]> content = readers.submit(() -> {
                try (InputStream in = new UploadedFileInputStream(file.toString())) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[1024];
                    int n = in.readNBytes(buffer, 0, buffer.length);
                    out.write(buffer, 0, n);
                    firstReadDone.countDown();
                    if (!releaseReader.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("The reader was never released");
                    }
                    while ((n = in.read(buffer)) != -1) {
                        out.write(buffer, 0, n);
                    }
                    return out.toByteArray();
                }
            });
            assertTrue(firstReadDone.await(10, TimeUnit.SECONDS), "the first read must complete");
            Thread.sleep(200);

            // Then callbacks on that event loop still run while the reader is held
            for (int i = 0; i < 3; i++) {
                CompletableFuture<Void> probe = new CompletableFuture<>();
                singleLoop.runOnContext(v -> probe.complete(null));
                assertDoesNotThrow(
                        () -> probe.get(2, TimeUnit.SECONDS), "the event loop must not wait for the held reader");
                Thread.sleep(50);
            }
            assertFalse(content.isDone(), "the reader must still be held while the event loop is probed");

            // And the released reader receives every byte in order
            releaseReader.countDown();
            assertArrayEquals(expected, content.get(30, TimeUnit.SECONDS));
        } finally {
            releaseReader.countDown();
            readers.shutdownNow();
            singleLoop.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("close() while a reader is mid-file stops the read and releases the file")
    void closeMidReadStopsTheStream() throws Exception {
        // Given a stream part-way through a large file
        Path file = tempDir.resolve("cancel.bin");
        Files.write(file, new byte[512 * 1024]);
        InputStream in = new UploadedFileInputStream(file.toString());
        assertEquals(1024, in.readNBytes(1024).length);

        // When the reader closes it early
        in.close();

        // Then a further read fails, and the file can be deleted
        assertThrows(IOException.class, in::read);
        Files.delete(file);
        assertFalse(Files.exists(file));
    }

    @Test
    @DisplayName("reading from a non-existent file throws IOException")
    void shouldFailOnMissingFile() throws Exception {
        String missingPath = tempDir.resolve("no-such-file.txt").toString();
        try (InputStream in = new UploadedFileInputStream(missingPath)) {
            assertThrows(IOException.class, in::read);
        }
    }

    @Test
    @DisplayName("reading an empty file returns -1 immediately")
    void shouldHandleEmptyFile() throws Exception {
        Path file = tempDir.resolve("empty.txt");
        Files.writeString(file, "");

        try (InputStream in = new UploadedFileInputStream(file.toString())) {
            assertEquals(-1, in.read());
        }
    }

    @Test
    @DisplayName("close() can be called multiple times without error")
    void shouldAllowMultipleClose() throws Exception {
        Path file = tempDir.resolve("close.txt");
        Files.writeString(file, "data");

        UploadedFileInputStream in = new UploadedFileInputStream(file.toString());
        in.readAllBytes();
        in.close();
        assertDoesNotThrow(in::close);
    }

    // --- Event-loop warning guard ---

    /**
     * Verifies the lazy-initialization guard that warns about a blocking read issued from a Vert.x
     * event-loop thread.
     *
     * <p>The guard must key off the <em>caller's</em> context. {@code vertx.getOrCreateContext()}
     * cannot express that: it creates an event-loop context for a caller that is not on a Vert.x
     * thread at all, so the warning would fire precisely when the usage is correct. These tests pin
     * all three caller shapes — ordinary thread, event loop, worker — so the distinction cannot
     * silently regress.
     */
    @Nested
    @DisplayName("Event-loop warning guard")
    class EventLoopGuard {

        private Logger streamLogger;
        private Level previousLevel;
        private ListAppender<ILoggingEvent> appender;

        @BeforeEach
        void captureStreamLogs() {
            streamLogger = (Logger) LoggerFactory.getLogger(UploadedFileInputStream.class);
            previousLevel = streamLogger.getLevel();
            streamLogger.setLevel(Level.WARN);
            appender = new ListAppender<>();
            appender.start();
            streamLogger.addAppender(appender);
        }

        @AfterEach
        void releaseStreamLogs() {
            streamLogger.detachAppender(appender);
            appender.stop();
            streamLogger.setLevel(previousLevel);
        }

        @Test
        @DisplayName("Correct usage from an ordinary non-Vert.x thread must not warn")
        void shouldNotWarnOnOrdinaryThread() throws Exception {
            Path file = tempDir.resolve("ordinary-thread.txt");
            Files.writeString(file, "read from the JUnit thread");

            try (InputStream in = new UploadedFileInputStream(file.toString())) {
                in.readAllBytes();
            }

            assertEquals(List.of(), warnings(), "A read off any Vert.x thread is correct usage and must be silent");
        }

        @Test
        @DisplayName("Initialization from an event-loop context warns")
        void shouldWarnOnEventLoopContext(Vertx vertx, VertxTestContext testContext) throws Exception {
            Path file = tempDir.resolve("event-loop.txt");
            Files.writeString(file, "el");

            vertx.getOrCreateContext().runOnContext(v -> {
                try {
                    triggerInitialization(file);
                } catch (IOException e) {
                    testContext.failNow(e);
                    return;
                }
                testContext.verify(() -> {
                    assertEquals(1, warnings().size(), "Exactly one warning expected from the event loop");
                    assertTrue(
                            warnings().get(0).contains("event loop thread"),
                            () -> "Unexpected warning text: " + warnings().get(0));
                });
                testContext.completeNow();
            });
        }

        @Test
        @DisplayName("Initialization from a worker context must not warn")
        void shouldNotWarnOnWorkerContext(Vertx vertx, VertxTestContext testContext) throws Exception {
            Path file = tempDir.resolve("worker.txt");
            Files.writeString(file, "wk");

            vertx.deployVerticle(
                            new AbstractVerticle() {
                                @Override
                                public void start(Promise<Void> startPromise) {
                                    try {
                                        triggerInitialization(file);
                                        startPromise.complete();
                                    } catch (IOException e) {
                                        startPromise.fail(e);
                                    }
                                }
                            },
                            new DeploymentOptions().setThreadingModel(ThreadingModel.WORKER))
                    .onComplete(testContext.succeeding(id -> testContext.verify(() -> {
                        assertEquals(List.of(), warnings(), "Blocking is what worker threads are for — no warning");
                        testContext.completeNow();
                    })));
        }

        /**
         * Drives the stream's lazy open, and therefore its guard, without reading any content.
         *
         * <p>A zero-length {@code read} is specified by {@link InputStream#read(byte[], int, int)} to
         * return {@code 0} without reading any bytes, so it reaches the open path and returns at once.
         *
         * @param file the file to open
         * @throws IOException if the open or the close fails
         */
        private void triggerInitialization(Path file) throws IOException {
            try (InputStream in = new UploadedFileInputStream(file.toString())) {
                in.read(new byte[1], 0, 0);
            }
        }

        /**
         * Returns the formatted messages of every WARN event captured from
         * {@link UploadedFileInputStream}.
         *
         * @return the captured warning messages, in emission order
         */
        private List<String> warnings() {
            return appender.list.stream()
                    .filter(event -> event.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
        }
    }
}
