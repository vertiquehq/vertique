// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.dagger;

import dev.vertique.job.cron.CronJobRegistrar;
import dev.vertique.job.cron.CronScheduler;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;

/**
 * INTERNAL framework seam — not an application contract and outside the maturity promise.
 *
 * Vert.x verticle that owns cron startup and shutdown.
 *
 * <p>On {@link #start(Promise)}, runs {@link CronJobRegistrar#scan()} to validate and load all
 * job definitions, then calls {@link CronScheduler#start()} to arm timers. On
 * {@link #stop(Promise)}, calls {@link CronScheduler#stop()} to cancel timers, unless
 * {@link CronShutdownStep} already did so during planned application shutdown. One verticle instance
 * stops the scheduler at most once and replays that outcome to later callers.
 *
 * <p>Contributed as a {@link dev.vertique.deploy.VerticleDeployment} in
 * {@link dev.vertique.core.lifecycle.LifecyclePhase#SERVICES} (priority 100) by both
 * {@link CronModule} and {@link CronPersistenceModule}, so including either Dagger module is
 * sufficient to wire cron into the application lifecycle — no manual {@code scan()}/{@code start()}
 * calls are required.
 *
 * <p>Package-private: instantiated only by the Dagger providers in this package.
 */
@Slf4j
final class CronLifecycleVerticle extends AbstractVerticle {

    /**
     * Stable {@link dev.vertique.deploy.VerticleDeployment} name for this verticle.
     *
     * <p>Named after the cron-scheduling subsystem (the verticle's purpose) rather than the class
     * (which is an implementation detail). Operators see this name in deployment logs and
     * supervision tooling, so it should describe what the verticle does — running the cron
     * scheduler — not the lifecycle plumbing class that wraps it.
     */
    static final String DEPLOYMENT_NAME = "cron-scheduler";

    private final CronJobRegistrar registrar;
    private final CronScheduler scheduler;
    private final CronShutdownStep shutdownStep;

    /** Claimed by whichever of undeploy and {@link CronShutdownStep} stops the scheduler first. */
    private final AtomicBoolean stopClaimed = new AtomicBoolean();

    /** Outcome of this instance's one scheduler stop. */
    private final Promise<Void> stopped = Promise.promise();

    /** The deployment context the scheduler was started on; published to other threads by {@code shutdownStep}. */
    private Context owner;

    CronLifecycleVerticle(CronJobRegistrar registrar, CronScheduler scheduler) {
        this(registrar, scheduler, new CronShutdownStep());
    }

    CronLifecycleVerticle(CronJobRegistrar registrar, CronScheduler scheduler, CronShutdownStep shutdownStep) {
        this.registrar = registrar;
        this.scheduler = scheduler;
        this.shutdownStep = shutdownStep;
    }

    @Override
    public void start(Promise<Void> startPromise) {
        owner = Vertx.currentContext();
        try {
            registrar.scan();
        } catch (Exception t) {
            // Catch Exception (not Throwable) — Errors like OutOfMemoryError put the JVM in an
            // undefined state and should propagate, not be reported as a failed deployment.
            startPromise.fail(t);
            return;
        }
        // Vert.x does not call stop() on a failed start, so any state scan() left in the singleton
        // CronScheduler (registered jobs, partially armed timers) would persist across the failed
        // deployment. Roll back best-effort, but always propagate the original cause.
        Future<Void> startFuture;
        try {
            startFuture = scheduler.start();
        } catch (Exception startCause) {
            // A synchronous throw from scheduler.start() (e.g. vertx.setTimer rejecting on a
            // closed Vert.x) bypasses .onFailure entirely — apply the same rollback path here
            // before failing the deploy promise.
            rollbackAndFail(startPromise, startCause);
            return;
        }
        startFuture
                .onSuccess(v -> {
                    shutdownStep.started(this);
                    startPromise.complete();
                })
                .onFailure(startCause -> rollbackAndFail(startPromise, startCause));
    }

    private void rollbackAndFail(Promise<Void> startPromise, Throwable startCause) {
        scheduler.stop().onComplete(stopAr -> {
            if (stopAr.failed()) {
                log.warn(
                        "Best-effort scheduler.stop() during failed start also failed — "
                                + "scheduler may be in an inconsistent state",
                        stopAr.cause());
            }
            startPromise.fail(startCause);
        });
    }

    @Override
    public void stop(Promise<Void> stopPromise) {
        stopOnce().onSuccess(v -> stopPromise.complete()).onFailure(stopPromise::fail);
    }

    /**
     * Stops the scheduler ahead of this verticle's undeploy, on the context it was started on. If undeploy gets
     * there first, the returned future is that stop's outcome.
     *
     * @return the outcome of this instance's one scheduler stop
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
                outcome = scheduler.stop();
            } catch (Exception e) {
                outcome = Future.failedFuture(e);
            }
            // Deregistered only once the stop has settled, so a shutdown step arriving meanwhile still waits for it.
            outcome.onComplete(ar -> shutdownStep.stopped(this)).onComplete(stopped);
        }
        return stopped.future();
    }
}
