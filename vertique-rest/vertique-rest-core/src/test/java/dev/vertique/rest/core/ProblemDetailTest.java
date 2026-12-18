// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Verifies problem detail factories, builders and JSON extension members. */
class ProblemDetailTest {

    private final ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    @Test
    @DisplayName("of(status, detail, instance) creates full ProblemDetail")
    void shouldCreateFullProblemDetail() {
        ProblemDetail pd = ProblemDetail.of(404, "Item not found", "/items/42");
        assertEquals("about:blank", pd.type());
        assertEquals("Not Found", pd.title());
        assertEquals(404, pd.status());
        assertEquals("Item not found", pd.detail());
        assertEquals("/items/42", pd.instance());
    }

    @Test
    @DisplayName("of(status, detail) creates ProblemDetail without instance")
    void shouldCreateProblemDetailWithoutInstance() {
        ProblemDetail pd = ProblemDetail.of(400, "Invalid input");
        assertEquals("about:blank", pd.type());
        assertEquals("Bad Request", pd.title());
        assertEquals(400, pd.status());
        assertEquals("Invalid input", pd.detail());
        assertNull(pd.instance());
    }

    @Test
    @DisplayName("titleForStatus maps standard HTTP status codes")
    void shouldMapStandardStatusCodes() {
        assertEquals("Bad Request", ProblemDetail.titleForStatus(400));
        assertEquals("Unauthorized", ProblemDetail.titleForStatus(401));
        assertEquals("Forbidden", ProblemDetail.titleForStatus(403));
        assertEquals("Not Found", ProblemDetail.titleForStatus(404));
        assertEquals("Method Not Allowed", ProblemDetail.titleForStatus(405));
        assertEquals("Not Acceptable", ProblemDetail.titleForStatus(406));
        assertEquals("Conflict", ProblemDetail.titleForStatus(409));
        assertEquals("Payload Too Large", ProblemDetail.titleForStatus(413));
        assertEquals("Unsupported Media Type", ProblemDetail.titleForStatus(415));
        assertEquals("Unprocessable Entity", ProblemDetail.titleForStatus(422));
        assertEquals("Too Many Requests", ProblemDetail.titleForStatus(429));
        assertEquals("Internal Server Error", ProblemDetail.titleForStatus(500));
        assertEquals("Bad Gateway", ProblemDetail.titleForStatus(502));
        assertEquals("Service Unavailable", ProblemDetail.titleForStatus(503));
        assertEquals("Gateway Timeout", ProblemDetail.titleForStatus(504));
    }

    @Test
    @DisplayName("titleForStatus returns 'Error' for unknown status codes")
    void shouldReturnErrorForUnknownStatus() {
        assertEquals("Error", ProblemDetail.titleForStatus(418));
        assertEquals("Error", ProblemDetail.titleForStatus(599));
    }

    @Test
    @DisplayName("JSON serialization omits null fields")
    void shouldOmitNullFieldsInJson() throws JsonProcessingException {
        ProblemDetail pd = ProblemDetail.of(500, "Something went wrong");
        String json = mapper.writeValueAsString(pd);

        assertTrue(json.contains("\"type\""));
        assertTrue(json.contains("\"title\""));
        assertTrue(json.contains("\"status\""));
        assertTrue(json.contains("\"detail\""));
        assertFalse(json.contains("\"instance\"")); // null, should be omitted
        assertNull(pd.code());
        assertFalse(json.contains("\"code\""));
    }

    @Test
    @DisplayName("JSON serialization includes all non-null fields")
    void shouldIncludeAllNonNullFieldsInJson() throws JsonProcessingException {
        ProblemDetail pd = ProblemDetail.of(404, "Not found", "/items/42");
        String json = mapper.writeValueAsString(pd);

        assertTrue(json.contains("\"type\":\"about:blank\""));
        assertTrue(json.contains("\"title\":\"Not Found\""));
        assertTrue(json.contains("\"status\":404"));
        assertTrue(json.contains("\"detail\":\"Not found\""));
        assertTrue(json.contains("\"instance\":\"/items/42\""));
    }

    @Test
    @DisplayName("builder() provides fluent setters for all standard fields")
    void shouldBuildWithAllStandardFields() {
        ProblemDetail pd = ProblemDetail.builder()
                .type("https://example.com/problems/test")
                .title("Test Problem")
                .status(422)
                .detail("Something went wrong")
                .instance("/requests/42")
                .build();

        assertEquals("https://example.com/problems/test", pd.type());
        assertEquals("Test Problem", pd.title());
        assertEquals(422, pd.status());
        assertEquals("Something went wrong", pd.detail());
        assertEquals("/requests/42", pd.instance());
    }

    @Test
    @DisplayName("extension() adds entries serialized inline in JSON")
    void shouldSerializeExtensionsInline() throws JsonProcessingException {
        ProblemDetail pd = ProblemDetail.builder()
                .status(429)
                .detail("Rate limit exceeded")
                .extension("limit", 100)
                .extension("retryAfter", 60)
                .build();

        String json = mapper.writeValueAsString(pd);
        assertTrue(json.contains("\"limit\":100"));
        assertTrue(json.contains("\"retryAfter\":60"));
    }

    @Test
    @DisplayName("An existing code extension still serializes inline without a typed code")
    void shouldPreserveLegacyCodeExtension() throws JsonProcessingException {
        ProblemDetail pd = ProblemDetail.builder().extension("code", "LEGACY").build();

        JsonNode json = mapper.readTree(mapper.writeValueAsString(pd));

        assertEquals("LEGACY", json.path("code").asText());
    }

