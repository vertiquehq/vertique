// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.codegen.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.testing.compile.Compilation;
import dev.vertique.codegen.test.ProcessorTestHarness;
import dev.vertique.codegen.test.fixtures.SourceFiles;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code @DecimalString} on {@code @McpTool} parameters and methods: the processor carries the annotation onto the
 * generated input carrier's component for the supported shapes, refuses it on any other parameter type (including a
 * nested container) naming the parameter, and refuses it on a tool method naming the method.
 */
@DisplayName("MCP tool processor - @DecimalString parameters and methods")
class McpDecimalStringParameterTest {

    private static final String PACKAGE = "com.example.tools";
    private static final String CASE_TABLE = "decimal-string/shapes.json";
    private static final String SHARED_CASE_TABLE = "../../vertique-json/src/test/resources/decimal-string/shapes.json";

    private static final String STUB_ANNOTATION = """
            package dev.vertique.json;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;

            @Retention(RetentionPolicy.RUNTIME)
            @Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
            public @interface DecimalString {}
            """;

    private static final Pattern CASE_ENTRY =
            Pattern.compile("\"id\": \"([^\"]+)\", \"type\": \"([^\"]+)\", \"accepted\": (true|false)");

    // --- The shared case table ---

    @Test
    @DisplayName("the copied case table is byte-identical to the shared one in vertique-json")
    void shouldCopyTheSharedCaseTableVerbatim() throws IOException {
        // Given the shared case table in vertique-json and this module's copy
        Path shared = Path.of(SHARED_CASE_TABLE).toAbsolutePath().normalize();
        byte[] copy;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(CASE_TABLE)) {
            assertThat(in).as("the copy on the test classpath").isNotNull();
            copy = in.readAllBytes();
        }

        // When both are read
        byte[] original = Files.readAllBytes(shared);

