// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.codegen.mcp.McpToolProcessor;
import dev.vertique.codegen.test.ProcessorTestHarness;
import dev.vertique.codegen.test.fixtures.SourceFiles;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.ContextValue;
import dev.vertique.correlation.CorrelationContextFactory;
import dev.vertique.mcp.server.runtime.McpToolRuntimeFactory;
import dev.vertique.mcp.server.runtime.McpToolRuntimeFactoryTestSupport;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.resilience.Resilience;
import dev.vertique.rest.core.config.HttpConfig;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
import dev.vertique.rest.core.security.SecurityRuntime;
import dev.vertique.rest.security.DefaultSecurityClaimMapper;
import dev.vertique.rest.security.IdentityResolutionMiddleware;
import dev.vertique.rest.security.SecurityPolicyEnforcer;
import dev.vertique.sanitization.processing.InputObjectProcessor;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.resolver.SecurityIdentityResolutionContext;
import dev.vertique.security.resolver.SecurityIdentityResolver;
import dev.vertique.security.runtime.events.SecurityEventEmitter;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import java.lang.reflect.Constructor;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.tools.JavaFileObject;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Proves a generated tool whose parameters carry the real {@code @DecimalString}: the published input schema says
 * string in decimal format at every annotated position, a string argument is accepted and read exactly, and a JSON
 * number at an annotated position is rejected as invalid tool arguments. The tool is produced by the real
 * annotation processor from a real {@code @McpTool} source, as in {@link McpGeneratedHelloToolIT}.
 */
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class McpGeneratedDecimalStringToolIT {

    private static final String REQUEST_PATH = "/mcp/";
    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String SSE_PREFIX = "event: message\ndata: ";

    private final Vertx vertx = Vertx.vertx();

    private DecimalFixture fixture;
    private HttpServer server;
    private HttpClient rawClient;
    private WebClient client;

    @BeforeEach
    void startServer() throws Exception {
        fixture = DecimalFixture.start(vertx);
        server = fixture.server();
        rawClient = vertx.createHttpClient();
        client = WebClient.wrap(rawClient);
    }

    @AfterEach
    void tearDown() throws Exception {
        CompletableFuture<Void> closed = new CompletableFuture<>();
        Future<Void> serverClose = server != null ? server.close() : Future.succeededFuture();
        Future<Void> clientClose = rawClient != null ? rawClient.close() : Future.succeededFuture();
        Future.join(serverClose, clientClose).onComplete(joined -> vertx.close().onComplete(vertxResult -> {
            Throwable failure = joined.failed() ? joined.cause() : vertxResult.cause();
            if (failure != null) {
                closed.completeExceptionally(failure);
            } else {
                closed.complete(null);
            }
        }));
        closed.get(10, TimeUnit.SECONDS);
        fixture = null;
        server = null;
        rawClient = null;
        client = null;
    }

    @Test
    @DisplayName("shouldPublishAStringSchemaAtEveryAnnotatedPosition")
    void shouldPublishAStringSchemaAtEveryAnnotatedPosition() throws Exception {
        // Given a running server whose generated tool has @DecimalString BigDecimal and List<BigDecimal> parameters
        // When tools/list is read
        HttpResponse<Buffer> list = await(post("tools/list", "tools/list").sendBuffer(listBody()));

        // Then the amount and each parts item are the decimal-string fragment, never a number
        assertThat(list.statusCode()).isEqualTo(200);
        JsonObject tool = new JsonObject(list.bodyAsString())
                .getJsonObject("result")
                .getJsonArray("tools")
                .getJsonObject(0);
        JsonObject properties = tool.getJsonObject("inputSchema").getJsonObject("properties");
        JsonObject amount = properties.getJsonObject("amount");
        JsonObject items = properties.getJsonObject("parts").getJsonObject("items");
        SoftAssertions softly = new SoftAssertions();
        for (Map.Entry<String, JsonObject> position :
                Map.of("amount", amount, "parts.items", items).entrySet()) {
            softly.assertThat(position.getValue().getString("type"))
                    .as("%s type", position.getKey())
                    .isEqualTo("string");
            softly.assertThat(position.getValue().getString("format"))
                    .as("%s format", position.getKey())
                    .isEqualTo("decimal");
        }
        softly.assertAll();
    }

    @Test
    @DisplayName("shouldAcceptStringArgumentsAndReadThemExactly")
    void shouldAcceptStringArgumentsAndReadThemExactly() throws Exception {
        // Given the running server
        // When the tool is called with decimal strings
        HttpResponse<Buffer> call = await(post("tools/call", DecimalFixture.TOOL_NAME)
                .sendBuffer(callBody("{\"amount\":\"12.50\",\"parts\":[\"1.10\"]}")));

        // Then the call succeeds and the tool saw exactly new BigDecimal("12.50") and ["1.10"]
        assertThat(call.statusCode()).isEqualTo(200);
        JsonObject result = sseResult(call.bodyAsString());
        assertThat(result.getBoolean("isError")).isFalse();
        assertThat(text(result)).isEqualTo("amount=12.50;parts=[1.10]");
    }

    @Test
    @DisplayName("shouldRejectANumberAtAnAnnotatedPosition")
    void shouldRejectANumberAtAnAnnotatedPosition() throws Exception {
        // Given the running server
        // When the tool is called with a JSON number for the scalar, for the list item, and for both
        for (String arguments : List.of(
                "{\"amount\":12.50,\"parts\":[\"1.10\"]}",
                "{\"amount\":\"12.50\",\"parts\":[1.10]}",
                "{\"amount\":12.50,\"parts\":[1.10]}")) {
            HttpResponse<Buffer> call =
                    await(post("tools/call", DecimalFixture.TOOL_NAME).sendBuffer(callBody(arguments)));

            // Then each is rejected as invalid tool arguments and the tool never ran
            assertThat(call.statusCode()).as(arguments).isEqualTo(200);
            JsonObject result = sseResult(call.bodyAsString());
            assertThat(result.getBoolean("isError")).as(arguments).isTrue();
            assertThat(text(result)).as(arguments).startsWith("Invalid tool arguments");
        }
    }

    // --- Wire helpers ---

    private HttpRequest<Buffer> post(String negotiatedMethod, String negotiatedName) {
        return client.post(fixture.port(), "127.0.0.1", REQUEST_PATH)
                .putHeader("content-type", "application/json")
                .putHeader("MCP-Protocol-Version", PROTOCOL_VERSION)
                .putHeader("Mcp-Method", negotiatedMethod)
                .putHeader("Mcp-Name", negotiatedName);
    }

    private static Buffer listBody() {
        return new JsonObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "tools/list")
                .put("params", meta())
                .toBuffer();
    }

    /** A tools/call body whose raw arguments text is kept verbatim, so a number stays a number. */
    private static Buffer callBody(String rawArguments) {
        return Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"_meta\":"
                + meta().getJsonObject("_meta").encode() + ",\"name\":\"" + DecimalFixture.TOOL_NAME
                + "\",\"arguments\":" + rawArguments + "}}");
    }

    private static JsonObject meta() {
        return new JsonObject()
                .put(
                        "_meta",
                        new JsonObject()
                                .put("io.modelcontextprotocol/protocolVersion", PROTOCOL_VERSION)
                                .put("io.modelcontextprotocol/clientCapabilities", new JsonObject()));
    }

    private static JsonObject sseResult(String rawBody) {
        assertThat(rawBody).startsWith(SSE_PREFIX);
        return new JsonObject(rawBody.substring(SSE_PREFIX.length()).stripTrailing()).getJsonObject("result");
    }

    private static String text(JsonObject result) {
        return result.getJsonArray("content").getJsonObject(0).getString("text");
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    // --- Framework wiring (as McpGeneratedHelloToolITFixture) ---

    private static final class DecimalFixture {

        static final String TOOL_PACKAGE = "com.example.decimal";
        static final String TOOL_NAME = "decimal.total";
        static final String TOOLS_SOURCE_FQN = TOOL_PACKAGE + ".DecimalTools";
        static final String INVOKER_FQN = TOOL_PACKAGE + ".DecimalTools_total_McpToolInvoker";

        private static final String SERVER_NAME = "vertique-test";
        private static final String SERVER_VERSION = "1.0";

        private final ProcessorTestHarness.Result result;
        private final HttpServer server;
        private final int port;

        /**
         * Compiles the real {@code DecimalTools} source with the real {@link McpToolProcessor} and starts
         * one composed server.
         *
         * @param vertx the owning Vert.x instance
         * @throws Exception if compilation, class loading, or server startup fails
         */
        private DecimalFixture(Vertx vertx) throws Exception {
            JavaFileObject source = SourceFiles.inline(TOOLS_SOURCE_FQN, """
                    package com.example.decimal;

                    import dev.vertique.json.DecimalString;
                    import dev.vertique.mcp.annotation.McpTool;
                    import dev.vertique.mcp.annotation.McpToolParam;
                    import io.vertx.core.Future;
                    import jakarta.inject.Inject;
                    import java.math.BigDecimal;
                    import java.util.List;

                    public class DecimalTools {

                        @Inject
                        public DecimalTools() {}

                        @McpTool(name = "decimal.total", description = "Echoes decimal amounts.")
                        public Future<String> total(
                                @McpToolParam(name = "amount", description = "The amount.")
                                @DecimalString BigDecimal amount,
                                @McpToolParam(name = "parts", description = "The parts.")
                                @DecimalString List<BigDecimal> parts) {
                            return Future.succeededFuture("amount=" + amount + ";parts=" + parts);
                        }
                    }
                    """);
            this.result = ProcessorTestHarness.run(new McpToolProcessor(), source);
            result.assertSuccess();

            Set<McpToolInvoker> invokers = Set.of(loadInvoker());

            McpServerConfig config = McpServerConfig.builder()
                    .enabled(true)
                    .serverName(SERVER_NAME)
                    .serverVersion(SERVER_VERSION)
                    .build();
            McpToolRegistry registry = McpToolRegistry.build(invokers);
            RecordingSecurityRuntime securityRuntime = new RecordingSecurityRuntime();
            McpPolicyEnforcer policyEnforcer = new McpPolicyEnforcer(new SecurityPolicyEnforcer(
                    Optional.empty(),
                    Optional.empty(),
                    Set.of(),
                    new SecurityEventEmitter(Set.of()),
                    NO_OP_CONTEXT_HOLDER,
                    securityRuntime,
                    Optional.empty(),
                    Resilience.create(vertx)));
            HttpConfig httpConfig = HttpConfig.builder().idleTimeoutSeconds(60).build();

            McpRouterMount mount = new McpRouterMount(
                    config,
                    new McpServerConfigValidator(),
                    new McpRequestDispatcher(
                            config,
                            securityRuntime,
                            Set.of(),
                            Set.of(),
                            Set.of(),
                            Set.of(),
                            httpConfig,
                            registry,
                            policyEnforcer,
                            NO_OP_CONTEXT_HOLDER,
                            new CorrelationContextFactory(Optional.empty())),
                    Set.of(),
                    identityResolution(securityRuntime),
                    httpConfig,
                    registry);
            Router router = Router.router(vertx);
            router.route().handler(new RequestContextLifecycle());
            router.route(config.mountPath()).subRouter(await(mount.createRouter(vertx)));
            this.server = await(vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1"));
            this.port = server.actualPort();
        }

        /**
         * Compiles and starts the fixture.
         *
         * @param vertx the owning Vert.x instance
         * @return the started fixture
         * @throws Exception if compilation, class loading, or server startup fails
         */
        static DecimalFixture start(Vertx vertx) throws Exception {
            return new DecimalFixture(vertx);
        }

        HttpServer server() {
            return server;
        }

        int port() {
            return port;
        }

        /** The raw {@code compile-testing} result, exposed so the test can independently assert on it. */
        ProcessorTestHarness.Result result() {
            return result;
        }

        /**
         * Loads the generated {@code DecimalTools} bean and its generated invoker, and constructs the
         * invoker through its generated {@code @Inject} constructor: the tool bean, a real
         * {@link McpToolRuntimeFactory}, and a real (policy-free) {@link InputObjectProcessor} — {@code
         * DecimalTools.greet()} is zero-argument, so neither resolver function is ever actually invoked.
         */
        private McpToolInvoker loadInvoker() throws Exception {
            Class<?> toolsClass = result.loadGeneratedClass(TOOLS_SOURCE_FQN);
            Class<?> invokerClass = result.loadGeneratedClass(INVOKER_FQN);
            Object toolsInstance = toolsClass.getDeclaredConstructor().newInstance();
            Constructor<?> invokerConstructor = invokerClass.getDeclaredConstructor(
                    toolsClass, McpToolRuntimeFactory.class, InputObjectProcessor.class, Optional.class);
            invokerConstructor.setAccessible(true);
            return (McpToolInvoker) invokerConstructor.newInstance(
                    toolsInstance,
                    McpToolRuntimeFactoryTestSupport.factory(),
                    InputObjectProcessor.createDefault(
                            canonicalizerType -> {
                                throw new IllegalArgumentException("unresolvable canonicalizer " + canonicalizerType);
                            },
                            sanitizerType -> {
                                throw new IllegalArgumentException("unresolvable sanitizer " + sanitizerType);
                            }),
                    Optional.empty());
        }

        private static IdentityResolutionMiddleware identityResolution(SecurityRuntime securityRuntime) {
            return new IdentityResolutionMiddleware(
                    Set.of(new AnonymousIdentityResolver()),
                    Optional.of(new DefaultSecurityClaimMapper()),
                    new SecurityEventEmitter(Set.of()),
                    securityRuntime,
                    NO_OP_CONTEXT_HOLDER);
        }

        private static <T> T await(Future<T> future) throws Exception {
            return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }

        /** Resolves the canonical anonymous identity: no authentication scheme is configured. */
        private record AnonymousIdentityResolver() implements SecurityIdentityResolver {

            @Override
            public Future<Optional<SecurityIdentity>> resolve(SecurityIdentityResolutionContext context) {
                if (context.evidence().isEmpty()) {
                    return Future.succeededFuture(Optional.of(SecurityIdentity.anonymous()));
                }
                Object subject = context.evidence().get(0).safeAttributes().get("sub");
                return Future.succeededFuture(Optional.of(SecurityIdentity.user(
                        new PrincipalRef(PrincipalType.USER, String.valueOf(subject), Map.of()))));
            }
        }

        /** A {@link ContextHolder} that resolves nothing and discards every binding. */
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

        /** A {@link SecurityRuntime} that records the bound {@link SecurityContext} without asserting on it. */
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
    }
}
