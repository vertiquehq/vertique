// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.HandoffRegistrationGraph.await;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DeadlineHandler;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.assertj.core.api.SoftAssertions;

/**
 * An application's own destination, with its own contributed claim scope, beside the framework's reserved handler.
 *
 * <p>The relay claims a row of the custom destination and an ordinary service row while the reserved handler is
 * installed. The custom row is delivered by its scoped handler and the service row by the ordinary service handler,
 * and neither row is touched by the permission path of the reserved type. The proof sees that on the database: both
 * rows are delivered while every lock the permission path needs, on the workflow instances and on the reply waits, is
 * held by the test, and neither row ever carried a claim generation or a skip reason. A reserved row written under the
 * same lock, as a control, is the one that waits for it, which shows the lock bites.
 */
final class RecoveryDestinationChecks {

    private static final DestinationType CUSTOM = DestinationType.of("RECOVERY_CUSTOM");
    private static final String CUSTOM_TARGET = "custom.recovery";
    private static final String OUT_OF_SCOPE_TARGET = "custom.elsewhere";

    private RecoveryDestinationChecks() {}

    /** An application's destination handler: it claims one target and records every envelope it is given. */
    private static final class CustomDestination implements OutboxDestinationHandler {
        final List<Long> delivered = new CopyOnWriteArrayList<>();

        @Override
        public DestinationType destinationType() {
            return CUSTOM;
        }

        @Override
        public ClaimScope claimScope() {
            return ClaimScope.destinations(() -> Set.of(CUSTOM_TARGET));
        }

        @Override
        public Future<OutboxPublishResult> publish(OutboxEnvelope envelope) {
            delivered.add(envelope.entryId());
            return Future.succeededFuture(OutboxPublishResult.success());
        }
    }

    /**
     * Runs the delivery case.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void deliverCustomDestination(Vertx vertx, PostgresContainer db) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        CustomDestination custom = new CustomDestination();
        try (HandoffRegistrationGraph app = new HandoffRegistrationGraph(vertx, db, true, Set.of(custom))) {
            // Given the framework's reserved handler is installed beside the custom and the ordinary service handlers
            Throwable failure = app.start();
            softly.assertThat(failure)
                    .as("custom destination: the application starts")
                    .isNull();
            Set<OutboxDestinationHandler> handlers = app.graph.destinationHandlers();
            softly.assertThat(handlers.stream().filter(DeadlineHandler.class::isInstance))
                    .as("custom destination: the framework's reserved handler is installed")
                    .hasSize(1);
            softly.assertThat(ParcelFixture.describe(handlers))
                    .as("custom destination: the custom scope is the one it contributed")
                    .contains("RECOVERY_CUSTOM -> destinations [" + CUSTOM_TARGET + "]");

            // And the locks the permission path needs are held, so that only a row on that path can wait
            try (Lock lock = new Lock(db)) {
                // When a custom row, an ordinary service row, one out of the custom scope and a reserved control are
                // eligible
                long customRow = seedCustom(app, CUSTOM_TARGET, "custom");
                long serviceRow = app.seedOrdinary("service");
                long elsewhere = seedCustom(app, OUT_OF_SCOPE_TARGET, "elsewhere");
                long reservedControl = app.seedReserved("ready.direct", "reserved-control");
                app.until(
                        "both deliverable rows to be delivered",
                        () -> "PUBLISHED".equals(state(app, customRow)) && "PUBLISHED".equals(state(app, serviceRow)));
                app.until("the reserved control to wait for the lock", () -> waitingForLock(app, lock) > 0);

                // Then each row was delivered by its own handler, with no permission transaction and no skip
                softly.assertThat(custom.delivered)
                        .as("custom destination: the scoped handler delivered the custom row once")
                        .containsExactly(customRow);
                softly.assertThat(app.graph.guardService().plainCalls.get())
                        .as("custom destination: the ordinary handler delivered the service row once")
                        .isEqualTo(1);
                softly.assertThat(app.graph.guardService().calls.get())
                        .as(
                                "custom destination: only the ordinary row reached a service, the reserved control reached none")
                        .isEqualTo(1);
                for (long id : List.of(customRow, serviceRow)) {
                    Row row = detail(app, id);
                    softly.assertThat(List.of(
                                    String.valueOf(row.getValue("skip_reason")),
                                    String.valueOf(row.getValue("claim_token")),
                                    String.valueOf(row.getValue("admitted_at")),
                                    String.valueOf(row.getValue("expires_at")),
                                    String.valueOf(row.getValue("deadline_at")),
                                    String.valueOf(row.getInteger("attempt"))))
                            .as("custom destination: row %d never took the reserved path", id)
                            .containsExactly("null", "null", "null", "null", "null", "0");
                }
                softly.assertThat(waitingForLock(app, lock))
                        .as("custom destination: only the reserved control waits for the lock of the test")
                        .isEqualTo(1);
                softly.assertThat(state(app, reservedControl))
                        .as("custom destination: the reserved control has not been settled")
                        .isIn("PROCESSING", "PENDING");
                softly.assertThat(state(app, elsewhere))
                        .as("custom destination: a row outside the contributed scope is not claimed")
                        .isEqualTo("PENDING");
                softly.assertThat(custom.delivered)
                        .as("custom destination: nothing outside the scope was given to the handler")
                        .doesNotContain(elsewhere);
            }
        }
        softly.assertAll();
    }

    // --- Rows ---

    private static String state(HandoffRegistrationGraph app, long id) {
        return detail(app, id).getString("state");
    }

    private static Row detail(HandoffRegistrationGraph app, long id) {
        return await(app.pool
                        .preparedQuery("SELECT state, attempt, skip_reason, claim_token, admitted_at, expires_at,"
                                + " deadline_at FROM outbox WHERE id = $1")
                        .execute(Tuple.of(id)))
                .iterator()
                .next();
    }

    /** Backends of this database that wait for a lock the test holds on the tables of the permission path. */
    private static long waitingForLock(HandoffRegistrationGraph app, Lock lock) {
        return app.longValue("SELECT count(DISTINCT a.pid) FROM pg_stat_activity a"
                + " JOIN pg_locks l ON l.pid = a.pid AND NOT l.granted AND l.locktype = 'relation'"
                + " WHERE a.datname = current_database()"
                + " AND " + lock.pid + " = ANY (pg_blocking_pids(a.pid))"
                + " AND l.relation IN ('workflow_instances'::regclass, 'workflow_signal_waits'::regclass)");
    }

