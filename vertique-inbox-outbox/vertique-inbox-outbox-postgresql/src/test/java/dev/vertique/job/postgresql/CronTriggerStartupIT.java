// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.job.postgresql.CronTriggerTestSupport.TIMEOUT;
import static dev.vertique.job.postgresql.CronTriggerTestSupport.schedule;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.control.CronControlState;
import dev.vertique.job.control.CronControlStore;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Pool;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Startup verification of manual-run support against PostgreSQL: a selection that accepts manual runs must not
 * initialize without a usable inbox reference column, a trigger adapter and a valid namespace, while a pause-only
 * selection needs none of them.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class CronTriggerStartupIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("cron_trigger_startup");

    private static final String JOB = "a/b";

    private static Pool pool;
    private static Context context;

    @BeforeAll
    static void setUp(Vertx vertx) {
        CronTriggerTestSupport.migrateDefaultSchema(db);
        pool = CronTriggerTestSupport.pool(vertx, db);
        context = vertx.getOrCreateContext();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (pool != null) {
            CronTriggerTestSupport.await(pool.close());
        }
    }

    @BeforeEach
    void reset() throws Exception {
        CronTriggerTestSupport.sql(pool, "TRUNCATE TABLE job_executions, job_schedules, inbox CASCADE");
    }

    @Test
    @DisplayName("a trigger selection initializes over both migrated schemas")
    void migrated() throws Exception {
        CronControlStore store =
                CronTriggerTestSupport.defaultGraph(pool, DbSchemas.empty()).store();

        provision(store, true);

        assertEquals(
                new CronControlState(false, 0, null),
                CronTriggerTestSupport.call(context, () -> store.find(JOB, TIMEOUT)));
    }

    @Test
    @DisplayName("an inbox without the reference column fails a trigger selection and not a pause-only one")
    void missingColumn() throws Exception {
        CronControlStore store =
                CronTriggerTestSupport.defaultGraph(pool, DbSchemas.empty()).store();
        CronTriggerTestSupport.sql(pool, "ALTER TABLE inbox RENAME COLUMN result_id TO result_id_hidden");
        try {
            assertThrows(ExecutionException.class, () -> provision(store, true));
            assertDoesNotThrow(() -> provision(store, false));
        } finally {
            CronTriggerTestSupport.sql(pool, "ALTER TABLE inbox RENAME COLUMN result_id_hidden TO result_id");
        }

        assertDoesNotThrow(() -> provision(store, true));
    }

    @Test
    @DisplayName("a missing inbox table fails a trigger selection")
    void missingTable() throws Exception {
        CronControlStore store =
                CronTriggerTestSupport.defaultGraph(pool, DbSchemas.empty()).store();
        CronTriggerTestSupport.sql(pool, "ALTER TABLE inbox RENAME TO inbox_hidden");
        try {
            assertThrows(ExecutionException.class, () -> provision(store, true));
        } finally {
            CronTriggerTestSupport.sql(pool, "ALTER TABLE inbox_hidden RENAME TO inbox");
        }
    }

    @Test
    @DisplayName("a graph without the trigger adapter initializes pause-only jobs and refuses a trigger selection")
    void missingBinding() throws Exception {
        CronControlStore store =
                CronTriggerTestSupport.pauseOnlyGraph(pool, DbSchemas.empty()).store();

        assertDoesNotThrow(() -> provision(store, false));
        assertThrows(ExecutionException.class, () -> provision(store, true));
    }

    static List<String> invalidNamespaces() {
        return List.of("", " ", "a.b", "a/b", "a b", "tilaukset-ä", "a".repeat(65));
    }

    static List<String> validNamespaces() {
        return List.of("a", "Orders_2-eu", "a".repeat(64));
    }

    @ParameterizedTest
    @MethodSource("invalidNamespaces")
    @DisplayName("an invalid trigger namespace is rejected before a trigger selection is initialized")
    void invalidNamespace(String namespace) {
        // The rejection may come from building the graph or from provisioning; both are startup
        assertThrows(
                Exception.class,
                () -> provision(
                        CronTriggerTestSupport.namespacedGraph(pool, DbSchemas.empty(), namespace)
                                .store(),
                        true));
    }

    @ParameterizedTest
    @MethodSource("validNamespaces")
    @DisplayName("a namespace of 1 to 64 letters, digits, underscores or hyphens is accepted")
    void validNamespace(String namespace) {
        assertDoesNotThrow(() -> provision(
                CronTriggerTestSupport.namespacedGraph(pool, DbSchemas.empty(), namespace)
                        .store(),
                true));
    }

    private static void provision(CronControlStore store, boolean requireTrigger) throws Exception {
        CronTriggerTestSupport.call(context, () -> store.provision(List.of(schedule(JOB)), requireTrigger, TIMEOUT));
    }
}
