// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.HandoffRegistrationGraph.await;

import dagger.Component;
import dev.vertique.application.VertiqueApplicationHandle;
import dev.vertique.core.VertxModule;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxEntryState;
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
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.assertj.core.api.SoftAssertions;

/**
 * The upgrade and the rollback of a fleet that delivers bounded calls: what an older relay can and cannot do against the
 * new schema, and what a rollback is refused while work remains.
 *
 * <p>The older relay is the one the product released before rows could expire. Its claim and lease-recovery statements
 * are run here word for word, from a database session of a role of its own, against the migrated schema, with the
 * claim scope that relay registered: the type {@code SERVICE} and the targets of the node. The cases are
 *
 * <ul>
 *   <li>the older relay claims the ordinary rows it always did and never an expiring row, ordinary rows written by the
 *       older writer and settled by the older relay come out unchanged, and after the cutover a writer role without
 *       grants and without sessions cannot write while the upgraded writer role does;
 *   <li>in one aggregate holding an ordinary row, an expiring row and another ordinary row, the older relay delivers the
 *       first and leaves the other two unsent, also after a current relay claimed the expiring row, its lease lapsed
 *       and the older lease recovery requeued it with its token; a current relay then delivers both, in order;
 *   <li>a redriven expiring row keeps its expiry: redriven in time it is delivered once, redriven after its expiry it
 *       is skipped and never sent;
 *   <li>an ordinary definition stays active on the framework's stack;
 *   <li>a rollback is refused while pinned visits, actionable rows, timers and reply commands remain: the older stack
 *       does not start and nothing the work holds is changed.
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

    /** The lease recovery of the same release: it requeues a stale claim and leaves its token as it was. */
    private static final String LEGACY_RECLAIM =
            "UPDATE outbox SET state = 'PENDING', claimed_at = NULL, claimed_by = NULL, updated_at = NOW()"
                    + " WHERE state = 'PROCESSING' AND claimed_at < NOW() - ($1 * interval '1 millisecond')";

    /** The expiry and the settlement columns, all null on a row that never expired and never took a claim. */
    private static final String EXPIRY_COLUMNS =
            "SELECT expires_at, claim_token, skip_reason FROM outbox WHERE id = $1";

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
            holdAggregateBehindExpiringRow(vertx, db, softly);
            AdmissionRig.reset(db);
            keepExpiryOnRedrive(vertx, db, softly);
            AdmissionRig.reset(db);
            activateOrdinaryDefinition(vertx, db, softly);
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
            String scopeKey = node.outbox(ordinary).getString("scope_key");
            List<String> ordinaryBefore = content(node, ordinaryRow);
            Row expiringBefore = node.outbox(bounded);
            Set<String> targets = serviceTargets(node);

            // When the older writer writes an ordinary row and the older relay claims what it may
            long writtenByLegacy = legacy.insertOrdinary("legacy-written-a", scopeKey);
            List<Long> claimed = legacy.claim(targets, "legacy-relay");

            // Then it claims the ordinary rows and never the expiring one, which stays exactly as it was written
            softly.assertThat(claimed)
                    .as("older relay: the rows it claims")
                    .containsExactlyInAnyOrder(ordinaryRow, writtenByLegacy);
            Row expiringAfter = node.outbox(bounded);
            softly.assertThat(List.of(
                            expiringAfter.getString("state"),
                            String.valueOf(expiringAfter.getValue("claimed_by")),
                            String.valueOf(expiringAfter.getValue("claim_token")),
                            String.valueOf(expiringAfter.getInteger("attempt")),
                            String.valueOf(expiringAfter.getValue("updated_at"))))
                    .as("older relay: the expiring row is untouched")
                    .containsExactly(
                            "PENDING", "null", "null", "0", String.valueOf(expiringBefore.getValue("updated_at")));

            // And ordinary rows round-trip: settled by the older relay, they hold what they held, and no expiry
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
                softly.assertThat(expiryColumns(node, id))
                        .as("older relay: row %d holds no expiry, claim token or skip", id)
                        .containsExactly("null", "null", "null");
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

            // Then the rows the older writer wrote are delivered once by this release, the bounded call too
            softly.assertThat(node.service().calls("legacy-written-b"))
                    .as("this release: the row written before the cutover is delivered once")
                    .hasSize(1);
            softly.assertThat(node.service().calls("legacy-written-c"))
                    .as("this release: the row of the upgraded writer is delivered once")
                    .hasSize(1);
            softly.assertThat(node.service().calls("legacy-bounded"))
                    .as("this release: the bounded call is delivered once")
                    .hasSize(1);
            softly.assertThat(node.result(bounded))
                    .as("this release: the bounded call's reply is applied")
                    .isEqualTo(RecoveryGraph.RECEIVED);
            for (long id : List.of(writtenBeforeCutover, writtenAfterCutover)) {
                softly.assertThat(expiryColumns(node, id))
                        .as("this release: row %d holds no expiry, claim token or skip", id)
                        .containsExactly("null", "null", "null");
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

    private static List<String> expiryColumns(RecoveryNode node, long id) {
        Row row = node.rows(EXPIRY_COLUMNS, id).getFirst();
        List<String> values = new ArrayList<>();
        for (int index = 0; index < row.size(); index++) values.add(String.valueOf(row.getValue(index)));
        return values;
    }

    /** An older deployment's database session, over JDBC, as a role of its own. */
    private static final class Legacy implements AutoCloseable {
        private final Connection connection;

        Legacy(PostgresContainer db, String role) throws SQLException {
            connection = DriverManager.getConnection(db.jdbcUrl(), role, PASSWORD);
            connection.setAutoCommit(true);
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
                try {
                    List<Long> ids = new ArrayList<>();
                    try (ResultSet rows = statement.executeQuery(
                            "EXECUTE legacy_claim (10, '" + node + "', 'SERVICE', " + array(targets) + ")")) {
                        while (rows.next()) ids.add(rows.getLong("id"));
                    }
                    return ids;
                } finally {
                    statement.execute("DEALLOCATE legacy_claim");
                }
            }
        }

        /** Runs the lease recovery of the older release over claims older than the lease; returns the rows requeued. */
        int reclaim(long leaseMillis) throws SQLException {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PREPARE legacy_reclaim (bigint) AS " + LEGACY_RECLAIM);
                try {
                    statement.execute("EXECUTE legacy_reclaim (" + leaseMillis + ")");
                    return statement.getUpdateCount();
                } finally {
                    statement.execute("DEALLOCATE legacy_reclaim");
                }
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

    // --- An aggregate behind an expiring row ---

    private static void holdAggregateBehindExpiringRow(Vertx vertx, PostgresContainer db, SoftAssertions softly)
            throws Exception {
        dropRoles(db);
        createRoles(db);
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L);
                Legacy legacy = new Legacy(db, LEGACY_ROLE)) {
            // Given one aggregate holding an ordinary row, an expiring row and another ordinary row in that order,
            // and a relay of this release that is not running
            node.pauseRelay();
            long first = publishTrack(vertx, node, "order-first", null);
            long expiring = publishTrack(vertx, node, "order-expiring", AMPLE);
            long third = publishTrack(vertx, node, "order-third", null);
            Set<String> targets = serviceTargets(node);

            // When the older relay claims, settles the row it took and claims again
            List<Long> firstClaim = legacy.claim(targets, "legacy-relay");
            legacy.markPublished(first, "legacy-relay");
            List<Long> secondClaim = legacy.claim(targets, "legacy-relay");

            // Then it took the first row only, and the expiring row and the row behind it stay pending and unsent
            softly.assertThat(firstClaim)
                    .as("older relay: the first claim takes the head of the aggregate")
                    .containsExactly(first);
            softly.assertThat(secondClaim)
                    .as("older relay: the expiring row is skipped by the database and the row behind it waits")
                    .isEmpty();
            softly.assertThat(List.of(state(node, expiring), state(node, third)))
                    .as("older relay: the expiring row and the row behind it stay pending")
                    .containsExactly("PENDING", "PENDING");
            softly.assertThat(expiryColumns(node, expiring).get(1))
                    .as("older relay: the expiring row holds no claim token")
                    .isEqualTo("null");
            softly.assertThat(List.of(
                            node.service().calls("order-expiring").size(),
                            node.service().calls("order-third").size()))
                    .as("older relay: nothing behind the settled row is sent")
                    .containsExactly(0, 0);

            // When a current relay's claim holds the expiring row under a token, its lease lapses, and the older
            // lease recovery requeues the row, which keeps its token
            node.exec(
                    "UPDATE outbox SET state = 'PROCESSING', claimed_at = NOW() - interval '1 hour',"
                            + " claimed_by = 'current-relay', claim_token = gen_random_uuid() WHERE id = $1",
                    expiring);
            String token = expiryColumns(node, expiring).get(1);
            softly.assertThat(token)
                    .as("current relay: a claim that stamps a fresh token takes the expiring row")
                    .isNotEqualTo("null");
            int requeued = legacy.reclaim(60_000L);
            softly.assertThat(List.of(
                            requeued,
                            state(node, expiring),
                            expiryColumns(node, expiring).get(1)))
                    .as("older lease recovery: the row is pending again and keeps its token")
                    .containsExactly(1, "PENDING", token);

            // And the older relay claims again
            List<Long> thirdClaim = legacy.claim(targets, "legacy-relay");

            // Then the database skips the claim again: the row stays pending under the same token and nothing is sent
            softly.assertThat(thirdClaim)
                    .as("older relay: a claim that leaves the token as it was is skipped")
                    .isEmpty();
            softly.assertThat(List.of(
                            state(node, expiring), expiryColumns(node, expiring).get(1), state(node, third)))
                    .as("older relay: the expiring row stays pending under its token and the row behind it waits")
                    .containsExactly("PENDING", token, "PENDING");
            softly.assertThat(List.of(
                            node.service().calls("order-expiring").size(),
                            node.service().calls("order-third").size()))
                    .as("older relay: nothing is sent unguarded")
                    .containsExactly(0, 0);

            // When the relay of this release runs
            node.resumeRelay();
            AdmissionRig.until(
                    "the expiring row and the row behind it to be delivered",
                    () -> "PUBLISHED".equals(state(node, expiring)) && "PUBLISHED".equals(state(node, third)));

            // Then it claimed the expiring row under a new token and delivered both rows once, in aggregate order
            softly.assertThat(List.of(
                            node.service().calls("order-expiring").size(),
                            node.service().calls("order-third").size(),
                            node.service().calls("order-first").size()))
                    .as("this release: each row is delivered once, and the row the older relay settled is not resent")
                    .containsExactly(1, 1, 0);
            softly.assertThat(node.rows(
                                    "SELECT (SELECT published_at FROM outbox WHERE id = $1)"
                                            + " <= (SELECT published_at FROM outbox WHERE id = $2) AS ordered",
                                    expiring,
                                    third)
                            .getFirst()
                            .getBoolean("ordered"))
                    .as("this release: the row behind the expiring row is delivered after it")
                    .isTrue();
            softly.assertThat(List.of(
                            node.rows("SELECT attempt FROM outbox WHERE id = $1", expiring)
                                    .getFirst()
                                    .getInteger("attempt"),
                            node.rows("SELECT attempt FROM outbox WHERE id = $1", third)
                                    .getFirst()
                                    .getInteger("attempt")))
                    .as("this release: neither delivery is charged")
                    .containsExactly(0, 0);
        } finally {
            dropRoles(db);
        }
    }

    private static long publishTrack(Vertx vertx, RecoveryNode node, String reference, Duration lifetime)
            throws Exception {
        OutboxEntry.OutboxEntryBuilder entry = OutboxEntry.builder()
                .aggregateType("Parcel")
                .aggregateId("legacy-order")
                .eventType(DeadlineHandoffGraph.TRACK_OPERATION)
                .destinationType(DestinationType.SERVICE)
                .destination(DeadlineHandoffGraph.TRACK)
                .payload(new DeadlineHandoffGraph.Probe(reference));
        if (lifetime != null) entry.timeToLive(lifetime);
        OutboxAdmission admission = await(
                RecoveryDestinationChecks.inTransaction(vertx, node.graph.contextHolder(), node.pool, tx -> node.graph
                        .outboxService()
                        .publish(tx, entry.build())));
        if (admission instanceof OutboxAdmission.Admitted admitted) return admitted.entryId();
        throw new AssertionError("The row " + reference + " was not admitted");
    }

    private static String state(RecoveryNode node, long id) {
        return node.rows("SELECT state FROM outbox WHERE id = $1", id)
                .getFirst()
                .getString("state");
    }

    // --- A redriven row ---

    private static void keepExpiryOnRedrive(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
        try (RecoveryNode node = new RecoveryNode(vertx, db, 10, 25_000L)) {
            // Given two expiring rows an operator parked as dead letters, one with time left and one past its expiry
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
                    .as("redrive: the row with time left keeps its expiry and carrier")
                    .isEqualTo(inTimeTiming);
            softly.assertThat(timing(node, lateRow))
                    .as("redrive: the row past its expiry keeps its expiry and carrier")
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
        Row row = node.rows("SELECT expires_at::text, carrier_id::text, destination_type FROM outbox WHERE id = $1", id)
                .getFirst();
        List<String> values = new ArrayList<>();
        for (int index = 0; index < row.size(); index++) values.add(String.valueOf(row.getValue(index)));
        return values;
    }

    // --- Activation ---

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

    private static void activateOrdinaryDefinition(Vertx vertx, PostgresContainer db, SoftAssertions softly) {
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

            // Given the handlers of the framework's stack and an ordinary definition
            DefaultWorkflowRegistry registry = new DefaultWorkflowRegistry(null, Set.of(), graph.defaultTypeNames());
            registry.register(new RelayGraph.ChargeFirst());
            RegisteredWorkflowDefinition ordinary = new RegisteredWorkflowDefinition(
                    plan(registry, RelayGraph.CHARGE_DEFINITION_ID), RelayGraph.Start.class);

            // When the stack is asked to activate it
            Throwable activation = validate(graph.destinationHandlers(), graph, ordinary);

            // Then it stays active
            softly.assertThat(activation)
                    .as("activation: the stack keeps an ordinary definition active")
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
            + " (SELECT count(*) FROM outbox WHERE expires_at IS NOT NULL"
            + "    AND state IN ('PENDING', 'PROCESSING')) AS actionable_rows,"
            + " (SELECT count(*) FROM outbox WHERE expires_at IS NOT NULL"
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
            // Given pinned visits, an actionable expiring row, scheduled timers and a recorded reply not yet applied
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
                "SELECT id, state, destination_type, claimed_by, claim_token, attempt, skip_reason, expires_at,"
                        + " available_at, updated_at FROM outbox ORDER BY id",
                "SELECT id, status, plan_hash, definition_version, current_step_id, wait_aux_id FROM workflow_instances"
                        + " ORDER BY created_at, id",
                "SELECT timer_id, status, fire_at FROM workflow_timers ORDER BY timer_id",
                "SELECT workflow_id, seq, kind, state FROM workflow_commands ORDER BY workflow_id, seq",
                "SELECT wait_id, instance_id, reply_expires_at FROM workflow_signal_waits ORDER BY wait_id")) {
            for (Row row : node.rows(sql)) values.add(row.toJson().toString());
        }
        return values;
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
