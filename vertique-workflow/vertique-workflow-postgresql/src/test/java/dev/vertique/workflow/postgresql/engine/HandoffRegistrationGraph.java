// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.ElementsIntoSet;
import dagger.multibindings.IntoSet;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.services.ServiceContractContributor;
import dev.vertique.services.ServiceContractEntries;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * An application composed from the actual framework modules, as an application would compose them, over one migrated
 * database. It is built and started on demand so that a proof can seed rows, start the application and observe a
 * refusal at startup. Its service operations differ only in where the injected deadline sits: on the handler, on the
 * contract only, twice, or on a split contract and handler. The caller supplies the application's own destination
 * handlers, and decides whether the stack carries the operations that can take a deadline.
 */
final class HandoffRegistrationGraph implements AutoCloseable {

    /** The reserved destination type of the guarded route. */
    static final DestinationType RESERVED = DeadlineOutbox.DESTINATION_TYPE;

    /** Request payload of every operation. */
    record Req(String reference) {}

    /** Reply of every operation. */
    record Reply(String value) {}

    /** Operations that never take a deadline, or take it where the handler does not. */
    interface Guard {
        Future<Reply> plain(Req request);

        Future<Reply> contractOnly(Req request, DispatchDeadline deadline);

        Future<Reply> doubled(Req request);
    }

    /** Operations whose actual handler takes exactly one deadline. */
    interface Ready {
        Future<Reply> direct(Req request, DispatchDeadline deadline);

        Future<Reply> split(Req request);

        Future<Reply> both(Req request, DispatchDeadline deadline);
    }

    /** The service behind every operation; it only counts the calls it receives. */
    @Singleton
    static final class GuardService implements Guard, Ready {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger plainCalls = new AtomicInteger();

        @Inject
        GuardService() {}

        @Override
        public Future<Reply> plain(Req request) {
            calls.incrementAndGet();
            plainCalls.incrementAndGet();
            return Future.succeededFuture(new Reply("plain"));
        }

        @Override
        public Future<Reply> contractOnly(Req request, DispatchDeadline deadline) {
            return answer("contractOnly");
        }

        public Future<Reply> contractOnlyHandler(Req request) {
            return answer("contractOnly");
        }

        @Override
        public Future<Reply> doubled(Req request) {
            return answer("doubled");
        }

        public Future<Reply> doubledHandler(Req request, DispatchDeadline first, DispatchDeadline second) {
            return answer("doubled");
        }

        @Override
        public Future<Reply> direct(Req request, DispatchDeadline deadline) {
            return answer("direct");
        }

        @Override
        public Future<Reply> split(Req request) {
            return answer("split");
        }

        public Future<Reply> splitHandler(Req request, DispatchDeadline deadline) {
            return answer("split");
        }

        @Override
        public Future<Reply> both(Req request, DispatchDeadline deadline) {
            return answer("both");
        }

        public Future<Reply> bothHandler(Req request, DispatchDeadline deadline) {
            return answer("both");
        }

        private Future<Reply> answer(String value) {
            calls.incrementAndGet();
            return Future.succeededFuture(new Reply(value));
        }
    }

    /**
     * What the application brings: whether its stack carries the operations whose handler takes a deadline, and the
     * destination handlers the application contributes itself.
     */
    @Module
    static final class StackModule {
        private final boolean ready;
        private final Set<OutboxDestinationHandler> applicationHandlers;

        StackModule(boolean ready, Set<OutboxDestinationHandler> applicationHandlers) {
            this.ready = ready;
            this.applicationHandlers = Set.copyOf(applicationHandlers);
        }

        @Provides
        @ElementsIntoSet
        Set<OutboxDestinationHandler> applicationHandlers() {
            return applicationHandlers;
        }

