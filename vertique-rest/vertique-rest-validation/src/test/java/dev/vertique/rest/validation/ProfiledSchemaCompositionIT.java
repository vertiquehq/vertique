// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import dev.vertique.core.json.JsonProfile;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonSchemaFragment;
import dev.vertique.core.json.JsonSchemaTypeOverride;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.json.VertxJsonSupport;
import dev.vertique.rest.test.RestTestContributions;
import dev.vertique.rest.test.RestTestMount;
import dev.vertique.rest.test.RestTestMounts;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import io.vertx.junit5.VertxExtension;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * End-to-end proofs for how a profile's schema-type override <em>composes</em> with the annotations a
 * body property already carries and for an application-supplied profile whose override
 * needs no binding of its own.
 *
 * <p>Three compositions are covered:
 *
 * <ul>
 *   <li><strong>Bounds.</strong> Swagger property metadata on a strict {@code BigDecimal} bounds the
 *       number the profile writes and reads.</li>
 *   <li><strong>Redirect.</strong> {@code @Schema(implementation = String.class)} over a
 *       {@code BigDecimal} applies under every built-in profile, since none overrides the type.</li>
 *   <li><strong>Custom profile.</strong> An application profile contributed through the fixture's
 *       {@code RestTestContributions.jsonProfileCodecs} builder carries its own override into the
 *       gate with no schema registry, extra binding, or configuration key.</li>
 * </ul>
 *
 * <p>Requests are issued through a {@link WebClient} rather than a raw {@code HttpClient}: a raw
 * {@code HttpClientResponse} discards body buffers that arrive before a body handler is attached, so
 * under load {@code body()} can succeed with zero bytes while the status code is correct.
 */
