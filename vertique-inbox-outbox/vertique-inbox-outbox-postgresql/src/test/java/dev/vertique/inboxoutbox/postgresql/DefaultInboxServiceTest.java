// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dev.vertique.db.exception.DataAccessException;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.inboxoutbox.InboxResult;
import dev.vertique.inboxoutbox.InboxService;
import dev.vertique.inboxoutbox.exception.InboxOutboxPersistenceException;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import jakarta.inject.Singleton;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the PostgreSQL {@link InboxService} binding with a stubbed SQL client — deduplication
 * routing, work invocation, failure propagation, and exception-mapper boundary placement. The service is
 * resolved through {@link InboxPostgresqlModule}, so the tests do not depend on how it is constructed.
 */
class DefaultInboxServiceTest {

    InboxService service;
    SqlClient tx;
    PreparedQuery<RowSet<Row>> claim;

    @Singleton
    @Component(modules = {InboxPostgresqlModule.class, MapperModule.class})
    interface ServiceComponent {

        InboxService inboxService();

        @Component.Factory
        interface Factory {
            ServiceComponent create(@BindsInstance Pool pool);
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

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        service = DaggerDefaultInboxServiceTest_ServiceComponent.factory()
                .create(mock(Pool.class))
                .inboxService();
        tx = mock(SqlClient.class);
        claim = mock(PreparedQuery.class);
        when(tx.preparedQuery(anyString())).thenReturn(claim);
    }

    @SuppressWarnings("unchecked")
    private void claimAffects(int rows) {
        RowSet<Row> result = mock(RowSet.class);
        when(result.rowCount()).thenReturn(rows);
        when(claim.execute(any(Tuple.class))).thenReturn(Future.succeededFuture(result));
    }

    @Nested
    class processOnce {

        @Test
        @DisplayName("new message executes work and returns Processed without a result ID")
        void newMessageExecutesWorkAndReturnsProcessed() {
            claimAffects(1);

            AtomicBoolean workCalled = new AtomicBoolean(false);
            Future<InboxResult<String>> future = service.processOnce("msg-1", "source-a", tx, () -> {
                workCalled.set(true);
                return Future.succeededFuture("hello");
            });

            assertTrue(future.succeeded(), "future should succeed");
            assertInstanceOf(InboxResult.Processed.class, future.result(), "should be Processed");
            assertTrue(workCalled.get(), "work supplier should have been called");
            assertEquals("hello", future.result().value());
            assertEquals(new InboxResult.Processed<>("hello"), future.result());
            verify(tx).preparedQuery(anyString());
        }

        @Test
        @DisplayName("duplicate message skips work and returns Duplicate without a lookup")
        void duplicateMessageSkipsWorkAndReturnsDuplicate() {
            claimAffects(0);

            AtomicBoolean workCalled = new AtomicBoolean(false);
            Future<InboxResult<String>> future = service.processOnce("msg-1", "source-a", tx, () -> {
                workCalled.set(true);
                return Future.succeededFuture("should not be called");
            });

            assertTrue(future.succeeded(), "future should succeed");
            assertEquals(new InboxResult.Duplicate<String>(), future.result());
            assertFalse(workCalled.get(), "work supplier must NOT be called");
            verify(tx).preparedQuery(anyString());
        }

        @Test
        @DisplayName("repository DataAccessException failure is wrapped as InboxOutboxPersistenceException")
        void repositoryDataAccessExceptionIsWrappedAsPersistenceException() {
            DataAccessException dbFailure = new DataAccessException("connection lost", null, null, null, null);
            when(claim.execute(any(Tuple.class))).thenReturn(Future.failedFuture(dbFailure));

            AtomicBoolean workCalled = new AtomicBoolean(false);
            Future<InboxResult<String>> future = service.processOnce("msg-1", "source-a", tx, () -> {
                workCalled.set(true);
                return Future.succeededFuture("should not be called");
            });

            assertTrue(future.failed(), "future should fail");
            assertInstanceOf(
                    InboxOutboxPersistenceException.class,
                    future.cause(),
                    "DataAccessException from repository must be wrapped in InboxOutboxPersistenceException");
            assertSame(
                    dbFailure, future.cause().getCause(), "original DataAccessException must be chained as the cause");
            assertFalse(workCalled.get(), "work supplier must NOT be called");
        }

        @Test
        @DisplayName("work failure propagates UNCHANGED — not wrapped by exception mapper")
        void workFailurePropagatesUnchanged() {
            claimAffects(1);

            RuntimeException workError = new RuntimeException("work exploded");
            Future<InboxResult<String>> future =
                    service.processOnce("msg-2", "source-b", tx, () -> Future.failedFuture(workError));

            assertTrue(future.failed(), "future should fail when work fails");
            assertSame(
                    workError,
                    future.cause(),
                    "work failure must be the same instance — not wrapped by PgInboxOutboxExceptionMapper");
            verify(tx).preparedQuery(anyString());
        }

        @Test
        @DisplayName("a data-access failure raised by the work is not translated")
        void workDataAccessFailurePropagatesUnchanged() {
            claimAffects(1);

            DataAccessException workError = new DataAccessException("domain store", null, null, null, null);
            Future<InboxResult<String>> future =
                    service.processOnce("msg-3", "source-b", tx, () -> Future.failedFuture(workError), value -> "id");

            assertTrue(future.failed());
            assertSame(workError, future.cause());
        }
    }
}
