// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.mock;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.ContextValue;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.correlation.CorrelationContextFactory;
import dev.vertique.json.ProtocolJsonProfiles;
import dev.vertique.mcp.server.support.McpJsonTokenCorpus;
import dev.vertique.rest.core.config.HttpConfig;
import dev.vertique.rest.core.security.SecurityRuntime;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Independent anti-drift proof for the shared, byte-pinned JSONL artifact. */
class McpJsonTokenCorpusTest {

    private static final int DEFAULT_TOKENS = 65_536;
    private static final String CORPUS_SHA_256 = "e7a95d6a4035e4278420d76ae6c51f4c7360381c8b03c9b0918e4b6e8cb73d13";
    private static final Set<String> REQUIRED_RELEASED_SHAPE_IDS = Set.of(
            "audit-overlay-authorization-denial-result",
            "audit-overlay-tool-error-request",
            "audit-overlay-tool-error-result",
            "byte-first-precedence",
            "conformance-discover-request",
            "conformance-tool-error-result",
            "conformance-tool-text-result",
            "conformance-tools-call-request",
            "conformance-tools-list-request",
            "default-flat-array-exact",
            "default-flat-array-plus-one",
            "example-discover-request",
            "example-discover-result",
            "example-tools-call-request",
            "example-tools-call-result",
            "example-tools-list-request",
            "example-tools-list-result",
            "flat-object",
            "go-discover-request",
            "go-discover-result",
            "go-tool-call-result",
            "go-tools-call-request",
            "go-tools-list-anonymous-result",
            "go-tools-list-bearer-result",
            "go-tools-list-request",
            "header-envelope-string-id-discover",
            "high-field-name-diversity",
            "literal-flat-object",
            "long-string",
            "maximum-flat-array-exact",
            "maximum-flat-array-plus-one",
            "minimum-flat-array-exact",
            "minimum-flat-array-plus-one",
            "nested-array",
            "nested-object",
            "output-numeric-fidelity",
            "typescript-discover-request",
            "typescript-discover-result",
            "typescript-tool-call-result",
            "typescript-tools-call-request",
            "typescript-tools-list-anonymous-result",
            "typescript-tools-list-bearer-result",
            "typescript-tools-list-request",
            "valid-tools-call-arguments-plus-one");
    private static final Map<String, Long> REQUIRED_STRUCTURAL_CLASS_COUNTS = Map.ofEntries(
            Map.entry("flat-array", 7L),
            Map.entry("flat-scalar-array", 7L),
            Map.entry("flat-object", 2L),
            Map.entry("nested-array", 1L),
            Map.entry("nested-object", 1L),
            Map.entry("long-string", 1L),
            Map.entry("high-field-name-diversity", 1L),
            Map.entry("valid-tools-call-arguments", 1L),
            Map.entry("byte-first-precedence", 1L),
            Map.entry("numeric-fidelity", 1L),
            Map.entry("conformance-discover-request", 1L),
            Map.entry("conformance-tools-list-request", 1L),
            Map.entry("conformance-tools-call-request", 1L),
            Map.entry("conformance-tool-text-result", 1L),
            Map.entry("conformance-tool-error-result", 1L),
            Map.entry("typescript-discover-request", 1L),
            Map.entry("typescript-tools-list-request", 1L),
            Map.entry("typescript-tools-call-request", 1L),
            Map.entry("typescript-discover-result", 1L),
            Map.entry("typescript-tools-list-anonymous-result", 1L),
            Map.entry("typescript-tools-list-bearer-result", 1L),
            Map.entry("typescript-tool-call-result", 1L),
            Map.entry("go-discover-request", 1L),
            Map.entry("go-tools-list-request", 1L),
            Map.entry("go-tools-call-request", 1L),
            Map.entry("go-discover-result", 1L),
            Map.entry("go-tools-list-anonymous-result", 1L),
            Map.entry("go-tools-list-bearer-result", 1L),
            Map.entry("go-tool-call-result", 1L),
            Map.entry("header-envelope-string-id-discover", 1L),
            Map.entry("example-discover-request", 1L),
            Map.entry("example-tools-list-request", 1L),
            Map.entry("example-tools-call-request", 1L),
            Map.entry("example-discover-result", 1L),
            Map.entry("example-tools-list-result", 1L),
            Map.entry("example-tools-call-result", 1L),
            Map.entry("audit-overlay-tool-error-request", 1L),
            Map.entry("audit-overlay-tool-error-result", 1L),
            Map.entry("audit-overlay-authorization-denial-result", 1L));

