// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.codegen.mcp;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

import dev.vertique.codegen.test.ProcessorTestHarness;
import dev.vertique.codegen.test.fixtures.SourceFiles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The contract matrix for {@link McpToolProcessor}.
 *
 * <p>Every row compiles one source set once with the real processor and inspects the diagnostics
 * plus the generated module/invoker source. The valid {@code WeatherTools} baseline must compile
 * and emit {@code com.example.tools.GeneratedMcpToolsModule} plus a direct package-private
 * {@code WeatherTools_lookup_McpToolInvoker}; every declared invalid source must fail with exactly
 * one targeted diagnostic and emit no usable invoker.
 *
 * <p>Four rows isolate four boundaries, one each:
 *
 * <ol>
 *   <li>{@link #shouldGenerateDirectInvokerTypedInputCarrierAndExplicitDaggerModule()} — the
 *       generation shape: direct invoker, typed {@code Input} carrier, explicit Dagger multibinding
 *       module, and the negatives that prove no reflective fallback, no unwired tool type, no
 *       non-public declaring type, and no overloaded tool method slip through.</li>
 *   <li>{@link #shouldCompileUnannotatedAsNoneAndActionOnlyAsRestricted()} — access-mode
 *       derivation. An unannotated tool resolves no base policy at all (REST's
 *       {@code SecurityPolicy.None}), which on the wire is a public tool: descriptor access mode
 *       {@code PERMIT_ALL} with no roles and no action. A tool carrying only {@code @RequiresAction}
 *       is action-only restricted: {@code RESTRICTED} with the action and no roles. Its negatives
 *       are the {@code @PermitAll}/{@code @RequiresAction} conflict, {@code @Authorized} reaching
 *       the tool through <em>any</em> policy source tier, and an action value outside the frozen
 *       {@code ActionRef} grammar.</li>
 *   <li>{@link #shouldResolveMethodJsonProfileOverTypeAndRejectBlankValues()} — effective JSON
 *       profile resolution: a method-level {@code @JsonProfile} overrides the declaring type's, a
 *       blank id is rejected, and a nonblank id is normalized through {@code JsonProfileId} before
 *       it is emitted.</li>
 *   <li>{@link #shouldRejectDuplicateNamesAndUnsupportedSignatures()} — the rejection diagnostics:
 *       duplicate tool names, raw and wildcard and unresolved types, an unsupported input-schema
 *       member, a platform type carried as an application generic's type argument, an unsupported
 *       result type, and a {@code void} return.</li>
 * </ol>
 *
 * <p>Each invalid source asserts an error <em>count</em> of exactly one for its targeted fragments,
 * not merely presence: that is what lets the sensitivity proof swap a single mutated declaration for
 * its valid control and observe the count move 1 → 0. A failed compilation exposes no generated
 * files at all through {@code compile-testing}, which is the "emits no usable invoker" half of the
 * contract for every rejection row.
 *
 * <p>Diagnostic matching is fragment-based and case-insensitive: the contract fixes which boundary
 * and which offending symbol the message must name, not its exact wording.
 */
@DisplayName("MCP tool processor — generation and validation matrix")
class McpToolProcessorCompileTest {

    // --- Frozen fixture identities ---

    /** Package every fixture declares, and therefore the generated module's resolved package. */
    private static final String TOOLS_PACKAGE = "com.example.tools";

    /** The single explicit Dagger module the processor emits for a source set. */
    private static final String GENERATED_MODULE_FQN = TOOLS_PACKAGE + ".GeneratedMcpToolsModule";

    /** The generated invoker for the valid {@code WeatherTools.lookup} baseline. */
    private static final String WEATHER_INVOKER_FQN = TOOLS_PACKAGE + ".WeatherTools_lookup_McpToolInvoker";

    // --- Matrix ---

    /**
     * The four named rows of the generation and validation matrix.
     *
     * @return one row per boundary, named by the behaviour it proves
     */
    static Stream<MatrixRow> generationAndValidationMatrix() {
        return Stream.of(
                new MatrixRow(
                        "shouldGenerateDirectInvokerTypedInputCarrierAndExplicitDaggerModule",
                        McpToolProcessorCompileTest
                                ::shouldGenerateDirectInvokerTypedInputCarrierAndExplicitDaggerModule),
                new MatrixRow(
                        "shouldCompileUnannotatedAsNoneAndActionOnlyAsRestricted",
                        McpToolProcessorCompileTest::shouldCompileUnannotatedAsNoneAndActionOnlyAsRestricted),
                new MatrixRow(
                        "shouldResolveMethodJsonProfileOverTypeAndRejectBlankValues",
                        McpToolProcessorCompileTest::shouldResolveMethodJsonProfileOverTypeAndRejectBlankValues),
                new MatrixRow(
                        "shouldRejectDuplicateNamesAndUnsupportedSignatures",
                        McpToolProcessorCompileTest::shouldRejectDuplicateNamesAndUnsupportedSignatures));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("generationAndValidationMatrix")
    @DisplayName("enforces the generation and validation matrix")
    void shouldEnforceGenerationAndValidationMatrix(MatrixRow row) throws Throwable {
        row.proof().execute();
    }

    @Test
    @DisplayName("a type-use annotated String parameter or list element compiles as a scalar")
    void shouldCompileTypeUseAnnotatedStringParameters() {
        JavaFileObject annotated = SourceFiles.inline(TOOLS_PACKAGE + ".AnnotatedStringTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import jakarta.validation.constraints.NotBlank;
                import java.util.List;

                public class AnnotatedStringTools {

                    @Inject
                    public AnnotatedStringTools() {}

                    @McpTool(name = "weather.annotated_string", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "location", description = "The location to look up.")
                            @NotBlank String location,
                            @McpToolParam(name = "aliases", description = "Alternative names.")
                            List<@NotBlank String> aliases) {
                        return Future.succeededFuture(new WeatherReport(location, 21));
                    }
                }
                """);
        try (McpToolCompilation compilation = McpToolCompilation.of(weatherReport(), annotated)) {
            compilation.result().assertSuccess();
        }
    }

    // --- Concrete collection and map types ---

    /**
     * Concrete collection and map types, and the {@code Queue}/{@code Deque} interfaces, that the tool's JSON profile
     * binds to their declared class. Each is described by its own type arguments, like the interface form.
     *
     * @return one declared type per row
     */
    static Stream<String> acceptedConcreteContainerTypes() {
        return Stream.of(
                "java.util.ArrayList<String>",
                "java.util.LinkedList<String>",
                "java.util.ArrayDeque<String>",
                "java.util.LinkedHashSet<Integer>",
                "java.util.TreeSet<String>",
                "java.util.Queue<String>",
                "java.util.Deque<String>",
                "java.util.HashMap<String, Integer>",
                "java.util.TreeMap<String, Integer>",
                "java.util.LinkedHashMap<String, WeatherReport>",
                "java.util.concurrent.ConcurrentHashMap<String, Integer>",
                "java.util.EnumMap<Kind, String>",
                "java.util.ArrayList<java.util.TreeMap<String, Integer>>");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("acceptedConcreteContainerTypes")
    @DisplayName("a concrete collection or map parameter compiles and becomes the carrier component's declared type")
    void shouldAcceptConcreteContainerParameter(String declaredType) {
        String tools = TOOLS_PACKAGE + ".ConcreteContainerTools";
        try (McpToolCompilation compilation =
                McpToolCompilation.of(weatherReport(), kind(), containerParameterTool(declaredType))) {
            compilation
                    .result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(
                            tools + "_lookup_McpToolInvoker",
                            declaredType.replace("java.util.concurrent.", "").replace("java.util.", ""));
        }
    }

    /**
     * Platform collection and map types that stay unrepresentable: a type with no type arguments of its own, an
     * abstract type with no implementation the JSON profile can construct, and a concrete container whose element
     * is itself unrepresentable.
     *
     * @return one row per declared type and the type the diagnostic names
     */
    static Stream<org.junit.jupiter.params.provider.Arguments> rejectedConcreteContainerTypes() {
        return Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("java.util.Properties", "java.util.Properties"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "java.util.concurrent.BlockingQueue<String>", "java.util.concurrent.BlockingQueue"),
                org.junit.jupiter.params.provider.Arguments.of("java.util.EnumSet<Kind>", "java.util.EnumSet"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "java.util.AbstractList<String>", "java.util.AbstractList"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "java.util.ArrayList<java.io.InputStream>", "java.io.InputStream"),
                org.junit.jupiter.params.provider.Arguments.of(
                        "java.util.TreeMap<String, java.io.InputStream>", "java.io.InputStream"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedConcreteContainerTypes")
    @DisplayName("an unrepresentable platform collection or map parameter is rejected, naming the type")
    void shouldRejectUnrepresentableContainerParameter(String declaredType, String named) {
        try (McpToolCompilation compilation =
                McpToolCompilation.of(weatherReport(), kind(), containerParameterTool(declaredType))) {
            compilation.result().assertFailed();
            assertEquals(
                    1,
                    compilation.errorsNaming(named, "no JSON schema representation"),
                    declaredType + " must be rejected by the representability check, naming " + named);
        }
    }

    @Test
    @DisplayName("a concrete collection or map result compiles; one holding a platform type is rejected")
    void shouldApplyTheConcreteContainerRuleToResults() {
        for (String result : List.of(
                "java.util.ArrayList<WeatherReport>",
                "java.util.TreeMap<String, Integer>",
                "java.util.EnumMap<Kind, WeatherReport>")) {
            try (McpToolCompilation compilation =
                    McpToolCompilation.of(weatherReport(), kind(), containerResultTool(result))) {
                compilation.result().assertSuccess();
            }
        }
        try (McpToolCompilation compilation = McpToolCompilation.of(
                weatherReport(), kind(), containerResultTool("java.util.ArrayList<java.io.InputStream>"))) {
            compilation.result().assertFailed();
            assertEquals(
                    1,
                    compilation.errorsNaming("java.io.InputStream", "no JSON schema representation"),
                    "a concrete container result holding a platform type must still be rejected");
        }
    }

    private static JavaFileObject containerParameterTool(String declaredType) {
        return SourceFiles.inline(TOOLS_PACKAGE + ".ConcreteContainerTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class ConcreteContainerTools {

                    @Inject
                    public ConcreteContainerTools() {}

                    @McpTool(name = "weather.concrete_container", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "values", description = "The values to look up.") %s values) {
                        return Future.succeededFuture(new WeatherReport("nowhere", 21));
                    }
                }
                """.formatted(declaredType));
    }

    private static JavaFileObject containerResultTool(String resultType) {
        return SourceFiles.inline(TOOLS_PACKAGE + ".ConcreteContainerResultTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class ConcreteContainerResultTools {

                    @Inject
                    public ConcreteContainerResultTools() {}

                    @McpTool(name = "weather.concrete_result", description = "List the current weather.")
                    public Future<%s> list() {
                        return Future.succeededFuture(null);
                    }
                }
                """.formatted(resultType));
    }

    private static JavaFileObject kind() {
        return SourceFiles.inline(TOOLS_PACKAGE + ".Kind", """
                package com.example.tools;

                public enum Kind { SUNNY, RAINY }
                """);
    }

    @Test
    @DisplayName(
            "a type-use annotated String result is text content and an annotated Optional beside a primitive keeps the probe")
    void shouldEmitTypeUseAnnotatedStringResultAsTextAndKeepTheOptionalProbe() {
        JavaFileObject annotated = SourceFiles.inline(TOOLS_PACKAGE + ".AnnotatedResultTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import jakarta.validation.Valid;
                import jakarta.validation.constraints.NotBlank;
                import java.util.Optional;

                public class AnnotatedResultTools {

                    @Inject
                    public AnnotatedResultTools() {}

                    @McpTool(name = "weather.annotated_result", description = "Describe the current weather.")
                    public Future<@NotBlank String> lookup(
                            @McpToolParam(name = "days", description = "How many days to describe.") int days,
                            @McpToolParam(name = "nickname", description = "An optional nickname.")
                            @Valid Optional<String> nickname) {
                        return Future.succeededFuture("sunny");
                    }
                }
                """);
        String invokerFqn = TOOLS_PACKAGE + ".AnnotatedResultTools_lookup_McpToolInvoker";
        try (McpToolCompilation compilation = McpToolCompilation.of(annotated)) {
            compilation
                    .result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(invokerFqn, "McpToolResult.text(value)")
                    .assertGeneratedSourceContains(invokerFqn, "OptionalProbe");
        }
    }

    @Test
    @DisplayName("a @NotNull Optional<T> parameter is rejected at compile time, naming the parameter")
    void shouldRejectNotNullOptionalParameter() {
        JavaFileObject requiredOptional = SourceFiles.inline(TOOLS_PACKAGE + ".RequiredOptionalTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import jakarta.validation.constraints.NotNull;
                import java.util.Optional;

                public class RequiredOptionalTools {

                    @Inject
                    public RequiredOptionalTools() {}

                    @McpTool(name = "weather.required_optional", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.")
                            @NotNull Optional<String> city) {
                        return Future.succeededFuture(new WeatherReport(city.orElse(""), 21));
                    }
                }
                """);
        try (McpToolCompilation compilation = McpToolCompilation.of(weatherReport(), requiredOptional)) {
            compilation.result().assertFailed();
            assertEquals(
                    1,
                    compilation.errorsNaming("city"),
                    "a required yet optional parameter must be rejected with one diagnostic naming it");
        }
    }

    @Test
    @DisplayName("a parameter description over 4,096 characters is rejected at compile time")
    void shouldRejectParameterDescriptionOverBound() {
        String atBound = "x".repeat(4096);
        String overBound = "x".repeat(4097);
        String template = """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class LongDescriptionTools {

                    @Inject
                    public LongDescriptionTools() {}

                    @McpTool(name = "weather.long_description", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "%s") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """;
        try (McpToolCompilation control = McpToolCompilation.of(
                weatherReport(),
                SourceFiles.inline(TOOLS_PACKAGE + ".LongDescriptionTools", template.formatted(atBound)))) {
            control.result().assertSuccess();
        }
        try (McpToolCompilation oversized = McpToolCompilation.of(
                weatherReport(),
                SourceFiles.inline(TOOLS_PACKAGE + ".LongDescriptionTools", template.formatted(overBound)))) {
            oversized.result().assertFailed();
            assertEquals(
                    1,
                    oversized.errorsNaming("city", "4096"),
                    "an oversized parameter description must be rejected with one diagnostic naming the bound");
        }
    }

    // ==================================================================================
    // Generated parameter carriers, profile, and access metadata
    // ==================================================================================

    /**
     * The named rows of the parameter carrier, profile and access metadata matrix.
     *
     * @return one row per boundary, named by the behaviour it proves
     */
    static Stream<MatrixRow> parameterMetadataMatrix() {
        return Stream.of(
                new MatrixRow(
                        "shouldEmitCollisionSafeCarrierComponents",
                        McpToolProcessorCompileTest::shouldEmitCollisionSafeCarrierComponents),
                new MatrixRow(
                        "shouldPreserveExternalProtocolNames",
                        McpToolProcessorCompileTest::shouldPreserveExternalProtocolNames),
                new MatrixRow(
                        "shouldEmitTheResolvedProfileIdLiteral",
                        McpToolProcessorCompileTest::shouldEmitTheResolvedProfileIdLiteral),
                new MatrixRow(
                        "shouldResolveGenericParameterMetadata",
                        McpToolProcessorCompileTest::shouldResolveGenericParameterMetadata),
                new MatrixRow(
                        "shouldPropagateValidCascadeAnnotation",
                        McpToolProcessorCompileTest::shouldPropagateValidCascadeAnnotation),
                new MatrixRow(
                        "shouldRejectAnUnresolvableParameterType",
                        McpToolProcessorCompileTest::shouldRejectAnUnresolvableParameterType));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterMetadataMatrix")
    @DisplayName("enforces the parameter carrier, profile and access metadata matrix")
    void shouldEnforceParameterMetadataMatrix(MatrixRow row) throws Throwable {
        row.proof().execute();
    }

    // --- Row 1: collision-safe positional carrier components ---

    /**
     * Two parameters whose protocol names differ but would collide once naively sanitized to Java
     * identifiers ({@code "user-name"} and {@code "user.name"} both sanitize to {@code user_name})
     * emit distinct, positional {@code argument0}/{@code argument1} components — the carrier's
     * collision safety is structural, not name-derived.
     *
     * <p>The mutation is the genuine collision the contract still rejects: two parameters declaring
     * the identical protocol name is ambiguous on the wire and must fail with exactly one diagnostic;
     * renaming the duplicate to a unique protocol name is what the sensitivity proof restores.
     */
    private static void shouldEmitCollisionSafeCarrierComponents() {
        JavaFileObject nearCollisionNames = SourceFiles.inline(TOOLS_PACKAGE + ".CollisionSafeTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class CollisionSafeTools {

                    @Inject
                    public CollisionSafeTools() {}

                    @McpTool(name = "identity.merge", description = "Merge two candidate user names.")
                    public Future<WeatherReport> merge(
                            @McpToolParam(name = "user-name", description = "The first candidate.") String first,
                            @McpToolParam(name = "user.name", description = "The second candidate.") String second) {
                        return Future.succeededFuture(new WeatherReport(first, 0));
                    }
                }
                """);
        try (McpToolCompilation valid = McpToolCompilation.of(weatherReport(), nearCollisionNames)) {
            String invokerFqn = TOOLS_PACKAGE + ".CollisionSafeTools_merge_McpToolInvoker";
            valid.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(invokerFqn, "argument0")
                    .assertGeneratedSourceContains(invokerFqn, "argument1")
                    .assertGeneratedSourceContains(invokerFqn, "@JsonProperty(\"user-name\")")
                    .assertGeneratedSourceContains(invokerFqn, "@JsonProperty(\"user.name\")");
        }

        // Mutation — a genuine duplicate: both parameters declare the identical protocol name. Valid
        // control: rename the second to a unique name.
        JavaFileObject duplicateProtocolName = SourceFiles.inline(TOOLS_PACKAGE + ".DuplicateComponentTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class DuplicateComponentTools {

                    @Inject
                    public DuplicateComponentTools() {}

                    @McpTool(name = "identity.duplicate", description = "Merge two candidate cities.")
                    public Future<WeatherReport> merge(
                            @McpToolParam(name = "city", description = "The first city.") String first,
                            @McpToolParam(name = "city", description = "The second city.") String second) {
                        return Future.succeededFuture(new WeatherReport(first, 0));
                    }
                }
                """);
        try (McpToolCompilation duplicate = McpToolCompilation.of(weatherReport(), duplicateProtocolName)) {
            duplicate.result().assertFailed();
            assertEquals(
                    1,
                    duplicate.errorsNaming("ambiguous", "city"),
                    "two parameters declaring the identical protocol name must be rejected once");
        }

        JavaFileObject renamedDuplicate = SourceFiles.inline(TOOLS_PACKAGE + ".DuplicateComponentTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class DuplicateComponentTools {

                    @Inject
                    public DuplicateComponentTools() {}

                    @McpTool(name = "identity.duplicate", description = "Merge two candidate cities.")
                    public Future<WeatherReport> merge(
                            @McpToolParam(name = "city", description = "The first city.") String first,
                            @McpToolParam(name = "destinationCity", description = "The second city.") String second) {
                        return Future.succeededFuture(new WeatherReport(first, 0));
                    }
                }
                """);
        try (McpToolCompilation renamed = McpToolCompilation.of(weatherReport(), renamedDuplicate)) {
            renamed.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(
                            TOOLS_PACKAGE + ".DuplicateComponentTools_merge_McpToolInvoker", "record Input");
            assertEquals(0, renamed.errorsNaming("ambiguous", "city"), "the renamed duplicate compiles cleanly");
        }
    }

    // --- Row 2: preserved external protocol names ---

    /**
     * A protocol name that is not a legal Java identifier — it contains a hyphen — is preserved
     * verbatim on the wire via {@code @JsonProperty}, while the generated carrier component uses the
     * collision-safe positional identifier.
     */
    private static void shouldPreserveExternalProtocolNames() {
        JavaFileObject nonIdentifierProtocolName =
                SourceFiles.inline(TOOLS_PACKAGE + ".NonIdentifierProtocolTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class NonIdentifierProtocolTools {

                    @Inject
                    public NonIdentifierProtocolTools() {}

                    @McpTool(name = "identity.lookup", description = "Look up a user by external id.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "user-id", description = "The external user id.") String userId) {
                        return Future.succeededFuture(new WeatherReport(userId, 0));
                    }
                }
                """);
        try (McpToolCompilation valid = McpToolCompilation.of(weatherReport(), nonIdentifierProtocolName)) {
            String invokerFqn = TOOLS_PACKAGE + ".NonIdentifierProtocolTools_lookup_McpToolInvoker";
            valid.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(invokerFqn, "@JsonProperty(\"user-id\") String argument0");
        }

        // A Java reserved word is likewise preserved verbatim rather than rejected or mangled.
        JavaFileObject reservedWordProtocolName = SourceFiles.inline(TOOLS_PACKAGE + ".ReservedWordProtocolTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class ReservedWordProtocolTools {

                    @Inject
                    public ReservedWordProtocolTools() {}

                    @McpTool(name = "identity.category", description = "Look up by reserved-word category.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "class", description = "The reserved-word category.") String kind) {
                        return Future.succeededFuture(new WeatherReport(kind, 0));
                    }
                }
                """);
        try (McpToolCompilation reserved = McpToolCompilation.of(weatherReport(), reservedWordProtocolName)) {
            reserved.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(
                            TOOLS_PACKAGE + ".ReservedWordProtocolTools_lookup_McpToolInvoker",
                            "@JsonProperty(\"class\") String argument0");
        }
    }

    // --- Row 3: typed JsonProfileId literal ---

    /**
     * The effective {@code @JsonProfile} id — resolved method-over-type — is emitted as a typed
     * {@code JsonProfileId} literal, not a raw {@code String} constant.
     */
    private static void shouldEmitTheResolvedProfileIdLiteral() {
        JavaFileObject methodOverTypeProfile = SourceFiles.inline(TOOLS_PACKAGE + ".TypedProfileWeatherTools", """
                package com.example.tools;

                import dev.vertique.core.json.JsonProfile;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                @JsonProfile("type-profile")
                public class TypedProfileWeatherTools {

                    @Inject
                    public TypedProfileWeatherTools() {}

                    @JsonProfile("method-profile")
                    @McpTool(name = "weather.typedProfile", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation profiles = McpToolCompilation.of(weatherReport(), methodOverTypeProfile)) {
            String invokerFqn = TOOLS_PACKAGE + ".TypedProfileWeatherTools_lookup_McpToolInvoker";
            profiles.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(invokerFqn, "JsonProfileId JSON_PROFILE")
                    .assertGeneratedSourceContains(invokerFqn, "JsonProfileId.of(\"method-profile\")")
                    .assertGeneratedSourceDoesNotContain(invokerFqn, "String JSON_PROFILE")
                    .assertGeneratedSourceDoesNotContain(invokerFqn, "type-profile");
        }
    }

    // --- Row 4: resolved generic parameter metadata ---

    /**
     * A record parameter and an {@code Optional<T>} parameter both preserve their full generic
     * carrier component type, and the generated {@code List<McpToolParameterMetadata>} pairs each
     * component with its external protocol name and description, in declaration order.
     */
    private static void shouldResolveGenericParameterMetadata() {
        JavaFileObject address = SourceFiles.inline(TOOLS_PACKAGE + ".Address", """
                package com.example.tools;

                public record Address(String city, String zip) {}
                """);
        JavaFileObject genericMetadataTool = SourceFiles.inline(TOOLS_PACKAGE + ".GenericMetadataTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import java.util.Optional;

                public class GenericMetadataTools {

                    @Inject
                    public GenericMetadataTools() {}

                    @McpTool(name = "identity.register", description = "Register an address and nickname.")
                    public Future<WeatherReport> register(
                            @McpToolParam(name = "address", description = "The address to register.") Address address,
                            @McpToolParam(name = "nickname", description = "The optional nickname.")
                            Optional<String> nickname) {
                        return Future.succeededFuture(new WeatherReport(address.city(), 0));
                    }
                }
                """);
        try (McpToolCompilation valid = McpToolCompilation.of(weatherReport(), address, genericMetadataTool)) {
            String invokerFqn = TOOLS_PACKAGE + ".GenericMetadataTools_register_McpToolInvoker";
            valid.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(invokerFqn, "Address argument0")
                    .assertGeneratedSourceContains(invokerFqn, "Optional<String> argument1")
                    .assertGeneratedSourceContains(
                            invokerFqn, "new McpToolParameterMetadata(\"argument0\", \"address\",")
                    .assertGeneratedSourceContains(
                            invokerFqn, "new McpToolParameterMetadata(\"argument1\", \"nickname\",");
        }
    }

    /**
     * {@code @Valid} on a tool parameter is preserved on the generated input carrier so Jakarta
     * Bean Validation can cascade into the materialized application object.
     */
    private static void shouldPropagateValidCascadeAnnotation() {
        JavaFileObject request = SourceFiles.inline(TOOLS_PACKAGE + ".WeatherRequest", """
                package com.example.tools;

                import jakarta.validation.constraints.NotBlank;

                public record WeatherRequest(@NotBlank String location) {}
                """);
        JavaFileObject cascadedTool = SourceFiles.inline(TOOLS_PACKAGE + ".CascadedValidationTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import jakarta.validation.Valid;

                public class CascadedValidationTools {

                    @Inject
                    public CascadedValidationTools() {}

                    @McpTool(name = "weather.cascaded", description = "Validate a weather request.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "request", description = "The request to validate.")
                            @Valid WeatherRequest request) {
                        return Future.succeededFuture(new WeatherReport(request.location(), 21));
                    }
                }
                """);
        try (McpToolCompilation valid = McpToolCompilation.of(weatherReport(), request, cascadedTool)) {
            valid.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(
                            TOOLS_PACKAGE + ".CascadedValidationTools_lookup_McpToolInvoker", "@Valid");
        }
    }

    // --- Row 5: rejected unresolvable parameter type ---

    /**
     * A parameter of a type the compiler cannot resolve is rejected with exactly one diagnostic
     * naming the offending type; the same tool with a resolvable type compiles cleanly.
     */
    private static void shouldRejectAnUnresolvableParameterType() {
        JavaFileObject unresolvableParameter = SourceFiles.inline(TOOLS_PACKAGE + ".UnresolvableParameterTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class UnresolvableParameterTools {

                    @Inject
                    public UnresolvableParameterTools() {}

                    @McpTool(name = "weather.unresolvableParam", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "report", description = "The report to reuse.")
                            StillMissingType report) {
                        return Future.succeededFuture(new WeatherReport("nowhere", 21));
                    }
                }
                """);
        try (McpToolCompilation unresolvable = McpToolCompilation.of(weatherReport(), unresolvableParameter)) {
            unresolvable.result().assertFailed();
            assertEquals(
                    1,
                    unresolvable.errorsNaming("unknown type", "StillMissingType"),
                    "a parameter of an unresolvable type must be rejected, naming the offending type");
        }

        JavaFileObject resolvableParameter = SourceFiles.inline(TOOLS_PACKAGE + ".ResolvableParameterTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class ResolvableParameterTools {

                    @Inject
                    public ResolvableParameterTools() {}

                    @McpTool(name = "weather.resolvableParam", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "report", description = "The report to reuse.")
                            WeatherReport report) {
                        return Future.succeededFuture(new WeatherReport("nowhere", 21));
                    }
                }
                """);
        try (McpToolCompilation resolvable = McpToolCompilation.of(weatherReport(), resolvableParameter)) {
            resolvable.result().assertSuccess();
        }
    }

    // --- Row 1: generation shape ---

    /**
     * The valid {@code WeatherTools} baseline compiles and emits the frozen generation shape: an
     * explicit Dagger module multibinding a package-private invoker that owns a typed {@code Input}
     * carrier and calls the application method directly.
     *
     * <p>The two negatives share this boundary because they are its controls: a package-private tool
     * method must be a compile error rather than a reflective fallback binding, and a tool type with
     * no injectable constructor must be a compile error rather than an unwired module entry.
     */
    private static void shouldGenerateDirectInvokerTypedInputCarrierAndExplicitDaggerModule() {
        try (McpToolCompilation valid = McpToolCompilation.of(weatherReport(), validWeatherTools())) {
            valid.result()
                    .assertSuccess()
                    // Explicit Dagger multibinding module — not a scanned registry.
                    .assertGeneratedSourceContains(GENERATED_MODULE_FQN, "@Module")
                    .assertGeneratedSourceContains(GENERATED_MODULE_FQN, "@Provides")
                    .assertGeneratedSourceContains(GENERATED_MODULE_FQN, "@IntoSet")
                    .assertGeneratedSourceContains(GENERATED_MODULE_FQN, "WeatherTools_lookup_McpToolInvoker")
                    // Package-private invoker carrying the descriptor and the typed input carrier.
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "McpToolInvoker")
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "weather.lookup")
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "record Input")
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "structuredOutputWriter()")
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "requiredClientCapabilities()")
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "Set.of(\"sampling\")")
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "Optional.of(runtime)")
                    .assertGeneratedSourceDoesNotContain(
                            WEATHER_INVOKER_FQN, "public class WeatherTools_lookup_McpToolInvoker")
                    // Direct invocation: the generated body calls lookup(...) and never reflects.
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, ".lookup(")
                    .assertGeneratedSourceDoesNotContain(WEATHER_INVOKER_FQN, "java.lang.reflect");
        }

        // Mutation — reflection fallback: a package-private tool method is rejected, never bound
        // reflectively. Valid control: declare the method `public`.
        JavaFileObject packagePrivateToolMethod = SourceFiles.inline(TOOLS_PACKAGE + ".ReflectiveWeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class ReflectiveWeatherTools {

                    @Inject
                    public ReflectiveWeatherTools() {}

                    @McpTool(name = "weather.reflective", description = "Look up the current weather.")
                    Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation reflective = McpToolCompilation.of(weatherReport(), packagePrivateToolMethod)) {
            reflective.result().assertFailed();
            assertEquals(
                    1,
                    reflective.errorsNaming("lookup", "public"),
                    "a package-private tool method must be rejected as not directly invocable");
        }

        // Mutation — missing wiring: a tool type with no injectable constructor cannot be bound in
        // the generated module. Valid control: add an `@Inject` no-arg constructor.
        JavaFileObject unwiredToolType = SourceFiles.inline(TOOLS_PACKAGE + ".UnwiredWeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;

                public class UnwiredWeatherTools {

                    private final String apiKey;

                    public UnwiredWeatherTools(String apiKey) {
                        this.apiKey = apiKey;
                    }

                    @McpTool(name = "weather.unwired", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation unwired = McpToolCompilation.of(weatherReport(), unwiredToolType)) {
            unwired.result().assertFailed();
            assertEquals(
                    1,
                    unwired.errorsNaming("UnwiredWeatherTools", "@Inject"),
                    "a tool type the generated module cannot wire must be rejected");
        }

        // Mutation — package-private declaring type. The contract requires the declaring
        // Dagger-managed type to be public, not only the tool method. Valid control: `public class`.
        JavaFileObject packagePrivateToolType = SourceFiles.inline(TOOLS_PACKAGE + ".PackagePrivateWeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                class PackagePrivateWeatherTools {

                    @Inject
                    PackagePrivateWeatherTools() {}

                    @McpTool(name = "weather.packagePrivateType", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation packagePrivateType = McpToolCompilation.of(weatherReport(), packagePrivateToolType)) {
            packagePrivateType.result().assertFailed();
            assertEquals(
                    1,
                    packagePrivateType.errorsNaming("PackagePrivateWeatherTools", "public"),
                    "a package-private declaring type must be rejected: the contract requires the declaring"
                            + " Dagger-managed type to be public");
        }

        // Mutation — an overload of the tool method that is not itself annotated. The contract rejects
        // overloaded tool methods unqualified, so an unannotated sibling counts. Valid control: rename
        // the sibling to lookupRange(...).
        JavaFileObject overloadedToolMethod = SourceFiles.inline(TOOLS_PACKAGE + ".OverloadedWeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class OverloadedWeatherTools {

                    @Inject
                    public OverloadedWeatherTools() {}

                    @McpTool(name = "weather.overloaded", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }

                    public Future<WeatherReport> lookup(String city, int days) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation overloaded = McpToolCompilation.of(weatherReport(), overloadedToolMethod)) {
            overloaded.result().assertFailed();
            assertEquals(
                    1,
                    overloaded.errorsNaming("overload", "lookup"),
                    "an overload of a tool method must be rejected even when the sibling is not annotated");
        }
    }

    // --- Row 2: access-mode derivation ---

    /**
     * An unannotated tool resolves no base policy — REST's {@code SecurityPolicy.None} — which
     * publishes as {@code PERMIT_ALL} with no roles and no action; a tool carrying only
     * {@code @RequiresAction} publishes as {@code RESTRICTED} naming that action.
     *
     * <p>The mutation is the annotation conflict the contract names: {@code @RequiresAction}
     * composes with {@code @RolesAllowed} but conflicts with {@code @PermitAll}.
     */
    private static void shouldCompileUnannotatedAsNoneAndActionOnlyAsRestricted() {
        JavaFileObject unannotatedTool = SourceFiles.inline(TOOLS_PACKAGE + ".PublicWeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class PublicWeatherTools {

                    @Inject
                    public PublicWeatherTools() {}

                    @McpTool(name = "weather.public", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        JavaFileObject actionOnlyTool = SourceFiles.inline(TOOLS_PACKAGE + ".ActionOnlyWeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import dev.vertique.security.authz.RequiresAction;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class ActionOnlyWeatherTools {

                    @Inject
                    public ActionOnlyWeatherTools() {}

                    @RequiresAction("weather.city.read")
                    @McpTool(name = "weather.action", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation access = McpToolCompilation.of(weatherReport(), unannotatedTool, actionOnlyTool)) {
            access.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(
                            TOOLS_PACKAGE + ".PublicWeatherTools_lookup_McpToolInvoker", "McpAccessMode.PERMIT_ALL")
                    .assertGeneratedSourceDoesNotContain(
                            TOOLS_PACKAGE + ".PublicWeatherTools_lookup_McpToolInvoker", "McpAccessMode.RESTRICTED")
                    .assertGeneratedSourceContains(
                            TOOLS_PACKAGE + ".ActionOnlyWeatherTools_lookup_McpToolInvoker", "McpAccessMode.RESTRICTED")
                    .assertGeneratedSourceContains(
                            TOOLS_PACKAGE + ".ActionOnlyWeatherTools_lookup_McpToolInvoker", "weather.city.read");
        }

        // Mutation — annotation conflict: @PermitAll and @RequiresAction on the same tool method.
        // Valid control: drop @PermitAll and keep the action-only declaration.
        JavaFileObject conflictingPolicies = SourceFiles.inline(TOOLS_PACKAGE + ".ConflictingWeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import dev.vertique.security.authz.RequiresAction;
                import io.vertx.core.Future;
                import jakarta.annotation.security.PermitAll;
                import jakarta.inject.Inject;

                public class ConflictingWeatherTools {

                    @Inject
                    public ConflictingWeatherTools() {}

                    @PermitAll
                    @RequiresAction("weather.city.read")
                    @McpTool(name = "weather.conflict", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation conflict = McpToolCompilation.of(weatherReport(), conflictingPolicies)) {
            conflict.result().assertFailed();
            assertEquals(
                    1,
                    conflict.errorsNaming("@PermitAll", "@RequiresAction"),
                    "@RequiresAction must conflict with @PermitAll, exactly as it does for REST");
        }

        // Mutation — @Authorized inherited from an overridden interface method. The rejection must run
        // over every policy source tier, exactly as the base-policy and action families do; a tier-blind
        // check accepts this tool and generates an invoker for an Authorized declaration. Valid
        // control: drop @Authorized from the interface method.
        JavaFileObject interfaceAuthorized = SourceFiles.inline(TOOLS_PACKAGE + ".InterfaceAuthorizedTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import dev.vertique.security.authz.Authorized;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                interface AuthorizedLookup {

                    @Authorized
                    Future<WeatherReport> lookup(String city);
                }

                public class InterfaceAuthorizedTools implements AuthorizedLookup {

                    @Inject
                    public InterfaceAuthorizedTools() {}

                    @Override
                    @McpTool(name = "weather.interfaceAuthorized", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation inherited = McpToolCompilation.of(weatherReport(), interfaceAuthorized)) {
            inherited.result().assertFailed();
            assertEquals(
                    1,
                    inherited.errorsNaming("@Authorized", "AuthorizedLookup"),
                    "@Authorized inherited from an overridden interface method must be rejected, naming the"
                            + " source element it was declared on");
        }

        // Mutation — TYPE-level @Authorized on a superclass of the declaring type. Same tier blindness,
        // the type half. Valid control: drop @Authorized from the base class.
        JavaFileObject superclassAuthorized = SourceFiles.inline(TOOLS_PACKAGE + ".SuperclassAuthorizedTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import dev.vertique.security.authz.Authorized;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                @Authorized
                abstract class AuthorizedBaseTools {}

                public class SuperclassAuthorizedTools extends AuthorizedBaseTools {

                    @Inject
                    public SuperclassAuthorizedTools() {}

                    @McpTool(name = "weather.superclassAuthorized", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation inheritedType = McpToolCompilation.of(weatherReport(), superclassAuthorized)) {
            inheritedType.result().assertFailed();
            assertEquals(
                    1,
                    inheritedType.errorsNaming("@Authorized", "AuthorizedBaseTools"),
                    "TYPE-level @Authorized on a superclass must be rejected, naming the source element it was"
                            + " declared on");
        }

        // Mutation — @Authorized inherited from an overridden superclass method. This is the method
        // half of the superclass tier, which neither the interface-method nor the superclass-type
        // fixture reaches: dropping the superclass-method tier from the resolver leaves both of those
        // green. Valid control: drop @Authorized from the base class method.
        JavaFileObject superclassMethodAuthorized =
                SourceFiles.inline(TOOLS_PACKAGE + ".SuperclassMethodAuthorizedTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import dev.vertique.security.authz.Authorized;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                abstract class AuthorizedMethodBaseTools {

                    @Authorized
                    public Future<WeatherReport> lookup(String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }

                public class SuperclassMethodAuthorizedTools extends AuthorizedMethodBaseTools {

                    @Inject
                    public SuperclassMethodAuthorizedTools() {}

                    @Override
                    @McpTool(name = "weather.superclassMethodAuthorized",
                            description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation inheritedSuperclassMethod =
                McpToolCompilation.of(weatherReport(), superclassMethodAuthorized)) {
            inheritedSuperclassMethod.result().assertFailed();
            assertEquals(
                    1,
                    inheritedSuperclassMethod.errorsNaming("@Authorized", "AuthorizedMethodBaseTools.lookup()"),
                    "@Authorized inherited from an overridden superclass method must be rejected, naming the"
                            + " source element it was declared on");
        }

        // Mutation — TYPE-level @Authorized on an implemented interface. This is the type half of the
        // interface tier, the last tier the resolver considers; dropping it leaves every other
        // @Authorized fixture green. Valid control: drop @Authorized from the interface.
        JavaFileObject interfaceTypeAuthorized =
                SourceFiles.inline(TOOLS_PACKAGE + ".InterfaceTypeAuthorizedTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import dev.vertique.security.authz.Authorized;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                @Authorized
                interface AuthorizedToolMarker {}

                public class InterfaceTypeAuthorizedTools implements AuthorizedToolMarker {

                    @Inject
                    public InterfaceTypeAuthorizedTools() {}

                    @McpTool(name = "weather.interfaceTypeAuthorized", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation inheritedInterfaceType =
                McpToolCompilation.of(weatherReport(), interfaceTypeAuthorized)) {
            inheritedInterfaceType.result().assertFailed();
            assertEquals(
                    1,
                    inheritedInterfaceType.errorsNaming("@Authorized", "AuthorizedToolMarker"),
                    "TYPE-level @Authorized on an implemented interface must be rejected, naming the source"
                            + " element it was declared on");
        }

        // Mutation — an action value outside the frozen ActionRef grammar. The generated invoker emits
        // ActionRef.parse(<value>), so a non-canonical value compiles into source that always throws at
        // composition. Valid control: "weather.city.read".
        JavaFileObject invalidActionGrammar = SourceFiles.inline(TOOLS_PACKAGE + ".InvalidActionWeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import dev.vertique.security.authz.RequiresAction;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class InvalidActionWeatherTools {

                    @Inject
                    public InvalidActionWeatherTools() {}

                    @RequiresAction("weather:read")
                    @McpTool(name = "weather.invalidAction", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation invalidAction = McpToolCompilation.of(weatherReport(), invalidActionGrammar)) {
            invalidAction.result().assertFailed();
            assertEquals(
                    1,
                    invalidAction.errorsNaming("@RequiresAction", "weather:read"),
                    "an action value ActionRef.parse can never accept must be rejected at compile time, naming"
                            + " the offending value");
        }
    }

    // --- Row 3: effective JSON profile ---

    /**
     * A method-level {@code @JsonProfile} wins over the declaring type's, and a blank profile id is
     * rejected at compile time rather than surfacing as an unresolvable mapper at composition.
     */
    private static void shouldResolveMethodJsonProfileOverTypeAndRejectBlankValues() {
        JavaFileObject methodOverTypeProfile = SourceFiles.inline(TOOLS_PACKAGE + ".ProfiledWeatherTools", """
                package com.example.tools;

                import dev.vertique.core.json.JsonProfile;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                @JsonProfile("type-profile")
                public class ProfiledWeatherTools {

                    @Inject
                    public ProfiledWeatherTools() {}

                    @JsonProfile("method-profile")
                    @McpTool(name = "weather.profiled", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation profiles = McpToolCompilation.of(weatherReport(), methodOverTypeProfile)) {
            profiles.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(
                            TOOLS_PACKAGE + ".ProfiledWeatherTools_lookup_McpToolInvoker", "method-profile")
                    .assertGeneratedSourceDoesNotContain(
                            TOOLS_PACKAGE + ".ProfiledWeatherTools_lookup_McpToolInvoker", "type-profile");
        }

        // Mutation — blank profile id on the tool method. Valid control: "method-profile".
        JavaFileObject blankMethodProfile = SourceFiles.inline(TOOLS_PACKAGE + ".BlankProfileWeatherTools", """
                package com.example.tools;

                import dev.vertique.core.json.JsonProfile;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                @JsonProfile("type-profile")
                public class BlankProfileWeatherTools {

                    @Inject
                    public BlankProfileWeatherTools() {}

                    @JsonProfile("")
                    @McpTool(name = "weather.blankProfile", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation blank = McpToolCompilation.of(weatherReport(), blankMethodProfile)) {
            blank.result().assertFailed();
            assertEquals(
                    1,
                    blank.errorsNaming("@JsonProfile", "blank"),
                    "a blank @JsonProfile id must be rejected at compile time");
        }

        // Mutation — surrounding whitespace on the profile id. The contract routes the nonblank value
        // through JsonProfileId, which normalizes by trimming; emitting the raw string would select a
        // profile no registry entry can match. Valid control: "strict".
        JavaFileObject untrimmedMethodProfile =
                SourceFiles.inline(TOOLS_PACKAGE + ".UntrimmedProfileWeatherTools", """
                package com.example.tools;

                import dev.vertique.core.json.JsonProfile;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class UntrimmedProfileWeatherTools {

                    @Inject
                    public UntrimmedProfileWeatherTools() {}

                    @JsonProfile("  strict  ")
                    @McpTool(name = "weather.untrimmedProfile", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation untrimmed = McpToolCompilation.of(weatherReport(), untrimmedMethodProfile)) {
            untrimmed
                    .result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(
                            TOOLS_PACKAGE + ".UntrimmedProfileWeatherTools_lookup_McpToolInvoker", "\"strict\"")
                    .assertGeneratedSourceDoesNotContain(
                            TOOLS_PACKAGE + ".UntrimmedProfileWeatherTools_lookup_McpToolInvoker", "\"  strict  \"");
        }
    }

    // --- Row 4: rejection diagnostics ---

    /**
     * Duplicate tool names and every unsupported signature shape fail with exactly one targeted
     * diagnostic each, and — because {@code compile-testing} exposes no generated files for a failed
     * compilation — emit no usable invoker.
     */
    private static void shouldRejectDuplicateNamesAndUnsupportedSignatures() {
        // Mutation — duplicate names. Valid control: rename the second tool to "weather.forecast".
        JavaFileObject duplicateNames = SourceFiles.inline(TOOLS_PACKAGE + ".DuplicateNameTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class DuplicateNameTools {

                    @Inject
                    public DuplicateNameTools() {}

                    @McpTool(name = "weather.lookup", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }

                    @McpTool(name = "weather.lookup", description = "Look up the weather again.")
                    public Future<WeatherReport> lookupAgain(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
        try (McpToolCompilation duplicates = McpToolCompilation.of(weatherReport(), duplicateNames)) {
            duplicates.result().assertFailed();
            assertEquals(
                    1,
                    duplicates.errorsNaming("duplicate", "weather.lookup"),
                    "a duplicate tool name must be reported once, naming the colliding name");
        }

        // Mutation — raw parameter type. Valid control: List<String> cities.
        JavaFileObject rawParameterType = SourceFiles.inline(TOOLS_PACKAGE + ".RawTypeTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import java.util.List;

                public class RawTypeTools {

                    @Inject
                    public RawTypeTools() {}

                    @McpTool(name = "weather.raw", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "cities", description = "The cities to look up.") List cities) {
                        return Future.succeededFuture(new WeatherReport("nowhere", 21));
                    }
                }
                """);
        try (McpToolCompilation raw = McpToolCompilation.of(weatherReport(), rawParameterType)) {
            raw.result().assertFailed();
            assertEquals(
                    1,
                    raw.errorsNaming("raw", "List"),
                    "a raw parameter type has no honest schema and must be rejected");
        }

        // Mutation — wildcard result type. Valid control: Future<List<WeatherReport>>.
        JavaFileObject wildcardReturnType = SourceFiles.inline(TOOLS_PACKAGE + ".WildcardTypeTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import java.util.List;

                public class WildcardTypeTools {

                    @Inject
                    public WildcardTypeTools() {}

                    @McpTool(name = "weather.wildcard", description = "Look up the current weather.")
                    public Future<List<?>> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(List.of());
                    }
                }
                """);
        try (McpToolCompilation wildcard = McpToolCompilation.of(weatherReport(), wildcardReturnType)) {
            wildcard.result().assertFailed();
            assertEquals(
                    1,
                    wildcard.errorsNaming("wildcard", "lookup"),
                    "a wildcard result type has no honest output schema and must be rejected");
        }

        // Mutation — unresolved parameter type. Valid control: WeatherReport report.
        JavaFileObject unresolvedParameterType = SourceFiles.inline(TOOLS_PACKAGE + ".UnresolvedTypeTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class UnresolvedTypeTools {

                    @Inject
                    public UnresolvedTypeTools() {}

                    @McpTool(name = "weather.unresolved", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "report", description = "The report to reuse.") MissingType report) {
                        return Future.succeededFuture(new WeatherReport("nowhere", 21));
                    }
                }
                """);
        try (McpToolCompilation unresolved = McpToolCompilation.of(weatherReport(), unresolvedParameterType)) {
            unresolved.result().assertFailed();
            assertEquals(
                    1,
                    unresolved.errorsNaming("unknown type", "MissingType"),
                    "the processor must name the type it could not resolve, not leave it to javac alone"
                            + " (javac's own 'cannot find symbol' diagnostic matches neither fragment pair,"
                            + " so a silent processor scores 0 here)");
        }

        // Mutation — unsupported input-schema member. Valid control: String city.
        JavaFileObject unsupportedSchemaMember = SourceFiles.inline(TOOLS_PACKAGE + ".UnsupportedSchemaTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import java.io.InputStream;

                public class UnsupportedSchemaTools {

                    @Inject
                    public UnsupportedSchemaTools() {}

                    @McpTool(name = "weather.unsupported", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "source", description = "The source to read.") InputStream source) {
                        return Future.succeededFuture(new WeatherReport("nowhere", 21));
                    }
                }
                """);
        try (McpToolCompilation unsupported = McpToolCompilation.of(weatherReport(), unsupportedSchemaMember)) {
            unsupported.result().assertFailed();
            assertEquals(
                    1,
                    unsupported.errorsNaming("InputStream", "schema"),
                    "a parameter with no JSON schema representation must be rejected");
        }

        // Mutation — a platform type carried as the argument of an application generic. The
        // representability walk must descend into every declared type argument, not only the
        // hard-coded container and map families: an application envelope is neither, so a check that
        // stops at the envelope accepts io.vertx types inside it. Valid control: Envelope<String>.
        JavaFileObject platformInsideApplicationGeneric =
                SourceFiles.inline(TOOLS_PACKAGE + ".GenericEnvelopeTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import io.vertx.core.json.JsonObject;
                import jakarta.inject.Inject;

                public class GenericEnvelopeTools {

                    @Inject
                    public GenericEnvelopeTools() {}

                    @McpTool(name = "weather.genericEnvelope", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "envelope", description = "The envelope to read.")
                            Envelope<JsonObject> envelope) {
                        return Future.succeededFuture(new WeatherReport("nowhere", 21));
                    }
                }
                """);
        try (McpToolCompilation genericEnvelope =
                McpToolCompilation.of(weatherReport(), envelope(), platformInsideApplicationGeneric)) {
            genericEnvelope.result().assertFailed();
            assertEquals(
                    1,
                    genericEnvelope.errorsNaming("JsonObject", "schema"),
                    "a platform type reached through an application generic's type argument has no JSON schema"
                            + " representation and must be rejected — the walk must descend into every declared"
                            + " type argument, not only the container and map families");
        }

        // Control — the same application generic carrying a representable argument still compiles, so
        // the descent rejects the platform argument rather than the generic itself.
        JavaFileObject representableApplicationGeneric =
                SourceFiles.inline(TOOLS_PACKAGE + ".RepresentableEnvelopeTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class RepresentableEnvelopeTools {

                    @Inject
                    public RepresentableEnvelopeTools() {}

                    @McpTool(name = "weather.representableEnvelope", description = "Look up the current weather.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "envelope", description = "The envelope to read.")
                            Envelope<String> envelope) {
                        return Future.succeededFuture(new WeatherReport("nowhere", 21));
                    }
                }
                """);
        try (McpToolCompilation representableEnvelope =
                McpToolCompilation.of(weatherReport(), envelope(), representableApplicationGeneric)) {
            representableEnvelope.result().assertSuccess();
        }

        // Mutation — void return. Valid control: Future<WeatherReport>.
        JavaFileObject voidReturnType = SourceFiles.inline(TOOLS_PACKAGE + ".VoidReturnTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import jakarta.inject.Inject;

                public class VoidReturnTools {

                    @Inject
                    public VoidReturnTools() {}

                    @McpTool(name = "weather.void", description = "Look up the current weather.")
                    public void lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {}
                }
                """);
        try (McpToolCompilation voidReturn = McpToolCompilation.of(voidReturnType)) {
            voidReturn.result().assertFailed();
            assertEquals(
                    1,
                    voidReturn.errorsNaming("void", "lookup"),
                    "a void tool method produces no result content and must be rejected");
        }

        // Mutation — a platform result type. The contract makes RoutingContext and the rest of the
        // platform/SDK families compile errors; io.vertx.core.json.JsonObject exercises the same
        // io.vertx. prefix branch that rejects io.vertx.ext.web.RoutingContext, which is not on this
        // module's test classpath. Valid control: Future<WeatherReport>.
        JavaFileObject platformResultType = SourceFiles.inline(TOOLS_PACKAGE + ".PlatformResultTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import io.vertx.core.json.JsonObject;
                import jakarta.inject.Inject;

                public class PlatformResultTools {

                    @Inject
                    public PlatformResultTools() {}

                    @McpTool(name = "weather.platformResult", description = "Look up the current weather.")
                    public Future<JsonObject> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new JsonObject());
                    }
                }
                """);
        try (McpToolCompilation platformResult = McpToolCompilation.of(weatherReport(), platformResultType)) {
            platformResult.result().assertFailed();
            assertEquals(
                    1,
                    platformResult.errorsNaming("JsonObject", "schema"),
                    "a platform result type has no output schema representation and must be rejected — the"
                            + " representability check must run over results, not only parameters");
        }

        // Mutation — an unsupported plain result type. Valid control: WeatherReport.
        JavaFileObject unsupportedResultType = SourceFiles.inline(TOOLS_PACKAGE + ".UnsupportedResultTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import jakarta.inject.Inject;
                import java.io.InputStream;

                public class UnsupportedResultTools {

                    @Inject
                    public UnsupportedResultTools() {}

                    @McpTool(name = "weather.unsupportedResult", description = "Look up the current weather.")
                    public InputStream lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return InputStream.nullInputStream();
                    }
                }
                """);
        try (McpToolCompilation unsupportedResult = McpToolCompilation.of(unsupportedResultType)) {
            unsupportedResult.result().assertFailed();
            assertEquals(
                    1,
                    unsupportedResult.errorsNaming("InputStream", "schema"),
                    "a result with no JSON schema representation must be rejected");
        }
    }

    // ==================================================================================
    // Typed access policies — generated hook, fail-closed legacy descriptor, compile-time checks
    // ==================================================================================

    private static final String REQUIRES_POLICY = "@dev.vertique.security.authz.RequiresPolicy";

    private static final String ACCESS_POLICY = "dev.vertique.security.authz.AccessPolicy";

    /** Distinctive role literal that must never reach a typed tool's legacy descriptor. */
    private static final String READER_ROLE = "ops-reader";

    private static final String WRITER_ROLE = "ops-writer";

    private static final String READER = "ReaderPolicy";

    private static final String WRITER = "WriterPolicy";

    private static final String OPEN = "OpenPolicy";

    /**
     * The rows of the typed access-policy matrix: each valid declaration form, the inline-only
     * characterization, and every rejected declaration shape paired with its valid control.
     *
     * @return one row per boundary
     */
    static Stream<MatrixRow> typedPolicyMatrix() {
        return Stream.of(
                new MatrixRow(
                        "shouldPublishRolesPolicyAsDenyAllWithHook",
                        McpToolProcessorCompileTest::shouldPublishRolesPolicyAsDenyAllWithHook),
                new MatrixRow(
                        "shouldPublishPublicPolicyAsDenyAllWithHook",
                        McpToolProcessorCompileTest::shouldPublishPublicPolicyAsDenyAllWithHook),
                new MatrixRow(
                        "shouldPublishActionOnlyPolicyAsDenyAllWithHook",
                        McpToolProcessorCompileTest::shouldPublishActionOnlyPolicyAsDenyAllWithHook),
                new MatrixRow(
                        "shouldPublishScopedAuthorizedPolicyAsDenyAllWithHook",
                        McpToolProcessorCompileTest::shouldPublishScopedAuthorizedPolicyAsDenyAllWithHook),
                new MatrixRow(
                        "shouldPreferMethodPolicyOverTypePolicy",
                        McpToolProcessorCompileTest::shouldPreferMethodPolicyOverTypePolicy),
                new MatrixRow(
                        "shouldInheritPolicyFromInterfaceMethod",
                        McpToolProcessorCompileTest::shouldInheritPolicyFromInterfaceMethod),
                new MatrixRow(
                        "shouldInheritPolicyFromSuperclassType",
                        McpToolProcessorCompileTest::shouldInheritPolicyFromSuperclassType),
                new MatrixRow(
                        "shouldInheritPolicyThroughGenericSubstitution",
                        McpToolProcessorCompileTest::shouldInheritPolicyThroughGenericSubstitution),
                new MatrixRow(
                        "shouldIgnoreDeclarationsThatDoNotCorrespondToTheToolMethod",
                        McpToolProcessorCompileTest::shouldIgnoreDeclarationsThatDoNotCorrespondToTheToolMethod),
                new MatrixRow(
                        "shouldPreserveInlineOnlyDescriptorWithoutHook",
                        McpToolProcessorCompileTest::shouldPreserveInlineOnlyDescriptorWithoutHook),
                new MatrixRow(
                        "shouldRejectDistinctMethodPolicyReferences",
                        McpToolProcessorCompileTest::shouldRejectDistinctMethodPolicyReferences),
                new MatrixRow(
                        "shouldRejectDistinctTypePolicyReferences",
                        McpToolProcessorCompileTest::shouldRejectDistinctTypePolicyReferences),
                new MatrixRow(
                        "shouldRejectTypeSetProblemsAMethodOverrideCannotHide",
                        McpToolProcessorCompileTest::shouldRejectTypeSetProblemsAMethodOverrideCannotHide),
                new MatrixRow(
                        "shouldRejectPolicyMixedWithInlineSecurity",
                        McpToolProcessorCompileTest::shouldRejectPolicyMixedWithInlineSecurity),
                new MatrixRow(
                        "shouldRejectMalformedPolicies", McpToolProcessorCompileTest::shouldRejectMalformedPolicies),
                new MatrixRow(
                        "shouldRejectConflictsThroughGenericSubstitution",
                        McpToolProcessorCompileTest::shouldRejectConflictsThroughGenericSubstitution),
                new MatrixRow(
                        "shouldRejectPolicyInaccessibleFromTheGeneratedPackage",
                        McpToolProcessorCompileTest::shouldRejectPolicyInaccessibleFromTheGeneratedPackage));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("typedPolicyMatrix")
    @DisplayName("generates complete typed policy metadata and rejects invalid declarations")
    void shouldGenerateCompleteTypedPolicyMetadata(MatrixRow row) throws Throwable {
        row.proof().execute();
    }

    // --- Valid declarations: hook plus fail-closed legacy descriptor ---

    /**
     * A method-level policy carrying roles: the generated invoker overrides {@code accessPolicy()}
     * with the policy class, and its legacy descriptor is {@code DENY_ALL} with no roles and no
     * action, so an old descriptor-only runtime hides the tool.
     */
    private static void shouldPublishRolesPolicyAsDenyAllWithHook() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("RolesPolicyTools").methodAnnotations(uses(READER));
        try (McpToolCompilation compilation = McpToolCompilation.of(withWeather(readerPolicy(), tool.source()))) {
            assertPublishesTypedPolicy(compilation, tool, READER, READER_ROLE);
        }
    }

    /** A public ({@code @PermitAll}) policy still publishes {@code DENY_ALL}, never {@code PERMIT_ALL}. */
    private static void shouldPublishPublicPolicyAsDenyAllWithHook() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("PublicPolicyTools").methodAnnotations(uses(OPEN));
        try (McpToolCompilation compilation = McpToolCompilation.of(withWeather(openPolicy(), tool.source()))) {
            assertPublishesTypedPolicy(compilation, tool, OPEN);
        }
    }

    /** An action-only policy publishes no action in the legacy descriptor. */
    private static void shouldPublishActionOnlyPolicyAsDenyAllWithHook() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("ActionPolicyTools").methodAnnotations(uses("ActionPolicy"));
        JavaFileObject actionPolicy =
                policy("ActionPolicy", "@dev.vertique.security.authz.RequiresAction(\"weather.city.read\")");
        try (McpToolCompilation compilation = McpToolCompilation.of(withWeather(actionPolicy, tool.source()))) {
            assertPublishesTypedPolicy(compilation, tool, "ActionPolicy", "weather.city.read", "ActionRef.parse");
        }
    }

    /** A scoped {@code @Authorized} policy publishes no scope in the legacy descriptor. */
    private static void shouldPublishScopedAuthorizedPolicyAsDenyAllWithHook() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("ScopedPolicyTools").methodAnnotations(uses("ScopedPolicy"));
        JavaFileObject scopedPolicy =
                policy("ScopedPolicy", "@dev.vertique.security.authz.Authorized(scopes = {\"weather:read\"})");
        try (McpToolCompilation compilation = McpToolCompilation.of(withWeather(scopedPolicy, tool.source()))) {
            assertPublishesTypedPolicy(compilation, tool, "ScopedPolicy", "weather:read");
        }
    }

    /**
     * A type-level policy applies to every tool of the type, and a method-level policy replaces the
     * whole type policy for its own tool.
     */
    private static void shouldPreferMethodPolicyOverTypePolicy() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("TypeLevelTools")
                .typeAnnotations(uses(READER))
                .members(secondTool("lookupOverride", uses(WRITER)));
        String overrideInvoker = TOOLS_PACKAGE + ".TypeLevelTools_lookupOverride_McpToolInvoker";
        try (McpToolCompilation compilation =
                McpToolCompilation.of(withWeather(readerPolicy(), writerPolicy(), tool.source()))) {
            assertPublishesTypedPolicy(compilation, tool, READER, READER_ROLE, WRITER);
            assertTypedInvoker(compilation, tool.fqn(), overrideInvoker, WRITER, WRITER_ROLE, READER);
        }
    }

    /** A policy declared on the interface method the tool method implements is inherited. */
    private static void shouldInheritPolicyFromInterfaceMethod() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("InterfacePolicyTools")
                .supertypes("implements PolicyContract")
                .withOverride();
        JavaFileObject contract = lookupInterface("PolicyContract", "", uses(READER));
        try (McpToolCompilation compilation =
                McpToolCompilation.of(withWeather(readerPolicy(), contract, tool.source()))) {
            assertPublishesTypedPolicy(compilation, tool, READER, READER_ROLE);
        }
    }

    /** A policy declared on a superclass type is inherited by the tools of its subclass. */
    private static void shouldInheritPolicyFromSuperclassType() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("SuperclassPolicyTools").supertypes("extends PolicyBase");
        try (McpToolCompilation compilation = McpToolCompilation.of(
                withWeather(readerPolicy(), typeOnlyClass("PolicyBase", uses(READER)), tool.source()))) {
            assertPublishesTypedPolicy(compilation, tool, READER, READER_ROLE);
        }
    }

    /**
     * A policy declared on a generic parent method is inherited once the tool method's signature
     * corresponds to it after type-argument substitution.
     */
    private static void shouldInheritPolicyThroughGenericSubstitution() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("GenericPolicyTools")
                .supertypes("extends GenericBase<String>")
                .withOverride();
        try (McpToolCompilation compilation = McpToolCompilation.of(
                withWeather(readerPolicy(), genericBase("GenericBase", uses(READER)), tool.source()))) {
            assertPublishesTypedPolicy(compilation, tool, READER, READER_ROLE);
        }
    }

    /**
     * Declarations that only look like the tool method contribute nothing: an overload on a parent, a
     * generic parent method whose substituted signature differs, a static interface method and a
     * private static parent method. Their policies never conflict with the tool's own and never
     * reach a tool that declares none.
     */
    private static void shouldIgnoreDeclarationsThatDoNotCorrespondToTheToolMethod()
            throws ReflectiveOperationException {
        JavaFileObject overloadBase = SourceFiles.inline(TOOLS_PACKAGE + ".OverloadBase", """
                package com.example.tools;

                import io.vertx.core.Future;

                abstract class OverloadBase {
                    %s
                    public Future<WeatherReport> lookup(String city, int days) {
                        return Future.succeededFuture(new WeatherReport(city, days));
                    }
                }
                """.formatted(uses(OPEN)));
        JavaFileObject privateStaticBase =
                SourceFiles.inline(TOOLS_PACKAGE + ".PrivateStaticBase", """
                package com.example.tools;

                import io.vertx.core.Future;

                abstract class PrivateStaticBase {
                    %s
                    private static Future<WeatherReport> lookup(String city) {
                        return Future.succeededFuture(new WeatherReport(city, 0));
                    }
                }
                """.formatted(uses(OPEN)));
        JavaFileObject staticInterface = SourceFiles.inline(TOOLS_PACKAGE + ".StaticLookup", """
                package com.example.tools;

                import io.vertx.core.Future;

                interface StaticLookup {
                    %s
                    static Future<WeatherReport> lookup(String city) {
                        return Future.succeededFuture(new WeatherReport(city, 0));
                    }
                }
                """.formatted(uses(OPEN)));
        JavaFileObject otherArgumentBase =
                SourceFiles.inline(TOOLS_PACKAGE + ".OtherArgumentBase", """
                package com.example.tools;

                import io.vertx.core.Future;

                abstract class OtherArgumentBase<T> {
                    %s
                    public Future<WeatherReport> lookup(T key) {
                        return Future.succeededFuture(new WeatherReport("none", 0));
                    }
                }
                """.formatted(uses(OPEN)));
        ToolClass overloadTool = ToolClass.named("OverloadTools")
                .supertypes("extends OverloadBase")
                .methodAnnotations(uses(READER));
        ToolClass staticTool = ToolClass.named("StaticLookalikeTools")
                .supertypes("implements StaticLookup")
                .methodAnnotations(uses(READER));
        ToolClass otherArgumentTool = ToolClass.named("OtherArgumentTools")
                .supertypes("extends OtherArgumentBase<Integer>")
                .methodAnnotations(uses(READER));
        ToolClass bareTool = ToolClass.named("PrivateStaticLookalikeTools").supertypes("extends PrivateStaticBase");
        try (McpToolCompilation compilation = McpToolCompilation.of(withWeather(
                readerPolicy(),
                openPolicy(),
                overloadBase,
                privateStaticBase,
                staticInterface,
                otherArgumentBase,
                overloadTool.source(),
                staticTool.source(),
                otherArgumentTool.source(),
                bareTool.source()))) {
            assertPublishesTypedPolicy(compilation, overloadTool, READER, READER_ROLE, OPEN);
            assertPublishesTypedPolicy(compilation, staticTool, READER, READER_ROLE, OPEN);
            assertPublishesTypedPolicy(compilation, otherArgumentTool, READER, READER_ROLE, OPEN);
            assertInlineOnlyInvoker(compilation, bareTool);
            compilation
                    .result()
                    .assertGeneratedSourceContains(bareTool.invokerFqn(), "McpAccessMode.PERMIT_ALL")
                    .assertGeneratedSourceDoesNotContain(bareTool.invokerFqn(), OPEN);
        }
    }

    /**
     * An inline-only tool keeps its descriptor and emits no policy hook, so its generated source is
     * unchanged by the typed-policy contract.
     */
    private static void shouldPreserveInlineOnlyDescriptorWithoutHook() throws ReflectiveOperationException {
        ToolClass tool = ToolClass.named("InlineOnlyTools")
                .methodAnnotations("@jakarta.annotation.security.RolesAllowed(\"" + READER_ROLE + "\") "
                        + "@dev.vertique.security.authz.RequiresAction(\"weather.city.read\")");
        try (McpToolCompilation compilation = McpToolCompilation.of(withWeather(tool.source()))) {
            compilation
                    .result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(tool.invokerFqn(), "McpAccessMode.RESTRICTED")
                    .assertGeneratedSourceContains(tool.invokerFqn(), READER_ROLE)
                    .assertGeneratedSourceContains(tool.invokerFqn(), "weather.city.read")
                    .assertGeneratedSourceDoesNotContain(tool.invokerFqn(), "McpAccessMode.DENY_ALL");
            assertInlineOnlyInvoker(compilation, tool);
        }
    }

    // --- Rejected declarations: each diagnosed once, each with a valid control ---

    /**
     * Distinct policies in the complete method set — a parent method of a superclass or interface, or
     * the two methods of an interface diamond — are rejected; the same policy repeated coalesces.
     */
    private static void shouldRejectDistinctMethodPolicyReferences() {
        List<Rejection> cases = new ArrayList<>();
        cases.add(methodConflict(
                "interface parent method",
                lookupInterface("PolicyContract", "", uses(READER)),
                "implements PolicyContract"));
        cases.add(methodConflict(
                "superclass parent method", lookupBaseClass("PolicyContract", uses(READER)), "extends PolicyContract"));
        cases.add(diamondConflict(
                "interface diamond of methods",
                lookupInterface("ReadContract", "", uses(READER)),
                lookupInterface("WriteContract", "", uses(WRITER)),
                lookupInterface("WriteContract", "", uses(READER)),
                "implements ReadContract, WriteContract"));
        assertEachRejectedOnce(cases);
    }

    /**
     * Distinct policies in the complete type set — a superclass, or an interface diamond — are
     * rejected, whether or not a method-level policy also exists.
     */
    private static void shouldRejectDistinctTypePolicyReferences() {
        List<Rejection> cases = new ArrayList<>();
        ToolClass childWriter = ToolClass.named("TypeConflictTools")
                .typeAnnotations(uses(WRITER))
                .supertypes("extends PolicyBase");
        ToolClass childReader = ToolClass.named("TypeConflictTools")
                .typeAnnotations(uses(READER))
                .supertypes("extends PolicyBase");
        JavaFileObject parent = typeOnlyClass("PolicyBase", uses(READER));
        cases.add(new Rejection(
                "superclass type policy",
                fixture(readerPolicy(), writerPolicy(), parent, childWriter.source()),
                fixture(readerPolicy(), writerPolicy(), parent, childReader.source()),
                "TypeConflictTools",
                List.of(READER, WRITER)));

        ToolClass diamond = ToolClass.named("TypeDiamondTools").supertypes("implements ReadMarker, WriteMarker");
        cases.add(new Rejection(
                "interface diamond of type policies",
                fixture(
                        readerPolicy(),
                        writerPolicy(),
                        typeOnlyInterface("ReadMarker", uses(READER)),
                        typeOnlyInterface("WriteMarker", uses(WRITER)),
                        diamond.source()),
                fixture(
                        readerPolicy(),
                        writerPolicy(),
                        typeOnlyInterface("ReadMarker", uses(READER)),
                        typeOnlyInterface("WriteMarker", uses(READER)),
                        diamond.source()),
                "TypeDiamondTools",
                List.of(READER, WRITER)));
        assertEachRejectedOnce(cases);
    }

    /**
     * A method-level policy replaces the type policy, but it must not hide a conflicting or malformed
     * type declaration: the complete type set is validated before selection.
     */
    private static void shouldRejectTypeSetProblemsAMethodOverrideCannotHide() {
        List<Rejection> cases = new ArrayList<>();
        JavaFileObject parent = typeOnlyClass("PolicyBase", uses(READER));
        ToolClass conflicting = ToolClass.named("HiddenConflictTools")
                .typeAnnotations(uses(WRITER))
                .supertypes("extends PolicyBase")
                .methodAnnotations(uses(OPEN));
        ToolClass consistent = ToolClass.named("HiddenConflictTools")
                .typeAnnotations(uses(READER))
                .supertypes("extends PolicyBase")
                .methodAnnotations(uses(OPEN));
        cases.add(new Rejection(
                "conflicting type policies beneath a method override",
                fixture(readerPolicy(), writerPolicy(), openPolicy(), parent, conflicting.source()),
                fixture(readerPolicy(), writerPolicy(), openPolicy(), parent, consistent.source()),
                "HiddenConflictTools",
                List.of(READER, WRITER)));

        ToolClass malformedType = ToolClass.named("HiddenMalformedTools")
                .typeAnnotations(uses("EmptyPolicy"))
                .methodAnnotations(uses(READER));
        ToolClass wellFormedType = ToolClass.named("HiddenMalformedTools")
                .typeAnnotations(uses(READER))
                .methodAnnotations(uses(READER));
        cases.add(new Rejection(
                "malformed type policy beneath a method override",
                fixture(readerPolicy(), policy("EmptyPolicy", ""), malformedType.source()),
                fixture(readerPolicy(), policy("EmptyPolicy", ""), wellFormedType.source()),
                "HiddenMalformedTools",
                List.of("EmptyPolicy")));
        assertEachRejectedOnce(cases);
    }

    /**
     * A policy reference beside an inline {@code @RolesAllowed}, {@code @RequiresAction},
     * {@code @PermitAll} or {@code @Authorized} anywhere on the path is rejected, on the method or on
     * the type.
     */
    private static void shouldRejectPolicyMixedWithInlineSecurity() {
        Map<String, String> inline = new LinkedHashMap<>();
        inline.put("RolesAllowed", "@jakarta.annotation.security.RolesAllowed(\"" + WRITER_ROLE + "\")");
        inline.put("RequiresAction", "@dev.vertique.security.authz.RequiresAction(\"weather.city.read\")");
        inline.put("PermitAll", "@jakarta.annotation.security.PermitAll");
        inline.put("Authorized", "@dev.vertique.security.authz.Authorized");

        List<Rejection> cases = new ArrayList<>();
        ToolClass control = ToolClass.named("MixedInlineTools").methodAnnotations(uses(READER));
        inline.forEach((label, annotation) -> {
            ToolClass mixed = ToolClass.named("MixedInlineTools").methodAnnotations(uses(READER) + " " + annotation);
            cases.add(new Rejection(
                    "method policy beside inline @" + label,
                    fixture(readerPolicy(), mixed.source()),
                    fixture(readerPolicy(), control.source()),
                    "MixedInlineTools",
                    List.of(READER)));
        });
        ToolClass typeMixed = ToolClass.named("MixedInlineTools")
                .typeAnnotations(inline.get("RolesAllowed"))
                .methodAnnotations(uses(READER));
        cases.add(new Rejection(
                "method policy beside an inline type-level @RolesAllowed",
                fixture(readerPolicy(), typeMixed.source()),
                fixture(readerPolicy(), control.source()),
                "MixedInlineTools",
                List.of(READER)));
        assertEachRejectedOnce(cases);
    }

    /**
     * A policy must be a public, non-generic interface extending only {@code AccessPolicy}, declaring
     * no members, carrying at least one well-formed direct requirement and no policy reference, scheme
     * annotation or observable security composition.
     */
    private static void shouldRejectMalformedPolicies() {
        String roles = "@jakarta.annotation.security.RolesAllowed(\"" + READER_ROLE + "\")";
        JavaFileObject schemeStub =
                SourceFiles.inline("io.swagger.v3.oas.annotations.security.SecurityRequirement", """
                package io.swagger.v3.oas.annotations.security;

                import java.lang.annotation.ElementType;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                import java.lang.annotation.Target;

                @Retention(RetentionPolicy.RUNTIME)
                @Target({ElementType.TYPE, ElementType.METHOD})
                public @interface SecurityRequirement {
                    String name();
                }
                """);
        JavaFileObject adminOnly = SourceFiles.inline(TOOLS_PACKAGE + ".AdminOnly", """
                package com.example.tools;

                import java.lang.annotation.ElementType;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                import java.lang.annotation.Target;

                @Retention(RetentionPolicy.CLASS)
                @Target(ElementType.TYPE)
                @jakarta.annotation.security.RolesAllowed("ops-reader")
                public @interface AdminOnly {}
                """);
        JavaFileObject audited = SourceFiles.inline(TOOLS_PACKAGE + ".Audited", """
                package com.example.tools;

                import java.lang.annotation.Documented;
                import java.lang.annotation.ElementType;
                import java.lang.annotation.Retention;
                import java.lang.annotation.RetentionPolicy;
                import java.lang.annotation.Target;

                @Documented
                @Retention(RetentionPolicy.CLASS)
                @Target(ElementType.TYPE)
                public @interface Audited {}
                """);

        List<Rejection> cases = new ArrayList<>();
        cases.add(malformedPolicy(
                "policy that is not public",
                "HiddenPolicy",
                policyDeclaration("HiddenPolicy", roles, "interface HiddenPolicy extends " + ACCESS_POLICY + " {}")));
        cases.add(malformedPolicy(
                "policy that is a class",
                "ClassPolicy",
                policyDeclaration(
                        "ClassPolicy",
                        roles,
                        "public abstract class ClassPolicy implements " + ACCESS_POLICY + " {}")));
        cases.add(malformedPolicy(
                "policy that extends another type",
                "WideningPolicy",
                policyDeclaration(
                        "WideningPolicy",
                        roles,
                        "public interface WideningPolicy extends " + ACCESS_POLICY + ", java.io.Serializable {}")));
        cases.add(malformedPolicy(
                "generic policy",
                "GenericPolicy",
                policyDeclaration(
                        "GenericPolicy", roles, "public interface GenericPolicy<T> extends " + ACCESS_POLICY + " {}")));
        cases.add(malformedPolicy(
                "policy that declares a method",
                "MethodPolicy",
                policyDeclaration(
                        "MethodPolicy",
                        roles,
                        "public interface MethodPolicy extends " + ACCESS_POLICY + " { void check(); }")));
        cases.add(malformedPolicy("policy with no requirement", "EmptyPolicy", policy("EmptyPolicy", "")));
        cases.add(malformedPolicy(
                "policy with an empty role list",
                "EmptyRolesPolicy",
                policy("EmptyRolesPolicy", "@jakarta.annotation.security.RolesAllowed({})")));
        cases.add(malformedPolicy(
                "policy with a blank role",
                "BlankRolePolicy",
                policy("BlankRolePolicy", "@jakarta.annotation.security.RolesAllowed(\" \")")));
        cases.add(malformedPolicy(
                "policy with a malformed action",
                "BadActionPolicy",
                policy("BadActionPolicy", "@dev.vertique.security.authz.RequiresAction(\"NOT_AN_ACTION\")")));
        cases.add(malformedPolicyWith(
                "policy that itself references a policy",
                "ChainedPolicy",
                List.of(readerPolicy()),
                policy("ChainedPolicy", uses(READER)),
                policy("ChainedPolicy", roles)));
        cases.add(malformedPolicyWith(
                "policy carrying a security-scheme annotation",
                "SchemePolicy",
                List.of(schemeStub),
                policy(
                        "SchemePolicy",
                        roles + " @io.swagger.v3.oas.annotations.security.SecurityRequirement(name = \"bearer\")"),
                policy("SchemePolicy", roles)));
        cases.add(malformedPolicyWith(
                "policy composing a CLASS-retained security annotation",
                "ComposedPolicy",
                List.of(adminOnly, audited),
                policy("ComposedPolicy", "@jakarta.annotation.security.PermitAll @AdminOnly"),
                policy("ComposedPolicy", "@jakarta.annotation.security.PermitAll @Audited")));
        assertEachRejectedOnce(cases);
    }

    /**
     * A tool method that implements a generic parent method corresponds to it only after type-argument
     * substitution: a distinct policy on the substituted declaration is a method-set conflict.
     */
    private static void shouldRejectConflictsThroughGenericSubstitution() {
        List<Rejection> cases = new ArrayList<>();
        ToolClass writerTool = ToolClass.named("GenericConflictTools")
                .supertypes("extends GenericBase<String>")
                .methodAnnotations(uses(WRITER))
                .withOverride();
        ToolClass readerTool = ToolClass.named("GenericConflictTools")
                .supertypes("extends GenericBase<String>")
                .methodAnnotations(uses(READER))
                .withOverride();
        JavaFileObject base = genericBase("GenericBase", uses(READER));
        cases.add(new Rejection(
                "generic superclass method",
                fixture(readerPolicy(), writerPolicy(), base, writerTool.source()),
                fixture(readerPolicy(), writerPolicy(), base, readerTool.source()),
                "GenericConflictTools",
                List.of(READER, WRITER)));

        ToolClass interfaceWriter = ToolClass.named("GenericContractTools")
                .supertypes("implements GenericContract<String>")
                .methodAnnotations(uses(WRITER))
                .withOverride();
        ToolClass interfaceReader = ToolClass.named("GenericContractTools")
                .supertypes("implements GenericContract<String>")
                .methodAnnotations(uses(READER))
                .withOverride();
        JavaFileObject contract = SourceFiles.inline(TOOLS_PACKAGE + ".GenericContract", """
                package com.example.tools;

                import io.vertx.core.Future;

                interface GenericContract<T> {
                    %s
                    Future<WeatherReport> lookup(T key);
                }
                """.formatted(uses(READER)));
        cases.add(new Rejection(
                "generic interface method",
                fixture(readerPolicy(), writerPolicy(), contract, interfaceWriter.source()),
                fixture(readerPolicy(), writerPolicy(), contract, interfaceReader.source()),
                "GenericContractTools",
                List.of(READER, WRITER)));
        assertEachRejectedOnce(cases);
    }

    /**
     * A policy the generated invoker cannot name — public, but nested in a private holder of the tool
     * class — is diagnosed at compile time, not as a javac error inside generated code.
     */
    private static void shouldRejectPolicyInaccessibleFromTheGeneratedPackage() {
        Rejection inaccessible = new Rejection(
                "policy nested in a private holder",
                fixture(holderTool("private").source()),
                fixture(holderTool("public").source()),
                "InaccessibleTools",
                List.of("GatedPolicy"));
        assertEachRejectedOnce(List.of(inaccessible));
    }

    private static ToolClass holderTool(String holderAccess) {
        String holder = holderAccess + " static class Holder {"
                + " @jakarta.annotation.security.RolesAllowed(\"" + READER_ROLE + "\")"
                + " public interface GatedPolicy extends " + ACCESS_POLICY + " {} }";
        return ToolClass.named("InaccessibleTools")
                .methodAnnotations(uses("Holder.GatedPolicy"))
                .members(holder);
    }

    // --- Typed-policy fixture builders ---

    /** A class literal reference to a policy: the declaration under test. */
    private static String uses(String policy) {
        return REQUIRES_POLICY + "(" + policy + ".class)";
    }

    private static JavaFileObject policy(String name, String annotations) {
        return policyDeclaration(name, annotations, "public interface " + name + " extends " + ACCESS_POLICY + " {}");
    }

    private static JavaFileObject policyDeclaration(String name, String annotations, String declaration) {
        return SourceFiles.inline(TOOLS_PACKAGE + "." + name, """
                package com.example.tools;

                %s
                %s
                """.formatted(annotations, declaration));
    }

    private static JavaFileObject readerPolicy() {
        return policy(READER, "@jakarta.annotation.security.RolesAllowed(\"" + READER_ROLE + "\")");
    }

    private static JavaFileObject writerPolicy() {
        return policy(WRITER, "@jakarta.annotation.security.RolesAllowed(\"" + WRITER_ROLE + "\")");
    }

    private static JavaFileObject openPolicy() {
        return policy(OPEN, "@jakarta.annotation.security.PermitAll");
    }

    /** A package-private interface declaring the tool method signature with the given annotations. */
    private static JavaFileObject lookupInterface(String name, String typeAnnotations, String methodAnnotations) {
        return SourceFiles.inline(TOOLS_PACKAGE + "." + name, """
                package com.example.tools;

                import io.vertx.core.Future;

                %s
                interface %s {
                    %s
                    Future<WeatherReport> lookup(String city);
                }
                """.formatted(typeAnnotations, name, methodAnnotations));
    }

    /** A package-private abstract class declaring the tool method signature with the given annotations. */
    private static JavaFileObject lookupBaseClass(String name, String methodAnnotations) {
        return SourceFiles.inline(TOOLS_PACKAGE + "." + name, """
                package com.example.tools;

                import io.vertx.core.Future;

                abstract class %s {
                    %s
                    public abstract Future<WeatherReport> lookup(String city);
                }
                """.formatted(name, methodAnnotations));
    }

    /** A package-private abstract class that only carries type-level annotations. */
    private static JavaFileObject typeOnlyClass(String name, String typeAnnotations) {
        return SourceFiles.inline(TOOLS_PACKAGE + "." + name, """
                package com.example.tools;

                %s
                abstract class %s {}
                """.formatted(typeAnnotations, name));
    }

    /** A package-private interface that only carries type-level annotations. */
    private static JavaFileObject typeOnlyInterface(String name, String typeAnnotations) {
        return SourceFiles.inline(TOOLS_PACKAGE + "." + name, """
                package com.example.tools;

                %s
                interface %s {}
                """.formatted(typeAnnotations, name));
    }

    /** A package-private generic abstract class declaring {@code lookup(T)} with the given annotations. */
    private static JavaFileObject genericBase(String name, String methodAnnotations) {
        return SourceFiles.inline(TOOLS_PACKAGE + "." + name, """
                package com.example.tools;

                import io.vertx.core.Future;

                abstract class %s<T> {
                    %s
                    public abstract Future<WeatherReport> lookup(T key);
                }
                """.formatted(name, methodAnnotations));
    }

    /** A second tool method on the same type, so one type can declare a type policy and an override. */
    private static String secondTool(String methodName, String methodAnnotations) {
        return """
                @McpTool(name = "policy.%s", description = "Look up the current weather.")
                %s
                public Future<WeatherReport> %s(
                        @McpToolParam(name = "city", description = "The city to look up.") String city) {
                    return Future.succeededFuture(new WeatherReport(city, 21));
                }
                """.formatted(methodName.toLowerCase(Locale.ROOT), methodAnnotations, methodName);
    }

    /**
     * One public Dagger-managed tool type with a single {@code lookup} tool method; every typed-policy
     * declaration under test is placed through its type annotations, supertypes, method annotations
     * and extra members.
     */
    private record ToolClass(
            String name,
            String typeAnnotations,
            String supertypes,
            String methodAnnotations,
            String members,
            boolean overriding) {

        static ToolClass named(String name) {
            return new ToolClass(name, "", "", "", "", false);
        }

        ToolClass typeAnnotations(String value) {
            return new ToolClass(name, value, supertypes, methodAnnotations, members, overriding);
        }

        ToolClass supertypes(String value) {
            return new ToolClass(name, typeAnnotations, value, methodAnnotations, members, overriding);
        }

        ToolClass methodAnnotations(String value) {
            return new ToolClass(name, typeAnnotations, supertypes, value, members, overriding);
        }

        ToolClass members(String value) {
            return new ToolClass(name, typeAnnotations, supertypes, methodAnnotations, value, overriding);
        }

        ToolClass withOverride() {
            return new ToolClass(name, typeAnnotations, supertypes, methodAnnotations, members, true);
        }

        String fqn() {
            return TOOLS_PACKAGE + "." + name;
        }

        String invokerFqn() {
            return fqn() + "_lookup_McpToolInvoker";
        }

        JavaFileObject source() {
            return SourceFiles.inline(fqn(), """
                    package com.example.tools;

                    import dev.vertique.mcp.annotation.McpTool;
                    import dev.vertique.mcp.annotation.McpToolParam;
                    import io.vertx.core.Future;
                    import jakarta.inject.Inject;

                    %s
                    public class %s %s {

                        @Inject
                        public %s() {}

                        %s
                        %s
                        @McpTool(name = "policy.%s", description = "Look up the current weather.")
                        public Future<WeatherReport> lookup(
                                @McpToolParam(name = "city", description = "The city to look up.") String city) {
                            return Future.succeededFuture(new WeatherReport(city, 21));
                        }

                        %s
                    }
                    """.formatted(
                            typeAnnotations,
                            name,
                            supertypes,
                            name,
                            overriding ? "@Override" : "",
                            methodAnnotations,
                            name.toLowerCase(Locale.ROOT),
                            members));
        }
    }

    private static JavaFileObject[] withWeather(JavaFileObject... sources) {
        return withWeather(List.of(sources));
    }

    private static JavaFileObject[] withWeather(List<JavaFileObject> sources) {
        List<JavaFileObject> all = new ArrayList<>();
        all.add(weatherReport());
        all.addAll(sources);
        return all.toArray(JavaFileObject[]::new);
    }

    private static List<JavaFileObject> fixture(JavaFileObject... sources) {
        return List.of(sources);
    }

    // --- Rejection cases ---

    /**
     * One declaration the processor must reject exactly once, and the minimal valid control that
     * compiles.
     *
     * @param label    what makes the declaration invalid
     * @param invalid  the rejected source set
     * @param control  the same source set with the offending declaration made valid
     * @param tool     the tool type every diagnostic must name
     * @param policies the policies of which every diagnostic must name at least one
     */
    private record Rejection(
            String label,
            List<JavaFileObject> invalid,
            List<JavaFileObject> control,
            String tool,
            List<String> policies) {}

    private static Rejection methodConflict(String label, JavaFileObject parent, String supertypes) {
        ToolClass conflicting = ToolClass.named("MethodConflictTools")
                .supertypes(supertypes)
                .methodAnnotations(uses(WRITER))
                .withOverride();
        ToolClass identical = ToolClass.named("MethodConflictTools")
                .supertypes(supertypes)
                .methodAnnotations(uses(READER))
                .withOverride();
        return new Rejection(
                label,
                fixture(readerPolicy(), writerPolicy(), parent, conflicting.source()),
                fixture(readerPolicy(), writerPolicy(), parent, identical.source()),
                "MethodConflictTools",
                List.of(READER, WRITER));
    }

    private static Rejection diamondConflict(
            String label,
            JavaFileObject first,
            JavaFileObject conflictingSecond,
            JavaFileObject identicalSecond,
            String supertypes) {
        ToolClass tool =
                ToolClass.named("MethodDiamondTools").supertypes(supertypes).withOverride();
        return new Rejection(
                label,
                fixture(readerPolicy(), writerPolicy(), first, conflictingSecond, tool.source()),
                fixture(readerPolicy(), writerPolicy(), first, identicalSecond, tool.source()),
                "MethodDiamondTools",
                List.of(READER, WRITER));
    }

    private static Rejection malformedPolicy(String label, String policyName, JavaFileObject malformed) {
        return malformedPolicyWith(label, policyName, List.of(), malformed, policy(policyName, validRoles()));
    }

    private static Rejection malformedPolicyWith(
            String label,
            String policyName,
            List<JavaFileObject> shared,
            JavaFileObject malformed,
            JavaFileObject control) {
        ToolClass tool = ToolClass.named("MalformedPolicyTools").methodAnnotations(uses(policyName));
        List<JavaFileObject> invalid = new ArrayList<>(shared);
        invalid.add(malformed);
        invalid.add(tool.source());
        List<JavaFileObject> valid = new ArrayList<>(shared);
        valid.add(control);
        valid.add(tool.source());
        return new Rejection(label, invalid, valid, "MalformedPolicyTools", List.of(policyName));
    }

    private static String validRoles() {
        return "@jakarta.annotation.security.RolesAllowed(\"" + READER_ROLE + "\")";
    }

    // --- Assertions ---

    /**
     * Asserts every case compiles on its own as plain Java, is rejected by the processor with exactly
     * one error that names the tool and a policy, and that its control compiles with the processor.
     */
    private static void assertEachRejectedOnce(List<Rejection> cases) {
        assertAll(cases.stream().map(rejection -> () -> assertRejectedOnce(rejection)));
    }

    private static void assertRejectedOnce(Rejection rejection) {
        JavaFileObject[] invalidSources = withWeather(rejection.invalid());
        ProcessorTestHarness.run(new ValidatesNothing(), invalidSources).assertSuccess();

        try (McpToolCompilation control = McpToolCompilation.of(withWeather(rejection.control()))) {
            control.result().assertSuccess();
        }
        try (McpToolCompilation rejected = McpToolCompilation.of(invalidSources)) {
            rejected.result().assertFailed();
            assertEquals(
                    1,
                    rejected.errorsNamingAnyOf(rejection.tool(), rejection.policies()),
                    rejection.label() + ": must be diagnosed once, naming " + rejection.tool() + " and "
                            + rejection.policies());
        }
    }

    /**
     * Asserts a typed tool's invoker: the policy hook source, the fail-closed legacy descriptor, no
     * trace of the policy's requirements in that descriptor, and the loaded hook.
     */
    private static void assertPublishesTypedPolicy(
            McpToolCompilation compilation, ToolClass tool, String policy, String... absentFromInvoker)
            throws ReflectiveOperationException {
        assertTypedInvoker(compilation, tool.fqn(), tool.invokerFqn(), policy, absentFromInvoker);
    }

    private static void assertTypedInvoker(
            McpToolCompilation compilation,
            String toolFqn,
            String invokerFqn,
            String policy,
            String... absentFromInvoker)
            throws ReflectiveOperationException {
        ProcessorTestHarness.Result result = compilation
                .result()
                .assertSuccess()
                .assertGeneratedSourceContains(invokerFqn, "accessPolicy()")
                .assertGeneratedSourceContains(invokerFqn, "Optional.of(" + policy + ".class)")
                .assertGeneratedSourceContains(invokerFqn, "McpAccessMode.DENY_ALL")
                .assertGeneratedSourceDoesNotContain(invokerFqn, "McpAccessMode.RESTRICTED")
                .assertGeneratedSourceDoesNotContain(invokerFqn, "McpAccessMode.PERMIT_ALL");
        for (String absent : absentFromInvoker) {
            result.assertGeneratedSourceDoesNotContain(invokerFqn, absent);
        }

        Class<?> invokerType = result.loadGeneratedClass(invokerFqn);
        Method hook = declaredAccessPolicy(invokerType);
        if (hook == null) {
            fail(invokerFqn + " declares no accessPolicy() hook");
        }
        hook.setAccessible(true);
        Object published = hook.invoke(instantiate(result, toolFqn, invokerType));
        assertEquals(
                Optional.of(result.loadGeneratedClass(TOOLS_PACKAGE + "." + policy)),
                published,
                invokerFqn + " must publish its policy through the hook");
    }

    /** Asserts an inline-only invoker emits no policy hook at all, in source or in the loaded class. */
    private static void assertInlineOnlyInvoker(McpToolCompilation compilation, ToolClass tool) {
        ProcessorTestHarness.Result result = compilation
                .result()
                .assertSuccess()
                .assertGeneratedSourceDoesNotContain(tool.invokerFqn(), "accessPolicy");
        assertNull(
                declaredAccessPolicy(result.loadGeneratedClass(tool.invokerFqn())),
                tool.invokerFqn() + " must not override the policy hook");
    }

    private static Method declaredAccessPolicy(Class<?> invokerType) {
        try {
            return invokerType.getDeclaredMethod("accessPolicy");
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /**
     * Instantiates a generated invoker over the compiled runtime stubs, so its hook can be read from
     * the loaded class: the stub factory hands back a bare runtime and the input processor is an inert
     * proxy, which is all the constructor touches.
     */
    private static Object instantiate(ProcessorTestHarness.Result result, String toolFqn, Class<?> invokerType)
            throws ReflectiveOperationException {
        ClassLoader loader = result.generatedClassLoader();
        Object tool = loader.loadClass(toolFqn).getDeclaredConstructor().newInstance();
        Object factory = loader.loadClass("dev.vertique.mcp.server.runtime.McpToolRuntimeFactory")
                .getDeclaredConstructor()
                .newInstance();
        Class<?> processorType = loader.loadClass("dev.vertique.sanitization.processing.InputObjectProcessor");
        Object processor =
                Proxy.newProxyInstance(loader, new Class<?>[] {processorType}, (proxy, method, arguments) -> null);
        Constructor<?> constructor = invokerType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return constructor.newInstance(tool, factory, processor, Optional.empty());
    }

    /** A processor that validates and generates nothing; proves a fixture is valid Java on its own. */
    private static final class ValidatesNothing extends AbstractProcessor {

        @Override
        public Set<String> getSupportedAnnotationTypes() {
            return Set.of("*");
        }

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return SourceVersion.latestSupported();
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
            return false;
        }
    }

    // --- Shared fixture sources ---

    /**
     * The structured result type every weather fixture returns.
     *
     * @return the {@code com.example.tools.WeatherReport} source
     */
    private static JavaFileObject weatherReport() {
        return SourceFiles.inline(TOOLS_PACKAGE + ".WeatherReport", """
                package com.example.tools;

                public record WeatherReport(String city, int temperatureCelsius) {}
                """);
    }

    /**
     * An application generic: neither a supported container nor a map, so it is the shape that proves
     * the representability walk descends into every declared type argument.
     *
     * @return the {@code com.example.tools.Envelope} source
     */
    private static JavaFileObject envelope() {
        return SourceFiles.inline(TOOLS_PACKAGE + ".Envelope", """
                package com.example.tools;

                public record Envelope<T>(T payload) {}
                """);
    }

    /**
     * The valid {@code WeatherTools} baseline: a Dagger-managed type with one public, uniquely named
     * tool method returning a structured result. This is also the control declaration the
     * sensitivity proof restores.
     *
     * @return the {@code com.example.tools.WeatherTools} source
     */
    private static JavaFileObject validWeatherTools() {
        return SourceFiles.inline(TOOLS_PACKAGE + ".WeatherTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class WeatherTools {

                    @Inject
                    public WeatherTools() {}

                    @McpTool(
                            name = "weather.lookup",
                            description = "Look up the current weather for a city.",
                            requiredClientCapabilities = {"sampling"})
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);
    }

    // ==================================================================================
    // Per-type opt-out
    // ==================================================================================

    @Test
    @DisplayName("a tool type annotated @NoAutoWire gets no invoker and no module binding")
    void shouldSkipToolTypeAnnotatedNoAutoWire() {
        JavaFileObject optedOut = SourceFiles.inline(TOOLS_PACKAGE + ".ManualWeatherTools", """
                package com.example.tools;

                import dev.vertique.codegen.NoAutoWire;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;

                @NoAutoWire
                public class ManualWeatherTools {

                    @McpTool(name = "weather.manual", description = "Look up the weather, bound by hand.")
                    public Future<WeatherReport> lookup(
                            @McpToolParam(name = "city", description = "The city to look up.") String city) {
                        return Future.succeededFuture(new WeatherReport(city, 21));
                    }
                }
                """);

        // Alone: nothing is emitted, and the type's declarations are not even validated
        // (it has no injectable constructor, which would otherwise be an error).
        try (McpToolCompilation alone = McpToolCompilation.of(weatherReport(), optedOut)) {
            alone.result().assertSuccess().assertNoWarnings();
            assertNoGeneratedSource(alone, GENERATED_MODULE_FQN);
            assertNoGeneratedSource(alone, TOOLS_PACKAGE + ".ManualWeatherTools_lookup_McpToolInvoker");
        }

        // Beside an un-annotated tool type: only that type is bound.
        try (McpToolCompilation mixed = McpToolCompilation.of(weatherReport(), optedOut, validWeatherTools())) {
            mixed.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(GENERATED_MODULE_FQN, "WeatherTools_lookup_McpToolInvoker")
                    .assertGeneratedSourceDoesNotContain(GENERATED_MODULE_FQN, "ManualWeatherTools")
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "weather.lookup");
            assertNoGeneratedSource(mixed, TOOLS_PACKAGE + ".ManualWeatherTools_lookup_McpToolInvoker");
        }
    }

    @Test
    @DisplayName("an un-annotated tool type still generates an invoker and module binding")
    void shouldStillGenerateForToolTypeWithoutNoAutoWire() {
        try (McpToolCompilation valid = McpToolCompilation.of(weatherReport(), validWeatherTools())) {
            valid.result()
                    .assertSuccess()
                    .assertGeneratedSourceContains(GENERATED_MODULE_FQN, "WeatherTools_lookup_McpToolInvoker")
                    .assertGeneratedSourceContains(WEATHER_INVOKER_FQN, "weather.lookup");
        }
    }

    @Test
    @DisplayName("a generic structured result is written as a TypeRef literal that evaluates to the declared type")
    void genericStructuredOutputIsATypeRef() throws Exception {
        // Given a tool method returning Future<List<Item>>, compiled with a factory that records the type
        JavaFileObject itemTools = SourceFiles.inline(TOOLS_PACKAGE + ".ItemTools", """
                package com.example.tools;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import java.util.List;

                public class ItemTools {

                    public record Item(String name) {}

                    @Inject
                    public ItemTools() {}

                    @McpTool(name = "items.list", description = "List the items.")
                    public Future<List<Item>> list(
                            @McpToolParam(name = "prefix", description = "The name prefix.") String prefix) {
                        return Future.succeededFuture(List.of());
                    }
                }
                """);
        JavaFileObject recordingFactory =
                SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolRuntimeFactory", """
                package dev.vertique.mcp.server.runtime;

                import dev.vertique.core.json.JsonProfileId;
                import dev.vertique.mcp.tool.McpToolAccess;
                import dev.vertique.mcp.tool.McpToolAnnotations;
                import java.lang.reflect.Type;
                import java.util.List;

                public final class McpToolRuntimeFactory {
                    public static Type recordedStructuredOutputType;

                    public <I> McpToolRuntime<I> create(
                            String name,
                            String title,
                            String description,
                            McpToolAnnotations annotations,
                            Class<I> inputCarrierType,
                            Type structuredOutputType,
                            List<McpToolParameterMetadata> parameters,
                            JsonProfileId declaredJsonProfile,
                            McpToolAccess access) {
                        recordedStructuredOutputType = structuredOutputType;
                        return new McpToolRuntime<>();
                    }
                }
                """);
        ProcessorTestHarness.Result result = ProcessorTestHarness.run(
                new McpToolProcessor(),
                itemTools,
                recordingFactory,
                McpToolCompilation.mcpToolParameterMetadataStub(),
                McpToolCompilation.mcpToolRuntimeStub(),
                McpToolCompilation.inputObjectProcessorStub(),
                McpToolCompilation.effectiveInputPoliciesStub());
        result.assertSuccess();

        // When the generated invoker source is read and the invoker is constructed
        String invokerFqn = TOOLS_PACKAGE + ".ItemTools_list_McpToolInvoker";
        result.assertGeneratedSourceContains(invokerFqn, "new dev.vertique.core.reflect.TypeRef<");
        Class<?> invokerType = result.loadGeneratedClass(invokerFqn);
        Constructor<?> constructor = invokerType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Object[] arguments = new Object[constructor.getParameterCount()];
        Class<?> factoryType = result.loadGeneratedClass("dev.vertique.mcp.server.runtime.McpToolRuntimeFactory");
        for (int i = 0; i < arguments.length; i++) {
            Class<?> parameterType = constructor.getParameterTypes()[i];
            if (parameterType == Optional.class) {
                arguments[i] = Optional.empty();
            } else if (parameterType.isInterface()) {
                arguments[i] = Proxy.newProxyInstance(
                        result.generatedClassLoader(), new Class<?>[] {parameterType}, (p, m, a) -> null);
            } else {
                arguments[i] = parameterType.getDeclaredConstructor().newInstance();
            }
        }
        constructor.newInstance(arguments);

        // Then the recorded structured-output type equals the method's generic result type
        Type recorded =
                (Type) factoryType.getField("recordedStructuredOutputType").get(null);
        Method tool = result.loadGeneratedClass(TOOLS_PACKAGE + ".ItemTools").getMethod("list", String.class);
        Type declared = ((ParameterizedType) tool.getGenericReturnType()).getActualTypeArguments()[0];
        assertEquals(declared, recorded);
    }

    private static void assertNoGeneratedSource(McpToolCompilation compilation, String fqn) {
        boolean present = compilation.result().compilation().generatedSourceFiles().stream()
                .anyMatch(file -> file.getName().endsWith(fqn.replace('.', '/') + ".java"));
        assertEquals(false, present, fqn + " must not be generated");
    }

    // --- Framework construction ---

    /**
     * One named row of the matrix. {@link #toString()} is the row name so the parameterized display
     * name is exactly the row identifier.
     *
     * @param rowName the row identifier
     * @param proof   the row's inline input delta and decisive assertions
     */
    private record MatrixRow(String rowName, Executable proof) {

        @Override
        public String toString() {
            return rowName;
        }
    }

    /**
     * A single {@link McpToolProcessor} compilation over an in-memory source set.
     *
     * <p>{@code compile-testing} holds both the fixture sources and every generated file in an
     * in-memory file manager owned by the {@code Compilation}. Releasing that compilation and its
     * source list is therefore the complete deletion of the fixture's temporary sources and
     * generated output — and {@link #close()} does it from try-with-resources, so it runs on every
     * exit path, including an assertion failure inside the block.
     */
    private static final class McpToolCompilation implements AutoCloseable {

        private final List<JavaFileObject> sources;
        private ProcessorTestHarness.Result result;

        private McpToolCompilation(List<JavaFileObject> sources, ProcessorTestHarness.Result result) {
            this.sources = sources;
            this.result = result;
        }

        /**
         * Compiles the given sources once with the real processor, plus the always-present runtime
         * stubs every generated invoker now references: {@link #mcpToolParameterMetadataStub()},
         * {@link #mcpToolRuntimeFactoryStub()}, {@link #mcpToolRuntimeStub()},
         * {@link #inputObjectProcessorStub()}, and {@link #effectiveInputPoliciesStub()}.
         *
         * @param sources the fixture sources; must not be empty
         * @return the open compilation, to be used in try-with-resources
         */
        static McpToolCompilation of(JavaFileObject... sources) {
            List<JavaFileObject> retained = new ArrayList<>(List.of(sources));
            retained.add(mcpToolParameterMetadataStub());
            retained.add(mcpToolRuntimeFactoryStub());
            retained.add(mcpToolRuntimeStub());
            retained.add(inputObjectProcessorStub());
            retained.add(effectiveInputPoliciesStub());
            return new McpToolCompilation(
                    retained,
                    ProcessorTestHarness.run(new McpToolProcessor(), retained.toArray(JavaFileObject[]::new)));
        }

        /**
         * A compiled stub of {@code dev.vertique.mcp.server.runtime.McpToolParameterMetadata}, the
         * frozen runtime record every parameterized tool's generated invoker references by name.
         *
         * <p>{@code vertique-mcp-server} is deliberately not a dependency of this module
         * and must not
         * become one even at test scope — it test-depends on this module's own output, so the
         * reverse edge would be a reactor cycle, not merely an unwanted coupling — so this test
         * declares a stub of that exact runtime type, under its exact FQN, in the compiled source set.
         * This lets {@code compile-testing} compile generated source that references the runtime type
         * even though it is outside this module's dependency graph.
         *
         * @return the {@code dev.vertique.mcp.server.runtime.McpToolParameterMetadata} stub source
         */
        private static JavaFileObject mcpToolParameterMetadataStub() {
            return SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolParameterMetadata", """
                    package dev.vertique.mcp.server.runtime;

                    public record McpToolParameterMetadata(
                            String carrierComponentName, String externalName, String description) {}
                    """);
        }

        /**
         * A compiled stub of {@code dev.vertique.mcp.server.runtime.McpToolRuntimeFactory}:
         * every generated invoker's {@code @Inject} constructor now takes one as a
         * parameter and calls {@code create(...)} on it to obtain its runtime binding. Same rationale
         * and constraint as {@link #mcpToolParameterMetadataStub()} — {@code vertique-mcp-server}
         * cannot become a dependency of this module.
         *
         * @return the {@code dev.vertique.mcp.server.runtime.McpToolRuntimeFactory} stub source
         */
        private static JavaFileObject mcpToolRuntimeFactoryStub() {
            return SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolRuntimeFactory", """
                    package dev.vertique.mcp.server.runtime;

                    import dev.vertique.core.json.JsonProfileId;
                    import dev.vertique.mcp.tool.McpToolAccess;
                    import dev.vertique.mcp.tool.McpToolAnnotations;
                    import java.lang.reflect.Type;
                    import java.util.List;

                    public final class McpToolRuntimeFactory {
                        public <I> McpToolRuntime<I> create(
                                String name,
                                String title,
                                String description,
                                McpToolAnnotations annotations,
                                Class<I> inputCarrierType,
                                Type structuredOutputType,
                                List<McpToolParameterMetadata> parameters,
                                JsonProfileId declaredJsonProfile,
                                McpToolAccess access) {
                            return new McpToolRuntime<>();
                        }
                    }
                    """);
        }

        /**
         * A compiled stub of {@code dev.vertique.mcp.server.runtime.McpToolRuntime}:
         * every generated invoker retains one, obtained from
         * {@link #mcpToolRuntimeFactoryStub()}, and calls {@code descriptor()},
         * {@code materializeArguments(...)}, and {@code fieldNameResolver()} on it. An Optional-reaching
         * tool's invoker additionally calls {@code verifyOptionalMaterialization(...)} once during
         * construction. Same rationale and constraint as
         * {@link #mcpToolParameterMetadataStub()}.
         *
         * @return the {@code dev.vertique.mcp.server.runtime.McpToolRuntime} stub source
         */
        private static JavaFileObject mcpToolRuntimeStub() {
            return SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolRuntime", """
                    package dev.vertique.mcp.server.runtime;

                    import dev.vertique.core.input.InputFieldNameResolver;
                    import dev.vertique.mcp.tool.McpStructuredOutputWriter;
                    import dev.vertique.mcp.tool.McpToolDescriptor;
                    import java.io.IOException;
                    import java.io.OutputStream;
                    import java.util.Map;
                    import java.util.Optional;
                    import java.util.function.Function;

                    public final class McpToolRuntime<I> implements McpStructuredOutputWriter {
                        public McpToolDescriptor descriptor() {
                            return null;
                        }

                        public I materializeArguments(Map<String, Object> normalizedArguments) {
                            return null;
                        }

                        public InputFieldNameResolver fieldNameResolver() {
                            return null;
                        }

                        @Override
                        public void write(Object value, OutputStream destination) throws IOException {
                        }

                        public <P> void verifyOptionalMaterialization(
                                Class<P> probeType, Function<P, Optional<?>> valueAccessor) {
                        }
                    }
                    """);
        }

        /**
         * A compiled stub of {@code dev.vertique.sanitization.processing.InputObjectProcessor}:
         * every generated invoker's {@code @Inject} constructor now takes one as a
         * parameter and calls {@code precomputeFieldNameResolution(...)} once during construction and
         * {@code processInput(...)} once per {@code prepare()}. {@code vertique-sanitization} is
         * deliberately not a dependency of this module for the same reason
         * {@code vertique-mcp-server} is not: the generated invoker's dependency footprint
         * is a runtime concern of the application composing it, not of this annotation-processor
         * module, and duplicating the constraint scope here rather than only for the mcp-server edge
         * keeps this module's own dependency graph independent of what the invoker it emits will need
         * at application build time.
         *
         * @return the {@code dev.vertique.sanitization.processing.InputObjectProcessor} stub source
         */
        private static JavaFileObject inputObjectProcessorStub() {
            return SourceFiles.inline("dev.vertique.sanitization.processing.InputObjectProcessor", """
                    package dev.vertique.sanitization.processing;

                    import dev.vertique.core.input.InputFieldNameResolver;
                    import dev.vertique.core.input.InputLocation;
                    import java.lang.reflect.Type;

                    public interface InputObjectProcessor {
                        void precomputeFieldNameResolution(Type declaredType, InputFieldNameResolver resolver);

                        Object processInput(
                                Object input,
                                Type targetType,
                                EffectiveInputPolicies policies,
                                InputLocation location,
                                InputFieldNameResolver nameResolver);
                    }
                    """);
        }

        /**
         * A compiled stub of {@code dev.vertique.sanitization.processing.EffectiveInputPolicies}:
         * every generated invoker's {@code prepare()} passes the frozen {@code NONE}
         * literal to {@code processInput(...)} (declared per-field policies are
         * discovered from the carrier's own annotations, never passed as invocation-level policies).
         * Same rationale and constraint as {@link #inputObjectProcessorStub()}.
         *
         * @return the {@code dev.vertique.sanitization.processing.EffectiveInputPolicies} stub source
         */
        private static JavaFileObject effectiveInputPoliciesStub() {
            return SourceFiles.inline("dev.vertique.sanitization.processing.EffectiveInputPolicies", """
                    package dev.vertique.sanitization.processing;

                    import java.util.List;

                    public record EffectiveInputPolicies(List<Class<?>> canonicalizers, List<Class<?>> sanitizers) {
                        public static final EffectiveInputPolicies NONE =
                                new EffectiveInputPolicies(List.of(), List.of());
                    }
                    """);
        }

        /**
         * Returns the compilation outcome.
         *
         * @return the harness result
         */
        ProcessorTestHarness.Result result() {
            if (result == null) {
                throw new IllegalStateException("compilation output was already released");
            }
            return result;
        }

        /**
         * Counts the {@code ERROR} diagnostics whose message names every given fragment.
         *
         * <p>Matching is case-insensitive substring matching: the contract fixes which boundary and
         * which offending symbol a diagnostic must name, not its exact wording.
         *
         * @param fragments the fragments a matching message must all contain
         * @return the number of matching error diagnostics
         */
        int errorsNaming(String... fragments) {
            return (int) result().compilation().diagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .map(d -> d.getMessage(Locale.ROOT))
                    .filter(Objects::nonNull)
                    .map(message -> message.toLowerCase(Locale.ROOT))
                    .filter(message -> Stream.of(fragments)
                            .allMatch(fragment -> message.contains(fragment.toLowerCase(Locale.ROOT))))
                    .count();
        }

        /**
         * Counts the {@code ERROR} diagnostics whose message names the required fragment and at least
         * one of the alternative fragments (case-insensitive substring matching).
         *
         * @param required the fragment every matching message must contain
         * @param anyOf    the fragments of which a matching message must contain at least one
         * @return the number of matching error diagnostics
         */
        int errorsNamingAnyOf(String required, List<String> anyOf) {
            return (int) result().compilation().diagnostics().stream()
                    .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                    .map(d -> d.getMessage(Locale.ROOT))
                    .filter(Objects::nonNull)
                    .map(message -> message.toLowerCase(Locale.ROOT))
                    .filter(message -> message.contains(required.toLowerCase(Locale.ROOT)))
                    .filter(message ->
                            anyOf.stream().anyMatch(fragment -> message.contains(fragment.toLowerCase(Locale.ROOT))))
                    .count();
        }

        @Override
        public void close() {
            sources.clear();
            result = null;
        }
    }
}
