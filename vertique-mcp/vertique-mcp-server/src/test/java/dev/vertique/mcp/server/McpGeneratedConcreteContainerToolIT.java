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
import io.vertx.core.json.JsonArray;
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
 * Proves a generated tool whose parameters are concrete collection and map types ({@code ArrayList}, {@code
 * LinkedHashSet}, {@code Deque}, {@code TreeMap}, {@code EnumMap}): the published input schema describes each like its
 * interface form, the tool's JSON profile binds each argument to the declared class, an unknown enum map key is
 * rejected as invalid tool arguments, and concrete map results publish the same output schema as a {@code Map} result
 * and return their structured content. The tools are produced by the real annotation processor from a real {@code @McpTool} source, as in
 * {@link McpGeneratedHelloToolIT}.
 */
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class McpGeneratedConcreteContainerToolIT {

    private static final String REQUEST_PATH = "/mcp/";
    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String SSE_PREFIX = "event: message\ndata: ";

    private final Vertx vertx = Vertx.vertx();

    private ContainerFixture fixture;
    private HttpServer server;
    private HttpClient rawClient;
    private WebClient client;

    @BeforeEach
    void startServer() throws Exception {
        fixture = ContainerFixture.start(vertx);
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
    @DisplayName("shouldDescribeEachConcreteContainerLikeItsInterfaceForm")
    void shouldDescribeEachConcreteContainerLikeItsInterfaceForm() throws Exception {
        // Given a running server publishing a tool with concrete container parameters and a twin tool declaring the
        // matching interface forms (List, Set, Collection, Map) under the same names
        // When tools/list is read
        HttpResponse<Buffer> list = await(post("tools/list", "tools/list").sendBuffer(listBody()));

        // Then every concrete parameter's schema equals its interface twin's, and the twins are the expected shapes
        assertThat(list.statusCode()).isEqualTo(200);
        JsonObject concrete = tool(list, ContainerFixture.DESCRIBE_TOOL)
                .getJsonObject("inputSchema")
                .getJsonObject("properties");
        JsonObject twins = tool(list, ContainerFixture.TWINS_TOOL)
                .getJsonObject("inputSchema")
                .getJsonObject("properties");
        SoftAssertions softly = new SoftAssertions();
        for (String name : List.of("tags", "ids", "steps", "scores", "labels", "prices")) {
            softly.assertThat(concrete.getJsonObject(name))
                    .as("%s schema", name)
                    .isEqualTo(twins.getJsonObject(name));
        }
        softly.assertThat(withoutDescription(concrete, "tags"))
                .isEqualTo(new JsonObject("{\"type\":\"array\",\"items\":{\"type\":\"string\"}}"));
        softly.assertThat(withoutDescription(concrete, "scores"))
                .isEqualTo(new JsonObject("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"integer\"}}"));
        softly.assertThat(withoutDescription(concrete, "labels"))
                .isEqualTo(new JsonObject("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"}}"));
        JsonObject priceItems = concrete.getJsonObject("prices").getJsonObject("items");
        softly.assertThat(priceItems.getString("type")).as("prices items type").isEqualTo("string");
        softly.assertThat(priceItems.getString("format"))
                .as("prices items format")
                .isEqualTo("decimal");
        softly.assertAll();
    }

    @Test
    @DisplayName("shouldBindEachArgumentToItsDeclaredConcreteType")
    void shouldBindEachArgumentToItsDeclaredConcreteType() throws Exception {
        // Given the running server
        // When the tool is called with an argument for every concrete container parameter
        HttpResponse<Buffer> call = await(post("tools/call", ContainerFixture.DESCRIBE_TOOL)
                .sendBuffer(callBody(
                        ContainerFixture.DESCRIBE_TOOL,
                        "{\"tags\":[\"b\",\"a\"],\"ids\":[3,1,3],\"steps\":[\"first\",\"last\"],"
                                + "\"scores\":{\"z\":1,\"a\":2},\"labels\":{\"HIGH\":\"h\",\"LOW\":\"l\"},"
                                + "\"prices\":[\"1.10\"]}")));

        // Then the call succeeds and the tool saw each argument as its declared class
        assertThat(call.statusCode()).isEqualTo(200);
        JsonObject result = sseResult(call.bodyAsString());
        assertThat(result.getBoolean("isError")).as(result.encode()).isFalse();
        assertThat(text(result))
                .isEqualTo("tags=ArrayList[b, a];ids=LinkedHashSet[3, 1];steps.first=first;"
                        + "scores=TreeMap{a=2, z=1};labels=EnumMap{LOW=l, HIGH=h};prices=ArrayList[1.10]");
    }

    @Test
    @DisplayName("shouldRejectAnUnknownEnumMapKeyAsInvalidToolArguments")
    void shouldRejectAnUnknownEnumMapKeyAsInvalidToolArguments() throws Exception {
        // Given the running server
        // When the EnumMap argument names a key that is not a constant of the enum
        HttpResponse<Buffer> call = await(post("tools/call", ContainerFixture.DESCRIBE_TOOL)
                .sendBuffer(callBody(
                        ContainerFixture.DESCRIBE_TOOL,
                        "{\"tags\":[],\"ids\":[],\"steps\":[],\"scores\":{},\"labels\":{\"MEDIUM\":\"m\"},"
                                + "\"prices\":[]}")));

        // Then it is rejected as invalid tool arguments and the tool never ran
        assertThat(call.statusCode()).isEqualTo(200);
        JsonObject result = sseResult(call.bodyAsString());
        assertThat(result.getBoolean("isError")).as(result.encode()).isTrue();
        assertThat(text(result)).startsWith("Invalid tool arguments");
    }

    @Test
    @DisplayName("shouldPublishAndReturnConcreteMapResults")
    void shouldPublishAndReturnConcreteMapResults() throws Exception {
        // Given a running server whose tools return a TreeMap, an EnumMap, and (the twin) a Map
        // When tools/list is read and the TreeMap and EnumMap tools are called
        HttpResponse<Buffer> list = await(post("tools/list", "tools/list").sendBuffer(listBody()));
        HttpResponse<Buffer> tally = await(post("tools/call", ContainerFixture.TALLY_TOOL)
                .sendBuffer(callBody(ContainerFixture.TALLY_TOOL, "{\"words\":[\"b\",\"a\",\"b\"]}")));
        HttpResponse<Buffer> levels = await(post("tools/call", ContainerFixture.LEVELS_TOOL)
                .sendBuffer(callBody(ContainerFixture.LEVELS_TOOL, "{\"seen\":[\"HIGH\",\"LOW\",\"HIGH\"]}")));

        // Then both output schemas equal the Map twin's object schema and each call returns its map
        JsonObject mapOutput = tool(list, ContainerFixture.TWINS_TOOL).getJsonObject("outputSchema");
        assertThat(mapOutput.getString("type")).isEqualTo("object");
        assertThat(tool(list, ContainerFixture.TALLY_TOOL).getJsonObject("outputSchema"))
                .isEqualTo(mapOutput);
        assertThat(tool(list, ContainerFixture.LEVELS_TOOL).getJsonObject("outputSchema"))
                .isEqualTo(mapOutput);
        assertStructuredContent(tally, Map.of("a", 1, "b", 2));
        assertStructuredContent(levels, Map.of("LOW", 1, "HIGH", 2));
    }

    private static void assertStructuredContent(HttpResponse<Buffer> call, Map<String, Object> expected) {
        assertThat(call.statusCode()).isEqualTo(200);
        JsonObject result = sseResult(call.bodyAsString());
        assertThat(result.getBoolean("isError")).as(result.encode()).isFalse();
        assertThat(result.getJsonObject("structuredContent").getMap()).isEqualTo(expected);
    }

    // --- Wire helpers ---

    private HttpRequest<Buffer> post(String negotiatedMethod, String negotiatedName) {
        return client.post(fixture.port(), "127.0.0.1", REQUEST_PATH)
                .putHeader("content-type", "application/json")
                .putHeader("MCP-Protocol-Version", PROTOCOL_VERSION)
                .putHeader("Mcp-Method", negotiatedMethod)
                .putHeader("Mcp-Name", negotiatedName);
    }

    private static JsonObject tool(HttpResponse<Buffer> list, String name) {
        JsonArray tools =
                new JsonObject(list.bodyAsString()).getJsonObject("result").getJsonArray("tools");
        for (int i = 0; i < tools.size(); i++) {
            if (name.equals(tools.getJsonObject(i).getString("name"))) {
                return tools.getJsonObject(i);
            }
        }
        throw new AssertionError("tools/list does not publish " + name + ": " + tools);
    }

    private static JsonObject withoutDescription(JsonObject properties, String name) {
        JsonObject schema = properties.getJsonObject(name).copy();
        schema.remove("description");
        return schema;
    }

    private static Buffer listBody() {
        return new JsonObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "tools/list")
                .put("params", meta())
                .toBuffer();
    }

    /** A tools/call body whose raw arguments text is kept verbatim. */
    private static Buffer callBody(String toolName, String rawArguments) {
        return Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"_meta\":"
                + meta().getJsonObject("_meta").encode() + ",\"name\":\"" + toolName + "\",\"arguments\":"
                + rawArguments + "}}");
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

    private static final class ContainerFixture {

        static final String TOOL_PACKAGE = "com.example.containers";
        static final String DESCRIBE_TOOL = "containers.describe";
        static final String TALLY_TOOL = "containers.tally";
        static final String LEVELS_TOOL = "containers.levels";
        static final String TWINS_TOOL = "containers.twins";
        static final String TOOLS_SOURCE_FQN = TOOL_PACKAGE + ".ContainerTools";
        static final String LEVEL_SOURCE_FQN = TOOL_PACKAGE + ".Level";
        static final String DESCRIBE_INVOKER_FQN = TOOL_PACKAGE + ".ContainerTools_describe_McpToolInvoker";
        static final String TALLY_INVOKER_FQN = TOOL_PACKAGE + ".ContainerTools_tally_McpToolInvoker";
        static final String LEVELS_INVOKER_FQN = TOOL_PACKAGE + ".ContainerTools_levels_McpToolInvoker";
        static final String TWINS_INVOKER_FQN = TOOL_PACKAGE + ".ContainerTools_twins_McpToolInvoker";

        private static final String SERVER_NAME = "vertique-test";
        private static final String SERVER_VERSION = "1.0";

        private final ProcessorTestHarness.Result result;
        private final HttpServer server;
        private final int port;

        /**
         * Compiles the real {@code ContainerTools} source with the real {@link McpToolProcessor} and starts
         * one composed server publishing both of its tools.
         *
         * @param vertx the owning Vert.x instance
         * @throws Exception if compilation, class loading, or server startup fails
         */
        private ContainerFixture(Vertx vertx) throws Exception {
            JavaFileObject level = SourceFiles.inline(LEVEL_SOURCE_FQN, """
                    package com.example.containers;

                    public enum Level { LOW, HIGH }
                    """);
            JavaFileObject source = SourceFiles.inline(TOOLS_SOURCE_FQN, """
                    package com.example.containers;

                    import dev.vertique.json.DecimalString;
                    import dev.vertique.mcp.annotation.McpTool;
                    import dev.vertique.mcp.annotation.McpToolParam;
                    import io.vertx.core.Future;
                    import jakarta.inject.Inject;
                    import java.math.BigDecimal;
                    import java.util.ArrayList;
                    import java.util.Collection;
                    import java.util.Deque;
                    import java.util.EnumMap;
                    import java.util.LinkedHashSet;
                    import java.util.List;
                    import java.util.Map;
                    import java.util.Set;
                    import java.util.TreeMap;

                    public class ContainerTools {

                        @Inject
                        public ContainerTools() {}

                        @McpTool(name = "containers.describe", description = "Describes concrete containers.")
                        public Future<String> describe(
                                @McpToolParam(name = "tags", description = "The tags.") ArrayList<String> tags,
                                @McpToolParam(name = "ids", description = "The ids.") LinkedHashSet<Integer> ids,
                                @McpToolParam(name = "steps", description = "The steps.") Deque<String> steps,
                                @McpToolParam(name = "scores", description = "The scores.")
                                TreeMap<String, Integer> scores,
                                @McpToolParam(name = "labels", description = "The labels.")
                                EnumMap<Level, String> labels,
                                @McpToolParam(name = "prices", description = "The prices.")
                                @DecimalString ArrayList<BigDecimal> prices) {
                            return Future.succeededFuture(
                                    "tags=" + tags.getClass().getSimpleName() + tags
                                            + ";ids=" + ids.getClass().getSimpleName() + ids
                                            + ";steps.first=" + steps.peekFirst()
                                            + ";scores=" + scores.getClass().getSimpleName() + scores
                                            + ";labels=" + labels.getClass().getSimpleName() + labels
                                            + ";prices=" + prices.getClass().getSimpleName() + prices);
                        }

                        @McpTool(name = "containers.tally", description = "Counts each word.")
                        public Future<TreeMap<String, Integer>> tally(
                                @McpToolParam(name = "words", description = "The words.") ArrayList<String> words) {
                            TreeMap<String, Integer> counts = new TreeMap<>();
                            words.forEach(word -> counts.merge(word, 1, Integer::sum));
                            return Future.succeededFuture(counts);
                        }

                        @McpTool(name = "containers.levels", description = "Counts each level.")
                        public Future<EnumMap<Level, Integer>> levels(
                                @McpToolParam(name = "seen", description = "The levels seen.") ArrayList<Level> seen) {
                            EnumMap<Level, Integer> counts = new EnumMap<>(Level.class);
                            seen.forEach(level -> counts.merge(level, 1, Integer::sum));
                            return Future.succeededFuture(counts);
                        }

                        @McpTool(name = "containers.twins", description = "The interface forms of describe.")
                        public Future<Map<Level, Integer>> twins(
                                @McpToolParam(name = "tags", description = "The tags.") List<String> tags,
                                @McpToolParam(name = "ids", description = "The ids.") Set<Integer> ids,
                                @McpToolParam(name = "steps", description = "The steps.") Collection<String> steps,
                                @McpToolParam(name = "scores", description = "The scores.")
                                Map<String, Integer> scores,
                                @McpToolParam(name = "labels", description = "The labels.")
                                Map<Level, String> labels,
                                @McpToolParam(name = "prices", description = "The prices.")
                                @DecimalString List<BigDecimal> prices) {
                            return Future.succeededFuture(Map.of());
                        }
                    }
                    """);
            this.result = ProcessorTestHarness.run(new McpToolProcessor(), level, source);
            result.assertSuccess();

            Set<McpToolInvoker> invokers = Set.of(
                    loadInvoker(DESCRIBE_INVOKER_FQN),
                    loadInvoker(TALLY_INVOKER_FQN),
                    loadInvoker(LEVELS_INVOKER_FQN),
                    loadInvoker(TWINS_INVOKER_FQN));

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
        static ContainerFixture start(Vertx vertx) throws Exception {
            return new ContainerFixture(vertx);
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
         * Loads the generated {@code ContainerTools} bean and one of its generated invokers, and constructs the
         * invoker through its generated {@code @Inject} constructor: the tool bean, a real
         * {@link McpToolRuntimeFactory}, and a real (policy-free) {@link InputObjectProcessor}.
         *
         * @param invokerFqn the generated invoker to load
         */
        private McpToolInvoker loadInvoker(String invokerFqn) throws Exception {
            Class<?> toolsClass = result.loadGeneratedClass(TOOLS_SOURCE_FQN);
            Class<?> invokerClass = result.loadGeneratedClass(invokerFqn);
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