        @Provides
        @IntoSet
        ServiceContractContributor guard(GuardService service) {
            return config -> List.of(ServiceContractEntries.deployable()
                    .contract(Guard.class)
                    .serviceInstance(service)
                    .name("guard")
                    .operation("plain")
                    .method(method(Guard.class, "plain", Req.class))
                    .payloadType(Req.class)
                    .returnType(Reply.class)
                    .param("payload", ParamSource.PAYLOAD, Req.class)
                    .done()
                    // The contract declares the deadline, the actual handler does not.
                    .operation("contractOnly")
                    .method(method(Guard.class, "contractOnly", Req.class, DispatchDeadline.class))
                    .handlerMethod(method(GuardService.class, "contractOnlyHandler", Req.class))
                    .payloadType(Req.class)
                    .returnType(Reply.class)
                    .param("payload", ParamSource.PAYLOAD, Req.class)
                    .param("deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .handlerParam("payload", ParamSource.PAYLOAD, Req.class)
                    .done()
                    // The actual handler declares the deadline twice.
                    .operation("doubled")
                    .method(method(Guard.class, "doubled", Req.class))
                    .handlerMethod(doubledHandler())
                    .payloadType(Req.class)
                    .returnType(Reply.class)
                    .param("payload", ParamSource.PAYLOAD, Req.class)
                    .handlerParam("payload", ParamSource.PAYLOAD, Req.class)
                    .handlerParam("first", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .handlerParam("second", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .done()
                    .deploymentOptions(config, "services", "guard")
                    .build());
        }

        @Provides
        @IntoSet
        ServiceContractContributor readyOperations(GuardService service) {
            if (!ready) return config -> List.of();
            return config -> List.of(ServiceContractEntries.deployable()
                    .contract(Ready.class)
                    .serviceInstance(service)
                    .name("ready")
                    // Contract and implementation are one method: the parameters are the handler's parameters.
                    .operation("direct")
                    .method(method(Ready.class, "direct", Req.class, DispatchDeadline.class))
                    .payloadType(Req.class)
                    .returnType(Reply.class)
                    .param("payload", ParamSource.PAYLOAD, Req.class)
                    .param("deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .done()
                    // A split contract: only the actual handler declares the deadline.
                    .operation("split")
                    .method(method(Ready.class, "split", Req.class))
                    .handlerMethod(method(GuardService.class, "splitHandler", Req.class, DispatchDeadline.class))
                    .payloadType(Req.class)
                    .returnType(Reply.class)
                    .param("payload", ParamSource.PAYLOAD, Req.class)
                    .handlerParam("payload", ParamSource.PAYLOAD, Req.class)
                    .handlerParam("deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .done()
                    // A split contract that declares the deadline on both sides.
                    .operation("both")
                    .method(method(Ready.class, "both", Req.class, DispatchDeadline.class))
                    .handlerMethod(method(GuardService.class, "bothHandler", Req.class, DispatchDeadline.class))
                    .payloadType(Req.class)
                    .returnType(Reply.class)
                    .param("payload", ParamSource.PAYLOAD, Req.class)
                    .param("deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .handlerParam("payload", ParamSource.PAYLOAD, Req.class)
                    .handlerParam("deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class)
                    .done()
                    .deploymentOptions(config, "services", "ready")
                    .build());
        }

        private static Method doubledHandler() {
            return method(
                    GuardService.class, "doubledHandler", Req.class, DispatchDeadline.class, DispatchDeadline.class);
        }

        private static Method method(Class<?> type, String name, Class<?>... parameters) {
            try {
                return type.getMethod(name, parameters);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("The fixture declares no method " + name, e);
            }
        }
    }

    /** The graph: the actual framework modules with the application's own contributions. */
    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                RelayGraph.Shared.class,
                RelayGraph.Infrastructure.class,
                StackModule.class,
                dev.vertique.workflow.migration.WorkflowMigrationModule.class,
                dev.vertique.correlation.CorrelationContextModule.class
            })
    interface ComponentGraph extends RelayGraph.Graph {
        GuardService guardService();

        Optional<OutboxOutcomeConsumer> outcomeConsumer();

        Set<OutboxDestinationHandler> destinationHandlers();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            Builder stack(StackModule module);

            ComponentGraph build();
        }
    }

    final Vertx vertx;
    final Pool pool;
    final ComponentGraph graph;
    private VertiqueApplicationHandle<?> application;

    /**
     * Builds the application without starting it.
     *
     * @param vertx   the Vert.x instance of the test
     * @param db      the migrated database
     * @param ready   whether the stack carries operations whose actual handler takes exactly one deadline
     * @param handlers the destination handlers the application contributes itself
     */
    HandoffRegistrationGraph(Vertx vertx, PostgresContainer db, boolean ready, Set<OutboxDestinationHandler> handlers) {
        this.vertx = vertx;
        PgConnectOptions options = RelayGraph.options(db);
        pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
        var config = RelayGraph.config(null);
        config.getJsonObject("inboxOutbox").getJsonObject("relay").put("backoffBaseDelayMs", 100);
        ComponentGraph built;
        try {
            built = DaggerHandoffRegistrationGraph_ComponentGraph.builder()
                    .vertxModule(new VertxModule(vertx, config))
                    .infrastructure(new RelayGraph.Infrastructure(pool, options))
                    .stack(new StackModule(ready, handlers))
                    .build();
        } catch (RuntimeException | Error e) {
            await(pool.close());
            throw e;
        }
        graph = built;
    }

    /**
     * Starts the application with its lifecycle, relay and executor.
     *
     * @return the failure that refused the start, or {@code null} when the application started
     */
    Throwable start() {
        try {
            application = RelayGraph.start(vertx, graph)
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(45, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while starting", e);
        } catch (TimeoutException e) {
            throw new AssertionError("The application neither started nor refused within 45 seconds", e);
        } catch (RuntimeException e) {
            return e;
        }
    }

    boolean started() {
        return application != null;
    }

    // --- Seeding ---

    /**
     * Writes one reserved entry through the actual outbox service, as the producer will, in its own transaction.
     *
     * @param target the target of the entry
     * @param label  distinguishes the entry
     * @return the entry id
     */
    long seedReserved(String target, String label) {
        String handle = UUID.randomUUID() + ":" + UUID.randomUUID();
        OutboxEntry entry = draft(RESERVED, target, label)
                .reply(new OutboxReplyControl(handle, false))
                .build();
        Instant cutoff =
                Instant.ofEpochSecond(longValue("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint") + 3600);
        DeadlineOutbox service = (DeadlineOutbox) graph.outboxService();
        return await(inTransaction(tx -> service.publishBefore(tx, entry, cutoff, Duration.ofMinutes(30))))
                .orElseThrow(() -> new AssertionError("The reserved entry " + label + " was not admitted"))
                .entryId();
    }

    /**
     * Writes one ordinary service entry, which the relay delivers to the operation {@code guard.plain}.
     *
     * @param label distinguishes the entry
     * @return the entry id
     */
    long seedOrdinary(String label) {
        OutboxEntry entry = draft(DestinationType.SERVICE, "guard.plain", label).build();
        return await(inTransaction(tx -> graph.outboxService().publish(tx, entry)))
                .entryId();
    }

    private static OutboxEntry.OutboxEntryBuilder draft(DestinationType type, String target, String label) {
        return OutboxEntry.builder()
                .aggregateType("WorkflowInstance")
                .aggregateId(label)
                .eventType("parcel.probe")
                .destinationType(type)
                .destination(target)
                .payload(Map.of("reference", label))
                .headers(Map.of("x-app", "1"))
                .scopeKey("tenant-a");
    }

    /** Runs the work in one transaction on a duplicated context with an ambient scope, as a producer would. */
    private <T> Future<T> inTransaction(Function<SqlConnection, Future<T>> work) {
        Promise<T> result = Promise.promise();
        ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        duplicate.runOnContext(ignored -> {
            ContextHolder.Scope ambient =
                    graph.contextHolder().bind(ScopeContext.class, new ScopeContext(new ScopeKey("acme")));
            try {
                pool.<T>withTransaction(connection -> {
                            try {
                                return work.apply(connection);
                            } catch (Throwable failure) {
                                return Future.failedFuture(failure);
                            }
                        })
                        .eventually(() -> {
                            ambient.close();
                            return Future.succeededFuture();
                        })
                        .onComplete(result);
            } catch (Throwable failure) {
                ambient.close();
                result.tryFail(failure);
            }
        });
        return result.future();
    }

    // --- Observing ---

    /** The stored row of an entry: what a claim or a settlement would have changed. */
    Row row(long id) {
        return await(pool.preparedQuery("SELECT state, claimed_by, claim_token, attempt, updated_at FROM outbox"
                                + " WHERE id = $1")
                        .execute(Tuple.of(id)))
                .iterator()
                .next();
    }

    long longValue(String sql) {
        return await(pool.query(sql).execute()).iterator().next().getLong(0);
    }

    /** Waits, bounded, until the condition holds; the condition is read, never slept through. */
    void until(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Timed out waiting for " + description);
    }

    static <T> T await(Future<T> future) {
        try {
            return future.toCompletionStage().toCompletableFuture().get(45, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Future failed", e);
        }
    }

    @Override
    public void close() {
        try {
            if (application != null) await(application.shutdown());
        } finally {
            await(pool.close());
        }
    }
}
