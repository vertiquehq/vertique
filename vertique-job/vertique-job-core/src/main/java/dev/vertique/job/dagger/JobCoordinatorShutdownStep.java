// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.dagger;

import dev.vertique.core.lifecycle.ApplicationShutdownStep;
import dev.vertique.core.lifecycle.LifecyclePhase;
import io.vertx.core.Future;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Stops the job coordinator during planned application shutdown.
 *
 * <p>Application teardown runs every shutdown step before it undeploys generic verticles, so without
 * this step {@link JobCoordinatorVerticle} would stop the coordinator only after the database pool is
 * closed, when the claim check and the heartbeat row removal can no longer run.
 *
 * <p>Teardown runs shutdown steps in reverse lifecycle order. This step is in
 * {@link LifecyclePhase#INFRA}, so it runs after every {@code SERVICES} step, including the cron
 * scheduler's drain and the service undeploy, while this node's heartbeat must still be written, and
 * above the lowest {@code INFRA} priority, which closes the pool. Being in {@code INFRA} also makes it
 * run when startup fails part way through {@code SERVICES}, after the coordinator has deployed.
 *
 * <p>The step does not tear anything down itself: it asks the started verticle to stop the
 * coordinator on its own deployment context, and does nothing when no coordinator verticle is running
 * (never deployed or already undeployed).
 */
@Singleton
final class JobCoordinatorShutdownStep implements ApplicationShutdownStep {

    /** Teardown runs higher priorities first within a phase; the pool closes at {@code Integer.MIN_VALUE}. */
    static final int PRIORITY = 0;

    private final AtomicReference<JobCoordinatorVerticle> running = new AtomicReference<>();

    @Inject
    JobCoordinatorShutdownStep() {}

    void started(JobCoordinatorVerticle verticle) {
        running.set(verticle);
    }

    void stopped(JobCoordinatorVerticle verticle) {
        running.compareAndSet(verticle, null);
    }

    @Override
    public LifecyclePhase phase() {
        return LifecyclePhase.INFRA;
    }

    @Override
    public int priority() {
        return PRIORITY;
    }

    @Override
    public Future<Void> stop() {
        JobCoordinatorVerticle verticle = running.get();
        return verticle == null ? Future.succeededFuture() : verticle.stopBeforeUndeploy();
    }
}