    @Test
    @DisplayName("Extensions supply standard JSON members when the typed fields are absent")
    void shouldPreserveExtensionsForAbsentFields() throws JsonProcessingException {
        Map<String, Object> extensions = Map.of(
                "type", "/problems/quota",
                "title", "Quota exceeded",
                "status", 429,
                "detail", "Too many items",
                "instance", "/items/42");
        ProblemDetail pd = ProblemDetail.builder().extensions(extensions).build();

        JsonNode json = mapper.readTree(mapper.writeValueAsString(pd));

        assertEquals(mapper.valueToTree(extensions), json);
    }

    @Test
    @DisplayName("Typed fields supplied by a subclass take precedence over conflicting extensions")
    void shouldPreferTypedFieldsFromSubclassConstructor() throws JsonProcessingException {
        ProblemDetail pd = new QuotaProblem(Map.of(
                "type", "about:blank",
                "title", "Conflict",
                "status", 409,
                "detail", "Conflict detected",
                "instance", "/other",
                "code", "LEGACY",
                "limit", 100));

        JsonNode json = mapper.readTree(mapper.writeValueAsString(pd));

        assertEquals("QUOTA_EXCEEDED", pd.code());
        assertEquals("/problems/quota", json.path("type").asText());
        assertEquals("Quota exceeded", json.path("title").asText());
        assertEquals(429, json.path("status").asInt());
        assertEquals("Too many items", json.path("detail").asText());
        assertEquals("/items/42", json.path("instance").asText());
        assertEquals("QUOTA_EXCEEDED", json.path("code").asText());
        assertEquals(100, json.path("limit").asInt());
        assertFalse(json.has("extensions"));
    }

    @Test
    @DisplayName("A subclass can serialize typed fields with a null extension map")
    void shouldSerializeSubclassWithoutExtensions() throws JsonProcessingException {
        ProblemDetail pd = new QuotaProblem(null);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(pd));

        assertEquals(429, json.path("status").asInt());
        assertEquals("QUOTA_EXCEEDED", json.path("code").asText());
        assertFalse(json.has("extensions"));
    }

    private static final class QuotaProblem extends ProblemDetail {
        QuotaProblem(Map<String, Object> extensions) {
            super(
                    "/problems/quota",
                    "Quota exceeded",
                    429,
                    "Too many items",
                    "/items/42",
                    "QUOTA_EXCEEDED",
                    extensions);
        }
    }

    @Test
    @DisplayName("Only a validation problem overrides the errors extension with typed errors")
    void shouldPreferTypedErrorsWhenPresent() throws JsonProcessingException {
        ValidationProblemDetail validation = ValidationProblemDetail.builder()
                .status(400)
                .error(ValidationErrorDetail.ofPointer("/name", "required"))
                .extension("errors", "legacy")
                .extension("status", 409)
                .extension("requestId", "abc")
                .build();
        ProblemDetail ordinary =
                ProblemDetail.builder().extension("errors", "legacy").build();

        JsonNode validationJson = mapper.readTree(mapper.writeValueAsString(validation));
        JsonNode ordinaryJson = mapper.readTree(mapper.writeValueAsString(ordinary));

        assertEquals("/name", validationJson.at("/errors/0/pointer").asText());
        assertEquals(400, validationJson.path("status").asInt());
        assertEquals("abc", validationJson.path("requestId").asText());
        assertEquals("legacy", ordinaryJson.path("errors").asText());
    }

    @Test
    @DisplayName("A typed code wins over an extension in either order and is emitted only once")
    void shouldPreferTypedCodeInEitherOrder() throws JsonProcessingException {
        ProblemDetail typedFirst = ProblemDetail.builder()
                .code("ITEM_MISSING")
                .extension("limit", 5)
                .extension("code", "LEGACY")
                .build();
        ProblemDetail extensionFirst = ProblemDetail.builder()
                .extension("code", "LEGACY")
                .code("ITEM_MISSING")
                .extension("limit", 5)
                .build();

        for (ProblemDetail pd : new ProblemDetail[] {typedFirst, extensionFirst}) {
            JsonNode json = mapper.readTree(mapper.writeValueAsString(pd));
            assertEquals("ITEM_MISSING", pd.code());
            assertEquals(5, json.path("limit").asInt());
            assertEquals("ITEM_MISSING", json.path("code").asText());
        }
    }

    @Test
    @DisplayName("toBuilder() retains the typed code and unrelated inline extensions")
    void shouldCopyCodeAndExtensions() throws JsonProcessingException {
        ProblemDetail original = ProblemDetail.builder()
                .code("QUOTA_EXCEEDED")
                .extension("limit", 100)
                .build();

        ProblemDetail copy = original.toBuilder().instance("/items").build();

        assertEquals("QUOTA_EXCEEDED", copy.code());
        JsonNode json = mapper.readTree(mapper.writeValueAsString(copy));
        assertEquals("QUOTA_EXCEEDED", json.path("code").asText());
        assertEquals(100, json.path("limit").asInt());
    }

    @Test
    @DisplayName("toBuilder() produces a modified copy without changing the original")
    void shouldSupportToBuilder() {
        ProblemDetail original = ProblemDetail.of(404, "Not found");
        assertNull(original.instance());

        ProblemDetail enriched = original.toBuilder().instance("/items/42").build();

        assertNull(original.instance());
        assertEquals("/items/42", enriched.instance());
        assertEquals(original.status(), enriched.status());
        assertEquals(original.detail(), enriched.detail());
        assertEquals(original.type(), enriched.type());
        assertEquals(original.title(), enriched.title());
    }
}
