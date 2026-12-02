// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.codegen.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.codegen.test.ProcessorTestHarness;
import dev.vertique.codegen.test.fixtures.SourceFiles;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The copy rule for {@code @McpTool} parameter annotations: every annotation declared on a tool parameter is carried
 * onto the matching component of the generated {@code Input} record, except tool metadata ({@code @McpToolParam}), the
 * generator-owned {@code @JsonProperty}, the input-policy annotations the generator resolves into one chain (including
 * composed ones), and type-use annotations the emitted component type already carries. The component type carries the
 * type-use annotations of the parameter type at every position, except one that is also on the declaration, so such an
 * annotation appears exactly once.
 */
@DisplayName("MCP tool processor - parameter annotations on the generated input record")
class McpToolParameterAnnotationCopyTest {

    private static final String PACKAGE = "com.example.tools";

    private static final String TOOLS = """
            package com.example.tools;

            import com.fasterxml.jackson.annotation.JsonAlias;
            import com.fasterxml.jackson.annotation.JsonFormat;
            import com.fasterxml.jackson.annotation.JsonProperty;
            import dev.vertique.mcp.annotation.McpTool;
            import dev.vertique.mcp.annotation.McpToolParam;
            import dev.vertique.sanitization.Sanitize;
            import dev.vertique.sanitization.SkipSanitization;
            import dev.vertique.sanitization.processing.testkit.B;
            import io.vertx.core.Future;
            import jakarta.inject.Inject;
            import jakarta.validation.constraints.Pattern;
            import java.util.List;

            @Sanitize(B.class)
            public class CopyTools {

                @Inject
                public CopyTools() {}

                @McpTool(name = "copy.run", description = "Exercises the parameter annotation copy rule.")
                public Future<String> run(
                        @McpToolParam(name = "tags", description = "Tags.")
                        @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY) List<String> tags,
                        @McpToolParam(name = "city", description = "City.") @JsonAlias({"town", "place"}) String city,
                        @McpToolParam(name = "labels", description = "Labels.") @SingleOrMany List<String> labels,
                        @McpToolParam(name = "note", description = "Note.") @Audited("lookup") String note,
                        @McpToolParam(name = "zone", description = "Zone.") @JsonProperty("zone") String zone,
                        @McpToolParam(name = "cleaned", description = "Cleaned.") @Cleaned String cleaned,
                        @McpToolParam(name = "raw", description = "Raw.") @SkipSanitization String raw,
                        @McpToolParam(name = "marker", description = "Marker.") @Tagged String marker,
                        @McpToolParam(name = "user", description = "User.") @Username String user,
                        @McpToolParam(name = "code", description = "Code.")
                        @Pattern(regexp = "a.*") @Pattern(regexp = ".*z") String code) {
                    return Future.succeededFuture("ok");
                }
            }
            """;

    private static final String TYPE_USE_TOOLS = """
            package com.example.tools;

            import dev.vertique.mcp.annotation.McpTool;
            import dev.vertique.mcp.annotation.McpToolParam;
            import io.vertx.core.Future;
            import jakarta.inject.Inject;
            import jakarta.validation.constraints.NotBlank;
            import java.util.ArrayList;
            import java.util.List;
            import java.util.Map;
            import java.util.Optional;

            public class TypeUseTools {

                public static class Holder<T> {
                    public class Item {
                        public String name;
                    }
                }

                @Inject
                public TypeUseTools() {}

                @McpTool(name = "typeuse.run", description = "Exercises type-use annotations on parameter types.")
                public Future<String> run(
                        @McpToolParam(name = "items", description = "Items.") List<@Tagged String> items,
                        @McpToolParam(name = "byKey", description = "By key.") Map<String, @Marked String> byKey,
                        @McpToolParam(name = "maybe", description = "Maybe.") Optional<@Marked String> maybe,
                        @McpToolParam(name = "codes", description = "Codes.") @Tagged String[] codes,
                        @McpToolParam(name = "flags", description = "Flags.") String @Marked [] flags,
                        @McpToolParam(name = "grid", description = "Grid.") List<List<@Marked String>> grid,
                        @McpToolParam(name = "queue", description = "Queue.") ArrayList<@Marked String> queue,
                        @McpToolParam(name = "label", description = "Label.") @Marked String label,
                        @McpToolParam(name = "names", description = "Names.") List<@NotBlank String> names,
                        @McpToolParam(name = "held", description = "Held.") Holder<@Marked String>.Item held,
                        @McpToolParam(name = "count", description = "Count.") @Marked int count) {
                    return Future.succeededFuture("ok");
                }
            }
            """;

