// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.cron.admin;

/**
 * An application's selection of one registered cron job for administration. Contribute one instance per job to the
 * {@code Set<ManagedCronJob>} multibinding.
 *
 * <p>Instances compare by identity on purpose: two contributions that name the same job stay two set elements, so
 * the scheduler can reject the duplicate selection at startup instead of the set silently merging them.
 */
public final class ManagedCronJob {

    private final String jobId;
    private final boolean allowTrigger;

    /**
     * Selects a job for status, pause and resume, without manual runs.
     *
     * @param jobId the exact id of the registered job
     */
    public ManagedCronJob(String jobId) {
        this(jobId, false);
    }

    /**
     * Selects a job for administration.
     *
     * @param jobId        the exact id of the registered job: 1 to 255 code points, not blank, no control characters
     * @param allowTrigger whether manual runs of the job are allowed
     * @throws IllegalArgumentException if {@code jobId} is not a valid job label
     */
    public ManagedCronJob(String jobId, boolean allowTrigger) {
        if (!isValidJobId(jobId)) {
            throw new IllegalArgumentException(
                    "jobId must be 1 to 255 code points, not blank and without control characters");
        }
        this.jobId = jobId;
        this.allowTrigger = allowTrigger;
    }

    /**
     * Tells whether a string is a valid job label for administration.
     *
     * @param jobId the candidate id, possibly {@code null}
     * @return {@code true} for 1 to 255 code points that are not all whitespace and contain no control characters
     */
    public static boolean isValidJobId(String jobId) {
        if (jobId == null || jobId.isBlank() || jobId.codePointCount(0, jobId.length()) > 255) {
            return false;
        }
        return jobId.codePoints().noneMatch(Character::isISOControl);
    }

    /**
     * Returns the selected job id.
     *
     * @return the exact job id
     */
    public String jobId() {
        return jobId;
    }

    /**
     * Tells whether manual runs of the job are allowed.
     *
     * @return {@code true} if {@link CronAdministration#trigger} may admit runs of the job
     */
    public boolean allowTrigger() {
        return allowTrigger;
    }
}
