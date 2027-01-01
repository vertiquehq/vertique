// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.test.PostgresContainer;
import io.vertx.pgclient.PgConnectOptions;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * A test-only database clock for the nodes that ask for it, so that an equality at the predicate of a guarded write is
 * exact and not a race.
 *
 * <p>The schema this class owns holds a {@code clock_timestamp()} that answers a pinned instant while a control row
 * exists and the database's own clock otherwise. A node built with {@link #options()} puts the schema in front of
 * {@code pg_catalog}, so that every unqualified clock read of that node resolves to it; every other connection, the
 * test's own included, reads the real clock. The pin is a committed row, so it holds across the transactions of the
 * node, and a pin in the future of the real clock keeps the node's own commands eligible. Pin only after a node is
 * up and unpin as soon as the evidence is in, so that a read outside the write under test is never pinned.
 *
 * <p>The same schema also holds a {@code pg_try_advisory_xact_lock(int, int)} that delegates to the real one and counts
 * every attempt that found the watched key held, so that a scenario can show that a node really met a lock the test
 * holds. Only the node that is built with {@link #options()} resolves it.
 */
final class AdmissionClock implements AutoCloseable {

    private static final String SCHEMA = "zz_admission";

    private final PostgresContainer db;
    private final Connection control;

    private AdmissionClock(PostgresContainer db, Connection control) {
        this.db = db;
        this.control = control;
    }

    /** Creates the schema, the pin table, the read counter and the clock function, on a connection of its own. */
    static AdmissionClock install(PostgresContainer db) throws SQLException {
        AdmissionClock clock = new AdmissionClock(db, ParcelFixture.connect(db));
        try {
            clock.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
            clock.execute("CREATE SCHEMA " + SCHEMA);
            clock.execute("CREATE TABLE " + SCHEMA + ".pinned (id integer PRIMARY KEY, at timestamptz NOT NULL)");
            clock.execute("CREATE SEQUENCE " + SCHEMA + ".reads");
            clock.execute("CREATE FUNCTION " + SCHEMA + ".clock_timestamp() RETURNS timestamptz"
                    + " LANGUAGE plpgsql VOLATILE AS $$"
                    + " DECLARE pinned timestamptz;"
                    + " BEGIN"
                    + " SELECT p.at INTO pinned FROM " + SCHEMA + ".pinned p WHERE p.id = 1;"
                    + " IF pinned IS NULL THEN RETURN pg_catalog.clock_timestamp(); END IF;"
                    + " PERFORM pg_catalog.nextval('" + SCHEMA + ".reads');"
                    + " RETURN pinned;"
                    + " END $$");
            clock.execute("CREATE TABLE " + SCHEMA + ".watched (id integer PRIMARY KEY, k1 bigint NOT NULL,"
                    + " k2 bigint NOT NULL)");
            clock.execute("CREATE SEQUENCE " + SCHEMA + ".busy");
            clock.execute("CREATE FUNCTION " + SCHEMA + ".pg_try_advisory_xact_lock(a int4, b int4)"
                    + " RETURNS boolean LANGUAGE plpgsql VOLATILE AS $$"
                    + " DECLARE got boolean;"
                    + " BEGIN"
                    + " got := pg_catalog.pg_try_advisory_xact_lock(a, b);"
                    + " IF NOT got AND EXISTS (SELECT 1 FROM " + SCHEMA + ".watched w"
                    + " WHERE w.k1 = (a::bigint & 4294967295) AND w.k2 = (b::bigint & 4294967295)) THEN"
                    + " PERFORM pg_catalog.nextval('" + SCHEMA + ".busy');"
                    + " END IF;"
                    + " RETURN got;"
                    + " END $$");
            clock.execute("CREATE FUNCTION " + SCHEMA + ".advance() RETURNS trigger LANGUAGE plpgsql AS $$"
                    + " BEGIN"
                    + " UPDATE " + SCHEMA + ".pinned SET at = TG_ARGV[0]::timestamptz WHERE id = 1;"
                    + " RETURN NEW;"
                    + " END $$");
            return clock;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                clock.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /** The connect options of a node that reads this clock: the schema sits in front of {@code pg_catalog}. */
    PgConnectOptions options() {
        PgConnectOptions options = AdmissionRig.options(db);
        options.addProperty("search_path", SCHEMA + ", public, pg_catalog");
        return options;
    }

    /** Whether the node's connections resolve the unqualified clock to this schema. */
    void assertBound(AdmissionRig rig) {
        boolean bound = rig.rows("SELECT 'clock_timestamp()'::regprocedure = '" + SCHEMA
                        + ".clock_timestamp()'::regprocedure AS bound")
                .getFirst()
                .getBoolean("bound");
        assertThat(bound)
                .as("the node resolves the unqualified clock to the controlled one")
                .isTrue();
    }

    /** Whether the node's connections resolve the non-waiting advisory lock to the counting one of this schema. */
    void assertLockBound(AdmissionRig rig) {
        boolean bound = rig.rows("SELECT 'pg_try_advisory_xact_lock(int4,int4)'::regprocedure = '" + SCHEMA
                        + ".pg_try_advisory_xact_lock(int4,int4)'::regprocedure AS bound")
                .getFirst()
                .getBoolean("bound");
        assertThat(bound)
                .as("the node resolves the non-waiting execution lock to the counting one")
                .isTrue();
    }

    /**
     * Counts, from now on, the attempts of the node that find the two-integer advisory lock held by the backend
     * {@code holderPid} already taken. The key is read from that backend's granted lock, so that no other key counts.
     */
    void watchHeldLock(int holderPid) throws SQLException {
        try (Statement statement = control.createStatement()) {
            statement.execute("DELETE FROM " + SCHEMA + ".watched");
            int watched = statement.executeUpdate("INSERT INTO " + SCHEMA + ".watched (id, k1, k2)"
                    + " SELECT 1, l.classid::text::bigint, l.objid::text::bigint FROM pg_catalog.pg_locks l"
                    + " WHERE l.pid = " + holderPid + " AND l.locktype = 'advisory' AND l.objsubid = 2 AND l.granted");
            assertThat(watched)
                    .as("the holder holds exactly one two-integer advisory lock")
                    .isEqualTo(1);
        }
    }

    /** How often the node found the watched lock held; a sequence keeps its count across a rollback. */
    long busyAttempts() throws SQLException {
        return counter("busy");
    }

    /** Makes every read of the controlled clock answer the instant, to the microsecond. */
    void pin(Instant at) throws SQLException {
        execute("INSERT INTO " + SCHEMA + ".pinned (id, at) VALUES (1, '" + at.truncatedTo(ChronoUnit.MICROS)
                + "'::timestamptz) ON CONFLICT (id) DO UPDATE SET at = EXCLUDED.at");
    }

    /** Returns every read to the database's own clock. */
    void unpin() throws SQLException {
        execute("DELETE FROM " + SCHEMA + ".pinned");
    }

    /**
     * Moves the pin to the instant at the end of the insert of the one outbox row whose payload carries the reference,
     * so that the reading after the insert differs from the reading before it. The move belongs to the writing
     * transaction and is undone with it.
     */
    void advanceOnInsert(String reference, Instant to) throws SQLException {
        execute("DROP TRIGGER IF EXISTS zz_admission_advance ON outbox");
        execute("CREATE TRIGGER zz_admission_advance AFTER INSERT ON outbox FOR EACH ROW"
                + " WHEN (NEW.payload->>'reference' = '" + reference + "') EXECUTE FUNCTION " + SCHEMA + ".advance('"
                + to.truncatedTo(ChronoUnit.MICROS) + "')");
    }

    /** How often a pinned reading was answered. A sequence is not transactional, so a rollback keeps the count. */
    long reads() throws SQLException {
        return counter("reads");
    }

    private long counter(String sequence) throws SQLException {
        try (Statement statement = control.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM " + SCHEMA + "." + sequence)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = control.createStatement()) {
            statement.execute(sql);
        }
    }

    @Override
    public void close() throws SQLException {
        try {
            for (String sql : List.of(
                    "DROP TRIGGER IF EXISTS zz_admission_advance ON outbox",
                    "DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE")) {
                execute(sql);
            }
        } finally {
            control.close();
        }
    }
}
