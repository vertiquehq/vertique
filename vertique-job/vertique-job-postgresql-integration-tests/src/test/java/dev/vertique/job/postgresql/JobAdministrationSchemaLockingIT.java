// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Proves that the administration schema migration never waits for a table lock: against a transaction that is halfway
 * through taking its own locks it is refused before its first DDL statement, the transaction then finishes, and a
 * later attempt succeeds.
 *
 * <p>Each scenario holds the first lock of the competing transaction on its own connection and runs the migration on
 * the test thread, so the interleaving is fixed without sleeps. A migration that waited would fail with a lock timeout
 * instead of the asserted refusal. An event trigger counts DDL statements in a sequence, which a rollback does not
 * undo.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class JobAdministrationSchemaLockingIT {

    private static final String JOB_MIGRATIONS = "classpath:db/migration/job";
    private static final String VERSION_BEFORE = "004";
    private static final String EXECUTION = "'00000000-0000-7000-8000-0000000000aa'";

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("job_administration_locking");

    @BeforeEach
    void givenThePreviousVersionWithDataAndADdlProbe() throws SQLException {
        flyway().cleanDisabled(false).load().clean();
        flyway().target(MigrationVersion.fromVersion(VERSION_BEFORE)).load().migrate();
        execute("INSERT INTO job_executions (id, job_id, job_type, handler, state) VALUES (" + EXECUTION
                + ", 'legacy', 'DELAYED', 'job.delayed.legacy', 'DEAD_LETTER')");
        execute("INSERT INTO job_logs (execution_id, level, message) VALUES (" + EXECUTION + ", 'INFO', 'seeded')");
        execute("INSERT INTO job_schedules (job_id, cron_expression) VALUES ('nightly', '0 0 3 * * *')");
    }

    @AfterEach
    void removeTheDdlProbe() throws SQLException {
        execute("DROP EVENT TRIGGER IF EXISTS ddl_probe");
        execute("DROP FUNCTION IF EXISTS public.ddl_probe()");
        execute("DROP SEQUENCE IF EXISTS public.ddl_probe");
    }

    @Test
    @DisplayName("a log writer that has not reached its foreign key check yet refuses the migration and completes")
    void logWriter() throws SQLException {
        installDdlProbe();
        try (Connection writer = transaction()) {
            execute(writer, "LOCK TABLE job_logs IN ROW EXCLUSIVE MODE");

            assertRefusedBeforeDdl("job_logs");

            execute(
                    writer,
                    "INSERT INTO job_logs (execution_id, level, message) VALUES (" + EXECUTION
                            + ", 'INFO', 'concurrent')");
            writer.commit();
        }

        assertRetrySucceeds();
        assertEquals("2", scalar("SELECT count(*) FROM job_logs"));
    }

    @Test
    @DisplayName("a purge that has not reached its cascade to the logs yet refuses the migration and completes")
    void cascadingPurge() throws SQLException {
        installDdlProbe();
        try (Connection purge = transaction()) {
            execute(purge, "LOCK TABLE job_executions IN ROW EXCLUSIVE MODE");

            assertRefusedBeforeDdl("job_executions");

            execute(purge, "DELETE FROM job_executions WHERE id = " + EXECUTION);
            purge.commit();
        }

        assertRetrySucceeds();
        assertEquals("0", scalar("SELECT count(*) FROM job_logs"));
    }

    @Test
    @DisplayName("an admission that holds its schedule row refuses the migration and still inserts its execution")
    void scheduleAdmission() throws SQLException {
        installDdlProbe();
        try (Connection admission = transaction()) {
            execute(admission, "SELECT 1 FROM job_schedules WHERE job_id = 'nightly' FOR UPDATE");

            assertRefusedBeforeDdl("job_schedules");

            execute(
                    admission,
                    "INSERT INTO job_executions (job_id, job_type, handler, state)"
                            + " VALUES ('nightly', 'CRON', 'job.cron.nightly', 'PROCESSING')");
            admission.commit();
        }

        assertRetrySucceeds();
        assertEquals("1", scalar("SELECT count(*) FROM job_executions WHERE job_id = 'nightly'"));
    }

    @Test
    @DisplayName("an admission that holds its heartbeat row refuses the migration and still inserts its execution")
    void heartbeatHolder() throws SQLException {
        execute("INSERT INTO job_server_heartbeats (server_id) VALUES ('node-a')");
        installDdlProbe();
        try (Connection admission = transaction()) {
            execute(admission, "SELECT 1 FROM job_server_heartbeats WHERE server_id = 'node-a' FOR KEY SHARE");

            assertRefusedBeforeDdl("job_server_heartbeats");

            execute(
                    admission,
                    "INSERT INTO job_executions (job_id, job_type, handler, state)"
                            + " VALUES ('nightly', 'CRON', 'job.cron.nightly', 'PROCESSING')");
            admission.commit();
        }

        assertRetrySucceeds();
        assertEquals("1", scalar("SELECT count(*) FROM job_executions WHERE job_id = 'nightly'"));
    }

    @Test
    @DisplayName("a log reader refuses the migration while the logs index is invalid, before the index is dropped")
    void logReaderWithAnInvalidIndex() throws SQLException {
        execute("CREATE INDEX idx_job_logs_execution_id ON job_logs (execution_id, id DESC)");
        // The state a cancelled concurrent build leaves behind.
        execute("UPDATE pg_index SET indisvalid = false"
                + " WHERE indexrelid = to_regclass('idx_job_logs_execution_id')");
        installDdlProbe();
        try (Connection reader = transaction()) {
            execute(reader, "SELECT count(*) FROM job_logs");

            assertRefusedBeforeDdl("job_logs");

            execute(reader, "SELECT count(*) FROM job_executions");
            reader.commit();
        }

        assertRetrySucceeds();
        assertEquals(
                "true",
                scalar("SELECT indisvalid::text FROM pg_index"
                        + " WHERE indexrelid = to_regclass('idx_job_logs_execution_id')"));
    }

    // --- Helpers ---

    private static void assertRefusedBeforeDdl(String table) throws SQLException {
        Exception failure = assertThrows(Exception.class, () -> flyway().load().migrate());
        SQLException refused = sqlCause(failure);
        assertEquals("55P03", refused.getSQLState(), refused.getMessage());
        // A lock timeout has the same SQLSTATE; only a NOWAIT refusal has this message.
        assertTrue(
                refused.getMessage().contains("could not obtain lock on relation \"" + table + "\""),
                refused.getMessage());
        assertEquals("false", scalar("SELECT is_called::text FROM public.ddl_probe"));
    }

    private static void assertRetrySucceeds() throws SQLException {
        flyway().load().migrate();
        assertEquals("true", scalar("SELECT is_called::text FROM public.ddl_probe"));
        assertEquals(
                "2",
                scalar("SELECT count(*) FROM information_schema.columns WHERE table_name = 'job_executions'"
                        + " AND column_name IN ('retry_of_execution_id', 'retry_execution_id')"));
    }

    private static SQLException sqlCause(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql;
            }
        }
        throw new AssertionError("no SQLException in the cause chain", failure);
    }

    private static void installDdlProbe() throws SQLException {
        execute("CREATE SEQUENCE public.ddl_probe");
        execute("CREATE FUNCTION public.ddl_probe() RETURNS event_trigger LANGUAGE plpgsql"
                + " AS $$ BEGIN PERFORM nextval('public.ddl_probe'); END $$");
        execute("CREATE EVENT TRIGGER ddl_probe ON ddl_command_start"
                + " WHEN TAG IN ('ALTER TABLE', 'CREATE INDEX', 'DROP INDEX') EXECUTE FUNCTION public.ddl_probe()");
    }

    private static FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations(JOB_MIGRATIONS);
    }

    /** A connection in an open transaction, whose own statements fail instead of hanging if a lock is left behind. */
    private static Connection transaction() throws SQLException {
        Connection connection = jdbc();
        connection.setAutoCommit(false);
        execute(connection, "SET LOCAL statement_timeout = '10s'");
        return connection;
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = jdbc()) {
            execute(connection, sql);
        }
    }

    private static String scalar(String sql) throws SQLException {
        try (Connection connection = jdbc();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            return rows.next() ? rows.getString(1) : null;
        }
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(db.jdbcUrl(), db.username(), db.password());
    }
}
