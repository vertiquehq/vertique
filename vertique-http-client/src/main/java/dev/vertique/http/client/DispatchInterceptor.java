// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.http.client;

import dev.vertique.core.extension.ObserverFailureReporter;
import dev.vertique.http.client.exception.HttpEgressDeniedException;
import dev.vertique.http.client.exception.HttpEgressDeniedException.Reason;
import dev.vertique.http.client.exception.HttpExchangeCancelledException;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.ext.web.client.impl.ClientPhase;
import io.vertx.ext.web.client.impl.HttpContext;
import java.util.ArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INTERNAL, framework use only. The last interceptor of a governed web client: it binds a call to its
 * {@link HttpDispatchPolicy} and, when the client does not propagate traces, removes the trace
 * propagation headers from every request before it is written.
 *
 * <p>In the request-creation phase it admits the one request of a call and refuses a second request, a
 * redirect hop, and any request whose method or exact URI differs from the policy's, or that names a
 * connect address, a proxy or a virtual host of its own. This runs after the preparation interceptors
 * and the egress rules and before the send phase, so a refused request never reaches the credential
 * source. In the send phase, which only runs once the credentials were applied and a connection was
 * acquired, it checks on the owning context that the call is still live, claims the policy once and
 * submits the request inside the policy's scope. Per-exchange state lives in the {@link HttpContext},
 * never on this instance.
 */
final class DispatchInterceptor implements Handler<HttpContext<?>> {

    private static final Logger LOG = LoggerFactory.getLogger(DispatchInterceptor.class);

    private static final ObserverFailureReporter REPORTER = new ObserverFailureReporter(LOG, "HTTP dispatch scope");

    private final AttemptScope scope;
    private final boolean propagateTrace;
    private final boolean defaultSecure;
    private final String defaultHost;
    private final int defaultPort;

    /**
     * Creates the interceptor.
     *
     * @param scope the scope of the attempt, which holds the call's binding, if any
     * @param propagateTrace whether trace propagation headers may be written
     * @param defaultSecure whether a request that does not choose a scheme uses TLS
     * @param defaultHost the host of a request that does not name one, or null
     * @param defaultPort the port of a request that does not name one
     */
    DispatchInterceptor(
            AttemptScope scope, boolean propagateTrace, boolean defaultSecure, String defaultHost, int defaultPort) {
        this.scope = scope;
        this.propagateTrace = propagateTrace;
        this.defaultSecure = defaultSecure;
        this.defaultHost = defaultHost;
        this.defaultPort = defaultPort;
    }

    @Override
    public void handle(HttpContext<?> ctx) {
        ClientPhase phase = ctx.phase();
        if (phase == ClientPhase.CREATE_REQUEST && ctx.requestOptions() != null) {
            DispatchBinding binding = scope.dispatch();
            if (binding != null) {
                Reason refusal = admit(ctx, binding);
                if (refusal != null) {
                    ctx.fail(new HttpEgressDeniedException(refusal));
                    return;
                }
                // Acquire on the caller's loop too. A connection created on a foreign loop can
                // defer the write to that loop until after the submission scope has closed.
                if (Vertx.currentContext() != binding.owner()) {
                    onOwner(binding, ctx::next);
                    return;
                }
            }
        } else if (phase == ClientPhase.SEND_REQUEST && ctx.clientRequest() != null) {
            send(ctx);
            return;
        }
        ctx.next();
    }

    /** Admits the request of a hop, or returns the reason it is refused. */
    private Reason admit(HttpContext<?> ctx, DispatchBinding binding) {
        if (!binding.admit()) {
            return Reason.HOST;
        }
        RequestOptions options = ctx.requestOptions();
        if (options.getServer() != null) {
            return Reason.CONNECT_ADDRESS;
        }
        if (options.getProxyOptions() != null) {
            return Reason.PROXY;
        }
        if (ctx.request().virtualHost() != null
                || options.getHeaders() != null && options.getHeaders().contains("Host")
                || ctx.request().headers().contains("Host")) {
            return Reason.VIRTUAL_HOST;
        }
        return binding.matches(options, originOf(options)) ? null : Reason.HOST;
    }