    @Test
    @DisplayName("the finalized corpus digest contains every released shape exactly once")
    void shouldMatchFinalRecordedDigestAndContainEveryReleasedShape() {
        var rows = McpJsonTokenCorpus.rows();
        assertAll(
                () -> assertThat(sha256(McpJsonTokenCorpus.resourceBytes())).isEqualTo(CORPUS_SHA_256),
                () -> {
                    assertThat(rows).hasSize(44);
                    Map<String, Long> shapeCounts = rows.stream()
                            .collect(Collectors.groupingBy(McpJsonTokenCorpus.Row::id, Collectors.counting()));
                    assertThat(shapeCounts.keySet()).isEqualTo(REQUIRED_RELEASED_SHAPE_IDS);
                    assertThat(shapeCounts).allSatisfy((id, count) -> assertThat(count)
                            .as("id %s must be unique", id)
                            .isEqualTo(1L));
                },
                () -> assertThat(rows.stream()
                                .flatMap(row -> row.structuralClasses().stream())
                                .collect(Collectors.groupingBy(
                                        structuralClass -> structuralClass, Collectors.counting())))
                        .isEqualTo(REQUIRED_STRUCTURAL_CLASS_COUNTS),
                () -> {
                    assertBoundary(rows, "minimum-flat-array-exact", 1_024, 1_024, McpJsonTokenCorpus.Expected.ACCEPT);
                    assertBoundary(
                            rows, "minimum-flat-array-plus-one", 1_025, 1_024, McpJsonTokenCorpus.Expected.REJECT);
                    assertBoundary(
                            rows, "default-flat-array-exact", 65_536, 65_536, McpJsonTokenCorpus.Expected.ACCEPT);
                    assertBoundary(
                            rows, "default-flat-array-plus-one", 65_537, 65_536, McpJsonTokenCorpus.Expected.REJECT);
                    assertBoundary(
                            rows, "maximum-flat-array-exact", 262_144, 262_144, McpJsonTokenCorpus.Expected.ACCEPT);
                    assertBoundary(
                            rows, "maximum-flat-array-plus-one", 262_145, 262_144, McpJsonTokenCorpus.Expected.REJECT);
                },
                () -> {
                    assertThat(McpJsonTokenCorpus.ingressUnitRows())
                            .as("McpEnvelopeTokenBudgetTest selects its rows from the one shared loader/artifact")
                            .hasSize(13)
                            .allSatisfy(row ->
                                    assertThat(row.consumers()).contains(McpJsonTokenCorpus.INGRESS_UNIT_CONSUMER));
                    assertThat(McpJsonTokenCorpus.ingressIntegrationRows())
                            .as("McpIngressTokenBudgetIT selects its rows from the one shared loader/artifact")
                            .singleElement()
                            .satisfies(row -> {
                                assertThat(row.id()).isEqualTo("valid-tools-call-arguments-plus-one");
                                assertThat(row.tokenCount()).isEqualTo(1_025);
                                assertThat(row.consumers()).contains(McpJsonTokenCorpus.INGRESS_INTEGRATION_CONSUMER);
                            });
                    assertThat(McpJsonTokenCorpus.outputNormalizationRows())
                            .as("output boundaries select the same shared loader/artifact")
                            .hasSize(7)
                            .allSatisfy(row -> assertThat(row.consumers())
                                    .contains(McpJsonTokenCorpus.OUTPUT_NORMALIZATION_CONSUMER));
                    assertThat(McpJsonTokenCorpus.bothConfiguredDefaultsRows())
                            .as("both default consumers select only JSON shapes that fit 65,536 tokens")
                            .isNotEmpty()
                            .allSatisfy(row -> assertThat(row.tokenCount()).isLessThanOrEqualTo(DEFAULT_TOKENS));
                });

        assertRejectedCorpusNumber("tokenCount", "1.5", "tokenCount must be a positive integer");
        assertRejectedCorpusNumber("configuredBudget", "2147483648", "configuredBudget must be a positive integer");
        assertRejectedGeneratorParameter("1.5");
        assertRejectedGeneratorParameter("2147483648");
        assertRejectedGeneratorParameter("18446744073709551617");
    }

    @Test
    @DisplayName("every shared JSON shape fitting the configured defaults reaches both production consumers")
    void shouldFitEveryCorpusShapeWithinBothConfiguredDefaults() {
        JsonProfileCodec ingressProfile =
                requestProfile(HttpConfig.builder().maxBodySize(2_097_152).build(), DEFAULT_TOKENS);
        McpRequestReader ingress = new McpRequestReader(ingressProfile);
        McpRequestDispatcher output = outputDispatcher();

        for (McpJsonTokenCorpus.Row row : McpJsonTokenCorpus.bothConfiguredDefaultsRows()) {
            McpProtocolCodec.Decoded decoded = ingress.read(row.renderedUtf8());
            assertThat(isRejected(decoded))
                    .as("%s must fit the default ingress token budget", row.id())
                    .isFalse();
            // The reader keeps only a request object, so the decoded value of every shape, arrays and scalars
            // included, comes from the same request setup.
            Object value = plainValue(ingressProfile.decode(row.renderedUtf8(), Object.class));
            assertThat(output.normalizeStructuredContent(value))
                    .as("%s must fit the independent default output token budget", row.id())
                    .isNotNull();
        }
    }

