// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Proves the schema for execution and schedule administration against a database that already holds job executions:
 * the replay link columns, the managed control columns of a schedule, and the keyset indexes.
 *
 * <p>The container starts without a migration so the test controls the target version: it migrates to the version
 * before the change, seeds an execution, and each test applies the rest.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class JobAdministrationSchemaMigrationIT {

    private static final String JOB_MIGRATIONS = "classpath:db/migration/job";
    private static final String VERSION_BEFORE = "004";
    private static final String SCRIPT = "/db/migration/job/V005__drop_job_schedules_max_attempts.sql";

    private static final Map<String, String> INDEXES = Map.of(
            "idx_job_executions_scope_created", "job_executions USING btree (scope_key, created_at DESC, id DESC)",
            "idx_job_executions_created", "job_executions USING btree (created_at DESC, id DESC)",
            "idx_job_logs_execution_id", "job_logs USING btree (execution_id, id DESC)");

    private static final String REQUEST = "'00000000-0000-7000-8000-000000000001'";
    private static final String EXECUTION = "'00000000-0000-7000-8000-000000000002'";

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("job_administration_migration");

    private String relfilenodeBefore;

    @BeforeEach
    void givenThePreviousVersionWithAnExecution() throws SQLException {
        // The container is shared by the tests of this class, so start each from an empty schema.
        flyway().cleanDisabled(false).load().clean();
        flyway().target(MigrationVersion.fromVersion(VERSION_BEFORE)).load().migrate();
        execute("INSERT INTO job_executions (id, job_id, job_type, handler, state)"
                + " VALUES ('00000000-0000-7000-8000-0000000000aa', 'legacy', 'DELAYED', 'job.delayed.legacy',"
                + " 'DEAD_LETTER')");
        execute("INSERT INTO job_schedules (job_id, cron_expression, enabled)"
                + " VALUES ('nightly', '0 0 3 * * *', FALSE)");
        execute("INSERT INTO job_server_heartbeats (server_id) VALUES ('legacy-node')");
        relfilenodeBefore = scalar("SELECT relfilenode FROM pg_class WHERE oid = 'job_executions'::regclass");
    }

    @Test
    @DisplayName("the replay links are nullable UUIDs that existing rows read as null, without a table rewrite")
    void addsReplayLinksWithoutRewrite() throws SQLException {
        migrate();

        assertEquals(
                "2",
                scalar("SELECT count(*) FROM information_schema.columns WHERE table_name = 'job_executions'"
                        + " AND column_name IN ('retry_of_execution_id', 'retry_execution_id')"
                        + " AND data_type = 'uuid' AND is_nullable = 'YES' AND column_default IS NULL"));
        assertEquals(
                "1",
                scalar("SELECT count(*) FROM job_executions"
                        + " WHERE retry_of_execution_id IS NULL AND retry_execution_id IS NULL"));
        assertEquals(
                relfilenodeBefore, scalar("SELECT relfilenode FROM pg_class WHERE oid = 'job_executions'::regclass"));
    }

    @Test
    @DisplayName("a replay link may name an execution that does not exist")
    void replayLinksAreNotForeignKeys() throws SQLException {
        migrate();

        assertDoesNotThrow(() -> execute("UPDATE job_executions SET retry_of_execution_id = " + REQUEST
                + ", retry_execution_id = " + EXECUTION));
    }

    @Test
    @DisplayName("the control columns are nullable and have no default")
    void addsNullableControlColumns() throws SQLException {
        migrate();

        assertEquals(
                "2",
                scalar("SELECT count(*) FROM information_schema.columns WHERE table_name = 'job_schedules'"
                        + " AND is_nullable = 'YES' AND column_default IS NULL"
                        + " AND ((column_name = 'revision' AND data_type = 'bigint')"
                        + " OR (column_name = 'resumed_at' AND data_type = 'timestamp with time zone'))"));
    }

    @Test
    @DisplayName("the heartbeat timeout is a nullable bigint without a default, and an existing row reads null")
    void addsNullableHeartbeatTimeout() throws SQLException {
        migrate();

        assertEquals(
                "1",
                scalar("SELECT count(*) FROM information_schema.columns WHERE table_name = 'job_server_heartbeats'"
                        + " AND column_name = 'heartbeat_timeout_ms' AND data_type = 'bigint'"
                        + " AND is_nullable = 'YES' AND column_default IS NULL"));
        assertEquals(
                "1",
                scalar("SELECT count(*) FROM job_server_heartbeats"
                        + " WHERE server_id = 'legacy-node' AND heartbeat_timeout_ms IS NULL"));
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, Long.MIN_VALUE})
    @DisplayName("a heartbeat timeout that is not positive is refused")
    void nonPositiveHeartbeatTimeoutIsRefused(long timeoutMs) throws SQLException {
        migrate();

        assertSqlState("23514", "UPDATE job_server_heartbeats SET heartbeat_timeout_ms = " + timeoutMs);
    }

    @Test
    @DisplayName("a rerun of the script keeps a published heartbeat timeout")
    void rerunKeepsHeartbeatTimeout() throws SQLException {
        migrate();
        execute("UPDATE job_server_heartbeats SET heartbeat_timeout_ms = 30000");

        execute(readMigrationScript());

        assertEquals("30000", scalar("SELECT heartbeat_timeout_ms FROM job_server_heartbeats"));
    }

    @Test
    @DisplayName("the owner table is keyed by job, has no foreign key and allows an owner without an expiry")
    void createsOwnerTable() throws SQLException {
        migrate();

        assertEquals(
                "execution_id:uuid:NO,job_id:character varying:NO,node_id:character varying:NO,"
                        + "reserved_until:timestamp with time zone:YES",
                scalar(
                        "SELECT string_agg(column_name || ':' || data_type || ':' || is_nullable, ',' ORDER BY column_name)"
                                + " FROM information_schema.columns WHERE table_name = 'job_cron_owners'"));
        assertEquals(
                "PRIMARY KEY (job_id)",
                scalar("SELECT string_agg(pg_get_constraintdef(oid), ',') FROM pg_constraint"
                        + " WHERE conrelid = 'job_cron_owners'::regclass AND contype IN ('p', 'f')"));
    }

    @Test
    @DisplayName("a rerun of the script keeps a stored owner")
    void rerunKeepsOwner() throws SQLException {
        migrate();
        execute("INSERT INTO job_cron_owners (job_id, execution_id, node_id) VALUES ('nightly', " + EXECUTION
                + ", 'node-a')");

        execute(readMigrationScript());

        assertEquals(
                "1",
                scalar("SELECT count(*) FROM job_cron_owners WHERE node_id = 'node-a' AND reserved_until IS NULL"));
    }

    @Test
    @DisplayName("an existing schedule stays unmanaged and keeps its enabled flag")
    void existingScheduleStaysUnmanaged() throws SQLException {
        migrate();

        assertEquals(
                "1",
                scalar("SELECT count(*) FROM job_schedules WHERE job_id = 'nightly' AND NOT enabled"
                        + " AND revision IS NULL AND resumed_at IS NULL"));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1L, Long.MIN_VALUE})
    @DisplayName("a negative revision is refused")
    void negativeRevisionIsRefused(long revision) throws SQLException {
        migrate();

        assertSqlState("23514", "UPDATE job_schedules SET revision = " + revision + " WHERE job_id = 'nightly'");
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, Long.MAX_VALUE})
    @DisplayName("the whole nonnegative revision range is stored")
    void nonnegativeRevisionIsStored(long revision) throws SQLException {
        migrate();

        execute("UPDATE job_schedules SET revision = " + revision + " WHERE job_id = 'nightly'");

        assertEquals(Long.toString(revision), scalar("SELECT revision FROM job_schedules WHERE job_id = 'nightly'"));
    }

    @Test
    @DisplayName("one nominal cron fire time still admits one execution, and fires without one do not collide")
    void nominalUniquenessIsUnchanged() throws SQLException {
        migrate();
        String nominal = "INSERT INTO job_executions (job_id, job_type, handler, state, scheduled_at)"
                + " VALUES ('nightly', 'CRON', 'job.cron.nightly', 'PROCESSING', '2026-01-01T00:00:00Z')";
        String manual = "INSERT INTO job_executions (job_id, job_type, handler, state)"
                + " VALUES ('nightly', 'CRON', 'job.cron.nightly', 'PROCESSING')";

        execute(nominal);
        assertSqlState("23505", nominal);
        execute(manual);
        execute(manual);

        assertEquals(
                "2", scalar("SELECT count(*) FROM job_executions WHERE job_id = 'nightly' AND scheduled_at IS NULL"));
    }

    @Test
    @DisplayName("the keyset indexes exist with their exact keys and are valid")
    void createsValidIndexes() throws SQLException {
        migrate();

        assertIndexes();
    }

    @Test
    @DisplayName("a rerun of the script keeps the schema and the stored control state")
    void rerunSucceeds() throws SQLException {
        migrate();
        execute("UPDATE job_schedules SET revision = 5, resumed_at = '2026-01-01T00:00:00Z' WHERE job_id = 'nightly'");

        execute(readMigrationScript());

        assertIndexes();
        assertEquals(
                "1",
                scalar("SELECT count(*) FROM job_schedules WHERE job_id = 'nightly' AND NOT enabled AND revision = 5"
                        + " AND resumed_at = '2026-01-01T00:00:00Z'"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"idx_job_executions_scope_created", "idx_job_executions_created", "idx_job_logs_execution_id"})
    @DisplayName("a rerun replaces an index that was left invalid")
    void rerunReplacesAnInvalidIndex(String index) throws SQLException {
        migrate();
        // The state a cancelled concurrent build leaves behind.
        execute("UPDATE pg_index SET indisvalid = false WHERE indexrelid = to_regclass('" + index + "')");

        execute(readMigrationScript());

        assertIndexes();
    }

    @Test
    @DisplayName("indexes built concurrently ahead of the upgrade are kept as they are")
    void keepsPrebuiltIndexes() throws SQLException {
        execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_executions_scope_created"
                + " ON job_executions (scope_key, created_at DESC, id DESC)");
        execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_executions_created"
                + " ON job_executions (created_at DESC, id DESC)");
        execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_logs_execution_id"
                + " ON job_logs (execution_id, id DESC)");
        String oidsBefore = indexOids();

        migrate();

        assertIndexes();
        assertEquals(oidsBefore, indexOids());
    }

    // --- Helpers ---

    private static void assertIndexes() throws SQLException {
        for (var index : INDEXES.entrySet()) {
            // The table name in the definition is schema-qualified, so strip the schema.
            assertEquals(
                    "true " + index.getValue(),
                    scalar("SELECT indisvalid::text || ' ' || regexp_replace(pg_get_indexdef(indexrelid),"
                            + " '^.* ON (\\w+\\.)?', '') FROM pg_index WHERE indexrelid = to_regclass('"
                            + index.getKey() + "')"),
                    index.getKey());
        }
    }

    private static String indexOids() throws SQLException {
        return scalar("SELECT string_agg(oid::text, ',' ORDER BY relname) FROM pg_class WHERE relname IN"
                + " ('idx_job_executions_scope_created', 'idx_job_executions_created', 'idx_job_logs_execution_id')");
    }

    private static void assertSqlState(String expected, String sql) {
        SQLException refused = assertThrows(SQLException.class, () -> execute(sql));
        assertEquals(expected, refused.getSQLState(), refused.getMessage());
    }

    private static void migrate() {
        flyway().load().migrate();
    }

    private static String readMigrationScript() throws SQLException {
        try (InputStream in = JobAdministrationSchemaMigrationIT.class.getResourceAsStream(SCRIPT)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new SQLException(e);
        }
    }

    private static FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations(JOB_MIGRATIONS);
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = jdbc();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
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
