// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.postgresql;

import dev.vertique.inboxoutbox.InboxRepository;
import dev.vertique.inboxoutbox.InboxResult;
import dev.vertique.inboxoutbox.InboxService;
import dev.vertique.inboxoutbox.exception.InboxOutboxPersistenceException;
import dev.vertique.inboxoutbox.exception.InboxOutboxTechnicalException;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Default implementation of {@link InboxService} backed by an {@link InboxRepository}.
 *
 * <p>Every overload claims the message through {@link InboxRepository#tryInsert} and invokes the
 * work only when the message is new. The claim, the work and any identifier statement share one
 * transaction: the caller's when a client is supplied, otherwise one this service opens on the
 * repository's pool.
 *
 * <p>Failures of the service's own store operations (claim, identifier update, identifier read,
 * and for managed calls connection acquisition, begin and commit) are wrapped by
 * {@link PgInboxOutboxExceptionMapper} so that callers see
 * {@link InboxOutboxPersistenceException} instead of raw data-access or driver exceptions. Each
 * translation is attached to the store operation itself, so failures from the caller-supplied
 * work and reference extractor propagate UNWRAPPED, including data-access failures.
 *
 * <p>Identifier handling and managed transactions need {@link PgInboxOutboxRepository}. A service
 * constructed over another {@link InboxRepository} supports only
 * {@link #processOnce(String, String, SqlClient, Supplier)}.
 *
 * <p>Registered as a singleton by {@link InboxPostgresqlModule}.
 */
@Slf4j
@Singleton
class DefaultInboxService implements InboxService {

    private final InboxRepository repository;
    private final PgInboxOutboxExceptionMapper exceptionMapper;

    /**
     * Creates a new inbox service.
     *
     * @param repository      the inbox repository for deduplication record storage
     * @param exceptionMapper the exception mapper that translates data-access failures into
     *                        inbox/outbox-domain exceptions at the service boundary
     */
    @Inject
    DefaultInboxService(InboxRepository repository, PgInboxOutboxExceptionMapper exceptionMapper) {
        this.repository = repository;
        this.exceptionMapper = exceptionMapper;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Delegates to {@link InboxRepository#tryInsert} within the provided transaction.
     * When the insert succeeds (new message), invokes {@code work} and wraps the result in
     * {@link InboxResult.Processed}. When a conflict is detected (duplicate), skips {@code work}
     * and returns {@link InboxResult.Duplicate} immediately.
     *
     * <p>The {@code recover} that applies {@link PgInboxOutboxExceptionMapper#translate} is chained
     * on the {@code tryInsert} future BEFORE the {@code compose} that invokes {@code work}. This
     * ensures ONLY repository failures are wrapped; failures raised by {@code work.get()} inside
     * the {@code compose} propagate unchanged.
     */
    @Override
    public <T> Future<InboxResult<T>> processOnce(
            String messageId, String source, SqlClient tx, Supplier<Future<T>> work) {
        return claim(messageId, source, tx).compose(inserted -> {
            if (inserted) {
                return work.get().map(value -> (InboxResult<T>) new InboxResult.Processed<>(value));
            }
            return Future.succeededFuture(new InboxResult.Duplicate<>());
        });
    }

    @Override
    public <T> Future<InboxResult<T>> processOnce(
            String messageId,
            String source,
            SqlClient tx,
            Supplier<Future<T>> work,
            Function<? super T, String> referenceId) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(tx, "tx");
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(referenceId, "referenceId");
        if (!fitsColumn(messageId) || !fitsColumn(source)) {
            return invalidColumn();
        }
        if (!(repository instanceof PgInboxOutboxRepository store)) {
            return unsupported();
        }
        return processReferenced(store, messageId, source, tx, work, referenceId);
    }

    @Override
    public <T> Future<InboxResult<T>> processOnce(
            String messageId, String source, Function<SqlClient, Future<T>> work) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(work, "work");
        if (!fitsColumn(messageId) || !fitsColumn(source)) {
            return invalidColumn();
        }
        if (!(repository instanceof PgInboxOutboxRepository store)) {
            return unsupported();
        }
        return inTransaction(store, tx -> processOnce(messageId, source, tx, () -> invokeWork(() -> work.apply(tx))));
    }

    @Override
    public <T> Future<InboxResult<T>> processOnce(
            String messageId,
            String source,
            Function<SqlClient, Future<T>> work,
            Function<? super T, String> referenceId) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(referenceId, "referenceId");
        if (!fitsColumn(messageId) || !fitsColumn(source)) {
            return invalidColumn();
        }
        if (!(repository instanceof PgInboxOutboxRepository store)) {
            return unsupported();
        }
        return inTransaction(
                store, tx -> processReferenced(store, messageId, source, tx, () -> work.apply(tx), referenceId));
    }

    private Future<Boolean> claim(String messageId, String source, SqlClient tx) {
        return repository
                .tryInsert(messageId, source, tx)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "inbox tryInsert")));
    }

    private <T> Future<InboxResult<T>> processReferenced(
            PgInboxOutboxRepository store,
            String messageId,
            String source,
            SqlClient tx,
            Supplier<Future<T>> work,
            Function<? super T, String> referenceId) {
        return claim(messageId, source, tx)
                .compose(inserted -> inserted
                        ? invokeWork(work)
                                .compose(value -> recordReference(store, messageId, source, tx, value, referenceId))
                        : replay(store, messageId, source, tx));
    }

    private <T> Future<InboxResult<T>> recordReference(
            PgInboxOutboxRepository store,
            String messageId,
            String source,
            SqlClient tx,
            T value,
            Function<? super T, String> referenceId) {
        String resultId;
        try {
            resultId = referenceId.apply(value);
        } catch (Throwable t) {
            return Future.failedFuture(t);
        }
        if (resultId == null || resultId.isEmpty()) {
            return Future.failedFuture(
                    new IllegalStateException("Inbox reference extractor returned a null or empty identifier"));
        }
        if (!fitsColumn(resultId)) {
            return invalidColumn();
        }
        return store.setInboxResultId(messageId, source, resultId, tx)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "inbox setResultId")))
                .compose(stored -> {
                    if (stored.size() != 1) {
                        return Future.failedFuture(new InboxOutboxTechnicalException(
                                "Inbox reference update did not affect exactly one row"));
                    }
                    if (!resultId.equals(stored.get(0))) {
                        return Future.failedFuture(new InboxOutboxTechnicalException(
                                "Inbox reference identifier cannot be stored unchanged"));
                    }
                    return Future.succeededFuture(new InboxResult.Processed<>(value, resultId));
                });
    }

    private <T> Future<InboxResult<T>> replay(
            PgInboxOutboxRepository store, String messageId, String source, SqlClient tx) {
        // A second statement, so that at READ COMMITTED it sees a winner that committed while the claim waited.
        return store.findInboxResultId(messageId, source, tx)
                .recover(t -> Future.failedFuture(exceptionMapper.translate(t, "inbox findResultId")))
                .compose(row -> row.isPresent()
                        ? Future.succeededFuture(
                                new InboxResult.Duplicate<T>(row.get().resultId()))
                        : Future.failedFuture(new InboxOutboxPersistenceException(
                                "Inbox row disappeared after a claim conflict during inbox/outbox operation"
                                        + " 'inbox findResultId'",
                                null,
                                true)));
    }

    /** Calls the work and turns a synchronous throw or a null future into a failed future. */
    private static <T> Future<T> invokeWork(Supplier<Future<T>> work) {
        Future<T> result;
        try {
            result = work.get();
        } catch (Throwable t) {
            return Future.failedFuture(t);
        }
        return result != null
                ? result
                : Future.failedFuture(new IllegalStateException("Inbox work returned a null future"));
    }

    /**
     * Runs {@code processing} in one transaction. Only acquisition, begin and commit failures are
     * translated here; a processing failure is returned as it is, after the rollback has settled.
     */
    private <T> Future<T> inTransaction(PgInboxOutboxRepository store, Function<SqlClient, Future<T>> processing) {
        return translated(store, store.pool().getConnection(), "inbox acquireConnection")
                .compose(conn -> runInTransaction(store, conn, processing).onComplete(ignored -> conn.close()));
    }

    private <T> Future<T> runInTransaction(
            PgInboxOutboxRepository store, SqlConnection conn, Function<SqlClient, Future<T>> processing) {
        return translated(store, conn.begin(), "inbox beginTransaction")
                .compose(tx -> invokeWork(() -> processing.apply(conn))
                        .transform(outcome -> outcome.succeeded()
                                ? translated(store, tx.commit(), "inbox commitTransaction")
                                        .map(ignored -> outcome.result())
                                : rollBack(tx, outcome.cause())));
    }

    private static <T> Future<T> rollBack(Transaction tx, Throwable failure) {
        // A failed statement can end the transaction before we get here; that is not a rollback failure.
        boolean alreadyEnded = tx.completion().isComplete();
        return tx.rollback().transform(rollback -> {
            if (rollback.failed() && !alreadyEnded) {
                log.warn(
                        "Inbox transaction rollback failed after a processing failure [{}]",
                        rollback.cause().getClass().getName());
            }
            return Future.failedFuture(failure);
        });
    }

    private <R> Future<R> translated(PgInboxOutboxRepository store, Future<R> operation, String label) {
        return operation.recover(t -> Future.failedFuture(
                exceptionMapper.translate(store.exceptionMapper().translate(t, label), label)));
    }

    // PostgreSQL silently drops trailing spaces beyond a VARCHAR bound. Reject those inputs
    // before a claim can collide with a shorter key. Count Unicode characters, not UTF-16 units.
    private static boolean fitsColumn(String text) {
        return text.length() <= 510
                && text.codePointCount(0, text.length()) <= 255
                && text.codePoints()
                        .noneMatch(c -> c == 0 || (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE));
    }

    private static <T> Future<T> invalidColumn() {
        return Future.failedFuture(
                new InboxOutboxPersistenceException("Inbox key or reference cannot be stored unchanged", null, false));
    }

    private static <T> Future<T> unsupported() {
        return Future.failedFuture(
                new UnsupportedOperationException("This inbox operation requires PgInboxOutboxRepository"));
    }
}
