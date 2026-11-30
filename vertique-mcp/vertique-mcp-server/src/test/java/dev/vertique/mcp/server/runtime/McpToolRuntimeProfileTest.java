// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server.runtime;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import dev.vertique.codegen.mcp.McpToolProcessor;
import dev.vertique.codegen.test.ProcessorTestHarness;
import dev.vertique.codegen.test.fixtures.SourceFiles;
import dev.vertique.core.input.InputFieldNameResolver;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonSchemaTypeOverride;
import dev.vertique.core.json.ProcessJsonCodec;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.JacksonFieldNameResolver;
import dev.vertique.mcp.lifecycle.McpMethod;
import dev.vertique.mcp.lifecycle.McpRequestObservation;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.server.McpOutputPipelineITFixture;
import dev.vertique.mcp.server.McpRecordingCompletedListener;
import dev.vertique.mcp.server.McpServerConfig;
import dev.vertique.mcp.tool.McpAccessMode;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpPreparedToolCall;
import dev.vertique.mcp.tool.McpStructuredOutputWriter;
import dev.vertique.mcp.tool.McpToolAccess;
import dev.vertique.mcp.tool.McpToolAnnotations;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.mcp.tool.McpToolResult;
import dev.vertique.sanitization.processing.InputObjectProcessor;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.json.jackson.VertxModule;
import jakarta.annotation.Nullable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A tool's arguments and structured result go through the tool's own JSON profile, and the result is re-read
 * within the output bounds before it is handed on.
 *
 * <ul>
 *   <li>Non-finite numbers in a result follow the profile: {@code vertique-strict} refuses to write them, so the
 *       call answers the bounded -32603 serialization failure; {@code vertique} and {@code system} write a JSON
 *       string, so an untyped value carries {@code "NaN"} and a declared number field fails output validation.
 *   <li>Arguments bind through the profile under {@code vertique} and {@code vertique-strict}: a wire name, a
 *       nested record and an exact decimal; an argument the carrier cannot take answers invalid tool arguments.
 *   <li>The written result is re-read into {@code Map}, {@code List} or a scalar (never a Vert.x JSON type),
 *       decimals stay exact, and a result over the byte or the token bound answers the serialization failure.
 * </ul>
 *
 * <p>The tools are compiled by the real annotation processor, one class per profile, and composed through a real
 * {@link McpToolRuntimeFactory} into a real router on loopback.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class McpToolRuntimeProfileTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String TOOLS_PACKAGE = "com.example.profiles";
    private static final int OUTPUT_MAX_BYTES = 1_048_576;
    private static final int OUTPUT_MAX_TOKENS =
            McpServerConfig.builder().enabled(true).build().outputMaxTokens();
    private static final String MATERIALIZATION_FAILED = "Invalid tool arguments: materialization failed";
    private static final String SCHEMA_VALIDATION_FAILED = "Invalid tool arguments: schema validation failed";

    /** The profiles under test, by id, with the class and tool-name prefix each compiled tool set uses. */
    private enum Profile {
        VERTIQUE("vertique", "VertiqueTools", "profile.vertique"),
        STRICT("vertique-strict", "StrictTools", "profile.strict"),
        SYSTEM("system", "SystemTools", "profile.system");

        final String id;
        final String className;
        final String prefix;

        Profile(String id, String className, String prefix) {
            this.id = id;
            this.className = className;
            this.prefix = prefix;
        }

        String reply() {
            return prefix + ".reply";
        }

        String order() {
            return prefix + ".order";
        }
    }

    private static final ObjectMapper WIRE = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();

    private static final ProcessorTestHarness.Result TOOLS = compileTools();

    private static Vertx vertx;

    private McpOutputPipelineITFixture.Started started;
    private McpRecordingCompletedListener listener;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void stopServer() throws Exception {
        if (started != null) {
            started.server().close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            started = null;
        }
    }

    // --- Non-finite results ---

    @Nested
    @DisplayName("non-finite numbers in a result follow the tool's profile")
    class NonFiniteResults {

        static Stream<Arguments> nonFiniteValues() {
            return Stream.of(Arguments.of("NaN", "nan"), Arguments.of("Infinity", "infinity"));
        }

        @ParameterizedTest(name = "{0} in a double field and in an untyped value")
        @MethodSource("nonFiniteValues")
        @DisplayName("vertique-strict refuses a non-finite number and answers the bounded serialization failure")
        void shouldAnswerTheSerializationFailureUnderStrict(String spelled, String shape) throws Exception {
            for (String position : List.of("double", "untyped")) {
                // Given a vertique-strict tool returning the non-finite number in the position
                start(Profile.STRICT);

                // When it is called
                Exchange exchange = call(Profile.STRICT.reply(), "{\"shape\":\"" + shape + "-" + position + "\"}");

                // Then the answer is the bounded -32603 failure, classified as serialization
                String label = spelled + " " + position;
                assertThat(exchange.status()).as(label).isEqualTo(500);
                assertThat(exchange.message().at("/error/code").intValue())
                        .as(label)
                        .isEqualTo(-32603);
                assertThat(exchange.body()).as(label).doesNotContain(spelled);
                assertThat(terminal().errorType()).as(label).hasToString("SERIALIZATION");
                assertThat(terminal().protocolErrorCode()).as(label).isEqualTo(-32603);
                stopServer();
            }
        }

        static Stream<Arguments> writingProfiles() {
            return Stream.of(Profile.VERTIQUE, Profile.SYSTEM).flatMap(profile -> nonFiniteValues()
                    .map(value -> Arguments.of(profile, value.get()[0], value.get()[1])));
        }

        @ParameterizedTest(name = "{0}: {1}")
        @MethodSource("writingProfiles")
        @DisplayName("vertique and system send a non-finite untyped value as a JSON string and the call succeeds")
        void shouldSendAnUntypedNonFiniteValueAsAString(Profile profile, String spelled, String shape)
                throws Exception {
            // Given a tool whose profile writes non-finite numbers as strings, returning one as an untyped value
            start(profile);

            // When it is called
            Exchange exchange = call(profile.reply(), "{\"shape\":\"" + shape + "-untyped\"}");

            // Then the result goes through, carrying the JSON string, on the wire and in the handed-on output
            assertThat(exchange.status()).isEqualTo(200);
            JsonNode result = exchange.message().get("result");
            assertThat(result.get("isError").booleanValue()).isFalse();
            assertThat(result.at("/structuredContent/untyped").isTextual()).isTrue();
            assertThat(result.at("/structuredContent/untyped").textValue()).isEqualTo(spelled);
            McpRecordingCompletedListener.Completion completion = completion();
            assertThat(completion.structuredOutput())
                    .get()
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .containsEntry("untyped", spelled);
        }

        @ParameterizedTest(name = "{0}: {1}")
        @MethodSource("writingProfiles")
        @DisplayName("vertique and system fail output validation for a non-finite number in a declared number field")
        void shouldFailOutputValidationForADeclaredNumberField(Profile profile, String spelled, String shape)
                throws Exception {
            // Given a tool whose profile writes non-finite numbers as strings, and whose output schema declares the
            // field a number
            start(profile);
            JsonNode outputSchema = toolSchema(profile.reply(), "outputSchema");
            assertThat(outputSchema.at("/properties/value/type").textValue()).isEqualTo("number");
            assertThat(outputSchema.at("/properties/untyped").has("type")).isFalse();

            // When the tool returns the non-finite number in that field
            Exchange exchange = call(profile.reply(), "{\"shape\":\"" + shape + "-double\"}");

            // Then the call fails output validation, not serialization, with the bounded -32603 answer
            assertThat(exchange.status()).isEqualTo(500);
            assertThat(exchange.message().at("/error/code").intValue()).isEqualTo(-32603);
            assertThat(exchange.body()).doesNotContain(spelled);
            assertThat(terminal().errorType()).hasToString("OUTPUT_VALIDATION");
        }
    }

    // --- Output bounds through each profile's writer ---

    @Nested
    @DisplayName("a result over the output bounds answers the serialization failure under every profile")
    class OutputBounds {

        @ParameterizedTest(name = "{0}")
        @MethodSource("dev.vertique.mcp.server.runtime.McpToolRuntimeProfileTest#profiles")
        @DisplayName("a result over mcp.outputMaxBytes answers the serialization failure")
        void shouldAnswerTheSerializationFailureOverTheByteCap(Profile profile) throws Exception {
            // Given a tool returning a structured result larger than the byte cap, well beyond any write buffer
            start(profile);
            int size = OUTPUT_MAX_BYTES + OUTPUT_MAX_BYTES / 4;

            // When it is called
            Exchange exchange = call(profile.reply(), "{\"shape\":\"long-text\",\"size\":" + size + "}");

            // Then the answer is the bounded serialization failure
            assertThat(exchange.status()).isEqualTo(500);
            assertThat(exchange.message().at("/error/code").intValue()).isEqualTo(-32603);
            assertThat(exchange.body().length()).isLessThan(1_024);
            assertThat(terminal().errorType()).hasToString("SERIALIZATION");
        }

        @Test
        @DisplayName("a decimal beyond the plain-form scale answers the serialization failure under vertique")
        void shouldAnswerTheSerializationFailureForADecimalBeyondThePlainFormScale() throws Exception {
            // Given a vertique tool returning 1E+10000 in an untyped value
            start(Profile.VERTIQUE);

            // When it is called
            Exchange exchange = call(Profile.VERTIQUE.reply(), "{\"shape\":\"huge-exponent\"}");

            // Then the answer is the bounded serialization failure, not an internal one
            assertThat(exchange.status()).isEqualTo(500);
            assertThat(exchange.message().at("/error/code").intValue()).isEqualTo(-32603);
            assertThat(exchange.body().length()).isLessThan(1_024);
            assertThat(terminal().errorType()).hasToString("SERIALIZATION");
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("dev.vertique.mcp.server.runtime.McpToolRuntimeProfileTest#profiles")
        @DisplayName("a result over mcp.outputMaxTokens answers the serialization failure, one under it goes through")
        void shouldAnswerTheSerializationFailureOverTheTokenBound(Profile profile) throws Exception {
            // Given a tool returning a list of small numbers: far under the byte cap, over or under the token bound
            int over = OUTPUT_MAX_TOKENS + 1_000;
            int under = OUTPUT_MAX_TOKENS - 1_000;
            assertThat(over * 2)
                    .as("the over-token result stays far under the byte cap")
                    .isLessThan(OUTPUT_MAX_BYTES / 2);

            // When the over-token result is returned
            start(profile);
            Exchange overBound = call(profile.reply(), "{\"shape\":\"many-tokens\",\"size\":" + over + "}");

            // Then it answers the bounded serialization failure
            assertThat(overBound.status()).isEqualTo(500);
            assertThat(overBound.message().at("/error/code").intValue()).isEqualTo(-32603);
            assertThat(terminal().errorType()).hasToString("SERIALIZATION");
            stopServer();

            // And the under-token result goes through whole
            start(profile);
            Exchange underBound = call(profile.reply(), "{\"shape\":\"many-tokens\",\"size\":" + under + "}");
            assertThat(underBound.status()).isEqualTo(200);
            assertThat(underBound
                            .message()
                            .at("/result/structuredContent/untyped")
                            .size())
                    .isEqualTo(under);
        }
    }

    // --- Argument conversion ---

    @Nested
    @DisplayName("arguments bind through the tool's profile")
    class ArgumentConversion {

        static Stream<Profile> bindingProfiles() {
            return Stream.of(Profile.VERTIQUE, Profile.STRICT);
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("bindingProfiles")
        @DisplayName("a wire name, a nested record, an exact decimal, an int and an enum bind")
        void shouldBindValidArguments(Profile profile) throws Exception {
            // Given a generated tool whose carrier renames a parameter and takes a nested record with a renamed
            // component, a decimal, an int and an enum
            start(profile);
            JsonNode inputSchema = toolSchema(profile.order(), "inputSchema");
            assertThat(inputSchema.at("/properties").has("wire_name")).isTrue();
            assertThat(inputSchema.at("/properties/address/properties").has("postal_code"))
                    .isTrue();

            // When it is called with valid arguments
            Exchange exchange = call(profile.order(), validOrder("\"count\":3,\"level\":\"HIGH\""));

            // Then every argument reached the tool with its exact value
            assertThat(exchange.status()).isEqualTo(200);
            JsonNode result = exchange.message().get("result");
            assertThat(result.get("isError").booleanValue()).isFalse();
            assertThat(result.at("/content/0/text").textValue())
                    .isEqualTo("wire=w;street=Main 1;postal=00100;amount=12.50;scale=2;count=3;level=HIGH");
        }

        static Stream<Arguments> unconvertibleArguments() {
            return bindingProfiles()
                    .flatMap(profile -> Stream.of(
                            Arguments.of(
                                    profile,
                                    "a string for an int",
                                    "\"count\":\"3\",\"level\":\"HIGH\"",
                                    "3",
                                    SCHEMA_VALIDATION_FAILED),
                            Arguments.of(
                                    profile,
                                    "an unknown enum name",
                                    "\"count\":3,\"level\":\"MEDIUM\"",
                                    "MEDIUM",
                                    SCHEMA_VALIDATION_FAILED),
                            Arguments.of(
                                    profile,
                                    "an integer beyond int",
                                    "\"count\":3000000000,\"level\":\"HIGH\"",
                                    "3000000000",
                                    MATERIALIZATION_FAILED)));
        }

        /**
         * The published input schema already refuses a string for an integer and a name outside the enum, so those
         * two answer before conversion; an integer beyond {@code int} passes the schema (an integer) and is refused
         * by the conversion itself. Each keeps today's fixed text.
         */
        @ParameterizedTest(name = "{0}: {1}")
        @MethodSource("unconvertibleArguments")
        @DisplayName("an argument the carrier cannot take answers invalid tool arguments without detail")
        void shouldAnswerInvalidArguments(
                Profile profile, String label, String members, String offending, String expectedText) throws Exception {
            // Given the generated tool
            start(profile);

            // When it is called with an argument the carrier cannot take
            Exchange exchange = call(profile.order(), validOrder(members));

            // Then the answer is the fixed invalid-arguments tool error, naming nothing of the value or the conversion
            assertThat(exchange.status()).isEqualTo(200);
            JsonNode result = exchange.message().get("result");
            assertThat(result.get("isError").booleanValue()).isTrue();
            String text = result.at("/content/0/text").textValue();
            assertThat(text).isEqualTo(expectedText);
            assertThat(text).doesNotContain(offending);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"vertique", "vertique-strict"})
        @DisplayName("the runtime materializes the carrier and projects the profile's wire names")
        void shouldMaterializeAndProjectThroughTheProfile(String profileId) {
            // Given a runtime composed for a carrier with a renamed component and a nested record
            JsonProfileId id = JsonProfileId.of(profileId);
            JsonProfileCodec profile = new DefaultJsonProfileRegistry(Set.of()).profile(id);
            McpToolRuntime<Order> runtime = McpToolRuntimeFactoryTestSupport.factory()
                    .create(
                            "profile.carrier." + profileId,
                            null,
                            "Binds an order.",
                            new McpToolAnnotations(true, false, true, false),
                            Order.class,
                            null,
                            List.of(
                                    new McpToolParameterMetadata("argument0", "wire_name", "A renamed argument."),
                                    new McpToolParameterMetadata("argument1", "address", "A nested record."),
                                    new McpToolParameterMetadata("argument2", "amount", "A decimal.")),
                            id,
                            new McpToolAccess(McpAccessMode.PERMIT_ALL, List.of(), null));

            // When valid arguments are materialized and the wire names are projected
            Order order = runtime.materializeArguments(Map.of(
                    "wire_name",
                    "w",
                    "address",
                    Map.of("street", "Main 1", "postal_code", "00100"),
                    "amount",
                    new BigDecimal("12.50")));
            InputFieldNameResolver resolver = runtime.fieldNameResolver();
            InputFieldNameResolver expected = JacksonFieldNameResolver.forProfile(profile);

            // Then the carrier holds the exact values, and the projection is the profile's own
            assertThat(order).isEqualTo(new Order("w", new Address("Main 1", "00100"), new BigDecimal("12.50")));
            assertThat(order.argument2().scale()).isEqualTo(2);
            assertThat(resolver.logicalName(Order.class, "wire_name"))
                    .isEqualTo(expected.logicalName(Order.class, "wire_name"))
                    .isEqualTo("argument0");
            assertThat(resolver.logicalName(Address.class, "postal_code"))
                    .isEqualTo(expected.logicalName(Address.class, "postal_code"))
                    .isEqualTo("postalCode");
        }

        private static String validOrder(String members) {
            return "{\"wire_name\":\"w\",\"address\":{\"street\":\"Main 1\",\"postal_code\":\"00100\"},"
                    + "\"amount\":12.50," + members + "}";
        }
    }

    /** The carrier of the runtime-level binding proof. */
    record Order(
            @JsonProperty("wire_name") String argument0,
            @JsonProperty("address") Address argument1,
            @JsonProperty("amount") BigDecimal argument2) {}

    /** A nested record with a renamed component. */
    record Address(
            String street, @JsonProperty("postal_code") String postalCode) {}

    // --- Result re-read ---

    @Nested
    @DisplayName("the written result is re-read into plain values before it is handed on")
    class ResultReread {

        @ParameterizedTest(name = "{0}")
        @MethodSource("dev.vertique.mcp.server.runtime.McpToolRuntimeProfileTest#profiles")
        @DisplayName("an object result is handed on as Map and List with exact decimals")
        void shouldHandOnAnObjectResultAsPlainValues(Profile profile) throws Exception {
            // Given a tool returning a record with a nested map, a list and a decimal
            start(profile);

            // When it is called
            Exchange exchange = call(profile.reply(), "{\"shape\":\"plain\"}");

            // Then the handed-on output is a Map of plain values, never a Vert.x JSON type, with exact decimals
            assertThat(exchange.status()).isEqualTo(200);
            Object output = completion().structuredOutput().orElseThrow();
            assertThat(output).isInstanceOf(Map.class).isNotInstanceOf(JsonObject.class);
            Map<?, ?> map = (Map<?, ?>) output;
            assertThat(map.get("untyped")).isInstanceOf(Map.class).isNotInstanceOf(JsonObject.class);
            Object names = ((Map<?, ?>) map.get("untyped")).get("names");
            assertThat(names).isInstanceOf(List.class).isNotInstanceOf(JsonArray.class);
            assertThat(names).isEqualTo(List.of("a", "b"));
            assertThat(map.get("amount")).isInstanceOf(BigDecimal.class);
            assertThat(((BigDecimal) map.get("amount")).toPlainString()).isEqualTo("12.50");
            assertThat(map.get("value")).isInstanceOf(BigDecimal.class);
            assertThat((BigDecimal) map.get("value")).isEqualByComparingTo("0.5");

            // And the wire embeds the same value, with the decimal as written
            assertThat(exchange.message().at("/result/structuredContent/amount").decimalValue())
                    .isEqualTo(new BigDecimal("12.50"));
        }

        @Test
        @DisplayName("a list result is handed on as List and a scalar result as the scalar")
        void shouldHandOnListAndScalarResults() throws Exception {
            // Given tools returning a top-level list and a top-level decimal scalar
            listener = new McpRecordingCompletedListener();
            started = McpOutputPipelineITFixture.start(
                    vertx,
                    OUTPUT_MAX_BYTES,
                    startedAt -> new McpRequestObservation() {},
                    listener,
                    Set.of(
                            new FixedResultTool("profile.list", List.of(Map.of("k", 1), List.of("x"))),
                            new FixedResultTool("profile.scalar", new BigDecimal("1.250"))));

            // When each is called
            call("profile.list", "{}");
            Object list = listener.await(1).get(0).structuredOutput().orElseThrow();
            call("profile.scalar", "{}");
            Object scalar = listener.await(2).get(1).structuredOutput().orElseThrow();

            // Then the list and its nested values are plain List and Map, and the scalar is the exact decimal
            assertThat(list).isInstanceOf(List.class).isNotInstanceOf(JsonArray.class);
            assertThat(((List<?>) list).get(0)).isInstanceOf(Map.class).isNotInstanceOf(JsonObject.class);
            assertThat(((List<?>) list).get(1)).isInstanceOf(List.class).isNotInstanceOf(JsonArray.class);
            assertThat(scalar).isInstanceOf(BigDecimal.class);
            assertThat(((BigDecimal) scalar).toPlainString()).isEqualTo("1.250");
        }
    }

    // --- Serialization only through the tool profile ---

    @Nested
    @DisplayName("a tool's values go through its profile only")
    class ThroughTheToolProfile {

        private ProcessJsonCodec processCodec;
        private JsonProfileCodec previous;
        private JsonProfileId previousId;

        @BeforeEach
        void installCountingProcessProfile() {
            assertThat(VertiqueJson.ownsCodec())
                    .as("the framework process codec is selected on this test classpath")
                    .isTrue();
            processCodec = (ProcessJsonCodec) Json.CODEC;
            previous = VertiqueJson.profile().isPresent() ? processCodec.current() : null;
            previousId = processCodec.current().id();
            processCodec.swap(processCodec.validate(countingProcessProfile(), null));

            // The process codec now counts every serialization of the result type: prove it does
            PROCESS_SERIALIZATIONS.set(0);
            Json.CODEC.toString(new Summary("liveness", BigDecimal.ONE, List.of()), false);
            assertThat(PROCESS_SERIALIZATIONS.get())
                    .as("the process codec serializes the result type through its counting serializer")
                    .isEqualTo(1);
            PROCESS_SERIALIZATIONS.set(0);
        }

        @AfterEach
        void restoreProcessProfile() {
            if (previous == null) {
                processCodec.reset();
            } else {
                processCodec.swap(processCodec.validate(previous, null));
            }
            assertThat(processCodec.current().id())
                    .as("the process codec runs the profile it ran before this test")
                    .isEqualTo(previousId);
        }

        @Test
        @DisplayName("a structured result is written only by the tool profile's encodeTo and embedded normalized")
        void shouldWriteTheStructuredResultOnlyThroughTheToolProfile() throws Exception {
            // Given a tool whose runtime holds a recording profile around the built-in vertique profile
            RecordingProfile recording = new RecordingProfile(builtIn("vertique"));
            RecordedTool tool = new RecordedTool(recordedRuntime(recording));
            listener = new McpRecordingCompletedListener();
            started = McpOutputPipelineITFixture.start(
                    vertx, OUTPUT_MAX_BYTES, startedAt -> new McpRequestObservation() {}, listener, Set.of(tool));

            // When it is called
            Exchange exchange = call(RecordedTool.NAME, "{\"label\":\"recorded\"}");

            // Then the profile's encodeTo serialized exactly the produced value, once, and nothing else did
            assertThat(exchange.status()).isEqualTo(200);
            Summary produced = tool.produced();
            assertThat(produced).isNotNull();
            assertThat(recording.calls())
                    .filteredOn(recorded -> recorded.value() == produced)
                    .extracting(RecordingProfile.Call::operation)
                    .containsExactly("encodeTo");
            assertThat(PROCESS_SERIALIZATIONS.get())
                    .as("process codec serializations")
                    .isZero();

            // And the response embeds the normalized value, decimals as written
            JsonNode structured = exchange.message().at("/result/structuredContent");
            assertThat(structured)
                    .isEqualTo(WIRE.readTree("{\"label\":\"recorded\",\"amount\":12.50,\"items\":[\"a\",\"b\"]}"));
            assertThat(completion().structuredOutput())
                    .get()
                    .isEqualTo(
                            Map.of("label", "recorded", "amount", new BigDecimal("12.50"), "items", List.of("a", "b")));
        }

        @Test
        @DisplayName("arguments and the Optional probe convert through the tool profile")
        void shouldConvertArgumentsThroughTheToolProfile() {
            // Given a runtime holding a recording profile around the built-in vertique profile
            RecordingProfile recording = new RecordingProfile(builtIn("vertique"));
            McpToolRuntime<Query> runtime = recordedRuntime(recording);
            Map<String, Object> arguments = Map.of("label", "recorded");

            // When arguments are materialized and the Optional probe runs
            Query query = runtime.materializeArguments(arguments);
            runtime.verifyOptionalMaterialization(OptionalProbe.class, OptionalProbe::value);

            // Then both went through the profile's convert
            assertThat(query).isEqualTo(new Query("recorded"));
            assertThat(recording.calls())
                    .filteredOn(recorded -> recorded.operation().equals("convert"))
                    .extracting(RecordingProfile.Call::target)
                    .contains(Query.class, OptionalProbe.class);
            assertThat(PROCESS_SERIALIZATIONS.get())
                    .as("process codec serializations")
                    .isZero();
        }

        private McpToolRuntime<Query> recordedRuntime(JsonProfileCodec profile) {
            McpToolRuntime<Query> composed = McpToolRuntimeFactoryTestSupport.factory()
                    .create(
                            RecordedTool.NAME,
                            null,
                            "Answers a summary.",
                            new McpToolAnnotations(true, false, true, false),
                            Query.class,
                            Summary.class,
                            List.of(new McpToolParameterMetadata("label", "label", "The label.")),
                            JsonProfileId.of("vertique"),
                            new McpToolAccess(McpAccessMode.PERMIT_ALL, List.of(), null));
            return runtimeOver(composed.descriptor(), profile, Query.class);
        }

        /**
         * The one call that needs the runtime constructor taking the resolved profile:
         * {@code McpToolRuntime(McpToolDescriptor descriptor, JsonProfileCodec profile, Class<I> inputCarrierType)}.
         */
        private static <I> McpToolRuntime<I> runtimeOver(
                McpToolDescriptor descriptor, JsonProfileCodec profile, Class<I> inputCarrierType) {
            return new McpToolRuntime<>(descriptor, profile, inputCarrierType);
        }
    }

    /** Serializations of {@link Summary} by the process codec while the counting profile is installed. */
    private static final AtomicInteger PROCESS_SERIALIZATIONS = new AtomicInteger();

    /** The structured result of the recorded tool. */
    public record Summary(String label, BigDecimal amount, List<String> items) {}

    /** The input carrier of the recorded tool. */
    public record Query(@JsonProperty("label") String label) {}

    /** The carrier of the Optional probe. */
    public record OptionalProbe(@JsonProperty("value") Optional<String> value) {}

    private static JsonProfileCodec builtIn(String id) {
        return new DefaultJsonProfileRegistry(Set.of()).profile(JsonProfileId.of(id));
    }

    /** A process profile whose mapper counts every serialization of {@link Summary}. */
    private static JsonProfileCodec countingProcessProfile() {
        SimpleModule counting = new SimpleModule("profile-test-counting");
        counting.addSerializer(Summary.class, new StdSerializer<>(Summary.class) {
            @Override
            public void serialize(Summary value, JsonGenerator generator, SerializerProvider provider)
                    throws IOException {
                PROCESS_SERIALIZATIONS.incrementAndGet();
                generator.writeStartObject();
                generator.writeStringField("label", value.label());
                generator.writeEndObject();
            }
        });
        return Jackson2JsonProfiles.of(
                JsonProfileId.of("profile-test-process"),
                JsonMapper.builder()
                        .addModule(new VertxModule())
                        .addModule(counting)
                        .build());
    }

    /** A profile that records every operation and its value, then delegates to a real profile. */
    private static final class RecordingProfile implements JsonProfileCodec {

        /** One recorded operation: its name, the value it received and the target type of a read or convert. */
        record Call(
                String operation,
                @Nullable Object value,
                @Nullable Type target) {}

        private final JsonProfileCodec delegate;
        private final List<Call> calls = new CopyOnWriteArrayList<>();

        RecordingProfile(JsonProfileCodec delegate) {
            this.delegate = delegate;
        }

        List<Call> calls() {
            return List.copyOf(calls);
        }

        @Override
        public JsonProfileId id() {
            return delegate.id();
        }

        @Override
        public Buffer encode(@Nullable Object value) {
            calls.add(new Call("encode", value, null));
            return delegate.encode(value);
        }

        @Override
        public byte[] encodeToBytes(@Nullable Object value) {
            calls.add(new Call("encodeToBytes", value, null));
            return delegate.encodeToBytes(value);
        }

        @Override
        public String encodeToString(@Nullable Object value) {
            calls.add(new Call("encodeToString", value, null));
            return delegate.encodeToString(value);
        }

        @Override
        public void encodeTo(@Nullable Object value, OutputStream out) {
            calls.add(new Call("encodeTo", value, null));
            delegate.encodeTo(value, out);
        }

        @Override
        public <T> T decode(Buffer json, Type type) {
            calls.add(new Call("decode", json, type));
            return delegate.decode(json, type);
        }

        @Override
        public <T> T decode(String json, Type type) {
            calls.add(new Call("decode", json, type));
            return delegate.decode(json, type);
        }

        @Override
        public <T> T decode(byte[] json, Type type) {
            calls.add(new Call("decode", json, type));
            return delegate.decode(json, type);
        }

        @Override
        public <T> T convert(@Nullable Object value, Type type) {
            calls.add(new Call("convert", value, type));
            return delegate.convert(value, type);
        }

        @Override
        public <T> Optional<T> unwrap(Class<T> type) {
            return delegate.unwrap(type);
        }

        @Override
        public List<JsonSchemaTypeOverride> jsonSchemaTypeOverrides() {
            return delegate.jsonSchemaTypeOverrides();
        }
    }

    /** A hand-written tool over a given runtime: it materializes its arguments and answers a {@link Summary}. */
    private static final class RecordedTool implements McpToolInvoker {

        static final String NAME = "profile.recorded";

        private final McpToolRuntime<Query> runtime;
        private volatile Summary produced;

        RecordedTool(McpToolRuntime<Query> runtime) {
            this.runtime = runtime;
        }

        Summary produced() {
            return produced;
        }

        @Override
        public McpToolDescriptor descriptor() {
            return runtime.descriptor();
        }

        @Override
        public Optional<McpStructuredOutputWriter> structuredOutputWriter() {
            return Optional.of(runtime);
        }

        @Override
        public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
            Query query = runtime.materializeArguments(arguments);
            Summary summary = new Summary(query.label(), new BigDecimal("12.50"), List.of("a", "b"));
            produced = summary;
            return new McpPreparedToolCall() {
                @Override
                public Map<String, Object> normalizedArguments() {
                    return arguments;
                }

                @Override
                public Future<McpToolResult<?>> invoke() {
                    return Future.succeededFuture(McpToolResult.structured(summary));
                }
            };
        }
    }

    static Stream<Profile> profiles() {
        return Stream.of(Profile.values());
    }

    // --- Server and wire helpers ---

    private void start(Profile profile) throws Exception {
        listener = new McpRecordingCompletedListener();
        McpToolRuntimeFactory factory = McpToolRuntimeFactoryTestSupport.factory();
        Set<McpToolInvoker> tools = new HashSet<>();
        tools.add(generatedInvoker(profile, "reply", factory));
        tools.add(generatedInvoker(profile, "order", factory));
        started = McpOutputPipelineITFixture.start(
                vertx, OUTPUT_MAX_BYTES, startedAt -> new McpRequestObservation() {}, listener, tools);
    }

    private McpRecordingCompletedListener.Completion completion() throws InterruptedException {
        return listener.await(done -> done.event().terminal().method() == McpMethod.TOOLS_CALL, 1)
                .get(0);
    }

    private McpRequestTerminalEvent terminal() throws InterruptedException {
        return completion().event().terminal();
    }

    private record Exchange(int status, String body) {

        /** The last JSON-RPC message of a JSON or SSE body. */
        JsonNode message() {
            String json = body;
            if (body.startsWith("event:") || body.startsWith("data:")) {
                json = null;
                for (String line : body.split("\n")) {
                    if (line.startsWith("data: ")) {
                        json = line.substring("data: ".length());
                    }
                }
                assertThat(json).as("an SSE data line in %s", body).isNotNull();
            }
            try {
                return WIRE.readTree(json);
            } catch (IOException unreadable) {
                throw new UncheckedIOException(unreadable);
            }
        }
    }

    private Exchange call(String toolName, String rawArguments) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{" + meta() + ",\"name\":\""
                + toolName + "\",\"arguments\":" + rawArguments + "}}";
        return post("tools/call", toolName, body);
    }

    private JsonNode toolSchema(String toolName, String member) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\",\"params\":{" + meta() + "}}";
        JsonNode tools = post("tools/list", "tools/list", body).message().at("/result/tools");
        for (JsonNode tool : tools) {
            if (tool.get("name").textValue().equals(toolName)) {
                return tool.get(member);
            }
        }
        throw new AssertionError("tool " + toolName + " is not listed: " + tools);
    }

    private Exchange post(String method, String name, String body) throws Exception {
        HttpClient client = vertx.createHttpClient();
        try {
            RequestOptions options = new RequestOptions()
                    .setMethod(HttpMethod.POST)
                    .setHost("127.0.0.1")
                    .setPort(started.port())
                    .setURI("/mcp/");
            return client.request(options)
                    .compose(request -> {
                        request.putHeader("content-type", "application/json")
                                .putHeader("MCP-Protocol-Version", PROTOCOL_VERSION)
                                .putHeader("Mcp-Method", method)
                                .putHeader("Mcp-Name", name);
                        // Attach the body read to response() before end(), so no body buffer arrives unobserved.
                        Future<Exchange> result = request.response().compose(response -> response.body()
                                .map(received -> new Exchange(response.statusCode(), received.toString(UTF_8))));
                        request.end(Buffer.buffer(body.getBytes(UTF_8)));
                        return result;
                    })
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(30, TimeUnit.SECONDS);
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static String meta() {
        return "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + PROTOCOL_VERSION
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";
    }

    // --- Tools ---

    /** A hand-written tool without an output schema answering one fixed structured value. */
    private record FixedResultTool(String name, Object value) implements McpToolInvoker {

        @Override
        public McpToolDescriptor descriptor() {
            return new McpToolDescriptor(
                    name,
                    null,
                    "Answers a fixed value.",
                    new McpToolAnnotations(true, false, true, false),
                    "{\"type\":\"object\",\"additionalProperties\":false}",
                    null,
                    new McpToolAccess(McpAccessMode.PERMIT_ALL, List.of(), null));
        }

        @Override
        public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
            return new McpPreparedToolCall() {
                @Override
                public Map<String, Object> normalizedArguments() {
                    return arguments;
                }

                @Override
                public Future<McpToolResult<?>> invoke() {
                    return Future.succeededFuture(McpToolResult.structured(value));
                }
            };
        }
    }

    private static McpToolInvoker generatedInvoker(Profile profile, String method, McpToolRuntimeFactory factory)
            throws Exception {
        Class<?> toolsClass = TOOLS.loadGeneratedClass(TOOLS_PACKAGE + "." + profile.className);
        Class<?> invokerClass =
                TOOLS.loadGeneratedClass(TOOLS_PACKAGE + "." + profile.className + "_" + method + "_McpToolInvoker");
        Constructor<?> constructor = invokerClass.getDeclaredConstructor(
                toolsClass, McpToolRuntimeFactory.class, InputObjectProcessor.class, Optional.class);
        constructor.setAccessible(true);
        return (McpToolInvoker) constructor.newInstance(
                toolsClass.getDeclaredConstructor().newInstance(),
                factory,
                InputObjectProcessor.createDefault(
                        canonicalizer -> {
                            throw new IllegalArgumentException("no canonicalizer " + canonicalizer);
                        },
                        sanitizer -> {
                            throw new IllegalArgumentException("no sanitizer " + sanitizer);
                        }),
                Optional.empty());
    }

    private static ProcessorTestHarness.Result compileTools() {
        JavaFileObject[] sources = Stream.of(Profile.values())
                .map(profile -> SourceFiles.inline(TOOLS_PACKAGE + "." + profile.className, toolsSource(profile)))
                .toArray(JavaFileObject[]::new);
        ProcessorTestHarness.Result result = ProcessorTestHarness.run(new McpToolProcessor(), sources);
        result.assertSuccess();
        for (Profile profile : Profile.values()) {
            result.assertGeneratedSourceContains(
                    TOOLS_PACKAGE + "." + profile.className + "_reply_McpToolInvoker",
                    "JsonProfileId.of(\"" + profile.id + "\")");
        }
        return result;
    }

    private static String toolsSource(Profile profile) {
        return """
                package com.example.profiles;

                import com.fasterxml.jackson.annotation.JsonProperty;
                import dev.vertique.core.json.JsonProfile;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import dev.vertique.mcp.tool.McpToolResult;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import java.math.BigDecimal;
                import java.util.Collections;
                import java.util.List;
                import java.util.Map;
                import java.util.Optional;

                @JsonProfile("PROFILE_ID")
                public class CLASS_NAME {

                    @Inject
                    public CLASS_NAME() {}

                    public record Reply(String label, double value, Object untyped, BigDecimal amount) {}

                    public record Address(String street, @JsonProperty("postal_code") String postalCode) {}

                    public enum Level { LOW, HIGH }

                    @McpTool(name = "PREFIX.reply", description = "Answers the requested result shape.")
                    public Future<McpToolResult<Reply>> reply(
                            @McpToolParam(name = "shape", description = "The result shape.") String shape,
                            @McpToolParam(name = "size", description = "The size of a sized shape.")
                                    Optional<Integer> size) {
                        int n = size.orElse(0);
                        BigDecimal amount = new BigDecimal("12.50");
                        Reply reply = switch (shape) {
                            case "plain" -> new Reply(shape, 0.5, Map.of("names", List.of("a", "b")), amount);
                            case "nan-double" -> new Reply(shape, Double.NaN, "finite", amount);
                            case "infinity-double" -> new Reply(shape, Double.POSITIVE_INFINITY, "finite", amount);
                            case "nan-untyped" -> new Reply(shape, 0.5, Double.NaN, amount);
                            case "infinity-untyped" -> new Reply(shape, 0.5, Double.POSITIVE_INFINITY, amount);
                            case "huge-exponent" -> new Reply(shape, 0.5, new BigDecimal("1E+10000"), amount);
                            case "long-text" -> new Reply(shape, 0.5, "x".repeat(n), amount);
                            case "many-tokens" -> new Reply(shape, 0.5, Collections.nCopies(n, 0), amount);
                            default -> throw new IllegalArgumentException("unknown shape");
                        };
                        return Future.succeededFuture(McpToolResult.structured(reply));
                    }

                    @McpTool(name = "PREFIX.order", description = "Echoes the bound arguments.")
                    public Future<String> order(
                            @McpToolParam(name = "wire_name", description = "A renamed argument.") String wireName,
                            @McpToolParam(name = "address", description = "A nested record.") Address address,
                            @McpToolParam(name = "amount", description = "A decimal.") BigDecimal amount,
                            @McpToolParam(name = "count", description = "A count.") int count,
                            @McpToolParam(name = "level", description = "A level.") Level level) {
                        return Future.succeededFuture("wire=" + wireName + ";street=" + address.street()
                                + ";postal=" + address.postalCode() + ";amount=" + amount.toPlainString()
                                + ";scale=" + amount.scale() + ";count=" + count + ";level=" + level);
                    }
                }
                """.replace("CLASS_NAME", profile.className)
                .replace("PROFILE_ID", profile.id)
                .replace("PREFIX", profile.prefix);
    }
}
