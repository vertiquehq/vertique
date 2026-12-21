// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.http.client;

import io.vertx.core.Context;
import io.vertx.core.http.RequestOptions;
import jakarta.annotation.Nullable;
import java.net.URI;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The values of a call's {@link HttpDispatchPolicy}, read once when the call starts, and the call's
 * single request slot. It belongs to one call and outlives its attempts.
 */
final class DispatchBinding {

    /** Failure message of a dispatch policy that cannot bind a call. */
    static final String INVALID_POLICY = "The dispatch policy must name a method and an absolute http or https URI";

    private final HttpDispatchPolicy policy;
    private final Context owner;
    private final String method;
    private final String origin;
    private final String target;
    private final AtomicBoolean admitted = new AtomicBoolean();
    private volatile AtomicReference<Throwable> cancellation = new AtomicReference<>();

    private DispatchBinding(HttpDispatchPolicy policy, Context owner, String method, String origin, String target) {
        this.owner = owner;
        this.policy = policy;
        this.method = method;
        this.origin = origin;
        this.target = target;
    }

    /**
     * Reads the policy's expectations once.
     *
     * @param policy the policy of the call
     * @param owner the context on which the call started
     * @return the binding
     * @throws IllegalArgumentException when the policy cannot be read or names no usable method and URI
     */
    static DispatchBinding pin(HttpDispatchPolicy policy, Context owner) {
        String method;
        URI uri;
        try {
            method = policy.expectedMethod();
            uri = policy.expectedUri();
        } catch (Exception | LinkageError | AssertionError | StackOverflowError failure) {
            throw new IllegalArgumentException(INVALID_POLICY);
        }
        if (method == null || method.isBlank() || uri == null || !uri.isAbsolute()) {
            throw new IllegalArgumentException(INVALID_POLICY);
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        boolean secure = scheme.equals("https");
        if (!secure && !scheme.equals("http")
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(INVALID_POLICY);
        }
        int port = uri.getPort() >= 0 ? uri.getPort() : secure ? 443 : 80;
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String raw = uri.getRawQuery() == null ? path : path + '?' + uri.getRawQuery();
        return new DispatchBinding(policy, owner, method, origin(secure, uri.getHost(), port), raw);
    }

    /** Preserve trailing dots even though egress and credential matching may ignore them. */
    static String origin(boolean secure, String host, int port) {
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.indexOf(':') >= 0 && !lower.startsWith("[")) {
            lower = "[" + lower + "]";
        }
        return (secure ? "https" : "http") + "://" + lower + ":" + port;
    }

    Context owner() {
        return owner;
    }

    HttpDispatchPolicy policy() {
        return policy;
    }

    /** Lets the call's cancellation reason reach the binding. */
    void cancelledBy(AtomicReference<Throwable> reason) {
        this.cancellation = reason;
    }

    /** The reason the call was cancelled with, or {@code null} while it is not. */
    @Nullable
    Throwable cancellation() {
        return cancellation.get();
    }

    /** Takes the call's one request slot; {@code false} when a request already took it. */
    boolean admit() {
        return admitted.compareAndSet(false, true);
    }

    /**
     * Whether the request the options describe is the one the policy named.
     *
     * @param options the options the request is created with
     * @param origin the comparable origin of the request, as {@link #origin} builds it
     */
    boolean matches(RequestOptions options, String origin) {
        String uri = options.getURI();
        return options.getMethod() != null
                && method.equals(options.getMethod().name())
                && this.origin.equals(origin)
                && target.equals(uri == null || uri.isEmpty() ? "/" : uri);
    }
}
