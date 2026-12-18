// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.PrincipalKey;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class JobAttributionTest {

    @Test
    void captureKeepsOnlyTheActorAndRepresentedSubjectKeys() {
        var actor = new PrincipalRef(PrincipalType.SERVICE, "gateway", Map.of("private", "secret"));
        var subject = new PrincipalRef(PrincipalType.USER, "buyer", Map.of("email", "private@example.org"));
        var identity = new SecurityIdentity(actor, Optional.of(subject), Optional.empty(), Optional.empty());

        var attribution = JobAttribution.capture(JobAttribution.Kind.ENQUEUE, holder(identity));

        assertEquals(
                new JobAttribution(
                        JobAttribution.Kind.ENQUEUE,
                        new PrincipalKey(PrincipalType.SERVICE, "gateway"),
                        new PrincipalKey(PrincipalType.USER, "buyer")),
                attribution);
    }

    @Test
    void absentOrAnonymousCallerLeavesOnlyTheInitiationKind() {
        var expected = new JobAttribution(JobAttribution.Kind.ENQUEUE, null, null);

        assertEquals(expected, JobAttribution.capture(JobAttribution.Kind.ENQUEUE, null));
        assertEquals(expected, JobAttribution.capture(JobAttribution.Kind.ENQUEUE, mock(ContextHolder.class)));
        assertEquals(
                expected, JobAttribution.capture(JobAttribution.Kind.ENQUEUE, holder(SecurityIdentity.anonymous())));
    }

    @Test
    void scheduledTicksDoNotInheritAnAmbientUser() {
        var user = SecurityIdentity.user(new PrincipalRef(PrincipalType.USER, "viewer", Map.of()));

        var expected = new JobAttribution(
                JobAttribution.Kind.SCHEDULED, new PrincipalKey(PrincipalType.SYSTEM, "system:scheduledJob"), null);
        assertEquals(expected, JobAttribution.capture(JobAttribution.Kind.SCHEDULED, null));
        assertEquals(expected, JobAttribution.capture(JobAttribution.Kind.SCHEDULED, holder(user)));
    }

    @Test
    void rejectsOrphanedSubjectsAndInvalidScheduledIdentities() {
        var principal = new PrincipalKey(PrincipalType.USER, "viewer");
        assertThrows(
                IllegalArgumentException.class, () -> new JobAttribution(JobAttribution.Kind.CANCEL, null, principal));
        assertThrows(
                IllegalArgumentException.class,
                () -> new JobAttribution(JobAttribution.Kind.SCHEDULED, principal, null));
        var unrelated = new PrincipalKey(PrincipalType.SYSTEM, "system:other");
        var scheduler = new PrincipalKey(PrincipalType.SYSTEM, "system:scheduledJob");
        assertThrows(
                IllegalArgumentException.class,
                () -> new JobAttribution(JobAttribution.Kind.SCHEDULED, unrelated, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new JobAttribution(JobAttribution.Kind.SCHEDULED, scheduler, principal));
    }

    private static ContextHolder holder(SecurityIdentity identity) {
        var holder = mock(ContextHolder.class);
        var caller = mock(SecurityContext.class);
        when(caller.identity()).thenReturn(identity);
        when(holder.current(SecurityContext.class)).thenReturn(Optional.of(caller));
        return holder;
    }
}
