// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.context.InboundExecutionContextScope;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.DeadlineConsumer;
import dev.vertique.inboxoutbox.Permit;
import dev.vertique.workflow.config.WorkflowRecordingConfig;
import dev.vertique.workflow.ops.RelayedSignals;
import dev.vertique.workflow.ops.ReplyOutcomeObserver;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.services.reply.HandoffConsumerFactory;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlClient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The permission check of a bounded call against inputs and cleanup failures that must never produce a permit, through
 * the actual reply consumer over a real pool.
 *
 * <p>Only the pieces around the consumer are controlled: the signal operations answer the locked wait check, the claim
 * runs a real statement on the transaction it is given and then returns the permit the case needs, and the identity
 * scope is a stub that records when it was installed and released. Every failure must be one failed future of one
 * {@code IllegalStateException} with a constant message, no cause and nothing suppressed, so that neither the handle,
 * nor the claim, nor the underlying error is disclosed.
 *
 * <p>The pool holds one connection, so a connection that a failure left behind would stop the final statement.
 */
final class HandoffAuthorizationChecks {

    private static final String FAILURE = "Deadline authorization failed";
    private static final String SECRET = "secret-diagnostic-value";
    private static final Instant CUTOFF = Instant.parse("2031-01-02T03:04:05Z");
    private static final long WAIT_SECONDS = 20;

    private HandoffAuthorizationChecks() {}

    // --- Entry point ---

