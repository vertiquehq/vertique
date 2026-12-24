// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.AdmissionRig.await;
import static org.assertj.core.api.Assertions.assertThat;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.workflow.config.WorkflowRecordingConfig;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.executor.PgWorkflowCommandRepository;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgConnection;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Independent blocks for the timing proofs: locks the test takes or queues for on a connection of its own, a trigger
 * that parks one write on an advisory lock the test holds, and a listener that sees what the database announces.
 *
 * <p>Each one is observed from outside through the lock table, never assumed, and each wait on one of them is made
 * through the instance's progress check so that a visit the driver refuses fails with its stored error instead of
 * waiting for a block it will never reach.
 */
final class AdmissionBarriers {

    private static final String CHANNEL = "transactional_outbox_channel";

    private AdmissionBarriers() {}

    /**
     * A lock held, or queued for, by a transaction of the test. A request queued behind a transaction is granted at
     * the moment that transaction ends, ahead of anything that only tries the lock later.
     */
    static final class Hold implements AutoCloseable {
        private final AdmissionRig rig;
        private final SqlConnection connection;
        private final Transaction transaction;
        private final int pid;
        private final Future<?> request;
        private boolean released;

        private Hold(AdmissionRig rig, Function<SqlConnection, Future<?>> acquire) {
            this.rig = rig;
            this.connection = await(rig.pool.getConnection());
            this.pid = await(connection.query("SELECT pg_backend_pid() AS pid").execute())
                    .iterator()
                    .next()
                    .getInteger("pid");
            this.transaction = await(connection.begin());
            this.request = acquire.apply(connection);
        }

        /** The table lock that stops an insert into the outbox and nothing that only reads it. */
        static Hold table(AdmissionRig rig) {
            return new Hold(rig, connection -> connection
                    .query("LOCK TABLE outbox IN SHARE ROW EXCLUSIVE MODE")
                    .execute());
        }

        /** The execution lock of the instance, with a wait long enough to stay queued behind a stalled segment. */
        static Hold instance(AdmissionRig rig, WorkflowInstanceId id) {
            PgWorkflowCommandRepository commands = new PgWorkflowCommandRepository(
                    rig.pool,
                    new PgDbExceptionMapper(),
                    DbSchemas.empty(),
                    new WorkflowRecordingConfig(600_000L, 262_144, 100));
            return new Hold(rig, connection -> commands.lockInstance(id, connection));
        }

        /** The backend that holds, or waits for, the lock. */
        int pid() {
            return pid;
        }

        /** Whether the request waits behind another transaction. */
        boolean queued() {
            return rig.rows("SELECT count(*) AS n FROM pg_locks WHERE NOT granted AND pid = $1", pid)
                            .getFirst()
                            .getLong("n")
                    > 0;
        }

        /** Whether the lock is held; a request that failed fails the test. */
        boolean granted() {
            if (request.failed()) {
                throw new AssertionError("The lock request failed", request.cause());
            }
            return request.succeeded();
        }

        /** Gives the lock up. */
        void release() {
            if (released) {
                return;
            }
            released = true;
            try {
                if (request.succeeded()) {
                    await(transaction.rollback());
                } else {
                    await(rig.pool
                            .preparedQuery("SELECT pg_terminate_backend($1)")
                            .execute(Tuple.of(pid)));
                }
            } finally {
                try {
                    await(connection.close());
                } catch (AssertionError ignored) {
                    // the backend was ended and the connection is already gone
                }
            }
        }

        @Override
        public void close() {
            release();
        }
    }

    /**
     * A trigger that parks one write on an advisory lock the test holds, until the test releases it. The parked write
     * is observed as an ungranted advisory lock request, and the trigger counts, on a sequence that survives a
     * rollback, how often a write reached it.
     */
    static final class Stall implements AutoCloseable {
        private final Connection holder;
        private final long key;
        private final String name;
        private final String table;
        private boolean released;

        /** Parks the insert of the outbox row whose payload carries the reference, after the row exists. */
        static Stall onOutbox(PostgresContainer db, long key, String reference) throws SQLException {
            return new Stall(db, key, "outbox", "AFTER INSERT", "NEW.payload->>'reference' = '" + reference + "'");
        }

        /** Parks the write of a wait of the instance, which comes after the admission and before its timer. */
        static Stall onWait(PostgresContainer db, long key, WorkflowInstanceId id) throws SQLException {
            return new Stall(
                    db,
                    key,
                    "workflow_signal_waits",
                    "BEFORE INSERT OR UPDATE",
                    "NEW.instance_id = '" + id.value() + "'");
        }

