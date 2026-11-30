// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.vertique.codegen.mcp.McpToolProcessor;
import dev.vertique.codegen.test.ProcessorTestHarness;
import dev.vertique.codegen.test.fixtures.SourceFiles;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.ContextValue;
import dev.vertique.core.exception.TooManyRequestsException;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.correlation.CorrelationContextFactory;
import dev.vertique.mcp.interceptor.McpRequestContext;
import dev.vertique.mcp.interceptor.McpRequestInterceptor;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.server.runtime.McpToolRuntimeFactory;
import dev.vertique.mcp.server.runtime.McpToolRuntimeFactoryTestSupport;
import dev.vertique.mcp.tool.McpAccessMode;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpContent;
import dev.vertique.mcp.tool.McpPreparedToolCall;
import dev.vertique.mcp.tool.McpToolAccess;
import dev.vertique.mcp.tool.McpToolAnnotations;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.mcp.tool.McpToolResult;
import dev.vertique.ratelimit.RateLimitAlgorithmType;
import dev.vertique.ratelimit.RateLimitDecision;
import dev.vertique.ratelimit.RateLimitFailureCode;
import dev.vertique.ratelimit.RateLimitKey;
import dev.vertique.ratelimit.RateLimitMode;
import dev.vertique.ratelimit.RateLimitOutcome;
import dev.vertique.ratelimit.RateLimiter;
import dev.vertique.ratelimit.RateLimiters;
import dev.vertique.ratelimit.exception.RateLimitUnavailableException;
import dev.vertique.ratelimit.spi.AnonymousRateLimitPolicy;
import dev.vertique.ratelimit.spi.RateLimitAdapterSupport;
import dev.vertique.ratelimit.spi.RateLimitSubject;
import dev.vertique.resilience.Resilience;
import dev.vertique.resilience.exception.CircuitOpenException;
import dev.vertique.resilience.exception.ResilienceTimeoutException;
import dev.vertique.rest.core.config.HttpConfig;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
import dev.vertique.rest.core.security.SecurityRuntime;
import dev.vertique.rest.security.DefaultSecurityClaimMapper;
import dev.vertique.rest.security.IdentityResolutionMiddleware;
import dev.vertique.rest.security.SecurityPolicyEnforcer;
import dev.vertique.sanitization.processing.InputObjectProcessor;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.resolver.SecurityIdentityResolutionContext;
import dev.vertique.security.resolver.SecurityIdentityResolver;
import dev.vertique.security.runtime.events.SecurityEventEmitter;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import io.vertx.ext.web.Router;
import jakarta.annotation.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Pins the MCP response wire per request: HTTP status, response headers in order, the SHA-256 and length of the
 * body, and the terminal outcome (outcome, error type, status, JSON-RPC code, transport outcome).
 *
 * <p>Each line of {@code mcp/corpus/responses.jsonl} is one request posted through the real router and HTTP
 * server. An entry carrying a {@code change} field names a decided change of a later step: it still runs, but
 * its recorded outcome is not compared, and its label must be one of {@link Corpus#CHANGE_LABELS}.
 *
 * <p>Request bodies are kept short with two macros, expanded before sending: {@code ${meta}} stands for the
 * standard {@code "_meta"} member (protocol version and empty client capabilities), and
 * {@code ${repeat:N:text}} stands for {@code text} repeated {@code N} times ({@code text} contains no
 * {@code '}'}). A body may instead be given as {@code bodyBase64}. Headers default to the standard MCP request
 * headers derived from {@code method} and {@code name}; {@code headers} replaces them.
 *
 * <p>The harness parses and hashes with its own mapper and sends raw bytes, so the process JSON codec never
 * shapes a request or an expectation ({@link McpProcessCodecIndependenceTest} relies on that).
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class McpResponseCorpusTest {

    static final String RESOURCE = "/mcp/corpus/responses.jsonl";

    private static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    static Stream<Corpus.Entry> entries() {
        return Corpus.load(RESOURCE).stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("entries")
    @DisplayName("every response entry answers its recorded wire bytes and terminal outcome")
    void shouldAnswerTheRecordedResponse(Corpus.Entry entry) throws Exception {
        // Given: one recorded request and the server configuration it names.
        // When: it is posted through the real router.
        ObjectNode observed = Corpus.observeResponse(vertx, entry, null);

        // Then: status, headers in order, body hash and terminal outcome are as recorded, unless a later step
        // deliberately changes this entry.
        Corpus.assertRecorded(entry, observed);
    }

    @Test
    @DisplayName("every change label names a decided later change")
    void shouldUseOnlyKnownChangeLabels() {
        Corpus.assertKnownChangeLabels(Corpus.load(RESOURCE));
    }

    /**
     * The shared corpus harness: entry record, loader, the composed server, and the runner. Used by the
     * response corpus, the request-rejection corpus and the process-codec independence test.
     */
    static final class Corpus {

        /** The decided later changes an entry may name; an entry with a label is run but not compared. */
        static final Set<String> CHANGE_LABELS = Set.of("request-scale-bound", "output-cap", "tool-profile-nonfinite");

        static final String PROTOCOL_VERSION = "2026-07-28";
        static final String REQUEST_PATH = "/mcp/";
        static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + PROTOCOL_VERSION
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";

        /**
         * Lower-case names of response headers left out of the pinned list because their values vary per run.
         * Empty: these responses carry no date, request id or other per-run header.
         */
        static final Set<String> VOLATILE_HEADERS = Set.of();

        /** How long the runner waits for an entry recorded as answering nothing. */
        private static final Duration NO_RESPONSE_WINDOW = Duration.ofSeconds(2);

        private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(10);
        private static final Duration NO_TERMINAL_WINDOW = Duration.ofMillis(300);
        private static final Pattern MACRO = Pattern.compile("\\$\\{(meta|repeat:(\\d+):([^}]*))}");
        private static final JsonMapper MAPPER = JsonMapper.builder().build();

        private Corpus() {}

        /** One corpus line. {@code expect} is the recorded outcome object, compared as a whole. */
        record Entry(
                String id,
                String category,
                @Nullable String change,
                ServerOptions server,
                Request request,
                JsonNode expect) {

            @Override
            public String toString() {
                return id;
            }
        }

        /** The per-entry server configuration; absent fields keep the framework defaults. */
        record ServerOptions(
                @Nullable Integer outputMaxBytes,
                @Nullable Long maxBodySize,
                @Nullable Integer ingressMaxTokens,
                @Nullable Integer toolsPageSize,
                @Nullable String interceptor,
                @Nullable String rateLimit,
                @Nullable String policy) {

            static ServerOptions from(@Nullable JsonNode node) {
                if (node == null) {
                    return new ServerOptions(null, null, null, null, null, null, null);
                }
                return new ServerOptions(
                        node.has("outputMaxBytes") ? node.get("outputMaxBytes").intValue() : null,
                        node.has("maxBodySize") ? node.get("maxBodySize").longValue() : null,
                        node.has("ingressMaxTokens")
                                ? node.get("ingressMaxTokens").intValue()
                                : null,
                        node.has("toolsPageSize") ? node.get("toolsPageSize").intValue() : null,
                        text(node, "interceptor"),
                        text(node, "rateLimit"),
                        text(node, "policy"));
            }
        }

        /** One request: HTTP verb, ordered headers and the body, expanded only when it is sent. */
        record Request(String http, List<Map.Entry<String, String>> headers, JsonNode source) {

            /** Returns the raw body bytes: the decoded {@code bodyBase64}, or the expanded {@code body}. */
            byte[] body() {
                if (source.has("bodyBase64")) {
                    return Base64.getDecoder().decode(source.get("bodyBase64").asText());
                }
                return source.has("body") ? expand(source.get("body").asText()).getBytes(UTF_8) : new byte[0];
            }

            static Request from(JsonNode node) {
                String http = node.has("http") ? node.get("http").asText() : "POST";
                List<Map.Entry<String, String>> headers = new ArrayList<>();
                if (node.has("headers")) {
                    for (JsonNode header : node.get("headers")) {
                        headers.add(
                                Map.entry(header.get(0).asText(), header.get(1).asText()));
                    }
                } else {
                    headers.add(Map.entry("content-type", "application/json"));
                    headers.add(Map.entry("MCP-Protocol-Version", PROTOCOL_VERSION));
                    if (node.has("method")) {
                        headers.add(Map.entry("Mcp-Method", node.get("method").asText()));
                    }
                    if (node.has("name")) {
                        headers.add(Map.entry("Mcp-Name", node.get("name").asText()));
                    }
                }
                return new Request(http, List.copyOf(headers), node);
            }
        }

        /** The started server for one entry and the listener that records its terminal outcome. */
        record Server(HttpServer http, int port, McpRecordingCompletedListener listener) {}

        // --- Loader ---

        static List<Entry> load(String resource) {
            List<Entry> entries = new ArrayList<>();
            for (String line : lines(resource)) {
                JsonNode node = parse(line.getBytes(UTF_8));
                entries.add(new Entry(
                        node.get("id").asText(),
                        node.get("category").asText(),
                        text(node, "change"),
                        ServerOptions.from(node.get("server")),
                        Request.from(node.get("request")),
                        node.get("expect")));
            }
            assertThat(entries.stream().map(Entry::id).distinct().count())
                    .as("entry ids are unique in %s", resource)
                    .isEqualTo(entries.size());
            return List.copyOf(entries);
        }

        static void assertKnownChangeLabels(List<Entry> entries) {
            for (Entry entry : entries) {
                if (entry.change() != null) {
                    assertThat(CHANGE_LABELS)
                            .as("change label of %s", entry.id())
                            .contains(entry.change());
                }
            }
        }

        /** Compares the observed outcome with the recorded one, except for an entry a later step changes. */
        static void assertRecorded(Entry entry, ObjectNode observed) {
            if (entry.change() != null) {
                assertThat(CHANGE_LABELS).as("change label of %s", entry.id()).contains(entry.change());
                return;
            }
            assertThat(observed).as("%s observed %s", entry.id(), observed).isEqualTo(entry.expect());
        }

        static String expand(String template) {
            Matcher matcher = MACRO.matcher(template);
            StringBuilder expanded = new StringBuilder();
            while (matcher.find()) {
                String replacement =
                        matcher.group(2) == null ? META : matcher.group(3).repeat(Integer.parseInt(matcher.group(2)));
                matcher.appendReplacement(expanded, Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(expanded);
            return expanded.toString();
        }

        // --- Runner ---

        /**
         * Starts the entry's server, sends its request, and returns the observed status, ordered headers, body
         * hash and length, and terminal outcome.
         *
         * @param mcpJsonProfile the {@code mcp.jsonProfile} to configure, with {@code applicationProfile}
         *     registered under it, or {@code null} for the defaults
         */
        static ObjectNode observeResponse(Vertx vertx, Entry entry, @Nullable JsonProfileCodec applicationProfile)
                throws Exception {
            Exchange exchange = exchange(vertx, entry, applicationProfile, true);
            ObjectNode observed = JsonNodeFactory.instance.objectNode();
            observed.put("status", exchange.status());
            ArrayNode headers = observed.putArray("headers");
            exchange.headers()
                    .forEach(header -> headers.addArray().add(header.getKey()).add(header.getValue()));
            observed.put("bodyBytes", exchange.body().length);
            observed.put("bodySha256", sha256(exchange.body()));
            observed.set("terminal", exchange.terminal());
            return observed;
        }

        /**
         * Starts the entry's server, sends its request, and returns the observed status and the JSON-RPC
         * outcome of the body: the error code, or {@code null} with the result's {@code isError} flag.
         */
        static ObjectNode observeRejection(Vertx vertx, Entry entry, @Nullable JsonProfileCodec applicationProfile)
                throws Exception {
            Exchange exchange = exchange(vertx, entry, applicationProfile, false);
            ObjectNode observed = JsonNodeFactory.instance.objectNode();
            observed.put("status", exchange.status());
            JsonNode message = lastMessage(exchange.body());
            JsonNode error = message == null ? null : message.get("error");
            JsonNode result = message == null ? null : message.get("result");
            if (error != null) {
                observed.put("code", error.get("code").intValue());
            } else {
                observed.putNull("code");
            }
            if (result != null && result.has("isError")) {
                observed.put("toolError", result.get("isError").booleanValue());
            } else {
                observed.putNull("toolError");
            }
            return observed;
        }

        private record Exchange(int status, List<Map.Entry<String, String>> headers, byte[] body, JsonNode terminal) {}

        private record Captured(int status, List<Map.Entry<String, String>> headers, byte[] body) {}

        private static Exchange exchange(
                Vertx vertx, Entry entry, @Nullable JsonProfileCodec applicationProfile, boolean withTerminal)
                throws Exception {
            // An entry recorded as answering nothing, or as completing without a terminal outcome, is waited for
            // only briefly; every other entry gets the full timeout.
            boolean silent =
                    entry.expect().has("status") && entry.expect().get("status").intValue() == 0;
            boolean noTerminal = entry.expect().has("terminal")
                    && entry.expect().get("terminal").isNull();
            Server server = Servers.start(vertx, entry.server(), applicationProfile);
            HttpClient client = vertx.createHttpClient();
            try {
                Captured captured = send(client, server.port(), entry.request(), silent);
                JsonNode terminal = withTerminal
                        ? terminal(server.listener(), noTerminal ? NO_TERMINAL_WINDOW : RESPONSE_TIMEOUT)
                        : JsonNodeFactory.instance.nullNode();
                if (captured == null) {
                    return new Exchange(0, List.of(), new byte[0], terminal);
                }
                return new Exchange(captured.status(), captured.headers(), captured.body(), terminal);
            } finally {
                Future.join(client.close(), server.http().close())
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(10, TimeUnit.SECONDS);
            }
        }

        private static @Nullable Captured send(HttpClient client, int port, Request request, boolean silent)
                throws Exception {
            RequestOptions options = new RequestOptions()
                    .setMethod(HttpMethod.valueOf(request.http()))
                    .setHost("127.0.0.1")
                    .setPort(port)
                    .setURI(REQUEST_PATH);
            byte[] body = request.body();
            CompletableFuture<Captured> captured = new CompletableFuture<>();
            client.request(options)
                    .compose(outgoing -> {
                        request.headers().forEach(header -> outgoing.putHeader(header.getKey(), header.getValue()));
                        // Attach the body read to response() before end(), so no body buffer arrives unobserved.
                        Future<Captured> result = outgoing.response()
                                .compose(response -> response.body().map(received -> {
                                    List<Map.Entry<String, String>> headers = new ArrayList<>();
                                    response.headers().forEach(header -> {
                                        if (!VOLATILE_HEADERS.contains(
                                                header.getKey().toLowerCase(java.util.Locale.ROOT))) {
                                            headers.add(Map.entry(header.getKey(), header.getValue()));
                                        }
                                    });
                                    return new Captured(
                                            response.statusCode(), List.copyOf(headers), received.getBytes());
                                }));
                        if (body.length == 0) {
                            outgoing.end();
                        } else {
                            outgoing.end(Buffer.buffer(body));
                        }
                        return result;
                    })
                    .onComplete(ar -> {
                        if (ar.succeeded()) {
                            captured.complete(ar.result());
                        } else {
                            captured.completeExceptionally(ar.cause());
                        }
                    });
            Duration wait = silent ? NO_RESPONSE_WINDOW : RESPONSE_TIMEOUT;
            try {
                return captured.get(wait.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException noResponse) {
                return null;
            }
        }

        private static JsonNode terminal(McpRecordingCompletedListener listener, Duration window)
                throws InterruptedException {
            if (!listener.arrivesWithin(1, window)) {
                return JsonNodeFactory.instance.nullNode();
            }
            McpRecordingCompletedListener.Completion completion =
                    listener.completions().getFirst();
            McpRequestTerminalEvent event = completion.event().terminal();
            ObjectNode terminal = JsonNodeFactory.instance.objectNode();
            terminal.put("outcome", event.outcome().name());
            terminal.put("errorType", event.errorType().name());
            terminal.put("status", event.httpStatus());
            if (event.protocolErrorCode() == null) {
                terminal.putNull("code");
            } else {
                terminal.put("code", event.protocolErrorCode());
            }
            terminal.put("transport", completion.event().transportOutcome().name());
            return terminal;
        }

        /** Returns the last JSON-RPC message of a JSON or SSE body, or {@code null} for an empty body. */
        private static @Nullable JsonNode lastMessage(byte[] body) {
            String text = new String(body, UTF_8);
            if (text.isBlank()) {
                return null;
            }
            if (!text.startsWith("event:") && !text.startsWith("data:")) {
                return parse(body);
            }
            String last = null;
            for (String line : text.split("\n")) {
                if (line.startsWith("data: ")) {
                    last = line.substring("data: ".length());
                }
            }
            return last == null ? null : parse(last.getBytes(UTF_8));
        }

        // --- Small utilities ---

        static JsonNode parse(byte[] json) {
            try {
                return MAPPER.readTree(json);
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }

        static @Nullable String text(JsonNode node, String field) {
            JsonNode value = node.get(field);
            return value == null || value.isNull() ? null : value.asText();
        }

        static String sha256(byte[] bytes) {
            try {
                return HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (NoSuchAlgorithmException unavailable) {
                throw new AssertionError("SHA-256 is required by the JDK", unavailable);
            }
        }

        private static List<String> lines(String resource) {
            try (InputStream stream = McpResponseCorpusTest.class.getResourceAsStream(resource)) {
                assertThat(stream).as("corpus resource %s", resource).isNotNull();
                return new String(stream.readAllBytes(), UTF_8)
                        .lines()
                        .filter(line -> !line.isBlank())
                        .toList();
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }
    }

    /**
     * Composes one real server per entry: the dispatcher, the router mount and an HTTP server on loopback,
     * exposing the fixed corpus tool set. Optional server settings select an interceptor that rejects, an
     * admission rate limiter, or a policy decision that fails.
     */
    static final class Servers {

        private Servers() {}

        static Corpus.Server start(
                Vertx vertx, Corpus.ServerOptions options, @Nullable JsonProfileCodec applicationProfile)
                throws Exception {
            McpServerConfig.McpServerConfigBuilder builder = McpServerConfig.builder()
                    .enabled(true)
                    .serverName("vertique-corpus")
                    .serverVersion("1.0");
            if (options.outputMaxBytes() != null) {
                builder.outputMaxBytes(options.outputMaxBytes());
            }
            if (options.ingressMaxTokens() != null) {
                builder.ingressMaxTokens(options.ingressMaxTokens());
            }
            if (options.toolsPageSize() != null) {
                builder.toolsPageSize(options.toolsPageSize());
            }
            if (options.rateLimit() != null) {
                builder.rateLimit(new McpRateLimitConfig(
                        Tools.RATE_LIMIT_POLICY,
                        RateLimitSubject.NONE,
                        AnonymousRateLimitPolicy.SHARED_BUCKET,
                        List.of()));
            }
            if (applicationProfile != null) {
                builder.jsonProfile(applicationProfile.id().value());
            }
            McpServerConfig config = builder.build();
            HttpConfig.HttpConfigBuilder httpBuilder = HttpConfig.builder().idleTimeoutSeconds(60);
            if (options.maxBodySize() != null) {
                httpBuilder.maxBodySize(options.maxBodySize());
            }
            HttpConfig httpConfig = httpBuilder.build();

            McpToolRuntimeFactory runtimeFactory = applicationProfile == null
                    ? McpToolRuntimeFactoryTestSupport.factory()
                    : McpToolRuntimeFactoryTestSupport.factory(
                            Set.of(applicationProfile), applicationProfile.id().value());
            McpToolRegistry registry = McpToolRegistry.build(Tools.all(runtimeFactory));

            RecordingSecurityRuntime securityRuntime = new RecordingSecurityRuntime();
            McpPolicyEnforcer policyEnforcer = spy(new McpPolicyEnforcer(new SecurityPolicyEnforcer(
                    Optional.empty(),
                    Optional.empty(),
                    Set.of(),
                    new SecurityEventEmitter(Set.of()),
                    NO_OP_CONTEXT_HOLDER,
                    securityRuntime,
                    Optional.empty(),
                    Resilience.create(vertx))));
            if ("fail".equals(options.policy())) {
                doReturn(Future.failedFuture(new IllegalStateException("policy infrastructure detail")))
                        .when(policyEnforcer)
                        .decide(any(McpToolDescriptor.class), any(SecurityContext.class));
            } else if ("throw".equals(options.policy())) {
                doThrow(new IllegalStateException("policy infrastructure detail"))
                        .when(policyEnforcer)
                        .decide(any(McpToolDescriptor.class), any(SecurityContext.class));
            }
            McpToolAdmission admission = options.rateLimit() == null
                    ? McpToolAdmission.noPolicy()
                    : McpToolAdmission.create(config, registry, Optional.of(rateLimiters(options.rateLimit())));
            Set<McpRequestInterceptor> interceptors =
                    "reject".equals(options.interceptor()) ? Set.of(new RejectingInterceptor()) : Set.of();

            McpRecordingCompletedListener listener = new McpRecordingCompletedListener();
            McpRequestDispatcher dispatcher = new McpRequestDispatcher(
                    config,
                    securityRuntime,
                    Set.of(),
                    Set.of(listener),
                    interceptors,
                    Set.of(),
                    httpConfig,
                    registry,
                    policyEnforcer,
                    admission,
                    NO_OP_CONTEXT_HOLDER,
                    new CorrelationContextFactory(Optional.empty()));
            McpRouterMount mount = new McpRouterMount(
                    config,
                    new McpServerConfigValidator(),
                    dispatcher,
                    Set.of(),
                    new IdentityResolutionMiddleware(
                            Set.of(new AnonymousIdentityResolver()),
                            Optional.of(new DefaultSecurityClaimMapper()),
                            new SecurityEventEmitter(Set.of()),
                            securityRuntime,
                            NO_OP_CONTEXT_HOLDER),
                    httpConfig,
                    registry);
            Router router = Router.router(vertx);
            router.route().handler(new RequestContextLifecycle());
            router.route(config.mountPath()).subRouter(await(mount.createRouter(vertx)));
            HttpServer server =
                    await(vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1"));
            return new Corpus.Server(server, server.actualPort(), listener);
        }

        /** A limiter whose admission is unavailable ({@code unavailable}) or over quota ({@code exceeded}). */
        private static RateLimiters rateLimiters(String mode) {
            RateLimitAdapterSupport support = mock(RateLimitAdapterSupport.class);
            RateLimiter limiter = mock(RateLimiter.class);
            RateLimiters runtime = mock(RateLimiters.class);
            when(runtime.adapterSupport()).thenReturn(support);
            when(support.limiter(Tools.RATE_LIMIT_POLICY)).thenReturn(limiter);
            when(limiter.capacity()).thenReturn(10L);
            when(support.subjectKey(any(), any(), any())).thenReturn(Optional.of(RateLimitKey.global()));
            if ("exceeded".equals(mode)) {
                when(limiter.acquire(any(RateLimitKey.class), anyLong()))
                        .thenReturn(Future.succeededFuture(new RateLimitDecision(
                                Tools.RATE_LIMIT_POLICY,
                                RateLimitOutcome.QUOTA_EXCEEDED,
                                RateLimitMode.LOCAL,
                                RateLimitAlgorithmType.TOKEN_BUCKET,
                                10L,
                                OptionalLong.of(0L),
                                Optional.of(Duration.ofSeconds(30)),
                                Optional.of(Duration.ofSeconds(30)),
                                Optional.empty())));
            } else {
                when(limiter.acquire(any(RateLimitKey.class), anyLong()))
                        .thenReturn(Future.failedFuture(new IllegalStateException("backend detail")));
            }
            return runtime;
        }

        private static <T> T await(Future<T> future) throws Exception {
            return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }

        /** Rejects every request before dispatch. */
        private static final class RejectingInterceptor implements McpRequestInterceptor {
            @Override
            public Future<Void> beforeRequest(McpRequestContext context) {
                return Future.failedFuture(new IllegalStateException("interceptor detail"));
            }
        }

        private static final ContextHolder NO_OP_CONTEXT_HOLDER = new ContextHolder() {
            @Override
            public <T> Optional<T> current(Class<T> type) {
                return Optional.empty();
            }

            @Override
            public <T extends ContextValue> Scope bind(Class<T> type, T value) {
                return () -> {};
            }
        };

        private static final class RecordingSecurityRuntime implements SecurityRuntime {
            private volatile SecurityContext bound;

            @Override
            public SecurityContext current() {
                return bound;
            }

            @Override
            public ContextHolder.Scope bindCurrent(SecurityContext context) {
                bound = context;
                return () -> {};
            }

            @Override
            public void clearCurrent() {
                bound = null;
            }

            @Override
            public jakarta.ws.rs.core.SecurityContext toJaxRs(SecurityContext context, boolean secure) {
                return null;
            }
        }

        private record AnonymousIdentityResolver() implements SecurityIdentityResolver {
            @Override
            public Future<Optional<SecurityIdentity>> resolve(SecurityIdentityResolutionContext context) {
                return Future.succeededFuture(Optional.of(SecurityIdentity.anonymous()));
            }
        }
    }

    /**
     * The fixed corpus tool set.
     *
     * <ul>
     *   <li>{@code corpus.reply}: hand-written, no output schema; the {@code shape} argument selects the reply.
     *   <li>{@code corpus.typed}: hand-written with an output schema requiring {@code name}.
     *   <li>{@code corpus.exponent}: hand-written; its input and output schemas carry {@code 1.0E-5}.
     *   <li>{@code corpus.capability}: hand-written; requires the {@code sampling} client capability.
     *   <li>{@code corpus.vertique.reply} and {@code corpus.strict.reply}: generated by the real annotation
     *       processor, declaring the {@code vertique} and {@code vertique-strict} profiles.
     * </ul>
     */
    static final class Tools {

        static final String RATE_LIMIT_POLICY = "corpus-policy";

        private static final String PROFILE_TOOLS_PACKAGE = "com.example.corpus";
        private static final ProcessorTestHarness.Result PROFILE_TOOLS = compileProfileTools();

        private Tools() {}

        static Set<McpToolInvoker> all(McpToolRuntimeFactory runtimeFactory) throws Exception {
            return Set.of(
                    new ReplyTool(),
                    new TypedTool(),
                    new ExponentTool(),
                    new CapabilityTool(),
                    profileTool("VertiqueProfileTools", runtimeFactory),
                    profileTool("StrictProfileTools", runtimeFactory));
        }

        private static ProcessorTestHarness.Result compileProfileTools() {
            JavaFileObject vertique = SourceFiles.inline(
                    PROFILE_TOOLS_PACKAGE + ".VertiqueProfileTools",
                    profileToolsSource("VertiqueProfileTools", "corpus.vertique.reply", "vertique"));
            JavaFileObject strict = SourceFiles.inline(
                    PROFILE_TOOLS_PACKAGE + ".StrictProfileTools",
                    profileToolsSource("StrictProfileTools", "corpus.strict.reply", "vertique-strict"));
            ProcessorTestHarness.Result result = ProcessorTestHarness.run(new McpToolProcessor(), vertique, strict);
            // The two tools answer identical bytes for finite values, so prove each invoker carries its own profile.
            result.assertSuccess()
                    .assertGeneratedSourceContains(
                            PROFILE_TOOLS_PACKAGE + ".VertiqueProfileTools_reply_McpToolInvoker",
                            "JsonProfileId.of(\"vertique\")")
                    .assertGeneratedSourceContains(
                            PROFILE_TOOLS_PACKAGE + ".StrictProfileTools_reply_McpToolInvoker",
                            "JsonProfileId.of(\"vertique-strict\")");
            return result;
        }

        private static String profileToolsSource(String className, String toolName, String profile) {
            return """
                    package com.example.corpus;

                    import dev.vertique.core.json.JsonProfile;
                    import dev.vertique.mcp.annotation.McpTool;
                    import dev.vertique.mcp.annotation.McpToolParam;
                    import dev.vertique.mcp.tool.McpContent;
                    import dev.vertique.mcp.tool.McpToolResult;
                    import io.vertx.core.Future;
                    import jakarta.inject.Inject;
                    import java.math.BigDecimal;
                    import java.util.List;
                    import java.util.Map;
                    import java.util.Optional;

                    public class CLASS_NAME {

                        @Inject
                        public CLASS_NAME() {}

                        public record Reply(String label, double value, Object untyped, BigDecimal amount) {}

                        @McpTool(name = "TOOL_NAME", description = "Answers the requested reply shape.")
                        @JsonProfile("PROFILE_ID")
                        public Future<McpToolResult<Reply>> reply(
                                @McpToolParam(name = "shape", description = "The reply shape.") String shape,
                                @McpToolParam(name = "amount", description = "A decimal echoed back.")
                                        Optional<BigDecimal> amount) {
                            BigDecimal echoed = amount.orElse(BigDecimal.ONE);
                            Reply plain = new Reply(shape, 0.5, Map.of("k", "v"), echoed);
                            return switch (shape) {
                                case "text" -> Future.succeededFuture(cast(McpToolResult.text("plain text")));
                                case "error" -> Future.succeededFuture(cast(McpToolResult.error("safe failure")));
                                case "structured" -> Future.succeededFuture(McpToolResult.structured(plain));
                                case "content" -> Future.succeededFuture(McpToolResult.content(
                                        List.of(new McpContent.Text("described"),
                                                new McpContent.Image("aGVsbG8=", "image/png")),
                                        plain));
                                case "error-content" -> Future.succeededFuture(McpToolResult.errorContent(
                                        List.of(new McpContent.Text("failed safely")), plain));
                                case "nan-double" -> Future.succeededFuture(McpToolResult.structured(
                                        new Reply(shape, Double.NaN, "finite", echoed)));
                                case "infinity-double" -> Future.succeededFuture(McpToolResult.structured(
                                        new Reply(shape, Double.POSITIVE_INFINITY, "finite", echoed)));
                                case "nan-untyped" -> Future.succeededFuture(McpToolResult.structured(
                                        new Reply(shape, 0.5, Double.NaN, echoed)));
                                case "infinity-untyped" -> Future.succeededFuture(McpToolResult.structured(
                                        new Reply(shape, 0.5, Double.POSITIVE_INFINITY, echoed)));
                                default -> Future.failedFuture(new IllegalStateException("handler detail"));
                            };
                        }

                        @SuppressWarnings({"unchecked", "rawtypes"})
                        private static McpToolResult<Reply> cast(McpToolResult<?> result) {
                            return (McpToolResult) result;
                        }
                    }
                    """.replace("CLASS_NAME", className)
                    .replace("TOOL_NAME", toolName)
                    .replace("PROFILE_ID", profile);
        }

        private static McpToolInvoker profileTool(String className, McpToolRuntimeFactory runtimeFactory)
                throws Exception {
            Class<?> toolsClass = PROFILE_TOOLS.loadGeneratedClass(PROFILE_TOOLS_PACKAGE + "." + className);
            Class<?> invokerClass =
                    PROFILE_TOOLS.loadGeneratedClass(PROFILE_TOOLS_PACKAGE + "." + className + "_reply_McpToolInvoker");
            Constructor<?> constructor = invokerClass.getDeclaredConstructor(
                    toolsClass, McpToolRuntimeFactory.class, InputObjectProcessor.class, Optional.class);
            constructor.setAccessible(true);
            return (McpToolInvoker) constructor.newInstance(
                    toolsClass.getDeclaredConstructor().newInstance(),
                    runtimeFactory,
                    InputObjectProcessor.createDefault(
                            canonicalizer -> {
                                throw new IllegalArgumentException("no canonicalizer " + canonicalizer);
                            },
                            sanitizer -> {
                                throw new IllegalArgumentException("no sanitizer " + sanitizer);
                            }),
                    Optional.empty());
        }

        private static McpToolDescriptor toolDescriptor(
                String name, String inputSchema, @Nullable String outputSchema) {
            return new McpToolDescriptor(
                    name,
                    null,
                    "Corpus tool " + name + ".",
                    new McpToolAnnotations(true, false, true, false),
                    inputSchema,
                    outputSchema,
                    new McpToolAccess(McpAccessMode.PERMIT_ALL, List.of(), null));
        }

        /** A prepared call answering one fixed future. */
        private static McpPreparedToolCall answering(Map<String, Object> arguments, Future<McpToolResult<?>> answer) {
            return new McpPreparedToolCall() {
                @Override
                public Map<String, Object> normalizedArguments() {
                    return arguments;
                }

                @Override
                public Future<McpToolResult<?>> invoke() {
                    return answer;
                }
            };
        }

        /**
         * The hand-written reply tool. Arguments: {@code shape} selects the reply, {@code size} sizes a padded
         * text or structured reply, {@code value} is echoed as structured content, and {@code progress} reports
         * one progress notification before the reply.
         */
        private static final class ReplyTool implements McpToolInvoker {
            private static final McpToolDescriptor DESCRIPTOR =
                    toolDescriptor("corpus.reply", "{\"type\":\"object\"}", null);

            @Override
            public McpToolDescriptor descriptor() {
                return DESCRIPTOR;
            }

            @Override
            public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
                String shape = String.valueOf(arguments.getOrDefault("shape", "text"));
                if ("throw".equals(shape)) {
                    throw new IllegalStateException("prepare detail");
                }
                Future<McpToolResult<?>> reply = Future.succeededFuture().compose(ignored -> reply(shape, arguments));
                if (Boolean.TRUE.equals(arguments.get("progress"))) {
                    reply = cancellation
                            .progressReporter()
                            .report(1, 2.0, "half")
                            .compose(ignored -> reply(shape, arguments));
                }
                return answering(arguments, reply);
            }

            private static Future<McpToolResult<?>> reply(String shape, Map<String, Object> arguments) {
                int size = arguments.get("size") instanceof Number number ? number.intValue() : 0;
                McpContent.Image image = new McpContent.Image("aGVsbG8=", "image/png");
                McpContent.Audio audio = new McpContent.Audio("UklGRg==", "audio/wav");
                McpContent.ResourceLink link = new McpContent.ResourceLink(
                        "file:///corpus/readme.txt", "readme", "Readme", "The readme.", "text/plain");
                McpContent.EmbeddedResource textResource = new McpContent.EmbeddedResource(
                        new McpContent.TextResource("file:///corpus/note.txt", "text/plain", "note"));
                McpContent.EmbeddedResource blobResource = new McpContent.EmbeddedResource(
                        new McpContent.BlobResource("file:///corpus/blob.bin", "application/octet-stream", "AAE="));
                return switch (shape) {
                    case "text" -> Future.succeededFuture(McpToolResult.text("hello"));
                    case "text-unicode" -> Future.succeededFuture(McpToolResult.text("héllo \"quoted\" ☃ 😀"));
                    case "text-size" -> Future.succeededFuture(McpToolResult.text("x".repeat(size)));
                    case "error" -> Future.succeededFuture(McpToolResult.error("safe failure"));
                    case "echo" -> Future.succeededFuture(McpToolResult.structured(arguments.get("value")));
                    case "structured-size" ->
                        Future.succeededFuture(McpToolResult.structured(Map.of("payload", "x".repeat(size))));
                    case "content-text" ->
                        Future.succeededFuture(McpToolResult.content(List.of(new McpContent.Text("only text"))));
                    case "content-image" -> Future.succeededFuture(McpToolResult.content(List.of(image)));
                    case "content-audio" -> Future.succeededFuture(McpToolResult.content(List.of(audio)));
                    case "content-resource-link" -> Future.succeededFuture(McpToolResult.content(List.of(link)));
                    case "content-embedded-text" ->
                        Future.succeededFuture(McpToolResult.content(List.of(textResource)));
                    case "content-embedded-blob" ->
                        Future.succeededFuture(McpToolResult.content(List.of(blobResource)));
                    case "content-all" ->
                        Future.succeededFuture(McpToolResult.content(
                                List.of(new McpContent.Text("all"), image, audio, link, textResource, blobResource)));
                    case "content-image-structured" ->
                        Future.succeededFuture(McpToolResult.content(List.of(image), Map.of("k", "v")));
                    case "content-text-structured" ->
                        Future.succeededFuture(
                                McpToolResult.content(List.of(new McpContent.Text("own text")), Map.of("k", "v")));
                    case "error-content" ->
                        Future.succeededFuture(McpToolResult.errorContent(List.of(new McpContent.Text("bad"), image)));
                    case "error-content-structured" ->
                        Future.succeededFuture(
                                McpToolResult.errorContent(List.of(new McpContent.Text("bad")), Map.of("k", "v")));
                    case "null-result" -> Future.succeededFuture(null);
                    case "fail" -> Future.failedFuture(new IllegalStateException("handler detail"));
                    case "fail-too-many-requests" ->
                        Future.failedFuture(new TooManyRequestsException("handler detail", Duration.ofMillis(2500)));
                    case "fail-rate-limit-unavailable" ->
                        Future.failedFuture(new RateLimitUnavailableException(new RateLimitDecision(
                                "corpus",
                                RateLimitOutcome.BACKEND_FAILURE_CLOSED,
                                RateLimitMode.LOCAL,
                                RateLimitAlgorithmType.TOKEN_BUCKET,
                                1,
                                OptionalLong.empty(),
                                Optional.empty(),
                                Optional.empty(),
                                Optional.of(RateLimitFailureCode.UNAVAILABLE))));
                    case "fail-timeout" ->
                        Future.failedFuture(new ResilienceTimeoutException("corpus:" + "0".repeat(64), 100));
                    case "fail-circuit-open" ->
                        Future.failedFuture(
                                new CircuitOpenException("corpus:" + "0".repeat(64), "corpus:" + "0".repeat(64)));
                    default -> Future.failedFuture(new IllegalArgumentException("unknown corpus shape"));
                };
            }
        }

        /** A hand-written tool with an output schema requiring a string {@code name}. */
        private static final class TypedTool implements McpToolInvoker {
            private static final McpToolDescriptor DESCRIPTOR = toolDescriptor(
                    "corpus.typed",
                    "{\"type\":\"object\"}",
                    "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}");

            @Override
            public McpToolDescriptor descriptor() {
                return DESCRIPTOR;
            }

            @Override
            public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
                Object structured =
                        "invalid".equals(arguments.get("shape")) ? Map.of("other", "x") : Map.of("name", "Ada");
                return answering(arguments, Future.succeededFuture(McpToolResult.structured(structured)));
            }
        }

        /** A hand-written tool whose input and output schemas carry the exponent-form float {@code 1.0E-5}. */
        private static final class ExponentTool implements McpToolInvoker {
            private static final McpToolDescriptor DESCRIPTOR = toolDescriptor(
                    "corpus.exponent",
                    "{\"type\":\"object\",\"properties\":{\"ratio\":{\"type\":\"number\",\"minimum\":1.0E-5}}}",
                    "{\"type\":\"object\",\"properties\":{\"ratio\":{\"type\":\"number\",\"maximum\":1.0E-5}}}");

            @Override
            public McpToolDescriptor descriptor() {
                return DESCRIPTOR;
            }

            @Override
            public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
                Map<String, Object> structured = new LinkedHashMap<>();
                structured.put("ratio", new BigDecimal("0.00001"));
                return answering(arguments, Future.succeededFuture(McpToolResult.structured(structured)));
            }
        }

        /** A hand-written tool requiring the {@code sampling} client capability. */
        private static final class CapabilityTool implements McpToolInvoker {
            private static final McpToolDescriptor DESCRIPTOR =
                    toolDescriptor("corpus.capability", "{\"type\":\"object\"}", null);

            @Override
            public McpToolDescriptor descriptor() {
                return DESCRIPTOR;
            }

            @Override
            public Set<String> requiredClientCapabilities() {
                return Set.of("sampling");
            }

            @Override
            public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
                return answering(arguments, Future.succeededFuture(McpToolResult.text("sampled")));
            }
        }
    }
}
