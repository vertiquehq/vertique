// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dev.vertique.codegen.RegisterIntoSet;
import dev.vertique.core.eventbus.Result;
import dev.vertique.job.JobDispatchContext;
import dev.vertique.job.JobInterceptor;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;

/** Feeds dispatches and handler replies into the job event meters. */
@Singleton
@RegisterIntoSet(JobInterceptor.class)
final class JobMetricsInterceptor implements JobInterceptor {

    private final JobEventMeters meters;

    @Inject
    JobMetricsInterceptor(JobEventMeters meters) {
        this.meters = meters;
    }

    @Override
    public void onDispatch(JobDispatchContext ctx) {
        meters.dispatch(ctx);
    }

    @Override
    public void onComplete(JobDispatchContext ctx, Result<?> result, Instant startTime, Instant endTime) {
        meters.reply(ctx, result, startTime, endTime);
    }
}