    /**
     * An ordinary permission is granted, and every unsafe input or failure around the permission gives one constant
     * failure and no permit: malformed and noncanonical handles, a missing claim or cutoff, a failed identity
     * installation, a failed check, a null permit and an identity release that fails after a successful transaction.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void rejectUnsafePermission(Vertx vertx, PostgresContainer db) throws Exception {
        Pool pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(1))
                .connectingTo(RelayGraph.options(db))
                .using(vertx)
                .build();
        try {
            grantsOrdinarily(vertx, pool);
            rejectsHandles(vertx, pool);
            rejectsClaims(vertx, pool);
            rejectsIdentityInstallation(vertx, pool);
            rejectsFailedChecks(vertx, pool);
            rejectsReleaseFailure(vertx, pool);
            await(
                    "the pool to hold no stranded connection",
                    pool.query("SELECT 1").execute());
        } finally {
            await("the pool to close", pool.close());
        }
    }

    // --- Control: the same path grants the permission ---

    private static void grantsOrdinarily(Vertx vertx, Pool pool) throws Exception {
        // Given: a canonical handle, a cutoff and a check that runs on the transaction and allows the send
        UUID instance = UUID.randomUUID();
        UUID wait = UUID.randomUUID();
        Fixture f = new Fixture(vertx, pool, () -> CUTOFF, null, null, HandoffAuthorizationChecks::sending);

        // When: the permission is asked for
        Future<Permit> asked = f.consumer.authorize(handle(instance, wait), f.claim);

        // Then: the permission is the send, asked under one installed and released identity, after the lock check
        assertThat(await("the control", asked)).as("control: the permit").isEqualTo(Permit.SEND);
        assertThat(f.events)
                .as("control: identity, check, release in order")
                .containsExactly("install", "check", "checked", "close");
        assertThat(f.claim.unanswered)
                .as("control: the locked wait result reached the claim")
                .isTrue();
        verify(f.signals)
                .lockUnanswered(eq(new WorkflowInstanceId(instance)), eq(wait), eq(CUTOFF), any(SqlClient.class));
    }

    // --- Handles that are malformed or not canonical ---

    private static void rejectsHandles(Vertx vertx, Pool pool) throws Exception {
        String instance = "aaaa0000-0000-4000-8000-000000000001";
        String wait = "bbbb0000-0000-4000-8000-000000000002";
        List<String> handles = new ArrayList<>();
        handles.add(null);
        handles.add("");
        handles.add(":");
        handles.add("not-a-handle");
        handles.add(instance);
        handles.add(instance + ":");
        handles.add(":" + wait);
        handles.add(instance + ":" + wait + ":" + wait);
        handles.add(instance + "/" + wait);
        handles.add(instance + ":" + wait + "0");
        handles.add("zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz:" + wait);
        // Noncanonical: each parses to a pair of ids but does not encode back to the text it came from
        handles.add(instance.toUpperCase(Locale.ROOT) + ":" + wait);
        handles.add(instance + ":" + wait.toUpperCase(Locale.ROOT));
        handles.add("0-0-0-0-0:0-0-0-0-0");
        for (String text : handles) {
            String label = "handle " + (text == null ? "null" : '"' + text + '"');
            Fixture f = new Fixture(vertx, pool, () -> CUTOFF, null, null, HandoffAuthorizationChecks::sending);

            // When: the permission is asked for with that text
            Future<Permit> asked = authorize(label, f, text, f.claim);

            // Then: it fails constantly before any identity, transaction or check
            assertConstantFailure(label, asked);
            assertUntouched(label, f);
        }
    }

    // --- A claim that is missing or has no cutoff ---

    private static void rejectsClaims(Vertx vertx, Pool pool) throws Exception {
        String valid = handle(UUID.randomUUID(), UUID.randomUUID());

        // Given: no claim at all
        Fixture none = new Fixture(vertx, pool, () -> CUTOFF, null, null, HandoffAuthorizationChecks::sending);
        assertConstantFailure("null claim", authorize("null claim", none, valid, null));
        assertUntouched("null claim", none);

        // Given: a claim without a cutoff
        Fixture open = new Fixture(vertx, pool, () -> null, null, null, HandoffAuthorizationChecks::sending);
        assertConstantFailure("null expiresAt", authorize("null expiresAt", open, valid, open.claim));
        assertUntouched("null expiresAt", open);

        // Given: a claim whose cutoff cannot be read
        Fixture unreadable = new Fixture(
                vertx,
                pool,
                () -> {
                    throw new IllegalArgumentException(SECRET);
                },
                null,
                null,
                HandoffAuthorizationChecks::sending);
        assertConstantFailure(
                "unreadable expiresAt", authorize("unreadable expiresAt", unreadable, valid, unreadable.claim));
        assertUntouched("unreadable expiresAt", unreadable);
    }

    // --- An identity that cannot be installed ---

    private static void rejectsIdentityInstallation(Vertx vertx, Pool pool) throws Exception {
        String valid = handle(UUID.randomUUID(), UUID.randomUUID());
        List<Throwable> faults = List.of(new IllegalStateException(SECRET), new AssertionError(SECRET));
        for (Throwable fault : faults) {
            String label = "install " + fault.getClass().getSimpleName();
            // Given: an identity installation that fails with a secret-bearing error
            Fixture f = new Fixture(vertx, pool, () -> CUTOFF, fault, null, HandoffAuthorizationChecks::sending);

            // When: the permission is asked for
            Future<Permit> asked = authorize(label, f, valid, f.claim);

            // Then: it fails constantly, and nothing ran under a missing identity
            assertConstantFailure(label, asked);
            assertThat(f.events).as(label + ": only the failed installation").containsExactly("install");
            verifyNoInteractions(f.signals);
        }
    }

    // --- A check that fails or yields no permit ---

    private static void rejectsFailedChecks(Vertx vertx, Pool pool) throws Exception {
        String valid = handle(UUID.randomUUID(), UUID.randomUUID());
        // Each case reaches the claim; none may release anything
        record Faulty(String label, Function<SqlClient, Future<Permit>> check, boolean checked) {}
        List<Faulty> cases = List.of(
                new Faulty("null permit", HandoffAuthorizationChecks::nullPermit, true),
                new Faulty(
                        "thrown check",
                        tx -> {
                            throw new IllegalStateException(SECRET);
                        },
                        false),
                new Faulty("failed check", tx -> Future.failedFuture(new IllegalStateException(SECRET)), false));
        for (Faulty faulty : cases) {
            // Given: a claim whose check gives the faulty answer after the lock check succeeded
            Fixture f = new Fixture(vertx, pool, () -> CUTOFF, null, null, faulty.check());

            // When: the permission is asked for
            Future<Permit> asked = authorize(faulty.label(), f, valid, f.claim);

            // Then: it fails constantly, the claim was asked once, and the identity was released
            assertConstantFailure(faulty.label(), asked);
            assertThat(f.events)
                    .as(faulty.label() + ": the claim was reached and the identity released")
                    .startsWith("install", "check")
                    .endsWith("close");
            assertThat(f.events.contains("checked"))
                    .as(faulty.label() + ": the claim's statement completed")
                    .isEqualTo(faulty.checked());
        }
    }

    // --- An identity release that fails after the permission work succeeded ---

    private static void rejectsReleaseFailure(Vertx vertx, Pool pool) throws Exception {
        String valid = handle(UUID.randomUUID(), UUID.randomUUID());
        List<Throwable> faults = List.of(new IllegalStateException(SECRET), new AssertionError(SECRET));
        for (Throwable fault : faults) {
            String label = "release " + fault.getClass().getSimpleName();
            // Given: a check that succeeded with the send on the real transaction, and a release that then fails
            Fixture f = new Fixture(vertx, pool, () -> CUTOFF, null, fault, HandoffAuthorizationChecks::sending);

            // When: the permission is asked for
            Future<Permit> asked = authorize(label, f, valid, f.claim);

            // Then: no permit escapes, and the failure carries none of what the release said
            assertConstantFailure(label, asked);

            // And: the release really failed, after the claim had already returned the send
            assertThat(f.events)
                    .as(label + ": the release came last, after the successful check")
                    .containsExactly("install", "check", "checked", "close");
            assertThat(f.claim.granted)
                    .as(label + ": the claim had granted the send before the release failed")
                    .isEqualTo(Permit.SEND);
            assertThat(f.releaseFailure).as(label + ": the release threw").isSameAs(fault);
        }
    }

    // --- The controlled pieces ---

    private static Future<Permit> sending(SqlClient tx) {
        return tx.query("SELECT 1").execute().map(rows -> Permit.SEND);
    }

    private static Future<Permit> nullPermit(SqlClient tx) {
        return tx.query("SELECT 1").execute().map(rows -> (Permit) null);
    }

    /** A claim whose check runs the case's behavior on the transaction it receives and records what it did. */
    private static final class Claim implements DeadlineClaim {
        private final List<String> events;
        private final Supplier<Instant> expiresAt;
        private final Function<SqlClient, Future<Permit>> behavior;
        volatile Boolean unanswered;
        volatile Permit granted;