    private static final List<JavaFileObject> ANNOTATIONS = List.of(
            SourceFiles.inline(PACKAGE + ".Audited", """
                    package com.example.tools;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    /** An application annotation the framework knows nothing about. */
                    @Retention(RetentionPolicy.RUNTIME)
                    @Target(ElementType.PARAMETER)
                    public @interface Audited {
                        String value();
                    }
                    """),
            SourceFiles.inline(PACKAGE + ".SingleOrMany", """
                    package com.example.tools;

                    import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
                    import com.fasterxml.jackson.annotation.JsonFormat;
                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    /** A custom Jackson composite. */
                    @Retention(RetentionPolicy.RUNTIME)
                    @Target({ElementType.PARAMETER, ElementType.FIELD, ElementType.METHOD})
                    @JacksonAnnotationsInside
                    @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
                    public @interface SingleOrMany {}
                    """),
            SourceFiles.inline(PACKAGE + ".Cleaned", """
                    package com.example.tools;

                    import dev.vertique.sanitization.Sanitize;
                    import dev.vertique.sanitization.processing.testkit.A;
                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    /** A composed input-policy annotation. */
                    @Retention(RetentionPolicy.RUNTIME)
                    @Target({ElementType.PARAMETER, ElementType.FIELD, ElementType.METHOD})
                    @Sanitize(A.class)
                    public @interface Cleaned {}
                    """),
            SourceFiles.inline(PACKAGE + ".Tagged", """
                    package com.example.tools;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    /** A non-repeatable annotation that is both a declaration and a type-use annotation. */
                    @Retention(RetentionPolicy.RUNTIME)
                    @Target({ElementType.PARAMETER, ElementType.TYPE_USE})
                    public @interface Tagged {}
                    """),
            SourceFiles.inline(PACKAGE + ".Marked", """
                    package com.example.tools;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    /** A type-use-only annotation. */
                    @Retention(RetentionPolicy.RUNTIME)
                    @Target(ElementType.TYPE_USE)
                    public @interface Marked {}
                    """),
            SourceFiles.inline(PACKAGE + ".Username", """
                    package com.example.tools;

                    import dev.vertique.sanitization.Sanitize;
                    import dev.vertique.sanitization.processing.testkit.C;
                    import jakarta.validation.Constraint;
                    import jakarta.validation.Payload;
                    import jakarta.validation.constraints.NotBlank;
                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    /** A Bean Validation constraint composed with an input policy. */
                    @Retention(RetentionPolicy.RUNTIME)
                    @Target({ElementType.PARAMETER, ElementType.FIELD, ElementType.METHOD, ElementType.ANNOTATION_TYPE})
                    @Constraint(validatedBy = {})
                    @NotBlank
                    @Sanitize(C.class)
                    public @interface Username {
                        String message() default "invalid user name";

                        Class<?>[] groups() default {};

                        Class<? extends Payload>[] payload() default {};
                    }
                    """));

    @Test
    @DisplayName("Jackson, composite and application annotations are carried onto their components")
    void shouldCarryArbitraryParameterAnnotations() {
        // Given a tool whose parameters carry Jackson, composite and application annotations
        // When it is compiled with the processor
        ProcessorTestHarness.Result result = compile(SourceFiles.inline(PACKAGE + ".CopyTools", TOOLS));

        // Then each annotation sits on its own component, with its members
        result.assertSuccess();
        String input = inputRecord(result, "CopyTools");
        assertThat(component(input, 0)).contains("@JsonFormat(").contains("ACCEPT_SINGLE_VALUE_AS_ARRAY");
        assertThat(component(input, 1)).contains("@JsonAlias({\"town\", \"place\"})");
        assertThat(component(input, 2)).contains("@SingleOrMany");
        assertThat(component(input, 3)).contains("@Audited(\"lookup\")");
    }

