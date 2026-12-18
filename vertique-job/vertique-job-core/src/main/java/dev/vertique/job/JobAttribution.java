// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SystemIdentities;
import dev.vertique.security.authz.PrincipalKey;
import jakarta.annotation.Nullable;
import java.util.Objects;

/**
 * A committed job action and the identity that requested it. Never used for dispatch or authorization.
 *
 * @param kind how the execution was initiated or changed
 * @param actor the scheduler for automatic ticks or the authenticated caller when available
 * @param subject the represented principal on a delegated call, otherwise absent
 */
public record JobAttribution(
        Kind kind, @Nullable PrincipalKey actor, @Nullable PrincipalKey subject) {
    // Only the stable key is stored. The dispatch identity and its reason are resolved independently.
    private static final PrincipalKey SCHEDULER =
            key(SystemIdentities.scheduledJob("cron").actor());

    /** Initiation and administration actions recorded on an execution. */
    public enum Kind {
        /** A scheduled or catch-up cron tick. */
        SCHEDULED,
        /** A manual cron trigger. */
        MANUAL,
        /** A delayed enqueue. */
        ENQUEUE,
        /** An operator-requested retry. */
        RETRY,
        /** An operator-requested cancellation. */
        CANCEL
    }

    /** Rejects an orphaned subject or a scheduled tick attributed to anyone except the scheduler. */
    public JobAttribution {
        Objects.requireNonNull(kind, "kind");
        if ((actor == null && subject != null)
                || (kind == Kind.SCHEDULED && (!SCHEDULER.equals(actor) || subject != null))) {
            throw new IllegalArgumentException("Invalid job attribution");
        }
    }

    /**
     * Captures only stable principal keys before any asynchronous work.
     *
     * @param kind action being attempted
     * @param holder live context holder, absent in a standalone scheduler
     * @return the action and available identity
     */
    public static JobAttribution capture(Kind kind, @Nullable ContextHolder holder) {
        if (kind == Kind.SCHEDULED) return new JobAttribution(kind, SCHEDULER, null);
        if (holder == null) return new JobAttribution(kind, null, null);
        return holder.current(SecurityContext.class)
                .map(SecurityContext::identity)
                .filter(identity -> identity.actor().type() != PrincipalType.ANONYMOUS)
                .map(identity -> new JobAttribution(
                        kind,
                        key(identity.actor()),
                        identity.subject().map(JobAttribution::key).orElse(null)))
                .orElseGet(() -> new JobAttribution(kind, null, null));
    }

    private static PrincipalKey key(PrincipalRef principal) {
        return new PrincipalKey(principal.type(), principal.id());
    }

    @Override
    public String toString() {
        return "JobAttribution[kind=" + kind + "]";
    }
}
