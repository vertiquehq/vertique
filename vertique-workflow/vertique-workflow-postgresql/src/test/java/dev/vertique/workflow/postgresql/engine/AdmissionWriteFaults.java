// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DestinationType;
import io.vertx.pgclient.PgConnectOptions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Test-only fault injection for the writes of one bounded call's admission, kept in a schema of its own so that
 * nothing of the production schema is touched and one statement removes it all.
 *
 * <p>An AFTER row trigger on each table the admission writes calls one function. The function counts every write that
 * qualifies, so that a healthy visit shows which points the admission really passes, and it fails only a write of the
 * one visit that a point is armed for, identified by the reference its start command or outbox payload carries.
 * Counting uses sequences, because a sequence value survives the rollback of the transaction that took it: after the
 * segment has been undone, the count still says that the fault was reached, and how often.
 *
 * <p>The time reads are injected the same way. The schema also holds a {@code clock_timestamp()} that the node's
 * connections resolve first through their search path. It passes the real clock through, except that, inside a
 * transaction a trigger has flagged, it fails, returns null or returns an earlier time, but only when the statement
 * asking is the guarded insert of the outbox row or the update that finalizes it.
 */
final class AdmissionWriteFaults implements AutoCloseable {

    private static final String SCHEMA = "zz_rollback";

    /** What a point does to the write it is armed for. */
    private static final String RAISE = "raise";

    /** The statement class a time fault applies to is the end of its mode name. */
    private static final String RAISE_ON_INSERT = "raise_insert";

    private static final String RAISE_ON_UPDATE = "raise_update";
    private static final String NULL_ON_UPDATE = "null_update";
    private static final String BACKWARDS_ON_UPDATE = "back_update";

    /** The sequences that count the time reads of the two guarded statements of the outbox row. */
    private static final List<String> CLOCK_READS = List.of("seen_clock_insert", "seen_clock_update");

    /** Counts the writes of a workflow table whose visit has no resolvable reference: no point could be armed. */
    private static final String UNRESOLVED = "unresolved_reference";

    /**
     * One place the admission can fail: a write of the admission, or a read of the time inside one of its statements.
     */
    enum Point {
        /** The guarded insert of the outbox row has run; its notification is queued. */
        OUTBOX_INSERT("outbox", "INSERT", serviceRow(), "", "", RAISE),
        /** The row is finalized with the time read after the insert's own waits. */
        OUTBOX_ADMIT("outbox", "UPDATE", serviceRow(), "", "", RAISE),
        /** The reply wait is open. */
        WAIT_OPEN("workflow_signal_waits", "INSERT", "", "", "", RAISE),
        /** The recorded side effect is in the history. */
        SIDE_EFFECT_ENTRY("workflow_history", "INSERT", "NEW.entry_type = 'SIDE_EFFECT_RECORDED'", "", "", RAISE),
        /** The timeout timer is stored. */
        TIMER_ROW("workflow_timers", "INSERT", "", "", "", RAISE),
        /** The command that fires the timer is stored. */
        TIMER_COMMAND("workflow_commands", "INSERT", "NEW.kind = 'TIMER'", "", "", RAISE),
        /** The timer is in the history. */
        TIMER_ENTRY("workflow_history", "INSERT", "NEW.entry_type = 'TIMER_SCHEDULED'", "", "", RAISE),
        /** The decision that dispatched the call is in the history. */
        DISPATCH_DECISION(
                "workflow_history",
                "INSERT",
                "NEW.entry_type = 'DECISION'",
                "SIDE_EFFECT_RECORDED",
                "TIMER_SCHEDULED",
                RAISE),
        /** The decision that parks the instance at the wait is in the history. */
        WAIT_DECISION("workflow_history", "INSERT", "NEW.entry_type = 'DECISION'", "TIMER_SCHEDULED", "", RAISE),
        /** The instance is persisted as waiting. */
        WAITING_STATE("workflow_instances", "UPDATE", "NEW.status = 'WAITING'", "", "", RAISE),
        /** The command of the segment is settled, the last write of the segment. */
        SEGMENT_SETTLE("workflow_commands", "UPDATE", "NEW.kind = 'START' AND NEW.state = 'COMPLETE'", "", "", RAISE),
        /** The time read inside the guarded insert fails. */
        CLOCK_PROVISIONAL("workflow_instances", "UPDATE", "NEW.state_json IS NOT NULL", "", "", RAISE_ON_INSERT),
        /** The time read that finalizes the row fails. */
        CLOCK_FINAL_FAILS("outbox", "INSERT", serviceRow(), "", "", RAISE_ON_UPDATE),
        /** The time read that finalizes the row returns no time. */
        CLOCK_FINAL_NULL("outbox", "INSERT", serviceRow(), "", "", NULL_ON_UPDATE),
        /** The time read that finalizes the row returns a time before the one read for the insert. */
        CLOCK_FINAL_BACKWARDS("outbox", "INSERT", serviceRow(), "", "", BACKWARDS_ON_UPDATE);

