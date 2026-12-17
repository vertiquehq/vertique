// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.query;

/**
 * The order of an execution listing. Every order breaks ties by execution ID in the same direction, and places
 * executions without the selected timestamp last.
 */
public enum JobExecutionSort {
    /** Newest created first. */
    CREATED_AT_DESC,
    /** Oldest created first. */
    CREATED_AT_ASC,
    /** Most recently completed first; executions that have not completed come last. */
    COMPLETED_AT_DESC,
    /** Earliest completed first; executions that have not completed come last. */
    COMPLETED_AT_ASC,
    /** Latest scheduled first; executions without a scheduled time come last. */
    SCHEDULED_AT_DESC,
    /** Earliest scheduled first; executions without a scheduled time come last. */
    SCHEDULED_AT_ASC
}
