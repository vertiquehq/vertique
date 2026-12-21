// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.HandoffRegistrationGraph.await;

import dagger.Component;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DeadlineClaim;
import dev.vertique.inboxoutbox.DeadlineHandler;
import dev.vertique.inboxoutbox.DeadlineOutbox;
import dev.vertique.inboxoutbox.DeadlineResult;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEntryState;
import dev.vertique.inboxoutbox.OutboxEnvelope;
import dev.vertique.inboxoutbox.OutboxPublishResult;
import dev.vertique.services.ServiceTargetResolver;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.plan.WorkflowPlan;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.RegisteredWorkflowDefinition;
import dev.vertique.workflow.registry.store.DefinitionKey;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import dev.vertique.workflow.services.compose.WorkflowOutboxComposeValidator;
import dev.vertique.workflow.types.DefaultWorkflowTypeNames;
import dev.vertique.workflow.types.WorkflowTypeNames;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import jakarta.inject.Singleton;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.assertj.core.api.SoftAssertions;

/**
 * The upgrade and the rollback of a fleet that delivers bounded calls: what an older relay can and cannot do against the
 * new schema, what a rollout guards before a bounded definition is active, and what a rollback is refused while work
 * remains.
 *
 * <p>The older relay is the one the product released before deadline delivery. Its claim statement is run here
 * word for word, from a database session of a role of its own, against the migrated schema, with the claim scope that
 * relay registered: the type {@code SERVICE} and the targets of the node. The cases are
 *
 * <ul>
 *   <li>the older relay claims the ordinary rows it always did and never a guarded row, an incompatible writer cannot
 *       store a guarded row or turn one into another, ordinary rows written by the older writer and settled by the older
 *       relay come out unchanged, and after the cutover a writer role without grants and without sessions cannot write
 *       while the upgraded writer role does;
 *   <li>a redriven guarded row keeps its times: redriven in time it is delivered once, redriven after its cutoff it is
 *       skipped and never sent;
 *   <li>an application's deadline handler is refused at startup, alone or beside the framework's, as is any other
 *       handler of the reserved type;
 *   <li>a stack whose handlers lack the framework's reserved handler refuses a bounded definition and keeps ordinary
 *       ones;
 *   <li>a rollback is refused while pinned visits, actionable rows, timers and reply commands remain: the older stack
 *       does not start, rows cannot be replayed as ordinary rows, and nothing the work holds is changed.
 * </ul>
 */
final class RecoveryRolloutChecks {

    private static final String LEGACY_ROLE = "recovery_legacy_writer";
    private static final String UPGRADED_ROLE = "recovery_upgraded_writer";
    private static final String PASSWORD = "recovery-role-password";

    private static final Duration AMPLE = Duration.ofHours(1);

    /**
     * The claim statement released before deadline delivery, word for word: the prefix, the destination predicate of a
     * claim scope that lists targets ({@code $3} the type, {@code $4} the targets) and the suffix. {@code $1} is the
     * batch size and {@code $2} the claiming node.
     */
    private static final String LEGACY_CLAIM = "WITH eligible AS ("
            + "SELECT o.id FROM outbox o"
            + " WHERE o.state = 'PENDING'"
            + "   AND o.available_at <= NOW()"
            + "   AND (o.scheduled_at IS NULL OR o.scheduled_at <= NOW())"
            + "   AND ("
            + "(o.destination_type = $3 AND o.destination = ANY($4))"
            + ")"
            + "   AND ("
            + "       o.aggregate_id IS NULL"
            + "       OR CASE WHEN (o.metadata -> 'delivery' -> 'reply' ->> 'handle') IS NULL"
            + "       THEN o.id = ("
            + "           SELECT MIN(head.id) FROM outbox head"
            + "           WHERE head.aggregate_id = o.aggregate_id"
            + "             AND head.state IN ('PENDING', 'PROCESSING')"
            + "       ) ELSE NOT EXISTS ("
            + "           SELECT 1 FROM outbox head"
            + "           WHERE head.aggregate_id = o.aggregate_id AND head.id < o.id"
            + "             AND head.state IN ('PENDING', 'PROCESSING')"
            + "             AND (head.metadata -> 'delivery' -> 'reply' ->> 'handle') IS NULL"
            + "       ) END"
            + "   )"
            + " ORDER BY o.available_at ASC, o.id ASC"
            + " LIMIT $1"
            + " FOR UPDATE SKIP LOCKED"
            + ")"
            + " UPDATE outbox"
            + " SET state = 'PROCESSING', claimed_at = NOW(), claimed_by = $2, updated_at = NOW()"
            + " FROM eligible WHERE outbox.id = eligible.id"
            + " RETURNING outbox.*";

    /** The settlement statement of the same release, for a row the older relay delivered. */
    private static final String LEGACY_PUBLISHED = "UPDATE outbox"
            + " SET state = 'PUBLISHED', published_at = NOW(), updated_at = NOW()"
            + " WHERE id = $1 AND state = 'PROCESSING' AND claimed_by = $2";

    /** The insert statement of the same release. */
    private static final String LEGACY_INSERT = "INSERT INTO outbox"
            + " (carrier_id, aggregate_type, aggregate_id, event_type, destination,"
            + " destination_type, payload, headers, metadata, scheduled_at, available_at, max_attempts, scope_key)"
            + " VALUES ($1, $2, $3, $4, $5, $6, $7::jsonb, $8::jsonb, $9::jsonb, $10,"
            + " GREATEST(COALESCE($11, NOW()), $10), $12, $13)"
            + " RETURNING id";

