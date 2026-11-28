// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.Jackson2JsonProfileCodec;
import dev.vertique.json.Jackson2JsonProfiles;
import dev.vertique.rest.core.context.RestContextResolver;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Test harness that mounts real JAX-RS resources over a loopback socket for the route-level body
 * tests.
 *
 * <p>It owns a {@link Vertx} instance, a {@link WebClient} and the servers a test starts, carries a
 * {@link DefaultJsonProfileRegistry} built from the application profiles a test supplies, and
 * restores the process JSON codec on {@link #close()}. Requests block on the calling thread, so a
 * test reads the response without callbacks.
 */
final class ProfiledRouteHarness implements AutoCloseable {

    private static final String HOST = "127.0.0.1";
    private static final long AWAIT_SECONDS = 10;

    /** A response: status and raw body text. */
    record Reply(int status, String raw) {

        JsonObject json() {
            return new JsonObject(raw);
        }
    }

    private final Vertx vertx = Vertx.vertx();
    private final WebClient client = WebClient.create(vertx, new WebClientOptions().setFollowRedirects(false));
    private final List<HttpServer> servers = new ArrayList<>();
    private final DefaultJsonProfileRegistry registry;

    /**
     * Creates the harness with a registry carrying the built-in profiles and the given application
     * profiles, and a fresh process JSON codec.
     *
     * @param applicationProfiles the application profiles to register
     */
    ProfiledRouteHarness(JsonProfileCodec... applicationProfiles) {
        VertiqueJson.resetForTests();
        this.registry = new DefaultJsonProfileRegistry(Set.of(applicationProfiles));
    }

    /**
     * Returns the registry the mounts resolve route profiles from.
     *
     * @return the profile registry
     */
    DefaultJsonProfileRegistry registry() {
        return registry;
    }

    /**
     * Installs the registry's profile with the given id as the process JSON codec, sharing the
     * registry profile's mapper so that a route selecting the same profile resolves to the process
     * mapper.
     *
     * @param id the id of the registry profile to install
     */
    void installProcessProfile(JsonProfileId id) {
        VertiqueJson.install(Jackson2JsonProfiles.of(id, Jackson2JsonProfileCodec.objectMapper(registry.profile(id))));
    }

    /**
     * Mounts the resources, starts a server on the loopback address and returns its port.
     *
     * @param customizer adjusts the factory builder (error interceptors, object processor)
     * @param resources the JAX-RS resources to mount
     * @return the bound port
     */
    int deploy(Consumer<TestFactories.Builder> customizer, Object... resources) {
        TestFactories.Builder builder = TestFactories.builder()
                .jsonProfileRegistry(registry)
                .contextResolvers(Set.of(new RoutingContextResolver()));
        customizer.accept(builder);
        JaxRsRouterMount mount = builder.build().create("/*", "openapi.json", Set.of(resources));
        HttpServer server = await(mount.createRouter(vertx).compose(apiRouter -> {
            Router root = Router.router(vertx);
            root.route("/*").subRouter(apiRouter);
            return vertx.createHttpServer().requestHandler(root).listen(0, HOST);
        }));
        servers.add(server);
        return server.actualPort();
    }

    /**
     * Posts a body.
     *
     * @param port the server port
     * @param path the request path
     * @param contentType the {@code Content-Type} header value, or {@code null} to send none
     * @param body the raw body text
     * @return the response
     */
    Reply post(int port, String path, @Nullable String contentType, String body) {
        HttpRequest<Buffer> request = client.post(port, HOST, path);
        if (contentType != null) {
            request.putHeader("Content-Type", contentType);
        }
        return await(request.sendBuffer(Buffer.buffer(body))
                .map(response -> new Reply(response.statusCode(), String.valueOf(response.bodyAsString()))));
    }

    /**
     * Sends a bodiless GET.
     *
     * @param port the server port
     * @param path the request path
     * @return the response
     */
    Reply get(int port, String path) {
        return await(client.get(port, HOST, path)
                .send()
                .map(response -> new Reply(response.statusCode(), String.valueOf(response.bodyAsString()))));
    }

    @Override
    public void close() {
        try {
            client.close();
            await(Future.join(servers.stream().map(HttpServer::close).toList()));
            await(vertx.close());
        } finally {
            VertiqueJson.resetForTests();
        }
    }

    /** Resolves a {@code RoutingContext} parameter to the request's own context, as production mounts do. */
    private static final class RoutingContextResolver implements RestContextResolver {
        @Override
        public <T> Optional<T> resolve(Class<T> type, RoutingContext ctx) {
            return ctx != null && type.isInstance(ctx) ? Optional.of(type.cast(ctx)) : Optional.empty();
        }
    }

    private static <T> T await(Future<T> future) {
        try {
            return future.toCompletionStage().toCompletableFuture().get(AWAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("request did not complete: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }
}
