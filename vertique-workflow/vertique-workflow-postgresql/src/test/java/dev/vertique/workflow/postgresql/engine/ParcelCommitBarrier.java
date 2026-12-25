// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import dev.vertique.db.test.PostgresContainer;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Holds the commit of the transaction that writes one call's outbox row at its last step, after every write of that
 * transaction is done and before any of it is visible. A deferred constraint trigger on the outbox table takes a
 * transaction-level advisory lock that the test connection already holds, so the commit blocks until the test
 * releases it. At that point the trigger also records whether the wait entry and the timer were written by the very
 * transaction that is about to commit, which the test reads after the release.
 */
final class ParcelCommitBarrier implements AutoCloseable {

    private static final long LOCK_KEY = 7_302_011L;

    private final Connection holder;

    private boolean locked;

    ParcelCommitBarrier(PostgresContainer db, String reference) throws SQLException {
        this.holder = ParcelFixture.connect(db);
        try (Statement statement = holder.createStatement()) {
            statement.execute("""
                    CREATE TABLE parcel_commit_probe (
                        outbox_id bigint NOT NULL,
                        wait_same_tx boolean NOT NULL,
                        timer_same_tx boolean NOT NULL,
                        instance_same_tx boolean NOT NULL)
                    """);
            statement.execute("""
                    CREATE FUNCTION parcel_commit_barrier() RETURNS trigger LANGUAGE plpgsql AS $$
                    DECLARE
                        current_xid text := (txid_current() %% 4294967296)::text;
                        workflow text := NEW.headers->>'x-workflow-id';
                    BEGIN
                        IF NEW.payload->>'reference' = '%s' THEN
                            INSERT INTO parcel_commit_probe VALUES (
                                NEW.id,
                                EXISTS (SELECT 1 FROM workflow_signal_waits
                                        WHERE instance_id::text = workflow AND xmin::text = current_xid),
                                EXISTS (SELECT 1 FROM workflow_timers
                                        WHERE workflow_id::text = workflow AND xmin::text = current_xid),
                                EXISTS (SELECT 1 FROM workflow_instances
                                        WHERE id::text = workflow AND xmin::text = current_xid));
                            PERFORM pg_advisory_xact_lock(%d);
                        END IF;
                        RETURN NULL;
                    END $$
                    """.formatted(reference, LOCK_KEY));
            statement.execute("""
                    CREATE CONSTRAINT TRIGGER parcel_commit_barrier AFTER INSERT ON outbox
                    DEFERRABLE INITIALLY DEFERRED
                    FOR EACH ROW EXECUTE FUNCTION parcel_commit_barrier()
                    """);
            statement.execute("SELECT pg_advisory_lock(" + LOCK_KEY + ")");
            locked = true;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                holder.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /** Whether a commit is waiting on the barrier right now. */
    boolean commitIsBlocked() {
        try (Statement statement = holder.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND NOT granted AND objid = " + LOCK_KEY)) {
            return rows.next();
        } catch (SQLException e) {
            throw new AssertionError("Cannot read the lock table", e);
        }
    }

    /** Lets the blocked commit finish. */
    void release() throws SQLException {
        if (locked) {
            locked = false;
            try (Statement statement = holder.createStatement()) {
                statement.execute("SELECT pg_advisory_unlock(" + LOCK_KEY + ")");
            }
        }
    }

    /** What the trigger recorded about the transaction that wrote the row: wait, timer and instance, in that order. */
    boolean[] sameTransaction() throws SQLException {
        try (Statement statement = holder.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT wait_same_tx, timer_same_tx, instance_same_tx FROM parcel_commit_probe")) {
            if (!rows.next()) {
                throw new AssertionError("The barrier recorded nothing");
            }
            boolean[] result = {rows.getBoolean(1), rows.getBoolean(2), rows.getBoolean(3)};
            if (rows.next()) {
                throw new AssertionError("The barrier recorded more than one row");
            }
            return result;
        }
    }

    @Override
    public void close() throws SQLException {
        try {
            release();
            try (Statement statement = holder.createStatement()) {
                statement.execute("DROP TRIGGER IF EXISTS parcel_commit_barrier ON outbox");
                statement.execute("DROP FUNCTION IF EXISTS parcel_commit_barrier()");
                statement.execute("DROP TABLE IF EXISTS parcel_commit_probe");
            }
        } finally {
            holder.close();
        }
    }
}