    @Test
    @DisplayName("a constraint composed with an input policy and a repeated constraint are carried for Bean Validation")
    void shouldCarryConstraintCompositesAndRepeatedConstraints() {
        // Given a parameter carrying a constraint that is also composed with @Sanitize, and one repeating @Pattern
        // When the tool is compiled with the processor
        ProcessorTestHarness.Result result = compile(SourceFiles.inline(PACKAGE + ".CopyTools", TOOLS));

        // Then the composite is copied whole, so stage 4 still enforces it, and the repeated constraints are copied as
        // their container
        result.assertSuccess();
        String input = inputRecord(result, "CopyTools");
        assertThat(component(input, 8)).contains("@Username");
        assertThat(component(input, 9))
                .contains("Pattern.List")
                .contains("regexp = \"a.*\"")
                .contains("regexp = \".*z\"");
    }

    @Test
    @DisplayName("tool metadata, the parameter @JsonProperty and input-policy annotations are not copied")
    void shouldNotCopyExcludedAnnotations() {
        // Given the same tool
        // When it is compiled with the processor
        ProcessorTestHarness.Result result = compile(SourceFiles.inline(PACKAGE + ".CopyTools", TOOLS));

        // Then no component carries @McpToolParam, the zone component carries only the generated @JsonProperty,
        // the composed policy is resolved into @Sanitize, and no @Skip* annotation reaches the record
        result.assertSuccess();
        String input = inputRecord(result, "CopyTools");
        assertThat(input).doesNotContain("McpToolParam");
        assertThat(occurrences(component(input, 4), "@JsonProperty")).isEqualTo(1);
        assertThat(component(input, 4)).contains("@JsonProperty(\"zone\")");
        assertThat(component(input, 5)).contains("A.class").doesNotContain("@Cleaned");
        assertThat(component(input, 6)).doesNotContain("Sanitiz");
        assertThat(input).doesNotContain("Skip");
    }

