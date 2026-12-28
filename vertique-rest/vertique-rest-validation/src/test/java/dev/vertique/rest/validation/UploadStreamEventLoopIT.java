// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.rest.test.RestTestContributions;
import dev.vertique.rest.test.RestTestMounts;
import io.swagger.v3.oas.annotations.Operation;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.EntityPart;
import jakarta.ws.rs.core.MediaType;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Proves that a slow reader of an uploaded {@link EntityPart} never stalls its event loop.
 *
 * <p>The class owns a {@link Vertx} with one event loop, so the upload, the resource, the probes and the client all
 * share one thread: if reading the part waited on that loop, every probe would wait with it. The resource reads the
 * part on a worker and holds after its first kilobyte until the test has seen the probes answer.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class UploadStreamEventLoopIT {

    private static final long TIMEOUT_SECONDS = 20;
    private static final int PROBES = 20;

    private static Vertx vertx;
    private static WebClient client;

    private HttpServer server;
    private java.nio.file.Path uploadsDirectory;
    private Gate gate;

    @BeforeAll
    static void setUpClient() {
        vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(1));
        client = WebClient.create(vertx);
    }

    @AfterAll
    static void tearDownClient() throws Exception {
        client.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (gate != null) {
            gate.release.countDown();
        }
        if (server != null) {
            server.close().toCompletionStage().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        RestTestMounts.deleteRecursively(uploadsDirectory);
    }

    @Test
    @DisplayName("requests on the same event loop complete while a reader of a large upload is held")
    void heldReaderDoesNotStallTheEventLoop() throws Exception {
        // Given a server on one event loop and a 4 MiB upload whose reader holds after its first kilobyte
        start("heldReaderDoesNotStallTheEventLoop");
        byte[] content = new byte[4 * 1024 * 1024];
        new Random(11).nextBytes(content);
        Future<HttpResponse<Buffer>> upload = post("/stream/digest", content);
        assertTrue(
                gate.firstRead.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                () -> "the reader must start; upload: " + (upload.isComplete() ? describe(upload) : "pending"));

        // When small requests arrive on that event loop while the reader is held
        List<Future<HttpResponse<Buffer>>> probes = new ArrayList<>();
        for (int i = 0; i < PROBES; i++) {
            probes.add(
                    client.get(server.actualPort(), "127.0.0.1", "/stream/ping").send());
        }

        // Then every one of them completes before the reader is released
        for (Future<HttpResponse<Buffer>> probe : probes) {
            HttpResponse<Buffer> response =
                    probe.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(200, response.statusCode());
            assertEquals("pong", response.bodyAsString());
        }
        assertFalse(upload.isComplete(), "the upload must still be held while the probes complete");

        // And the released reader sees every byte, and the request removes its temporary file
        assertEquals(1, uploadCount(), "the held upload must be spooled while it is read");
        gate.release.countDown();
        HttpResponse<Buffer> response = await(upload);
        assertEquals(200, response.statusCode());
        assertEquals(sha256(content) + ":" + content.length, response.bodyAsString());
        awaitNoUploads();
    }

    @Test
    @DisplayName("a reader that closes the part early ends the request and its temporary file")
    void earlyCloseReleasesTheUpload() throws Exception {
        // Given a server whose resource reads one kilobyte of a 1 MiB upload and closes the stream
        start("earlyCloseReleasesTheUpload");
        gate.release.countDown();

        // When the upload is posted
        HttpResponse<Buffer> response = await(post("/stream/cancel", new byte[1024 * 1024]));

        // Then the resource saw one kilobyte and a failed read after the close, and the file is gone
        assertEquals(200, response.statusCode());
        assertEquals("1024:closed", response.bodyAsString());
        awaitNoUploads();
    }

    private void start(String testName) {
        gate = new Gate();
        uploadsDirectory = java.nio.file.Path.of(
                "target", "file-uploads", "UploadStreamEventLoopIT", testName + "-" + UUID.randomUUID());
        JsonObject http = new JsonObject()
                .put("uploadsDirectory", uploadsDirectory.toString())
                .put("maxBodySize", 16 * 1024 * 1024)
                .put("maxMultipartBodySizeBytes", 16 * 1024 * 1024);
        JsonObject config = new JsonObject().put("http", http);
        server = RestTestMounts.startServerBlocking(
                vertx,
                MountFixtures.mount(
                        vertx, config, RestTestContributions.builder().build()),
                Set.of(new StreamResource(gate)),
                Duration.ofSeconds(TIMEOUT_SECONDS));
    }

    private Future<HttpResponse<Buffer>> post(String path, byte[] content) {
        Buffer body = MultipartBodies.singleFile("file", "payload.bin", MediaType.APPLICATION_OCTET_STREAM, content);
        return client.post(server.actualPort(), "127.0.0.1", path)
                .putHeader("Content-Type", MultipartBodies.contentType())
                .sendBuffer(body);
    }

    private static String describe(Future<HttpResponse<Buffer>> upload) {
        return upload.succeeded()
                ? upload.result().statusCode() + " " + upload.result().bodyAsString()
                : String.valueOf(upload.cause());
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private void awaitNoUploads() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (uploadCount() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertEquals(0, uploadCount(), "temporary uploads left in " + uploadsDirectory);
    }

    private long uploadCount() throws Exception {
        if (!Files.isDirectory(uploadsDirectory)) {
            return 0;
        }
        try (Stream<java.nio.file.Path> files = Files.list(uploadsDirectory)) {
            return files.count();
        }
    }

    private static String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    /** The latches between the held reader and the test. */
    private static final class Gate {
        private final CountDownLatch firstRead = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
    }

    /** Reads an uploaded part on a worker, holding after its first kilobyte, and an event-loop probe. */
    @Path("/stream")
    public static class StreamResource {

        private final Gate gate;

        private StreamResource(Gate gate) {
            this.gate = gate;
        }

        @POST
        @Path("digest")
        @Consumes(MediaType.MULTIPART_FORM_DATA)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "digestHeldUpload")
        public Future<String> digest(@FormParam("file") EntityPart part) {
            return Vertx.currentContext()
                    .owner()
                    .executeBlocking(
                            () -> {
                                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                                long total = 0;
                                try (InputStream in = part.getContent()) {
                                    byte[] buffer = new byte[1024];
                                    int n = in.readNBytes(buffer, 0, buffer.length);
                                    digest.update(buffer, 0, n);
                                    total += n;
                                    gate.firstRead.countDown();
                                    if (!gate.release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("The reader was never released");
                                    }
                                    while ((n = in.read(buffer)) != -1) {
                                        digest.update(buffer, 0, n);
                                        total += n;
                                    }
                                }
                                return HexFormat.of().formatHex(digest.digest()) + ":" + total;
                            },
                            false);
        }

        @POST
        @Path("cancel")
        @Consumes(MediaType.MULTIPART_FORM_DATA)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "closeUploadEarly")
        public Future<String> cancel(@FormParam("file") EntityPart part) {
            return Vertx.currentContext()
                    .owner()
                    .executeBlocking(
                            () -> {
                                InputStream in = part.getContent();
                                int read = in.readNBytes(1024).length;
                                in.close();
                                try {
                                    in.read();
                                    return read + ":open";
                                } catch (java.io.IOException expected) {
                                    return read + ":closed";
                                }
                            },
                            false);
        }

        @GET
        @Path("ping")
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "pingWhileUploadHeld")
        public String ping() {
            return "pong";
        }
    }
}
