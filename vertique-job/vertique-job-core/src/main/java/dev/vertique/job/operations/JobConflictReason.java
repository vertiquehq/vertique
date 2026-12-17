// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.operations;

/** Why an operator command on a job execution was refused. */
public enum JobConflictReason {
    /** The execution's type, state or attempt number does not match what the command requires. */
    ATTEMPT_CONFLICT,
    /** The configured retry targets or the execution's stored propagation metadata do not permit a retry. */
    RETRY_UNAVAILABLE,
    /** Another unfinished execution holds the idempotency key that the retry would need. */
    KEY_IN_USE
}
