// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.DeadlineConsumer;
import dev.vertique.inboxoutbox.DeadlineHandler;
import dev.vertique.inboxoutbox.DeadlineResult;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Row;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Proves, on the application's actual Dagger composition and startup, which handler the relay registers for the
 * reserved destination type. The framework's handler registers only on a stack that can authorize a deadline and only
 * for the operations whose actual handler takes exactly one deadline; a deadline handler the application supplies is
 * refused at startup, alone or beside the framework's, before any claim; and the ordinary service scope is the same
 * with or without the framework's handler.
 *
 * <p>Every scenario runs even when an earlier one fails, so that one run reports each outcome; the failures are
 * reported together.
 */
final class HandoffRegistrationChecks {

    /** The destination type an ordinary relay claims, with the targets every stack has whatever its operations. */
    private static final String SERVICE_PREFIX = "SERVICE -> destinations [billing.charge, guard.contractOnly,"
            + " guard.doubled, guard.plain, inboxoutbox.outbox-maintenance.cleanup,"
            + " inboxoutbox.outbox-maintenance.recoverStaleLeases, ";

    /** What the ordinary service scope lists on a stack whose operations never take a deadline. */
    private static final String ORDINARY_STACK_SERVICE = SERVICE_PREFIX + "workflow.signals.post]";

    /** What the ordinary service scope lists on a stack that also has operations taking a deadline. */
    private static final String READY_STACK_SERVICE =
            SERVICE_PREFIX + "ready.both, ready.direct, ready.split, workflow.signals.post]";

    /** What the reserved scope lists: the operations whose actual handler takes exactly one deadline, and no more. */
    private static final String RESERVED_SCOPE =
            "WF_DEADLINE_V1 -> destinations [ready.both, ready.direct, ready.split]";

    private HandoffRegistrationChecks() {}

    /**
     * Runs the registration scenarios.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated database
     * @throws Exception when a scenario cannot be set up
     */
    static void refuseApplicationDeadlineHandler(Vertx vertx, PostgresContainer db) throws Exception {
        List<String> failures = new ArrayList<>();
        try {
            run(failures, db, "ordinary stack registers no deadline handler", () -> registerNothing(vertx, db));
            run(failures, db, "lone application deadline handler is refused", () -> refuseLone(vertx, db));
            run(failures, db, "duplicate of the framework handler is refused", () -> refuseDuplicate(vertx, db));
            run(failures, db, "framework handler alone registers ready operations", () -> registerOnly(vertx, db));
        } finally {
            ParcelFixture.clearLeftoverRows(db);
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(
                    failures.size() + " registration scenario(s) failed:\n\n" + String.join("\n\n", failures));
        }
    }

    private static void run(List<String> failures, PostgresContainer db, String scenario, Scenario body)
            throws Exception {
        ParcelFixture.clearLeftoverRows(db);
        try {
            body.run();
        } catch (AssertionError failure) {
            failures.add("[" + scenario + "] " + failure.getMessage());
        } catch (Exception | Error unexpected) {
            failures.forEach(earlier -> unexpected.addSuppressed(new AssertionError(earlier)));
            throw unexpected;
        }
    }

    // --- A stack with no operation that takes a deadline ---

    private static void registerNothing(Vertx vertx, PostgresContainer db) {
        try (HandoffRegistrationGraph app = new HandoffRegistrationGraph(vertx, db, false, Set.of())) {
            requireDeadlineCapability(app);

            Throwable failure = app.start();

            assertThat(failure).as("a stack of ordinary operations starts").isNull();
            assertThat(ParcelFixture.describe(app.graph.destinationHandlers()))
                    .as("no deadline operation, so no handler for the reserved type")
                    .containsExactly(ORDINARY_STACK_SERVICE);
        }
    }

    // --- A lone application handler ---

    private static void refuseLone(Vertx vertx, PostgresContainer db) {
        ApplicationDeadlineHandler application = new ApplicationDeadlineHandler();
        try (HandoffRegistrationGraph app = new HandoffRegistrationGraph(vertx, db, false, Set.of(application))) {
            requireDeadlineCapability(app);
            long entry = app.seedReserved("guard.plain", "lone");
            Row seeded = app.row(entry);

            Throwable failure = app.start();

            if (failure == null) {
                throw new AssertionError("A lone application DeadlineHandler registered for the reserved type: the"
                        + " application started and its handler received " + claimsWithin(app, application)
                        + " claim(s); startup must be refused before any claim");
            }
            requireReservedHandlerRefusal(failure);
            requireNoClaim(app, application, entry, seeded);
        }
    }

    // --- An application handler beside the framework's ---

    private static void refuseDuplicate(Vertx vertx, PostgresContainer db) {
        ApplicationDeadlineHandler application = new ApplicationDeadlineHandler();
        try (HandoffRegistrationGraph app = new HandoffRegistrationGraph(vertx, db, true, Set.of(application))) {
            requireDeadlineCapability(app);
            long entry = app.seedReserved("ready.split", "duplicate");
            Row seeded = app.row(entry);

            Throwable failure = app.start();

            if (failure == null) {
                throw new AssertionError("An application DeadlineHandler registered beside the framework's: the"
                        + " application started and its handler received " + claimsWithin(app, application)
                        + " claim(s); startup must be refused before any claim");
            }
            requireReservedHandlerRefusal(failure);
            requireNoClaim(app, application, entry, seeded);
        }
    }

    // --- The framework's handler alone ---

