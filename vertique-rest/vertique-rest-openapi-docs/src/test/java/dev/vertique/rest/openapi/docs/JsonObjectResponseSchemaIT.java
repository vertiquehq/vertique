// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.openapi.docs;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.rest.openapi.docs.fixture.responses.it.WrapperApi;
import dev.vertique.rest.openapi.docs.fixture.responses.it.WrapperResource;
import dev.vertique.rest.openapi.docs.fixture.support.Futures;
import dev.vertique.rest.openapi.docs.fixture.support.StartupDeployments;
import dev.vertique.rest.openapi.docs.fixture.support.StartupDeployments.Outcome;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Deploys the documented application {@code wrappers} under {@code web-validation} and checks that
 * its public document describes Vert.x's {@code JsonObject} and {@code JsonArray} as the plain
 * object and array they serialize as: the root {@code JsonObject} response has the schema of a
 * {@code Map<String, Object>} response, and the wrapper members of a record have the schemas of its
 * plain {@code Map} and {@code List} members.
 *
 * <p>One loopback-bound deployment and one client serve the class; both are released in {@code
 * AfterAll} on every path.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class JsonObjectResponseSchemaIT {

    private static final String HOST = "127.0.0.1";

    /** The prefix of every reference to a component schema. */
    private static final String COMPONENTS_PREFIX = "#/components/schemas/";

    private static Vertx vertx;
    private static WebClient client;
    private static Outcome deployment;

    @BeforeAll
    static void deploy(Vertx sharedVertx) throws Exception {
        vertx = sharedVertx;
        client = WebClient.create(vertx);
        JsonObject config = InputAssemblyIT.webValidationConfig(WrapperApi.NAME);
        vertx.sharedData().getLocalMap(StartupDeployments.LOCAL_MAP).clear();
        deployment =
                StartupDeployments.deploy(vertx, () -> DaggerJsonObjectResponseTestComponents_WrapperComponent.factory()
                        .create(config)
                        .httpVerticle());
    }

    @AfterAll
    static void undeployAndCloseTheClient() throws Exception {
        try {
            StartupDeployments.undeploy(vertx, deployment);
        } finally {
            vertx.sharedData().getLocalMap(StartupDeployments.LOCAL_MAP).clear();
            client.close();
        }
    }

    @Test
    @DisplayName("The served response schemas describe JsonObject and JsonArray as a plain object and array")
    void servedResponseSchemaIsAPlainObject() throws Exception {
        // Given: the wrappers application deployed with an enabled public document
        assertNull(deployment.failure(), () -> "the wrappers deployment failed: " + deployment.failure());
        assertNotNull(deployment.port(), "the wrappers deployment published a port");

        // When: the document is fetched
        JsonObject document = publishedDocument();

        // Then: the root JsonObject response has the schema of the Map<String,Object> response
        JsonObject objectResponse = responseSchema(document, WrapperResource.ROUTE + WrapperResource.OBJECT_PATH);
        JsonObject mapResponse = responseSchema(document, WrapperResource.ROUTE + WrapperResource.MAP_PATH);

        // And: the wrapper members of the record have the schemas of its plain members, with no bean property
        JsonObject view = responseSchema(document, WrapperResource.ROUTE + WrapperResource.VIEW_PATH);
        JsonObject properties = view.getJsonObject("properties");
        assertNotNull(properties, () -> "the view response has properties: " + view.encode());
        JsonObject o = resolve(document, properties.getJsonObject("o"));
        JsonObject a = resolve(document, properties.getJsonObject("a"));
        assertAll(
                "the published schemas",
                () -> assertEquals(mapResponse, objectResponse, "the root JsonObject response has the schema of a Map"),
                () -> assertEquals(resolve(document, properties.getJsonObject("m")), o, "o has the schema of m"),
                () -> assertEquals(resolve(document, properties.getJsonObject("l")), a, "a has the schema of l"),
                () -> assertFalse(o.containsKey("properties"), () -> "o carries no bean property: " + o.encode()),
                () -> assertFalse(a.containsKey("properties"), () -> "a carries no bean property: " + a.encode()),
                () -> assertFalse(
                        document.getJsonObject("components").encode().contains("\"map\":{"),
                        "no published component carries a map property"));
    }

    private static JsonObject publishedDocument() throws Exception {
        String path = InputAssemblyIT.documentPath(WrapperApi.NAME, InputAssemblyIT.JSON_FORM);
        HttpResponse<Buffer> response =
                Futures.await(client.get(deployment.port(), HOST, path).send(), StartupDeployments.BOUND);
        assertEquals(200, response.statusCode(), () -> "GET " + path + ": " + response.bodyAsString());
        return new JsonObject(response.body());
    }

    /** Returns the resolved {@code 200} JSON response schema of a {@code GET} operation. */
    private static JsonObject responseSchema(JsonObject document, String path) {
        JsonObject item = document.getJsonObject("paths").getJsonObject(path);
        assertNotNull(
                item,
                () -> "the document has path " + path + "; paths: "
                        + document.getJsonObject("paths").fieldNames());
        JsonObject schema = item.getJsonObject("get")
                .getJsonObject("responses")
                .getJsonObject("200")
                .getJsonObject("content")
                .getJsonObject("application/json")
                .getJsonObject("schema");
        assertNotNull(schema, () -> "GET " + path + " publishes a 200 JSON schema: " + item.encode());
        return resolve(document, schema);
    }

    /** Follows a reference to a component schema, repeatedly, until the schema is not a reference. */
    private static JsonObject resolve(JsonObject document, JsonObject schema) {
        JsonObject current = schema;
        while (current.containsKey("$ref")) {
            String ref = current.getString("$ref");
            assertTrue(ref.startsWith(COMPONENTS_PREFIX), () -> "a component reference: " + ref);
            JsonObject target = document.getJsonObject("components")
                    .getJsonObject("schemas")
                    .getJsonObject(ref.substring(COMPONENTS_PREFIX.length()));
            assertNotNull(target, () -> "the component " + ref + " is published");
            current = target;
        }
        return current;
    }
}