    @Test
    @DisplayName("a declaration annotation that is also a type-use annotation appears once on its component")
    void shouldNotDuplicateTypeUseAnnotations() {
        // Given a parameter carrying a non-repeatable annotation that targets both parameters and type uses
        // When the tool is compiled with the processor
        ProcessorTestHarness.Result result = compile(SourceFiles.inline(PACKAGE + ".CopyTools", TOOLS));

        // Then compilation succeeds and the annotation appears exactly once on its component
        result.assertSuccess();
        assertThat(occurrences(component(inputRecord(result, "CopyTools"), 7), "@Tagged"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("type-use annotations inside the parameter type are carried onto the component type")
    void shouldCarryTypeUseAnnotationsInsideTheType() {
        // Given a tool whose parameter types carry type-use annotations on type arguments, map values, an Optional
        // value, nested generics, a concrete collection, an array type, the outer type of an inner class, a
        // primitive and the top-level type
        // When it is compiled with the processor
        ProcessorTestHarness.Result result = compile(SourceFiles.inline(PACKAGE + ".TypeUseTools", TYPE_USE_TOOLS));

        // Then each component type carries them in the same positions
        result.assertSuccess();
        String input = inputRecord(result, "TypeUseTools");
        assertThat(component(input, 0)).contains("List<@Tagged String>");
        assertThat(component(input, 1)).contains("Map<String, @Marked String>");
        assertThat(component(input, 2)).contains("Optional<@Marked String>");
        assertThat(component(input, 4)).contains("String @Marked []");
        assertThat(component(input, 5)).contains("List<List<@Marked String>>");
        assertThat(component(input, 6)).contains("ArrayList<@Marked String>");
        assertThat(component(input, 8)).contains("List<@NotBlank String>");
        assertThat(component(input, 9)).contains("Holder<@Marked String>.Item");
        assertThat(component(input, 10)).contains("@Marked int");
        assertThat(occurrences(component(input, 7), "@Marked")).isEqualTo(1);
    }

    @Test
    @DisplayName("a declaration annotation that javac also places on an array element type appears once")
    void shouldNotDuplicateADeclarationAnnotationOnAnArrayElement() {
        // Given a parameter whose declaration annotation also targets type uses, on an array type, where javac places
        // the type-use copy on the element type rather than on the array
        // When the tool is compiled with the processor
        ProcessorTestHarness.Result result = compile(SourceFiles.inline(PACKAGE + ".TypeUseTools", TYPE_USE_TOOLS));

        // Then compilation succeeds and the annotation appears exactly once on its component
        result.assertSuccess();
        assertThat(occurrences(component(inputRecord(result, "TypeUseTools"), 3), "@Tagged"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a parameter @JsonProperty naming another wire name fails compilation naming the parameter")
    void shouldRejectAConflictingJsonPropertyNamingTheParameter() {
        // Given a parameter whose Java name, protocol name and @JsonProperty value are all different, and the same
        // parameter with a matching and with a bare @JsonProperty
        ProcessorTestHarness.Result conflicting = compile(jsonPropertyTool("ConflictTools", "@JsonProperty(\"town\")"));
        ProcessorTestHarness.Result matching = compile(jsonPropertyTool("MatchTools", "@JsonProperty(\"city\")"));
        ProcessorTestHarness.Result bare = compile(jsonPropertyTool("BareTools", "@JsonProperty"));

        // Then only the conflicting one fails, with an error naming the Java parameter
        conflicting.assertFailed();
        assertThat(errorsNaming(conflicting, "cityName")).isEqualTo(1);
        matching.assertSuccess();
        bare.assertSuccess();
        assertThat(occurrences(inputRecord(bare, "BareTools"), "@JsonProperty(\"city\")"))
                .isEqualTo(1);
    }

    private static JavaFileObject jsonPropertyTool(String tools, String jsonProperty) {
        return SourceFiles.inline(PACKAGE + "." + tools, """
                package com.example.tools;

                import com.fasterxml.jackson.annotation.JsonProperty;
                import dev.vertique.mcp.annotation.McpTool;
                import dev.vertique.mcp.annotation.McpToolParam;
                import io.vertx.core.Future;
                import jakarta.inject.Inject;

                public class %1$s {

                    @Inject
                    public %1$s() {}

                    @McpTool(name = "copy.run", description = "A tool with a parameter-level @JsonProperty.")
                    public Future<String> run(
                            @McpToolParam(name = "city", description = "City.") %2$s String cityName) {
                        return Future.succeededFuture("ok");
                    }
                }
                """.formatted(tools, jsonProperty));
    }

    private static ProcessorTestHarness.Result compile(JavaFileObject tools) {
        List<JavaFileObject> sources = new ArrayList<>();
        sources.add(tools);
        sources.addAll(ANNOTATIONS);
        sources.addAll(McpRuntimeStubs.sources());
        return ProcessorTestHarness.run(new McpToolProcessor(), sources.toArray(JavaFileObject[]::new));
    }

    /** Returns the generated {@code Input} record header, whitespace-normalized. */
    private static String inputRecord(ProcessorTestHarness.Result result, String tools) {
        String fqn = PACKAGE + "." + tools + "_run_McpToolInvoker";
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

    /** Returns component {@code index} of the record header: its annotations, its type and its name. */
    private static String component(String input, int index) {
        Matcher end = Pattern.compile("\\bargument" + index + "[,)]").matcher(input);
        assertThat(end.find()).as("component argument%d in %s", index, input).isTrue();
        int start = index == 0
                ? input.indexOf('(') + 1
                : input.indexOf("argument" + (index - 1) + ",") + ("argument" + (index - 1) + ",").length();
        return input.substring(start, end.end() - 1).strip();
    }

    private static int occurrences(String text, String needle) {
        return text.split(Pattern.quote(needle), -1).length - 1;
    }

    private static long errorsNaming(ProcessorTestHarness.Result result, String name) {
        return result.compilation().diagnostics().stream()
                .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                .map(d -> d.getMessage(Locale.ROOT))
                .filter(Objects::nonNull)
                .filter(message -> message.contains(name))
                .count();
    }
}
