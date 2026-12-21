// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.http.client;

import static dev.vertique.http.client.HttpClientItSupport.WAIT_MS;
import static dev.vertique.http.client.HttpClientItSupport.await;
import static dev.vertique.http.client.HttpClientItSupport.awaitCondition;
import static dev.vertique.http.client.HttpClientItSupport.awaitFailure;
import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.http.client.HttpClientItSupport.RecordedRequest;
import dev.vertique.http.client.HttpClientItSupport.RecordingServer;
import dev.vertique.http.client.exception.HttpBodyLimitException;
import dev.vertique.http.client.exception.HttpCredentialException;
import dev.vertique.http.client.exception.HttpEgressDeniedException;
import dev.vertique.http.client.exception.HttpExchangeCancelledException;
import dev.vertique.http.client.interceptor.HttpClientInterceptor;
import dev.vertique.http.client.interceptor.HttpClientRequestContext;
import dev.vertique.resilience.Resilience;
import dev.vertique.resilience.ResiliencePipeline;
import dev.vertique.resilience.RetryBackoff;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.spi.tracing.SpanKind;
import io.vertx.core.spi.tracing.TagExtractor;
import io.vertx.core.spi.tracing.VertxTracer;
import io.vertx.core.tracing.TracingOptions;
import io.vertx.core.tracing.TracingPolicy;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Compares dispatch decisions with the requests two independent loopback origins actually receive. */
@Timeout(value = 20, unit = TimeUnit.SECONDS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class DispatchBoundaryIT {

    private static final Map<String, String> TOKEN = Map.of("Authorization", "Bearer synthetic");
    private static final String EVENT = "data: ok\n\n";
    private static final ThreadLocal<String> PARENT = new ThreadLocal<>();

    private enum Mode {
        EXECUTE,
        STREAM;

        Future<String> send(HttpClient client, String path, CallOptions options) {
            Function<WebClient, HttpRequest<Buffer>> request = web -> web.post(path)
                    .putHeader("TraceParent", "caller")
                    .putHeader("TraceState", "state=caller")
                    .putHeader("Baggage", "key=caller");
            Buffer body = Buffer.buffer("body");
            if (this == EXECUTE) {
                return client.execute(options, web -> request.apply(web)
                        .sendBuffer(body)
                        .expecting(HttpExpectations.success())
                        .map(response -> response.bodyAsString()));
            }
            return client.stream(options, request, body).compose(stream -> {
                List<String> data = new ArrayList<>();
                stream.events().handler(event -> data.add(event.data()));
                return stream.completion().map(ignored -> String.join(",", data));
            });
        }

        String expected() {
            return this == EXECUTE ? EVENT : "ok";
        }
    }

    private enum Fault {
        NONE,
        REFUSE,
        CLAIM,
        OPEN,
        RESTORE,
        METHOD_ERROR,
        URI_ERROR,
        CLAIM_ERROR,
        OPEN_ERROR,
        RESTORE_ERROR
    }

    private static final class Policy implements HttpDispatchPolicy {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<Context> owners = new CopyOnWriteArrayList<>();
        final List<Context> scopeOwners = new CopyOnWriteArrayList<>();
        final String parent;
        final Fault fault;
        volatile URI target;
        volatile String method = "POST";

        Policy(URI target, String parent, Fault fault) {
            this.target = target;
            this.parent = parent;
            this.fault = fault;
        }

        CallOptions options() {
            return CallOptions.defaults().dispatchPolicy(this).noResilience();
        }

        @Override
        public String expectedMethod() {
            if (fault == Fault.METHOD_ERROR) {
                throw new AssertionError("method");
            }
            return method;
        }

        @Override
        public URI expectedUri() {
            if (fault == Fault.URI_ERROR) {
                throw new AssertionError("uri");
            }
            return target;
        }

        @Override
        public boolean claim() {
            owners.add(Vertx.currentContext());
            events.add("claim under " + PARENT.get());
            if (fault == Fault.CLAIM_ERROR) {
                throw new AssertionError("claim");
            }
            if (fault == Fault.CLAIM) {
                throw new IllegalStateException("claim");
            }
            return fault != Fault.REFUSE;
        }

        @Override
        public AutoCloseable openScope() {
            scopeOwners.add(Vertx.currentContext());
            events.add("open " + parent);
            if (fault == Fault.OPEN_ERROR) {
                throw new AssertionError("open");
            }
            if (fault == Fault.OPEN) {
                throw new IllegalStateException("open");
            }
            String previous = PARENT.get();
            PARENT.set(parent);
            return () -> {
                scopeOwners.add(Vertx.currentContext());
                events.add("close " + PARENT.get());
                if (previous == null) {
                    PARENT.remove();
                } else {
                    PARENT.set(previous);
                }
                if (fault == Fault.RESTORE_ERROR) {
                    throw new AssertionError("restore");
                }
                if (fault == Fault.RESTORE) {
                    throw new Exception("restore");
                }
            };
        }

        void assertSubmittedOnce() {
            assertThat(events).containsExactly("claim under null", "open " + parent, "close " + parent);
        }
    }

    private final List<HttpClient> clients = new ArrayList<>();
    private final List<HttpClientRequestContext> before = new CopyOnWriteArrayList<>();
    private final List<URI> resolved = new CopyOnWriteArrayList<>();
    private final List<String> automaticParents = new CopyOnWriteArrayList<>();
    private volatile UnaryOperator<HttpClientRequestContext> prepare;
    private volatile CredentialSource source;
    private volatile Promise<Void> release;
    private Vertx vertx;
    private Context owner;
    private RecordingServer server;
    private RecordingServer other;
    private Resilience resilience;
    private HttpClient restricted;
    private HttpClient single;
    private HttpClient redirecting;
    private HttpClient ordinary;
    private HttpClient traced;
    private HttpClient dottedHost;
    private final EgressPolicy localHosts = EgressPolicy.allowHosts(List.of("localhost"), false);

    @BeforeAll
    void start() {
        vertx = Vertx.builder()
                .with(new VertxOptions().setTracingOptions(new TracingOptions()))
                .withTracer(options -> new InjectingTracer())
                .build();
        owner = vertx.getOrCreateContext();
        resilience = Resilience.create(vertx);
        other = RecordingServer.start(vertx, (request, body) -> answer(request), new HttpServerOptions());
        server = RecordingServer.start(
                vertx,
                (request, body) -> {
                    switch (request.path()) {
                        case "/hold", "/unary", "/stream" -> release.future().onSuccess(ignored -> answer(request));
                        case "/redirect" ->
                            request.response()
                                    .setStatusCode(303)
                                    .putHeader("Location", other.origin() + "/followed")
                                    .end();
                        default -> answer(request);
                    }
                },
                new HttpServerOptions());
        ordinary = track(HttpClientBuilder.create(vertx).baseUrl(server.origin()));
        traced = track(HttpClientBuilder.create(vertx)
                .baseUrl(server.origin())
                .egress(EgressPolicy.allowHosts(List.of("127.0.0.1"), false)));
        restricted = track(restrictedBuilder());
        dottedHost = track(restrictedBuilder()
                .baseUrl("http://localhost.:" + server.port())
                .egress(localHosts));
        single = track(restrictedBuilder().poolOptions(new PoolOptions().setHttp1MaxSize(1)));
        redirecting = track(restrictedBuilder().webClientOptions(new WebClientOptions().setFollowRedirects(true)));
    }

    private static void answer(HttpServerRequest request) {
        request.response().putHeader("Content-Type", "text/event-stream").end(EVENT);
    }

    private HttpClient track(HttpClientBuilder builder) {
        HttpClient client = builder.build();
        clients.add(client);
        return client;
    }

    private HttpClientBuilder restrictedBuilder() {
        return HttpClientBuilder.create(vertx)
                .baseUrl(server.origin())
                .maxRequestBytes(4)
                .egress(EgressPolicy.allowHosts(List.of("127.0.0.1"), false))
                .propagateTrace(false)
                .register(new HttpClientInterceptor() {
                    @Override
                    public Future<HttpClientRequestContext> beforeRequest(HttpClientRequestContext ctx) {
                        before.add(ctx);
                        return Future.succeededFuture(prepare.apply(ctx));
                    }
                })
                .credentials(uri -> {
                    resolved.add(uri);
                    return source.resolve(uri);
                });
    }

    @BeforeEach
    void resetRecorders() {
        before.clear();
        resolved.clear();
        automaticParents.clear();
        server.requests.clear();
        other.requests.clear();
        prepare = UnaryOperator.identity();
        source = uri -> Future.succeededFuture(TOKEN);
        release = Promise.promise();
    }

    @AfterAll
    void stop() {
        try {
            if (release != null) {
                release.tryComplete();
            }
            List<Future<?>> closes = new ArrayList<>();
            clients.forEach(client -> closes.add(client.close()));
            if (resilience != null) {
                closes.add(resilience.close());
            }
            await(Future.join(closes));
            for (RecordingServer host : new RecordingServer[] {server, other}) {
                if (host != null) {
                    await(host.close());
                    assertThat(awaitCondition(() -> host.openConnections.get() == 0, WAIT_MS))
                            .as("connections closed at %s", host.origin())
                            .isTrue();
                }
            }
        } finally {
            if (vertx != null) {
                await(vertx.close());
            }
        }
    }

    private Policy policy(String path, Fault fault) {
        return new Policy(URI.create(server.origin() + path), path, fault);
    }

    private Future<String> submit(Mode mode, HttpClient client, String path, CallOptions options) {
        Promise<String> result = Promise.promise();
        owner.runOnContext(ignored -> mode.send(client, path, options).onComplete(result));
        return result.future();
    }

    private String currentParent() {
        Promise<String> result = Promise.promise();
        owner.runOnContext(ignored -> result.complete(PARENT.get()));
        return await(result.future());
    }

    private void assertNoTraffic() {
        assertThat(server.requests).isEmpty();
        assertThat(other.requests).isEmpty();
    }

    private static void assertNoPropagation(RecordedRequest request) {
        for (String name : List.of("traceparent", "tracestate", "baggage")) {
            assertThat(request.headers().getAll(name)).as(name).isEmpty();
        }
    }

    @Test
    @DisplayName("concurrent unary and SSE requests claim after credentials and restore before either response")
    void scopesFinalSendWithoutLeakingHeaders() {
        // Given two requests on the same context, with independent credentials and parents
        Policy unary = policy("/unary", Fault.NONE);
        Policy stream = policy("/stream", Fault.NONE);
        Promise<Map<String, String>> first = Promise.promise();
        Promise<Map<String, String>> second = Promise.promise();
        source = uri -> uri.getPath().equals("/unary") ? first.future() : second.future();
        prepare = ctx -> ctx.withHeader("BAGGAGE", "key=interceptor");

        Future<String> reply = submit(Mode.EXECUTE, restricted, "/unary", unary.options());
        Future<String> events = submit(Mode.STREAM, restricted, "/stream", stream.options());
        assertThat(awaitCondition(() -> resolved.size() == 2, WAIT_MS)).isTrue();
        assertThat(resolved).containsExactlyInAnyOrder(unary.target, stream.target);
        assertThat(before).hasSize(2).allSatisfy(ctx -> assertThat(ctx.headers().get("Authorization"))
                .isNull());
        assertThat(unary.events).isEmpty();
        assertThat(stream.events).isEmpty();
        assertNoTraffic();

        // When credentials complete in reverse order, keep both responses pending
        second.complete(TOKEN);
        assertThat(awaitCondition(() -> !server.requestsTo("/stream").isEmpty(), WAIT_MS))
                .isTrue();
        assertThat(currentParent()).isNull();
        stream.assertSubmittedOnce();
        assertThat(unary.events).isEmpty();
        first.complete(TOKEN);
        assertThat(awaitCondition(() -> !server.requestsTo("/unary").isEmpty(), WAIT_MS))
                .isTrue();

        // Then each submission restored its own parent on the owner before any response
        assertThat(currentParent()).isNull();
        unary.assertSubmittedOnce();
        assertThat(unary.owners).containsExactly(owner);
        assertThat(stream.owners).containsExactly(owner);
        release.complete();
        assertThat(await(reply)).isEqualTo(EVENT);
        assertThat(await(events)).isEqualTo("ok");
        assertThat(server.requests).extracting(RecordedRequest::target).containsExactly("POST /stream", "POST /unary");
        assertThat(server.requests).allSatisfy(request -> {
            assertThat(request.body().toString()).isEqualTo("body");
            assertThat(request.headers().getAll("Authorization")).containsExactly("Bearer synthetic");
            assertNoPropagation(request);
        });
        assertThat(other.requests).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("the approved method and raw URI are fixed before interception")
    void rejectsChangedTargetsBeforeCredentials(Mode mode) {
        String path = "/a%2Fb?key=%2F&key=b";
        for (String replacement : List.of(
                server.origin() + "/a/b?key=%2F&key=b",
                server.origin() + "/a%2Fb?key=%2f&key=b",
                server.origin() + "/a%2Fb?key=b&key=%2F",
                other.origin() + path)) {
            Policy policy = policy(path, Fault.NONE);
            prepare = ctx -> {
                // A lazy reader of expectedUri() would approve the rewrite.
                policy.target = URI.create(replacement);
                return new HttpClientRequestContext(
                        ctx.method(), replacement, ctx.headers(), ctx.clientName(), ctx.callId(), ctx.attributes());
            };

            awaitFailure(mode.send(restricted, path, policy.options()));

            assertThat(policy.events).as(replacement).isEmpty();
        }
        assertThat(before).hasSize(4).allSatisfy(ctx -> assertThat(ctx.headers().get("Authorization"))
                .isNull());
        Policy wrongMethod = policy(path, Fault.NONE);
        wrongMethod.method = "GET";
        prepare = UnaryOperator.identity();
        awaitFailure(mode.send(restricted, path, wrongMethod.options()));
        assertThat(wrongMethod.events).isEmpty();
        assertThat(resolved).isEmpty();
        assertNoTraffic();

        // The exact same encoded path and repeated query keys are valid when unmodified.
        Policy accepted = policy(path, Fault.NONE);
        assertThat(await(mode.send(restricted, path, accepted.options()))).isEqualTo(mode.expected());
        accepted.assertSubmittedOnce();
        assertThat(resolved).extracting(URI::toString).containsExactly(server.origin() + path);
        assertThat(server.requests).extracting(RecordedRequest::uri).containsExactly(path);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("an interceptor cannot remove a trailing dot from an approved hostname")
    void rejectsTrailingDotRewrite(Mode mode) {
        URI pinned = URI.create("http://localhost.:" + server.port() + "/x");
        URI rewritten = URI.create("http://localhost:" + server.port() + "/x");
        // Both pass the host allowlist without resolution. Only the exact target check should reject the change.
        localHosts.check(pinned);
        localHosts.check(rewritten);
        Policy policy = new Policy(pinned, "/x", Fault.NONE);
        prepare = ctx -> new HttpClientRequestContext(
                ctx.method(), rewritten.toString(), ctx.headers(), ctx.clientName(), ctx.callId(), ctx.attributes());

        Throwable failure = awaitFailure(mode.send(dottedHost, "/x", policy.options()));

        assertThat(failure).isInstanceOf(HttpEgressDeniedException.class);
        assertThat(before).extracting(HttpClientRequestContext::uri).containsExactly(pinned.toString());
        assertThat(resolved).isEmpty();
        assertThat(policy.events).isEmpty();
        assertNoTraffic();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("raw escape spelling is checked even without credentials or interceptors")
    void checksRawQueryWithoutHooks(Mode mode) {
        Policy policy = policy("/exact?value=%2F", Fault.NONE);

        awaitFailure(mode.send(traced, "/exact?value=%2f", policy.options()));

        assertThat(policy.events).isEmpty();
        assertNoTraffic();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("a failed credential future cannot consume authorization")
    void credentialFailurePreventsClaim(Mode mode) {
        Policy policy = policy("/failure", Fault.NONE);
        Promise<Map<String, String>> credentials = Promise.promise();
        source = uri -> credentials.future();

        Future<String> pending = mode.send(restricted, "/failure", policy.options());
        assertThat(awaitCondition(() -> !resolved.isEmpty(), WAIT_MS)).isTrue();
        credentials.fail(new IllegalStateException("unavailable"));

        assertThat(awaitFailure(pending)).isInstanceOf(HttpCredentialException.class);
        assertThat(policy.events).isEmpty();
        assertNoTraffic();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("body validation precedes authorization")
    void oversizedBodyPreventsClaim(Mode mode) {
        Policy policy = policy("/large", Fault.NONE);
        Buffer large = Buffer.buffer("12345");

        Future<?> result = mode == Mode.EXECUTE
                ? restricted.execute(policy.options(), web -> web.post("/large").sendBuffer(large))
                : restricted.stream(policy.options(), web -> web.post("/large"), large);

        assertThat(awaitFailure(result)).isInstanceOf(HttpBodyLimitException.class);
        assertThat(policy.events).isEmpty();
        assertThat(resolved).isEmpty();
        assertNoTraffic();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("late credentials cannot revive a cancelled or timed-out submission")
    void lateCredentialsCannotDispatch(Mode mode) {
        for (boolean cancel : List.of(true, false)) {
            String path = cancel ? "/cancel" : "/expire";
            Policy policy = policy(path, Fault.NONE);
            CancellationSignal signal = CancellationSignal.create();
            Promise<Map<String, String>> credentials = Promise.promise();
            source = uri -> uri.getPath().equals(path) ? credentials.future() : Future.succeededFuture(TOKEN);
            CallOptions options = policy.options().cancellation(signal);
            if (!cancel) {
                options = options.readTimeout(1, TimeUnit.SECONDS);
            }

            Future<String> pending = submit(mode, single, path, options);
            assertThat(awaitCondition(() -> resolved.contains(policy.target), WAIT_MS))
                    .isTrue();
            if (cancel) {
                signal.cancel();
            }
            assertThat(awaitFailure(pending))
                    .isInstanceOf(cancel ? HttpExchangeCancelledException.class : TimeoutException.class);
            credentials.complete(TOKEN);

            // A successful submission on the same context and one-slot pool drains queued work.
            Policy next = policy("/next", Fault.NONE);
            assertThat(await(submit(mode, single, "/next", next.options()))).isEqualTo(mode.expected());
            next.assertSubmittedOnce();
            assertThat(policy.events).isEmpty();
            assertThat(currentParent()).isNull();
        }
        assertThat(server.requests).extracting(RecordedRequest::uri).containsExactly("/next", "/next");
        assertThat(server.requests).allSatisfy(DispatchBoundaryIT::assertNoPropagation);
        assertThat(other.requests).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("cancellation after credentials resolve fences the queued send and frees the only pool slot")
    void cancellationFencesQueuedSubmission(Mode mode) {
        Policy cancelled = policy("/cancel-queued", Fault.NONE);
        CancellationSignal signal = CancellationSignal.create();
        Promise<Map<String, String>> credentials = Promise.promise();
        source = uri -> credentials.future();
        Future<String> pending =
                submit(mode, single, "/cancel-queued", cancelled.options().cancellation(signal));
        assertThat(awaitCondition(() -> resolved.contains(cancelled.target), WAIT_MS))
                .isTrue();

        // Leave no event-loop turn between making the request ready and cancelling it.
        owner.runOnContext(ignored -> {
            credentials.complete(TOKEN);
            signal.cancel();
        });

        assertThat(awaitFailure(pending)).isInstanceOf(HttpExchangeCancelledException.class);
        Policy next = policy("/reuse", Fault.NONE);
        assertThat(await(submit(mode, single, "/reuse", next.options()))).isEqualTo(mode.expected());
        next.assertSubmittedOnce();
        assertThat(cancelled.events).isEmpty();
        assertThat(server.requests).extracting(RecordedRequest::target).containsExactly("POST /reuse");
        assertThat(other.requests).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("a pool waiter consumes no claim until it acquires the only connection")
    void claimWaitsForPoolAcquisition(Mode mode) {
        Future<?> held = single.execute(web -> web.get("/hold").send());
        assertThat(awaitCondition(() -> !server.requestsTo("/hold").isEmpty(), WAIT_MS))
                .isTrue();
        Policy expired = policy("/expired", Fault.NONE);
        Policy waiting = policy("/queued", Fault.NONE);

        Future<String> timed =
                submit(mode, single, "/expired", expired.options().readTimeout(500, TimeUnit.MILLISECONDS));
        assertThat(awaitFailure(timed)).isInstanceOf(TimeoutException.class);
        Future<String> queued = submit(mode, single, "/queued", waiting.options());
        assertThat(awaitCondition(() -> before.size() == 3, WAIT_MS)).isTrue();
        assertThat(currentParent()).isNull();
        assertThat(waiting.events).isEmpty();
        release.complete();
        await(held);

        assertThat(await(queued)).isEqualTo(mode.expected());
        waiting.assertSubmittedOnce();
        assertThat(expired.events).isEmpty();
        assertThat(server.requests).extracting(RecordedRequest::uri).containsExactly("/hold", "/queued");
        assertNoPropagation(server.requests.get(1));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("a dispatch policy and a prebuilt pipeline fail before request preparation")
    void rejectsPipelineBeforeDispatch(Mode mode) {
        Policy permissive = policy("/incompatible", Fault.NONE);
        Promise<Map<String, String>> credentials = Promise.promise();
        source = uri -> credentials.future();
        ResiliencePipeline pipeline = resilience
                .pipeline("incompatible")
                .timeout(timeout -> timeout.duration(Duration.ofMillis(200)))
                .retry(retry -> retry.maxRetries(1).backoff(RetryBackoff.fixed(10)))
                .build();

        Future<String> call =
                mode.send(restricted, "/incompatible", permissive.options().resilience(pipeline));
        try {
            awaitFailure(call);
        } finally {
            credentials.complete(TOKEN);
        }

        assertThat(before).isEmpty();
        assertThat(resolved).isEmpty();
        assertThat(permissive.events).isEmpty();
        assertNoTraffic();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("false and throwing claims refuse the write before opening the scope")
    void refusalNeverWritesOrRetries(Mode mode) {
        ResiliencePipeline retry = resilience
                .pipeline("retry-all")
                .retry(builder -> builder.maxRetries(2).backoff(RetryBackoff.fixed(0)))
                .build();
        for (Fault fault : List.of(Fault.REFUSE, Fault.CLAIM)) {
            Policy policy = policy("/refused", fault);
            awaitFailure(mode.send(single, "/refused", policy.options()));
            assertThat(policy.events).containsExactly("claim under null");

            // A conflicting retry policy may instead be refused at call entry.
            Policy conflict = policy("/retry", fault);
            awaitFailure(mode.send(single, "/retry", conflict.options().resilience(retry)));
            assertThat(conflict.events).hasSizeLessThanOrEqualTo(1).allMatch("claim under null"::equals);
        }
        assertNoTraffic();
        Policy next = policy("/next", Fault.NONE);
        assertThat(await(mode.send(single, "/next", next.options()))).isEqualTo(mode.expected());
        assertThat(server.requests).extracting(RecordedRequest::uri).containsExactly("/next");
    }

    @Test
    @DisplayName("one execute callback cannot reuse a permissive policy for another exchange")
    void refusesSecondExchangeInSameCall() {
        Policy permissive = policy("/once", Fault.NONE);

        Future<?> both = restricted.execute(
                permissive.options(), web -> web.post("/once").send().compose(first -> web.post("/once")
                        .send()));

        awaitFailure(both);
        permissive.assertSubmittedOnce();
        assertThat(server.requests).extracting(RecordedRequest::target).containsExactly("POST /once");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("a redirect cannot cause a second hop even when the client follows redirects")
    void forbidsRedirectHop(Mode mode) {
        Policy policy = policy("/redirect", Fault.NONE);

        awaitFailure(mode.send(redirecting, "/redirect", policy.options()));

        assertThat(other.requests).isEmpty();
        assertThat(server.requests).hasSizeLessThanOrEqualTo(1);
        if (!server.requests.isEmpty()) {
            policy.assertSubmittedOnce();
            assertThat(server.requests.getFirst().uri()).isEqualTo("/redirect");
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("scope activation and restoration failures neither cancel nor repeat a submission")
    void scopeFailuresAreDiagnosticOnly(Mode mode) {
        Policy activation = policy("/open", Fault.OPEN);
        Policy restoration = policy("/restore", Fault.RESTORE);

        assertThat(await(submit(mode, restricted, "/open", activation.options())))
                .isEqualTo(mode.expected());
        assertThat(await(submit(mode, restricted, "/restore", restoration.options())))
                .isEqualTo(mode.expected());

        assertThat(activation.events).containsExactly("claim under null", "open /open");
        restoration.assertSubmittedOnce();
        assertThat(currentParent()).isNull();
        assertThat(server.requests).extracting(RecordedRequest::uri).containsExactly("/open", "/restore");
        assertThat(server.requests).allSatisfy(DispatchBoundaryIT::assertNoPropagation);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("the automatic tracer observes the active parent and propagates by default")
    void preservesAutomaticTracingByDefault(Mode mode) {
        Policy scoped = policy("/scoped", Fault.NONE);
        assertThat(await(submit(mode, traced, "/scoped", scoped.options()))).isEqualTo(mode.expected());
        scoped.assertSubmittedOnce();
        assertThat(currentParent()).isNull();

        assertThat(await(submit(mode, ordinary, "/ordinary", CallOptions.defaults())))
                .isEqualTo(mode.expected());
        assertThat(automaticParents).containsExactly("/scoped", "null");
        assertThat(server.requests).hasSize(2).allSatisfy(request -> {
            assertThat(request.headers().getAll("traceparent")).contains("automatic");
            assertThat(request.headers().get("tracestate")).isEqualTo("state=caller");
            assertThat(request.headers().get("baggage")).isEqualTo("key=caller");
        });

        // Suppression is a client setting, including for calls without a dispatch policy.
        assertThat(await(submit(mode, restricted, "/private", CallOptions.defaults())))
                .isEqualTo(mode.expected());
        assertThat(server.requests).hasSize(3);
        assertNoPropagation(server.requests.getLast());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("invalid or throwing expectations fail the future before request preparation")
    void invalidExpectationsFailTheFuture(Mode mode) {
        String target = server.origin() + "/invalid";
        List<Policy> invalid = new ArrayList<>();
        for (String method : new String[] {null, " "}) {
            Policy policy = policy("/invalid", Fault.NONE);
            policy.method = method;
            invalid.add(policy);
        }
        for (URI uri : new URI[] {
            null,
            URI.create(""),
            URI.create("/invalid"),
            URI.create(target + "#fragment"),
            URI.create(target.replace("http://", "http://user@")),
            URI.create(target.replace("http://", "ftp://"))
        }) {
            invalid.add(new Policy(uri, "/invalid", Fault.NONE));
        }
        invalid.add(policy("/invalid", Fault.METHOD_ERROR));
        invalid.add(policy("/invalid", Fault.URI_ERROR));

        for (Policy policy : invalid) {
            awaitFailure(mode.send(restricted, "/invalid", policy.options()));
            assertThat(policy.events).isEmpty();
        }
        assertThat(before).isEmpty();
        assertThat(resolved).isEmpty();
        assertNoTraffic();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("an assertion error in claim fails without waiting for the attempt timer or sending")
    void nonFatalClaimErrorRefusesSubmission(Mode mode) {
        Policy refused = policy("/claim-error", Fault.CLAIM_ERROR);

        Throwable failure = awaitFailure(
                submit(mode, single, "/claim-error", refused.options().noReadTimeout()));

        assertThat(failure).isNotInstanceOf(TimeoutException.class);
        assertThat(refused.events).containsExactly("claim under null");
        assertNoTraffic();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    @DisplayName("assertion errors opening and restoring a scope stay inside the client")
    void nonFatalScopeErrorsAreDiagnosticOnly(Mode mode) {
        Policy open = policy("/open-error", Fault.OPEN_ERROR);
        Policy restore = policy("/restore-error", Fault.RESTORE_ERROR);
        List<Throwable> escaped = new CopyOnWriteArrayList<>();
        owner.exceptionHandler(escaped::add);
        try {
            assertThat(await(submit(mode, restricted, "/open-error", open.options())))
                    .isEqualTo(mode.expected());
            assertThat(await(submit(mode, restricted, "/restore-error", restore.options())))
                    .isEqualTo(mode.expected());

            assertThat(currentParent()).isNull();
            assertThat(escaped).isEmpty();
            assertThat(open.events).containsExactly("claim under null", "open /open-error");
            restore.assertSubmittedOnce();
            assertThat(server.requests)
                    .extracting(RecordedRequest::uri)
                    .containsExactly("/open-error", "/restore-error");
        } finally {
            owner.exceptionHandler(null);
        }
    }

    @Test
    @DisplayName("a send started outside Vert.x claims and scopes on the execute caller's context")
    void offContextSendUsesCallerForDispatch() {
        Policy policy = policy("/async", Fault.NONE);
        Promise<String> reply = Promise.promise();

        owner.runOnContext(ignored -> traced.execute(policy.options(), web -> {
                    var sent = CompletableFuture.supplyAsync(() -> {
                        assertThat(Vertx.currentContext()).isNull();
                        return web.post("/async").send();
                    });
                    return Future.fromCompletionStage(sent)
                            .compose(response -> response.map(result -> result.bodyAsString()));
                })
                .onComplete(reply));

        assertThat(await(reply.future())).isEqualTo(EVENT);
        policy.assertSubmittedOnce();
        assertThat(policy.owners).containsExactly(owner);
        assertThat(policy.scopeOwners).containsExactly(owner, owner);
        assertThat(automaticParents).containsExactly("/async");
        assertThat(currentParent()).isNull();
        assertThat(server.requests).extracting(RecordedRequest::target).containsExactly("POST /async");
    }

    /** Simulates an installed tracing adapter injecting a header at HTTP submission. */
    private final class InjectingTracer implements VertxTracer<Object, Object> {
        @Override
        public <R> Object sendRequest(
                Context context,
                SpanKind kind,
                TracingPolicy policy,
                R request,
                String operation,
                BiConsumer<String, String> headers,
                TagExtractor<R> tagExtractor) {
            if (policy != TracingPolicy.IGNORE) {
                automaticParents.add(String.valueOf(PARENT.get()));
                headers.accept("traceparent", "automatic");
            }
            return null;
        }
    }
}
