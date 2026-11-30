// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.codegen.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.vertique.codegen.test.ProcessorTestHarness;
import dev.vertique.codegen.test.fixtures.SourceFiles;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpInputRejectionException;
import dev.vertique.mcp.tool.McpToolInvoker;
import io.vertx.core.Future;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The emitted {@code prepare()} converts the arguments through the tool's JSON profile without naming a Jackson
 * type: a {@link JsonCodecException} from {@code materializeArguments} answers the same invalid-arguments rejection
 * as an {@link IllegalArgumentException} or a {@link ClassCastException}, and the generated source names no type
 * from {@code com.fasterxml.jackson.core} or {@code com.fasterxml.jackson.databind}.
 *
 * <p>The fixture tool is compiled with the real processor against stubs of the runtime types the generated
 * invoker references ({@code vertique-mcp-server} is not a dependency of this module). The runtime stub throws
 * whatever failure the test arms, and the input-processor stub hands the arguments through unchanged, so a call
 * to {@code prepare()} reaches the materialization stage directly.
 */
@DisplayName("MCP tool invoker emitter - argument conversion through the tool profile")
class McpToolInvokerEmitterProfileTest {

    private static final String TOOLS_PACKAGE = "com.example.profile";
    private static final String TOOLS_FQN = TOOLS_PACKAGE + ".LookupTools";
    private static final String INVOKER_FQN = TOOLS_PACKAGE + ".LookupTools_lookup_McpToolInvoker";
    private static final String RUNTIME_STUB_FQN = "dev.vertique.mcp.server.runtime.McpToolRuntime";
    private static final String MATERIALIZATION_MESSAGE = "Invalid tool arguments: materialization failed";

    /** A catch clause and the first statement of its body, in JavaPoet's emitted layout. */
    private static final Pattern CATCH_CLAUSE =
            Pattern.compile("\\}\\s*catch\\s*\\(([^)]*)\\)\\s*\\{\\s*([^;]*;)", Pattern.DOTALL);

    private static final Pattern JACKSON_CORE_OR_DATABIND =
            Pattern.compile("com\\.fasterxml\\.jackson\\.(core|databind)\\b");

    private static ProcessorTestHarness.Result compiled;

    @BeforeAll
    static void compileFixtureTool() {
        compiled = ProcessorTestHarness.run(
                new McpToolProcessor(),
                lookupTools(),
                parameterMetadataStub(),
                runtimeFactoryStub(),
                runtimeStub(),
                inputObjectProcessorStub(),
                effectiveInputPoliciesStub());
        compiled.assertSuccess();
    }

    @Test
    @DisplayName("a profile conversion failure answers the invalid-arguments rejection, with the failure as its cause")
    void shouldRejectAProfileConversionFailureAsInvalidArguments() throws Exception {
        // Given a generated invoker whose runtime fails conversion with the profile's codec exception
        JsonCodecException conversionFailure =
                new JsonCodecException("conversion detail that must not reach the caller", null);
        McpToolInvoker invoker = invokerWhoseMaterializationThrows(conversionFailure);

        // When prepare() runs on well-formed arguments
        Throwable thrown = catchThrowable(() -> invoker.prepare(Map.of("city", "Helsinki"), NOT_CANCELLED));

        // Then it is the fixed invalid-arguments rejection of the materialization stage, carrying no detail,
        // and its cause is that very conversion failure (the earlier sanitization stage answers a different text)
        assertThat(thrown).isInstanceOf(McpInputRejectionException.class);
        assertThat(thrown.getMessage()).isEqualTo(MATERIALIZATION_MESSAGE);
        assertThat(thrown.getCause()).isSameAs(conversionFailure);
    }

    @Test
    @DisplayName("an IllegalArgumentException or ClassCastException from conversion still answers the same rejection")
    void shouldKeepRejectingTheExistingConversionFailures() throws Exception {
        for (RuntimeException failure :
                List.of(new IllegalArgumentException("mapper detail"), new ClassCastException("cast detail"))) {
            // Given a generated invoker whose runtime fails conversion with the failure
            McpToolInvoker invoker = invokerWhoseMaterializationThrows(failure);

            // When prepare() runs
            Throwable thrown = catchThrowable(() -> invoker.prepare(Map.of("city", "Helsinki"), NOT_CANCELLED));

            // Then it is the same fixed rejection, caused by that failure
            assertThat(thrown).as(failure.getClass().getSimpleName()).isInstanceOf(McpInputRejectionException.class);
            assertThat(thrown.getMessage())
                    .as(failure.getClass().getSimpleName())
                    .isEqualTo(MATERIALIZATION_MESSAGE);
            assertThat(thrown.getCause()).as(failure.getClass().getSimpleName()).isSameAs(failure);
        }
    }

