// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.micrometer.job;

import dev.vertique.codegen.RegisterIntoSet;
import dev.vertique.job.JobExecutionStateTransitionEvent;
import dev.vertique.job.JobExecutionStateTransitionListener;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/** Feeds persisted state transitions into the job event meters. Reads only the type, queue and new state. */
@Singleton
@RegisterIntoSet(JobExecutionStateTransitionListener.class)
final class JobMetricsTransitionListener implements JobExecutionStateTransitionListener {

    private final JobEventMeters meters;

    @Inject
    JobMetricsTransitionListener(JobEventMeters meters) {
        this.meters = meters;
    }

    @Override
    public void onStateTransition(JobExecutionStateTransitionEvent event) {
        meters.transition(event.jobType(), event.queue(), event.newState());
    }
}
