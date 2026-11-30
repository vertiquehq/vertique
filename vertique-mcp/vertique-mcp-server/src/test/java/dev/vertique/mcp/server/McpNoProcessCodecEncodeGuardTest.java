// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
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
 * Source-scan guard: no main source of this module may encode or decode JSON through the process-wide
 * Vert.x codec. Wire bytes and schema loading go through the protocol JSON profiles instead.
 *
 * <p>The scan is a heuristic over comment- and string-stripped sources. It flags {@code Json.encode*},
 * {@code Json.decodeValue}, {@code toJsonObject(} and {@code toJsonArray(}, {@code .encode(},
 * {@code .encodePrettily(} and {@code .toBuffer(} on receivers declared as {@code JsonObject} or
 * {@code JsonArray} in the same file (or on a {@code new JsonObject(} expression), and
 * {@code new JsonObject(} or {@code new JsonArray(} built from a String or Buffer. A bare
 * {@code toString()} on a JSON value cannot be told apart from any other {@code toString()} by a source
 * scan; the behavioral independence test covers that path.
 */
class McpNoProcessCodecEncodeGuardTest {

    /** Justified exceptions as {@code relative/path.java:line}. Must stay empty. */
    private static final Set<String> ALLOWLIST = Set.of();

    private static final Pattern JSON_STATIC = Pattern.compile("\\bJson\\s*\\.\\s*(encode\\w*|decodeValue)\\s*\\(");
    private static final Pattern BUFFER_CONVERSION = Pattern.compile("\\.\\s*(toJsonObject|toJsonArray)\\s*\\(");
    private static final Pattern DECLARED_JSON_RECEIVER =
            Pattern.compile("\\b(?:JsonObject|JsonArray)\\s+(\\w+)\\s*[=;,):]");
    private static final Pattern NEW_JSON = Pattern.compile("\\bnew\\s+(JsonObject|JsonArray)\\s*\\(");
    private static final String ENCODE_CALLS = "\\.\\s*(?:encode|encodePrettily|toBuffer)\\s*\\(";

    @Test
    @DisplayName("main sources never use the process codec to encode or decode JSON")
    void mainSourcesAvoidProcessCodec() throws IOException {
        Path srcMain = Path.of(System.getProperty("user.dir"), "src", "main", "java");
        assertThat(srcMain).isDirectory();

        List<String> offenders = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(srcMain)) {
            for (Path file :
                    paths.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String relative = srcMain.getParent()
                        .getParent()
                        .getParent()
                        .relativize(file)
                        .toString();
                for (Finding finding : scan(Files.readString(file))) {
                    String site = relative + ":" + finding.line();
                    if (!ALLOWLIST.contains(site)) {
                        offenders.add(site + " " + finding.reason());
                    }
                }
            }
        }
        assertThat(offenders)
                .as("process-codec JSON use in vertique-mcp-server main sources")
                .isEmpty();
    }

    @Test
    @DisplayName("scanner detects every banned form")
    void scannerDetectsBannedForms() {
        assertThat(reasons("Object o = Json.encode(x);")).hasSize(1);
        assertThat(reasons("Object o = Json.encodeToBuffer(x);")).hasSize(1);
        assertThat(reasons("Object o = Json.decodeValue(buf);")).hasSize(1);
        assertThat(reasons("void f(JsonObject body) { String s = body.encode(); }"))
                .hasSize(1);
        assertThat(reasons("void f(JsonArray items) { items.encodePrettily(); }"))
                .hasSize(1);
        assertThat(reasons("void f() { JsonObject o = make();\n var b = o.toBuffer(); }"))
                .hasSize(1);
        assertThat(reasons("String s = new JsonObject(m).encode();")).hasSize(1);
        assertThat(reasons("Object o = new JsonObject(\"{}\");")).hasSize(1);
        assertThat(reasons("Object o = new JsonArray(\"[]\");")).hasSize(1);
        assertThat(reasons("Object o = new JsonObject(new String(bytes, UTF_8));"))
                .hasSize(1);
        assertThat(reasons("Object o = new JsonObject(Buffer.buffer(bytes));")).hasSize(1);
        assertThat(reasons("void f(String text) { new JsonObject(text); }")).hasSize(1);
        assertThat(reasons("void f(Buffer raw) { new JsonArray(raw); }")).hasSize(1);
        assertThat(reasons("Object o = buffer.toJsonObject();")).hasSize(1);
        assertThat(reasons("Object o = buffer.toJsonArray();")).hasSize(1);
    }

    @Test
    @DisplayName("scanner leaves tree construction, unrelated encoders, comments and strings alone")
    void scannerIgnoresAllowedForms() {
        assertThat(reasons("Object o = new JsonObject();")).isEmpty();
        assertThat(reasons("Object o = new JsonArray();")).isEmpty();
        assertThat(reasons("void f(Map<String, Object> map) { new JsonObject(map); }"))
                .isEmpty();
        assertThat(reasons("void f(List<Object> list) { new JsonArray(list); }"))
                .isEmpty();
        assertThat(reasons("Object o = new JsonObject(paramsOf(envelope));")).isEmpty();
        assertThat(reasons("String s = codec.encode(x);")).isEmpty();
        assertThat(reasons("String s = cursorCodec.encode(name, digest);")).isEmpty();
        assertThat(reasons("String s = Base64.getUrlEncoder().encode(x);")).isEmpty();
        assertThat(reasons("String s = URLEncoder.encode(x, UTF_8);")).isEmpty();
        assertThat(reasons("void f(Buffer b) { b.toBuffer(); }")).isEmpty();
        assertThat(reasons("// Json.encode(x) and new JsonObject(\"{}\")\nint a;"))
                .isEmpty();
        assertThat(reasons("/* body.encode() Json.decodeValue(x) */ int a;")).isEmpty();
        assertThat(reasons("String s = \"Json.encode(x)\";")).isEmpty();
    }

    @Test
    @DisplayName("scanner reports the one-based line of a finding")
    void scannerReportsLine() {
        List<Finding> findings = scan("int a;\n\nObject o = Json.encode(x);\n");
        assertThat(findings).hasSize(1);
        assertThat(findings.get(0).line()).isEqualTo(3);
    }

    private static List<String> reasons(String source) {
        return scan(source).stream().map(Finding::reason).toList();
    }

    private record Finding(int line, String reason) {}

    private static List<Finding> scan(String source) {
        String code = strip(source);
        List<Finding> findings = new ArrayList<>();
        collect(code, JSON_STATIC, "process codec static call", findings);
        collect(code, BUFFER_CONVERSION, "Buffer converted through the process codec", findings);

        Matcher declared = DECLARED_JSON_RECEIVER.matcher(code);
        while (declared.find()) {
            collect(
                    code,
                    Pattern.compile("\\b" + Pattern.quote(declared.group(1)) + "\\s*" + ENCODE_CALLS),
                    "JsonObject/JsonArray encoded through the process codec",
                    findings);
        }

        Matcher created = NEW_JSON.matcher(code);
        while (created.find()) {
            int open = created.end() - 1;
            int close = matchingParen(code, open);
            if (close < 0) {
                continue;
            }
            String argument = code.substring(open + 1, close).trim();
            if (isTextOrBuffer(argument, code)) {
                findings.add(
                        new Finding(lineOf(code, created.start()), "new " + created.group(1) + " built from text"));
            }
            Matcher call = Pattern.compile("^\\s*" + ENCODE_CALLS).matcher(code.substring(close + 1));
            if (call.find()) {
                findings.add(new Finding(
                        lineOf(code, created.start()),
                        "new " + created.group(1) + " encoded through the process codec"));
            }
        }
        return findings.stream()
                .distinct()
                .sorted(java.util.Comparator.comparingInt(Finding::line))
                .toList();
    }

    private static void collect(String code, Pattern pattern, String reason, List<Finding> findings) {
        Matcher matcher = pattern.matcher(code);
        while (matcher.find()) {
            findings.add(new Finding(lineOf(code, matcher.start()), reason));
        }
    }

    private static boolean isTextOrBuffer(String argument, String code) {
        if (argument.isEmpty()) {
            return false;
        }
        if (argument.startsWith("\"")
                || argument.startsWith("new String(")
                || argument.startsWith("Buffer.buffer(")
                || argument.endsWith(".toString()")
                || argument.endsWith(".toBuffer()")) {
            return true;
        }
        if (argument.matches("\\w+")) {
            return Pattern.compile("\\b(?:String|Buffer|CharSequence)\\s+" + argument + "\\s*[=;,):]")
                    .matcher(code)
                    .find();
        }
        return false;
    }

    private static int matchingParen(String code, int open) {
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int lineOf(String code, int index) {
        int line = 1;
        for (int i = 0; i < index; i++) {
            if (code.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /** Blanks comments and string/char literal contents, keeping quotes, newlines and offsets. */
    private static String strip(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            if (source.startsWith("//", i)) {
                while (i < n && source.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
            } else if (source.startsWith("/*", i)) {
                int end = source.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                for (; i < end; i++) {
                    out.append(source.charAt(i) == '\n' ? '\n' : ' ');
                }
            } else if (source.startsWith("\"\"\"", i)) {
                int end = source.indexOf("\"\"\"", i + 3);
                end = end < 0 ? n : end + 3;
                out.append("\"\"\"");
                for (i += 3; i < end - 3; i++) {
                    out.append(source.charAt(i) == '\n' ? '\n' : ' ');
                }
                out.append("\"\"\"");
                i = end;
            } else if (c == '"' || c == '\'') {
                out.append(c);
                i++;
                while (i < n && source.charAt(i) != c) {
                    if (source.charAt(i) == '\\' && i + 1 < n) {
                        out.append(' ');
                        i++;
                    }
                    out.append(source.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                if (i < n) {
                    out.append(c);
                    i++;
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
