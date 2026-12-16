// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import io.vertx.core.Future;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads how much delayed work is due, and since when, grouped into a bounded set of queue buckets.
 *
 * <p>An entry is due when it is a {@link JobType#DELAYED} execution in {@link JobState#ENQUEUED} whose scheduled
 * time is set and not later than the sample's {@link JobQueueSample#asOf()}. It counts whatever its scope, creation
 * time or priority, and whether or not a worker can currently claim it. Every other execution is excluded.
 *
 * <p>Implementations must:
 * <ul>
 *   <li>check the names with {@link #requireQueueNames(Set)} and fail the returned future when they are invalid</li>
 *   <li>use one store timestamp for {@code asOf}, the eligibility check and the oldest instants</li>
 *   <li>match names exactly, and combine all remaining queues, including one literally named {@value #OTHER}, into
 *       the {@value #OTHER} bucket before the result leaves the store</li>
 *   <li>return exactly one bucket for each requested name and one for {@value #OTHER}, with a count of zero for a
 *       bucket that holds no due work</li>
 * </ul>
 *
 * <p>The result spans all scopes. It is meant for trusted infrastructure such as operational monitoring and must
 * not be exposed through an API that answers for a single scope or tenant.
 */
public interface JobQueueProbe {

    /** The bucket that holds every queue not requested by name; reserved, never a valid requested name. */
    String OTHER = "other";

    /** The largest number of queues that can be requested by name. */
    int MAX_NAMED_QUEUES = 16;

    /**
     * Reads the due delayed work once.
     *
     * @param namedQueues the queues to report individually; at most {@value #MAX_NAMED_QUEUES} valid names, possibly
     *                    none
     * @return a future of the sample, or a failed future when the names are invalid or the read fails
     */
    Future<JobQueueSample> sample(Set<String> namedQueues);

    /**
     * Validates queue names for individual reporting and returns an immutable snapshot of them.
     *
     * <p>A valid name matches {@code [A-Za-z0-9][A-Za-z0-9._-]{0,62}}, is not {@value #OTHER} and does not start
     * with a credential-shaped prefix ({@code eyJ}, {@code AKIA}, {@code ghp_}, {@code xoxb-}, {@code xoxp-}). Names
     * are case-sensitive.
     *
     * @param namedQueues the names to validate
     * @return an immutable copy of the names
     * @throws NullPointerException     if {@code namedQueues} or one of the names is {@code null}
     * @throws IllegalArgumentException if there are more than {@value #MAX_NAMED_QUEUES} names or a name is invalid;
     *                                  the message never contains a supplied name
     */
    static Set<String> requireQueueNames(Set<String> namedQueues) {
        Set<String> names = Set.copyOf(Objects.requireNonNull(namedQueues, "namedQueues"));
        if (names.size() > MAX_NAMED_QUEUES) {
            throw new IllegalArgumentException("at most " + MAX_NAMED_QUEUES + " queue names are allowed");
        }
        Pattern syntax = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,62}");
        List<String> credentialPrefixes = List.of("eyJ", "AKIA", "ghp_", "xoxb-", "xoxp-");
        for (String name : names) {
            if (!syntax.matcher(name).matches()) {
                throw new IllegalArgumentException("a queue name must match " + syntax.pattern());
            }
            if (OTHER.equals(name)) {
                throw new IllegalArgumentException("a queue name is reserved for the overflow bucket");
            }
            if (credentialPrefixes.stream().anyMatch(name::startsWith)) {
                throw new IllegalArgumentException("a queue name starts with a credential-shaped prefix");
            }
        }
        return names;
    }
}