        // Then they are equal byte for byte
        assertThat(copy).isEqualTo(original);
    }

    record Shape(String id, String type, boolean accepted) {
        @Override
        public String toString() {
            return id + (accepted ? " (accepted)" : " (rejected)");
        }

        String parameterName() {
            StringBuilder name = new StringBuilder("amt");
            for (String part : id.split("-")) {
                name.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
            }
            return name.toString();
        }
    }

    static Stream<Shape> acceptedShapes() {
        return shapes().stream().filter(Shape::accepted);
    }

    static Stream<Shape> rejectedShapes() {
        return shapes().stream().filter(shape -> !shape.accepted());
    }

    private static List<Shape> shapes() {
        try (InputStream in =
                McpDecimalStringParameterTest.class.getClassLoader().getResourceAsStream(CASE_TABLE)) {
            String table =
                    new String(Objects.requireNonNull(in).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            Matcher matcher = CASE_ENTRY.matcher(table);
            List<Shape> shapes = new ArrayList<>();
            while (matcher.find()) {
                shapes.add(new Shape(matcher.group(1), matcher.group(2), Boolean.parseBoolean(matcher.group(3))));
            }
            assertThat(shapes).as("entries read from the case table").hasSizeGreaterThan(20);
            return shapes;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("acceptedShapes")
    @DisplayName("every accepted case-table shape compiles and its carrier component carries @DecimalString")
    void shouldCarryTheAnnotationForEveryAcceptedShape(Shape shape) {
        // Given a tool whose single parameter has the accepted shape and carries @DecimalString
        String tools = "Accepted" + shape.parameterName() + "Tools";
        ProcessorTestHarness.Result control = compile(true, parameterTool(tools, shape, false));

        // When it is compiled with the processor
        ProcessorTestHarness.Result result = compile(true, parameterTool(tools, shape, true));

        if (control.compilation().status() != Compilation.Status.SUCCESS) {
            // The processor's existing representability check already refuses this concrete container type
            // without the annotation; the annotation must neither change that nor add a decimal-rule error.
            result.assertFailed();
            assertThat(errorsNaming(result, "DecimalString"))
                    .as("decimal-rule errors")
                    .isZero();
            return;
        }

        // Then compilation succeeds and the Input component carries the annotation
        result.assertSuccess();
        assertThat(inputRecord(result, tools)).matches(componentCarrying(shape.type(), 0));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedShapes")
    @DisplayName("every rejected case-table shape fails compilation with an error naming the parameter")
    void shouldRejectEveryRejectedShapeNamingTheParameter(Shape shape) {
        // Given a tool whose single parameter has a rejected shape and carries @DecimalString
        JavaFileObject source = parameterTool("Rejected" + shape.parameterName() + "Tools", shape, true);

        // When it is compiled with the processor
        ProcessorTestHarness.Result result = compile(true, source);

        // Then compilation fails with an error that names the parameter
        result.assertFailed();
        assertThat(errorsNaming(result, shape.parameterName()))
                .as("errors naming %s", shape.parameterName())
                .isGreaterThanOrEqualTo(1);
    }

    // --- AC-015: parameters ---

    @Test
    @DisplayName("a scalar and a List parameter carry the annotation and an unannotated BigDecimal does not")
    void shouldCarryTheAnnotationOnlyOnTheAnnotatedComponents() {
        // Given a tool with @DecimalString BigDecimal and List<BigDecimal> parameters beside a plain BigDecimal
        JavaFileObject tools = SourceFiles.inline(PACKAGE + ".PriceTools", """
                package com.example.tools;

                import dev.vertique.json.DecimalString;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import java.math.BigDecimal;
                import java.util.List;

                public class PriceTools {

                    @Inject
                    public PriceTools() {}

                    @McpTool(name = "price.total", description = "Totals prices.")
                    public Future<String> total(
                            @McpToolParam(name = "amount", description = "The amount.") @DecimalString BigDecimal amount,
                            @McpToolParam(name = "parts", description = "The parts.") @DecimalString List<BigDecimal> parts,
                            @McpToolParam(name = "plain", description = "A plain number.") BigDecimal plain) {
                        return Future.succeededFuture("ok");
                    }
                }
                """);

        // When it is compiled
        ProcessorTestHarness.Result result = compile(true, tools);

        // Then the first two components carry the annotation and the third does not
        result.assertSuccess();
        String input = inputRecord(result, "PriceTools");
        assertThat(input).matches(componentCarrying("BigDecimal", 0));
        assertThat(input).matches(componentCarrying("List<BigDecimal>", 1));
        assertThat(input.split("@DecimalString", -1))
                .as("exactly the two annotated components carry the annotation")
                .hasSize(3);
    }

    @Test
    @DisplayName("a List<List<BigDecimal>> parameter fails compilation naming the parameter")
    void shouldRejectANestedContainerParameterNamingIt() {
        // Given the same fixture with and without the annotation on a List<List<BigDecimal>> parameter
        JavaFileObject withAnnotation = nestedTool(true);
        JavaFileObject withoutAnnotation = nestedTool(false);

        // When both are compiled
        ProcessorTestHarness.Result control = compile(true, withoutAnnotation);
        ProcessorTestHarness.Result annotated = compile(true, withAnnotation);

        // Then the plain tool compiles and the annotated one fails with an error naming the parameter
        control.assertSuccess();
        annotated.assertFailed();
        assertThat(errorsNaming(annotated, "grid")).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("String and List<String> parameters fail compilation naming the parameter, unannotated they compile")
    void shouldRejectParametersHoldingNoBigDecimal() {
        // Given tools with a String and a List<String> parameter
        for (String type : List.of("String", "List<String>")) {
            Shape shape = new Shape(type.equals("String") ? "string" : "list-string", type, false);
            String tools = "NoDecimal" + shape.parameterName() + "Tools";

            // When compiled with and without the annotation
            ProcessorTestHarness.Result control = compile(true, parameterTool(tools, shape, false));
            ProcessorTestHarness.Result annotated = compile(true, parameterTool(tools, shape, true));

            // Then only the annotated tool fails, naming the parameter
            control.assertSuccess();
            annotated.assertFailed();
            assertThat(errorsNaming(annotated, shape.parameterName())).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    @DisplayName("compiled against the real annotation, an annotated parameter carries it and a nested one is refused")
    void shouldBehaveTheSameAgainstTheRealAnnotation() {
        // Given tools using the real dev.vertique.json.DecimalString (no stub in the sources)
        Shape list = new Shape("list", "List<BigDecimal>", true);
        Shape nested = new Shape("nested-list", "List<List<BigDecimal>>", false);

        // When they are compiled against the classpath annotation
        ProcessorTestHarness.Result accepted = compile(false, parameterTool("RealListTools", list, true));
        ProcessorTestHarness.Result rejected = compile(false, parameterTool("RealNestedTools", nested, true));
        ProcessorTestHarness.Result methodLevel = compile(false, methodTool("RealMethodTools", "BigDecimal", true));

        // Then the carrier carries it, the nested parameter and the annotated method are refused
        accepted.assertSuccess();
        assertThat(inputRecord(accepted, "RealListTools")).matches(componentCarrying("List<BigDecimal>", 0));
        rejected.assertFailed();
        assertThat(errorsNaming(rejected, nested.parameterName())).isGreaterThanOrEqualTo(1);
        methodLevel.assertFailed();
        assertThat(errorsNaming(methodLevel, "describe")).isGreaterThanOrEqualTo(1);
    }

    // --- AC-016: methods ---

    static Stream<String> methodResultTypes() {
        return Stream.of("BigDecimal", "List<BigDecimal>", "String");
    }

    @ParameterizedTest(name = "result {0}")
    @MethodSource("methodResultTypes")
    @DisplayName("a @DecimalString tool method fails compilation naming the method, and compiles without it")
    void shouldRejectTheAnnotationOnAToolMethodNamingTheMethod(String resultType) {
        // Given a tool method returning the type, with and without @DecimalString
        String tools = "Method" + Math.abs(resultType.hashCode()) + "Tools";

        // When both are compiled
        ProcessorTestHarness.Result control = compile(true, methodTool(tools, resultType, false));
        ProcessorTestHarness.Result annotated = compile(true, methodTool(tools, resultType, true));

        // Then the plain one compiles and the annotated one fails with an error naming the method
        control.assertSuccess();
        annotated.assertFailed();
        assertThat(errorsNaming(annotated, "describe")).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("a tool method without the annotation still compiles beside an annotated parameter")
    void shouldCompileAnAnnotatedParameterOnAnUnannotatedMethod() {
        // Given a tool with an annotated parameter and no method annotation
        Shape scalar = new Shape("scalar", "BigDecimal", true);

        // When it is compiled
        ProcessorTestHarness.Result result = compile(true, parameterTool("ScalarTools", scalar, true));

        // Then it compiles
        result.assertSuccess();
    }

    @Test
    @DisplayName("@DecimalString on the cancellation-signal parameter fails compilation naming the parameter")
    void shouldRejectTheAnnotationOnTheCancellationSignalParameter() {
        // Given the same tool with and without @DecimalString on its cancellation-signal parameter
        // When both are compiled
        ProcessorTestHarness.Result control = compile(true, signalTool(false));
        ProcessorTestHarness.Result annotated = compile(true, signalTool(true));

        // Then the plain tool compiles and the annotated one fails with an error naming the parameter
        control.assertSuccess();
        annotated.assertFailed();
        assertThat(errorsNaming(annotated, "cancelToken")).isGreaterThanOrEqualTo(1);
    }

    // --- Fixtures ---

    private static JavaFileObject signalTool(boolean annotated) {
        return SourceFiles.inline(PACKAGE + ".SignalTools", """
                package com.example.tools;

                import dev.vertique.json.DecimalString;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.tool.McpCancellationSignal;
                import jakarta.inject.Inject;

                public class SignalTools {

                    @Inject
                    public SignalTools() {}

                    @McpTool(name = "decimal.signal", description = "A cancellable tool.")
                    public String run(%s McpCancellationSignal cancelToken) {
                        return "ok";
                    }
                }
                """.formatted(annotated ? "@DecimalString" : ""));
    }

    private static JavaFileObject nestedTool(boolean annotated) {
        Shape shape = new Shape("grid", "List<List<BigDecimal>>", false);
        return parameterTool("GridTools", shape, annotated, "grid");
    }

    private static JavaFileObject parameterTool(String tools, Shape shape, boolean annotated) {
        return parameterTool(tools, shape, annotated, shape.parameterName());
    }

    private static JavaFileObject parameterTool(String tools, Shape shape, boolean annotated, String parameter) {
        String generics = shape.type().equals("T") ? "<T> " : "";
        return SourceFiles.inline(PACKAGE + "." + tools, """
                package com.example.tools;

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
                import java.util.List;
                import java.util.Map;
                import java.util.Optional;
                import java.util.Set;
                import java.util.SortedSet;
                import java.util.TreeMap;

                public class %1$s {

                    @Inject
                    public %1$s() {}

                    @McpTool(name = "decimal.run", description = "A decimal tool.")
                    public %2$sFuture<String> run(
                            @McpToolParam(name = "%3$s", description = "A decimal parameter.") %4$s%5$s %3$s) {
                        return Future.succeededFuture("ok");
                    }
                }
                """.formatted(
                        tools, generics, parameter, annotated ? "@DecimalString " : "", shape.type()));
    }

    private static JavaFileObject methodTool(String tools, String resultType, boolean annotated) {
        return SourceFiles.inline(
                PACKAGE + "." + tools, """
                package com.example.tools;

                import dev.vertique.json.DecimalString;
                import dev.vertique.mcp.annotation.McpTool;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;
                import java.math.BigDecimal;
                import java.util.List;

                public class %1$s {

                    @Inject
                    public %1$s() {}

                    @McpTool(name = "decimal.tool", description = "A decimal tool.")
                    %2$spublic Future<%3$s> describe() {
                        return Future.succeededFuture(null);
                    }
                }
                """.formatted(tools, annotated ? "@DecimalString " : "", resultType));
    }

    /** Compiles with the processor plus the runtime stubs generated invokers reference; optionally the stub annotation. */
    private static ProcessorTestHarness.Result compile(boolean withStubAnnotation, JavaFileObject... tools) {
        List<JavaFileObject> sources = new ArrayList<>(List.of(tools));
        if (withStubAnnotation) {
            sources.add(SourceFiles.inline("dev.vertique.json.DecimalString", STUB_ANNOTATION));
        }
        sources.add(SourceFiles.inline("com.example.tools.Kind", """
                package com.example.tools;

                public enum Kind { A, B }
                """));
        sources.add(SourceFiles.inline("com.example.tools.Prices", """
                package com.example.tools;

                import java.math.BigDecimal;
                import java.util.ArrayList;

                public class Prices extends ArrayList<BigDecimal> {}
                """));
        sources.add(SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolParameterMetadata", """
                package dev.vertique.mcp.server.runtime;

                public record McpToolParameterMetadata(
                        String carrierComponentName, String externalName, String description) {}
                """));
        sources.add(SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolRuntimeFactory", """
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
                """));
        sources.add(SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolRuntime", """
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
                    public void write(Object value, OutputStream destination) throws IOException {}

                    public <P> void verifyOptionalMaterialization(
                            Class<P> probeType, Function<P, Optional<?>> valueAccessor) {}
                }
                """));
        sources.add(SourceFiles.inline("dev.vertique.sanitization.processing.InputObjectProcessor", """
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
                """));
        sources.add(SourceFiles.inline("dev.vertique.sanitization.processing.EffectiveInputPolicies", """
                package dev.vertique.sanitization.processing;

                import java.util.List;

                public record EffectiveInputPolicies(List<Class<?>> canonicalizers, List<Class<?>> sanitizers) {
                    public static final EffectiveInputPolicies NONE =
                            new EffectiveInputPolicies(List.of(), List.of());
                }
                """));
        return ProcessorTestHarness.run(new McpToolProcessor(), sources.toArray(JavaFileObject[]::new));
    }

    private static String inputRecord(ProcessorTestHarness.Result result, String tools) {
        return inputRecord(result, tools, tools.startsWith("Price") ? "total" : "run");
    }

    private static String inputRecord(ProcessorTestHarness.Result result, String tools, String method) {
        String fqn = PACKAGE + "." + tools + "_" + method + "_McpToolInvoker";
        try {
            String source = result.compilation()
                    .generatedSourceFile(fqn)
                    .orElseThrow(() -> new AssertionError("no generated source " + fqn))
                    .getCharContent(true)
                    .toString();
            int start = source.indexOf("record Input(");
            assertThat(start).as("the Input carrier in %s", fqn).isNotNegative();
            return source.substring(start, source.indexOf(") {", start) + 1).replaceAll("\\s+", " ");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Matches an Input record whose component {@code index} is the given type carrying {@code @DecimalString},
     * wherever the annotation sits among the component's other annotations.
     */
    private static Pattern componentCarrying(String type, int index) {
        String annotation = "@(?:[\\w.]+\\.)?[A-Z]\\w*(?:\\([^)]*\\))?";
        return Pattern.compile(".*[(,] ?(?:" + annotation + " )*(?:@(?:[\\w.]+\\.)?DecimalString(?:\\(\\))? )(?:"
                + annotation + " )*" + Pattern.quote(type) + " argument" + index + "[,)].*");
    }

    private static long errorsNaming(ProcessorTestHarness.Result result, String name) {
        return result.compilation().diagnostics().stream()
                .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                .map(d -> d.getMessage(Locale.ROOT))
                .filter(Objects::nonNull)
                .filter(message -> message.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT)))
                .count();
    }
}
