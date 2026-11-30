// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.ContextValue;
import dev.vertique.core.input.InputFieldNameResolver;
import dev.vertique.core.input.InputLocation;
import dev.vertique.core.input.InputValueContext;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.ProcessJsonCodec;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.correlation.CorrelationContextFactory;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.JsonReadLimits;
import dev.vertique.json.ProtocolJsonProfiles;
import dev.vertique.mcp.tool.McpAccessMode;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpPreparedToolCall;
import dev.vertique.mcp.tool.McpToolAccess;
import dev.vertique.mcp.tool.McpToolAnnotations;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.mcp.tool.McpToolResult;
import dev.vertique.resilience.Resilience;
import dev.vertique.rest.core.config.HttpConfig;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
import dev.vertique.rest.core.security.SecurityRuntime;
import dev.vertique.rest.security.DefaultSecurityClaimMapper;
import dev.vertique.rest.security.IdentityResolutionMiddleware;
import dev.vertique.rest.security.SecurityPolicyEnforcer;
import dev.vertique.sanitization.Canonicalize;
import dev.vertique.sanitization.Canonicalizer;
import dev.vertique.sanitization.Sanitize;
import dev.vertique.sanitization.Sanitizer;
import dev.vertique.sanitization.processing.EffectiveInputPolicies;
import dev.vertique.sanitization.processing.InputObjectProcessor;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.resolver.SecurityIdentityResolutionContext;
import dev.vertique.security.resolver.SecurityIdentityResolver;
import dev.vertique.security.runtime.events.SecurityEventEmitter;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.Json;
import io.vertx.core.json.jackson.VertxModule;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.json.schema.JsonSchema;
import io.vertx.json.schema.JsonSchemaOptions;
import io.vertx.json.schema.OutputUnit;
import io.vertx.json.schema.Validator;
import jakarta.annotation.Nullable;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

