// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.client;

import dev.vertique.rest.client.meta.ClientMethodMeta;
import io.vertx.core.Future;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * Hand-written stand-in for a generated proxy, shaped like the annotation processor's output: it
 * builds the request through the dispatcher, applies the body through {@code applyBody} and sends.
 */
public final class GeneratedEchoClient_RestClientProxy implements GeneratedEchoClient {

    private final RestClientDispatcher dispatcher;
    private final ClientMethodMeta echoMeta;

    /**
     * Creates the stand-in with the constructor shape the builder looks up.
     *
     * @param dispatcher the dispatcher built by the builder
     * @param beanParamAccessorRegistry unused
     * @param methodMetas the method metadata keyed by method
     */
    public GeneratedEchoClient_RestClientProxy(
            RestClientDispatcher dispatcher,
            BeanParamAccessorRegistry beanParamAccessorRegistry,
            Map<?, ?> methodMetas) {
        this.dispatcher = dispatcher;
        try {
            Method echo = GeneratedEchoClient.class.getMethod("echo", RestClientProfilePrecedenceTest.Rec.class);
            this.echoMeta = (ClientMethodMeta) methodMetas.get(echo);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Future<RestClientProfilePrecedenceTest.Rec> echo(RestClientProfilePrecedenceTest.Rec body) {
        RestRequestBuilder req = dispatcher.newRequest(echoMeta);
        req = dispatcher.applyBody(req, echoMeta, body);
        return dispatcher.send(req, echoMeta);
    }
}
