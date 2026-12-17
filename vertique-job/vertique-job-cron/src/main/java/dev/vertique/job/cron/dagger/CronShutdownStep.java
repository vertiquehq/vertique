// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.dagger;

import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.LifecyclePhase;
import io.vertx.core.Future;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Stops the cron scheduler during planned application shutdown.
 *
 * <p>Application teardown runs every shutdown step before it undeploys generic verticles, so without this step
 * {@link CronLifecycleVerticle} would stop the scheduler only after service verticles are gone and the database
 * pool is closed, when a running {@code SINGLE_INSTANCE} execution can no longer release its ownership.
 *
 * <p>Contributed by {@link CronPersistenceModule} only. The step does not tear anything down itself: it asks the
 * started verticle to stop the scheduler on its own deployment context, and does nothing when no cron verticle is
 * running (never deployed, failed to start, or already undeployed).
 */
@Singleton
final class CronShutdownStep implements ApplicationShutdownStep {

    /**
     * Teardown runs higher priorities first within a phase, so any value above the service deployment step's
     * ({@code Integer.MIN_VALUE / 2}) stops cron before services are undeployed. Matches the cron deployment.
     */
    static final int PRIORITY = 100;

    private final AtomicReference<CronLifecycleVerticle> running = new AtomicReference<>();

    @Inject
    CronShutdownStep() {}

    void started(CronLifecycleVerticle verticle) {
        running.set(verticle);
    }

    void stopped(CronLifecycleVerticle verticle) {
        running.compareAndSet(verticle, null);
    }

    @Override
    public LifecyclePhase phase() {
        return LifecyclePhase.SERVICES;
    }

    @Override
    public int priority() {
        return PRIORITY;
    }

    @Override
    public Future<Void> stop() {
        CronLifecycleVerticle verticle = running.get();
        return verticle == null ? Future.succeededFuture() : verticle.stopBeforeUndeploy();
    }
}