    private String originOf(RequestOptions options) {
        String host = options.getHost() != null ? options.getHost() : defaultHost;
        if (host == null) {
            return "";
        }
        boolean secure = options.isSsl() != null ? options.isSsl() : defaultSecure;
        int port = options.getPort() != null ? options.getPort() : defaultPort;
        return DispatchBinding.origin(secure, host, port);
    }

    private void send(HttpContext<?> ctx) {
        if (!propagateTrace) {
            stripTrace(ctx.clientRequest().headers());
        }
        DispatchBinding binding = scope.dispatch();
        if (binding == null) {
            ctx.next();
            return;
        }
        // Vert.x only records a next() made inside an interceptor and runs the rest of the chain, the write
        // included, after the interceptor returned. Continuing from a task of the owning context runs the
        // write inside the scope below, and the checks, the claim and the write share that one task.
        onOwner(binding, () -> submit(ctx, binding));
    }

    private static void onOwner(DispatchBinding binding, Runnable action) {
        var current = Vertx.currentContext();
        if (current != null && current != binding.owner()) {
            // Let this handler unwind before another event loop can resume the interceptor chain.
            current.runOnContext(ignored -> binding.owner().runOnContext(next -> action.run()));
        } else {
            binding.owner().runOnContext(ignored -> action.run());
        }
    }

    /** Runs on the context that owns the exchange: the last checks, the claim and the submission. */
    private void submit(HttpContext<?> ctx, DispatchBinding binding) {
        HttpClientRequest request = ctx.clientRequest();
        if (ctx.future().isComplete()) {
            request.reset(0, new IllegalStateException(AttemptScope.ENDED_MESSAGE));
            return;
        }
        Throwable interruption = scope.interruption(ExchangeTracker.exchangeOf(ctx));
        if (interruption != null) {
            refuse(ctx, request, interruption);
            return;
        }
        if (!claimed(binding.policy())) {
            HttpExchangeCancelledException refused = new HttpExchangeCancelledException();
            refuse(ctx, request, refused);
            return;
        }
        AutoCloseable restore = open(binding.policy());
        try {
            ctx.next();
        } catch (RuntimeException failure) {
            if (!ctx.future().isComplete()) {
                ctx.fail(failure);
            }
        } finally {
            close(restore);
        }
    }

    /** Whether the policy authorized the write; a policy that throws did not. */
    private static boolean claimed(HttpDispatchPolicy policy) {
        try {
            return policy.claim();
        } catch (Exception | LinkageError | AssertionError | StackOverflowError failure) {
            LOG.debug(
                    "The dispatch policy failed to claim: {}",
                    failure.getClass().getName());
            return false;
        }
    }

    /** Opens the policy's scope; a failure is a diagnostic only and the submission goes on without a scope. */
    private static AutoCloseable open(HttpDispatchPolicy policy) {
        try {
            return policy.openScope();
        } catch (Exception | LinkageError | AssertionError | StackOverflowError failure) {
            REPORTER.report(policy.getClass(), "openScope", failure);
            return null;
        }
    }

    private static void close(AutoCloseable restore) {
        if (restore == null) {
            return;
        }
        try {
            restore.close();
        } catch (Exception | LinkageError | AssertionError | StackOverflowError failure) {
            REPORTER.report(restore.getClass(), "close", failure);
        }
    }

    private static void stripTrace(MultiMap headers) {
        for (String name : new ArrayList<>(headers.names())) {
            if (HeaderRules.isTracePropagation(name)) {
                headers.remove(name);
            }
        }
    }

    /** Fails the exchange once and writes nothing: the reset releases the connection before the context fails. */
    private static void refuse(HttpContext<?> ctx, HttpClientRequest request, Throwable cause) {
        request.reset(0, cause);
        if (!ctx.future().isComplete()) {
            ctx.fail(cause);
        }
    }
}