    @Test
    @DisplayName("output normalization preserves pinned finite numbers and rejects non-finite Java values")
    void shouldPreserveNumericFidelityAcrossOutputNormalization() {
        McpJsonTokenCorpus.Row numericRow = McpJsonTokenCorpus.outputNormalizationRows().stream()
                .filter(row -> row.id().equals("output-numeric-fidelity"))
                .findFirst()
                .orElseThrow();
        McpRequestReader ingress = new McpRequestReader(requestProfile(
                HttpConfig.builder().maxBodySize(numericRow.maxBodyBytes()).build(), DEFAULT_TOKENS));
        McpProtocolCodec.Decoded decoded = ingress.read(numericRow.renderedUtf8());
        assertThat(isRejected(decoded)).isFalse();

        McpRequestDispatcher dispatcher = outputDispatcher();
        @SuppressWarnings("unchecked")
        Map<String, Object> normalized = (Map<String, Object>)
                dispatcher.normalizeStructuredContent(decoded.envelope().getMap());
        assertThat(normalized.get("precise"))
                .isInstanceOf(BigDecimal.class)
                .extracting(value -> ((BigDecimal) value).toPlainString())
                .isEqualTo("0.1000");
        assertThat(normalized.get("large"))
                .isInstanceOf(BigDecimal.class)
                .extracting(value -> ((BigDecimal) value).toPlainString())
                .isEqualTo(((BigDecimal) decoded.envelope().getValue("large")).toPlainString());
        for (Number nonFinite : List.of(
                Double.NaN,
                Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY,
                Float.NaN,
                Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY)) {
            assertThatThrownBy(() -> dispatcher.normalizeStructuredContent(nonFinite))
                    .as("non-finite Java value %s must not cross output normalization as a quoted string", nonFinite)
                    .isInstanceOf(RuntimeException.class);
        }
    }

    /** Builds the request setup production builds from these settings. */
    private static JsonProfileCodec requestProfile(HttpConfig httpConfig, int ingressMaxTokens) {
        return ProtocolJsonProfiles.request(McpRequestReader.limits(httpConfig.maxBodySize(), ingressMaxTokens));
    }

    /** Reports whether the reader refused the bytes as malformed: a parse error, never a decoded value. */
    private static boolean isRejected(McpProtocolCodec.Decoded decoded) {
        return decoded.isError() && decoded.error().code() == McpProtocolCodec.PARSE_ERROR;
    }

    /** Unwraps the request setup's top-level {@code JsonObject} or {@code JsonArray} to its plain map or list. */
    private static Object plainValue(Object decoded) {
        return switch (decoded) {
            case JsonObject object -> object.getMap();
            case JsonArray array -> array.getList();
            case null, default -> decoded;
        };
    }

    private static void assertBoundary(
            java.util.List<McpJsonTokenCorpus.Row> rows,
            String id,
            int tokenCount,
            int configuredBudget,
            McpJsonTokenCorpus.Expected expected) {
        assertThat(rows).filteredOn(row -> row.id().equals(id)).singleElement().satisfies(row -> {
            assertThat(row.tokenCount()).isEqualTo(tokenCount);
            assertThat(row.configuredBudget()).isEqualTo(configuredBudget);
            assertThat(row.expected()).isEqualTo(expected);
        });
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError("SHA-256 is required by the JDK", unavailable);
        }
    }

    private static McpRequestDispatcher outputDispatcher() {
        SecurityRuntime securityRuntime = mock(SecurityRuntime.class);
        return new McpRequestDispatcher(
                McpServerConfig.builder().outputMaxTokens(DEFAULT_TOKENS).build(),
                securityRuntime,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                HttpConfig.builder().build(),
                McpToolRegistry.build(Set.of()),
                mock(McpPolicyEnforcer.class),
                NO_OP_CONTEXT_HOLDER,
                new CorrelationContextFactory(Optional.empty()));
    }

    private static void assertRejectedCorpusNumber(String field, String value, String expectedMessage) {
        String tokenCount = field.equals("tokenCount") ? value : "2";
        String configuredBudget = field.equals("configuredBudget") ? value : "1024";
        String row = "{\"id\":\"invalid\",\"structuralClasses\":[\"flat-array\"],"
                + "\"consumers\":[\"ingress-unit\"],\"generator\":{\"description\":\"literal\","
                + "\"parameters\":{\"json\":\"[]\"}},\"tokenCount\":" + tokenCount
                + ",\"configuredBudget\":" + configuredBudget
                + ",\"expected\":\"accept\",\"maxBodyBytes\":1024}";

        assertThatThrownBy(() -> McpJsonTokenCorpus.parseBytes(row.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(expectedMessage);
    }

    private static void assertRejectedGeneratorParameter(String value) {
        String row = "{\"id\":\"invalid\",\"structuralClasses\":[\"flat-array\"],"
                + "\"consumers\":[\"ingress-unit\"],\"generator\":{\"description\":\"flat-scalar-array\","
                + "\"parameters\":{\"elementCount\":" + value + "}},\"tokenCount\":3,"
                + "\"configuredBudget\":1024,\"expected\":\"accept\",\"maxBodyBytes\":1024}";

        assertThatThrownBy(() -> McpJsonTokenCorpus.parseBytes(row.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("elementCount must be a positive integer");
    }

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
}
