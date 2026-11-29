// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.VertxJsonSupport;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** A body argument is encoded with the registry-resolved profile, and a null argument sends no body. */
@DisplayName("RestClient request body encoding")
class RestClientRequestBodyTest {

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().bindAddress("127.0.0.1"))
            .build();

    static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() {
        vertx.close();
    }

    /** Record sent as the body; snake-case naming shows which profile encoded it. */
    record Rec(String itemName, int itemCount) {}

    /** Client with one unannotated body argument. */
    @RestClient(name = "request-body")
    @Path("/items")
    @Consumes("application/json")
    @Produces("application/json")
    interface BodyClient {
        /** Posts the record. */
        @POST
        Future<Void> create(Rec body);
    }

    @Test
    @DisplayName("bodyArgumentIsEncodedWithTheResolvedProfileAndNullSendsNoBody")
    void bodyArgumentIsEncodedWithTheResolvedProfileAndNullSendsNoBody() throws Exception {
        // GIVEN a client resolved through the registry to a snake-case profile, with no explicit profile
        wireMock.stubFor(post(urlEqualTo("/items")).willReturn(aResponse().withStatus(204)));
        ObjectMapper snakeMapper = new ObjectMapper()
                .registerModule(VertxJsonSupport.module())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        JsonProfileId snake = JsonProfileId.of("snake");
        BodyClient client = RestClientBuilder.create(vertx)
                .baseUrl("http://127.0.0.1:" + wireMock.getPort())
                .jsonProfileRegistry(
                        new DefaultJsonProfileRegistry(Set.of(Jackson2JsonProfiles.of(snake, snakeMapper))))
                .jsonProfile(snake)
                .build(BodyClient.class);

        // WHEN the method is called with a record, and then with null
        client.create(new Rec("a", 1)).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        client.create(null).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

        // THEN the first request body is snake-case JSON and the second request carries no body
        List<LoggedRequest> requests = wireMock.findAll(
                com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlEqualTo("/items")));
        assertEquals(2, requests.size());
        assertEquals("{\"item_name\":\"a\",\"item_count\":1}", requests.get(0).getBodyAsString());
        assertTrue(requests.get(1).getBody() == null || requests.get(1).getBody().length == 0, "null sends no body");
    }
}