    @Test
    @DisplayName(
            "the materialization catch names JsonCodecException beside IllegalArgumentException and ClassCastException")
    void shouldCatchJsonCodecExceptionAroundMaterializeArguments() throws IOException {
        // Given the generated invoker's source
        String source = generatedInvokerSource();

        // When the catch clause that follows the materializeArguments call is located
        int call = source.indexOf(".materializeArguments(");
        assertThat(call).as("prepare() calls materializeArguments").isPositive();
        Matcher clause = CATCH_CLAUSE.matcher(source);
        assertThat(clause.find(call))
                .as("a catch clause follows materializeArguments")
                .isTrue();
        List<String> caught = List.of(
                        clause.group(1).replaceAll("\\s+\\w+$", "").split("\\|"))
                .stream()
                .map(String::strip)
                .map(type -> type.substring(type.lastIndexOf('.') + 1))
                .toList();

        // Then it catches the codec exception beside the two existing types and rethrows the input rejection
        assertThat(caught)
                .containsExactlyInAnyOrder("IllegalArgumentException", "ClassCastException", "JsonCodecException");
        assertThat(clause.group(2)).contains("McpInputRejectionException").contains(MATERIALIZATION_MESSAGE);
    }

    @Test
    @DisplayName("the generated invoker names no Jackson core or databind type")
    void shouldNameNoJacksonCoreOrDatabindType() throws IOException {
        // Given the generated invoker's source
        String source = generatedInvokerSource();

        // When it is searched for Jackson core and databind names, imports and fully qualified names alike
        List<String> offenders = source.lines()
                .filter(line -> JACKSON_CORE_OR_DATABIND.matcher(line).find())
                .toList();

        // Then there are none (the carrier's own annotation package is not one of them)
        assertThat(offenders).isEmpty();
    }

    // --- Fixture wiring ---

    private static final McpCancellationSignal NOT_CANCELLED = new McpCancellationSignal() {
        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public Future<Void> cancelled() {
            return Future.succeededFuture();
        }
    };

    private static String generatedInvokerSource() throws IOException {
        Optional<JavaFileObject> generated = compiled.compilation().generatedSourceFile(INVOKER_FQN);
        assertThat(generated).as("generated invoker %s", INVOKER_FQN).isPresent();
        return generated.get().getCharContent(true).toString();
    }

    /** Builds the generated invoker over the stubs, with the runtime stub armed to throw {@code failure}. */
    private static McpToolInvoker invokerWhoseMaterializationThrows(RuntimeException failure) throws Exception {
        ClassLoader loader = compiled.generatedClassLoader();
        Field armed = compiled.loadGeneratedClass(RUNTIME_STUB_FQN).getField("materializationFailure");
        armed.set(null, failure);

        Object tool =
                compiled.loadGeneratedClass(TOOLS_FQN).getDeclaredConstructor().newInstance();
        Object factory = compiled.loadGeneratedClass("dev.vertique.mcp.server.runtime.McpToolRuntimeFactory")
                .getDeclaredConstructor()
                .newInstance();
        Class<?> processorType = loader.loadClass("dev.vertique.sanitization.processing.InputObjectProcessor");
        Object passThrough = Proxy.newProxyInstance(
                loader,
                new Class<?>[] {processorType},
                (proxy, method, arguments) -> method.getName().equals("processInput") ? arguments[0] : null);
        Class<?> invokerType = compiled.loadGeneratedClass(INVOKER_FQN);
        Constructor<?> constructor = invokerType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return (McpToolInvoker) constructor.newInstance(tool, factory, passThrough, Optional.empty());
    }

    private static JavaFileObject lookupTools() {
        return SourceFiles.inline(TOOLS_FQN, """
                package com.example.profile;

                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class LookupTools {

                    @Inject
                    public LookupTools() {}

                    @McpTool(name = "profile.lookup", description = "Looks a city up.")
                    public Future<String> lookup(@McpToolParam(name = "city", description = "The city.") String city) {
                        return Future.succeededFuture(city);
                    }
                }
                """);
    }

    // --- Runtime stubs (same shapes the generation matrix compiles against) ---

    private static JavaFileObject parameterMetadataStub() {
        return SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolParameterMetadata", """
                package dev.vertique.mcp.server.runtime;

                public record McpToolParameterMetadata(
                        String carrierComponentName, String externalName, String description) {}
                """);
    }

    private static JavaFileObject runtimeFactoryStub() {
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

    /** A runtime whose {@code materializeArguments} throws the armed failure. */
    private static JavaFileObject runtimeStub() {
        return SourceFiles.inline(RUNTIME_STUB_FQN, """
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
                    public static RuntimeException materializationFailure;

                    public McpToolDescriptor descriptor() {
                        return null;
                    }

                    public I materializeArguments(Map<String, Object> normalizedArguments) {
                        throw materializationFailure;
                    }

                    public InputFieldNameResolver fieldNameResolver() {
                        return InputFieldNameResolver.IDENTITY;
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
}
