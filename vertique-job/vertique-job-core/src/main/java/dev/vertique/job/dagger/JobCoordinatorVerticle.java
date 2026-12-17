// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.dagger;

import dev.vertique.core.lifecycle.LifecyclePhase;
import dev.vertique.deploy.VerticleDeployment;
import dev.vertique.job.JobCoordinator;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * <p>Vert.x verticle that owns the {@link JobCoordinator} lifecycle: {@link #start(Promise)} calls
 * {@link JobCoordinator#start()} and {@link #stop(Promise)} calls {@link JobCoordinator#stop()}, so
 * the coordinator's timers run on this verticle's context. During planned application shutdown
 * {@link JobCoordinatorShutdownStep} stops the coordinator first. One verticle instance stops the
 * coordinator at most once and replays that outcome to later callers.
 *
 * <p>Contributed by {@link JobCoordinatorModule} in the {@code SERVICES} phase at
 * {@link #DEPLOYMENT_PRIORITY}, below the delayed-job pollers and the cron
 * scheduler. Deployment runs in ascending priority and undeployment in descending priority, so the
 * claimers deploy only after the initial heartbeat write has settled. On planned shutdown a delayed
 * poll can race the coordinator's stop. Coordinated claims must lock the marker through commit and
 * return an empty batch if cleanup already removed it.
 *
 * <p>Package-private: instantiated only by the Dagger provider in this package.
 */
final class JobCoordinatorVerticle extends AbstractVerticle {

    /** Deployment name of the coordinator verticle, shown in deployment logs. */
    static final String DEPLOYMENT_NAME = "job-coordinator";

    /**
     * {@code SERVICES} priority of the coordinator deployment: below the priority 100 at which the
     * delayed-job pollers and the cron scheduler deploy, so the coordinator deploys before them and
     * undeploys after them.
     */
    static final int DEPLOYMENT_PRIORITY = 50;

    private final JobCoordinator coordinator;
    private final JobCoordinatorShutdownStep shutdownStep;

    /** Claimed by whichever of undeploy and {@link JobCoordinatorShutdownStep} stops the coordinator first. */
    private final AtomicBoolean stopClaimed = new AtomicBoolean();

    /** Outcome of this instance's one coordinator stop. */
    private final Promise<Void> stopped = Promise.promise();

    /** The deployment context the coordinator was started on; published to other threads by {@code shutdownStep}. */
    private Context owner;

    JobCoordinatorVerticle(JobCoordinator coordinator, JobCoordinatorShutdownStep shutdownStep) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator must not be null");
        this.shutdownStep = Objects.requireNonNull(shutdownStep, "shutdownStep must not be null");
    }

    /**
     * Builds the coordinator deployment: {@code SERVICES} phase at {@link #DEPLOYMENT_PRIORITY}.
     *
     * @param coordinator  the coordinator to start and stop
     * @param shutdownStep tracks the started verticle for planned shutdown
     * @return the deployment descriptor
     */
    static VerticleDeployment deployment(JobCoordinator coordinator, JobCoordinatorShutdownStep shutdownStep) {
        return VerticleDeployment.of(
                DEPLOYMENT_NAME,
                () -> new JobCoordinatorVerticle(coordinator, shutdownStep),
                LifecyclePhase.SERVICES,
                DEPLOYMENT_PRIORITY);
    }

    @Override
    public void start(Promise<Void> startPromise) {
        owner = Vertx.currentContext();
        coordinator
                .start()
                .onSuccess(v -> {
                    shutdownStep.started(this);
                    startPromise.complete();
                })
                .onFailure(startPromise::fail);
    }

    @Override
    public void stop(Promise<Void> stopPromise) {
        stopOnce().onSuccess(v -> stopPromise.complete()).onFailure(stopPromise::fail);
    }

    /**
     * Stops the coordinator ahead of this verticle's undeploy, on the context it was started on. If
     * undeploy gets there first, the returned future is that stop's outcome.
     *
     * @return the outcome of this instance's one coordinator stop
     */
    Future<Void> stopBeforeUndeploy() {
        if (!stopClaimed.get()) {
            owner.runOnContext(ignored -> stopOnce());
        }
        return stopped.future();
    }

    private Future<Void> stopOnce() {
        if (stopClaimed.compareAndSet(false, true)) {
            Future<Void> outcome;
            try {
                outcome = coordinator.stop();
            } catch (RuntimeException e) {
                outcome = Future.failedFuture(e);
            }
            // Deregistered only once the stop has settled, so a shutdown step arriving meanwhile still waits for it
            outcome.onComplete(ar -> shutdownStep.stopped(this)).onComplete(stopped);
        }
        return stopped.future();
    }
}
