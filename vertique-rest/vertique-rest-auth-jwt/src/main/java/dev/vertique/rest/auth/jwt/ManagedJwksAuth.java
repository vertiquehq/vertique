// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.auth.jwt;

import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.ApplicationStartupStep;
import dev.vertique.core.lifecycle.LifecyclePhase;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.JWTOptions;
import io.vertx.ext.auth.User;
import io.vertx.ext.auth.authentication.Credentials;
import io.vertx.ext.auth.jwt.JWTAuth;
import java.time.Duration;

/** Binds the verifier before startup without blocking Dagger or accepting requests before the first load. */
final class ManagedJwksAuth implements JWTAuth, ValidationAttested, ApplicationStartupStep, ApplicationShutdownStep {
    private final Vertx vertx;
    private final String url;
    private final Duration interval;
    private final JwtValidationConfig validation;
    private volatile RefreshableJwtAuth active;
    private boolean started;
    private boolean closed;

    ManagedJwksAuth(Vertx vertx, String url, int refreshSeconds, JwtValidationConfig validation) {
        this.vertx = vertx;
        this.url = url;
        this.interval = Duration.ofSeconds(refreshSeconds);
        this.validation = validation;
    }

    @Override
    public LifecyclePhase phase() {
        return LifecyclePhase.INFRA;
    }

    @Override
    public synchronized Future<Void> start() {
        if (closed || started) {
            return Future.failedFuture(new IllegalStateException("JWKS provider already started or stopped"));
        }
        started = true;
        return RefreshableJwtAuth.createPublic(vertx, url, interval, validation).map(provider -> {
            synchronized (this) {
                if (closed) {
                    provider.close();
                    throw new IllegalStateException("JWKS provider stopped during startup");
                }
                active = provider;
            }
            return null;
        });
    }

    synchronized void close() {
        closed = true;
        if (active != null) {
            active.close();
        }
    }

    @Override
    public Future<Void> stop() {
        close();
        return Future.succeededFuture();
    }

    @Override
    public JwtValidationConfig appliedValidation() {
        return validation;
    }

    @Override
    public Future<User> authenticate(Credentials credentials) {
        RefreshableJwtAuth provider = active;
        return provider == null
                ? Future.failedFuture(new IllegalStateException("JWKS provider is not ready"))
                : provider.authenticate(credentials);
    }

    @Override
    public String generateToken(JsonObject claims, JWTOptions options) {
        throw new UnsupportedOperationException("Public verification keys cannot issue tokens");
    }

    @Override
    public String generateToken(JsonObject claims) {
        throw new UnsupportedOperationException("Public verification keys cannot issue tokens");
    }
}
