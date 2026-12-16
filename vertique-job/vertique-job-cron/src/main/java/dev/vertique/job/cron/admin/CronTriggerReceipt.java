// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.admin;

import java.util.UUID;

/**
 * Acknowledgement of one durably admitted manual run.
 *
 * @param jobId       the exact job id
 * @param scopeKey    the scope the execution runs in; always {@code default}
 * @param executionId id of the admitted execution; the execution row may since have been purged
 */
public record CronTriggerReceipt(String jobId, String scopeKey, UUID executionId) {}
