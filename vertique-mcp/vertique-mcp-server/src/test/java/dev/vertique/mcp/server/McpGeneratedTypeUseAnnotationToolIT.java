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
 * Proves that a type-use constraint inside an {@code @McpTool} parameter type reaches both input checks: the processor
 * carries {@code List<@NotBlank String>} and {@code List<@Past LocalDate>} onto the generated input carrier's component
 * types, so the published input schema constrains each item where it can, and Bean Validation (stage 4) enforces what
 * the schema cannot express. The tool is produced by the real annotation processor from a real {@code @McpTool}
 * source, as in {@link McpGeneratedHelloToolIT}.
 */
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class McpGeneratedTypeUseAnnotationToolIT {

    private static final String REQUEST_PATH = "/mcp/";
    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String SSE_PREFIX = "event: message\ndata: ";
    private static final String SCHEMA_MESSAGE = "Invalid tool arguments: schema validation failed";
    private static final String BEAN_VALIDATION_MESSAGE = "Invalid tool arguments: constraint validation failed";

    private final Vertx vertx = Vertx.vertx();

    private TypeUseFixture fixture;
    private HttpServer server;
    private HttpClient rawClient;
    private WebClient client;

    @BeforeEach
    void startServer() throws Exception {
        fixture = TypeUseFixture.start(vertx);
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
    @DisplayName("shouldPublishTheItemConstraintInTheInputSchema")
    void shouldPublishTheItemConstraintInTheInputSchema() throws Exception {
        // Given a running server whose generated tool declares List<@NotBlank String> names and List<@Past LocalDate>
        // dates
        // When tools/list is read
        HttpResponse<Buffer> list = await(post("tools/list", "tools/list").sendBuffer(listBody()));

        // Then the item schema of names carries the length the constraint implies, and dates, whose constraint the
        // schema cannot express, keeps a plain date item
        assertThat(list.statusCode()).isEqualTo(200);
        JsonObject properties = new JsonObject(list.bodyAsString())
                .getJsonObject("result")
                .getJsonArray("tools")
                .getJsonObject(0)
                .getJsonObject("inputSchema")
                .getJsonObject("properties");
        assertThat(properties.getJsonObject("names").getJsonObject("items").getMap())
                .containsExactlyInAnyOrderEntriesOf(Map.of("type", "string", "minLength", 1));
        assertThat(properties.getJsonObject("dates").getJsonObject("items").getMap())
                .containsExactlyInAnyOrderEntriesOf(Map.of("type", "string", "format", "date"));
    }

    @Test
    @DisplayName("shouldRejectAnEmptyItemInSchemaValidation")
    void shouldRejectAnEmptyItemInSchemaValidation() throws Exception {
        // Given the running server
        // When the tool is called with an empty string among the names
        JsonObject result = call("{\"names\":[\"ada\",\"\"],\"dates\":[\"2000-01-01\"]}");

        // Then the published item schema rejects it
        assertThat(result.getBoolean("isError")).isTrue();
        assertThat(text(result)).isEqualTo(SCHEMA_MESSAGE);
    }

    @Test
    @DisplayName("shouldRejectAWhitespaceItemInBeanValidation")
    void shouldRejectAWhitespaceItemInBeanValidation() throws Exception {
        // Given the running server
        // When the tool is called with a whitespace-only name, which the item schema's minimum length accepts
        JsonObject result = call("{\"names\":[\"ada\",\"  \"],\"dates\":[\"2000-01-01\"]}");

        // Then Bean Validation rejects it through the @NotBlank carried onto the item type
        assertThat(result.getBoolean("isError")).isTrue();
        assertThat(text(result)).isEqualTo(BEAN_VALIDATION_MESSAGE);
    }

    @Test
    @DisplayName("shouldRejectAFutureDateItemInBeanValidation")
    void shouldRejectAFutureDateItemInBeanValidation() throws Exception {
        // Given the running server
        // When the tool is called with a future date among the dates
        JsonObject result = call("{\"names\":[\"ada\"],\"dates\":[\"2000-01-01\",\"2999-01-01\"]}");

        // Then Bean Validation rejects it through the @Past carried onto the item type
        assertThat(result.getBoolean("isError")).isTrue();
        assertThat(text(result)).isEqualTo(BEAN_VALIDATION_MESSAGE);
    }

    @Test
    @DisplayName("shouldCallTheToolWithValidItems")
    void shouldCallTheToolWithValidItems() throws Exception {
        // Given the running server
        // When the tool is called with a non-blank name and a past date
        JsonObject result = call("{\"names\":[\"ada\"],\"dates\":[\"2000-01-01\"]}");

        // Then the handler runs
        assertThat(result.getBoolean("isError")).isFalse();
        assertThat(text(result)).isEqualTo("names=1;dates=1");
    }

    private JsonObject call(String rawArguments) throws Exception {
        HttpResponse<Buffer> response =
                await(post("tools/call", TypeUseFixture.TOOL_NAME).sendBuffer(callBody(rawArguments)));
        assertThat(response.statusCode()).isEqualTo(200);
        return sseResult(response.bodyAsString());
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
                + meta().getJsonObject("_meta").encode() + ",\"name\":\"" + TypeUseFixture.TOOL_NAME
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

    private static final class TypeUseFixture {

        static final String TOOL_PACKAGE = "com.example.typeuse";
        static final String TOOL_NAME = "typeuse.check";
        static final String TOOLS_SOURCE_FQN = TOOL_PACKAGE + ".TypeUseTools";
        static final String INVOKER_FQN = TOOL_PACKAGE + ".TypeUseTools_check_McpToolInvoker";

        private static final String SERVER_NAME = "vertique-test";
        private static final String SERVER_VERSION = "1.0";

        private final ProcessorTestHarness.Result result;
        private final HttpServer server;
        private final int port;

        /**
         * Compiles the real {@code TypeUseTools} source with the real {@link McpToolProcessor} and starts
         * one composed server.
         *
         * @param vertx the owning Vert.x instance
         * @throws Exception if compilation, class loading, or server startup fails
         */
        private TypeUseFixture(Vertx vertx) throws Exception {
            JavaFileObject source = SourceFiles.inline(TOOLS_SOURCE_FQN, """
                    package com.example.typeuse;

                    import dev.vertique.mcp.annotation.McpTool;
                    import dev.vertique.mcp.annotation.McpToolParam;
                    import io.vertx.core.Future;
                    import jakarta.inject.Inject;
                    import jakarta.validation.constraints.NotBlank;
                    import jakarta.validation.constraints.Past;
                    import java.time.LocalDate;
                    import java.util.List;

                    public class TypeUseTools {

                        @Inject
                        public TypeUseTools() {}

                        @McpTool(name = "typeuse.check", description = "Counts its names and dates.")
                        public Future<String> check(
                                @McpToolParam(name = "names", description = "Names.") List<@NotBlank String> names,
                                @McpToolParam(name = "dates", description = "Past dates.") List<@Past LocalDate> dates) {
                            return Future.succeededFuture("names=" + names.size() + ";dates=" + dates.size());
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
        static TypeUseFixture start(Vertx vertx) throws Exception {
            return new TypeUseFixture(vertx);
        }

        HttpServer server() {
            return server;
        }

        int port() {
            return port;
        }

        /**
         * Loads the generated {@code TypeUseTools} bean and its generated invoker, and constructs the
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
