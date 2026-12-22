// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dagger.Component;
import dev.vertique.context.ContextRuntimeModule;
import dev.vertique.context.ContextScopeBinder;
import dev.vertique.context.DefaultContextHolder;
import dev.vertique.context.DurableContextMetadataRegistry;
import dev.vertique.context.DurableContextPropagator;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.ContextValue;
import dev.vertique.core.context.DurableContextMetadataEncoder;
import dev.vertique.core.context.DurableEncodeContext;
import dev.vertique.core.context.DurableMetadata;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.exception.DataAccessException;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxDeliveryMetadata;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxMetadata;
import dev.vertique.inboxoutbox.OutboxRelayConfig;
import dev.vertique.inboxoutbox.OutboxRepository;
import dev.vertique.inboxoutbox.exception.InboxOutboxPersistenceException;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.SqlClient;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * Tests for {@link DefaultOutboxService} — captures durable context into {@link OutboxMetadata},
 * delegates publish to the underlying {@link OutboxRepository}, and wraps repository failures with
 * {@link PgInboxOutboxExceptionMapper}.
 */
@ExtendWith({VertxExtension.class, MockitoExtension.class})
@MockitoSettings(strictness = Strictness.LENIENT)
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class DefaultOutboxServiceTest {

    @Mock
    OutboxRepository repository;

    @Mock
    SqlClient tx;

    @Mock
    OutboxEntry entry;

    DefaultOutboxService service;

    @BeforeEach
    void setUp() {
        DefaultContextHolder holder = new DefaultContextHolder();
        DurableContextPropagator propagator = new DurableContextPropagator(
                new DurableContextMetadataRegistry(Set.of(), Set.of()), holder, new ContextScopeBinder(holder));
        service = new DefaultOutboxService(
                repository,
                propagator,
                new PgInboxOutboxExceptionMapper(),
                OutboxRelayConfig.builder().build());
        when(entry.scopeKey()).thenReturn(ScopeKey.DEFAULT.value());
        when(entry.timeToLive()).thenReturn(null);
        when(entry.withDefaultMaxAttempts(anyInt())).thenReturn(entry);
    }

    private static OutboxAdmission admitted(long id) {
        return new OutboxAdmission.Admitted(id, Instant.parse("2030-01-01T00:00:00Z"), null);
    }

    @Test
    @DisplayName("publish fails when the repository ignores the expiry of an entry that carries one")
    void failWhenRepositoryIgnoresExpiry() {
        // Given: an entry with an absolute cutoff and a lifetime, and a repository that is told apart from a correct
        // one
        Instant cutoff = Instant.parse("2030-01-01T00:10:00Z");
        Instant admittedAt = Instant.parse("2030-01-01T00:00:00Z");
        OutboxEntry expiring = OutboxEntry.builder()
                .eventType("order.placed")
                .destinationType(DestinationType.SERVICE)
                .destination("orders/handle")
                .payload("p")
                .expiresAt(cutoff)
                .timeToLive(Duration.ofHours(1))
                .build();
        List<OutboxAdmission> ignoring = List.of(
                new OutboxAdmission.Admitted(1L, admittedAt, null),
                new OutboxAdmission.Admitted(1L, admittedAt, cutoff.plusSeconds(1)),
                new OutboxAdmission.Admitted(1L, admittedAt, cutoff.plusNanos(1_000)),
                new OutboxAdmission.Expired(1L, admittedAt, null));

        for (OutboxAdmission ignored : ignoring) {
            when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(ignored));

            // When: the entry is published
            Future<OutboxAdmission> result = service.publish(tx, expiring);

            // Then: the future fails with no success, so the caller never sees an Admitted
            assertTrue(result.failed(), "a result that ignores the expiry must fail publish: " + ignored);
            assertInstanceOf(IllegalStateException.class, result.cause(), "failure type for " + ignored);
        }

        // And: a correct admission, with the expiry the entry asked for, succeeds as the control
        OutboxAdmission correct = new OutboxAdmission.Admitted(1L, admittedAt, cutoff);
        when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(correct));
        Future<OutboxAdmission> control = service.publish(tx, expiring);
        assertTrue(control.succeeded(), "a correct Admitted must succeed: " + control.cause());
        assertEquals(correct, control.result());
    }

    @Test
    @DisplayName("publish delegates to repository insert with captured metadata")
    void publishDelegatesToRepositoryInsertWithMetadata() {
        when(repository.insert(eq(entry), any(OutboxMetadata.class), any(UUID.class), eq(tx)))
                .thenReturn(Future.succeededFuture(admitted(42L)));

        Future<OutboxAdmission> result = service.publish(tx, entry);

        assertTrue(result.succeeded(), "publish future should succeed");
        assertEquals(42L, result.result().entryId(), "should return the repository-assigned id");
        verify(repository).insert(eq(entry), any(OutboxMetadata.class), any(UUID.class), eq(tx));
    }

    @Test
    @DisplayName("publish passes OutboxMetadata with empty delivery and captured context")
    void publishPassesOutboxMetadataWithCapturedContext() {
        ArgumentCaptor<OutboxMetadata> metadataCaptor = forClass(OutboxMetadata.class);
        when(repository.insert(any(), metadataCaptor.capture(), any(), any()))
                .thenReturn(Future.succeededFuture(admitted(1L)));

        service.publish(tx, entry);

        OutboxMetadata captured = metadataCaptor.getValue();
        assertNotNull(captured, "metadata must not be null");
        // No encoders registered, so context is empty
        assertTrue(captured.context().isEmpty(), "context must be empty when no encoders are registered");
        // Delivery is always empty at publish time in this task
        assertEquals(
                OutboxDeliveryMetadata.empty(), captured.delivery(), "delivery metadata must be empty at publish time");
    }

    @Test
    @DisplayName("publish does not merge durable context into entry headers")
    void publishDoesNotMergeDurableContextIntoHeaders() {
        OutboxEntry entryWithHeaders = mock(OutboxEntry.class);
        when(entryWithHeaders.headers()).thenReturn(java.util.Map.of("x-app", "val"));
        when(entryWithHeaders.scopeKey()).thenReturn(ScopeKey.DEFAULT.value());
        when(entryWithHeaders.timeToLive()).thenReturn(null);
        when(entryWithHeaders.withDefaultMaxAttempts(anyInt())).thenReturn(entryWithHeaders);
        when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(1L)));

        service.publish(tx, entryWithHeaders);

        // The entry passed to insert must be the same object — headers are NOT rebuilt
        verify(repository).insert(eq(entryWithHeaders), any(OutboxMetadata.class), any(UUID.class), eq(tx));
        // Confirm original headers are untouched (no durable keys injected)
        assertFalse(
                entryWithHeaders.headers().containsKey("vertique-context"),
                "durable context must not be injected into entry headers");
    }

    @Test
    @DisplayName("publish wraps repository DataAccessException as InboxOutboxPersistenceException")
    void publishWrapsRepositoryDataAccessExceptionAsPersistenceException() {
        DataAccessException dbFailure = new DataAccessException("connection lost", null, null, null, null);
        when(repository.insert(any(), any(), any(), any())).thenReturn(Future.failedFuture(dbFailure));

        Future<OutboxAdmission> result = service.publish(tx, entry);

        assertTrue(result.failed(), "publish future should fail when repository fails");
        assertInstanceOf(
                InboxOutboxPersistenceException.class,
                result.cause(),
                "DataAccessException from repository must be wrapped in InboxOutboxPersistenceException");
        assertSame(dbFailure, result.cause().getCause(), "original DataAccessException must be chained as the cause");
    }

    /**
     * One scope selection on an entry and what publish does with it.
     *
     * @param label  the case name shown in the report
     * @param given  whether the entry builder is given a scope key at all
     * @param key    the key given to the builder; read only when {@code given}
     * @param stored the key the repository must be given, or {@code null} when publish must fail
     */
    private record ScopeSelection(String label, boolean given, String key, String stored) {
        @Override
        public String toString() {
            return label;
        }
    }

    static Stream<ScopeSelection> scopeSelections() {
        return Stream.of(
                new ScopeSelection("omitted", false, null, "default"),
                new ScopeSelection("default", true, "default", "default"),
                new ScopeSelection("acme", true, "acme", "acme"),
                new ScopeSelection("null", true, null, null),
                new ScopeSelection("empty", true, "", null),
                new ScopeSelection("blank", true, "   ", null),
                new ScopeSelection("over-long", true, "x".repeat(256), null),
                new ScopeSelection("control character", true, "bad\u0001key", null),
                new ScopeSelection("format character", true, "bad\u200Bkey", null),
                new ScopeSelection("leading whitespace", true, " acme", null),
                new ScopeSelection("trailing whitespace", true, "acme ", null),
                new ScopeSelection("unpaired surrogate", true, "bad\uD800key", null));
    }

    @ParameterizedTest
    @MethodSource("scopeSelections")
    @DisplayName("publish stores an omitted, default or valid scope key, and fails on a null or invalid key")
    void publishSelectsScope(ScopeSelection selection) {
        // Given: a repository that accepts an insert, and an entry with the scope selection
        when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(7L)));
        OutboxEntry published = selection.given() ? entryIn(selection.key()) : plainEntry();

        // When: it is published
        Future<OutboxAdmission> result = service.publish(tx, published);

        // Then: a valid selection is stored as given, and the default when omitted
        if (selection.stored() != null) {
            assertTrue(result.succeeded(), "publish must succeed for " + selection);
            ArgumentCaptor<OutboxEntry> inserted = forClass(OutboxEntry.class);
            verify(repository).insert(inserted.capture(), any(OutboxMetadata.class), any(UUID.class), eq(tx));
            assertEquals(selection.stored(), inserted.getValue().scopeKey());
            return;
        }
        // And: a null or invalid selection is a failed future without the key, and nothing is inserted
        assertTrue(result.failed(), "publish must fail for " + selection);
        assertInstanceOf(IllegalArgumentException.class, result.cause());
        String message = String.valueOf(result.cause().getMessage());
        assertTrue(
                selection.key() == null || selection.key().isEmpty() || !message.contains(selection.key()),
                "the failure text must not repeat the key: " + message);
        verify(repository, never()).insert(any(), any(), any(), any());
    }

    @Singleton
    @Component(modules = ContextRuntimeModule.class)
    interface ScopeGraph {
        ContextHolder holder();

        DurableContextPropagator propagator();
    }

    @Test
    @DisplayName("a scope bound in the context is captured in the metadata and does not select the row scope")
    void ambientScopeDoesNotSelectRowScope(Vertx vertx, VertxTestContext ctx) {
        // Given: the runtime context codecs, and a context bound to acme
        ScopeGraph graph = DaggerDefaultOutboxServiceTest_ScopeGraph.create();
        DefaultOutboxService scoped = new DefaultOutboxService(
                repository,
                graph.propagator(),
                new PgInboxOutboxExceptionMapper(),
                OutboxRelayConfig.builder().build());
        when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(1L)));
        ContextInternal producer = ((ContextInternal) vertx.getOrCreateContext()).duplicate();

        producer.runOnContext(ignored -> {
            // When: an entry with no selection, then one selecting globex, are published
            try (ContextHolder.Scope bound =
                    graph.holder().bind(ScopeContext.class, new ScopeContext(new ScopeKey("acme")))) {
                scoped.publish(tx, plainEntry());
                scoped.publish(tx, entryIn("globex"));
            } catch (Throwable failure) {
                ctx.failNow(failure);
                return;
            }
            ctx.verify(() -> {
                ArgumentCaptor<OutboxEntry> entries = forClass(OutboxEntry.class);
                ArgumentCaptor<OutboxMetadata> metadata = forClass(OutboxMetadata.class);
                verify(repository, times(2)).insert(entries.capture(), metadata.capture(), any(UUID.class), eq(tx));
                // Then: the entries hold default and globex
                assertEquals(
                        List.of("default", "globex"),
                        entries.getAllValues().stream()
                                .map(OutboxEntry::scopeKey)
                                .toList());
                // And: the metadata holds acme in both
                assertEquals(
                        List.of(scopeBody("acme"), scopeBody("acme")),
                        metadata.getAllValues().stream()
                                .map(captured ->
                                        captured.context().body("scope").orElseThrow())
                                .toList());
                ctx.completeNow();
            });
        });
    }

    private static JsonObject scopeBody(String scopeKey) {
        return new JsonObject().put("scopeKey", scopeKey);
    }

    private static OutboxEntry plainEntry() {
        return OutboxEntry.builder()
                .eventType("order.placed")
                .destinationType(DestinationType.SERVICE)
                .destination("orders/handle")
                .payload("p")
                .build();
    }

    private static OutboxEntry entryIn(String scopeKey) {
        return OutboxEntry.builder()
                .eventType("order.placed")
                .destinationType(DestinationType.SERVICE)
                .destination("orders/handle")
                .payload("p")
                .scopeKey(scopeKey)
                .build();
    }

    @Nested
    @DisplayName("attempt limit")
    class AttemptLimit {

        private DefaultOutboxService serviceWithRelayLimit(int relayMaxAttempts) {
            DefaultContextHolder holder = new DefaultContextHolder();
            DurableContextPropagator propagator = new DurableContextPropagator(
                    new DurableContextMetadataRegistry(Set.of(), Set.of()), holder, new ContextScopeBinder(holder));
            return new DefaultOutboxService(
                    repository,
                    propagator,
                    new PgInboxOutboxExceptionMapper(),
                    OutboxRelayConfig.builder().maxAttempts(relayMaxAttempts).build());
        }

        private int storedLimit(OutboxEntry published, DefaultOutboxService publisher) {
            ArgumentCaptor<OutboxEntry> stored = forClass(OutboxEntry.class);
            when(repository.insert(stored.capture(), any(), any(), any()))
                    .thenReturn(Future.succeededFuture(admitted(1L)));
            publisher.publish(tx, published);
            return stored.getValue().maxAttempts();
        }

        @Test
        @DisplayName("an entry without its own limit is stored with the relay's configured limit")
        void entryWithoutLimitTakesRelayLimit() {
            assertEquals(7, storedLimit(plainEntry(), serviceWithRelayLimit(7)));
        }

        @Test
        @DisplayName("an entry's own limit wins over the relay's configured limit")
        void entryOwnLimitWins() {
            OutboxEntry own = OutboxEntry.builder()
                    .eventType("order.placed")
                    .destinationType(DestinationType.SERVICE)
                    .destination("orders/handle")
                    .payload("p")
                    .maxAttempts(3)
                    .build();

            assertEquals(3, storedLimit(own, serviceWithRelayLimit(7)));
        }

        @Test
        @DisplayName("an own limit equal to the built-in default still wins over the relay's configured limit")
        void entryOwnLimitEqualToDefaultWins() {
            OutboxEntry own = OutboxEntry.builder()
                    .eventType("order.placed")
                    .destinationType(DestinationType.SERVICE)
                    .destination("orders/handle")
                    .payload("p")
                    .maxAttempts(20)
                    .build();

            assertEquals(20, storedLimit(own, serviceWithRelayLimit(7)));
        }

        @Test
        @DisplayName("with the relay's default configuration an entry without a limit is stored with 20")
        void defaultRelayConfigKeepsTwenty() {
            assertEquals(
                    20,
                    storedLimit(
                            plainEntry(),
                            serviceWithRelayLimit(
                                    OutboxRelayConfig.builder().build().maxAttempts())));
        }
    }

    @Nested
    @DisplayName("undeliverable headers are rejected before insert")
    class HeaderValidation {

        private OutboxEntry entryWithHeaders(java.util.Map<String, String> headers) {
            OutboxEntry candidate = mock(OutboxEntry.class);
            when(candidate.headers()).thenReturn(headers);
            when(candidate.scopeKey()).thenReturn(ScopeKey.DEFAULT.value());
            when(candidate.timeToLive()).thenReturn(null);
            when(candidate.withDefaultMaxAttempts(anyInt())).thenReturn(candidate);
            return candidate;
        }

        @Test
        @DisplayName("a header key with the reserved framework prefix fails the future and inserts nothing")
        void reservedPrefixHeaderKeyFailsBeforeInsert() {
            when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(1L)));
            java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
            headers.put("x-app", "ok");
            headers.put("vertique-correlation", "secret-value");

            Future<OutboxAdmission> result = service.publish(tx, entryWithHeaders(headers));

            assertTrue(result.failed(), "publish must fail for a reserved-prefix header key");
            assertInstanceOf(IllegalArgumentException.class, result.cause());
            assertTrue(
                    result.cause().getMessage().contains("vertique-correlation"),
                    "message must name the offending key: " + result.cause().getMessage());
            assertFalse(
                    result.cause().getMessage().contains("secret-value"), "message must never carry the header value");
            verify(repository, never()).insert(any(), any(), any(), any());
        }

        @Test
        @DisplayName("a null header value fails the future naming the key and inserts nothing")
        void nullHeaderValueFailsBeforeInsert() {
            when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(1L)));
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("x-tenant", null);

            Future<OutboxAdmission> result = service.publish(tx, entryWithHeaders(headers));

            assertTrue(result.failed(), "publish must fail for a null header value");
            assertInstanceOf(IllegalArgumentException.class, result.cause());
            assertTrue(
                    result.cause().getMessage().contains("x-tenant"),
                    "message must name the offending key: " + result.cause().getMessage());
            verify(repository, never()).insert(any(), any(), any(), any());
        }

        @Test
        @DisplayName("control characters in a rejected header key are replaced in the message")
        void controlCharactersInARejectedKeyAreReplaced() {
            when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(1L)));
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("x-tenant\r\nforged log line\there", null);

            Future<OutboxAdmission> result = service.publish(tx, entryWithHeaders(headers));

            assertTrue(result.failed(), "publish must fail for a null header value");
            String message = result.cause().getMessage();
            assertTrue(message.contains("x-tenant__forged log line_here"), "control characters become '_': " + message);
            assertFalse(message.chars().anyMatch(Character::isISOControl), "no control character is left: " + message);
            verify(repository, never()).insert(any(), any(), any(), any());
        }

        @Test
        @DisplayName("an overlong rejected header key is cut to the maximum length in the message")
        void overlongRejectedKeyIsCut() {
            when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(1L)));
            String longKey = "vertique-" + "k".repeat(500);
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put(longKey, "value");

            Future<OutboxAdmission> result = service.publish(tx, entryWithHeaders(headers));

            assertTrue(result.failed(), "publish must fail for a reserved-prefix header key");
            String message = result.cause().getMessage();
            assertFalse(message.contains(longKey), "the whole key must not be in the message");
            assertTrue(
                    message.contains(longKey.substring(0, OutboxHeaderKeys.MAX_SHOWN_LENGTH)),
                    "the start of the key is kept: " + message);
            assertFalse(
                    message.contains(longKey.substring(0, OutboxHeaderKeys.MAX_SHOWN_LENGTH + 1)),
                    "the key is cut at the maximum length: " + message);
            verify(repository, never()).insert(any(), any(), any(), any());
        }

        @Test
        @DisplayName("a null header key fails the future and inserts nothing")
        void nullHeaderKeyFailsBeforeInsert() {
            when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(1L)));
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put(null, "secret-value");

            Future<OutboxAdmission> result = service.publish(tx, entryWithHeaders(headers));

            assertTrue(result.failed(), "publish must fail for a null header key");
            assertInstanceOf(IllegalArgumentException.class, result.cause());
            assertFalse(
                    result.cause().getMessage().contains("secret-value"), "message must never carry the header value");
            verify(repository, never()).insert(any(), any(), any(), any());
        }

        @Test
        @DisplayName("a null headers map is treated as no headers and the entry is inserted")
        void nullHeadersMapIsTreatedAsNoHeaders() {
            when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(9L)));
            OutboxEntry nullHeaders = entryWithHeaders(null);

            Future<OutboxAdmission> result = service.publish(tx, nullHeaders);

            assertTrue(result.succeeded(), "a null headers map must not fail publish");
            assertEquals(9L, result.result().entryId());
            verify(repository).insert(eq(nullHeaders), any(OutboxMetadata.class), any(UUID.class), eq(tx));
        }

        @Test
        @DisplayName("a real entry built with headers(null) reports an empty header map to the repository")
        void entryBuiltWithNullHeadersReportsEmptyMap() {
            when(repository.insert(any(), any(), any(), any())).thenReturn(Future.succeededFuture(admitted(9L)));
            OutboxEntry built = OutboxEntry.builder()
                    .eventType("order.placed")
                    .destinationType(dev.vertique.inboxoutbox.DestinationType.SERVICE)
                    .destination("orders/handle")
                    .payload("p")
                    .headers(null)
                    .build();

            Future<OutboxAdmission> result = service.publish(tx, built);

            assertTrue(result.succeeded(), "publish must succeed for an entry built with headers(null)");
            ArgumentCaptor<OutboxEntry> inserted = forClass(OutboxEntry.class);
            verify(repository).insert(inserted.capture(), any(OutboxMetadata.class), any(UUID.class), eq(tx));
            assertNotNull(inserted.getValue().headers(), "the repository must never see a null headers map");
            assertTrue(inserted.getValue().headers().isEmpty());
        }
    }

    @Nested
    @DisplayName("Row-carrier binding: the carrier id is generated per row and bound to the stored entry")
    class CarrierBinding {

        /** Namespace used by the recording test encoder/decoder pair. */
        private static final String NS = "test-correlation";

        /**
         * Minimal typed durable value used to trigger the recording encoder.
         *
         * @param value an arbitrary payload value
         */
        record TestValue(String value) implements ContextValue {}

        /** Runs the given task on a fresh duplicated Vert.x context (holder writes require one). */
        private static void runOnDuplicated(Vertx vertx, io.vertx.core.Handler<Void> task) {
            ContextInternal dup = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
            dup.runOnContext(task);
        }

        @Test
        @DisplayName("publish threads a real per-row carrier into the encode context: carrierId == the id"
                + " persisted via repository.insert, target kind == outbox-relay, address == carrierId")
        void publishThreadsRealCarrierIntoEncodeContext(Vertx vertx, VertxTestContext ctx) {
            DefaultContextHolder holder = new DefaultContextHolder();
            java.util.concurrent.atomic.AtomicReference<DurableEncodeContext> observed =
                    new java.util.concurrent.atomic.AtomicReference<>();
            DurableContextMetadataEncoder<TestValue> recordingEncoder = new DurableContextMetadataEncoder<>() {
                @Override
                public Class<TestValue> type() {
                    return TestValue.class;
                }

                @Override
                public String namespace() {
                    return NS;
                }

                @Override
                public DurableMetadata encode(TestValue value, DurableEncodeContext context) {
                    observed.set(context);
                    return DurableMetadata.of(NS, new JsonObject().put("v", value.value()));
                }
            };
            DurableContextPropagator propagator = new DurableContextPropagator(
                    new DurableContextMetadataRegistry(Set.of(recordingEncoder), Set.of()),
                    holder,
                    new ContextScopeBinder(holder));
            DefaultOutboxService carrierService = new DefaultOutboxService(
                    repository,
                    propagator,
                    new PgInboxOutboxExceptionMapper(),
                    OutboxRelayConfig.builder().build());

            ArgumentCaptor<UUID> carrierIdCaptor = forClass(UUID.class);
            when(repository.insert(eq(entry), any(OutboxMetadata.class), carrierIdCaptor.capture(), eq(tx)))
                    .thenReturn(Future.succeededFuture(admitted(1L)));

            runOnDuplicated(vertx, v -> {
                try (ContextHolder.Scope scope = holder.bind(TestValue.class, new TestValue("v-1"))) {
                    carrierService.publish(tx, entry);
                    ctx.verify(() -> {
                        DurableEncodeContext encodeContext = observed.get();
                        assertNotNull(encodeContext, "encoder must have been invoked");
                        assertTrue(
                                encodeContext.carrier().isPresent(),
                                "the outbox boundary must thread a real carrier into the encode context");
                        UUID persistedCarrierId = carrierIdCaptor.getValue();
                        assertEquals(
                                persistedCarrierId.toString(),
                                encodeContext.carrier().orElseThrow().carrierId(),
                                "the signed carrierId must equal the carrierId persisted via repository.insert");
                        assertEquals(
                                "outbox-relay",
                                encodeContext.carrier().orElseThrow().target().kind(),
                                "target kind must be the canonical outbox-relay string (F7a)");
                        assertEquals(
                                persistedCarrierId.toString(),
                                encodeContext.carrier().orElseThrow().target().address(),
                                "target address must equal the carrierId (both sides derive it identically)");
                    });
                    ctx.completeNow();
                } catch (Throwable t) {
                    ctx.failNow(t);
                }
            });
        }

        @Test
        @DisplayName("two publish calls generate distinct carrier ids")
        void publishGeneratesDistinctCarrierIdsPerCall() {
            ArgumentCaptor<UUID> carrierIdCaptor = forClass(UUID.class);
            when(repository.insert(any(), any(), carrierIdCaptor.capture(), any()))
                    .thenReturn(Future.succeededFuture(admitted(1L)));

            service.publish(tx, entry);
            service.publish(tx, entry);

            assertEquals(2, carrierIdCaptor.getAllValues().size());
            assertNotEquals(
                    carrierIdCaptor.getAllValues().get(0),
                    carrierIdCaptor.getAllValues().get(1),
                    "each publish call must allocate a fresh carrier id");
        }
    }
}
