// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dev.vertique.db.DbPoolConfig;
import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.DatabaseExtension;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.InboxResult;
import dev.vertique.inboxoutbox.InboxService;
import dev.vertique.inboxoutbox.exception.InboxOutboxPersistenceException;
import dev.vertique.inboxoutbox.exception.InboxOutboxTechnicalException;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import io.vertx.junit5.VertxExtension;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/**
 * Result-reference processing of the PostgreSQL {@link InboxService} against a real database: all four
 * overloads, both transaction owners, replay, concurrency, failures, commit confirmation, cleanup and
 * mapped schemas.
 *
 * <p>The service is resolved through {@link InboxPostgresqlModule} and faults are injected from outside
 * it — database triggers, privileges, advisory locks and a TCP proxy — so no test depends on the
 * statements' text or on the service's internal structure.
 */
@ExtendWith({VertxExtension.class, DatabaseExtension.class})
@Timeout(value = 20, unit = TimeUnit.SECONDS)
public class InboxResultReferenceIT {

    private static final String SOURCE = "result-reference-it";
    private static final long ADVISORY_KEY = 7301L;
    private static final String RESTRICTED_ROLE = "inbox_insert_only";
    private static final String RESTRICTED_PASSWORD = "restricted";

    static final PostgresContainer db = new PostgresContainer()
            .withDatabaseName("inbox_result_reference")
            .withMigration("classpath:db/migration/inbox-outbox");

    static Vertx vertx;
    static Pool pool;
    static InboxService service;

    private final AtomicInteger workCalls = new AtomicInteger();
    private final AtomicInteger extractions = new AtomicInteger();

    /** Who opens and ends the transaction around a call. */
    enum Owner {
        CALLER,
        MANAGED
    }

    @Singleton
    @Component(modules = {InboxPostgresqlModule.class, MapperModule.class})
    interface ServiceComponent {

        InboxService inboxService();

        @Component.Factory
        interface Factory {
            ServiceComponent create(@BindsInstance Pool pool);
        }
    }

    @Singleton
    @Component(modules = {InboxPostgresqlModule.class, MapperModule.class})
    interface MappedComponent {

        InboxService inboxService();

        @Component.Factory
        interface Factory {
            MappedComponent create(@BindsInstance Pool pool, @BindsInstance DbSchemas schemas);
        }
    }

    @Module
    abstract static class MapperModule {

        @Provides
        @Singleton
        static PgDbExceptionMapper pgDbExceptionMapper() {
            return new PgDbExceptionMapper();
        }
    }

    @BeforeAll
    static void setUp(Vertx injected) {
        vertx = injected;
        pool = newPool(options(), 8);
        service = serviceOn(pool);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (pool != null) {
            await(pool.close());
        }
    }

    @BeforeEach
    void cleanTables() throws SQLException {
        execute("CREATE TABLE IF NOT EXISTS orders (id BIGSERIAL PRIMARY KEY, label TEXT NOT NULL)");
        execute("TRUNCATE TABLE inbox, orders RESTART IDENTITY");
    }

    @AfterEach
    void dropFaults() throws SQLException {
        execute("DROP TRIGGER IF EXISTS test_fault ON inbox");
        execute("DROP FUNCTION IF EXISTS test_fault()");
    }

    // --- Four overloads and replay ---

    @Nested
    @DisplayName("first delivery and replay")
    class FirstDeliveryAndReplay {

