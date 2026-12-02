// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.codegen.mcp;

import dev.vertique.codegen.test.fixtures.SourceFiles;
import java.util.List;
import javax.tools.JavaFileObject;

/**
 * Compiled stubs of the runtime types every generated invoker references by name. {@code vertique-mcp-server} test-depends
 * on this module, so it cannot be a dependency here; the stubs declare those exact types under their exact names so the
 * generated source compiles.
 */
final class McpRuntimeStubs {

    private McpRuntimeStubs() {}

    /**
     * Returns the stub sources.
     *
     * @return the runtime stubs, in a fixed order
     */
    static List<JavaFileObject> sources() {
        return List.of(
                SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolParameterMetadata", """
                        package dev.vertique.mcp.server.runtime;

                        public record McpToolParameterMetadata(
                                String carrierComponentName, String externalName, String description) {}
                        """),
                SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolRuntimeFactory", """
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
                        """),
                SourceFiles.inline("dev.vertique.mcp.server.runtime.McpToolRuntime", """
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
                        """),
                SourceFiles.inline("dev.vertique.sanitization.processing.InputObjectProcessor", """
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
                        """),
                SourceFiles.inline("dev.vertique.sanitization.processing.EffectiveInputPolicies", """
                        package dev.vertique.sanitization.processing;

                        import java.util.List;

                        public record EffectiveInputPolicies(List<Class<?>> canonicalizers, List<Class<?>> sanitizers) {
                            public static final EffectiveInputPolicies NONE =
                                    new EffectiveInputPolicies(List.of(), List.of());
                        }
                        """));
    }
}
