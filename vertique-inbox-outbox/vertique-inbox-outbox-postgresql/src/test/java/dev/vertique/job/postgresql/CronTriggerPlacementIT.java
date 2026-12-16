// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static dev.vertique.job.postgresql.CronTriggerTestSupport.SOURCE_PREFIX;
import static dev.vertique.job.postgresql.CronTriggerTestSupport.TIMEOUT;
import static dev.vertique.job.postgresql.CronTriggerTestSupport.manual;
import static dev.vertique.job.postgresql.CronTriggerTestSupport.schedule;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.job.control.CronControlState;
import dev.vertique.job.control.CronControlState.Receipt;
import dev.vertique.job.control.CronControlStore;
import dev.vertique.job.control.CronControlStore.ManualOutcome;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Pool;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Manual admission with the job and inbox tables mapped to schemas of their own, and with two logical job stores
 * sharing one inbox under different trigger namespaces. Identically named tables in the default schema are decoys:
 * a statement that ignores the placement would write there.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class CronTriggerPlacementIT {

    static final PostgresContainer db = new PostgresContainer().withDatabaseName("cron_trigger_placement");

    private static final String JOB = "a/b";

    private static Pool pool;
    private static Context context;
    private static CronControlStore storeA;
    private static CronControlStore storeB;

    @BeforeAll
    static void setUp(Vertx vertx) {
        CronTriggerTestSupport.migrateDefaultSchema(db);
        CronTriggerTestSupport.migrateSchema(db, "job", "ops_a");
        CronTriggerTestSupport.migrateSchema(db, "job", "ops_b");
        CronTriggerTestSupport.migrateSchema(db, "inbox-outbox", "msg");
        pool = CronTriggerTestSupport.pool(vertx, db);
        context = vertx.getOrCreateContext();
        storeA = CronTriggerTestSupport.namespacedGraph(pool, placement("ops_a"), "store-a")
                .store();
        storeB = CronTriggerTestSupport.namespacedGraph(pool, placement("ops_b"), "store_B2")
                .store();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (pool != null) {
            CronTriggerTestSupport.await(pool.close());
        }
    }

    @BeforeEach
    void reset() throws Exception {
        sql("TRUNCATE TABLE ops_a.job_executions, ops_a.job_schedules, ops_b.job_executions, ops_b.job_schedules,"
                + " msg.inbox, public.job_executions, public.job_schedules, public.inbox CASCADE");
        CronTriggerTestSupport.call(context, () -> storeA.provision(List.of(schedule(JOB)), true, TIMEOUT));
        CronTriggerTestSupport.call(context, () -> storeB.provision(List.of(schedule(JOB)), true, TIMEOUT));
    }

    @Test
    @DisplayName("admission and replay use only the mapped job and inbox schemas")
    void mappedSchemas() throws Exception {
        UUID requestId = UUID.randomUUID();

        Receipt admitted = admitted(storeA, requestId);

        assertEquals(admitted, replayed(storeA, requestId));
        assertEquals(1, number("SELECT COUNT(*) FROM ops_a.job_executions"));
        assertEquals(1, number("SELECT revision FROM ops_a.job_schedules"));
        assertEquals(admitted.executionId().toString(), text("SELECT result_id FROM msg.inbox"));
        assertEquals(0, number("SELECT COUNT(*) FROM public.job_executions"));
        assertEquals(0, number("SELECT COUNT(*) FROM public.job_schedules"));
        assertEquals(0, number("SELECT COUNT(*) FROM public.inbox"));
    }

    @Test
    @DisplayName("one transaction spans the job schema and the inbox schema")
    void oneTransactionAcrossSchemas() throws Exception {
        admitted(storeA, UUID.randomUUID());

        String execution = text("SELECT xmin::text FROM ops_a.job_executions");
        assertEquals(execution, text("SELECT xmin::text FROM ops_a.job_schedules"));
        assertEquals(execution, text("SELECT xmin::text FROM msg.inbox"));
    }

    @Test
    @DisplayName("a failure in the inbox schema rolls back the writes in the job schema")
    void rollbackAcrossSchemas() throws Exception {
        sql("CREATE FUNCTION msg.reject_reference() RETURNS trigger LANGUAGE plpgsql"
                + " AS $$ BEGIN RAISE EXCEPTION 'injected'; END $$");
        sql("CREATE TRIGGER reject_reference BEFORE UPDATE ON msg.inbox"
                + " FOR EACH ROW EXECUTE FUNCTION msg.reject_reference()");
        try {
            assertThrows(ExecutionException.class, () -> admit(storeA, UUID.randomUUID()));

            assertEquals(0, number("SELECT COUNT(*) FROM ops_a.job_executions"));
            assertEquals(0, number("SELECT revision FROM ops_a.job_schedules"));
            assertEquals(0, number("SELECT COUNT(*) FROM msg.inbox"));
        } finally {
            sql("DROP TRIGGER reject_reference ON msg.inbox");
            sql("DROP FUNCTION msg.reject_reference()");
        }
    }

    @Test
    @DisplayName("the same job, revision and request id are independent requests in different namespaces")
    void namespacesAreIndependent() throws Exception {
        UUID requestId = UUID.randomUUID();

        Receipt a = admitted(storeA, requestId);
        Receipt b = admitted(storeB, requestId);

        assertNotEquals(a.executionId(), b.executionId());
        assertEquals(a, replayed(storeA, requestId));
        assertEquals(b, replayed(storeB, requestId));
        assertEquals(2, number("SELECT COUNT(*) FROM msg.inbox"));
        assertEquals(1, number("SELECT COUNT(DISTINCT message_id) FROM msg.inbox"));
        assertEquals(
                a.executionId().toString(),
                text("SELECT result_id FROM msg.inbox WHERE source = '" + SOURCE_PREFIX + "store-a'"));
        assertEquals(
                b.executionId().toString(),
                text("SELECT result_id FROM msg.inbox WHERE source = '" + SOURCE_PREFIX + "store_B2'"));
    }

    @Test
    @DisplayName("a reference retained in one namespace is not an answer in another")
    void referenceDoesNotCrossNamespaces() throws Exception {
        UUID requestId = UUID.randomUUID();
        admitted(storeA, requestId);

        assertInstanceOf(
                ManualOutcome.Refused.class,
                CronTriggerTestSupport.call(context, () -> storeB.admitManual(JOB, null, 0, requestId, TIMEOUT)));

        assertEquals(
                new CronControlState(false, 0, null),
                CronTriggerTestSupport.call(context, () -> storeB.find(JOB, TIMEOUT)));
        assertEquals(0, number("SELECT COUNT(*) FROM ops_b.job_executions"));
        assertEquals(1, number("SELECT COUNT(*) FROM msg.inbox"));
    }

    // --- Helpers ---

    private static DbSchemas placement(String jobSchema) {
        return new DbSchemas(Map.of("job", jobSchema, "inbox-outbox", "msg"));
    }

    private static ManualOutcome admit(CronControlStore store, UUID requestId) throws Exception {
        return CronTriggerTestSupport.call(context, () -> store.admitManual(JOB, manual(JOB), 0, requestId, TIMEOUT));
    }

    private static Receipt admitted(CronControlStore store, UUID requestId) throws Exception {
        return assertInstanceOf(ManualOutcome.Admitted.class, admit(store, requestId))
                .receipt();
    }

    private static Receipt replayed(CronControlStore store, UUID requestId) throws Exception {
        return assertInstanceOf(ManualOutcome.Replayed.class, admit(store, requestId))
                .receipt();
    }

    private static long number(String query) throws Exception {
        return CronTriggerTestSupport.number(pool, query);
    }

    private static String text(String query) throws Exception {
        return CronTriggerTestSupport.text(pool, query);
    }

    private static void sql(String statement) throws Exception {
        CronTriggerTestSupport.sql(pool, statement);
    }
}