    private static void registerOnly(Vertx vertx, PostgresContainer db) {
        try (HandoffRegistrationGraph app = new HandoffRegistrationGraph(vertx, db, true, Set.of())) {
            requireDeadlineCapability(app);

            Throwable failure = app.start();

            assertThat(failure).as("the framework's own handler starts").isNull();
            Set<OutboxDestinationHandler> handlers = app.graph.destinationHandlers();
            List<String> described = ParcelFixture.describe(handlers);
            assertThat(described)
                    .as("the ordinary scope is unchanged and the reserved scope holds exactly the ready operations")
                    .containsExactly(READY_STACK_SERVICE, RESERVED_SCOPE);
            assertThat(handlers.stream().filter(DeadlineHandler.class::isInstance))
                    .as("one deadline handler, the framework's")
                    .hasSize(1);

            // Given: reserved rows for operations that are not ready, written before an ordinary row the relay
            // delivers; the ordinary row is the barrier that shows the relay claimed after they were written.
            Map<String, Long> unready = new LinkedHashMap<>();
            for (String target : List.of("guard.plain", "guard.contractOnly", "guard.doubled", "billing.charge")) {
                unready.put(target, app.seedReserved(target, "unready-" + target));
            }
            Map<String, Row> seeded = new LinkedHashMap<>();
            unready.forEach((target, id) -> seeded.put(target, app.row(id)));
            long barrier = app.seedOrdinary("barrier");

            // When: the relay has delivered the barrier
            app.until("the relay to deliver the ordinary row", () -> "PUBLISHED"
                    .equals(app.row(barrier).getString("state")));

            // Then: no reserved row of an operation that is not ready was claimed, and no service was called for one
            unready.forEach((target, id) -> {
                Row row = app.row(id);
                assertThat(List.of(
                                row.getString("state"),
                                String.valueOf(row.getValue("claimed_by")),
                                String.valueOf(row.getValue("claim_generation")),
                                String.valueOf(row.getInteger("attempt")),
                                String.valueOf(row.getValue("updated_at"))))
                        .as("the untouched reserved row of %s", target)
                        .containsExactly(
                                "PENDING",
                                "null",
                                "null",
                                "0",
                                String.valueOf(seeded.get(target).getValue("updated_at")));
            });
            assertThat(app.graph.guardService().calls.get())
                    .as("only the ordinary row reached a service")
                    .isEqualTo(1);
            assertThat(app.graph.guardService().plainCalls.get()).isEqualTo(1);
            assertThat(ParcelFixture.describe(app.graph.destinationHandlers()))
                    .as("registration did not change while the relay ran")
                    .containsExactly(READY_STACK_SERVICE, RESERVED_SCOPE);
        }
    }

    // --- Shared ---

    /** The stack can authorize a deadline: its outcome consumer takes one. Without it no handler could register. */
    private static void requireDeadlineCapability(HandoffRegistrationGraph app) {
        assertThat(app.graph.outcomeConsumer())
                .as("the framework's outcome consumer")
                .containsInstanceOf(DeadlineConsumer.class);
    }

    /** A deployment or database failure unrelated to the reserved handler must fail the test. */
    private static void requireReservedHandlerRefusal(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null
                    && message.contains("WF_DEADLINE_V1")
                    && message.toLowerCase(java.util.Locale.ROOT).contains("handler")) {
                return;
            }
        }
        throw new AssertionError("Startup failed for a reason unrelated to the reserved handler", failure);
    }

    /** Startup was refused: nothing was claimed, delivered or written for the reserved entry. */
    private static void requireNoClaim(
            HandoffRegistrationGraph app, ApplicationDeadlineHandler application, long entry, Row seeded) {
        assertThat(app.started()).as("the refused application does not run").isFalse();
        assertThat(application.claims)
                .as("claims the application handler received")
                .isEmpty();
        assertThat(app.graph.guardService().calls.get())
                .as("service calls before any claim")
                .isZero();
        Row row = app.row(entry);
        assertThat(List.of(
                        row.getString("state"),
                        String.valueOf(row.getValue("claimed_by")),
                        String.valueOf(row.getValue("claim_generation")),
                        String.valueOf(row.getInteger("attempt")),
                        String.valueOf(row.getValue("updated_at"))))
                .as("the reserved row stays as written")
                .containsExactly("PENDING", "null", "null", "0", String.valueOf(seeded.getValue("updated_at")));
    }

    /** How many claims the handler received, waiting a bounded time for the first; for the failure report only. */
    private static int claimsWithin(HandoffRegistrationGraph app, ApplicationDeadlineHandler application) {
        try {
            app.until("a claim of the application handler", () -> !application.claims.isEmpty());
        } catch (AssertionError none) {
            // No claim arrived; the report states the count it has.
        }
        return application.claims.size();
    }

    /** One scenario. */
    private interface Scenario {
        void run() throws Exception;
    }

    /** A deadline handler an application supplies itself; it records every claim it is handed. */
    private static final class ApplicationDeadlineHandler implements DeadlineHandler {
        final List<Long> claims = new CopyOnWriteArrayList<>();

        @Override
        public ClaimScope claimScope() {
            return ClaimScope.all();
        }

        @Override
        public Future<DeadlineResult> publishClaimed(OutboxEnvelope envelope, DeadlineClaim claim) {
            claims.add(claim.entryId());
            return Future.succeededFuture(new DeadlineResult.Lost());
        }
    }
}
