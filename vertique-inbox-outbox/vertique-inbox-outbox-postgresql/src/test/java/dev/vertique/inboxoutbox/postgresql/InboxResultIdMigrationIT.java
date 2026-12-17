// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Proves that the Inbox result-reference migration extends the existing table in place, on a populated
 * database and on a fresh one: one nullable column, with the primary key, the processing-time index and
 * the existing rows unchanged.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class InboxResultIdMigrationIT {

    private static final String LOCATION = "classpath:db/migration/inbox-outbox";
    private static final String VERSION_BEFORE = "002";

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("inbox_result_migration");

    @BeforeEach
    void emptyDatabase() throws SQLException {
        execute("DROP SCHEMA public CASCADE");
        execute("CREATE SCHEMA public");
    }

    @Test
    @DisplayName("an existing table gains the nullable column and keeps its rows, timestamps and file")
    void upgradesPopulatedTable() throws SQLException {
        flyway().target(MigrationVersion.fromVersion(VERSION_BEFORE)).load().migrate();
        execute("INSERT INTO inbox (message_id, source, processed_at) VALUES"
                + " ('legacy-1', 'a', TIMESTAMPTZ '2020-01-02 03:04:05+00'),"
                + " ('legacy-2', 'b', TIMESTAMPTZ '2021-06-07 08:09:10+00')");
        assertEquals(
                List.of(),
                column("SELECT column_name FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = 'inbox' AND column_name = 'result_id'"));
        List<String> rowsBefore = column(
                "SELECT message_id || '|' || source || '|' || processed_at::text" + " FROM inbox ORDER BY message_id");
        List<String> relfilenodeBefore = column("SELECT relfilenode::text FROM pg_class WHERE oid = 'inbox'::regclass");
        List<String> indexesBefore = inboxIndexes();

        flyway().load().migrate();

        assertExtendedTable();
        assertEquals(indexesBefore, inboxIndexes());
        assertEquals(
                rowsBefore,
                column("SELECT message_id || '|' || source || '|' || processed_at::text"
                        + " FROM inbox ORDER BY message_id"));
        assertEquals(List.of("2"), column("SELECT count(*)::text FROM inbox WHERE result_id IS NULL"));
        assertEquals(
                relfilenodeBefore,
                column("SELECT relfilenode::text FROM pg_class WHERE oid = 'inbox'::regclass"),
                "no table rewrite");
    }

    @Test
    @DisplayName("a fresh database has the same column, key and index")
    void migratesFreshDatabase() throws SQLException {
        flyway().load().migrate();

        assertExtendedTable();
    }

    @Test
    @DisplayName("a legacy insert that names no reference still succeeds and stores NULL")
    void legacyInsertNeedsNoReference() throws SQLException {
        flyway().load().migrate();

        execute("INSERT INTO inbox (message_id, source) VALUES ('old-writer', 'a') ON CONFLICT DO NOTHING");

        assertEquals(List.of("1"), column("SELECT count(*)::text FROM inbox WHERE result_id IS NULL"));
    }

    private static void assertExtendedTable() throws SQLException {
        assertEquals(
                List.of("character varying|255|YES|none"),
                column("SELECT data_type || '|' || character_maximum_length || '|' || is_nullable || '|'"
                        + " || COALESCE(column_default, 'none') FROM information_schema.columns"
                        + " WHERE table_schema = 'public' AND table_name = 'inbox' AND column_name = 'result_id'"));
        assertEquals(
                List.of("PRIMARY KEY (message_id, source)"),
                column("SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                        + " WHERE conrelid = 'inbox'::regclass AND contype IN ('p', 'u', 'f')"));
        assertEquals(
                List.of(
                        "CREATE INDEX idx_inbox_processed_at ON public.inbox USING btree (processed_at)",
                        "CREATE UNIQUE INDEX inbox_pkey ON public.inbox USING btree (message_id, source)"),
                inboxIndexes());
    }

    private static List<String> inboxIndexes() throws SQLException {
        return column("SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'inbox'"
                + " ORDER BY indexname");
    }

    private static FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(db.jdbcUrl(), db.username(), db.password())
                .locations(LOCATION);
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = jdbc();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static List<String> column(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection connection = jdbc();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(db.jdbcUrl(), db.username(), db.password());
    }
}
