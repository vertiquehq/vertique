// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEntryDisposition;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxPublishObserver;
import dev.vertique.inboxoutbox.OutboxPublishOutcome;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.inboxoutbox.OutboxRecord;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.RelayCapabilities;
import dev.vertique.inboxoutbox.RelayStrategy;
import dev.vertique.inboxoutbox.SkipReason;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.AdditionalAnswers;
import org.slf4j.LoggerFactory;

/**
 * Integration tests for the claim token of an ordinary outbox row, against a real PostgreSQL instance, the real
 * {@link OutboxRelay} and the real {@link PgInboxOutboxRepository}.
 *
 * <p>Every claim stamps a fresh token and every settlement is fenced by it, so a settlement of an earlier claim of
 * the same node can no longer touch the later claim, and the relay sends no row whose claim carries no token. Rows
 * are seeded and read back with plain JDBC; the settlements under test are the tokened ones.
 *
 * <p>Every interleaving is pinned by state or by a promise the test completes, never by timing.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ClaimTokenIT {

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("outbox_claim_token")
            .withMigration("classpath:db/migration/inbox-outbox");

    private static final String NODE = "n1";
    private static final String LABEL = "order-1";
    private static final long LEASE_MS = 120_000;
    private static final Instant RETRY_AT = Instant.parse("2031-01-01T00:00:00Z");

    @Test
    @DisplayName("a settlement of an earlier claim by the same node leaves the later claim untouched")
    void rejectStaleToken() throws Exception {
        try (Env env = new Env()) {
            staleCallbackOfTheSameRelayChangesNothing(env);
            everyTokenedSettlementOfAnEarlierClaimIsRefused(env);
        }
    }

    @Test
    @DisplayName("a claimed row without a claim token is neither sent nor charged, and its slot is released")
    void refuseUntokenedClaim() throws Exception {
        try (Env env = new Env()) {
            // Given: a store whose claims carry no token, one ordinary row, and a relay with one slot
            long id = env.pending(LABEL);
            OutboxRepository untokened = env.untokenedStore();
            Logger relayLogger = (Logger) LoggerFactory.getLogger(OutboxRelay.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            relayLogger.addAppender(appender);
            try {
                // When: the relay claims the row and runs further claim cycles
                String deployment = env.deploy(untokened, 1);
                verify(untokened, timeout(10_000).atLeast(3)).claimBatch(eq(1), eq(NODE), any());

                // Then: the handler was never called and no observer was told
                assertEquals(0, env.handler.calls.size(), "an untokened claim must not reach the handler");
                assertEquals(0, env.events.of(id).size(), "an untokened claim must not notify an observer");

                // And: the slot was released at once, since the later claim cycles still asked for the full batch;
                // the row stays claimed, with no attempt charged and no error recorded
                Map<String, Object> claimed = env.row(id);
                assertEquals("PROCESSING", claimed.get("state"));
                assertEquals(NODE, claimed.get("claimed_by"));
                assertEquals(0, ((Number) claimed.get("attempt")).intValue());
                assertNull(claimed.get("last_error"));

                // And: one ERROR with a constant message that names the repository class and nothing of the row
                List<ILoggingEvent> errors = appender.list.stream()
                        .filter(event -> event.getLevel() == Level.ERROR)
                        .toList();
                assertEquals(1, errors.size(), "the refusal is reported once: " + errors);
                ILoggingEvent error = errors.get(0);
                assertTrue(
                        error.getFormattedMessage()
                                .contains(untokened.getClass().getSimpleName()),
                        "the ERROR names the repository class: " + error.getFormattedMessage());
                assertNull(error.getThrowableProxy());
                assertFalse(error.getFormattedMessage().contains(NODE));
                assertFalse(error.getFormattedMessage().contains(LABEL));

                // When: the relay is stopped and lease recovery runs
                env.vertx
                        .undeploy(deployment)
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(10, TimeUnit.SECONDS);
                env.ageClaim(id);
                await(env.repository.reclaimStale(Duration.ofMinutes(30)));

                // Then: the row is pending again, with no attempt charged
                Map<String, Object> recovered = env.row(id);
                assertEquals("PENDING", recovered.get("state"));
                assertNull(recovered.get("claimed_by"));
                assertNull(recovered.get("claim_token"));
                assertEquals(0, ((Number) recovered.get("attempt")).intValue());
                assertNull(recovered.get("last_error"));
                assertEquals(0, env.handler.calls.size());
            } finally {
                relayLogger.detachAppender(appender);
                appender.stop();
            }
        }
    }

    // --- rejectStaleToken ---

    private static void staleCallbackOfTheSameRelayChangesNothing(Env env) throws Exception {
        // Given: one ordinary row, a relay with two slots whose first call is held open, and a requeue and
        // second claim of the same row by the same relay
        Promise<OutboxPublishResult> first = Promise.promise();
        Promise<OutboxPublishResult> second = Promise.promise();
        env.handler.script(first, second);
        long id = env.pending(LABEL);
        String deployment = env.deploy(env.repository, 2);
        env.until("the first call", () -> env.handler.calls.size() >= 1);
        Object firstToken = env.row(id).get("claim_token");
        env.ageClaim(id);
        await(env.repository.reclaimStale(Duration.ofMinutes(30)));
        env.until("the second call", () -> env.handler.calls.size() >= 2);
        Map<String, Object> current = env.row(id);
        assertEquals("PROCESSING", current.get("state"));
        assertEquals(NODE, current.get("claimed_by"));

        // When: the held first call completes
        first.complete(OutboxPublishResult.success());
        env.until("the stale settlement", () -> env.events.of(id).size() >= 1);

        // Then: the settlement is reported as not recorded, no attempt is charged and the new lease is untouched
        OutboxPublishCompletedEvent stale = env.events.of(id).get(0);
        assertEquals(OutboxPublishOutcome.SUCCESS, stale.outcome());
        assertEquals(OutboxEntryDisposition.PUBLISHED, stale.disposition());
        assertFalse(stale.dispositionRecorded(), "a settlement of an earlier claim must not be recorded");
        assertEquals(current, env.row(id), "a stale settlement must leave the new lease untouched");
        assertEquals(0, ((Number) current.get("attempt")).intValue());

        // And: the two claims carry different tokens under the same owner
        Object secondToken = current.get("claim_token");
        assertNotNull(firstToken, "the first claim carries a token");
        assertNotNull(secondToken, "the second claim carries a token");
        assertNotEquals(firstToken, secondToken);

        // When: the current call completes
        second.complete(OutboxPublishResult.success());
        env.until("the current settlement", () -> env.events.of(id).size() >= 2);

        // Then: it settles the row
        assertTrue(env.events.of(id).get(1).dispositionRecorded());
        Map<String, Object> settled = env.row(id);
        assertEquals("PUBLISHED", settled.get("state"));
        assertEquals(0, ((Number) settled.get("attempt")).intValue());

        // And: the relay stops, so the next scenario claims through the repository alone
        await(env.vertx.undeploy(deployment));
    }

    private static void everyTokenedSettlementOfAnEarlierClaimIsRefused(Env env) throws Exception {
        // Given: one row claimed twice by one node, with a requeue between the claims
        OutboxRepository repository = env.repository;
        RelayCapabilities all = new RelayCapabilities(Map.of(DestinationType.SERVICE, ClaimScope.all()));
        env.fixture.reset();
        long id = env.pending("order-2");
        OutboxRecord claim1 = await(repository.claimBatch(1, NODE, all)).get(0);
        env.ageClaim(id);
        await(repository.reclaimStale(Duration.ofMinutes(30)));
        OutboxRecord claim2 = await(repository.claimBatch(1, NODE, all)).get(0);
        Map<String, Object> current = env.row(id);

        // Then: the claims have non-null, unequal tokens under the same owner, and the row carries the later one
        assertNotNull(claim1.claimToken());
        assertNotNull(claim2.claimToken());
        assertNotEquals(claim1.claimToken(), claim2.claimToken());
        assertEquals(NODE, current.get("claimed_by"));
        assertEquals(claim2.claimToken(), current.get("claim_token"));

        // When: each tokened settlement is made with the token of the earlier claim
        UUID stale = claim1.claimToken();

        // Then: it reports not recorded and leaves the row as the later claim left it
        assertFalse(await(repository.markPublished(id, NODE, stale)));
        assertEquals(current, env.row(id));
        assertFalse(await(repository.markRetry(id, NODE, stale, 1, RETRY_AT, "boom", "java.io.IOException")));
        assertEquals(current, env.row(id));
        assertFalse(await(repository.markDeadLetter(id, NODE, stale, "boom", "java.io.IOException")));
        assertEquals(current, env.row(id));
        assertFalse(await(repository.markUnresolvable(id, NODE, stale, Duration.ofSeconds(60))));
        assertEquals(current, env.row(id));
        assertFalse(await(repository.markSkipped(id, NODE, stale, SkipReason.EXPIRED)));
        assertEquals(current, env.row(id));
        assertFalse(await(repository.markSkipped(id, NODE, stale, SkipReason.CLOSED)));
        assertEquals(current, env.row(id));

        // And: the token of the later claim presented under another owner's name settles nothing
        UUID live = claim2.claimToken();
        assertFalse(await(repository.markPublished(id, "n2", live)));
        assertFalse(await(repository.markRetry(id, "n2", live, 1, RETRY_AT, "boom", "java.io.IOException")));
        assertFalse(await(repository.markDeadLetter(id, "n2", live, "boom", "java.io.IOException")));
        assertFalse(await(repository.markUnresolvable(id, "n2", live, Duration.ofSeconds(60))));
        assertFalse(await(repository.markSkipped(id, "n2", live, SkipReason.EXPIRED)));
        assertEquals(current, env.row(id));

        // And: the token of the later claim settles it
        assertTrue(await(repository.markPublished(id, NODE, claim2.claimToken())));
        assertEquals("PUBLISHED", env.row(id).get("state"));

        // And: the token of a settled claim, replayed, settles nothing more
        Map<String, Object> published = env.row(id);
        assertFalse(await(repository.markPublished(id, NODE, claim2.claimToken())));
        assertFalse(await(repository.markDeadLetter(id, NODE, claim2.claimToken(), "boom", "java.io.IOException")));
        assertFalse(await(repository.markSkipped(id, NODE, claim2.claimToken(), SkipReason.EXPIRED)));
        assertEquals(published, env.row(id));

        // And: the ordinary row settled PUBLISHED keeps its owner and lease time and ends its token
        assertTerminalRelease(env.row(id), current);

        // When: further ordinary rows are claimed and each is settled once with its own token
        long deadLetterId = env.pending("order-3");
        OutboxRecord deadLetterClaim =
                await(repository.claimBatch(1, NODE, all)).get(0);
        Map<String, Object> deadLetterClaimed = env.row(deadLetterId);
        long retryId = env.pending("order-4");
        OutboxRecord retryClaim = await(repository.claimBatch(1, NODE, all)).get(0);
        long unresolvableId = env.pending("order-5");
        OutboxRecord unresolvableClaim =
                await(repository.claimBatch(1, NODE, all)).get(0);
        assertEquals(deadLetterId, deadLetterClaim.id());
        assertEquals(retryId, retryClaim.id());
        assertEquals(unresolvableId, unresolvableClaim.id());
        assertTrue(await(repository.markDeadLetter(
                deadLetterId, NODE, deadLetterClaim.claimToken(), "boom", "java.io.IOException")));
        assertTrue(await(repository.markRetry(
                retryId, NODE, retryClaim.claimToken(), 1, RETRY_AT, "boom", "java.io.IOException")));
        assertTrue(await(repository.markUnresolvable(
                unresolvableId, NODE, unresolvableClaim.claimToken(), Duration.ofSeconds(60))));

        // Then: the dead letter keeps its owner and lease time and ends its token
        Map<String, Object> deadLetter = env.row(deadLetterId);
        assertEquals("DEAD_LETTER", deadLetter.get("state"));
        assertTerminalRelease(deadLetter, deadLetterClaimed);

        // And: the retried row and the unresolvable row release owner, lease time and token
        assertFullRelease(env.row(retryId), "PENDING");
        assertFullRelease(env.row(unresolvableId), "PENDING");

        // And: the token of a released claim, replayed, changes neither row
        Map<String, Object> retried = env.row(retryId);
        Map<String, Object> unresolvable = env.row(unresolvableId);
        assertFalse(await(repository.markPublished(retryId, NODE, retryClaim.claimToken())));
        assertFalse(await(
                repository.markDeadLetter(retryId, NODE, retryClaim.claimToken(), "boom", "java.io.IOException")));
        assertFalse(await(repository.markUnresolvable(
                unresolvableId, NODE, unresolvableClaim.claimToken(), Duration.ofSeconds(60))));
        assertEquals(retried, env.row(retryId));
        assertEquals(unresolvable, env.row(unresolvableId));
    }

    /** A row at a terminal state keeps the owner and lease time of its claim and has no token. */
    private static void assertTerminalRelease(Map<String, Object> settled, Map<String, Object> claimed) {
        assertNotNull(claimed.get("claimed_at"));
        assertEquals(NODE, settled.get("claimed_by"));
        assertEquals(claimed.get("claimed_at"), settled.get("claimed_at"));
        assertNull(settled.get("claim_token"));
    }

    /** A row that returns to pending has no owner, no lease time and no token. */
    private static void assertFullRelease(Map<String, Object> released, String state) {
        assertEquals(state, released.get("state"));
        assertNull(released.get("claimed_by"));
        assertNull(released.get("claimed_at"));
        assertNull(released.get("claim_token"));
    }

    // --- Rig ---

    /** Passes every call to the handler, which answers from a queue of promises the test completes. */
    private static final class Handler implements OutboxDestinationHandler {
        final List<OutboxEnvelope> calls = new CopyOnWriteArrayList<>();
        private final List<Promise<OutboxPublishResult>> script = new CopyOnWriteArrayList<>();
        private final AtomicInteger next = new AtomicInteger();

        @SafeVarargs
        final void script(Promise<OutboxPublishResult>... promises) {
            script.addAll(List.of(promises));
        }

        void releaseAll() {
            script.forEach(promise -> promise.tryComplete(OutboxPublishResult.success()));
        }

        @Override
        public DestinationType destinationType() {
            return DestinationType.SERVICE;
        }

        @Override
        public ClaimScope claimScope() {
            return ClaimScope.all();
        }

        @Override
        public Future<OutboxPublishResult> publish(OutboxEnvelope envelope) {
            int index = next.getAndIncrement();
            calls.add(envelope);
            return index < script.size()
                    ? script.get(index).future()
                    : Future.succeededFuture(OutboxPublishResult.success());
        }
    }

    /** Keeps what the observer was told, by entry. */
    private static final class Events implements OutboxPublishObserver {
        private final Map<Long, List<OutboxPublishCompletedEvent>> byEntry =
                new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public void onPublishCompleted(OutboxPublishCompletedEvent event, OutboxEnvelope envelope) {
            byEntry.computeIfAbsent(envelope.entryId(), key -> new CopyOnWriteArrayList<>())
                    .add(event);
        }

        List<OutboxPublishCompletedEvent> of(long entryId) {
            return byEntry.getOrDefault(entryId, List.of());
        }
    }

    @FunctionalInterface
    private interface Condition {
        boolean test() throws Exception;
    }

    /** One scenario's resources: a Vert.x instance, a fixture with its own pool, the real repository and relays. */
    private static final class Env implements AutoCloseable {
        final Vertx vertx = Vertx.vertx();
        final OutboxFixture fixture;
        final PgInboxOutboxRepository repository;
        final Handler handler = new Handler();
        final Events events = new Events();
        private final List<String> deployments = new ArrayList<>();

        Env() throws Exception {
            fixture = new OutboxFixture(db, vertx);
            fixture.reset();
            repository = new PgInboxOutboxRepository(fixture.pool(), new PgDbExceptionMapper(), DbSchemas.empty());
        }

        /** Seeds one pending ordinary row that is due now. */
        long pending(String aggregateId) throws Exception {
            return fixture.seed()
                    .aggregate("Order", aggregateId)
                    .state("PENDING")
                    .attempts(0, 5)
                    .unclaimed()
                    .scheduledNull()
                    .available(OutboxFixture.BASE)
                    .lastError(null)
                    .errorType(null)
                    .insert();
        }

        /** A decorator of the real repository whose claims return the claimed records without their token. */
        OutboxRepository untokenedStore() {
            OutboxRepository decorator = mock(OutboxRepository.class, AdditionalAnswers.delegatesTo(repository));
            doAnswer(call -> repository
                            .claimBatch(call.getArgument(0), call.getArgument(1), call.getArgument(2))
                            .map(records ->
                                    records.stream().map(Env::withoutToken).toList()))
                    .when(decorator)
                    .claimBatch(anyInt(), anyString(), any());
            return decorator;
        }

        private static OutboxRecord withoutToken(OutboxRecord r) {
            return new OutboxRecord(
                    r.id(),
                    r.carrierId(),
                    r.aggregateType(),
                    r.aggregateId(),
                    r.eventType(),
                    r.destination(),
                    r.destinationType(),
                    r.payload(),
                    r.headers(),
                    r.metadata(),
                    r.scheduledAt(),
                    r.availableAt(),
                    r.state(),
                    r.attempt(),
                    r.maxAttempts(),
                    r.claimedAt(),
                    r.claimedBy(),
                    r.publishedAt(),
                    r.lastError(),
                    r.errorType(),
                    r.createdAt(),
                    r.updatedAt(),
                    r.scopeKey());
        }

        /** Deploys a polling relay over the given store that serves the handler and reports to the observer. */
        String deploy(OutboxRepository store, int batchSize) throws Exception {
            Map<DestinationType, OutboxDestinationHandler> map = OutboxRelay.buildHandlerMap(Set.of(handler));
            OutboxRelayConfig config = OutboxRelayConfig.builder()
                    .pollingIntervalMs(20L)
                    .batchSize(batchSize)
                    .strategy(RelayStrategy.POLLING)
                    .maxAttempts(5)
                    .backoffBaseDelayMs(600_000L)
                    .backoffMaxDelayMs(600_000L)
                    .build();
            OutboxRelay relay = new OutboxRelay(
                    config,
                    store,
                    map,
                    OutboxRelay.deriveCapabilities(map),
                    fixture.connectOptions(),
                    NODE,
                    List.of(events));
            String deployment = await(vertx.deployVerticle(relay));
            deployments.add(deployment);
            return deployment;
        }

        /** Makes the lease of a claimed row old enough for lease recovery. */
        void ageClaim(long id) throws Exception {
            fixture.exec(
                    "UPDATE outbox SET claimed_at = claimed_at - (? * interval '1 millisecond') WHERE id = ?",
                    LEASE_MS * 30,
                    id);
        }

        Map<String, Object> row(long id) throws Exception {
            return fixture.outboxRow(id);
        }

        void until(String what, Condition condition) throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < end) {
                if (condition.test()) {
                    return;
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            throw new AssertionError("timed out waiting for " + what);
        }

        @Override
        public void close() throws Exception {
            try {
                handler.releaseAll();
                for (String deployment : deployments) {
                    try {
                        await(vertx.undeploy(deployment));
                    } catch (Exception ignored) {
                        // The relay may already be undeployed by the scenario.
                    }
                }
                fixture.reset();
            } finally {
                fixture.close();
                await(vertx.close());
            }
        }
    }
}
