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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Proves that a Jackson annotation declared on an {@code @McpTool} parameter reaches argument binding: the processor
 * copies it onto the generated input carrier, so the tool's JSON profile applies it when it materializes the arguments.
 * The fixture has two {@code LocalDate} parameters, one carrying {@code @JsonFormat(pattern = "yyyy-dd-MM")} and one
 * without it. The same schema-valid argument binds to a different date at each. The tool is produced by the real
 * annotation processor from a real {@code @McpTool} source, as in {@link McpGeneratedHelloToolIT}.
 */
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class McpGeneratedCopiedAnnotationToolIT {

    private static final String REQUEST_PATH = "/mcp/";
    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String SSE_PREFIX = "event: message\ndata: ";

    private final Vertx vertx = Vertx.vertx();

    private CopiedAnnotationFixture fixture;
    private HttpServer server;
    private HttpClient rawClient;
    private WebClient client;

    @BeforeEach
    void startServer() throws Exception {
        fixture = CopiedAnnotationFixture.start(vertx);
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
    @DisplayName("shouldPublishTheToolWithBothParameters")
    void shouldPublishTheToolWithBothParameters() throws Exception {
        // Given a running server whose generated tool copies @JsonFormat onto its carrier
        // When tools/list is read
        HttpResponse<Buffer> list = await(post("tools/list", "tools/list").sendBuffer(listBody()));

        // Then the tool is published with both parameters as strings
        assertThat(list.statusCode()).isEqualTo(200);
        JsonObject properties = new JsonObject(list.bodyAsString())
                .getJsonObject("result")
                .getJsonArray("tools")
                .getJsonObject(0)
                .getJsonObject("inputSchema")
                .getJsonObject("properties");
        assertThat(properties.fieldNames()).containsExactlyInAnyOrder("formatted", "plain");
        assertThat(properties.getJsonObject("formatted").getString("type")).isEqualTo("string");
        assertThat(properties.getJsonObject("plain").getString("type")).isEqualTo("string");
    }

    @Test
    @DisplayName("shouldBindTheAnnotatedParameterWithItsDeclaredPattern")
    void shouldBindTheAnnotatedParameterWithItsDeclaredPattern() throws Exception {
        // Given the running server
        // When the tool is called with the same date text for both parameters
        HttpResponse<Buffer> call = await(post("tools/call", CopiedAnnotationFixture.TOOL_NAME)
                .sendBuffer(callBody("{\"formatted\":\"2026-11-05\",\"plain\":\"2026-11-05\"}")));

        // Then the annotated parameter is read with its year-day-month pattern and the other as an ISO date
        assertThat(call.statusCode()).isEqualTo(200);
        JsonObject result = sseResult(call.bodyAsString());
        assertThat(result.getBoolean("isError")).isFalse();
        assertThat(text(result)).isEqualTo("formatted=2026-05-11;plain=2026-11-05");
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
                + meta().getJsonObject("_meta").encode() + ",\"name\":\"" + CopiedAnnotationFixture.TOOL_NAME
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

    private static final class CopiedAnnotationFixture {

        static final String TOOL_PACKAGE = "com.example.copied";
        static final String TOOL_NAME = "copied.echo";
        static final String TOOLS_SOURCE_FQN = TOOL_PACKAGE + ".CopiedTools";
        static final String INVOKER_FQN = TOOL_PACKAGE + ".CopiedTools_echo_McpToolInvoker";

        private static final String SERVER_NAME = "vertique-test";
        private static final String SERVER_VERSION = "1.0";

        private final ProcessorTestHarness.Result result;
        private final HttpServer server;
        private final int port;

        /**
         * Compiles the real {@code CopiedTools} source with the real {@link McpToolProcessor} and starts
         * one composed server.
         *
         * @param vertx the owning Vert.x instance
         * @throws Exception if compilation, class loading, or server startup fails
         */
        private CopiedAnnotationFixture(Vertx vertx) throws Exception {
            JavaFileObject source = SourceFiles.inline(TOOLS_SOURCE_FQN, """
                    package com.example.copied;

                    import com.fasterxml.jackson.annotation.JsonFormat;
                    import dev.vertique.mcp.annotation.McpTool;
                    import dev.vertique.mcp.annotation.McpToolParam;
                    import io.vertx.core.Future;
                    import jakarta.inject.Inject;
                    import java.time.LocalDate;

                    public class CopiedTools {

                        @Inject
                        public CopiedTools() {}

                        @McpTool(name = "copied.echo", description = "Echoes its date arguments.")
                        public Future<String> echo(
                                @McpToolParam(name = "formatted", description = "A date written year-day-month.")
                                @JsonFormat(pattern = "yyyy-dd-MM") LocalDate formatted,
                                @McpToolParam(name = "plain", description = "An ISO date.") LocalDate plain) {
                            return Future.succeededFuture("formatted=" + formatted + ";plain=" + plain);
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
        static CopiedAnnotationFixture start(Vertx vertx) throws Exception {
            return new CopiedAnnotationFixture(vertx);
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
         * Loads the generated {@code CopiedTools} bean and its generated invoker, and constructs the
         * invoker through its generated {@code @Inject} constructor: the tool bean, a real
         * {@link McpToolRuntimeFactory}, and a real (policy-free) {@link InputObjectProcessor}. The tool declares no input policy, so neither
         * resolver function is ever invoked.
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
