// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.vertique.core.json.JsonCodecException;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.VertxJsonSupport;
import dev.vertique.rest.client.exception.RestClientException;
import dev.vertique.rest.client.exception.RestClientResponseException;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Parameterized integration tests for HTTP-level response failures.
 *
 * <p>Each {@link KnownIntegrationFailure} scenario configures WireMock to return a specific
 * problematic HTTP response and asserts that the REST client proxy throws the expected exception.
 * Additional focused tests cover {@code problem+json} body access and status code checks.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class RestClientResponseFailureIT {

    // --- Test DTOs ---

    /** Generic item DTO for deserialization tests. */
    record Item(String name) {}

    // --- Minimal client interface ---

    @RestClient(name = "response-failure-test")
    @Path("/test")
    @Produces("application/json")
    interface ResponseFailureClient {
        /** Simple GET method returning a typed item. */
        @GET
        Future<Item> get();
    }

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().bindAddress("127.0.0.1"))
            .build();

    /**
     * Resets all WireMock stubs and serve-events before each test. The server stays up for the
     * whole class: restarting it per test races stub registration against in-flight dispatch
     * under full-suite load, which surfaces as unexplained 404s.
     */
    @BeforeEach
    void resetStubs() {
        wireMock.resetAll();
    }

    /**
     * Builds a {@link ResponseFailureClient} pointing at the WireMock server.
     *
     * @param vertx the Vert.x instance
     * @return a ready-to-use test client
     */
    private ResponseFailureClient buildClient(Vertx vertx) {
        return new RestClientBuilder(vertx)
                .baseUrl("http://127.0.0.1:" + wireMock.getPort())
                .build(ResponseFailureClient.class);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(KnownIntegrationFailure.class)
    @DisplayName("Response failure scenario fails with expected exception type")
    void responseFailureScenario(KnownIntegrationFailure scenario, Vertx vertx, VertxTestContext ctx) {
        scenario.prepare(wireMock);
        ResponseFailureClient client = buildClient(vertx);

        client.get()
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertThat(err)
                            .as(
                                    "scenario %s: expected %s but got %s",
                                    scenario.name(),
                                    scenario.expectedExceptionType().getSimpleName(),
                                    err.getClass().getSimpleName())
                            .isInstanceOf(scenario.expectedExceptionType());
                    ctx.completeNow();
                })));
    }

    @Test
    @DisplayName("PROBLEM_JSON_400 exception carries parseable problem detail body")
    void problemJson400HasParseableProblemDetail(Vertx vertx, VertxTestContext ctx) {
        KnownIntegrationFailure.PROBLEM_JSON_400.prepare(wireMock);
        ResponseFailureClient client = buildClient(vertx);

        client.get()
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertThat(err).isInstanceOf(RestClientResponseException.class);
                    RestClientResponseException ex = (RestClientResponseException) err;
                    assertThat(ex.statusCode()).isEqualTo(400);
                    assertThat(ex.isClientError()).isTrue();

                    // Verify problem detail is parseable as a Map (avoids dependency on ProblemDetail class)
                    @SuppressWarnings("unchecked")
                    Map<String, Object> pd = ex.bodyAs(Map.class, PROFILE);
                    assertThat(pd).containsKey("title");
                    assertThat(pd.get("title")).isEqualTo("Bad Request");
                    assertThat(pd.get("status")).isEqualTo(400);
                    ctx.completeNow();
                })));
    }

    @Test
    @DisplayName("PROBLEM_JSON_409 exception has status 409 and parseable body")
    void problemJson409HasStatus409(Vertx vertx, VertxTestContext ctx) {
        KnownIntegrationFailure.PROBLEM_JSON_409.prepare(wireMock);
        ResponseFailureClient client = buildClient(vertx);

        client.get()
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertThat(err).isInstanceOf(RestClientResponseException.class);
                    RestClientResponseException ex = (RestClientResponseException) err;
                    assertThat(ex.statusCode()).isEqualTo(409);
                    assertThat(ex.isClientError()).isTrue();
                    ctx.completeNow();
                })));
    }

    @Test
    @DisplayName("SERVER_ERROR_JSON exception has isServerError()==true")
    void serverErrorJsonIsServerError(Vertx vertx, VertxTestContext ctx) {
        KnownIntegrationFailure.SERVER_ERROR_JSON.prepare(wireMock);
        ResponseFailureClient client = buildClient(vertx);

        client.get()
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertThat(err).isInstanceOf(RestClientResponseException.class);
                    RestClientResponseException ex = (RestClientResponseException) err;
                    assertThat(ex.isServerError()).isTrue();
                    assertThat(ex.isClientError()).isFalse();
                    assertThat(ex.statusCode()).isEqualTo(500);
                    ctx.completeNow();
                })));
    }

    @Test
    @DisplayName("RestClientResponseException carries request context with clientName and methodName")
    void responseExceptionHasRequestContext(Vertx vertx, VertxTestContext ctx) {
        KnownIntegrationFailure.STANDARD_404.prepare(wireMock);
        ResponseFailureClient client = buildClient(vertx);

        client.get()
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertThat(err).isInstanceOf(RestClientResponseException.class);
                    RestClientResponseException ex = (RestClientResponseException) err;
                    assertThat(ex.requestContext()).isNotNull();
                    assertThat(ex.requestContext().clientName()).isEqualTo("response-failure-test");
                    assertThat(ex.requestContext().methodName()).isEqualTo("get");
                    ctx.completeNow();
                })));
    }

    @Test
    @DisplayName("GATEWAY_TIMEOUT exception has status 504 and isServerError()==true")
    void gatewayTimeoutIsServerError(Vertx vertx, VertxTestContext ctx) {
        KnownIntegrationFailure.GATEWAY_TIMEOUT.prepare(wireMock);
        ResponseFailureClient client = buildClient(vertx);

        client.get()
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    assertThat(err).isInstanceOf(RestClientResponseException.class);
                    RestClientResponseException ex = (RestClientResponseException) err;
                    assertThat(ex.statusCode()).isEqualTo(504);
                    assertThat(ex.isServerError()).isTrue();
                    ctx.completeNow();
                })));
    }

    // --- Decoding through a JSON profile ---

    /** Error body shape for profile decoding. */
    record Err(String code) {}

    /** Problem detail shape for profile decoding. */
    record Problem(String title) {}

    private static final JsonProfileCodec PROFILE = Jackson2JsonProfiles.of(
            JsonProfileId.of("test"), new ObjectMapper().registerModule(VertxJsonSupport.module()));

    /** Calls the client against the current stub and returns the failure it produced. */
    private RestClientResponseException failureOf(Vertx vertx) throws Exception {
        Throwable failure = null;
        try {
            buildClient(vertx).get().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            failure = e.getCause();
        }
        assertThat(failure).isInstanceOf(RestClientResponseException.class);
        return (RestClientResponseException) failure;
    }

    private void stubFailure(String contentType, String body) {
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo("/test"))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader("Content-Type", contentType)
                        .withBody(body)));
    }

    @Test
    @DisplayName("errorBodyDecodesThroughAProfile — bodyAs(Class, profile) decodes a valid error body and fails"
            + " with a JsonCodecException cause on a truncated one")
    void errorBodyDecodesThroughAProfile(Vertx vertx) throws Exception {
        // GIVEN a response whose body is a valid error object
        stubFailure("application/json", "{\"code\":\"E1\"}");
        RestClientResponseException valid = failureOf(vertx);

        // WHEN it is decoded through a profile THEN the error is returned
        assertThat(valid.bodyAs(Err.class, PROFILE)).isEqualTo(new Err("E1"));

        // GIVEN a response whose body is truncated
        stubFailure("application/json", "{\"code\":");
        RestClientResponseException truncated = failureOf(vertx);

        // WHEN it is decoded through a profile THEN RestClientException carries the neutral cause
        assertThatThrownBy(() -> truncated.bodyAs(Err.class, PROFILE))
                .isInstanceOf(RestClientException.class)
                .hasCauseInstanceOf(JsonCodecException.class);
    }

    @Test
    @DisplayName("problemDetailDecodesThroughAProfile — problemDetail decodes problem+json and is empty on a"
            + " truncated body or another content type")
    void problemDetailDecodesThroughAProfile(Vertx vertx) throws Exception {
        // GIVEN a problem+json response with a valid body
        stubFailure("application/problem+json", "{\"title\":\"t\"}");
        // WHEN the problem detail is decoded through a profile THEN it is returned
        assertThat(failureOf(vertx).problemDetail(Problem.class, PROFILE)).contains(new Problem("t"));

        // GIVEN a problem+json response with a truncated body
        stubFailure("application/problem+json", "{\"title\":");
        // WHEN decoded THEN the result is empty
        assertThat(failureOf(vertx).problemDetail(Problem.class, PROFILE)).isEmpty();

        // GIVEN a valid body with another content type
        stubFailure("application/json", "{\"title\":\"t\"}");
        // WHEN decoded THEN the result is empty
        assertThat(failureOf(vertx).problemDetail(Problem.class, PROFILE)).isEmpty();
    }
}