        @Test
        @DisplayName("caller-owned reference result and business row become visible together, at caller commit")
        void callerCommitPublishesWorkAndReference() throws Exception {
            String id = key();
            SqlConnection connection = await(pool.getConnection());
            try {
                Transaction transaction = await(connection.begin());
                InboxResult<String> first = await(service.processOnce(
                        id, SOURCE, connection, () -> insertOrder(connection, "book"), orderId -> "order-" + orderId));

                assertEquals(new InboxResult.Processed<>("1", "order-1"), first);
                assertEquals(0, count("orders"), "work is invisible before commit");
                assertEquals(0, count("inbox"), "claim is invisible before commit");

                await(transaction.commit());
            } finally {
                await(connection.close());
            }

            assertEquals(1, count("orders"));
            assertEquals("order-1", storedReference(id));
            InboxResult<String> replay = await(referenced(Owner.CALLER, id, order("other"), v -> "never"));
            assertEquals(new InboxResult.Duplicate<String>("order-1"), replay);
            assertEquals(1, count("orders"), "no second insert");
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("the winner gets the identical value and ID, the retry gets the ID alone, callbacks ran once")
        void preservesGenericValue(Owner owner) throws Exception {
            String id = key();
            Object value = new Object();

            InboxResult<Object> first = await(referenced(owner, id, returning(value), counted("id-1")));
            InboxResult<Object> replay = await(referenced(owner, id, returning(new Object()), counted("id-2")));

            assertInstanceOf(InboxResult.Processed.class, first);
            assertSame(value, first.value());
            assertEquals("id-1", first.resultId());
            assertEquals(new InboxResult.Duplicate<>("id-1"), replay);
            assertEquals(1, workCalls.get());
            assertEquals(1, extractions.get());
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a null work value succeeds when the extractor supplies an ID for it")
        void nullWorkValue(Owner owner) throws Exception {
            String id = key();

            InboxResult<String> first = await(referenced(owner, id, returning((String) null), value -> {
                extractions.incrementAndGet();
                return value == null ? "id-for-null" : "unexpected";
            }));

            assertEquals(new InboxResult.Processed<String>(null, "id-for-null"), first);
            assertEquals(1, extractions.get());
            assertEquals("id-for-null", storedReference(id));
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("plain processing returns a null ID on both outcomes and stores none")
        void plainProcessing(Owner owner) throws Exception {
            String id = key();

            InboxResult<String> first = await(plain(owner, id, returning("value")));
            InboxResult<String> replay = await(plain(owner, id, returning("again")));

            assertEquals(new InboxResult.Processed<>("value"), first);
            assertEquals(new InboxResult.Duplicate<String>(), replay);
            assertEquals(1, workCalls.get());
            assertEquals(1, count("inbox"));
            assertEquals(null, storedReference(id));
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("pre-existing, plain and referenced rows replay per the call's extractor, without any callback")
        void readsAcrossApiVersions(Owner owner) throws Exception {
            String preExisting = key();
            String plainRow = key();
            String referencedRow = key();
            execute("INSERT INTO inbox (message_id, source, processed_at) VALUES ('" + preExisting + "', '" + SOURCE
                    + "', NOW() - INTERVAL '1 day')");
            await(plain(owner, plainRow, returning("p")));
            await(referenced(owner, referencedRow, returning("r"), v -> "kept"));
            workCalls.set(0);

            assertEquals(
                    new InboxResult.Duplicate<String>(),
                    await(referenced(owner, preExisting, returning("x"), counted("n"))));
            assertEquals(
                    new InboxResult.Duplicate<String>(),
                    await(referenced(owner, plainRow, returning("x"), counted("n"))));
            assertEquals(
                    new InboxResult.Duplicate<String>("kept"),
                    await(referenced(owner, referencedRow, returning("x"), counted("n"))));
            for (String id : List.of(preExisting, plainRow, referencedRow)) {
                assertEquals(new InboxResult.Duplicate<String>(), await(plain(owner, id, returning("x"))));
            }

            assertEquals(0, workCalls.get());
            assertEquals(0, extractions.get());
            assertEquals(null, storedReference(preExisting), "a duplicate never backfills");
            assertEquals(null, storedReference(plainRow), "a duplicate never backfills");
            assertEquals("kept", storedReference(referencedRow));
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("only the unchanged (messageId, source) pair replays, even when other pairs return the same ID")
        void pairIsTheOnlyKey(Owner owner) throws Exception {
            String id = key();
            await(referencedIn(owner, id, SOURCE, "same-id"));

            assertTrue(await(referencedIn(owner, id, SOURCE, "ignored")).isDuplicate());
            assertEquals(
                    "same-id", await(referencedIn(owner, id, SOURCE, "ignored")).resultId());
            assertTrue(
                    await(referencedIn(owner, id, SOURCE + "-other", "same-id")).isProcessed());
            assertTrue(await(referencedIn(owner, key(), SOURCE, "same-id")).isProcessed());
            assertEquals(3, workCalls.get());
            assertEquals(3, count("inbox"));
        }

        private Future<InboxResult<String>> referencedIn(Owner owner, String id, String source, String reference) {
            Function<String, String> extractor = value -> reference;
            if (owner == Owner.MANAGED) {
                return service.<String>processOnce(
                        id, source, tx -> returning("v").apply(tx), extractor);
            }
            return pool.withTransaction(tx ->
                    service.processOnce(id, source, tx, () -> returning("v").apply(tx), extractor));
        }
    }

    // --- Storage boundary ---

    @Nested
    @DisplayName("identifier storage boundary")
    class StorageBoundary {

        @ParameterizedTest
        @MethodSource("dev.vertique.inboxoutbox.postgresql.InboxResultReferenceIT#ownersAndStorableIds")
        @DisplayName("an identifier round-trips exactly, without trimming or normalization")
        void roundTrips(Owner owner, String reference) throws Exception {
            String id = key();

            InboxResult<String> first = await(referenced(owner, id, returning("v"), v -> reference));
            InboxResult<String> replay = await(referenced(owner, id, returning("v"), v -> "other"));

            assertEquals(reference, first.resultId());
            assertEquals(new InboxResult.Duplicate<String>(reference), replay);
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a 256-character identifier fails as a persistence failure and neither write survives")
        void overlength(Owner owner) throws Exception {
            String id = key();

            Throwable failure = failureOf(referenced(owner, id, order("book"), v -> "x".repeat(256)));

            assertInstanceOf(InboxOutboxPersistenceException.class, failure);
            assertNothingCommitted();
        }
    }

    @Test
    @DisplayName("a suffix of spaces cannot turn a distinct key into a replay")
    void trailingSpacesBeyondKeyLimit() throws Exception {
        String key = "a".repeat(255);
        await(service.processOnce(key, key, tx -> Future.succeededFuture("original"), v -> v));
        for (Future<?> call : List.of(
                service.processOnce(key + " ", key, tx -> Future.succeededFuture("wrong")),
                service.processOnce(key, key + " ", tx -> Future.succeededFuture("wrong"), v -> v),
                pool.withTransaction(tx ->
                        service.processOnce(key + " ", key, tx, () -> Future.succeededFuture("wrong"), v -> v)))) {
            assertFalse(assertInstanceOf(InboxOutboxPersistenceException.class, failureOf(call))
                    .retryable());
        }
    }

    @ParameterizedTest
    @EnumSource(Owner.class)
    @DisplayName("an identifier ending in a space beyond the column limit is never shortened")
    void trailingSpacesBeyondIdentifierLimit(Owner owner) throws Exception {
        Throwable failure = failureOf(referenced(owner, key(), order("book"), v -> "x".repeat(255) + " "));
        assertFalse(
                assertInstanceOf(InboxOutboxPersistenceException.class, failure).retryable());
        assertNothingCommitted();
    }

    static Stream<Arguments> ownersAndStorableIds() {
        return Stream.of(Owner.values())
                .flatMap(owner -> Stream.of("MiXeD-Case Id", "  padded  ", " ", "x".repeat(255), "😀".repeat(255))
                        .map(reference -> Arguments.of(owner, reference)));
    }

    // --- Concurrency ---

    @Nested
    @DisplayName("competing deliveries")
    class CompetingDeliveries {

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a loser blocked on an uncommitted claim returns the winner's ID once the winner commits")
        void waitsForReferencedWinner(Owner loserOwner) throws Exception {
            String id = key();
            SqlConnection winner = await(pool.getConnection());
            try {
                Transaction transaction = await(winner.begin());
                await(service.processOnce(id, SOURCE, winner, () -> Future.succeededFuture("w"), v -> "winner-id"));

                Future<InboxResult<String>> loser = referenced(loserOwner, id, returning("l"), counted("loser-id"));
                awaitLockWaiter();
                assertFalse(loser.isComplete());
                await(transaction.commit());

                assertEquals(new InboxResult.Duplicate<String>("winner-id"), await(loser));
            } finally {
                await(winner.close());
            }
            assertEquals(0, workCalls.get());
            assertEquals(0, extractions.get());
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a loser blocked on a plain winner returns a duplicate without an ID")
        void waitsForPlainWinner(Owner loserOwner) throws Exception {
            String id = key();
            SqlConnection winner = await(pool.getConnection());
            try {
                Transaction transaction = await(winner.begin());
                await(service.processOnce(id, SOURCE, winner, () -> Future.succeededFuture("w")));

                Future<InboxResult<String>> loser = referenced(loserOwner, id, returning("l"), counted("loser-id"));
                awaitLockWaiter();
                await(transaction.commit());

                assertEquals(new InboxResult.Duplicate<String>(), await(loser));
            } finally {
                await(winner.close());
            }
            assertEquals(0, workCalls.get());
            assertEquals(0, extractions.get());
            assertEquals(null, storedReference(id));
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a waiting delivery wins when the first rolls back, and only its writes survive")
        void winsAfterRollback(Owner secondOwner) throws Exception {
            String id = key();
            SqlConnection first = await(pool.getConnection());
            try {
                Transaction transaction = await(first.begin());
                InboxResult<String> provisional = await(
                        service.processOnce(id, SOURCE, first, () -> insertOrder(first, "first"), v -> "first-id"));
                assertEquals("first-id", provisional.resultId());

                Future<InboxResult<String>> second = referenced(secondOwner, id, order("second"), v -> "second-id");
                awaitLockWaiter();
                await(transaction.rollback());

                InboxResult<String> result = await(second);
                assertTrue(result.isProcessed());
                assertEquals("second-id", result.resultId());
            } finally {
                await(first.close());
            }
            assertEquals(List.of("second"), column("SELECT label FROM orders"));
            assertEquals("second-id", storedReference(id));
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("cleanup between the conflict and the read fails the duplicate as retryable, without work")
        void rowDeletedBeforeRead(Owner owner) throws Exception {
            String id = key();
            execute("INSERT INTO inbox (message_id, source, processed_at) VALUES ('" + id + "', '" + SOURCE
                    + "', NOW() - INTERVAL '60 days')");
            execute("UPDATE inbox SET result_id = 'expired-id'");
            // fires after the claim statement even when it inserted nothing, and holds the caller there
            installTrigger(
                    "PERFORM pg_advisory_xact_lock(" + ADVISORY_KEY + "); RETURN NULL;",
                    "AFTER INSERT ON inbox FOR EACH STATEMENT");

            try (Connection barrier = jdbc();
                    Statement statement = barrier.createStatement()) {
                statement.execute("SELECT pg_advisory_lock(" + ADVISORY_KEY + ")");
                Future<InboxResult<String>> duplicate = referenced(owner, id, returning("x"), counted("new-id"));
                awaitLockWaiter();

                assertEquals(1, await(new PgInboxOutboxRepository(pool, new PgDbExceptionMapper()).cleanup(30, 100)));
                statement.execute("SELECT pg_advisory_unlock(" + ADVISORY_KEY + ")");

                InboxOutboxPersistenceException failure =
                        assertInstanceOf(InboxOutboxPersistenceException.class, failureOf(duplicate));
                assertTrue(failure.retryable());
            }
            assertEquals(0, workCalls.get());
            assertEquals(0, extractions.get());

            execute("DROP TRIGGER test_fault ON inbox");
            assertEquals(
                    new InboxResult.Processed<>("x", "new-id"),
                    await(referenced(owner, id, returning("x"), counted("new-id"))));
        }
    }

    // --- Failures ---

    @Nested
    @DisplayName("callback failures")
    class CallbackFailures {

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a failed work future keeps its identity, skips extraction and rolls back claim and work")
        void failedWorkFuture(Owner owner) throws Exception {
            String id = key();
            RuntimeException refusal = new IllegalArgumentException("domain refusal");

            Throwable failure = failureOf(referenced(
                    owner,
                    id,
                    tx -> insertOrder(tx, "book").compose(v -> Future.failedFuture(refusal)),
                    counted("never")));

            assertSame(refusal, failure);
            assertEquals(0, extractions.get());
            assertNothingCommitted();
            assertTrue(await(referenced(owner, id, returning("retry"), v -> "retry-id"))
                    .isProcessed());
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("work that throws keeps its exception identity and rolls back the claim")
        void throwingWork(Owner owner) throws Exception {
            String id = key();
            RuntimeException refusal = new UnsupportedOperationException("thrown synchronously");

            Throwable failure = failureOf(referenced(
                    owner,
                    id,
                    tx -> {
                        throw refusal;
                    },
                    counted("never")));

            assertSame(refusal, failure);
            assertEquals(0, extractions.get());
            assertNothingCommitted();
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("plain work failure keeps its identity and rolls back claim and work")
        void failedPlainWork(Owner owner) throws Exception {
            String id = key();
            RuntimeException refusal = new IllegalArgumentException("domain refusal");

            Throwable failure = failureOf(InboxResultReferenceIT.this.<String>plain(
                    owner, id, tx -> insertOrder(tx, "book").compose(v -> Future.failedFuture(refusal))));

            assertSame(refusal, failure);
            assertNothingCommitted();
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a null work future from a reference overload fails with IllegalStateException")
        void nullWorkFuture(Owner owner) throws Exception {
            String id = key();

            Throwable failure = failureOf(referenced(owner, id, tx -> (Future<String>) null, counted("never")));

            assertInstanceOf(IllegalStateException.class, failure);
            assertEquals(0, extractions.get());
            assertNothingCommitted();
        }

        @Test
        @DisplayName("a null work future from the managed plain overload fails with IllegalStateException")
        void nullManagedPlainWorkFuture() throws Exception {
            Throwable failure = failureOf(service.<String>processOnce(key(), SOURCE, tx -> (Future<String>) null));

            assertInstanceOf(IllegalStateException.class, failure);
            assertNothingCommitted();
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("an extractor that throws keeps its exception identity and neither write commits")
        void throwingExtractor(Owner owner) throws Exception {
            String id = key();
            RuntimeException boom = new ArithmeticException("extractor failed");

            Throwable failure = failureOf(referenced(owner, id, order("book"), v -> {
                throw boom;
            }));

            assertSame(boom, failure);
            assertNothingCommitted();
            assertTrue(await(referenced(owner, id, returning("retry"), v -> "retry-id"))
                    .isProcessed());
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("an extractor that returns null fails with IllegalStateException and neither write commits")
        void nullReference(Owner owner) throws Exception {
            String id = key();

            Throwable failure = failureOf(referenced(owner, id, order("book"), v -> null));

            assertInstanceOf(IllegalStateException.class, failure);
            assertNothingCommitted();
            assertTrue(await(referenced(owner, id, returning("retry"), v -> "retry-id"))
                    .isProcessed());
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName(
                "an extractor that returns an empty string fails with IllegalStateException and neither write commits")
        void emptyReference(Owner owner) throws Exception {
            String id = key();

            Throwable failure = failureOf(referenced(owner, id, order("book"), v -> ""));

            assertInstanceOf(IllegalStateException.class, failure);
            assertNothingCommitted();
            assertTrue(await(referenced(owner, id, returning("retry"), v -> "retry-id"))
                    .isProcessed());
        }
    }

    @Nested
    @DisplayName("store failures")
    class StoreFailures {

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a failed claim is translated and no work runs")
        void failedClaim(Owner owner) throws Exception {
            installTrigger(
                    "RAISE EXCEPTION 'injected' USING ERRCODE = '23514';", "BEFORE INSERT ON inbox FOR EACH ROW");

            Throwable failure = failureOf(referenced(owner, key(), order("book"), counted("never")));

            assertInstanceOf(InboxOutboxPersistenceException.class, failure);
            assertEquals(0, workCalls.get());
            assertEquals(0, extractions.get());
            assertNothingCommitted();
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a failed reference update is translated and claim and work roll back")
        void failedUpdate(Owner owner) throws Exception {
            installTrigger(
                    "RAISE EXCEPTION 'injected' USING ERRCODE = '23514';", "BEFORE UPDATE ON inbox FOR EACH ROW");

            Throwable failure = failureOf(referenced(owner, key(), order("book"), v -> "id"));

            assertInstanceOf(InboxOutboxPersistenceException.class, failure);
            assertNothingCommitted();
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a reference update that affects no row is a technical failure and claim and work roll back")
        void zeroRowUpdate(Owner owner) throws Exception {
            // a BEFORE UPDATE row trigger returning NULL suppresses the update: zero rows, no error
            installTrigger("RETURN NULL;", "BEFORE UPDATE ON inbox FOR EACH ROW");

            Throwable failure = failureOf(referenced(owner, key(), order("book"), v -> "id"));

            assertInstanceOf(InboxOutboxTechnicalException.class, failure);
            assertNothingCommitted();
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("a failed duplicate read is translated, invokes no callback and never yields a duplicate")
        void failedRead(Owner owner) throws Exception {
            String id = key();
            await(referenced(Owner.MANAGED, id, returning("seed"), v -> "seed-id"));
            workCalls.set(0);

            Pool restricted = insertOnlyPool();
            try {
                InboxService restrictedService = serviceOn(restricted);
                Throwable failure =
                        failureOf(referenced(owner, restricted, restrictedService, id, returning("x"), counted("n")));

                assertInstanceOf(InboxOutboxPersistenceException.class, failure);
            } finally {
                await(restricted.close());
            }
            assertEquals(0, workCalls.get());
            assertEquals(0, extractions.get());
            assertEquals("seed-id", storedReference(id));
        }
    }

    // --- Statement cost ---

    @Nested
    @DisplayName("plain processing cost")
    class PlainProcessingCost {

        /**
         * Runs as a role that may only INSERT into the Inbox table. Any reference lookup (SELECT) or
         * reference write (UPDATE) would fail with insufficient privilege, so success proves the claim
         * is the only Inbox data statement. {@link StoreFailures#failedRead} shows the role does reject
         * a lookup.
         */
        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("plain overloads issue no reference lookup or update, for new and referenced existing keys")
        void onlyTheClaim(Owner owner) throws Exception {
            String referencedKey = key();
            String newKey = key();
            await(referenced(Owner.MANAGED, referencedKey, returning("seed"), v -> "seed-id"));
            workCalls.set(0);

            Pool restricted = insertOnlyPool();
            try {
                InboxService restrictedService = serviceOn(restricted);

                assertEquals(
                        new InboxResult.Processed<>("new"),
                        await(plain(owner, restricted, restrictedService, newKey, returning("new"))));
                assertEquals(
                        new InboxResult.Duplicate<String>(),
                        await(plain(owner, restricted, restrictedService, newKey, returning("x"))));
                assertEquals(
                        new InboxResult.Duplicate<String>(),
                        await(plain(owner, restricted, restrictedService, referencedKey, returning("x"))));
            } finally {
                await(restricted.close());
            }
            assertEquals(1, workCalls.get());
            assertEquals("seed-id", storedReference(referencedKey), "a plain duplicate leaves the reference untouched");
        }
    }

    // --- Transaction ownership ---

    @Nested
    @DisplayName("caller-owned transaction")
    class CallerOwned {

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @DisplayName("the service neither commits nor rolls back: the caller's lock is held until its own rollback")
        void callerKeepsControl(boolean withExtractor) throws Exception {
            String id = key();
            execute("INSERT INTO orders (label) VALUES ('locked')");
            SqlConnection connection = await(pool.getConnection());
            try {
                Transaction transaction = await(connection.begin());
                await(connection
                        .query("SELECT id FROM orders WHERE id = 1 FOR UPDATE")
                        .execute());

                InboxResult<String> result = withExtractor
                        ? await(service.processOnce(
                                id, SOURCE, connection, () -> insertOrder(connection, "work"), v -> "id"))
                        : await(service.processOnce(id, SOURCE, connection, () -> insertOrder(connection, "work")));

                assertTrue(result.isProcessed());
                SQLException locked = assertThrows(
                        SQLException.class, () -> execute("SELECT id FROM orders WHERE id = 1 FOR UPDATE NOWAIT"));
                assertEquals("55P03", locked.getSQLState(), "the caller still holds its row lock");
                assertEquals(0, count("inbox"), "the claim is still uncommitted");

                await(transaction.rollback());
            } finally {
                await(connection.close());
            }
            assertEquals(0, count("inbox"));
            assertEquals(List.of("locked"), column("SELECT label FROM orders"));
        }
    }

    @Nested
    @DisplayName("Inbox-owned transaction")
    class ManagedTransaction {

        @Test
        @DisplayName("work runs on the claim's transaction: business row and Inbox row share one xid")
        void workSharesClaimTransaction() throws Exception {
            await(service.processOnce(key(), SOURCE, tx -> insertOrder(tx, "book"), v -> "id"));

            assertEquals(column("SELECT xmin::text FROM orders"), column("SELECT xmin::text FROM inbox"));
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @DisplayName("success is not reported before the commit is acknowledged")
        void waitsForCommit(boolean withExtractor) throws Exception {
            execute("CREATE FUNCTION test_fault() RETURNS trigger AS $$ BEGIN PERFORM pg_advisory_xact_lock("
                    + ADVISORY_KEY + "); RETURN NULL; END $$ LANGUAGE plpgsql");
            execute("CREATE CONSTRAINT TRIGGER test_fault AFTER INSERT ON inbox DEFERRABLE INITIALLY DEFERRED"
                    + " FOR EACH ROW EXECUTE FUNCTION test_fault()");

            try (Connection barrier = jdbc();
                    Statement statement = barrier.createStatement()) {
                statement.execute("SELECT pg_advisory_lock(" + ADVISORY_KEY + ")");
                Future<InboxResult<String>> future = withExtractor
                        ? service.processOnce(key(), SOURCE, tx -> insertOrder(tx, "book"), v -> "id")
                        : service.processOnce(key(), SOURCE, tx -> insertOrder(tx, "book"));
                awaitLockWaiter();

                assertFalse(future.isComplete(), "commit has not been acknowledged yet");
                assertEquals(0, count("inbox"));

                statement.execute("SELECT pg_advisory_unlock(" + ADVISORY_KEY + ")");
                assertTrue(await(future).isProcessed());
            }
            assertEquals(1, count("inbox"));
            assertEquals(1, count("orders"));
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @DisplayName("a commit the database refuses is translated and leaves neither write")
        void refusedCommit(boolean withExtractor) throws Exception {
            execute("CREATE FUNCTION test_fault() RETURNS trigger AS $$ BEGIN"
                    + " RAISE EXCEPTION 'injected' USING ERRCODE = '23514'; END $$ LANGUAGE plpgsql");
            execute("CREATE CONSTRAINT TRIGGER test_fault AFTER INSERT ON inbox DEFERRABLE INITIALLY DEFERRED"
                    + " FOR EACH ROW EXECUTE FUNCTION test_fault()");

            Throwable failure = failureOf(
                    withExtractor
                            ? service.processOnce(key(), SOURCE, tx -> insertOrder(tx, "book"), v -> "id")
                            : service.processOnce(key(), SOURCE, tx -> insertOrder(tx, "book")));

            assertInstanceOf(InboxOutboxPersistenceException.class, failure);
            assertNothingCommitted();
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @DisplayName("acquisition failure is translated and invokes neither callback")
        void acquisitionFailure(boolean withExtractor) throws Exception {
            Pool unreachable = newPool(options().setDatabase("no_such_database_for_inbox_it"), 1);
            try {
                InboxService unreachableService = serviceOn(unreachable);
                Function<SqlClient, Future<String>> work = tx -> {
                    workCalls.incrementAndGet();
                    return Future.succeededFuture("x");
                };

                Throwable failure = failureOf(
                        withExtractor
                                ? unreachableService.processOnce(key(), SOURCE, work, counted("n"))
                                : unreachableService.processOnce(key(), SOURCE, work));

                assertInstanceOf(InboxOutboxPersistenceException.class, failure);
            } finally {
                await(unreachable.close());
            }
            assertEquals(0, workCalls.get());
            assertEquals(0, extractions.get());
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @DisplayName("the work failure stays primary when the rollback fails as well")
        void rollbackFailure(boolean withExtractor) throws Exception {
            RuntimeException refusal = new IllegalArgumentException("domain refusal");
            // kills the transaction's own backend, so the rollback that follows cannot succeed
            Function<SqlClient, Future<String>> work = tx -> tx.query("SELECT pg_terminate_backend(pg_backend_pid())")
                    .execute()
                    .transform(ignored -> Future.failedFuture(refusal));

            Throwable failure = failureOf(
                    withExtractor
                            ? service.processOnce(key(), SOURCE, work, counted("never"))
                            : service.processOnce(key(), SOURCE, work));

            assertSame(refusal, failure);
            assertEquals(0, extractions.get());
            assertEquals(0, count("inbox"));
        }

        @Test
        @DisplayName("a failed call has finished its rollback by the time the failure is delivered")
        void rollbackBeforeFailure() throws Exception {
            String id = key();
            RuntimeException refusal = new IllegalArgumentException("domain refusal");
            Pool single = newPool(options(), 1);
            try {
                InboxService singleService = serviceOn(single);

                assertSame(
                        refusal,
                        failureOf(singleService.<String>processOnce(id, SOURCE, tx -> Future.failedFuture(refusal))));

                // the only connection is reusable and outside any transaction
                assertEquals(
                        new InboxResult.Processed<>("retry", "retry-id"),
                        await(singleService.<String>processOnce(
                                id, SOURCE, tx -> Future.succeededFuture("retry"), v -> "retry-id")));
            } finally {
                await(single.close());
            }
            assertEquals("retry-id", storedReference(id));
        }
    }

    // --- Lost commit confirmation ---

    @Nested
    @DisplayName("lost commit confirmation")
    class LostCommitConfirmation {

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("when the commit lands but its response is lost, the call fails and a retry gets the same ID")
        void committedButUnacknowledged(Owner owner) throws Exception {
            String id = key();
            CommitProxy proxy = CommitProxy.start();
            Pool proxied = newPool(proxy.options(), 1);
            try {
                InboxService proxiedService = serviceOn(proxied);
                proxy.mode = CommitProxy.Mode.DROP_ACKNOWLEDGEMENT;

                Throwable failure =
                        failureOf(referenced(owner, proxied, proxiedService, id, order("book"), counted("kept")));

                if (owner == Owner.MANAGED) {
                    assertInstanceOf(InboxOutboxPersistenceException.class, failure);
                }
                assertTrue(proxy.triggered.get(), "the failure must come from the dropped acknowledgement");
                assertEquals(1, workCalls.get(), "no automatic retry");
            } finally {
                proxied.close();
                proxy.close();
            }

            assertEquals(1, count("orders"));
            assertEquals(
                    new InboxResult.Duplicate<String>("kept"),
                    await(referenced(owner, id, order("again"), v -> "new")));
            assertEquals(1, workCalls.get());
            assertEquals(1, count("orders"));
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("when the connection drops before the commit reaches the database, a retry does new work")
        void neverCommitted(Owner owner) throws Exception {
            String id = key();
            CommitProxy proxy = CommitProxy.start();
            Pool proxied = newPool(proxy.options(), 1);
            try {
                InboxService proxiedService = serviceOn(proxied);
                proxy.mode = CommitProxy.Mode.DROP_COMMIT;

                Throwable failure =
                        failureOf(referenced(owner, proxied, proxiedService, id, order("lost"), counted("lost-id")));

                if (owner == Owner.MANAGED) {
                    assertInstanceOf(InboxOutboxPersistenceException.class, failure);
                }
                assertTrue(proxy.triggered.get());
                assertEquals(1, workCalls.get(), "no automatic retry");
            } finally {
                proxied.close();
                proxy.close();
            }

            InboxResult<String> retry = await(referenced(owner, id, order("kept"), v -> "new-id"));

            assertTrue(retry.isProcessed());
            assertEquals("new-id", retry.resultId());
            assertEquals(List.of("kept"), column("SELECT label FROM orders"));
        }

        @Test
        @DisplayName("a managed duplicate does not report success before its own commit is acknowledged")
        void duplicateWaitsForItsOwnCommit() throws Exception {
            String id = key();
            await(referenced(Owner.MANAGED, id, returning("seed"), v -> "seed-id"));
            workCalls.set(0);
            CommitProxy proxy = CommitProxy.start();
            Pool proxied = newPool(proxy.options(), 1);
            try {
                proxy.mode = CommitProxy.Mode.DROP_ACKNOWLEDGEMENT;

                Throwable failure = failureOf(
                        referenced(Owner.MANAGED, proxied, serviceOn(proxied), id, returning("x"), counted("n")));

                assertInstanceOf(InboxOutboxPersistenceException.class, failure);
                assertTrue(proxy.triggered.get());
            } finally {
                proxied.close();
                proxy.close();
            }
            assertEquals(0, workCalls.get());
            assertEquals(0, extractions.get());
        }
    }

    // --- Retention ---

    @Nested
    @DisplayName("retention")
    class Retention {

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("the reference lives exactly as long as its row, and a replay does not refresh processed_at")
        void expiresTogether(Owner owner) throws Exception {
            String id = key();
            await(referenced(owner, id, returning("v"), v -> "deleted-resource"));
            execute("UPDATE inbox SET processed_at = NOW() - INTERVAL '60 days'");
            List<String> processedAt = column("SELECT processed_at::text FROM inbox");

            assertEquals(
                    new InboxResult.Duplicate<String>("deleted-resource"),
                    await(referenced(owner, id, returning("v"), v -> "other")));
            assertEquals(processedAt, column("SELECT processed_at::text FROM inbox"));

            assertEquals(1, await(new PgInboxOutboxRepository(pool, new PgDbExceptionMapper()).cleanup(30, 100)));
            assertEquals(0, count("inbox"));

            workCalls.set(0);
            assertEquals(
                    new InboxResult.Processed<>("v", "fresh"),
                    await(referenced(owner, id, returning("v"), v -> "fresh")));
            assertEquals(1, workCalls.get());
        }
    }

    // --- Mapped schema ---

    @Nested
    @DisplayName("mapped schema")
    class MappedSchema {

        private static final String SCHEMA = "mapped_reference";

        @AfterEach
        void dropSchema() throws SQLException {
            execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("claim, update, replay and cleanup touch only the mapped row, atomically with work in public")
        void isolatesMappedTable(Owner owner) throws Exception {
            Flyway.configure()
                    .dataSource(db.jdbcUrl(), db.username(), db.password())
                    .locations("classpath:db/migration/inbox-outbox")
                    .schemas(SCHEMA)
                    .load()
                    .migrate();
            String id = key();
            execute("INSERT INTO public.inbox (message_id, source, processed_at, result_id) VALUES ('" + id + "', '"
                    + SOURCE + "', NOW() - INTERVAL '60 days', 'decoy-id')");
            List<String> decoy = column(decoyRow());
            DbSchemas schemas = new DbSchemas(Map.of("inbox-outbox", SCHEMA));
            InboxService mapped = DaggerInboxResultReferenceIT_MappedComponent.factory()
                    .create(pool, schemas)
                    .inboxService();

            RuntimeException refusal = new IllegalArgumentException("roll everything back");
            assertSame(
                    refusal,
                    failureOf(referenced(
                            owner,
                            pool,
                            mapped,
                            id,
                            tx -> insertOrder(tx, "undone").compose(v -> Future.failedFuture(refusal)),
                            v -> "never")));
            assertEquals(List.of("0"), column("SELECT count(*)::text FROM " + SCHEMA + ".inbox"));
            assertEquals(0, count("orders"));

            InboxResult<String> first = await(referenced(owner, pool, mapped, id, order("book"), v -> "mapped-id"));
            assertTrue(first.isProcessed(), "the decoy row with the same key must not count as a claim");
            assertEquals(List.of("mapped-id"), column("SELECT result_id FROM " + SCHEMA + ".inbox"));
            assertEquals(1, count("orders"));
            assertEquals(
                    new InboxResult.Duplicate<String>("mapped-id"),
                    await(referenced(owner, pool, mapped, id, order("again"), v -> "other")));

            execute("UPDATE " + SCHEMA + ".inbox SET processed_at = NOW() - INTERVAL '60 days'");
            assertEquals(
                    1, await(new PgInboxOutboxRepository(pool, new PgDbExceptionMapper(), schemas).cleanup(30, 100)));
            assertEquals(List.of("0"), column("SELECT count(*)::text FROM " + SCHEMA + ".inbox"));
            assertEquals(decoy, column(decoyRow()));
        }

        private String decoyRow() {
            return "SELECT message_id || '|' || source || '|' || processed_at::text || '|' || result_id"
                    + " FROM public.inbox";
        }
    }

    // --- Diagnostics ---

    @Nested
    @DisplayName("diagnostics")
    class Diagnostics {

        private static final String KEY_MARKER = "key-marker-51d0";
        private static final String ID_MARKER = "id-marker-83ae";
        private static final String VALUE_MARKER = "value-marker-27bc";

        @ParameterizedTest
        @EnumSource(Owner.class)
        @DisplayName("keys, references and work content stay out of logs, result strings and framework error text")
        void redacted(Owner owner) throws Exception {
            ListAppender<ILoggingEvent> logs = new ListAppender<>();
            Logger framework = (Logger) LoggerFactory.getLogger("dev.vertique");
            ch.qos.logback.classic.Level previous = framework.getLevel();
            logs.start();
            framework.addAppender(logs);
            framework.setLevel(ch.qos.logback.classic.Level.TRACE);
            List<String> texts = new ArrayList<>();
            try {
                texts.add(await(referenced(owner, KEY_MARKER, returning(VALUE_MARKER), v -> ID_MARKER))
                        .toString());
                texts.add(await(referenced(owner, KEY_MARKER, returning(VALUE_MARKER), v -> "other"))
                        .toString());

                Throwable overlength = failureOf(referenced(
                        owner, KEY_MARKER + "-2", returning(VALUE_MARKER), v -> ID_MARKER + "x".repeat(256)));
                texts.add(assertInstanceOf(InboxOutboxPersistenceException.class, overlength)
                        .getMessage());

                Throwable empty = failureOf(referenced(owner, KEY_MARKER + "-3", returning(VALUE_MARKER), v -> ""));
                texts.add(assertInstanceOf(IllegalStateException.class, empty).getMessage());

                installTrigger("RETURN NULL;", "BEFORE UPDATE ON inbox FOR EACH ROW");
                Throwable zeroRows =
                        failureOf(referenced(owner, KEY_MARKER + "-4", returning(VALUE_MARKER), v -> ID_MARKER));
                texts.add(assertInstanceOf(InboxOutboxTechnicalException.class, zeroRows)
                        .getMessage());
            } finally {
                framework.detachAppender(logs);
                framework.setLevel(previous);
                logs.stop();
            }
            List.copyOf(logs.list).forEach(event -> texts.add(event.getFormattedMessage()));

            for (String text : texts) {
                for (String marker : List.of(KEY_MARKER, ID_MARKER, VALUE_MARKER)) {
                    if (text != null && text.contains(marker)) {
                        fail("framework output contains " + marker + ": " + text);
                    }
                }
            }
        }
    }

    // --- Call helpers ---

    private <T> Future<InboxResult<T>> referenced(
            Owner owner, String id, Function<SqlClient, Future<T>> work, Function<? super T, String> extractor) {
        return referenced(owner, pool, service, id, work, extractor);
    }

    private <T> Future<InboxResult<T>> referenced(
            Owner owner,
            Pool on,
            InboxService inbox,
            String id,
            Function<SqlClient, Future<T>> work,
            Function<? super T, String> extractor) {
        if (owner == Owner.MANAGED) {
            return inbox.processOnce(id, SOURCE, work, extractor);
        }
        return on.withTransaction(tx -> inbox.processOnce(id, SOURCE, tx, () -> work.apply(tx), extractor));
    }

    private <T> Future<InboxResult<T>> plain(Owner owner, String id, Function<SqlClient, Future<T>> work) {
        return plain(owner, pool, service, id, work);
    }

    private <T> Future<InboxResult<T>> plain(
            Owner owner, Pool on, InboxService inbox, String id, Function<SqlClient, Future<T>> work) {
        if (owner == Owner.MANAGED) {
            return inbox.processOnce(id, SOURCE, work);
        }
        return on.withTransaction(tx -> inbox.processOnce(id, SOURCE, tx, () -> work.apply(tx)));
    }

    private <T> Function<SqlClient, Future<T>> returning(T value) {
        return tx -> {
            workCalls.incrementAndGet();
            return Future.succeededFuture(value);
        };
    }

    private Function<SqlClient, Future<String>> order(String label) {
        return tx -> {
            workCalls.incrementAndGet();
            return insertOrder(tx, label);
        };
    }

    private <T> Function<T, String> counted(String reference) {
        return value -> {
            extractions.incrementAndGet();
            return reference;
        };
    }

    private static Future<String> insertOrder(SqlClient client, String label) {
        return client.preparedQuery("INSERT INTO orders (label) VALUES ($1) RETURNING id")
                .execute(Tuple.of(label))
                .map(rows -> String.valueOf(rows.iterator().next().getLong(0)));
    }

    private static String key() {
        return "msg-" + UUID.randomUUID();
    }

    // --- Infrastructure ---

    private static InboxService serviceOn(Pool on) {
        return DaggerInboxResultReferenceIT_ServiceComponent.factory()
                .create(on)
                .inboxService();
    }

    private static PgConnectOptions options() {
        DbPoolConfig config = db.toPoolConfig();
        return new PgConnectOptions()
                .setHost(config.host())
                .setPort(config.port())
                .setDatabase(config.database())
                .setUser(config.user())
                .setPassword(config.password());
    }

    private static Pool newPool(PgConnectOptions options, int size) {
        return PgBuilder.pool()
                .with(new PoolOptions().setMaxSize(size))
                .connectingTo(options)
                .using(vertx)
                .build();
    }

    /** A pool whose role may connect and INSERT into the Inbox table, and nothing else on it. */
    private static Pool insertOnlyPool() throws SQLException {
        execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + RESTRICTED_ROLE + "') THEN"
                + " CREATE ROLE " + RESTRICTED_ROLE + " LOGIN PASSWORD '" + RESTRICTED_PASSWORD + "'; END IF; END $$");
        execute("GRANT USAGE ON SCHEMA public TO " + RESTRICTED_ROLE);
        execute("REVOKE ALL ON inbox FROM " + RESTRICTED_ROLE);
        execute("GRANT INSERT ON inbox TO " + RESTRICTED_ROLE);
        return newPool(options().setUser(RESTRICTED_ROLE).setPassword(RESTRICTED_PASSWORD), 2);
    }

    private static void installTrigger(String body, String timing) throws SQLException {
        execute("CREATE FUNCTION test_fault() RETURNS trigger AS $$ BEGIN " + body + " END $$ LANGUAGE plpgsql");
        execute("CREATE TRIGGER test_fault " + timing + " EXECUTE FUNCTION test_fault()");
    }

    private static void awaitLockWaiter() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (column("SELECT count(*)::text FROM pg_stat_activity"
                        + " WHERE datname = current_database() AND wait_event_type = 'Lock'")
                .equals(List.of("0"))) {
            if (System.nanoTime() > deadline) {
                fail("no session started waiting on a lock");
            }
            Thread.sleep(20);
        }
    }

    private static void assertNothingCommitted() throws SQLException {
        assertEquals(0, count("inbox"), "no claim may survive");
        assertEquals(0, count("orders"), "no work may survive");
    }

    private static int count(String table) throws SQLException {
        return Integer.parseInt(column("SELECT count(*)::text FROM " + table).get(0));
    }

    private static String storedReference(String messageId) throws SQLException {
        List<String> values = column(
                "SELECT result_id FROM inbox WHERE message_id = '" + messageId + "' AND source = '" + SOURCE + "'");
        assertEquals(1, values.size(), "exactly one Inbox row for the pair");
        return values.get(0);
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

    private static void execute(String sql) throws SQLException {
        try (Connection connection = jdbc();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(db.jdbcUrl(), db.username(), db.password());
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private static Throwable failureOf(Future<?> future) throws Exception {
        try {
            future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return e.getCause();
        }
        return fail("the operation was expected to fail");
    }

    /**
     * A loopback TCP proxy in front of the database that can lose a commit at one of two points: before
     * the COMMIT reaches the server, or after the server has committed but before the client hears of it.
     */
    private static final class CommitProxy {

        enum Mode {
            PASS,
            DROP_COMMIT,
            DROP_ACKNOWLEDGEMENT
        }

        volatile Mode mode = Mode.PASS;
        final AtomicBoolean triggered = new AtomicBoolean();
        private NetServer server;
        private NetClient client;
        private int port;

        static CommitProxy start() throws Exception {
            CommitProxy proxy = new CommitProxy();
            proxy.client = vertx.createNetClient();
            proxy.server = vertx.createNetServer().connectHandler(proxy::accept);
            proxy.port = await(proxy.server.listen(0, "127.0.0.1")).actualPort();
            return proxy;
        }

        PgConnectOptions options() {
            return InboxResultReferenceIT.options().setHost("127.0.0.1").setPort(port);
        }

        private void accept(NetSocket front) {
            front.pause();
            DbPoolConfig config = db.toPoolConfig();
            client.connect(config.port(), config.host())
                    .onFailure(failure -> front.close())
                    .onSuccess(back -> {
                        AtomicBoolean awaitingAcknowledgement = new AtomicBoolean();
                        front.handler(bytes -> {
                            if (mode != Mode.PASS && containsCommit(bytes.getBytes())) {
                                triggered.set(true);
                                if (mode == Mode.DROP_COMMIT) {
                                    front.close();
                                    back.close();
                                    return;
                                }
                                awaitingAcknowledgement.set(true);
                            }
                            back.write(bytes);
                        });
                        back.handler(bytes -> {
                            if (awaitingAcknowledgement.get()) {
                                // the COMMIT command tag proves the server committed; the client never sees it
                                if (containsCommit(bytes.getBytes())) {
                                    front.close();
                                    back.close();
                                }
                                return;
                            }
                            front.write(bytes);
                        });
                        front.closeHandler(ignored -> back.close());
                        back.closeHandler(ignored -> front.close());
                        front.resume();
                    });
        }

        private static boolean containsCommit(byte[] bytes) {
            return new String(bytes, StandardCharsets.ISO_8859_1).contains("COMMIT");
        }

        void close() throws Exception {
            await(server.close());
            await(client.close());
        }
    }
}