        private final String table;
        private final String event;
        private final String condition;
        private final String need;
        private final String forbid;
        private final String mode;

        Point(String table, String event, String condition, String need, String forbid, String mode) {
            this.table = table;
            this.event = event;
            this.condition = condition;
            this.need = need;
            this.forbid = forbid;
            this.mode = mode;
        }

        /** Whether the fault returns a bad time, which the statement may read again, rather than failing at once. */
        boolean returnsBadTime() {
            return mode.startsWith("null") || mode.startsWith("back");
        }

        /** The label of the point in reports. */
        String label() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        private String hits() {
            return "hit_" + name().toLowerCase(Locale.ROOT);
        }

        private String seen() {
            return "seen_" + name().toLowerCase(Locale.ROOT);
        }
    }

    private static String serviceRow() {
        return "NEW.destination_type = '" + DestinationType.SERVICE.id() + "'";
    }

    private final Connection connection;

    private AdmissionWriteFaults(Connection connection) {
        this.connection = connection;
    }

    /** Creates the schema, its functions, its counters and one trigger per point, over whatever an earlier run left. */
    static AdmissionWriteFaults install(PostgresContainer db) throws SQLException {
        AdmissionWriteFaults faults = new AdmissionWriteFaults(ParcelFixture.connect(db));
        try {
            faults.create();
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                faults.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
        return faults;
    }

    /**
     * The connect options of the node's pool: the real database with the fault schema first on the search path, so
     * that the node reads time through {@code zz_rollback.clock_timestamp()}.
     */
    PgConnectOptions options(PostgresContainer db) {
        PgConnectOptions options = AdmissionRig.options(db);
        options.addProperty("search_path", SCHEMA + ", public, pg_catalog");
        return options;
    }

    /** Arms a point for the visit whose reference is given; replaces an earlier arming of that point. */
    void arm(Point point, String reference) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO " + SCHEMA
                + ".armed (point, reference, mode) VALUES (?, ?, ?)"
                + " ON CONFLICT (point) DO UPDATE SET reference = EXCLUDED.reference, mode = EXCLUDED.mode")) {
            statement.setString(1, point.name());
            statement.setString(2, reference);
            statement.setString(3, point.mode);
            statement.executeUpdate();
        }
    }

    /**
     * Watches the visit whose reference is given: from now on {@link #unseen()} counts only the writes of the watched
     * visits, so that a point that is reached by the wrong rows, or by rows whose reference cannot be resolved, is
     * still reported as unseen.
     */
    void watch(String reference) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO " + SCHEMA + ".watched (reference) VALUES (?) ON CONFLICT DO NOTHING")) {
            statement.setString(1, reference);
            statement.executeUpdate();
        }
    }

    /** How many writes of a workflow table have been made by a visit whose reference could not be resolved. */
    long unresolved() throws SQLException {
        return value(UNRESOLVED);
    }

    /** Disarms every point, so that a repair runs on the real writes alone. */
    void disarm() throws SQLException {
        exec("TRUNCATE " + SCHEMA + ".armed");
    }

    /** How often the armed fault of the point fired, which no rollback can undo. */
    long hits(Point point) throws SQLException {
        return value(point.hits());
    }

    /**
     * The points that no watched visit has passed since the faults were installed, and the guarded statements whose
     * time read was never seen. A point that is not listed is one the admission really passes for the watched visit.
     * The two time reads cannot name a visit, so they are counted for every visit.
     */
    List<String> unseen() throws SQLException {
        List<String> unseen = new ArrayList<>();
        for (Point point : Point.values()) {
            if (value(point.seen()) == 0) unseen.add(point.label());
        }
        for (String sequence : CLOCK_READS) {
            if (value(sequence) == 0) unseen.add(sequence.replace('_', '-'));
        }
        return unseen;
    }

    /** Whether the connection of a node resolves the clock in the fault schema, asked on that connection. */
    static String boundClockQuery() {
        return "SELECT 'clock_timestamp()'::regprocedure = '" + SCHEMA + ".clock_timestamp()'::regprocedure AS bound";
    }

    @Override
    public void close() throws SQLException {
        try {
            // Dropping the schema with its functions also drops the triggers that call them.
            exec("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        } finally {
            connection.close();
        }
    }

    // --- Installation ---

    private void create() throws SQLException {
        exec("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        exec("CREATE SCHEMA " + SCHEMA);
        exec("CREATE TABLE " + SCHEMA + ".armed (point text PRIMARY KEY, reference text NOT NULL,"
                + " mode text NOT NULL)");
        exec("CREATE TABLE " + SCHEMA + ".watched (reference text PRIMARY KEY)");
        for (Point point : Point.values()) {
            exec("CREATE SEQUENCE " + SCHEMA + "." + point.hits());
            exec("CREATE SEQUENCE " + SCHEMA + "." + point.seen());
        }
        for (String sequence : CLOCK_READS) {
            exec("CREATE SEQUENCE " + SCHEMA + "." + sequence);
        }
        exec("CREATE SEQUENCE " + SCHEMA + "." + UNRESOLVED);
        exec(referenceFunction());
        exec(tripFunction());
        exec(clockFunction());
        for (Point point : Point.values()) {
            exec(trigger(point));
        }
    }

    /**
     * Identify the visit by the original start payload. The instance has no business key, and the fault must
     * match regardless of how the engine stores the current state.
     */
    private static String referenceFunction() {
        return """
                CREATE FUNCTION zz_rollback.reference_of(p_instance uuid) RETURNS text LANGUAGE sql AS $$
                    SELECT c.payload_json->>'reference'
                    FROM workflow_commands c
                    WHERE c.workflow_id = p_instance AND c.kind = 'START'
                    ORDER BY c.seq LIMIT 1
                $$
                """;
    }

    /**
     * The one trigger function. A write counts when it qualifies, which is when the history of its instance already
     * holds the entry a point needs and does not yet hold the one it forbids. It fails, or flags the transaction for a
     * time fault, only when its point is armed for the reference of the visit that wrote it.
     */
    private static String tripFunction() {
        return """
                CREATE FUNCTION zz_rollback.trip() RETURNS trigger LANGUAGE plpgsql AS $$
                DECLARE
                    v_point text := TG_ARGV[0];
                    v_need text := TG_ARGV[1];
                    v_forbid text := TG_ARGV[2];
                    v_row jsonb := pg_catalog.to_jsonb(NEW);
                    v_instance uuid;
                    v_reference text;
                    v_mode text;
                BEGIN
                    IF TG_TABLE_NAME = 'outbox' THEN
                        v_reference := v_row->'payload'->>'reference';
                    ELSE
                        v_instance := coalesce(v_row->>'workflow_id', v_row->>'instance_id', v_row->>'id')::uuid;
                        v_reference := zz_rollback.reference_of(v_instance);
                    END IF;
                    IF v_reference IS NULL THEN
                        PERFORM pg_catalog.nextval('zz_rollback.unresolved_reference'::regclass);
                    END IF;
                    IF v_need <> '' AND NOT EXISTS (SELECT 1 FROM workflow_history h
                            WHERE h.workflow_id = v_instance AND h.entry_type = v_need) THEN
                        RETURN NULL;
                    END IF;
                    IF v_forbid <> '' AND EXISTS (SELECT 1 FROM workflow_history h
                            WHERE h.workflow_id = v_instance AND h.entry_type = v_forbid) THEN
                        RETURN NULL;
                    END IF;
                    IF EXISTS (SELECT 1 FROM zz_rollback.watched w WHERE w.reference = v_reference) THEN
                        PERFORM pg_catalog.nextval(('zz_rollback.seen_' || lower(v_point))::regclass);
                    END IF;
                    SELECT a.mode INTO v_mode FROM zz_rollback.armed a
                    WHERE a.point = v_point AND a.reference = v_reference;
                    IF v_mode IS NULL THEN
                        RETURN NULL;
                    END IF;
                    IF v_mode = 'raise' THEN
                        PERFORM pg_catalog.nextval(('zz_rollback.hit_' || lower(v_point))::regclass);
                        RAISE EXCEPTION 'injected failure after %', v_point;
                    END IF;
                    PERFORM pg_catalog.set_config('zz.clock_mode', v_mode, true);
                    PERFORM pg_catalog.set_config('zz.clock_point', lower(v_point), true);
                    RETURN NULL;
                END $$
                """;
    }

    /**
     * The clock the node's connections resolve first. It counts the reads of the two guarded statements of the outbox
     * row for every visit, and applies a time fault only inside a transaction a trigger has flagged, so that no other
     * read of the node is touched and the fault names the statement that asked.
     */
    private static String clockFunction() {
        return """
                CREATE FUNCTION zz_rollback.clock_timestamp() RETURNS timestamptz LANGUAGE plpgsql VOLATILE AS $$
                DECLARE
                    v_mode text := coalesce(pg_catalog.current_setting('zz.clock_mode', true), '');
                    v_query text := pg_catalog.current_query();
                    v_kind text;
                BEGIN
                    IF v_query ~* 'insert[[:space:]]+into[[:space:]]+([^[:space:]]+[.])?outbox([^a-z_0-9]|$)' THEN
                        v_kind := 'insert';
                    ELSIF v_query ~* '(^|[^a-z_0-9])update[[:space:]]+([^[:space:]]+[.])?outbox([^a-z_0-9]|$)' THEN
                        v_kind := 'update';
                    END IF;
                    IF v_kind IS NOT NULL THEN
                        PERFORM pg_catalog.nextval(('zz_rollback.seen_clock_' || v_kind)::regclass);
                        IF v_mode <> '' AND v_mode LIKE ('%' || v_kind) THEN
                            PERFORM pg_catalog.nextval(
                                    ('zz_rollback.hit_' || pg_catalog.current_setting('zz.clock_point'))::regclass);
                            IF v_mode LIKE 'raise%' THEN
                                RAISE EXCEPTION 'injected time read failure';
                            END IF;
                            IF v_mode LIKE 'null%' THEN
                                RETURN NULL;
                            END IF;
                            RETURN pg_catalog.clock_timestamp() - interval '1 hour';
                        END IF;
                    END IF;
                    RETURN pg_catalog.clock_timestamp();
                END $$
                """;
    }

    private static String trigger(Point point) {
        String when = point.condition.isEmpty() ? "" : " WHEN (" + point.condition + ")";
        return "CREATE TRIGGER zz_" + point.name().toLowerCase(Locale.ROOT) + " AFTER " + point.event + " ON "
                + point.table + " FOR EACH ROW" + when + " EXECUTE FUNCTION " + SCHEMA + ".trip('" + point.name()
                + "', '" + point.need + "', '" + point.forbid + "')";
    }

    // --- Access ---

    private void exec(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** The count of a sequence: how often it was advanced, which a rollback does not undo. */
    private long value(String sequence) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM " + SCHEMA + "." + sequence)) {
            rows.next();
            return rows.getLong(1);
        }
    }
}
