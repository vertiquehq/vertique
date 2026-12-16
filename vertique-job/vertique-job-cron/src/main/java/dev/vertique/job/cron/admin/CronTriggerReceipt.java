// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.admin;

import java.util.UUID;

/**
 * Acknowledgement of one durably admitted manual run.
 *
 * @param jobId            the exact job id
 * @param scopeKey         the scope the execution runs in; always {@code default}
 * @param requestId        the caller's request id
 * @param executionId      id of the admitted execution; the execution row may since have been purged
 * @param admittedRevision the control revision the admission produced
 * @param created          {@code true} for the call that admitted the run, {@code false} for a replay of it
 */
public record CronTriggerReceipt(
        String jobId, String scopeKey, UUID requestId, UUID executionId, long admittedRevision, boolean created) {}
