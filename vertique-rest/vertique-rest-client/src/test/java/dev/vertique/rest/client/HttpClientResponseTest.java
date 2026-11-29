// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.reflect.TypeRef;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.VertxJsonSupport;
import dev.vertique.rest.client.exception.RestClientException;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link HttpClientResponse}.
 *
 * <p>Verifies status code/message accessors, header access, body deserialization via
 * {@code bodyAs(Class, JsonProfileCodec)}, {@code bodyAs(TypeRef, JsonProfileCodec)},
 * and {@code bodyAsString()}.
 */
class HttpClientResponseTest {

    /** Simple DTO used in deserialization tests. */
    record Item(String name) {}

    @SuppressWarnings("unchecked")
    private HttpResponse<Buffer> mockResponse(int statusCode, String statusMessage, String bodyJson) {
        HttpResponse<Buffer> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.statusMessage()).thenReturn(statusMessage);
        when(response.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        Buffer body = bodyJson != null ? Buffer.buffer(bodyJson) : null;
        when(response.body()).thenReturn(body);
        return response;
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<Buffer> mockResponseWithHeaders(
            int statusCode, String statusMessage, String bodyJson, MultiMap headers) {
        HttpResponse<Buffer> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.statusMessage()).thenReturn(statusMessage);
        when(response.headers()).thenReturn(headers);
        Buffer body = bodyJson != null ? Buffer.buffer(bodyJson) : null;
        when(response.body()).thenReturn(body);
        return response;
    }

    private HttpClientResponse subject;

    @BeforeEach
    void setUp() {
        subject = new HttpClientResponse(mockResponse(200, "OK", "{\"name\":\"test\"}"));
    }

    // --- Accessor tests ---

    @Test
    @DisplayName("statusCode() returns the HTTP status code from the underlying response")
    void statusCodeReturnsCorrectValue() {
        assertThat(subject.statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("statusMessage() returns the HTTP status message from the underlying response")
    void statusMessageReturnsCorrectValue() {
        assertThat(subject.statusMessage()).isEqualTo("OK");
    }

    @Test
    @DisplayName("headers() returns the response headers, never null")
    void headersAreNeverNull() {
        assertThat(subject.headers()).isNotNull();
    }

    @Test
    @DisplayName("headers() returns headers from the underlying response")
    void headersContainExpectedValues() {
        MultiMap headers = MultiMap.caseInsensitiveMultiMap();
        headers.set("Content-Type", "application/json");
        headers.set("X-Request-Id", "abc-123");

        HttpClientResponse response =
                new HttpClientResponse(mockResponseWithHeaders(200, "OK", "{\"name\":\"a\"}", headers));

        assertThat(response.headers().get("Content-Type")).isEqualTo("application/json");
        assertThat(response.headers().get("X-Request-Id")).isEqualTo("abc-123");
    }

    @Test
    @DisplayName("body() returns the raw buffer, never null")
    void bodyIsNeverNull() {
        assertThat(subject.body()).isNotNull();
    }

    @Test
    @DisplayName("body() returns empty buffer when underlying response body is null")
    void bodyIsEmptyWhenUnderlyingBodyIsNull() {
        HttpClientResponse response = new HttpClientResponse(mockResponse(204, "No Content", null));
        assertThat(response.body()).isNotNull();
        assertThat(response.body().length()).isEqualTo(0);
    }

    // --- bodyAsString tests ---

    @Test
    @DisplayName("bodyAsString() decodes body as UTF-8 string")
    void bodyAsStringDecodesUtf8() {
        assertThat(subject.bodyAsString()).isEqualTo("{\"name\":\"test\"}");
    }

    @Test
    @DisplayName("bodyAsString() returns empty string when body is empty")
    void bodyAsStringReturnsEmptyForEmptyBody() {
        HttpClientResponse response = new HttpClientResponse(mockResponse(204, "No Content", null));
        assertThat(response.bodyAsString()).isEqualTo("");
    }

    // --- bodyAs with a JSON profile ---

    private static final JsonProfileCodec PROFILE = Jackson2JsonProfiles.of(
            JsonProfileId.of("test"), new ObjectMapper().registerModule(VertxJsonSupport.module()));

    @Test
    @DisplayName("bodyAs(Class, JsonProfileCodec) decodes the body buffer into the target type")
    void bodyAsClassDecodesThroughAProfile() {
        // GIVEN a response whose body is a JSON object
        // WHEN the body is decoded through a profile
        Item item = subject.bodyAs(Item.class, PROFILE);

        // THEN the target type is returned
        assertThat(item).isEqualTo(new Item("test"));
    }

    @Test
    @DisplayName("bodyAs(Class, JsonProfileCodec) fails with RestClientException caused by JsonCodecException")
    void bodyAsClassWithProfileFailsWithANeutralCause() {
        // GIVEN a response whose body is not JSON
        HttpClientResponse response = new HttpClientResponse(mockResponse(200, "OK", "not-json"));

        // WHEN the body is decoded through a profile, THEN the failure keeps its message and carries the
        // neutral cause
        assertThatThrownBy(() -> response.bodyAs(Item.class, PROFILE))
                .isInstanceOf(RestClientException.class)
                .hasMessageContaining("Failed to deserialize response body")
                .hasCauseInstanceOf(JsonCodecException.class);
    }

    @Test
    @DisplayName("bodyAs(TypeRef, JsonProfileCodec) decodes a JSON array into List<T>")
    void bodyAsTypeRefDecodesThroughAProfile() {
        // GIVEN a response whose body is a JSON array
        HttpClientResponse response = new HttpClientResponse(mockResponse(200, "OK", "[{\"name\":\"a\"}]"));

        // WHEN the body is decoded through a profile with a TypeRef
        List<Item> items = response.bodyAs(new TypeRef<List<Item>>() {}, PROFILE);

        // THEN a list of one item is returned
        assertThat(items).containsExactly(new Item("a"));
    }

    @Test
    @DisplayName("bodyAs(TypeRef, JsonProfileCodec) fails with RestClientException caused by JsonCodecException")
    void bodyAsTypeRefWithProfileFailsWithANeutralCause() {
        // GIVEN a response whose body is not a JSON array
        HttpClientResponse response = new HttpClientResponse(mockResponse(200, "OK", "not-json-array"));

        // WHEN the body is decoded through a profile, THEN the neutral cause is carried
        assertThatThrownBy(() -> response.bodyAs(new TypeRef<List<Item>>() {}, PROFILE))
                .isInstanceOf(RestClientException.class)
                .hasMessageContaining("Failed to deserialize response body")
                .hasCauseInstanceOf(JsonCodecException.class);
    }

    @Test
    @DisplayName("bodyAs(Object.class, JsonProfileCodec) returns the profile's JsonObject")
    void bodyAsObjectReturnsAJsonObject() {
        // GIVEN a response whose body is a JSON object
        // WHEN it is decoded as Object through a profile
        Object decoded = subject.bodyAs(Object.class, PROFILE);

        // THEN the profile's JsonObject is returned
        assertThat(decoded).isInstanceOf(JsonObject.class);
        assertThat(((JsonObject) decoded).getString("name")).isEqualTo("test");
    }
}