@ExtendWith(VertxExtension.class)
// 60s rather than the default 20s: each method builds its own Dagger graph and router, and
// the redirect method builds two mounts.
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class ProfiledSchemaCompositionIT {

    private static final long ASYNC_TIMEOUT_SECONDS = 20;

    private static final Duration START_TIMEOUT = Duration.ofSeconds(20);

    private static final String LOOPBACK = "127.0.0.1";

    /** The {@code money} profile's id, selected by {@link MoneyResource} and registered below. */
    private static final String MONEY_PROFILE_ID = "money";

    // --- Fixture state ---

    private Vertx vertx;

    private WebClient client;

    private final List<HttpServer> servers = new ArrayList<>();

    /**
     * Captures the per-test Vert.x instance and creates the shared {@link WebClient}, bound to a
     * field so {@link #tearDown()} can close it.
     *
     * @param injectedVertx the per-test Vert.x instance injected by vertx-junit5
     */
    @BeforeEach
    void setUp(Vertx injectedVertx) {
        vertx = injectedVertx;
        // Redirects off: parity with the raw client; WebClient forwards Authorization across 3xx.
        client = WebClient.create(vertx, new WebClientOptions().setFollowRedirects(false));
    }

    /**
     * Closes the {@link WebClient} and then every server the test that just ran started.
     *
     * @throws Exception when a server close fails or times out
     */
    @AfterEach
    void tearDown() throws Exception {
        if (client != null) {
            client.close();
            client = null;
        }
        for (HttpServer server : servers) {
            server.close().toCompletionStage().toCompletableFuture().get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        servers.clear();
    }

    // --- property metadata narrows the profile fragment ---

    /**
     * Swagger property metadata on a {@code BigDecimal} under {@code vertique-strict}, which declares no
     * schema override, applies to the number the profile writes and reads: the accepted value must be a
     * JSON number inside the property's own {@code minimum} and {@code maximum}.
     *
     * @throws Exception when a round trip fails or times out
     */
    @Test
    @DisplayName("Property minimum and maximum bound the number of a strict BigDecimal")
    void propertyMetadataBoundsTheStrictNumber() throws Exception {
        NarrowedResource resource = new NarrowedResource();
        int port = start(gateMount(RestTestContributions.none()), Set.of(resource));

        assertEquals(
                200,
                post(port, "/narrowed/payment", "{\"amount\":1.50}").statusCode(),
                "a number inside the property's bounds must be accepted");
        assertEquals(1, resource.invocations.get(), "the accepted body must reach the resource exactly once");

        assertEquals(
                400,
                post(port, "/narrowed/payment", "{\"amount\":150}").statusCode(),
                "a number above the property's maximum of 100 must be rejected");
        assertEquals(
                400,
                post(port, "/narrowed/payment", "{\"amount\":\"1.50\"}").statusCode(),
                "a quoted amount must be rejected: the strict profile's BigDecimal wire shape is a number");

        assertEquals(1, resource.invocations.get(), "no rejected body may reach the resource");
    }

    /**
     * {@code @Schema(implementation = String.class)} over a {@code BigDecimal} is not a configuration
     * error under any built-in profile, since none declares a {@code BigDecimal} override: the redirect
     * applies under {@code vertique-strict} as under {@code vertique}, and the property validates as a
     * string, so a JSON number is rejected by the gate on both routes.
     *
     * @throws Exception when a round trip fails or times out
     */
    @Test
    @DisplayName("An implementation redirect mounts and applies under strict as under the vertique floor")
    void implementationRedirectAppliesOnStrictAndOnVertique() throws Exception {
        StrictRedirectResource strictResource = new StrictRedirectResource();
        VertiqueRedirectResource vertiqueResource = new VertiqueRedirectResource();
        int port = start(gateMount(RestTestContributions.none()), Set.of(strictResource, vertiqueResource));

        assertEquals(
                200,
                post(port, "/vertique-redirect/payment", "{\"amount\":\"1.50\"}")
                        .statusCode(),
                "the redirect must apply on the vertique floor: the property is a string");
        assertEquals(
                400,
                post(port, "/vertique-redirect/payment", "{\"amount\":1.5}").statusCode(),
                "the redirected property must be validated as a string, so a JSON number is rejected");
        assertEquals(
                400,
                post(port, "/strict-redirect/payment", "{\"amount\":1.5}").statusCode(),
                "the redirect must apply under strict too: the gate validates the property as a string");
        assertEquals(1, vertiqueResource.invocations.get(), "only the accepted body may reach the resource");
        assertEquals(0, strictResource.invocations.get(), "a rejected body must not reach the strict resource");
    }

    // --- a custom application profile ---

    /**
     * A {@code money} profile contributed through the fixture's
     * {@code RestTestContributions.jsonProfileCodecs} builder — a mapper that deserializes
     * {@link Money} from a JSON string plus one {@code INPUT} schema-type override declaring that same
     * string shape — reaches the gate with no schema registry, no extra Dagger binding, and no
     * configuration key beyond the route's {@code @JsonProfile("money")}.
     *
     * @throws Exception when a round trip fails or times out
     */
    @Test
    @DisplayName("A custom application profile's override applies with no additional binding")
    void customProfileOverrideAppliesWithNoAdditionalBinding() throws Exception {
        MoneyResource resource = new MoneyResource();
        RestTestContributions contributions = RestTestContributions.builder()
                .addJsonProfileCodec(moneyProfile())
                .build();
        int port = start(gateMount(contributions), Set.of(resource));

        assertEquals(
                200,
                post(port, "/money/price", "{\"price\":\"12.00\"}").statusCode(),
                "the profile's own wire form — a JSON string — must be accepted, which requires the override to "
                        + "have reached the synthesized schema");
        assertEquals(1, resource.invocations.get(), "the accepted body must reach the resource exactly once");

        assertEquals(
                400,
                post(port, "/money/price", "{\"price\":{\"v\":1}}").statusCode(),
                "the object form the mapper cannot read must be rejected");
        assertEquals(1, resource.invocations.get(), "the rejected body must not reach the resource");
    }

    // --- Profile fixtures ---

    /**
     * Builds the {@code money} profile: a mapper that reads {@link Money} from a JSON string, and one
     * {@code INPUT} schema-type override declaring the matching {@code {"type":"string"}} shape.
     *
     * @return the {@code money} profile
     */
    private static JsonProfileCodec moneyProfile() {
        SimpleModule module = new SimpleModule("money-test");
        module.addDeserializer(Money.class, new MoneyDeserializer());
        ObjectMapper mapper = JsonMapper.builder()
                // Vert.x JSON support: the registry probes a contributed mapper with JsonObject.
                .addModule(VertxJsonSupport.module())
                .addModule(module)
                .build();
        return Jackson2JsonProfiles.of(
                JsonProfileId.of(MONEY_PROFILE_ID),
                mapper,
                List.of(JsonSchemaTypeOverride.input(Money.class, JsonSchemaFragment.parse("{\"type\":\"string\"}"))));
    }

    // --- Body and resource fixtures ---

    /** The narrowed body: the profile's overridden type plus the property's own tighter metadata. */
    public static class NarrowedPayment {

        /** A strict decimal further bounded to the range 0 to 100. */
        @Schema(minimum = "0", maximum = "100")
        public BigDecimal amount;
    }

    /** The redirected body: a {@code BigDecimal} declared to render as a {@code String}. */
    public static class RedirectPayment {

        /** A decimal whose schema is redirected to the {@code String} shape. */
        @Schema(implementation = String.class)
        public BigDecimal amount;
    }

    /** The custom-profile body: one {@link Money} property. */
    public static class MoneyBody {

        /** The money property, whose wire shape the {@code money} profile's override declares. */
        public Money price;
    }

    /**
     * An application value type carrying no Jackson or Swagger annotation that would itself imply a
     * string shape — the {@code money} profile's mapper and its override are the only reasons it is a
     * string on the wire. Its one declared property is what the unprofiled generator renders instead.
     */
    public static class Money {

        /** The parsed amount. */
        public BigDecimal v;
    }

    /** Reads {@link Money} from a JSON string and refuses every other token shape. */
    private static final class MoneyDeserializer extends JsonDeserializer<Money> {

        @Override
        public Money deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (parser.currentToken() != JsonToken.VALUE_STRING) {
                throw MismatchedInputException.from(parser, Money.class, "a money value must be a JSON string");
            }
            String text = parser.getText();
            Money money = new Money();
            try {
                money.v = new BigDecimal(text);
            } catch (NumberFormatException notADecimal) {
                // Value-free: the rejected literal is request data and must not reach a diagnostic.
                throw MismatchedInputException.from(parser, Money.class, "a money value must be a decimal literal");
            }
            return money;
        }
    }

    /** Strict-profiled resource whose decimal property carries its own narrower metadata. */
    @Path("/narrowed")
    @JsonProfile("vertique-strict")
    public static class NarrowedResource {

        /** Counts terminal invocations, so "rejected before invocation" is observable. */
        public final AtomicInteger invocations = new AtomicInteger();

        /**
         * Echoes the bound amount.
         *
         * @param payment the request body bean
         * @return the echoed amount
         */
        @POST
        @Path("/payment")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "narrowedStrictPaymentEcho")
        public String echo(NarrowedPayment payment) {
            invocations.incrementAndGet();
            return "amount=" + payment.amount;
        }
    }

    /** Strict-profiled resource whose decimal property carries the redirect. */
    @Path("/strict-redirect")
    @JsonProfile("vertique-strict")
    public static class StrictRedirectResource {

        /** Counts terminal invocations. */
        public final AtomicInteger invocations = new AtomicInteger();

        /**
         * Echoes the bound amount.
         *
         * @param payment the request body bean
         * @return the echoed amount
         */
        @POST
        @Path("/payment")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "strictRedirectPaymentEcho")
        public String echo(RedirectPayment payment) {
            invocations.incrementAndGet();
            return "amount=" + payment.amount;
        }
    }

    /** Unannotated resource — the {@code vertique} floor — carrying the same redirect. */
    @Path("/vertique-redirect")
    public static class VertiqueRedirectResource {

        /** Counts terminal invocations. */
        public final AtomicInteger invocations = new AtomicInteger();

        /**
         * Echoes the bound amount.
         *
         * @param payment the request body bean
         * @return the echoed amount
         */
        @POST
        @Path("/payment")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "vertiqueRedirectPaymentEcho")
        public String echo(RedirectPayment payment) {
            invocations.incrementAndGet();
            return "amount=" + payment.amount;
        }
    }

    /** Resource selecting the contributed {@code money} profile. */
    @Path("/money")
    @JsonProfile(MONEY_PROFILE_ID)
    public static class MoneyResource {

        /** Counts terminal invocations. */
        public final AtomicInteger invocations = new AtomicInteger();

        /**
         * Echoes the bound money value.
         *
         * @param body the request body bean
         * @return the echoed value
         */
        @POST
        @Path("/price")
        @Consumes(MediaType.APPLICATION_JSON)
        @Produces(MediaType.TEXT_PLAIN)
        @Operation(operationId = "moneyPriceEcho")
        public String echo(MoneyBody body) {
            invocations.incrementAndGet();
            return "price=" + (body.price == null ? "" : body.price.v);
        }
    }

    // --- Mounts and helpers ---

    /**
     * Builds the assembled graph with the given configuration and contributions.
     *
     * @param config        the application configuration
     * @param contributions the additive test contributions
     * @return the assembled component
     */
    private ValidationMountComponent component(JsonObject config, RestTestContributions contributions) {
        return MountFixtures.component(vertx, config, contributions);
    }

    /**
     * Builds the default mount, whose {@code jaxrs.validationStrategy} stays at {@code web-validation}.
     *
     * @param contributions the additive test contributions
     * @return the gated mount handle
     */
    private RestTestMount gateMount(RestTestContributions contributions) {
        return MountFixtures.mount(vertx, new JsonObject(), contributions);
    }

    /**
     * Starts a server for the given mount and resources and records it for teardown.
     *
     * @param mount     the mount handle
     * @param resources the JAX-RS resources to mount
     * @return the bound port
     */
    private int start(RestTestMount mount, Set<Object> resources) {
        HttpServer server = RestTestMounts.startServerBlocking(vertx, mount, resources, START_TIMEOUT);
        servers.add(server);
        return server.actualPort();
    }

    /**
     * POSTs {@code body} as {@code application/json} to {@code path} on the mount bound to
     * {@code port} and returns the aggregated response.
     *
     * @param port the mount's bound port
     * @param path the request path
     * @param body the raw request body
     * @return the aggregated response
     * @throws Exception when the round trip fails or times out
     */
    private HttpResponse<Buffer> post(int port, String path, String body) throws Exception {
        return client.post(port, LOOPBACK, path)
                .putHeader("Content-Type", MediaType.APPLICATION_JSON)
                .sendBuffer(Buffer.buffer(body))
                .toCompletionStage()
                .toCompletableFuture()
                .get(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }
}