        private Stall(PostgresContainer db, long key, String table, String timing, String when) throws SQLException {
            this.holder = ParcelFixture.connect(db);
            this.key = key;
            this.table = table;
            this.name = "admission_stall_" + key;
            try (Statement statement = holder.createStatement()) {
                statement.execute("CREATE SEQUENCE " + name + "_reached");
                statement.execute("CREATE FUNCTION " + name + "() RETURNS trigger LANGUAGE plpgsql AS $$"
                        + " BEGIN PERFORM pg_catalog.nextval('" + name + "_reached');"
                        + " PERFORM pg_catalog.pg_advisory_lock(" + key + ");"
                        + " PERFORM pg_catalog.pg_advisory_unlock(" + key + ");"
                        + " RETURN NEW; END $$");
                statement.execute("CREATE TRIGGER " + name + " " + timing + " ON " + table + " FOR EACH ROW WHEN ("
                        + when + ") EXECUTE FUNCTION " + name + "()");
                statement.execute("SELECT pg_catalog.pg_advisory_lock(" + key + ")");
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    close();
                } catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
        }

        /** Whether a write waits at the trigger right now. */
        boolean blocked() {
            try (Statement statement = holder.createStatement();
                    ResultSet rows = statement.executeQuery("SELECT 1 FROM pg_locks WHERE locktype = 'advisory'"
                            + " AND NOT granted AND classid = 0 AND objid = " + key)) {
                return rows.next();
            } catch (SQLException e) {
                throw new AssertionError("Cannot read the lock table", e);
            }
        }

        /** How often a write reached the trigger. */
        long reached() {
            try (Statement statement = holder.createStatement();
                    ResultSet rows = statement.executeQuery(
                            "SELECT CASE WHEN is_called THEN last_value ELSE 0 END" + " FROM " + name + "_reached")) {
                rows.next();
                return rows.getLong(1);
            } catch (SQLException e) {
                throw new AssertionError("Cannot read the trigger count", e);
            }
        }

        /** Lets the parked write go on. */
        void release() {
            if (released) {
                return;
            }
            released = true;
            try (Statement statement = holder.createStatement()) {
                statement.execute("SELECT pg_catalog.pg_advisory_unlock(" + key + ")");
            } catch (SQLException e) {
                throw new AssertionError("Cannot release the stall", e);
            }
        }

        @Override
        public void close() throws SQLException {
            try {
                if (!released) {
                    released = true;
                    try (Statement statement = holder.createStatement()) {
                        statement.execute("SELECT pg_catalog.pg_advisory_unlock_all()");
                    }
                }
                try (Statement statement = holder.createStatement()) {
                    statement.execute("DROP TRIGGER IF EXISTS " + name + " ON " + table);
                    statement.execute("DROP FUNCTION IF EXISTS " + name + "()");
                    statement.execute("DROP SEQUENCE IF EXISTS " + name + "_reached");
                }
            } finally {
                holder.close();
            }
        }
    }

    /**
     * A session that listens to the announcements of new outbox rows from before the visit starts. Nothing is
     * waited for in vain: after the evidence is in, the test announces a sentinel itself, and every announcement
     * committed earlier has reached the session before it.
     */
    static final class Notifications implements AutoCloseable {
        private final PgConnection connection;
        private final List<String> payloads = new CopyOnWriteArrayList<>();

        private Notifications(PgConnection connection) {
            this.connection = connection;
        }

        static Notifications listen(Vertx vertx, PostgresContainer db) {
            Notifications notifications =
                    new Notifications(await(PgConnection.connect(vertx, AdmissionRig.options(db))));
            notifications.connection.notificationHandler(notification -> {
                if (CHANNEL.equals(notification.getChannel())) {
                    notifications.payloads.add(notification.getPayload());
                }
            });
            await(notifications.connection.query("LISTEN " + CHANNEL).execute());
            return notifications;
        }

        /** Asserts that exactly the given outbox row was announced up to a sentinel sent now. */
        void assertAnnounced(AdmissionRig rig, long entryId) {
            rig.exec("SELECT pg_notify('" + CHANNEL + "', 'sentinel')");
            AdmissionRig.until("the sentinel announcement", () -> payloads.contains("sentinel"));
            assertThat(payloads)
                    .as("only the row stored settled was announced")
                    .containsExactly(Long.toString(entryId), "sentinel");
        }

        @Override
        public void close() {
            await(connection.close());
        }
    }
}