/**
 * Pins how MCP reads a request body: the strict syntax rules, the decimal scale bound, the nesting depth, the
 * request id forms, the shape of the values a tool receives, and the values the official params validator
 * receives.
 *
 * <p>Most cases post raw bytes through the real router and HTTP server and observe the wire answer and what a
 * recording tool received. The response text is read with plain string matching, so neither the process JSON
 * codec nor any parser in this test shapes an observation. Some cases need a narrower seam: the params handed to
 * the official schema validator are captured where the validator receives them, and the request reader is driven
 * directly for what the router cannot show on its own: a decode that overflows the stack (no request body makes
 * the real decode do that on demand), the read limits it derives from the MCP settings, and its document cap,
 * which the HTTP body limit would otherwise answer first.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class McpRequestReaderTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String RECORD_TOOL = "reader.record";
    private static final String PROCESS_TOOL = "reader.process";
    private static final int PARSE_ERROR = -32700;
    private static final int INVALID_REQUEST = -32600;

    private static Vertx vertx;
    private static Fixture fixture;

    @BeforeAll
    static void startServer() throws Exception {
        vertx = Vertx.vertx();
        fixture = Fixture.start(vertx);
    }

    @AfterAll
    static void stopServer() throws Exception {
        try {
            if (fixture != null) {
                fixture.close();
            }
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @BeforeEach
    void forgetEarlierCalls() {
        fixture.recordTool().reset();
        fixture.processTool().reset();
    }

    @Nested
    @DisplayName("decimal scale bound")
    class DecimalScaleBound {

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"1e-1001", "1e1001", "1e+1001", "1e-9999"})
        @DisplayName("a decimal whose scale is beyond 1,000 is a parse error and reaches no tool")
        void shouldRejectADecimalBeyondTheScaleBound(String decimal) throws Exception {
            // Given: a valid tools/call whose argument is a decimal with a scale beyond 1,000.
            byte[] body = toolsCall(1, RECORD_TOOL, "{\"x\":" + decimal + "}");

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: HTTP 400, error -32700 with a null id, and the tool is never prepared.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(400);
            assertThat(answer.errorCode()).as(answer.toString()).isEqualTo(PARSE_ERROR);
            assertThat(answer.idLiteral()).as(answer.toString()).isEqualTo("null");
            assertThat(fixture.recordTool().prepareCount()).isZero();
        }

        @Test
        @DisplayName("a decimal beyond the scale bound nested inside an argument array is a parse error")
        void shouldRejectANestedDecimalBeyondTheScaleBound() throws Exception {
            // Given: the out-of-bound decimal two containers below the arguments object.
            byte[] body = toolsCall(1, RECORD_TOOL, "{\"rows\":[{\"x\":1e-1001}]}");

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: the bound applies at any position, not only to a top-level argument.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(400);
            assertThat(answer.errorCode()).as(answer.toString()).isEqualTo(PARSE_ERROR);
            assertThat(fixture.recordTool().prepareCount()).isZero();
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"1e-1000", "1e1000", "1e+1000"})
        @DisplayName("a decimal whose scale is exactly 1,000 reaches the tool as its exact BigDecimal")
        void shouldAcceptADecimalAtTheScaleBound(String decimal) throws Exception {
            // Given: a valid tools/call whose argument is a decimal with a scale magnitude of exactly 1,000.
            byte[] body = toolsCall(1, RECORD_TOOL, "{\"x\":" + decimal + "}");

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: the call succeeds and the tool receives the BigDecimal of the text, scale included.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(200);
            assertThat(answer.errorCode()).as(answer.toString()).isNull();
            assertThat(fixture.recordTool().prepareCount()).isEqualTo(1);
            assertThat(fixture.recordTool().lastArguments().get("x"))
                    .isInstanceOf(BigDecimal.class)
                    .isEqualTo(new BigDecimal(decimal));
        }
    }

    @Nested
    @DisplayName("strict syntax")
    class StrictSyntax {

        @Test
        @DisplayName("a body that is not valid UTF-8 is a parse error with a null id")
        void shouldRejectInvalidUtf8() throws Exception {
            // Given: a valid tools/call whose argument string carries the overlong encoding C0 AF of '/'.
            byte[] prefix = (toolsCallText(1, RECORD_TOOL, "{\"s\":\"a")).getBytes(UTF_8);
            byte[] suffix = "\"}}}".getBytes(UTF_8);
            byte[] body = new byte[prefix.length + 2 + suffix.length];
            System.arraycopy(prefix, 0, body, 0, prefix.length);
            body[prefix.length] = (byte) 0xC0;
            body[prefix.length + 1] = (byte) 0xAF;
            System.arraycopy(suffix, 0, body, prefix.length + 2, suffix.length);

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: HTTP 400, -32700, null id, no tool call.
            assertParseError(answer);
        }

        @Test
        @DisplayName("a second value after the request object is a parse error with a null id")
        void shouldRejectTrailingTokens() throws Exception {
            // Given: a valid tools/call followed by another JSON value.
            byte[] body = (toolsCallText(1, RECORD_TOOL, "{}") + "{}").getBytes(UTF_8);

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: HTTP 400, -32700, null id, no tool call.
            assertParseError(answer);
        }

        @Test
        @DisplayName("a repeated object key is a parse error with a null id")
        void shouldRejectRepeatedKeys() throws Exception {
            // Given: a tools/call whose arguments object names the same key twice.
            byte[] body = toolsCall(1, RECORD_TOOL, "{\"k\":1,\"k\":2}");

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: HTTP 400, -32700, null id, no tool call.
            assertParseError(answer);
        }

        @Test
        @DisplayName("a bare number whose exponent overflows is a parse error, not an invalid request")
        void shouldRejectABareNumberWithAnOverflowingExponent() throws Exception {
            // Given: a whole body that is one number whose exponent is beyond the int range.
            byte[] body = "1e99999999999".getBytes(UTF_8);

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: the decode fails before the shape check, so HTTP 400, -32700, null id, no tool call.
            assertParseError(answer);
        }

        private void assertParseError(Answer answer) {
            assertThat(answer.status()).as(answer.toString()).isEqualTo(400);
            assertThat(answer.errorCode()).as(answer.toString()).isEqualTo(PARSE_ERROR);
            assertThat(answer.idLiteral()).as(answer.toString()).isEqualTo("null");
            assertThat(fixture.recordTool().prepareCount()).isZero();
        }
    }

    @Nested
    @DisplayName("envelope shape and ids")
    class EnvelopeShape {

        @ParameterizedTest(name = "{0}")
        @ValueSource(
                strings = {"[]", "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}]", "42", "\"text\"", "null"
                })
        @DisplayName("a body that is not a JSON object is an invalid request with a null id")
        void shouldRejectANonObjectBody(String bodyText) throws Exception {
            // Given: a well-formed JSON body that is an array, a scalar or null.
            byte[] body = bodyText.getBytes(UTF_8);

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: HTTP 400, -32600, null id.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(400);
            assertThat(answer.errorCode()).as(answer.toString()).isEqualTo(INVALID_REQUEST);
            assertThat(answer.idLiteral()).as(answer.toString()).isEqualTo("null");
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"\"req-1\"", "7", "-7", "9007199254740993", "123456789012345678901234567890"})
        @DisplayName("a string or integer id is echoed exactly as written")
        void shouldEchoTheIdUnchanged(String idLiteral) throws Exception {
            // Given: a valid tools/call carrying a string, int, long or 30-digit integer id.
            byte[] body = toolsCallWithIdLiteral(idLiteral, RECORD_TOOL, "{}");

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: the response carries the same id text, so no integer is rounded or retyped.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(200);
            assertThat(answer.idLiteral()).as(answer.toString()).isEqualTo(idLiteral);
        }
    }

    @Nested
    @DisplayName("nesting depth")
    class NestingDepth {

        @Test
        @DisplayName("a body nested 1,000 levels deep is accepted through the router")
        void shouldAcceptDepthOneThousand() throws Exception {
            // Given: the request object, params and arguments (3 levels) around 997 nested arrays.
            byte[] body = toolsCall(1, RECORD_TOOL, "{\"deep\":" + "[".repeat(997) + "]".repeat(997) + "}");

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: the call succeeds and the tool receives it.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(200);
            assertThat(answer.errorCode()).as(answer.toString()).isNull();
            assertThat(fixture.recordTool().prepareCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("a body nested 1,001 levels deep is a parse error")
        void shouldRejectDepthOneThousandAndOne() throws Exception {
            // Given: one more nested array than the accepted case.
            byte[] body = toolsCall(1, RECORD_TOOL, "{\"deep\":" + "[".repeat(998) + "]".repeat(998) + "}");

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: HTTP 400, -32700, null id, no tool call.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(400);
            assertThat(answer.errorCode()).as(answer.toString()).isEqualTo(PARSE_ERROR);
            assertThat(answer.idLiteral()).as(answer.toString()).isEqualTo("null");
            assertThat(fixture.recordTool().prepareCount()).isZero();
        }
    }

    @Nested
    @DisplayName("argument values at the tool")
    class ArgumentValues {

        @Test
        @DisplayName("a nested object arrives as a Map, a nested array as a List, and a nested string is processed")
        void shouldDeliverPlainContainersAndProcessNestedStrings() throws Exception {
            // Given: arguments holding a nested object with a string to canonicalize and sanitize, and an array.
            byte[] body = toolsCall(1, PROCESS_TOOL, "{\"profile\":{\"label\":\"  <Ada>  \"},\"tags\":[\"x\",\"y\"]}");

            // When: it is posted through the router to a tool that runs input processing at PAYLOAD.
            Answer answer = fixture.post(body, PROCESS_TOOL);

            // Then: the tool received plain Map and List containers with the values as sent.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(200);
            ProcessTool tool = fixture.processTool();
            assertThat(tool.prepareCount()).isEqualTo(1);
            Map<String, Object> received = tool.lastArguments();
            assertThat(received.get("profile")).isInstanceOf(Map.class).isEqualTo(Map.of("label", "  <Ada>  "));
            assertThat(received.get("tags")).isInstanceOf(List.class).isEqualTo(List.of("x", "y"));

            // And: the nested string was canonicalized, then sanitized, both at PAYLOAD on its nested path.
            assertThat(tool.lastProcessed().get("profile")).isEqualTo(Map.of("label", "&lt;Ada&gt;"));
            assertThat(tool.canonicalized()).containsExactly(new Seen(InputLocation.PAYLOAD, "profile.label"));
            assertThat(tool.sanitized()).containsExactly(new Seen(InputLocation.PAYLOAD, "profile.label"));
        }

        @Test
        @DisplayName("a decimal argument reaches the tool as the BigDecimal of the text's exact scale")
        void shouldDeliverExactDecimals() throws Exception {
            // Given: decimal arguments written in exponent form and with trailing zeros.
            byte[] body = toolsCall(1, RECORD_TOOL, "{\"n\":1e-5,\"m\":0.1000}");

            // When: it is posted through the router.
            Answer answer = fixture.post(body, RECORD_TOOL);

            // Then: each decimal keeps the exact value and scale of its text.
            assertThat(answer.status()).as(answer.toString()).isEqualTo(200);
            assertExactDecimals(fixture.recordTool().lastArguments());
        }

        @Test
        @DisplayName("a decimal argument keeps its exact scale under a lax process codec")
        void shouldDeliverExactDecimalsUnderALaxProcessCodec() throws Exception {
            // Given: a lax process codec that reads floats as Double, installed before a server is composed.
            ProcessJsonCodec processCodec = installedProcessCodec();
            JsonProfileCodec previous = VertiqueJson.profile().isPresent() ? processCodec.current() : null;
            JsonProfileId previousId = processCodec.current().id();
            processCodec.swap(processCodec.validate(LAX_DOUBLE_FLOATS, null));
            Fixture laxFixture = null;
            try {
                Object probe = Json.CODEC.fromString("{\"n\":1e-5}", Map.class).get("n");
                assertThat(probe)
                        .as(
                                "the lax process codec reads a float as Double, so a decode through it would lose the scale")
                        .isInstanceOf(Double.class);
                laxFixture = Fixture.start(vertx);

                // When: the decimal arguments are posted through that server.
                Answer answer = laxFixture.post(toolsCall(1, RECORD_TOOL, "{\"n\":1e-5,\"m\":0.1000}"), RECORD_TOOL);

                // Then: the tool still receives the exact BigDecimals.
                assertThat(answer.status()).as(answer.toString()).isEqualTo(200);
                assertExactDecimals(laxFixture.recordTool().lastArguments());
            } finally {
                try {
                    if (laxFixture != null) {
                        laxFixture.close();
                    }
                } finally {
                    if (previous == null) {
                        processCodec.reset();
                    } else {
                        processCodec.swap(processCodec.validate(previous, null));
                    }
                    assertThat(processCodec.current().id())
                            .as("the process codec runs the profile it ran before this test")
                            .isEqualTo(previousId);
                }
            }
        }

        private void assertExactDecimals(Map<String, Object> arguments) {
            assertThat(arguments.get("n")).isInstanceOf(BigDecimal.class).isEqualTo(new BigDecimal("1e-5"));
            assertThat(((BigDecimal) arguments.get("n")).scale()).isEqualTo(5);
            assertThat(arguments.get("m")).isInstanceOf(BigDecimal.class).isEqualTo(new BigDecimal("0.1000"));
            assertThat(((BigDecimal) arguments.get("m")).scale()).isEqualTo(4);
        }
    }

    @Nested
    @DisplayName("official params validator input")
    class ProtocolValidatorInput {

        /**
         * The recorded values the official params validator receives for each JSON literal. Each leaf is checked
         * at the top level of params, inside a nested object and inside an array.
         */
        private static final List<Leaf> LEAVES = List.of(
                new Leaf("decimal", "0.1000", new BigDecimal("0.1000")),
                new Leaf("fraction", "1.5", new BigDecimal("1.5")),
                new Leaf("smallExponent", "1e-5", new BigDecimal("0.00001")),
                new Leaf("scaleOneThousand", "1e-1000", new BigDecimal("1E-1000")),
                new Leaf("negativeScaleOneThousand", "1e1000", new BigDecimal("1E+1000")),
                new Leaf("int", "7", 7),
                new Leaf("long", "9007199254740993", 9_007_199_254_740_993L),
                new Leaf(
                        "bigInteger",
                        "123456789012345678901234567890",
                        new BigInteger("123456789012345678901234567890")),
                new Leaf("string", "\"s\"", "s"),
                new Leaf("boolean", "true", Boolean.TRUE),
                new Leaf("null", "null", null));

        @Test
        @DisplayName(
                "params reach the validator as plain values: exact BigDecimal, Integer, Long, BigInteger, Map, List")
        void shouldHandTheValidatorThePlainValueTree() {
            // Given: params carrying every recorded leaf at the top level, in a nested object and in an array.
            String leaves = LEAVES.stream()
                    .map(leaf -> "\"" + leaf.name() + "\":" + leaf.json())
                    .collect(Collectors.joining(","));
            String items = LEAVES.stream().map(Leaf::json).collect(Collectors.joining(","));
            String paramsJson = "{" + leaves + ",\"nested\":{" + leaves + "},\"list\":[" + items + "]}";

            // When: the params are converted for the official params validator.
            Object converted = validatorInput(paramsJson);

            // Then: the validator receives exactly the recorded plain value tree.
            Map<String, Object> expectedLeaves = new LinkedHashMap<>();
            List<Object> expectedItems = new ArrayList<>();
            for (Leaf leaf : LEAVES) {
                expectedLeaves.put(leaf.name(), leaf.expected());
                expectedItems.add(leaf.expected());
            }
            Map<String, Object> expected = new LinkedHashMap<>(expectedLeaves);
            expected.put("nested", expectedLeaves);
            expected.put("list", expectedItems);
            assertThat(converted).isInstanceOf(Map.class).isEqualTo(expected);

            // And: each leaf has the recorded class in every position (equality alone hides Integer versus Long).
            Map<?, ?> top = (Map<?, ?>) converted;
            assertThat(top.get("nested")).isInstanceOf(Map.class);
            assertThat(top.get("list")).isInstanceOf(List.class);
            Map<?, ?> nested = (Map<?, ?>) top.get("nested");
            List<?> list = (List<?>) top.get("list");
            for (int index = 0; index < LEAVES.size(); index++) {
                Leaf leaf = LEAVES.get(index);
                assertLeaf("params." + leaf.name(), top.get(leaf.name()), leaf.expected());
                assertLeaf("params.nested." + leaf.name(), nested.get(leaf.name()), leaf.expected());
                assertLeaf("params.list[" + index + "]", list.get(index), leaf.expected());
            }
        }

        private static void assertLeaf(String path, @Nullable Object actual, @Nullable Object expected) {
            if (expected == null) {
                assertThat(actual).as(path).isNull();
            } else {
                assertThat(actual)
                        .as(path)
                        .isExactlyInstanceOf(expected.getClass())
                        .isEqualTo(expected);
            }
        }

        /**
         * The one conversion seam of this check: decodes {@code paramsJson} as a request body is decoded and
         * returns the value the official params validator receives from {@link McpProtocolSchemaValidator#isValid}.
         * The compiled validators are replaced by one that records its argument, so the captured value is exactly
         * what the production conversion hands over.
         */
        private static Object validatorInput(String paramsJson) {
            List<Object> received = new CopyOnWriteArrayList<>();
            Validator recording = mock(Validator.class, invocation -> {
                if ("validate".equals(invocation.getMethod().getName())) {
                    received.add(invocation.getArgument(0));
                    OutputUnit valid = mock(OutputUnit.class);
                    when(valid.getValid()).thenReturn(true);
                    return valid;
                }
                return RETURNS_DEFAULTS.answer(invocation);
            });
            McpProtocolSchemaValidator validator;
            try (MockedStatic<Validator> compiled = mockStatic(Validator.class)) {
                compiled.when(() -> Validator.create(any(JsonSchema.class), any(JsonSchemaOptions.class)))
                        .thenReturn(recording);
                validator = new McpProtocolSchemaValidator();
            }
            McpProtocolCodec.Decoded decoded = new McpRequestReader(
                            ProtocolJsonProfiles.request(McpRequestReader.limits(
                                    HttpConfig.builder().build().maxBodySize(),
                                    McpServerConfig.defaults().ingressMaxTokens())))
                    .read(paramsJson.getBytes(UTF_8));
            assertThat(decoded.isError()).as("the params text decodes").isFalse();

            validator.isValid("tools/call", decoded.envelope());

            assertThat(received).as("the validator received the params once").hasSize(1);
            return received.getFirst();
        }

        /** One recorded leaf: its member name, its JSON literal and the value the validator receives. */
        private record Leaf(
                String name, String json, @Nullable Object expected) {}
    }

    @Nested
    @DisplayName("request reader")
    class ReaderUnit {

        @Test
        @DisplayName(
                "MCP reads requests with depth 1,000, number 1,000, string 20,000,000, name 50,000 and its own caps")
        void shouldDeriveTheReadLimitsFromTheMcpSettings() {
            // Given: a body size cap and an ingress token budget that differ from every fixed limit.
            long maxBodySize = 12_345L;
            long ingressMaxTokens = 678L;

            // When: the reader's limits are derived from them.
            JsonReadLimits limits = McpRequestReader.limits(maxBodySize, ingressMaxTokens);

            // Then: the four fixed limits hold, and the document and token caps are the MCP settings.
            assertThat(limits).isEqualTo(new JsonReadLimits(1_000, 1_000, 20_000_000, 50_000, 12_345L, 678L));
        }

        @Test
        @DisplayName("a body exactly at the document cap is read, and one byte over it is a parse error")
        void shouldRejectOnlyPastTheDocumentCap() {
            // Given: a reader whose document cap is the length of one valid tools/call body.
            byte[] atCap = toolsCall(1, RECORD_TOOL, "{\"pad\":\"xxxx\"}");
            byte[] overCap = toolsCall(1, RECORD_TOOL, "{\"pad\":\"xxxxx\"}");
            assertThat(overCap).hasSize(atCap.length + 1);
            McpRequestReader reader = new McpRequestReader(ProtocolJsonProfiles.request(
                    new JsonReadLimits(1_000, 1_000, 20_000_000, 50_000, atCap.length, 100_000)));

            // When: the body at the cap and the body one byte longer are read.
            McpProtocolCodec.Decoded accepted = reader.read(atCap);
            McpProtocolCodec.Decoded rejected = reader.read(overCap);

            // Then: the first is a valid request, and the second is a bounded -32700 with a null id.
            assertThat(accepted.isError()).as("%s", accepted).isFalse();
            assertThat(rejected.isError()).isTrue();
            assertThat(rejected.envelope()).isNull();
            assertThat(rejected.id()).isNull();
            assertThat(rejected.error().code()).isEqualTo(PARSE_ERROR);
        }

        @Test
        @DisplayName("a stack overflow while decoding is a parse error with a null id and no detail")
        void shouldAnswerAStackOverflowAsAParseError() {
            // Given: a reader whose request profile overflows the stack on every decode.
            AtomicInteger decodes = new AtomicInteger();
            JsonProfileCodec overflowing = mock(JsonProfileCodec.class, invocation -> {
                if ("decode".equals(invocation.getMethod().getName())) {
                    decodes.incrementAndGet();
                    throw new StackOverflowError("simulated decode overflow");
                }
                return RETURNS_DEFAULTS.answer(invocation);
            });
            McpRequestReader reader = new McpRequestReader(overflowing);

            // When: a valid UTF-8 tools/call body is read.
            McpProtocolCodec.Decoded decoded = reader.read(toolsCall(5, RECORD_TOOL, "{}"));

            // Then: the decode was reached once, and its overflow is a bounded -32700 with a null id.
            assertThat(decodes).hasValue(1);
            assertThat(decoded.isError()).isTrue();
            assertThat(decoded.envelope()).isNull();
            assertThat(decoded.id()).isNull();
            assertThat(decoded.error().code()).isEqualTo(PARSE_ERROR);
            assertThat(decoded.error().message()).isEqualTo("Parse error");
            assertThat(decoded.error().data()).isNull();
        }
    }

    // --- Request bodies ---

    private static byte[] toolsCall(int id, String tool, String argumentsJson) {
        return toolsCallText(id, tool, argumentsJson).getBytes(UTF_8);
    }

    private static String toolsCallText(int id, String tool, String argumentsJson) {
        return toolsCallTextWithIdLiteral(Integer.toString(id), tool, argumentsJson);
    }

    private static byte[] toolsCallWithIdLiteral(String idLiteral, String tool, String argumentsJson) {
        return toolsCallTextWithIdLiteral(idLiteral, tool, argumentsJson).getBytes(UTF_8);
    }

    private static String toolsCallTextWithIdLiteral(String idLiteral, String tool, String argumentsJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + idLiteral + ",\"method\":\"tools/call\",\"params\":{"
                + McpResponseCorpusTest.Corpus.META + ",\"name\":\"" + tool + "\",\"arguments\":" + argumentsJson
                + "}}";
    }

    // --- Lax process codec ---

    /** A lax process profile: comments and repeated keys tolerated, and floats read as {@code Double}. */
    private static final JsonProfileCodec LAX_DOUBLE_FLOATS = Jackson2JsonProfiles.of(
            JsonProfileId.of("reader-lax"),
            JsonMapper.builder()
                    .addModule(new VertxModule())
                    .disable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
                    .disable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build());

    private static ProcessJsonCodec installedProcessCodec() {
        assertThat(VertiqueJson.ownsCodec())
                .as("the framework process codec is selected on this test classpath")
                .isTrue();
        return (ProcessJsonCodec) Json.CODEC;
    }

    // --- Wire answer ---

    /**
     * One HTTP answer: its status and body text. The JSON-RPC message is the body itself or, for an SSE body,
     * its last {@code data:} line; its fields are read by pattern, never by a JSON parser.
     */
    private record Answer(int status, String body) {

        private static final Pattern ERROR_CODE = Pattern.compile("\"error\":\\{\"code\":(-?\\d+)");
        private static final String ID_VALUE = "(\"(?:[^\"\\\\]|\\\\.)*\"|-?\\d+|null)";
        private static final Pattern LEADING_ID =
                Pattern.compile("^\\{\"jsonrpc\":\"2\\.0\",\"id\":" + ID_VALUE + "[,}]");
        private static final Pattern TRAILING_ID = Pattern.compile(",\"id\":" + ID_VALUE + "\\}$");

        @Nullable
        Integer errorCode() {
            Matcher matcher = ERROR_CODE.matcher(message());
            return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
        }

        /**
         * Returns the top-level response id exactly as written on the wire, or {@code <absent>}. An error
         * message writes the id before its error member and a result message writes it last.
         */
        String idLiteral() {
            Matcher leading = LEADING_ID.matcher(message());
            if (leading.find()) {
                return leading.group(1);
            }
            Matcher trailing = TRAILING_ID.matcher(message());
            return trailing.find() ? trailing.group(1) : "<absent>";
        }

        private String message() {
            if (!body.startsWith("event:") && !body.startsWith("data:")) {
                return body.strip();
            }
            String last = "";
            for (String line : body.split("\n")) {
                if (line.startsWith("data: ")) {
                    last = line.substring("data: ".length());
                }
            }
            return last.strip();
        }

        @Override
        public String toString() {
            return status + " " + body;
        }
    }

    // --- Fixture ---

    /** A real MCP mount on loopback exposing the recording tool and the input-processing tool. */
    private static final class Fixture {

        private static final String LOOPBACK = "127.0.0.1";
        private static final String REQUEST_PATH = "/mcp/";

        private final HttpServer server;
        private final WebClient client;
        private final RecordTool recordTool = new RecordTool();
        private final ProcessTool processTool = new ProcessTool();

        private Fixture(Vertx vertx) throws Exception {
            McpServerConfig config = McpServerConfig.builder()
                    .enabled(true)
                    .serverName("vertique-reader")
                    .serverVersion("1.0")
                    .build();
            HttpConfig httpConfig = HttpConfig.builder().idleTimeoutSeconds(60).build();
            McpToolRegistry registry = McpToolRegistry.build(Set.of(recordTool, processTool));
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
            McpRequestDispatcher dispatcher = new McpRequestDispatcher(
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
            this.server = await(vertx.createHttpServer().requestHandler(router).listen(0, LOOPBACK));
            this.client = WebClient.create(vertx);
        }

        static Fixture start(Vertx vertx) throws Exception {
            return new Fixture(vertx);
        }

        RecordTool recordTool() {
            return recordTool;
        }

        ProcessTool processTool() {
            return processTool;
        }

        /** Posts raw body bytes with the standard MCP request headers for a tools/call to {@code tool}. */
        Answer post(byte[] body, String tool) throws Exception {
            HttpResponse<Buffer> response = await(client.post(server.actualPort(), LOOPBACK, REQUEST_PATH)
                    .putHeader("content-type", "application/json")
                    .putHeader("MCP-Protocol-Version", PROTOCOL_VERSION)
                    .putHeader("Mcp-Method", "tools/call")
                    .putHeader("Mcp-Name", tool)
                    .sendBuffer(Buffer.buffer(body)));
            String text = response.body() == null ? "" : response.body().toString(UTF_8);
            return new Answer(response.statusCode(), text);
        }

        void close() throws Exception {
            client.close();
            await(server.close());
        }

        private static <T> T await(Future<T> future) throws Exception {
            return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static McpToolDescriptor toolDescriptor(String name) {
        return new McpToolDescriptor(
                name,
                null,
                "Request reader fixture tool " + name + ".",
                new McpToolAnnotations(true, false, true, false),
                "{\"type\":\"object\"}",
                null,
                new McpToolAccess(McpAccessMode.PERMIT_ALL, List.of(), null));
    }

    private static McpPreparedToolCall answering(Map<String, Object> normalized) {
        return new McpPreparedToolCall() {
            @Override
            public Map<String, Object> normalizedArguments() {
                return normalized;
            }

            @Override
            public Future<McpToolResult<?>> invoke() {
                return Future.succeededFuture(McpToolResult.text("ok"));
            }
        };
    }

    /** Records the arguments map exactly as the dispatcher hands it to {@code prepare}. */
    private static final class RecordTool implements McpToolInvoker {
        private static final McpToolDescriptor DESCRIPTOR = toolDescriptor(RECORD_TOOL);
        private final List<Map<String, Object>> received = new CopyOnWriteArrayList<>();

        @Override
        public McpToolDescriptor descriptor() {
            return DESCRIPTOR;
        }

        @Override
        public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
            received.add(arguments);
            return answering(arguments);
        }

        int prepareCount() {
            return received.size();
        }

        Map<String, Object> lastArguments() {
            assertThat(received).as("the recording tool was prepared").isNotEmpty();
            return received.getLast();
        }

        void reset() {
            received.clear();
        }
    }

    /**
     * Runs the framework's input processing at {@code InputLocation.PAYLOAD} over {@link ProcessArguments}, the
     * way a generated invoker's {@code prepare} does, and records the arguments it received, the processed tree,
     * and where each canonicalizer and sanitizer call happened.
     */
    private static final class ProcessTool implements McpToolInvoker {
        private static final McpToolDescriptor DESCRIPTOR = toolDescriptor(PROCESS_TOOL);
        private final List<Map<String, Object>> received = new CopyOnWriteArrayList<>();
        private final List<Map<String, Object>> processed = new CopyOnWriteArrayList<>();
        private final List<Seen> canonicalized = new CopyOnWriteArrayList<>();
        private final List<Seen> sanitized = new CopyOnWriteArrayList<>();
        private final InputObjectProcessor processor;

        ProcessTool() {
            this.processor = InputObjectProcessor.createDefault(
                    canonicalizerType -> {
                        if (canonicalizerType == TrimCanonicalizer.class) {
                            return new TrimCanonicalizer(canonicalized);
                        }
                        throw new IllegalArgumentException("unresolvable canonicalizer " + canonicalizerType);
                    },
                    sanitizerType -> {
                        if (sanitizerType == EscapingSanitizer.class) {
                            return new EscapingSanitizer(sanitized);
                        }
                        throw new IllegalArgumentException("unresolvable sanitizer " + sanitizerType);
                    });
            processor.precomputeFieldNameResolution(ProcessArguments.class, InputFieldNameResolver.IDENTITY);
        }

        @Override
        public McpToolDescriptor descriptor() {
            return DESCRIPTOR;
        }

        @Override
        @SuppressWarnings("unchecked")
        public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
            received.add(arguments);
            Map<String, Object> result = (Map<String, Object>) processor.processInput(
                    arguments,
                    ProcessArguments.class,
                    EffectiveInputPolicies.NONE,
                    InputLocation.PAYLOAD,
                    InputFieldNameResolver.IDENTITY);
            processed.add(result);
            return answering(result);
        }

        int prepareCount() {
            return received.size();
        }

        Map<String, Object> lastArguments() {
            assertThat(received).as("the processing tool was prepared").isNotEmpty();
            return received.getLast();
        }

        Map<String, Object> lastProcessed() {
            assertThat(processed).as("the processing tool processed its input").isNotEmpty();
            return processed.getLast();
        }

        List<Seen> canonicalized() {
            return canonicalized;
        }

        List<Seen> sanitized() {
            return sanitized;
        }

        void reset() {
            received.clear();
            processed.clear();
            canonicalized.clear();
            sanitized.clear();
        }
    }

    /** Where one canonicalizer or sanitizer call happened. */
    private record Seen(InputLocation location, String path) {}

    /** The processing tool's carrier: a nested object holding a processed string, and an array. */
    private record ProcessArguments(Profile profile, List<String> tags) {}

    private record Profile(
            @Canonicalize(TrimCanonicalizer.class) @Sanitize(EscapingSanitizer.class)
            String label) {}

    /** Strips surrounding whitespace and records where it ran. */
    private static final class TrimCanonicalizer implements Canonicalizer {
        private final List<Seen> seen;

        TrimCanonicalizer(List<Seen> seen) {
            this.seen = seen;
        }

        @Override
        public String canonicalize(String value, InputValueContext context) {
            seen.add(new Seen(context.location(), context.path()));
            return value == null ? null : value.strip();
        }
    }

    /** Escapes angle brackets and records where it ran. */
    private static final class EscapingSanitizer implements Sanitizer {
        private final List<Seen> seen;

        EscapingSanitizer(List<Seen> seen) {
            this.seen = seen;
        }

        @Override
        public String sanitize(String value, InputValueContext context) {
            seen.add(new Seen(context.location(), context.path()));
            return value == null ? null : value.replace("<", "&lt;").replace(">", "&gt;");
        }
    }

    // --- Security wiring: anonymous only, no configured scheme ---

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
