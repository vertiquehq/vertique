// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.vertique.core.json.JsonProfileId;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** A REST client method returning {@code Object} receives the profile's {@code JsonObject}. */
@DisplayName("RestClient Object return")
class RestClientObjectReturnTest {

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

    /** Client whose methods return {@code Object}. */
    @RestClient(name = "object-return")
    @Path("/data")
    @Produces("application/json")
    interface ObjectClient {
        /** Fetches an object. */
        @GET
        @Path("/object")
        Future<Object> object();

        /** Fetches an array. */
        @GET
        @Path("/array")
        Future<Object> array();
    }

    private ObjectClient client() {
        return RestClientBuilder.create(vertx)
                .baseUrl("http://127.0.0.1:" + wireMock.getPort())
                .jsonProfile(JsonProfileId.of("vertique"))
                .build(ObjectClient.class);
    }

    @Test
    @DisplayName("objectReturnIsAJsonObject — an Object return is a JsonObject, not a Map, and an array a JsonArray")
    void objectReturnIsAJsonObject() throws Exception {
        // GIVEN a stub returning a JSON object and a JSON array, and a client on the vertique profile
        wireMock.stubFor(get(urlEqualTo("/data/object"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"a\":[1,2]}")));
        wireMock.stubFor(get(urlEqualTo("/data/array"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("[1,2]")));
        ObjectClient client = client();

        // WHEN the Object-returning methods are called
        Object object =
                client.object().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        Object array = client.array().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

        // THEN the object is a JsonObject, which is not a Map, holding the array, and the array is a JsonArray
        assertInstanceOf(JsonObject.class, object);
        assertFalse(object instanceof Map, "an Object return must not be a java.util.Map");
        assertEquals(new JsonArray().add(1).add(2), ((JsonObject) object).getJsonArray("a"));
        assertInstanceOf(JsonArray.class, array);
        assertEquals(new JsonArray().add(1).add(2), array);
    }
}
