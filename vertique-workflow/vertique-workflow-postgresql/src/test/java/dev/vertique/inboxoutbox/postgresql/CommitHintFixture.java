// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.inboxoutbox.postgresql;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The test-only fixture of the post-commit claim experiment: it queues the id of a committed outbox row as a hint on
 * the writer's own node and wakes that node's relay, and does nothing else.
 *
 * <p>The fixture is never a second claim path. A hint is bookkeeping plus a wake-up of the relay's single poll loop,
 * through {@link RelayHandle#wake()}. The woken relay claims through its ordinary batch: the hinted row is claimed
 * only if the ordinary claim finds it eligible, with the ordinary capacity, predicates, ordering, lease, expiry gate,
 * attempt accounting and settlement. A relay that loses the race for the row finds nothing to claim and does
 * nothing. The fixture never sends, claims or updates a row, and never changes a row's eligibility.
 *
 * <p>Rows are written through a {@link Write}, the writer's outer transaction. The fixture hears of the rows only
 * from the transaction's own outcome: {@link #afterCommit} after a confirmed outer commit, {@link #discard} after a
 * rollback or an uncertain commit.
 *
 * <p>The notification and the polling of the relay run unchanged beside the fixture.
 */
public final class CommitHintFixture {

    private static final long PRUNE_DELAY_MS = 250L;
    private static final ScheduledExecutorService PRUNER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "commit-hint-pruner");
        thread.setDaemon(true);
        return thread;
    });

    private final RelayHandle relay;
    private final int capacity;
    private final Deque<Long> pending = new ArrayDeque<>();
    private volatile Pool pool;
    private long queued;
    private long dropped;

    /**
     * Creates the fixture of one writer node.
     *
     * @param relay    the relay of the writer node; hints wake only this relay
     * @param capacity the most hints held at once, which is one claim batch of the relay
     */
    public CommitHintFixture(RelayHandle relay, int capacity) {
        this.relay = relay;
        this.capacity = capacity;
    }

    /**
     * Records the ids of rows whose outer transaction has confirmed its commit, and wakes the relay.
     *
     * <p>Contract for an implementation. Each id becomes a pending hint unless it is already pending (hints coalesce,
     * so an id is queued once). The queue holds at most {@code capacity} ids: an id that does not fit is dropped and
     * counted in {@link #dropped()}, never queued and never waited for. A queued id is counted in {@link #queued()}.
     * When at least one id was queued the relay is woken exactly through {@link RelayHandle#wake()}; when every id
     * was dropped, when the relay has not started, or when the wake-up fails, nothing else happens and no error
     * reaches the caller. A stop does not drop hints: they stay queued, and a wake-up of a relay that is no longer
     * running does nothing, because the relay ignores it when it is not running. Stale pending ids (rows already
     * claimed, which are removed only when the fixture next reads them) can fill the queue under load, so that later
     * ids are dropped and arm B behaves more like arm A. That bias is toward the default and so is conservative. The method returns at once, may run on any thread and is safe for
     * concurrent use. A pending hint is removed once the row has left the pending state; the fixture decides that by
     * reading the row, never by claiming it.
     *
     * @param rowIds the ids of the committed rows, in write order; never queued before the commit is confirmed
     */
    public void afterCommit(Collection<Long> rowIds) {
        if (rowIds == null || rowIds.isEmpty()) return;
        prune();
        boolean queuedAny = false;
        synchronized (this) {
            for (Long id : rowIds) {
                if (id == null || pending.contains(id)) continue;
                if (pending.size() >= capacity) {
                    dropped++;
                } else {
                    pending.addLast(id);
                    queued++;
                    queuedAny = true;
                }
            }
        }
        if (!queuedAny) return;
        try {
            if (relay.isStarted()) relay.wake();
        } catch (RuntimeException ignored) {
            // A stopped relay or a failed wake-up leaves the ordinary notification and poll to claim the row.
        }
        PRUNER.schedule(this::prune, PRUNE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Forgets the rows of an outer transaction that did not commit for certain: a rollback, a failed commit or a
     * commit whose result is unknown. Nothing is queued, nothing is counted as dropped and the relay is not woken.
     *
     * @param rowIds the ids the transaction had recorded; they may not exist
     */
    public void discard(Collection<Long> rowIds) {
        // Nothing was queued before the outcome was known, so there is nothing to forget and nothing to count.
    }

    /**
     * Removes every pending hint whose row has left the pending state. The fixture only reads the rows; it never
     * claims, sends or updates one. A failed read keeps the hints, which the next pass retries.
     */
    private void prune() {
        Pool reader = pool;
        List<Long> snapshot = pending();
        if (reader == null || snapshot.isEmpty()) return;
        try {
            reader.preparedQuery("SELECT id FROM outbox WHERE id = ANY($1) AND state = 'PENDING'")
                    .execute(Tuple.tuple().addArrayOfLong(snapshot.toArray(new Long[0])))
                    .onSuccess(rows -> {
                        Set<Long> stillPending = new HashSet<>();
                        rows.forEach(row -> stillPending.add(row.getLong("id")));
                        synchronized (this) {
                            for (Long id : snapshot) {
                                if (!stillPending.contains(id)) pending.remove(id);
                            }
                        }
                    });
        } catch (RuntimeException ignored) {
            // The pool is closed: the hints stay until the fixture is dropped.
        }
    }

    /** The ids queued and not yet cleared, oldest first. */
    public synchronized List<Long> pending() {
        return List.copyOf(pending);
    }

    /** The number of hints queued since the fixture was created. */
    public synchronized long queued() {
        return queued;
    }

    /** The number of hints dropped for lack of room since the fixture was created. */
    public synchronized long dropped() {
        return dropped;
    }

    /** The most hints held at once. */
    public int capacity() {
        return capacity;
    }

    /** The relay this fixture wakes. */
    RelayHandle relay() {
        return relay;
    }

    /**
     * Begins an outer transaction whose rows are hinted after its commit is confirmed.
     *
     * @param pool the writer node's pool
     * @return the open transaction
     */
    public Future<Write> begin(Pool pool) {
        this.pool = pool;
        return Write.begin(pool, this);
    }

    /**
     * Begins the same outer transaction with no fixture behind it, as the production writer runs: nothing is ever
     * hinted. The paired runs use it for the arm that has no fixture and for a row written with no local hint.
     *
     * @param pool the writer node's pool
     * @return the open transaction
     */
    public static Future<Write> beginUnhinted(Pool pool) {
        return Write.begin(pool, null);
    }

    /**
     * One outer transaction of a writer. The caller runs its statements on {@link #connection()}, may nest
     * savepoints, tells the transaction which outbox rows it wrote through {@link #record}, and then commits or rolls
     * back. A savepoint release does not commit anything; only the outer {@link #commit()} does.
     */
    public static final class Write {

        private final SqlConnection connection;
        private final Transaction transaction;
        private final CommitHintFixture owner;
        private final List<Long> rows = new ArrayList<>();
        private final Map<String, Integer> savepoints = new LinkedHashMap<>();
        private Instant beforeCommit;
        private boolean finished;

        private Write(SqlConnection connection, Transaction transaction, CommitHintFixture owner) {
            this.connection = connection;
            this.transaction = transaction;
            this.owner = owner;
        }

        static Future<Write> begin(Pool pool, CommitHintFixture owner) {
            return pool.getConnection().compose(connection -> connection
                    .begin()
                    .map(transaction -> new Write(connection, transaction, owner))
                    .onFailure(failure -> connection.close()));
        }

        /** The connection of the transaction. */
        public SqlConnection connection() {
            return connection;
        }

        /**
         * Notes an outbox row this transaction wrote, at any savepoint depth. The row is hinted only if the outer
         * transaction commits and the row has not been rolled back to a savepoint first.
         */
        public synchronized void record(long rowId) {
            rows.add(rowId);
        }

        /** The rows recorded so far that are still part of the transaction. */
        public synchronized List<Long> recorded() {
            return List.copyOf(rows);
        }

        /** Opens a savepoint; the rows recorded afterwards belong to it. */
        public Future<Void> savepoint(String name) {
            synchronized (this) {
                savepoints.put(name, rows.size());
            }
            return connection.query("SAVEPOINT " + name).execute().mapEmpty();
        }

        /**
         * Releases a savepoint. The rows written under it stay part of the transaction and are hinted only if the
         * outer transaction later commits; releasing is not a commit.
         */
        public Future<Void> release(String name) {
            synchronized (this) {
                savepoints.remove(name);
            }
            return connection.query("RELEASE SAVEPOINT " + name).execute().mapEmpty();
        }

        /** Rolls back to a savepoint; the rows recorded after it are forgotten. */
        public Future<Void> rollbackTo(String name) {
            synchronized (this) {
                Integer mark = savepoints.get(name);
                if (mark != null) {
                    rows.subList(mark, rows.size()).clear();
                }
            }
            return connection.query("ROLLBACK TO SAVEPOINT " + name).execute().mapEmpty();
        }

        /**
         * The database clock read inside the transaction immediately before the commit statement, which is never
         * later than the commit itself, or {@code null} before {@link #commit()} ran.
         */
        public synchronized Instant databaseTimeBeforeCommit() {
            return beforeCommit;
        }

        /**
         * Commits the outer transaction and closes its connection. Only a confirmed commit reaches
         * {@link CommitHintFixture#afterCommit}; a failed or uncertain commit reaches
         * {@link CommitHintFixture#discard}. The hint is never delivered before the commit has been confirmed.
         */
        public Future<Void> commit() {
            List<Long> written;
            synchronized (this) {
                written = List.copyOf(rows);
                finished = true;
            }
            return connection
                    .query("SELECT clock_timestamp() AS now")
                    .execute()
                    .compose(result -> {
                        synchronized (this) {
                            beforeCommit = result.iterator()
                                    .next()
                                    .getOffsetDateTime("now")
                                    .toInstant();
                        }
                        return transaction.commit();
                    })
                    .onSuccess(done -> {
                        if (owner != null) owner.afterCommit(written);
                    })
                    .onFailure(failure -> {
                        if (owner != null) owner.discard(written);
                    })
                    .eventually(() -> connection.close());
        }

        /** Rolls back the outer transaction and closes its connection. Nothing is hinted. */
        public Future<Void> rollback() {
            List<Long> written;
            synchronized (this) {
                written = List.copyOf(rows);
                finished = true;
            }
            return transaction
                    .rollback()
                    .onComplete(done -> {
                        if (owner != null) owner.discard(written);
                    })
                    .eventually(() -> connection.close());
        }

        /** Whether the transaction has been committed or rolled back. */
        public synchronized boolean finished() {
            return finished;
        }
    }
}
