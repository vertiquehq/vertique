// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.scope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.security.SecurityContexts;
import dev.vertique.security.SecurityIdentity;
import java.util.Collections;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Verifies exact, immutable scope membership and validation at the public boundary. */
class ScopeGrantsTest {

    @Test
    @DisplayName("Finite grants snapshot the original keys and preserve case")
    void snapshotMembership() {
        var source = new HashSet<>(Set.of("acme"));
        var grants = assertInstanceOf(ScopeGrants.Only.class, ScopeGrants.of(source));
        var direct = new ScopeGrants.Only(source);

        source.add("beta");

        assertEquals(Set.of("acme"), grants.scopeKeys());
        assertEquals(grants, direct);
        assertTrue(grants.permits("acme"));
        assertFalse(grants.permits("ACME"));
        assertFalse(grants.permits("beta"));
        assertThrows(
                UnsupportedOperationException.class, () -> grants.scopeKeys().add("beta"));
        assertFalse(ScopeGrants.of(Set.of("*")).permits("acme"));
    }

    @Test
    @DisplayName("An empty set grants no scopes, including default")
    void emptyMembership() {
        var empty = ScopeGrants.of(Set.of());

        assertEquals(new ScopeGrants.Only(Set.of()), empty);
        assertEquals(empty, ScopeGrants.none());
        assertFalse(empty.permits("default"));
        assertFalse(ScopeGrants.none().permits("default"));
    }

    @Test
    @DisplayName("All permits a previously unseen valid scope")
    void allScopes() {
        var grants = ScopeGrants.all();

        assertInstanceOf(ScopeGrants.All.class, grants);
        assertTrue(grants.permits("unseen"));
    }

    @Test
    @DisplayName("Construction and all membership checks reject invalid keys without echoing them")
    void rejectInvalidKeys() {
        for (String key : new String[] {" private-key", null}) {
            Set<String> keys = Collections.singleton(key);
            assertRejected(() -> ScopeGrants.of(keys));
            assertRejected(() -> new ScopeGrants.Only(keys));
            assertRejected(() -> ScopeGrants.all().permits(key));
            assertRejected(() -> ScopeGrants.none().permits(key));
            assertRejected(() -> ScopeGrants.of(Set.of("acme")).permits(key));
        }
    }

    @Test
    @DisplayName("A request requires both components and preserves an absent selection")
    void requestRequiresComponents() {
        var security = SecurityContexts.unauthenticated(SecurityIdentity.anonymous());

        assertThrows(NullPointerException.class, () -> new ScopeGrantsRequest(null, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new ScopeGrantsRequest(security, null));
        assertTrue(new ScopeGrantsRequest(security, Optional.empty())
                .selectedScope()
                .isEmpty());
    }

    private static void assertRejected(Executable operation) {
        var failure = assertThrows(IllegalArgumentException.class, operation);
        assertFalse(failure.toString().contains("private-key"));
    }
}
