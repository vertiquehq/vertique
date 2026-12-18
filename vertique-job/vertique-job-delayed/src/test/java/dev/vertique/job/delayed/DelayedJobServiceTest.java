// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.delayed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dagger.BindsInstance;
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
import dev.vertique.core.exception.DurableEncodeRejectedException;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.exception.DataAccessException;
import dev.vertique.job.JobAttribution;
import dev.vertique.job.JobExecution;
import dev.vertique.job.JobRepository;
import dev.vertique.job.JobState;
import dev.vertique.job.JobType;
import dev.vertique.job.delayed.exception.DelayedJobPersistenceException;
import dev.vertique.job.postgresql.PgJobRepository;
import dev.vertique.security.PrincipalRef;
import dev.vertique.security.PrincipalType;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.PrincipalKey;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Tests for {@link DelayedJobService}: enqueue state logic, jobId generation, handler address
 * resolution, input validation, and transactional enqueue.
 */
@DisplayName("DelayedJobService")
@ExtendWith({MockitoExtension.class, VertxExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class DelayedJobServiceTest {

    @Mock
    JobRepository repository;

    @Mock
    PgJobRepository pgRepository;

    @Mock
    DelayedJobHandlerRegistrar registrar;

    /** Real event bus address that the registrar resolves for "my-handler". */
    private static final String HANDLER_ADDRESS = "test/my-svc/sendEmail";

    DelayedJobService service;

    /** Creates a no-op {@link DurableContextPropagator} with no encoders or decoders. */
    private static DurableContextPropagator noOpPropagator() {
        DefaultContextHolder holder = new DefaultContextHolder();
        return new DurableContextPropagator(
                new DurableContextMetadataRegistry(Set.of(), Set.of()), holder, new ContextScopeBinder(holder));
    }

    @BeforeEach
    void setUp() {
        // The registrar returns a real address map so address-resolution tests work without DB
        when(registrar.handlerAddresses())
                .thenReturn(Map.of(
                        "my-handler", HANDLER_ADDRESS,
                        "h", "test/svc/h",
                        "send-email", "test/svc/sendEmail"));
        service = new DelayedJobService(
                repository, pgRepository, registrar, noOpPropagator(), new DelayedJobExceptionMapper());
    }

    @Test
    void scopedEnqueueCapturesTheCallingUser() {
        var holder = mock(ContextHolder.class);
        var caller = mock(SecurityContext.class);
        when(caller.identity())
                .thenReturn(SecurityIdentity.user(new PrincipalRef(PrincipalType.USER, "operator", Map.of())));
        when(holder.current(SecurityContext.class)).thenReturn(Optional.of(caller));
        when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));
        service = new DelayedJobService(
                repository,
                pgRepository,
                registrar,
                noOpPropagator(),
                new DelayedJobExceptionMapper(),
                Optional.of(holder));

        service.scopedTo("acme")
                .enqueue(DelayedJob.builder().handler("my-handler").build());

        var captor = ArgumentCaptor.forClass(JobExecution.class);
        verify(repository).save(captor.capture());
        assertEquals(
                new JobAttribution(JobAttribution.Kind.ENQUEUE, new PrincipalKey(PrincipalType.USER, "operator"), null),
                captor.getValue().initiatedBy());
    }

    // --- Scope selection ---

    private static final ScopeContext ACME = new ScopeContext(new ScopeKey("acme"));

    /** Real context wiring, so the ambient scope is captured into durable metadata the way production does. */
    @Singleton
    @Component(modules = ContextRuntimeModule.class)
    interface ScopeGraph {
        ContextHolder holder();

        DelayedJobService service();

        @Component.Factory
        interface Factory {
            ScopeGraph create(
                    @BindsInstance JobRepository repository,
                    @BindsInstance PgJobRepository pgRepository,
                    @BindsInstance DelayedJobHandlerRegistrar registrar);
        }
    }

    private static Named<BiFunction<DelayedJobService, DelayedJob, Future<UUID>>> entryPoint(
            String name, BiFunction<DelayedJobService, DelayedJob, Future<UUID>> call) {
        return Named.of(name, call);
    }

    private static Named<UnaryOperator<DelayedJob.DelayedJobBuilder>> selection(
            String name, UnaryOperator<DelayedJob.DelayedJobBuilder> selection) {
        return Named.of(name, selection);
    }

    /**
     * Each row pairs an enqueue entry point and a scope selection with the scope that must be saved, or
     * {@code null} when the enqueue must be rejected, and with the key text a rejection must not repeat.
     */
    private static Stream<Arguments> scopeSelections() {
        return Stream.of(
                        entryPoint("enqueue", (svc, job) -> svc.enqueue(job)),
                        entryPoint("enqueuePremerged", (svc, job) -> svc.enqueuePremerged(job)))
                .flatMap(entryPoint -> Stream.of(
                        Arguments.of(entryPoint, selection("no scope", builder -> builder), "default", null),
                        Arguments.of(entryPoint, selection("default", b -> b.scopeKey("default")), "default", null),
                        Arguments.of(entryPoint, selection("acme", b -> b.scopeKey("acme")), "acme", null),
                        Arguments.of(entryPoint, selection("null", b -> b.scopeKey(null)), null, null),
                        Arguments.of(entryPoint, selection("blank", b -> b.scopeKey("   ")), null, "   "),
                        Arguments.of(
                                entryPoint,
                                selection("over-long", b -> b.scopeKey("x".repeat(256))),
                                null,
                                "x".repeat(256)),
                        Arguments.of(
                                entryPoint,
                                selection("control character", b -> b.scopeKey("bad\u0001key")),
                                null,
                                "bad\u0001key"),
                        Arguments.of(
                                entryPoint,
                                selection("format character", b -> b.scopeKey("bad\u200Bkey")),
                                null,
                                "bad\u200Bkey")));
    }

    @ParameterizedTest
    @MethodSource("scopeSelections")
    @DisplayName("enqueue saves the selected scope, defaults an omitted one, and rejects an invalid one")
    void enqueueSelectsScope(
            BiFunction<DelayedJobService, DelayedJob, Future<UUID>> entryPoint,
            UnaryOperator<DelayedJob.DelayedJobBuilder> selection,
            String expectedScope,
            String rejectedKeyText) {
        // Given: a service with a mock repository, and a job with the scope selection
        DelayedJob job =
                selection.apply(DelayedJob.builder().handler("my-handler")).build();
        if (expectedScope != null) {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));
        }

        // When: it is enqueued
        Future<UUID> result = entryPoint.apply(service, job);

        // Then: a valid selection is saved in that scope; an invalid one fails without a write or the key text
        if (expectedScope != null) {
            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertEquals(expectedScope, captor.getValue().scopeKey());
        } else {
            assertTrue(result.failed(), "an invalid scope key must give a failed future");
            assertInstanceOf(IllegalArgumentException.class, result.cause());
            verify(repository, never()).save(any());
            if (rejectedKeyText != null) {
                assertFalse(
                        String.valueOf(result.cause().getMessage()).contains(rejectedKeyText),
                        "the failure text must not repeat the key");
            }
        }
    }

    @Test
    @DisplayName("a scoped service replaces the scope a job selected")
    void scopedServiceReplacesTheJobScope() {
        // Given: a job selecting globex, on a service bound to acme
        DelayedJob job =
                DelayedJob.builder().handler("my-handler").scopeKey("globex").build();
        when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

        // When: it is enqueued
        service.scopedTo("acme").enqueue(job);

        // Then: the bound key wins
        ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
        verify(repository).save(captor.capture());
        assertEquals("acme", captor.getValue().scopeKey());
    }

    @Test
    @DisplayName("an ambient scope is captured in metadata but never selects the row scope")
    void ambientScopeDoesNotSelectRowScope(Vertx vertx, VertxTestContext ctx) {
        // Given: ScopeContext bound to acme, and a job with no selection and a job selecting globex
        ScopeGraph graph = DaggerDelayedJobServiceTest_ScopeGraph.factory().create(repository, pgRepository, registrar);
        List<JobExecution> rows = new CopyOnWriteArrayList<>();
        when(repository.save(any())).thenAnswer(invocation -> {
            JobExecution execution = invocation.getArgument(0);
            rows.add(execution);
            return Future.succeededFuture(execution.id());
        });
        DelayedJob unselected = DelayedJob.builder().handler("my-handler").build();
        DelayedJob selectingGlobex =
                DelayedJob.builder().handler("my-handler").scopeKey("globex").build();

        // When: each is enqueued under the bound scope
        enqueueUnderAmbientScope(vertx, graph, unselected)
                .compose(id -> enqueueUnderAmbientScope(vertx, graph, selectingGlobex))
                .onComplete(ctx.succeeding(id -> ctx.verify(() -> {
                    // Then: the rows hold default and globex, and the durable metadata holds acme in both
                    assertEquals(
                            List.of("default", "globex"),
                            rows.stream().map(JobExecution::scopeKey).toList());
                    JsonObject acmeBody = new JsonObject().put("scopeKey", "acme");
                    assertEquals(
                            List.of(acmeBody, acmeBody),
                            rows.stream()
                                    .map(row -> row.metadata().body("scope").orElseThrow())
                                    .toList());
                    ctx.completeNow();
                })));
    }

    /** Enqueues with {@link #ACME} bound on a duplicated Vert.x context, and closes the binding afterwards. */
    private static Future<UUID> enqueueUnderAmbientScope(Vertx vertx, ScopeGraph graph, DelayedJob job) {
        Promise<UUID> enqueued = Promise.promise();
        ContextInternal producer = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        producer.runOnContext(ignored -> {
            try (ContextHolder.Scope scope = graph.holder().bind(ScopeContext.class, ACME)) {
                graph.service().enqueue(job).onComplete(enqueued);
            } catch (Throwable failure) {
                enqueued.tryFail(failure);
            }
        });
        return enqueued.future();
    }

    @Nested
    @DisplayName("enqueue state")
    class EnqueueState {

        @Test
        @DisplayName("creates ENQUEUED state when runAt is null")
        void enqueuesWhenRunAtIsNull() {
            UUID savedId = UUID.randomUUID();
            when(repository.save(any())).thenReturn(Future.succeededFuture(savedId));

            DelayedJob job = DelayedJob.builder().handler("my-handler").build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertEquals(JobState.ENQUEUED, captor.getValue().state());
            assertEquals(
                    new JobAttribution(JobAttribution.Kind.ENQUEUE, null, null),
                    captor.getValue().initiatedBy());
        }

        @Test
        @DisplayName("creates ENQUEUED state when runAt is in the past")
        void enqueuesWhenRunAtIsInPast() {
            UUID savedId = UUID.randomUUID();
            when(repository.save(any())).thenReturn(Future.succeededFuture(savedId));

            DelayedJob job = DelayedJob.builder()
                    .handler("my-handler")
                    .runAt(Instant.now().minusSeconds(60))
                    .build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertEquals(JobState.ENQUEUED, captor.getValue().state());
        }

        @Test
        @DisplayName("creates ENQUEUED state when runAt is in the future (scheduled_at holds future time)")
        void enqueuesWhenRunAtIsInFuture() {
            UUID savedId = UUID.randomUUID();
            when(repository.save(any())).thenReturn(Future.succeededFuture(savedId));

            Instant future = Instant.now().plusSeconds(60);
            DelayedJob job =
                    DelayedJob.builder().handler("my-handler").runAt(future).build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            // Always ENQUEUED — claimNextJob filters by scheduled_at <= NOW()
            assertEquals(JobState.ENQUEUED, captor.getValue().state());
            // The future time is preserved in scheduledAt so the poller won't claim it early
            assertTrue(captor.getValue().scheduledAt().isAfter(Instant.now()), "scheduledAt should be in the future");
        }
    }

    @Nested
    @DisplayName("jobId generation")
    class JobIdGeneration {

        @Test
        @DisplayName("auto-generates jobId when not provided")
        void autoGeneratesJobId() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            DelayedJob job = DelayedJob.builder().handler("h").build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertNotNull(captor.getValue().jobId());
            assertTrue(captor.getValue().jobId().startsWith("delayed-"));
        }

        @Test
        @DisplayName("uses provided jobId when set")
        void usesProvidedJobId() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            DelayedJob job =
                    DelayedJob.builder().handler("h").jobId("my-stable-id").build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertEquals("my-stable-id", captor.getValue().jobId());
        }
    }

    @Nested
    @DisplayName("handler address resolution")
    class HandlerAddress {

        @Test
        @DisplayName("resolves handler name to real event bus address")
        void resolvesHandlerToRealAddress() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            DelayedJob job = DelayedJob.builder().handler("send-email").build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertEquals("test/svc/sendEmail", captor.getValue().handler());
        }

        @Test
        @DisplayName("sets job type to DELAYED")
        void setsJobTypeDelayed() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            DelayedJob job = DelayedJob.builder().handler("h").build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertEquals(JobType.DELAYED, captor.getValue().jobType());
        }

        @Test
        @DisplayName("sets attempt to 0 on first enqueue")
        void setsAttemptZero() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            DelayedJob job = DelayedJob.builder().handler("h").build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertEquals(0, captor.getValue().attemptNumber());
        }

        @Test
        @DisplayName("uses provided maxAttempts")
        void usesProvidedMaxAttempts() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            DelayedJob job = DelayedJob.builder().handler("h").maxAttempts(7).build();
            service.enqueue(job);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertEquals(7, captor.getValue().maxAttempts());
        }
    }

    @Nested
    @DisplayName("validation")
    class Validation {

        @Test
        @DisplayName("returns failed future for null handler")
        void failsOnNullHandler() {
            DelayedJob job = DelayedJob.builder().handler(null).build();
            Future<UUID> result = service.enqueue(job);
            assertTrue(result.failed());
            assertInstanceOf(IllegalArgumentException.class, result.cause());
        }

        @Test
        @DisplayName("returns failed future for handler with illegal characters")
        void failsOnIllegalHandlerChars() {
            // Simulate an unknown handler to confirm validation fires for invalid pattern
            DelayedJob job = DelayedJob.builder().handler("bad handler!").build();
            Future<UUID> result = service.enqueue(job);
            assertTrue(result.failed());
            assertInstanceOf(IllegalArgumentException.class, result.cause());
            assertTrue(result.cause().getMessage().contains("Invalid handler name"));
        }

        @Test
        @DisplayName("returns failed future for unknown handler")
        void failsOnUnknownHandler() {
            DelayedJob job = DelayedJob.builder().handler("unknown-handler").build();
            Future<UUID> result = service.enqueue(job);
            assertTrue(result.failed());
            assertInstanceOf(IllegalArgumentException.class, result.cause());
            assertTrue(result.cause().getMessage().contains("Unknown delayed job handler"));
        }

        @Test
        @DisplayName("returns failed future when maxAttempts is zero")
        void failsOnMaxAttemptsZero() {
            // maxAttempts=0 is only possible by explicit builder call (default is 3)
            DelayedJob job =
                    DelayedJob.builder().handler("my-handler").maxAttempts(0).build();
            Future<UUID> result = service.enqueue(job);
            assertTrue(result.failed());
            assertInstanceOf(IllegalArgumentException.class, result.cause());
            assertTrue(result.cause().getMessage().contains("maxAttempts must be between 1 and 1000"));
        }

        @Test
        @DisplayName("returns failed future when maxAttempts exceeds 1000")
        void failsOnMaxAttemptsOver1000() {
            DelayedJob job =
                    DelayedJob.builder().handler("my-handler").maxAttempts(1001).build();
            Future<UUID> result = service.enqueue(job);
            assertTrue(result.failed());
            assertInstanceOf(IllegalArgumentException.class, result.cause());
            assertTrue(result.cause().getMessage().contains("maxAttempts must be between 1 and 1000"));
        }

        @Test
        @DisplayName("accepts maxAttempts at boundary values 1 and 1000")
        void acceptsBoundaryMaxAttempts() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            DelayedJob jobMin = DelayedJob.builder().handler("h").maxAttempts(1).build();
            assertTrue(service.enqueue(jobMin).succeeded());

            DelayedJob jobMax =
                    DelayedJob.builder().handler("h").maxAttempts(1000).build();
            assertTrue(service.enqueue(jobMax).succeeded());
        }
    }

    @Nested
    @DisplayName("idempotency key")
    class IdempotencyKey {

        @Test
        @DisplayName("carries the key onto the stored execution through every enqueue variant")
        void carriesTheKeyThroughEveryVariant() {
            io.vertx.sqlclient.SqlClient client = org.mockito.Mockito.mock(io.vertx.sqlclient.SqlClient.class);
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));
            when(pgRepository.save(any(), any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));
            DelayedJob job =
                    DelayedJob.builder().handler("h").idempotencyKey("order-42").build();

            service.enqueue(job);
            service.enqueue(job, client);
            service.enqueuePremerged(job);
            service.enqueuePremerged(job, client);

            ArgumentCaptor<JobExecution> pool = ArgumentCaptor.forClass(JobExecution.class);
            ArgumentCaptor<JobExecution> tx = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository, org.mockito.Mockito.times(2)).save(pool.capture());
            verify(pgRepository, org.mockito.Mockito.times(2)).save(tx.capture(), any());
            java.util.stream.Stream.concat(pool.getAllValues().stream(), tx.getAllValues().stream())
                    .forEach(execution -> assertEquals("order-42", execution.idempotencyKey()));
        }

        @Test
        @DisplayName("completes with the id the repository returns for a held key")
        void returnsTheExistingExecutionId() {
            UUID existing = UUID.randomUUID();
            when(repository.save(any())).thenReturn(Future.succeededFuture(existing));

            Future<UUID> result = service.enqueue(
                    DelayedJob.builder().handler("h").idempotencyKey("k").build());

            assertEquals(existing, result.result());
        }

        @Test
        @DisplayName("stores no key when none is given")
        void noKeyByDefault() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            service.enqueue(DelayedJob.builder().handler("h").build());

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(repository).save(captor.capture());
            assertNull(captor.getValue().idempotencyKey());
        }

        @Test
        @DisplayName("rejects a blank key and a key over 255 characters without repeating the key")
        void rejectsInvalidKeys() {
            Future<UUID> blank = service.enqueue(
                    DelayedJob.builder().handler("h").idempotencyKey("  ").build());
            String tooLong = "secret-".concat("x".repeat(256));
            Future<UUID> overlong = service.enqueue(
                    DelayedJob.builder().handler("h").idempotencyKey(tooLong).build());

            assertInstanceOf(IllegalArgumentException.class, blank.cause());
            assertInstanceOf(IllegalArgumentException.class, overlong.cause());
            assertTrue(overlong.cause().getMessage().contains("255"));
            assertFalse(overlong.cause().getMessage().contains("secret-"));
            org.mockito.Mockito.verifyNoInteractions(repository);
        }

        @Test
        @DisplayName("accepts a key of exactly 255 characters")
        void acceptsBoundaryKey() {
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            Future<UUID> result = service.enqueue(DelayedJob.builder()
                    .handler("h")
                    .idempotencyKey("k".repeat(255))
                    .build());

            assertTrue(result.succeeded());
        }
    }

    @Nested
    @DisplayName("transactional enqueue")
    class TransactionalEnqueue {

        @Test
        @DisplayName("uses pgRepository with provided SqlClient")
        void usesPgRepositoryWithClient() {
            io.vertx.sqlclient.SqlClient client = org.mockito.Mockito.mock(io.vertx.sqlclient.SqlClient.class);
            UUID savedId = UUID.randomUUID();
            when(pgRepository.save(any(), any())).thenReturn(Future.succeededFuture(savedId));

            DelayedJob job = DelayedJob.builder().handler("h").build();
            service.enqueue(job, client);

            verify(pgRepository).save(any(JobExecution.class), any());
        }

        @Test
        @DisplayName("resolves handler to real address in transactional enqueue")
        void resolvesAddressInTransactionalEnqueue() {
            io.vertx.sqlclient.SqlClient client = org.mockito.Mockito.mock(io.vertx.sqlclient.SqlClient.class);
            when(pgRepository.save(any(), any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));

            DelayedJob job = DelayedJob.builder().handler("my-handler").build();
            service.enqueue(job, client);

            ArgumentCaptor<JobExecution> captor = ArgumentCaptor.forClass(JobExecution.class);
            verify(pgRepository).save(captor.capture(), any());
            assertEquals(HANDLER_ADDRESS, captor.getValue().handler());
        }

        @Test
        @DisplayName("returns failed future on unknown handler in transactional enqueue")
        void failsOnUnknownHandlerTransactional() {
            io.vertx.sqlclient.SqlClient client = org.mockito.Mockito.mock(io.vertx.sqlclient.SqlClient.class);
            DelayedJob job = DelayedJob.builder().handler("not-registered").build();
            Future<UUID> result = service.enqueue(job, client);
            assertTrue(result.failed());
            assertInstanceOf(IllegalArgumentException.class, result.cause());
        }
    }

    @Nested
    @DisplayName("persistence exception wrapping")
    class PersistenceExceptionWrapping {

        @Test
        @DisplayName("DataAccessException from repository is wrapped as DelayedJobPersistenceException")
        void dataAccessExceptionIsWrapped() {
            DataAccessException dbFailure = new DataAccessException("raw db detail", new RuntimeException("sql cause"));
            when(repository.save(any())).thenReturn(Future.failedFuture(dbFailure));

            DelayedJob job = DelayedJob.builder().handler("my-handler").build();
            Future<UUID> result = service.enqueue(job);

            assertTrue(result.failed());
            assertInstanceOf(DelayedJobPersistenceException.class, result.cause());
            // The original DataAccessException must be the cause (cause chain preserved)
            assertInstanceOf(DataAccessException.class, result.cause().getCause());
        }
    }

    /**
     * Doomed-expiry fire-time threading: verifies that {@code toExecution}
     * threads {@link DelayedJob#runAt()} (or "now" when unset) into the encode context's
     * {@link DurableEncodeContext#fireTime()}, and that a
     * {@link DurableEncodeRejectedException} thrown by a durable-context encoder — the exact shape
     * {@code IdentitySnapshotDurableEncoder} throws under its FAIL policy when the row is doomed to
     * expire before it fires — surfaces from {@link DelayedJobService#enqueue} as a failed
     * {@link Future}, never as an uncaught exception. A fake in-module encoder stands in for
     * {@code IdentitySnapshotDurableEncoder} so this proof does not require a cross-module test
     * dependency on {@code vertique-security-runtime} (see the {@code IDENTITY_SNAPSHOT_NAMESPACE}
     * javadoc on {@link DelayedJobService}).
     */
    @Nested
    @DisplayName("doomed-expiry fire-time threading")
    class DoomedExpiryFireTimeThreading {

        /** Minimal {@link ContextValue} test double bound to trigger {@link #propagatorWithFakeEncoder}. */
        private static final class FakeCtx implements ContextValue {}

        /**
         * Runs the given task on a duplicated Vert.x context so the holder accepts writes.
         *
         * @param vertx the Vert.x instance
         * @param task  the task to run on the duplicated context
         */
        private static void runOnDuplicated(Vertx vertx, Handler<Void> task) {
            ContextInternal dup = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
            dup.runOnContext(task);
        }

        /**
         * Builds a {@link DurableContextPropagator} wired with a single fake encoder for
         * {@link FakeCtx} that records the {@link DurableEncodeContext} it observes and, when
         * {@code rejecting} is {@code true}, throws {@link DurableEncodeRejectedException} — standing
         * in for {@code IdentitySnapshotDurableEncoder}'s doomed-expiry rejection.
         *
         * @param holder    the context holder the fake value is bound into and the propagator reads
         *                  from
         * @param observed  captures the last {@link DurableEncodeContext} the fake encoder observed
         * @param rejecting when {@code true}, the fake encoder throws
         *                  {@link DurableEncodeRejectedException} instead of encoding
         * @return the wired propagator
         */
        private static DurableContextPropagator propagatorWithFakeEncoder(
                DefaultContextHolder holder, AtomicReference<DurableEncodeContext> observed, boolean rejecting) {
            DurableContextMetadataEncoder<FakeCtx> fakeEncoder = new DurableContextMetadataEncoder<>() {
                @Override
                public Class<FakeCtx> type() {
                    return FakeCtx.class;
                }

                @Override
                public String namespace() {
                    return "fake-ns";
                }

                @Override
                public DurableMetadata encode(FakeCtx value, DurableEncodeContext context) {
                    observed.set(context);
                    if (rejecting) {
                        throw new DurableEncodeRejectedException(
                                "fake encoder rejects — models the doomed-expiry FAIL policy");
                    }
                    return DurableMetadata.of("fake-ns", new JsonObject().put("v", "x"));
                }
            };
            DurableContextMetadataRegistry registry = new DurableContextMetadataRegistry(Set.of(fakeEncoder), Set.of());
            return new DurableContextPropagator(registry, holder, new ContextScopeBinder(holder));
        }

        @Test
        @DisplayName("enqueue threads runAt as the encode context's fireTime")
        void enqueueThreadsRunAtAsFireTime(Vertx vertx, VertxTestContext ctx) {
            DefaultContextHolder holder = new DefaultContextHolder();
            AtomicReference<DurableEncodeContext> observed = new AtomicReference<>();
            DurableContextPropagator propagator = propagatorWithFakeEncoder(holder, observed, false);
            DelayedJobService svc = new DelayedJobService(
                    repository, pgRepository, registrar, propagator, new DelayedJobExceptionMapper());
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));
            Instant runAt = Instant.now().plusSeconds(120);
            DelayedJob job =
                    DelayedJob.builder().handler("my-handler").runAt(runAt).build();

            runOnDuplicated(vertx, v -> {
                try (ContextHolder.Scope scope = holder.bind(FakeCtx.class, new FakeCtx())) {
                    svc.enqueue(job);
                    assertNotNull(observed.get(), "the fake encoder must have been invoked");
                    assertEquals(
                            runAt,
                            observed.get().fireTime().orElseThrow(),
                            "the encode context's fireTime must equal the job's runAt");
                    ctx.completeNow();
                } catch (Throwable t) {
                    ctx.failNow(t);
                }
            });
        }

        @Test
        @DisplayName("enqueue with no runAt threads an approximately-now fireTime")
        void enqueueWithNoRunAtThreadsApproxNowFireTime(Vertx vertx, VertxTestContext ctx) {
            DefaultContextHolder holder = new DefaultContextHolder();
            AtomicReference<DurableEncodeContext> observed = new AtomicReference<>();
            DurableContextPropagator propagator = propagatorWithFakeEncoder(holder, observed, false);
            DelayedJobService svc = new DelayedJobService(
                    repository, pgRepository, registrar, propagator, new DelayedJobExceptionMapper());
            when(repository.save(any())).thenReturn(Future.succeededFuture(UUID.randomUUID()));
            DelayedJob job = DelayedJob.builder().handler("my-handler").build();

            runOnDuplicated(vertx, v -> {
                try (ContextHolder.Scope scope = holder.bind(FakeCtx.class, new FakeCtx())) {
                    Instant before = Instant.now();
                    svc.enqueue(job);
                    Instant after = Instant.now();
                    assertNotNull(observed.get(), "the fake encoder must have been invoked");
                    Instant fireTime = observed.get().fireTime().orElseThrow();
                    assertTrue(
                            !fireTime.isBefore(before) && !fireTime.isAfter(after),
                            "an unset runAt must thread an approximately-now fireTime, got " + fireTime);
                    ctx.completeNow();
                } catch (Throwable t) {
                    ctx.failNow(t);
                }
            });
        }

        @Test
        @DisplayName("enqueue surfaces a DurableEncodeRejectedException from the encode path as a failed future, "
                + "not an uncaught exception")
        void enqueueSurfacesDurableEncodeRejectedExceptionAsFailedFuture(Vertx vertx, VertxTestContext ctx) {
            DefaultContextHolder holder = new DefaultContextHolder();
            AtomicReference<DurableEncodeContext> observed = new AtomicReference<>();
            DurableContextPropagator propagator = propagatorWithFakeEncoder(holder, observed, true);
            DelayedJobService svc = new DelayedJobService(
                    repository, pgRepository, registrar, propagator, new DelayedJobExceptionMapper());
            DelayedJob job = DelayedJob.builder().handler("my-handler").build();

            runOnDuplicated(vertx, v -> {
                try (ContextHolder.Scope scope = holder.bind(FakeCtx.class, new FakeCtx())) {
                    Future<UUID> result = svc.enqueue(job);
                    assertTrue(result.failed(), "an encode-path rejection must surface as a failed Future");
                    assertInstanceOf(DurableEncodeRejectedException.class, result.cause());
                    ctx.completeNow();
                } catch (Throwable t) {
                    ctx.failNow(t);
                }
            });
        }

        @Test
        @DisplayName("enqueue(job, client) surfaces a DurableEncodeRejectedException from the encode path as a "
                + "failed future, not an uncaught exception")
        void enqueueTransactionalSurfacesDurableEncodeRejectedExceptionAsFailedFuture(
                Vertx vertx, VertxTestContext ctx) {
            DefaultContextHolder holder = new DefaultContextHolder();
            AtomicReference<DurableEncodeContext> observed = new AtomicReference<>();
            DurableContextPropagator propagator = propagatorWithFakeEncoder(holder, observed, true);
            DelayedJobService svc = new DelayedJobService(
                    repository, pgRepository, registrar, propagator, new DelayedJobExceptionMapper());
            io.vertx.sqlclient.SqlClient client = org.mockito.Mockito.mock(io.vertx.sqlclient.SqlClient.class);
            DelayedJob job = DelayedJob.builder().handler("my-handler").build();

            runOnDuplicated(vertx, v -> {
                try (ContextHolder.Scope scope = holder.bind(FakeCtx.class, new FakeCtx())) {
                    Future<UUID> result = svc.enqueue(job, client);
                    assertTrue(result.failed(), "an encode-path rejection must surface as a failed Future");
                    assertInstanceOf(DurableEncodeRejectedException.class, result.cause());
                    ctx.completeNow();
                } catch (Throwable t) {
                    ctx.failNow(t);
                }
            });
        }
    }
}
