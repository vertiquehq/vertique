// SPDX-FileCopyrightText: 2027 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static dev.vertique.rest.auth.jwt.JwksFixture.document;
import static dev.vertique.rest.auth.jwt.JwtAuthTestSupport.awaitReady;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.authentication.TokenCredentials;
import io.vertx.junit5.VertxExtension;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;

/** Serves rotating public key sets over HTTP and checks real token authentication across refreshes. */
@ExtendWith(VertxExtension.class)
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class ManagedJwksAuthIT {
    private static final String PATH = "/keys";
    private static final String ISSUER = "https://issuer.example";
    private static final String AUDIENCE = "orders";
    private static final JwtValidationConfig VALIDATION = JwtValidationConfig.builder()
            .issuer(ISSUER)
            .audience(List.of(AUDIENCE))
            .clockSkewSeconds(0)
            .build();

    @RegisterExtension
    static WireMockExtension server = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().bindAddress("127.0.0.1"))
            .build();

    private static JwksFixture first;
    private static JwksFixture next;

    @BeforeAll
    static void keys() throws GeneralSecurityException {
        first = JwksFixture.create("first");
        next = JwksFixture.create("next");
    }

    @Test
    @DisplayName("An unusable or oversized public key feed cannot start the provider")
    void refusesUnusableFeeds(Vertx vertx) throws Exception {
        JsonObject symmetric = new JsonObject()
                .put("kty", "oct")
                .put("alg", "HS256")
                .put("k", "c3VwZXItc2VjcmV0LWtleS1mb3ItdGVzdGluZy1taW5pbXVtLTI1Ni1iaXRzLWxvbmch");
        for (String body : List.of(
                document(first.key().put("use", "enc").put("alg", "RSA-OAEP")),
                document(first.key().put("key_ops", new JsonArray().add("sign"))),
                document(symmetric),
                document(first.key().put("n", "!!!")),
                document(first.key()) + " ".repeat(1024 * 1024))) {
            serve(body);
            ManagedJwksAuth auth = provider(vertx);
            try {
                assertThrows(ExecutionException.class, () -> await(auth.start()));
                reject(auth, first.token());
            } finally {
                auth.close();
            }
        }
    }

    @Test
    @DisplayName(
            "A failed key refresh preserves the verifier and the next valid refresh rotates it with validation intact")
    void retainsAndRotates(Vertx vertx) throws Exception {
        serve(document(next.key().put("use", "enc").put("alg", "RSA-OAEP"), first.key()));
        ManagedJwksAuth auth = provider(vertx);
        try {
            reject(auth, first.token());
            await(auth.start());
            checkValidation(auth, first);
            reject(auth, next.token());

            // Seeing a second request after this change proves that the first refresh has settled.
            serve(document(next.key().put("use", "enc")));
            waitUntil(vertx, () -> Future.succeededFuture(requests() >= 2), "No second refresh");
            checkValidation(auth, first);
            reject(auth, next.token());

            serve(document(next.key()));
            TokenCredentials rotated = next.token();
            waitUntil(vertx, () -> auth.authenticate(rotated).map(true), "New verifier never accepted its token");
            checkValidation(auth, next);
            reject(auth, first.token());

            auth.close();
            auth.close();
            // The interval is one second. After close, count only requests started after a full tick.
            CompletableFuture<Integer> stopped = new CompletableFuture<>();
            vertx.setTimer(1100, ignored -> {
                int afterDrain = requests();
                vertx.setTimer(1300, unused -> stopped.complete(requests() - afterDrain));
            });
            assertEquals(0, stopped.get(5, TimeUnit.SECONDS));
        } finally {
            auth.close();
        }
    }

    @Test
    @DisplayName("A stalled body times out during startup and cannot wedge subsequent key rotation")
    void bodyDeadlineCoversStartupAndRefresh(Vertx vertx) throws Exception {
        // The server holds both bodies open until the test finishes. Headers alone must not end the deadline.
        HttpServer feed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String url = "http://127.0.0.1:" + feed.getAddress().getPort();
        CountDownLatch stalled = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        ManagedJwksAuth startup = new ManagedJwksAuth(vertx, url + "/startup", 1, VALIDATION);
        ManagedJwksAuth rotating = new ManagedJwksAuth(vertx, url + "/rotation", 1, VALIDATION);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                feed.setExecutor(workers);
                feed.createContext("/startup", exchange -> send(exchange, first, true, stalled, release));
                feed.createContext("/rotation", exchange -> {
                    int read = reads.incrementAndGet();
                    send(exchange, read == 1 ? first : next, read == 2, stalled, release);
                });
                feed.start();
                await(rotating.start());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(14);
                var result = startup.start().toCompletionStage().toCompletableFuture();
                assertTrue(stalled.await(5, TimeUnit.SECONDS), "Both responses must send their first byte");
                checkValidation(rotating, first);
                reject(rotating, next.token());
                assertThrows(
                        ExecutionException.class, () -> result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
                reject(startup, first.token());

                // The second response still cannot finish. Only a fresh request can install this key.
                TokenCredentials rotated = next.token();
                waitUntil(
                        vertx,
                        () -> rotating.authenticate(rotated).map(true),
                        "Refresh stayed blocked by a partial body");
                assertTrue(reads.get() >= 3);
                reject(rotating, first.token());
            } finally {
                startup.close();
                rotating.close();
                release.countDown();
                feed.stop(0);
            }
        }
    }

    private static void send(
            HttpExchange exchange, JwksFixture key, boolean stall, CountDownLatch stalled, CountDownLatch release)
            throws IOException {
        byte[] body = document(key.key()).getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            var out = exchange.getResponseBody();
            out.write(body[0]);
            out.flush();
            if (stall) {
                stalled.countDown();
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            out.write(body, 1, body.length - 1);
        }
    }

    private static void checkValidation(ManagedJwksAuth auth, JwksFixture issuer) throws Exception {
        assertEquals(
                "shopper", await(auth.authenticate(issuer.token())).principal().getString("sub"));
        reject(auth, issuer.token("https://other.example", AUDIENCE, 300));
        reject(auth, issuer.token(ISSUER, "another-api", 300));
        reject(auth, issuer.token(ISSUER, AUDIENCE, -10));
    }

    private static void reject(ManagedJwksAuth auth, TokenCredentials token) {
        assertThrows(ExecutionException.class, () -> await(auth.authenticate(token)));
    }

    private static ManagedJwksAuth provider(Vertx vertx) {
        return new ManagedJwksAuth(vertx, "http://127.0.0.1:" + server.getPort() + PATH, 1, VALIDATION);
    }

    private static void serve(String body) {
        server.resetAll();
        server.stubFor(get(urlEqualTo(PATH))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));
    }

    private static int requests() {
        return server.countRequestsMatching(getRequestedFor(urlEqualTo(PATH)).build())
                .getCount();
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static void waitUntil(Vertx vertx, Supplier<Future<Boolean>> check, String message) throws Exception {
        CompletableFuture<Void> ready = new CompletableFuture<>();
        awaitReady(
                vertx,
                check,
                () -> new AssertionError(message),
                () -> ready.complete(null),
                ready::completeExceptionally);
        ready.get(11, TimeUnit.SECONDS);
    }
}
