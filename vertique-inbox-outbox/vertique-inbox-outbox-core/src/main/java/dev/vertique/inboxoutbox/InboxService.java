// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Service for processing inbound messages exactly once within a database transaction.
 *
 * <p>The inbox pattern guarantees that a message identified by a {@code (messageId, source)}
 * pair is processed at most once, even if the same message is delivered multiple times (e.g.,
 * due to at-least-once delivery semantics in Kafka or other messaging systems).
 *
 * <p>If the {@code (messageId, source)} pair has not been seen before, the service records it and
 * invokes the work; otherwise it returns a {@link InboxResult.Duplicate} without invoking the work.
 *
 * <p>The overloads make two independent choices:
 * <ul>
 *   <li><b>Transaction owner.</b> Passing {@code tx} leaves the transaction with the caller: the
 *       service never begins, commits or rolls back, and its result is provisional until the caller
 *       commits. Omitting {@code tx} makes the service open one transaction, pass its client to the
 *       work and report success only after the commit is confirmed.</li>
 *   <li><b>Identifier.</b> Passing a final {@code referenceId} function records the identifier it
 *       extracts from the work value, so that a later duplicate can return it from
 *       {@link InboxResult#resultId()}. Omitting it records and returns no identifier.</li>
 * </ul>
 *
 * <p>Example usage:
 * <pre>{@code
 * Future<InboxResult<Void>> result = inboxService.processOnce(
 *     event.messageId(), "orders-service", tx,
 *     () -> orderRepository.save(order, tx));
 * }</pre>
 */
public interface InboxService {

    /**
     * Processes the given work exactly once for the specified message identifier within the
     * provided transaction.
     *
     * <p>If the {@code (messageId, source)} pair has not been processed before, the inbox
     * record is inserted and {@code work} is invoked. If it has already been processed, the
     * work is skipped and a {@link InboxResult.Duplicate} is returned. Both the inbox insert
     * and the work execute within the same {@code tx} transaction, ensuring atomicity.
     *
     * @param <T>       the type of value produced by the work function
     * @param messageId globally unique identifier for the inbound message
     * @param source    logical name of the system or topic that produced the message
     * @param tx        open database transaction to use for both deduplication and work
     * @param work      supplier of the async work to perform if the message is new
     * @return a {@link Future} that completes with {@link InboxResult.Processed} containing the
     *         work result, or {@link InboxResult.Duplicate} if the message was already processed
     */
    <T> Future<InboxResult<T>> processOnce(String messageId, String source, SqlClient tx, Supplier<Future<T>> work);

    /**
     * Processes the given work exactly once within the provided transaction and records an identifier
     * for the work's result.
     *
     * <p>For a new pair, {@code referenceId} is applied once to the successful work value (which may be
     * {@code null}) and the returned identifier is stored on the inbox row in {@code tx}. The result is
     * {@link InboxResult.Processed} with the original value and the identifier. For a recorded pair,
     * neither function is called and the result is {@link InboxResult.Duplicate} with the stored
     * identifier, or with {@code null} when the row has none.
     *
     * <p>The extractor must be synchronous and free of side effects. A {@code null} or empty identifier
     * fails the future with {@link IllegalStateException}. The caller must propagate any failure out
     * of its transaction so that the claim and the work roll back together.
     *
     * <p>The default implementation returns a future failed with {@link UnsupportedOperationException}
     * and calls neither function.
     *
     * @param <T>         the type of value produced by the work function
     * @param messageId   identifier of the inbound message
     * @param source      logical name of the system or topic that produced the message
     * @param tx          open database transaction owned by the caller
     * @param work        supplier of the async work to perform if the message is new
     * @param referenceId extracts the identifier to record from the work value
     * @return a future with the provisional outcome, final only once the caller has committed
     */
    default <T> Future<InboxResult<T>> processOnce(
            String messageId,
            String source,
            SqlClient tx,
            Supplier<Future<T>> work,
            Function<? super T, String> referenceId) {
        return Future.failedFuture(
                new UnsupportedOperationException("This InboxService does not support reference processing"));
    }

    /**
     * Processes the given work exactly once in a transaction the service opens and ends.
     *
     * <p>The work receives the transaction's client; only operations on that client take part in the
     * transaction. It must return all of its asynchronous work in its future and must not commit, close
     * or retain the client. The service commits on success, including for a duplicate, and completes
     * the returned future successfully only after the commit is confirmed. On a processing failure it
     * rolls back and fails with that failure. It never retries.
     *
     * <p>The default implementation returns a future failed with {@link UnsupportedOperationException}
     * and does not call the work.
     *
     * @param <T>       the type of value produced by the work function
     * @param messageId identifier of the inbound message
     * @param source    logical name of the system or topic that produced the message
     * @param work      the async work to perform on the transaction's client if the message is new
     * @return a future with the committed outcome
     */
    default <T> Future<InboxResult<T>> processOnce(
            String messageId, String source, Function<SqlClient, Future<T>> work) {
        return Future.failedFuture(
                new UnsupportedOperationException("This InboxService does not support managed transactions"));
    }

    /**
     * Processes the given work exactly once in a transaction the service opens and ends, and records
     * an identifier for the work's result.
     *
     * <p>Combines the transaction handling of {@link #processOnce(String, String, Function)} with the
     * identifier handling of {@link #processOnce(String, String, SqlClient, Supplier, Function)}.
     *
     * <p>The default implementation returns a future failed with {@link UnsupportedOperationException}
     * and calls neither function.
     *
     * @param <T>         the type of value produced by the work function
     * @param messageId   identifier of the inbound message
     * @param source      logical name of the system or topic that produced the message
     * @param work        the async work to perform on the transaction's client if the message is new
     * @param referenceId extracts the identifier to record from the work value
     * @return a future with the committed outcome
     */
    default <T> Future<InboxResult<T>> processOnce(
            String messageId,
            String source,
            Function<SqlClient, Future<T>> work,
            Function<? super T, String> referenceId) {
        return Future.failedFuture(new UnsupportedOperationException(
                "This InboxService does not support managed transactions with reference processing"));
    }
}