        Claim(List<String> events, Supplier<Instant> expiresAt, Function<SqlClient, Future<Permit>> behavior) {
            this.events = events;
            this.expiresAt = expiresAt;
            this.behavior = behavior;
        }

        @Override
        public long entryId() {
            return 1L;
        }

        @Override
        public UUID carrierId() {
            return UUID.randomUUID();
        }

        @Override
        public UUID generation() {
            return UUID.randomUUID();
        }

        @Override
        public String scopeKey() {
            return "authorization-check";
        }

        @Override
        public String target() {
            return "authorization-check";
        }

        @Override
        public Instant deadline() {
            return CUTOFF;
        }

        @Override
        public Instant expiresAt() {
            return expiresAt.get();
        }

        @Override
        public Future<Permit> check(SqlClient tx, boolean unanswered) {
            events.add("check");
            this.unanswered = unanswered;
            Future<Permit> answer = behavior.apply(tx);
            if (answer == null) return null;
            return answer.onSuccess(permit -> {
                granted = permit;
                events.add("checked");
            });
        }
    }

    /** The consumer over the real pool, with the identity scope and the signal operations stubbed. */
    private static final class Fixture {
        final List<String> events = new CopyOnWriteArrayList<>();
        final InboundExecutionContextScope scope = mock(InboundExecutionContextScope.class);
        final RelayedSignals<SqlClient> signals = uncheckedSignals();
        final Claim claim;
        final DeadlineConsumer consumer;
        volatile Throwable releaseFailure;

        Fixture(
                Vertx vertx,
                Pool pool,
                Supplier<Instant> expiresAt,
                Throwable installFault,
                Throwable releaseFault,
                Function<SqlClient, Future<Permit>> check) {
            this.claim = new Claim(events, expiresAt, check);
            when(signals.lockUnanswered(any(), any(), any(), any())).thenReturn(Future.succeededFuture(true));
            ContextHolder.Scope binding = () -> {
                events.add("close");
                if (releaseFault != null) {
                    releaseFailure = releaseFault;
                    throwUnchecked(releaseFault);
                }
            };
            when(scope.installDispatch(anyMap(), eq("outbox"))).thenAnswer(invocation -> {
                events.add("install");
                if (installFault != null) throwUnchecked(installFault);
                return binding;
            });
            this.consumer = HandoffConsumerFactory.create(
                    () -> signals,
                    pool,
                    vertx,
                    scope,
                    Set.<ReplyOutcomeObserver>of(),
                    mock(ContextHolder.class),
                    WorkflowRecordingConfig.defaults());
        }
    }

    @SuppressWarnings("unchecked")
    private static RelayedSignals<SqlClient> uncheckedSignals() {
        return mock(RelayedSignals.class);
    }

    private static void throwUnchecked(Throwable fault) {
        if (fault instanceof Error error) throw error;
        throw (RuntimeException) fault;
    }

    // --- Assertions ---

    private static String handle(UUID instance, UUID wait) {
        return instance + ":" + wait;
    }

    private static Future<Permit> authorize(String label, Fixture f, String text, DeadlineClaim claim) {
        try {
            return f.consumer.authorize(text, claim);
        } catch (RuntimeException e) {
            throw new AssertionError(label + ": authorize threw instead of returning a failed future", e);
        }
    }

    private static void assertUntouched(String label, Fixture f) {
        assertThat(f.events).as(label + ": no identity, check or release").isEmpty();
        verifyNoInteractions(f.scope, f.signals);
    }

    private static void assertConstantFailure(String label, Future<Permit> future) throws Exception {
        if (future == null) throw new AssertionError(label + ": authorize returned no future");
        Throwable failure;
        try {
            Permit permit = future.toCompletionStage().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
            throw new AssertionError(label + ": expected a failed future but it succeeded with " + permit);
        } catch (ExecutionException e) {
            failure = e.getCause();
        }
        assertThat(failure)
                .as(label + ": the failure")
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage(FAILURE)
                .hasNoCause();
        assertThat(failure.getSuppressed()).as(label + ": suppressed errors").isEmpty();
    }

    private static <T> T await(String what, Future<T> future) throws Exception {
        try {
            return future.toCompletionStage().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError("Failed while waiting for " + what, e.getCause());
        }
    }
}
