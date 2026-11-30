// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Source-scan guard: the main code of {@code vertique-mcp-server}, {@code vertique-mcp-core} and
 * {@code vertique-codegen-mcp} names no Jackson core or databind type. JSON work goes through the JSON profiles
 * {@code vertique-json} supplies, so a change of Jackson major version stays inside that module.
 *
 * <p>The scan reads the full text of every file under each module's {@code src/main}: imports, fully qualified
 * names in code or comments, and string literals (such as a JavaPoet {@code ClassName.get("com.fasterxml.jackson
 * .databind", ...)}) all count. The only Jackson imports allowed are {@code com.fasterxml.jackson.annotation} ones
 * in the three configuration classes, which bind typed configuration through annotations as every framework
 * configuration class does.
 */
class McpNoJacksonImportGuardTest {

    /** The configuration classes allowed to import Jackson annotations, as paths relative to a source root. */
    private static final Set<String> CONFIGURATION_CLASSES = Set.of(
            "java/dev/vertique/mcp/server/McpServerConfig.java",
            "java/dev/vertique/mcp/server/McpRateLimitConfig.java",
            "java/dev/vertique/mcp/server/McpToolRateLimitConfig.java");

    /** The scanned modules, relative to the repository root. */
    private static final List<String> MODULES = List.of(
            "vertique-mcp/vertique-mcp-server",
            "vertique-mcp/vertique-mcp-core",
            "vertique-codegen/vertique-codegen-mcp");

    private static final Pattern CORE_OR_DATABIND = Pattern.compile("com\\.fasterxml\\.jackson\\.(core|databind)\\b");
    private static final Pattern JACKSON_IMPORT =
            Pattern.compile("^\\s*import\\s+(?:static\\s+)?(com\\.fasterxml\\.[\\w.*]+)\\s*;", Pattern.MULTILINE);
    private static final String ANNOTATION_PACKAGE = "com.fasterxml.jackson.annotation.";

    @Test
    @DisplayName("MCP main sources name no Jackson core or databind type")
    void shouldFindNoJacksonCoreOrDatabindInMainSources() throws IOException {
        // Given the src/main trees of the three MCP modules
        Path repository = repositoryRoot();
        List<String> offenders = new ArrayList<>();
        Set<String> configurationClassesSeen = new java.util.TreeSet<>();

        for (String module : MODULES) {
            Path sourceRoot = repository.resolve(module).resolve("src/main");
            List<Path> files;
            try (Stream<Path> walk = Files.walk(sourceRoot)) {
                files = walk.filter(Files::isRegularFile).sorted().toList();
            }
            assertThat(files).as("%s has main sources to scan", module).anyMatch(file -> file.toString()
                    .endsWith(".java"));

            // When every file's full text is scanned
            for (Path file : files) {
                String relative = sourceRoot.relativize(file).toString().replace('\\', '/');
                if (CONFIGURATION_CLASSES.contains(relative)) {
                    configurationClassesSeen.add(relative);
                }
                for (Finding finding : scan(relative, Files.readString(file, StandardCharsets.UTF_8))) {
                    offenders.add(module + "/src/main/" + relative + ":" + finding.line() + " " + finding.reason());
                }
            }
        }

        // Then the scan reached the configuration classes and found no offender
        assertThat(configurationClassesSeen).as("configuration classes scanned").isEqualTo(CONFIGURATION_CLASSES);
        assertThat(offenders)
                .as("Jackson core/databind text in MCP main sources")
                .isEmpty();
    }

    // --- The scanner on seeded fixtures ---

    @Test
    @DisplayName("the scanner flags a Jackson core or databind import, static ones included")
    void shouldFlagImports() {
        assertThat(scan("java/a/A.java", "package a;\nimport com.fasterxml.jackson.core.JsonFactory;\nclass A {}"))
                .extracting(Finding::line)
                .containsExactly(2);
        assertThat(scan("java/a/A.java", "import com.fasterxml.jackson.databind.ObjectMapper;"))
                .hasSize(1);
        assertThat(scan(
                        "java/a/A.java",
                        "import static com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT;"))
                .hasSize(1);
        assertThat(scan("java/a/A.java", "import com.fasterxml.jackson.databind.*;"))
                .hasSize(1);
    }

    @Test
    @DisplayName("the scanner flags a fully qualified name in code and in a comment")
    void shouldFlagFullyQualifiedNames() {
        assertThat(scan("java/a/A.java", "class A {\n  private com.fasterxml.jackson.databind.ObjectMapper mapper;\n}"))
                .extracting(Finding::line)
                .containsExactly(2);
        assertThat(scan(
                        "java/a/A.java",
                        "/**\n * Exposes a {@link com.fasterxml.jackson.databind.ObjectMapper}.\n */\nclass A {}"))
                .extracting(Finding::line)
                .containsExactly(2);
        assertThat(scan(
                        "java/a/A.java",
                        "class A { Object f = com.fasterxml.jackson.core.StreamReadConstraints.builder(); }"))
                .hasSize(1);
    }

    @Test
    @DisplayName("the scanner flags a Jackson core or databind package in a string literal")
    void shouldFlagStringLiterals() {
        assertThat(
                        scan(
                                "java/a/Emitter.java",
                                "class Emitter {\n  ClassName M = ClassName.get(\"com.fasterxml.jackson.databind\", \"ObjectMapper\");\n}"))
                .extracting(Finding::line)
                .containsExactly(2);
        assertThat(scan("java/a/A.java", "class A { String s = \"com.fasterxml.jackson.core.JsonParser\"; }"))
                .hasSize(1);
        assertThat(scan(
                        "java/a/A.java",
                        "class A { String s = \"\"\"\n  com.fasterxml.jackson.databind.JsonNode\n  \"\"\"; }"))
                .extracting(Finding::line)
                .containsExactly(2);
    }

    @Test
    @DisplayName("the scanner allows Jackson annotation imports in the three configuration classes only")
    void shouldAllowAnnotationImportsInConfigurationClassesOnly() {
        String annotated = "package dev.vertique.mcp.server;\n"
                + "import com.fasterxml.jackson.annotation.JsonCreator;\n"
                + "import com.fasterxml.jackson.annotation.JsonProperty;\n"
                + "final class X {}\n";
        for (String configurationClass : CONFIGURATION_CLASSES) {
            assertThat(scan(configurationClass, annotated))
                    .as(configurationClass)
                    .isEmpty();
        }

        assertThat(scan("java/dev/vertique/mcp/server/McpRequestDispatcher.java", annotated))
                .extracting(Finding::line)
                .containsExactly(2, 3);
        assertThat(scan(
                        "java/dev/vertique/mcp/server/McpServerConfig.java",
                        "import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;"))
                .hasSize(1);
        assertThat(scan(
                        "java/dev/vertique/mcp/server/McpServerConfig.java",
                        "import com.fasterxml.jackson.databind.annotation.JsonDeserialize;"))
                .hasSize(1);
    }

    @Test
    @DisplayName("the scanner leaves non-import annotation-package names and unrelated text alone")
    void shouldIgnoreTextThatNamesNoCoreOrDatabindType() {
        assertThat(
                        scan(
                                "java/dev/vertique/codegen/mcp/Emitter.java",
                                "class Emitter { ClassName P = ClassName.get(\"com.fasterxml.jackson.annotation\", \"JsonProperty\"); }"))
                .isEmpty();
        assertThat(scan(
                        "java/dev/vertique/codegen/mcp/Validator.java",
                        "class V { List<String> p = List.of(\"com.fasterxml.jackson.\"); }"))
                .isEmpty();
        assertThat(scan("java/a/A.java", "class A { String s = \"com.fasterxml.jackson.coreutils\"; }"))
                .isEmpty();
        assertThat(scan("java/a/A.java", "import dev.vertique.json.JacksonFieldNameResolver;\nclass A {}"))
                .isEmpty();
    }

    // --- Scanner ---

    private record Finding(int line, String reason) {}

    /**
     * Scans one file's full text.
     *
     * @param relativePath the file's path relative to its module's {@code src/main}
     * @param text the file's full text
     * @return the findings, one per offending line and reason
     */
    private static List<Finding> scan(String relativePath, String text) {
        List<Finding> findings = new ArrayList<>();
        Matcher named = CORE_OR_DATABIND.matcher(text);
        while (named.find()) {
            findings.add(new Finding(lineOf(text, named.start()), "names " + named.group()));
        }
        Matcher imported = JACKSON_IMPORT.matcher(text);
        while (imported.find()) {
            String target = imported.group(1);
            boolean coreOrDatabind = CORE_OR_DATABIND.matcher(target).find();
            boolean allowed = CONFIGURATION_CLASSES.contains(relativePath) && target.startsWith(ANNOTATION_PACKAGE);
            if (!coreOrDatabind && !allowed) {
                findings.add(new Finding(lineOf(text, imported.start(1)), "imports " + target));
            }
        }
        return findings.stream()
                .distinct()
                .sorted(java.util.Comparator.comparingInt(Finding::line))
                .toList();
    }

    private static int lineOf(String text, int index) {
        int line = 1;
        for (int i = 0; i < index; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /**
     * Walks up from the working directory to the directory that holds every scanned module, so the scan does not
     * depend on which module directory the test runs from.
     */
    private static Path repositoryRoot() {
        Path start = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (Path candidate = start; candidate != null; candidate = candidate.getParent()) {
            Path root = candidate;
            if (MODULES.stream()
                    .allMatch(module -> Files.isDirectory(root.resolve(module).resolve("src/main")))) {
                return root;
            }
        }
        throw new AssertionError("no directory above " + start + " holds every module of " + MODULES);
    }
}