    /** Writes one row of the custom destination through the actual outbox service, as an application would. */
    private static long seedCustom(HandoffRegistrationGraph app, String target, String label) {
        OutboxEntry entry = OutboxEntry.builder()
                .aggregateType("Custom")
                .aggregateId(label)
                .eventType("custom.event")
                .destinationType(CUSTOM)
                .destination(target)
                .payload(Map.of("label", label))
                .headers(Map.of("x-app", "1"))
                .scopeKey("tenant-a")
                .build();
        return await(inTransaction(app, tx -> app.graph.outboxService().publish(tx, entry)))
                .entryId();
    }

    private static <T> Future<T> inTransaction(HandoffRegistrationGraph app, Function<SqlConnection, Future<T>> work) {
        return inTransaction(app.vertx, app.graph.contextHolder(), app.pool, work);
    }

    /** Runs the work in one transaction on a duplicated context with an ambient scope, as a producer would. */
    static <T> Future<T> inTransaction(
            Vertx vertx, ContextHolder holder, Pool pool, Function<SqlConnection, Future<T>> work) {
        Promise<T> result = Promise.promise();
        ContextInternal duplicate = ((ContextInternal) vertx.getOrCreateContext()).duplicate();
        duplicate.runOnContext(ignored -> {
            ContextHolder.Scope ambient = holder.bind(ScopeContext.class, new ScopeContext(new ScopeKey("acme")));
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

    /** Both tables the permission path locks, held exclusively in a transaction of the test until it is closed. */
    private static final class Lock implements AutoCloseable {
        private final java.sql.Connection connection;
        private final int pid;

        Lock(PostgresContainer db) throws java.sql.SQLException {
            connection = ParcelFixture.connect(db);
            connection.setAutoCommit(false);
            try (java.sql.Statement statement = connection.createStatement()) {
                statement.execute("LOCK TABLE workflow_instances, workflow_signal_waits IN ACCESS EXCLUSIVE MODE");
                try (java.sql.ResultSet own = statement.executeQuery("SELECT pg_backend_pid()")) {
                    own.next();
                    pid = own.getInt(1);
                }
            }
        }

        @Override
        public void close() throws java.sql.SQLException {
            try {
                connection.rollback();
            } finally {
                connection.close();
            }
        }
    }
}
