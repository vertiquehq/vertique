// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.await;
import static dev.vertique.inboxoutbox.postgresql.OutboxFixture.failureOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.db.exception.QueryTimeoutException;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.pgclient.PgBuilder;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The statement bound of the stale-lease recovery and the four cleanups against a real PostgreSQL.
 *
 * <p>A statement-level trigger on both tables records the limits in force while the statement runs, so the tests
 * read the effective {@code statement_timeout} instead of waiting a minute for it. Each test uses a pool of one
 * connection, so the next statement provably runs on the connection the maintenance statement used.
 */
@ExtendWith(DatabaseExtension.class)
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class PgOutboxMaintenanceTimeoutIT {

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("outbox_maintenance_timeout")
            .withMigration("classpath:db/migration/inbox-outbox");

    private static final String SEEN =
            "SELECT string_agg(op || '=' || st || '/' || idle, ',' ORDER BY seq) FROM zz_seen";

    /** The five maintenance statements in the order {@link #runAll} runs them, with the limit each should see. */
    private static final String ALL_OPERATIONS = "outboxUPDATE=%1$s/10s,outboxDELETE=%1$s/10s,"
            + "outboxDELETE=%1$s/10s,outboxDELETE=%1$s/10s,inboxDELETE=%1$s/10s";

    static Vertx vertx;
    static OutboxFixture fixture;
    private Pool pool;

    @BeforeAll
    static void setUp() throws Exception {
        vertx = Vertx.vertx();
        fixture = new OutboxFixture(db, vertx);
        fixture.exec("CREATE TABLE zz_seen (seq serial, op text, st text, idle text)");
        fixture.exec("CREATE FUNCTION zz_record() RETURNS trigger AS $$ BEGIN"
                + " INSERT INTO zz_seen (op, st, idle) VALUES (TG_TABLE_NAME || TG_OP,"
                + " current_setting('statement_timeout'), current_setting('idle_in_transaction_session_timeout'));"
                + " RETURN NULL; END; $$ LANGUAGE plpgsql");
        fixture.exec("CREATE FUNCTION zz_slow() RETURNS trigger AS $$ BEGIN PERFORM pg_sleep(4); RETURN NULL; END;"
                + " $$ LANGUAGE plpgsql");
        fixture.exec("CREATE TRIGGER zz_outbox_update BEFORE UPDATE ON outbox"
                + " FOR EACH STATEMENT EXECUTE FUNCTION zz_record()");
        fixture.exec("CREATE TRIGGER zz_outbox_delete BEFORE DELETE ON outbox"
                + " FOR EACH STATEMENT EXECUTE FUNCTION zz_record()");
        fixture.exec("CREATE TRIGGER zz_inbox_delete BEFORE DELETE ON inbox"
                + " FOR EACH STATEMENT EXECUTE FUNCTION zz_record()");
    }

    @AfterAll
    static void tearDown() throws Exception {
        fixture.close();
        await(vertx.close());
    }

    @BeforeEach
    void clearRecords() throws SQLException {
        fixture.exec("TRUNCATE zz_seen");
        fixture.reset();
    }

    @AfterEach
    void closePool() throws Exception {
        if (pool != null) {
            await(pool.close());
        }
    }

    /** A repository over a pool of one connection whose sessions start with the given server-side limit. */
    private PgInboxOutboxRepository repository(String serverStatementTimeout) {
        var options = fixture.connectOptions();
        if (serverStatementTimeout != null) {
            options.addProperty("statement_timeout", serverStatementTimeout);
        }
        pool = PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(1))
                .connectingTo(options)
                .using(vertx)
                .build();
        return new PgInboxOutboxRepository(pool, new PgDbExceptionMapper());
    }

    /** Runs the five maintenance statements one after another on the single connection. */
    private static void runAll(PgInboxOutboxRepository repository) throws Exception {
        List<Function<PgInboxOutboxRepository, Future<?>>> steps = List.of(
                r -> r.reclaimStale(Duration.ofMinutes(1)),
                r -> r.cleanupPublished(7, 100),
                r -> r.cleanupDeadLetter(30, 100),
                r -> r.cleanupDiscarded(7, 100),
                r -> r.cleanup(30, 100));
        for (Function<PgInboxOutboxRepository, Future<?>> step : steps) {
            await(step.apply(repository));
        }
    }

    private String setting(String name) throws Exception {
        return await(pool.query("SELECT current_setting('" + name + "') AS v")
                .execute()
                .map(rows -> rows.iterator().next().getString("v")));
    }

    @Test
    @DisplayName("with no server limit every maintenance statement runs under 60 seconds and 10 idle seconds")
    void boundsUnlimitedSessions() throws Exception {
        PgInboxOutboxRepository repository = repository(null);

        runAll(repository);

        assertEquals(ALL_OPERATIONS.formatted("1min"), fixture.string(SEEN));
        assertEquals("0", setting("statement_timeout"), "the setting does not leak to the pooled connection");
        assertEquals("0", setting("idle_in_transaction_session_timeout"));
    }

    @Test
    @DisplayName("a stricter server limit is kept")
    void keepsStricterServerLimit() throws Exception {
        PgInboxOutboxRepository repository = repository("2s");

        runAll(repository);

        assertEquals(ALL_OPERATIONS.formatted("2s"), fixture.string(SEEN));
        assertEquals("2s", setting("statement_timeout"));
    }

    @Test
    @DisplayName("a looser server limit is capped at 60 seconds for the statement only")
    void capsLooserServerLimit() throws Exception {
        PgInboxOutboxRepository repository = repository("300000");

        runAll(repository);

        assertEquals(ALL_OPERATIONS.formatted("1min"), fixture.string(SEEN));
        assertEquals("5min", setting("statement_timeout"));
    }

    @Test
    @DisplayName("a statement that outruns its bound fails as a timeout, rolls back and leaves the connection usable")
    void timeoutFailsAndReleases() throws Exception {
        PgInboxOutboxRepository repository = repository("1s");
        long expired =
                fixture.seed().state("PUBLISHED").published(OutboxFixture.BASE).insert();
        fixture.exec("CREATE TRIGGER zz_slow_delete BEFORE DELETE ON outbox"
                + " FOR EACH STATEMENT EXECUTE FUNCTION zz_slow()");
        try {
            long started = System.nanoTime();
            Throwable failure = failureOf(repository.cleanupPublished(7, 100));

            assertInstanceOf(QueryTimeoutException.class, failure);
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3_500, "ended by the limit");
        } finally {
            fixture.exec("DROP TRIGGER zz_slow_delete ON outbox");
        }

        // the failed transaction was rolled back and nothing is left open on the only connection
        assertTrue(fixture.outboxExists(expired));
        assertEquals(
                0,
                fixture.longValue("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                        + " AND state LIKE 'idle in transaction%'"));
        assertEquals(1, await(repository.cleanupPublished(7, 100)));
        assertEquals("1s", setting("statement_timeout"));
    }
}