    /** The columns a delivery never changes. */
    private static final String CONTENT =
            "SELECT carrier_id::text, aggregate_type, aggregate_id, event_type, destination,"
                    + " destination_type, payload::text, headers::text, metadata::text, max_attempts::text, scope_key"
                    + " FROM outbox WHERE id = $1";

    /** The columns of the deadline timing and its settlement, all null on a row that never took the reserved path. */
    private static final String RESERVED_COLUMNS =
            "SELECT admitted_at, deadline_at, expires_at, claim_generation, skip_reason FROM outbox WHERE id = $1";

    private RecoveryRolloutChecks() {}

    /**
     * Runs the rollout and rollback cases.
     *
     * @param vertx the Vert.x instance of the test
     * @param db    the migrated test database
     * @throws Exception if the proof cannot run
     */
    static void excludeLegacyRelays(Vertx vertx, PostgresContainer db) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        try {
            refuseLegacyClaims(vertx, db, softly);
            AdmissionRig.reset(db);
            keepExpiryOnRedrive(vertx, db, softly);
            AdmissionRig.reset(db);
            refuseReservedCollisions(vertx, db, softly);
            blockActivationWithoutCapability(vertx, db, softly);
            AdmissionRig.reset(db);
            refuseRollbackWhileWorkRemains(vertx, db, softly);
        } finally {
            dropRoles(db);
        }
        softly.assertAll();
    }

    // --- The older relay and the older writer ---

    private static void refuseLegacyClaims(Vertx vertx, PostgresContainer db, SoftAssertions softly) throws Exception {
        dropRoles(db);
        createRoles(db);
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L);
                Legacy legacy = new Legacy(db, LEGACY_ROLE)) {
            // Given an ordinary call, a bounded call and a relay of this release that is not running
            node.pauseRelay();
            WorkflowInstanceId ordinary = node.start(RecoveryGraph.ORDINARY, "legacy-ordinary", null);
            WorkflowInstanceId bounded = node.start(RecoveryGraph.BOUNDED_LONG, "legacy-bounded", node.ahead(AMPLE));
            AdmissionRig.until(
                    "both calls to be admitted", () -> node.outbox(ordinary) != null && node.outbox(bounded) != null);
            long ordinaryRow = node.entryId(ordinary);
            long guardedRow = node.entryId(bounded);
            String scopeKey = node.outbox(ordinary).getString("scope_key");
            List<String> ordinaryBefore = content(node, ordinaryRow);
            Row guardedBefore = node.outbox(bounded);
            Set<String> targets = serviceTargets(node);

            // And an incompatible writer: it cannot store a guarded row of any shape or turn a row into one
            softly.assertThat(legacy.refusal("INSERT INTO outbox (carrier_id, aggregate_type, aggregate_id, event_type,"
                            + " destination, destination_type, payload, headers, metadata, max_attempts, scope_key)"
                            + " VALUES (gen_random_uuid(), 'Parcel', 'plain-reserved', 'track', 'parcel.track',"
                            + " 'WF_DEADLINE_V1', '{}', '{}', '{}', 5, '" + scopeKey + "')"))
                    .as("incompatible writer: a plain insert of the reserved type")
                    .isEqualTo("23514");
            softly.assertThat(legacy.refusal("INSERT INTO outbox (carrier_id, aggregate_type, aggregate_id, event_type,"
                            + " destination, destination_type, payload, headers, metadata, max_attempts, scope_key,"
                            + " admitted_at, expires_at, deadline_at) VALUES (gen_random_uuid(), 'Parcel',"
                            + " 'timed-service', 'track', 'parcel.track', 'SERVICE', '{}', '{}', '{}', 5, '" + scopeKey
                            + "', NOW(), NOW() + interval '1 minute', NOW() + interval '2 minutes')"))
                    .as("incompatible writer: an ordinary row that carries guarded timing")
                    .isEqualTo("23514");
            softly.assertThat(legacy.refusal("UPDATE outbox SET destination_type = 'SERVICE' WHERE id = " + guardedRow))
                    .as("incompatible writer: turning a guarded row into an ordinary one by its type alone")
                    .isEqualTo("23514");
            softly.assertThat(legacy.refusal("UPDATE outbox SET expires_at = NULL WHERE id = " + guardedRow))
                    .as("incompatible writer: removing the expiry of a guarded row")
                    .isEqualTo("23514");

            // When the older writer writes an ordinary row and the older relay claims what it may
            long writtenByLegacy = legacy.insertOrdinary("legacy-written-a", scopeKey);
            List<Long> claimed = legacy.claim(targets, "legacy-relay");

            // Then it claims the ordinary rows and never the guarded one, which stays exactly as it was written
            softly.assertThat(claimed)
                    .as("older relay: the rows it claims")
                    .containsExactlyInAnyOrder(ordinaryRow, writtenByLegacy);
            Row guardedAfter = node.outbox(bounded);
            softly.assertThat(List.of(
                            guardedAfter.getString("state"),
                            String.valueOf(guardedAfter.getValue("claimed_by")),
                            String.valueOf(guardedAfter.getValue("claim_generation")),
                            String.valueOf(guardedAfter.getInteger("attempt")),
                            String.valueOf(guardedAfter.getValue("updated_at"))))
                    .as("older relay: the guarded row is untouched")
                    .containsExactly(
                            "PENDING", "null", "null", "0", String.valueOf(guardedBefore.getValue("updated_at")));

            // And ordinary rows round-trip: settled by the older relay, they hold what they held, and nothing reserved
            softly.assertThat(legacy.markPublished(ordinaryRow, "legacy-relay"))
                    .as("older relay: settles the ordinary row it claimed")
                    .isEqualTo(1);
            softly.assertThat(legacy.markPublished(writtenByLegacy, "legacy-relay"))
                    .as("older relay: settles the row its writer wrote")
                    .isEqualTo(1);
            softly.assertThat(content(node, ordinaryRow))
                    .as("older relay: the ordinary row's content is unchanged by its claim and settlement")
                    .isEqualTo(ordinaryBefore);
            for (long id : List.of(ordinaryRow, writtenByLegacy)) {
                softly.assertThat(reserved(node, id))
                        .as("older relay: row %d holds no reserved timing, generation or skip", id)
                        .containsExactly("null", "null", "null", "null", "null");
                softly.assertThat(node.rows("SELECT state FROM outbox WHERE id = $1", id)
                                .getFirst()
                                .getString("state"))
                        .as("older relay: row %d is settled", id)
                        .isEqualTo("PUBLISHED");
            }
            softly.assertThat(node.service().calls("legacy-written-a"))
                    .as("older relay: the row it settled was never sent by this release")
                    .isEmpty();

            // When one more ordinary row is written by the older writer, and the fleet is cut over
            long writtenBeforeCutover = legacy.insertOrdinary("legacy-written-b", scopeKey);
            cutOver(db);

            // Then the older writer's session is gone, its role holds no grant, and a new login is refused
            softly.assertThat((Throwable) legacy.writesAfterCutover())
                    .as("cutover: the terminated session of the older writer")
                    .isNotNull();
            softly.assertThat(Legacy.sqlStateOfNewSession(db, LEGACY_ROLE, "INSERT"))
                    .as("cutover: a new session of the older writer role, whose grants are revoked, writes")
                    .isEqualTo("42501");
            softly.assertThat(Legacy.sqlStateOfNewSession(db, LEGACY_ROLE, "CLAIM"))
                    .as("cutover: a new session of the older writer role claims")
                    .isEqualTo("42501");
            execute(db, "ALTER ROLE " + LEGACY_ROLE + " NOLOGIN");
            softly.assertThat(Legacy.sqlStateOfNewSession(db, LEGACY_ROLE, "CONNECT"))
                    .as("cutover: the older writer role can no longer log in")
                    .startsWith("28");

            // And the upgraded writer role, which is another role, still writes
            long writtenAfterCutover;
            try (Legacy upgraded = new Legacy(db, UPGRADED_ROLE)) {
                writtenAfterCutover = upgraded.insertOrdinary("legacy-written-c", scopeKey);
            }

            // When the relay of this release runs
            node.resumeRelay();
            AdmissionRig.until(
                    "the rows of this release to be delivered",
                    () -> "PUBLISHED"
                                    .equals(node.rows("SELECT state FROM outbox WHERE id = $1", writtenBeforeCutover)
                                            .getFirst()
                                            .getString("state"))
                            && "PUBLISHED"
                                    .equals(node.rows("SELECT state FROM outbox WHERE id = $1", writtenAfterCutover)
                                            .getFirst()
                                            .getString("state"))
                            && "COMPLETED".equals(node.status(bounded)));

            // Then the rows the older writer wrote are delivered once by this release, the guarded call too
            softly.assertThat(node.service().calls("legacy-written-b"))
                    .as("this release: the row written before the cutover is delivered once")
                    .hasSize(1);
            softly.assertThat(node.service().calls("legacy-written-c"))
                    .as("this release: the row of the upgraded writer is delivered once")
                    .hasSize(1);
            softly.assertThat(node.service().calls("legacy-bounded"))
                    .as("this release: the guarded call is delivered once")
                    .hasSize(1);
            softly.assertThat(node.result(bounded))
                    .as("this release: the guarded call's reply is applied")
                    .isEqualTo(RecoveryGraph.RECEIVED);
            for (long id : List.of(writtenBeforeCutover, writtenAfterCutover)) {
                softly.assertThat(reserved(node, id))
                        .as("this release: row %d holds no reserved timing, generation or skip", id)
                        .containsExactly("null", "null", "null", "null", "null");
            }
        }
    }

    /** The targets the ordinary service scope lists on this node, which an older relay of the same stack registered. */
    private static Set<String> serviceTargets(RecoveryNode node) {
        for (OutboxDestinationHandler handler : node.graph.destinationHandlers()) {
            if (DestinationType.SERVICE.equals(handler.destinationType())
                    && handler.claimScope() instanceof ClaimScope.Destinations destinations) {
                return new TreeSet<>(destinations.claimableTargets().get());
            }
        }
        throw new AssertionError("The node has no ordinary service handler with listed targets");
    }

    private static List<String> content(RecoveryNode node, long id) {
        Row row = node.rows(CONTENT, id).getFirst();
        List<String> values = new ArrayList<>();
        for (int index = 0; index < row.size(); index++) values.add(String.valueOf(row.getValue(index)));
        return values;
    }

    private static List<String> reserved(RecoveryNode node, long id) {
        Row row = node.rows(RESERVED_COLUMNS, id).getFirst();
        List<String> values = new ArrayList<>();
        for (int index = 0; index < row.size(); index++) values.add(String.valueOf(row.getValue(index)));
        return values;
    }

    /** An older deployment's database session, over JDBC, as a role of its own. */
    private static final class Legacy implements AutoCloseable {
        private final Connection connection;
        private boolean prepared;

        Legacy(PostgresContainer db, String role) throws SQLException {
            connection = DriverManager.getConnection(db.jdbcUrl(), role, PASSWORD);
            connection.setAutoCommit(true);
        }

        /** The SQL state of the refusal of a statement, or {@code "accepted"} when the database accepts it. */
        String refusal(String sql) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
                return "accepted";
            } catch (SQLException e) {
                return e.getSQLState();
            }
        }

        long insertOrdinary(String label, String scopeKey) throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PREPARE legacy_insert (uuid, text, text, text, text, text, text, text, text,"
                        + " timestamptz, timestamptz, int, text) AS " + LEGACY_INSERT);
                try (ResultSet rows = statement.executeQuery("EXECUTE legacy_insert (gen_random_uuid(), 'Parcel', '"
                        + label + "', 'track', 'parcel.track', 'SERVICE', '{\"reference\":\"" + label
                        + "\"}', '{}', '{}', NULL, NULL, 5, '" + scopeKey + "')")) {
                    rows.next();
                    long id = rows.getLong(1);
                    statement.execute("DEALLOCATE legacy_insert");
                    return id;
                }
            }
        }

        List<Long> claim(Set<String> targets, String node) throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PREPARE legacy_claim (int, text, text, text[]) AS " + LEGACY_CLAIM);
                prepared = true;
                List<Long> ids = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery(
                        "EXECUTE legacy_claim (10, '" + node + "', 'SERVICE', " + array(targets) + ")")) {
                    while (rows.next()) ids.add(rows.getLong("id"));
                }
                return ids;
            }
        }

        int markPublished(long id, String node) throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PREPARE legacy_published (bigint, text) AS " + LEGACY_PUBLISHED);
                try {
                    statement.execute("EXECUTE legacy_published (" + id + ", '" + node + "')");
                    return statement.getUpdateCount();
                } finally {
                    statement.execute("DEALLOCATE legacy_published");
                }
            }
        }

        /** What a write on the session that existed before the cutover does: the failure, or null if it wrote. */
        SQLException writesAfterCutover() {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT 1");
                return null;
            } catch (SQLException e) {
                return e;
            }
        }

        /** The SQL state a new session of the role meets, for one kind of statement. */
        static String sqlStateOfNewSession(PostgresContainer db, String role, String kind) {
            try (Connection fresh = DriverManager.getConnection(db.jdbcUrl(), role, PASSWORD);
                    Statement statement = fresh.createStatement()) {
                try {
                    if ("INSERT".equals(kind)) {
                        statement.execute("INSERT INTO outbox (carrier_id, aggregate_type, aggregate_id, event_type,"
                                + " destination, destination_type, payload, headers, metadata, max_attempts, scope_key)"
                                + " VALUES (gen_random_uuid(), 'Parcel', 'after-cutover', 'track', 'parcel.track',"
                                + " 'SERVICE', '{}', '{}', '{}', 5, 'default')");
                    } else {
                        statement.execute("PREPARE legacy_claim (int, text, text, text[]) AS " + LEGACY_CLAIM);
                        statement.executeQuery(
                                "EXECUTE legacy_claim (10, 'legacy-relay', 'SERVICE', ARRAY['parcel.track']::text[])");
                    }
                    return "accepted";
                } catch (SQLException e) {
                    return e.getSQLState();
                }
            } catch (SQLException e) {
                return e.getSQLState();
            }
        }

        private static String array(Set<String> values) {
            return values.stream()
                    .map(value -> "'" + value.replace("'", "''") + "'")
                    .collect(Collectors.joining(", ", "ARRAY[", "]::text[]"));
        }

        @Override
        public void close() {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // The session was terminated by the cutover.
            }
        }
    }

    private static void createRoles(PostgresContainer db) throws SQLException {
        for (String role : List.of(LEGACY_ROLE, UPGRADED_ROLE)) {
            execute(db, "CREATE ROLE " + role + " LOGIN PASSWORD '" + PASSWORD + "'");
            execute(db, "GRANT USAGE ON SCHEMA public TO " + role);
            execute(db, "GRANT SELECT, INSERT, UPDATE ON outbox TO " + role);
            execute(db, "GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO " + role);
        }
    }

    /** Revokes every grant of the older writer role and ends every session it still has. */
    private static void cutOver(PostgresContainer db) throws SQLException {
        execute(db, "REVOKE ALL ON ALL TABLES IN SCHEMA public FROM " + LEGACY_ROLE);
        execute(db, "REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM " + LEGACY_ROLE);
        execute(db, "REVOKE USAGE ON SCHEMA public FROM " + LEGACY_ROLE);
        execute(
                db,
                "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '" + LEGACY_ROLE
                        + "' AND pid <> pg_backend_pid()");
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            if (count(db, "SELECT count(*) FROM pg_stat_activity WHERE usename = '" + LEGACY_ROLE + "'") == 0) return;
            try {
                Thread.sleep(25);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(
                        "Waiting for the sessions of the older writer role was interrupted", interrupted);
            }
        }
        throw new AssertionError("The sessions of the older writer role did not end");
    }

    private static void dropRoles(PostgresContainer db) throws SQLException {
        for (String role : List.of(LEGACY_ROLE, UPGRADED_ROLE)) {
            execute(
                    db,
                    "DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + role + "') THEN"
                            + " EXECUTE 'DROP OWNED BY " + role + "'; EXECUTE 'DROP ROLE " + role
                            + "'; END IF; END $$");
        }
    }

    private static void execute(PostgresContainer db, String sql) throws SQLException {
        try (Connection connection = ParcelFixture.connect(db);
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long count(PostgresContainer db, String sql) throws SQLException {
        try (Connection connection = ParcelFixture.connect(db);
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    // --- A redriven row ---

    private static void keepExpiryOnRedrive(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
            // Given two guarded rows an operator parked as dead letters, one with time left and one past its expiry
            node.pauseRelay();
            WorkflowInstanceId inTime = node.start(RecoveryGraph.BOUNDED_LONG, "redrive-in-time", node.ahead(AMPLE));
            WorkflowInstanceId late = node.start(RecoveryGraph.BOUNDED_SHORT, "redrive-late", node.ahead(AMPLE));
            AdmissionRig.until(
                    "both calls to be admitted",
                    () -> node.outbox(inTime) != null
                            && node.outbox(late) != null
                            && node.waits(late).size() == 1);
            node.pauseExecutor();
            long inTimeRow = node.entryId(inTime);
            long lateRow = node.entryId(late);
            List<String> inTimeTiming = timing(node, inTimeRow);
            List<String> lateTiming = timing(node, lateRow);
            Instant lateExpiry = AdmissionRig.instant(node.outbox(late), "expires_at");
            for (long row : List.of(inTimeRow, lateRow)) {
                node.exec(
                        "UPDATE outbox SET state = 'DEAD_LETTER', last_error = 'parked by an operator',"
                                + " error_type = 'PERMANENT', updated_at = NOW() WHERE id = $1 AND state = 'PENDING'",
                        row);
            }
            node.untilDatabaseReaches(lateExpiry.plus(Duration.ofMillis(300)));

            // When the operator redrives both rows through the administrative operation
            for (long row : List.of(inTimeRow, lateRow)) {
                AdmissionRig.await(node.graph.outboxOperations().retry(row, OutboxEntryState.DEAD_LETTER));
            }

            // Then the redrive requeued the same rows with the times they were written with
            softly.assertThat(timing(node, inTimeRow))
                    .as("redrive: the row with time left keeps its admission, cutoff, expiry and carrier")
                    .isEqualTo(inTimeTiming);
            softly.assertThat(timing(node, lateRow))
                    .as("redrive: the row past its expiry keeps its admission, cutoff, expiry and carrier")
                    .isEqualTo(lateTiming);

            // When the relay runs
            node.resumeRelay();
            AdmissionRig.until(
                    "both redriven rows to settle",
                    () -> "PUBLISHED"
                                    .equals(node.rows("SELECT state FROM outbox WHERE id = $1", inTimeRow)
                                            .getFirst()
                                            .getString("state"))
                            && "PUBLISHED"
                                    .equals(node.rows("SELECT state FROM outbox WHERE id = $1", lateRow)
                                            .getFirst()
                                            .getString("state")));

            // Then the row with time left was delivered once before its expiry, and the late row was never sent
            Row delivered = node.rows(
                            "SELECT skip_reason, published_at < expires_at AS in_time, attempt FROM outbox WHERE id = $1",
                            inTimeRow)
                    .getFirst();
            softly.assertThat(node.service().calls("redrive-in-time"))
                    .as("redrive: the row with time left is delivered once")
                    .hasSize(1);
            softly.assertThat(delivered.getBoolean("in_time"))
                    .as("redrive: the row with time left settled before its expiry")
                    .isTrue();
            softly.assertThat(delivered.getValue("skip_reason"))
                    .as("redrive: the delivered row is not a skip")
                    .isNull();
            Row skipped = node.rows("SELECT skip_reason, attempt FROM outbox WHERE id = $1", lateRow)
                    .getFirst();
            softly.assertThat(skipped.getString("skip_reason"))
                    .as("redrive: the row past its expiry is skipped for its expiry")
                    .isEqualTo("EXPIRED");
            softly.assertThat(node.service().calls("redrive-late"))
                    .as("redrive: nothing is delivered past the expiry")
                    .isEmpty();
            softly.assertThat(skipped.getInteger("attempt"))
                    .as("redrive: a skip charges no attempt")
                    .isZero();
            softly.assertThat(timing(node, lateRow))
                    .as("redrive: the expiry is the same after the skip")
                    .isEqualTo(lateTiming);
            softly.assertThat(node.waits(late))
                    .as("redrive: the wait of the late visit was still open, so the expiry is what stopped the send")
                    .hasSize(1);
        }
    }

    private static List<String> timing(RecoveryNode node, long id) {
        Row row = node.rows(
                        "SELECT admitted_at::text, deadline_at::text, expires_at::text, carrier_id::text, destination_type"
                                + " FROM outbox WHERE id = $1",
                        id)
                .getFirst();
        List<String> values = new ArrayList<>();
        for (int index = 0; index < row.size(); index++) values.add(String.valueOf(row.getValue(index)));
        return values;
    }

    // --- A handler of the reserved type ---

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

    /** A handler of the reserved type that is not a deadline handler at all. */
    private static final class ApplicationReservedHandler implements OutboxDestinationHandler {
        final List<Long> claims = new CopyOnWriteArrayList<>();

        @Override
        public DestinationType destinationType() {
            return DeadlineOutbox.DESTINATION_TYPE;
        }

        @Override
        public ClaimScope claimScope() {
            return ClaimScope.all();
        }

        @Override
        public Future<OutboxPublishResult> publish(OutboxEnvelope envelope) {
            claims.add(envelope.entryId());
            return Future.succeededFuture(OutboxPublishResult.success());
        }
    }

    private record Collision(
            String name, boolean ready, String target, OutboxDestinationHandler handler, List<Long> claims) {}

    private static void refuseReservedCollisions(Vertx vertx, PostgresContainer db, SoftAssertions softly)
            throws Exception {
        ApplicationDeadlineHandler alone = new ApplicationDeadlineHandler();
        ApplicationDeadlineHandler beside = new ApplicationDeadlineHandler();
        ApplicationReservedHandler plain = new ApplicationReservedHandler();
        List<Collision> collisions = List.of(
                new Collision(
                        "an application deadline handler registered alone", false, "guard.plain", alone, alone.claims),
                new Collision(
                        "an application deadline handler beside the framework's",
                        true,
                        "ready.split",
                        beside,
                        beside.claims),
                new Collision(
                        "a handler of the reserved type that is no deadline handler",
                        false,
                        "guard.plain",
                        plain,
                        plain.claims));
        for (Collision collision : collisions) {
            AdmissionRig.reset(db);
            try (HandoffRegistrationGraph app =
                    new HandoffRegistrationGraph(vertx, db, collision.ready(), Set.of(collision.handler()))) {
                long entry = app.seedReserved(collision.target(), "collision");
                Row seeded = app.row(entry);

                Throwable failure = app.start();

                softly.assertThat(failure)
                        .as("reserved collision: %s is refused at startup", collision.name())
                        .isNotNull();
                if (failure != null) {
                    softly.assertThat(messages(failure).stream()
                                    .anyMatch(message -> message.contains("WF_DEADLINE_V1")
                                            && message.toLowerCase(Locale.ROOT).contains("handler")))
                            .as(
                                    "reserved collision: %s is refused for the reserved handler, not for another reason",
                                    collision.name())
                            .isTrue();
                }
                softly.assertThat(app.started())
                        .as("reserved collision: %s does not run", collision.name())
                        .isFalse();
                softly.assertThat(collision.claims())
                        .as("reserved collision: %s is handed no claim", collision.name())
                        .isEmpty();
                softly.assertThat(app.graph.guardService().calls.get())
                        .as("reserved collision: %s reaches no service", collision.name())
                        .isZero();
                Row row = app.row(entry);
                softly.assertThat(List.of(
                                row.getString("state"),
                                String.valueOf(row.getValue("claimed_by")),
                                String.valueOf(row.getValue("claim_generation")),
                                String.valueOf(row.getInteger("attempt")),
                                String.valueOf(row.getValue("updated_at"))))
                        .as("reserved collision: the reserved row stays as written with %s", collision.name())
                        .containsExactly("PENDING", "null", "null", "0", String.valueOf(seeded.getValue("updated_at")));
            }
        }
    }

    private static List<String> messages(Throwable failure) {
        List<String> messages = new ArrayList<>();
        for (Throwable next = failure; next != null; next = next.getCause()) {
            if (next.getMessage() != null) messages.add(next.getMessage());
            for (Throwable suppressed : next.getSuppressed()) messages.addAll(messages(suppressed));
        }
        return messages;
    }

    // --- Activation without the capability ---

    /** The framework's stack with a plan whose only step makes a bounded call to a target that is ready for it. */
    @Singleton
    @Component(
            modules = {
                VertxModule.class,
                RelayGraph.Shared.class,
                dev.vertique.workflow.di.WorkflowRecordingConfigModule.class,
                RelayGraph.Infrastructure.class,
                HandoffRegistrationGraph.StackModule.class,
                AdmissionCompositionChecks.PlanModule.class,
                dev.vertique.workflow.migration.WorkflowMigrationModule.class,
                dev.vertique.correlation.CorrelationContextModule.class
            })
    interface Capabilities extends RelayGraph.Graph {
        Set<OutboxDestinationHandler> destinationHandlers();

        ServiceTargetResolver targetResolver();

        WorkflowTypeNames typeNames();

        DefaultWorkflowTypeNames defaultTypeNames();

        @Component.Builder
        interface Builder {
            Builder vertxModule(VertxModule module);

            Builder infrastructure(RelayGraph.Infrastructure module);

            Builder stack(HandoffRegistrationGraph.StackModule module);

            Builder plan(AdmissionCompositionChecks.PlanModule module);

            Capabilities build();
        }
    }

    private static void blockActivationWithoutCapability(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        PgConnectOptions options = RelayGraph.options(db);
        Pool pool = RelayGraph.pool(vertx, db.toPoolConfig(), options);
        VertiqueApplicationHandle<?> application = null;
        try {
            Capabilities graph = DaggerRecoveryRolloutChecks_Capabilities.builder()
                    .vertxModule(new VertxModule(vertx, RelayGraph.config(null)))
                    .infrastructure(new RelayGraph.Infrastructure(pool, options))
                    .stack(new HandoffRegistrationGraph.StackModule(true, Set.of()))
                    .plan(new AdmissionCompositionChecks.PlanModule("ready.direct"))
                    .build();
            application = await(RelayGraph.start(vertx, graph));

            // Given the handlers of a stack that can deliver a bounded call, and the same handlers without the
            // framework's reserved one, which is what a stack with no deadline-capable outcome consumer registers
            Set<OutboxDestinationHandler> capable = graph.destinationHandlers();
            Set<OutboxDestinationHandler> older = capable.stream()
                    .filter(handler -> !DeadlineOutbox.DESTINATION_TYPE.equals(handler.destinationType()))
                    .collect(Collectors.toSet());
            softly.assertThat(capable.size() - older.size())
                    .as("capability: the capable stack registers one reserved handler")
                    .isEqualTo(1);
            softly.assertThat(ParcelFixture.describe(older))
                    .as("capability: the older stack registers the ordinary service scope only")
                    .hasSize(1)
                    .allSatisfy(line -> softly.assertThat(line).startsWith("SERVICE -> destinations ["));

            DefaultWorkflowRegistry registry = new DefaultWorkflowRegistry(null, Set.of(), graph.defaultTypeNames());
            registry.register(new AdmissionCompositionChecks.Bounded("ready.direct"));
            registry.register(new RelayGraph.ChargeFirst());
            RegisteredWorkflowDefinition bounded = new RegisteredWorkflowDefinition(
                    plan(registry, "compose-bounded"), AdmissionCompositionChecks.Start.class);
            RegisteredWorkflowDefinition ordinary = new RegisteredWorkflowDefinition(
                    plan(registry, RelayGraph.CHARGE_DEFINITION_ID), RelayGraph.Start.class);

            // When each stack is asked to activate a bounded definition, and the older one an ordinary definition
            Throwable capableBounded = validate(capable, graph, bounded);
            Throwable olderBounded = validate(older, graph, bounded);
            Throwable olderOrdinary = validate(older, graph, ordinary);

            // Then only the older stack refuses the bounded one, without naming its target, and keeps the ordinary one
            softly.assertThat(capableBounded)
                    .as("capability: the capable stack activates the bounded definition")
                    .isNull();
            softly.assertThat(olderBounded)
                    .as("capability: the stack without the reserved handler refuses the bounded definition")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("compose-bounded")
                    .hasMessageContaining("probe")
                    .hasMessageContaining("no single framework deadline handler")
                    .message()
                    .doesNotContain("ready.direct");
            softly.assertThat(olderOrdinary)
                    .as("capability: the stack without the reserved handler keeps an ordinary definition active")
                    .isNull();
        } finally {
            try {
                if (application != null) await(application.shutdown());
            } finally {
                await(pool.close());
            }
        }
    }

    private static WorkflowPlan plan(DefaultWorkflowRegistry registry, String definitionId) {
        return registry.resolve(new DefinitionKey(WorkflowScopes.DEFAULT, definitionId, 1L))
                .plan();
    }

    private static Throwable validate(
            Set<OutboxDestinationHandler> handlers, Capabilities graph, RegisteredWorkflowDefinition definition) {
        try {
            new WorkflowOutboxComposeValidator(handlers, graph.targetResolver(), graph.typeNames())
                    .validate(definition);
            return null;
        } catch (RuntimeException failure) {
            return failure;
        }
    }

    // --- Rollback ---

    private static final String REMAINING = "SELECT"
            + " (SELECT count(*) FROM workflow_instances WHERE definition_id LIKE 'recovery-bounded%'"
            + "    AND status IN ('RUNNING', 'WAITING', 'COMPENSATING')) AS pins,"
            + " (SELECT count(*) FROM outbox WHERE destination_type = 'WF_DEADLINE_V1'"
            + "    AND state IN ('PENDING', 'PROCESSING')) AS actionable_rows,"
            + " (SELECT count(*) FROM outbox WHERE destination_type = 'WF_DEADLINE_V1'"
            + "    AND state = 'DEAD_LETTER') AS redrivable_rows,"
            + " (SELECT count(*) FROM workflow_timers WHERE status = 'SCHEDULED') AS timers,"
            + " (SELECT count(*) FROM workflow_commands WHERE kind = 'SIGNAL'"
            + "    AND state IN ('PENDING', 'DEFERRED', 'CLAIMED', 'PARKED')) AS reply_commands";

    private static void refuseRollbackWhileWorkRemains(Vertx vertx, PostgresContainer db, SoftAssertions softly)
            throws Exception {
        long actionableRow;
        WorkflowInstanceId actionable;
        WorkflowInstanceId answered;
        List<String> held;
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
            // Given pinned visits, an actionable guarded row, scheduled timers and a recorded reply not yet applied
            node.pauseRelay();
            actionable = node.start(RecoveryGraph.BOUNDED_LONG, "rollback-actionable", node.ahead(AMPLE));
            answered = node.start(RecoveryGraph.BOUNDED_LONG, "rollback-answered", node.ahead(AMPLE));
            AdmissionRig.until(
                    "both calls to be admitted",
                    () -> node.outbox(actionable) != null && node.outbox(answered) != null);
            actionableRow = node.entryId(actionable);
            node.exec("UPDATE outbox SET available_at = NOW() + interval '1 hour' WHERE id = $1", actionableRow);
            node.pauseExecutor();
            node.resumeRelay();
            AdmissionRig.until(
                    "the reply of the answered visit to be recorded",
                    () -> node.signals(answered).size() == 1);
            AdmissionRig.until("the relay to settle the row of the answered visit", () -> "PUBLISHED"
                    .equals(node.rowState(answered)));
            Map<String, Long> remaining = remaining(node);
            softly.assertThat(remaining)
                    .as("rollback: the work that remains")
                    .containsEntry("pins", 2L)
                    .containsEntry("actionable_rows", 1L)
                    .containsEntry("timers", 2L)
                    .containsEntry("reply_commands", 1L);
            held = snapshot(node);

            // When the rollback is attempted by editing control and by replaying as an ordinary row
            Throwable downgrade =
                    failureOf(node, "UPDATE outbox SET destination_type = 'SERVICE' WHERE id = $1", actionableRow);
            Throwable stripped = failureOf(
                    node,
                    "UPDATE outbox SET admitted_at = NULL, expires_at = NULL, deadline_at = NULL WHERE id = $1",
                    actionableRow);
            OutboxEntry replay = OutboxEntry.builder()
                    .aggregateType("Parcel")
                    .aggregateId("replay")
                    .eventType("track")
                    .destinationType(DeadlineOutbox.DESTINATION_TYPE)
                    .destination(DeadlineHandoffGraph.TRACK)
                    .payload(new DeadlineHandoffGraph.Probe("replay"))
                    .build();
            Throwable replayed = null;
            try {
                await(RecoveryDestinationChecks.inTransaction(
                        vertx, node.graph.contextHolder(), node.pool, tx -> node.graph
                                .outboxService()
                                .publish(tx, replay)));
            } catch (AssertionError failure) {
                replayed = failure;
            }

            // Then each is refused and nothing the work holds changed
            softly.assertThat(downgrade)
                    .as("rollback: turning a guarded row into an ordinary one by its type alone")
                    .isNotNull();
            softly.assertThat(chain(downgrade)).contains("outbox_deadline_timing_ck");
            softly.assertThat(stripped)
                    .as("rollback: removing the timing of a guarded row")
                    .isNotNull();
            softly.assertThat(chain(stripped)).contains("outbox_deadline_timing_ck");
            softly.assertThat(replayed)
                    .as("rollback: replaying a guarded row as an ordinary publish")
                    .isNotNull();
            softly.assertThat(replayed)
                    .as("rollback: the refusal of the ordinary publish names the reserved type")
                    .hasStackTraceContaining("Destination type " + DeadlineOutbox.DESTINATION_TYPE
                            + " is reserved and cannot be published");
            softly.assertThat(snapshot(node))
                    .as("rollback: the work is exactly as it was after the refused attempts")
                    .isEqualTo(held);
        }

        // When the stack of the previous release, which has no bounded definition, is started over the same database
        try (HandoffRegistrationGraph older = new HandoffRegistrationGraph(vertx, db, false, Set.of())) {
            Throwable failure = older.start();

            // Then its startup is refused for the live definitions its code no longer provides, and nothing changes
            softly.assertThat(failure)
                    .as("rollback: the previous stack's startup while bounded work remains")
                    .isNotNull();
            softly.assertThat(chain(failure))
                    .as("rollback: the refusal names the missing definitions")
                    .contains("not provided by the deployed code");
            softly.assertThat(older.started())
                    .as("rollback: the previous stack does not run")
                    .isFalse();
        }
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
            node.pauseRelay();
            node.pauseExecutor();
            softly.assertThat(snapshot(node))
                    .as("rollback: nothing changed while the previous stack was refused")
                    .isEqualTo(held);

            // And once the work is resolved nothing of it remains
            node.exec("UPDATE outbox SET available_at = NOW() WHERE id = $1", actionableRow);
            node.resumeExecutor();
            node.resumeRelay();
            AdmissionRig.until(
                    "the remaining work to be resolved",
                    () -> "COMPLETED".equals(node.status(actionable)) && "COMPLETED".equals(node.status(answered)));
            AdmissionRig.until(
                    "the settlement of the rows", () -> remaining(node).get("actionable_rows") == 0L);
            softly.assertThat(remaining(node))
                    .as("rollback: nothing remains once the work is resolved")
                    .containsEntry("pins", 0L)
                    .containsEntry("actionable_rows", 0L)
                    .containsEntry("redrivable_rows", 0L)
                    .containsEntry("timers", 0L)
                    .containsEntry("reply_commands", 0L);
        }
    }

    private static Map<String, Long> remaining(RecoveryNode node) {
        Row row = node.rows(REMAINING).getFirst();
        Map<String, Long> counts = new TreeMap<>();
        for (String column : List.of("pins", "actionable_rows", "redrivable_rows", "timers", "reply_commands")) {
            counts.put(column, row.getLong(column));
        }
        return counts;
    }

    /** Everything the remaining work holds: the rows, the visits, the timers and the commands. */
    private static List<String> snapshot(RecoveryNode node) {
        List<String> values = new ArrayList<>();
        for (String sql : List.of(
                "SELECT id, state, destination_type, claimed_by, claim_generation, attempt, skip_reason, admitted_at,"
                        + " deadline_at, expires_at, available_at, updated_at FROM outbox ORDER BY id",
                "SELECT id, status, plan_hash, definition_version, current_step_id, wait_aux_id FROM workflow_instances"
                        + " ORDER BY created_at, id",
                "SELECT timer_id, status, fire_at FROM workflow_timers ORDER BY timer_id",
                "SELECT workflow_id, seq, kind, state FROM workflow_commands ORDER BY workflow_id, seq",
                "SELECT wait_id, instance_id, reply_expires_at FROM workflow_signal_waits ORDER BY wait_id")) {
            for (Row row : node.rows(sql)) values.add(row.toJson().toString());
        }
        return values;
    }

    private static Throwable failureOf(RecoveryNode node, String sql, long id) {
        try {
            node.exec(sql, id);
            return null;
        } catch (AssertionError failure) {
            return failure;
        }
    }

    private static String chain(Throwable failure) {
        if (failure == null) return "";
        StringBuilder text = new StringBuilder();
        for (Throwable next = failure; next != null; next = next.getCause()) {
            text.append(next.getClass().getSimpleName())
                    .append(": ")
                    .append(next.getMessage())
                    .append('\n');
        }
        return text.toString();
    }
}
