// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2
package dev.vertique.workflow.postgresql.engine;

import static dev.vertique.workflow.postgresql.engine.DeadlineHandoffGraph.await;

import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.scope.ScopeContext;
import dev.vertique.core.scope.ScopeKey;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.test.PostgresContainer;
import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxPublishCompletedEvent;
import dev.vertique.inboxoutbox.OutboxReplyControl;
import dev.vertique.inboxoutbox.OutboxService;
import dev.vertique.workflow.engine.spi.SignalWaitRecord;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.postgresql.executor.PgWorkflowCommandRepository;
import dev.vertique.workflow.postgresql.repository.PgWorkflowSignalWaitRepository;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Drives {@link DeadlineHandoffGraph} the way the handoff proofs need: it writes an expiring row and the cutoff of its
 * wait in one transaction, holds that transaction at its commit while a lock is queued ahead of the relay, and reads
 * back the rows, the events and the locks the relay holds or waits for.
 *
 * <p>Nothing here sleeps for a fixed time. A test waits on a database predicate: a lock that is queued, a backend that
 * waits for a lock, a row that changed, the database clock passing a cutoff.
 */
final class DeadlineHandoffRig implements AutoCloseable {

    /** The key of the advisory lock the test holds while a seed transaction waits at its commit. */
    private static final long SEED_KEY = 7_302_031L;

    /** Restricts a lock query to this database, so that other databases of the server never match. */
    private static final String THIS_DATABASE =
            "database = (SELECT oid FROM pg_database WHERE datname = current_database())";

    private static final long WAIT_LIMIT_NANOS = Duration.ofSeconds(30).toNanos();

    final DeadlineHandoffGraph graph;
    final Pool pool;
    private final PostgresContainer db;
    private final PgWorkflowCommandRepository commands;
    private final PgWorkflowSignalWaitRepository waits;
    private final OutboxService outbox;
    private final List<AutoCloseable> open = new ArrayList<>();

    DeadlineHandoffRig(Vertx vertx, PostgresContainer db, DeadlineHandoffGraph.Settings settings) {
        this.db = db;
        this.graph = new DeadlineHandoffGraph(vertx, db, settings);
        Pool created = null;
        try {
            created = RelayGraph.pool(vertx, db.toPoolConfig(), RelayGraph.options(db));
            this.outbox = graph.graph.outboxService();
        } catch (RuntimeException | Error failure) {
            if (created != null) await(created.close());
            graph.close();
            throw failure;
        }
        this.pool = created;
        this.commands = new PgWorkflowCommandRepository(pool, new PgDbExceptionMapper());
        this.waits = new PgWorkflowSignalWaitRepository(pool, new PgDbExceptionMapper());
    }

    DeadlineHandoffGraph.ParcelService service() {
        return graph.graph.parcelService();
    }

    /**
     * One admitted visit.
     *
     * @param reference the label of the visit
     * @param instance  the workflow instance that waits
     * @param waitId    the id of its wait
     * @param entryId   the id of the expiring outbox row
     * @param admitted  the database time the write admitted the row
     * @param expiresAt the cutoff E the row and the wait carry
     */
    record Visit(
            String reference,
            WorkflowInstanceId instance,
            UUID waitId,
            long entryId,
            Instant admitted,
            Instant expiresAt) {}

    // --- Seeding ---

    /** Writes a visit that the relay may claim as soon as the call returns. */
    Visit seed(String reference, Duration budget) {
        return seed(reference, DeadlineHandoffGraph.TRACK, budget);
    }

    /** Writes a visit for the given target that the relay may claim as soon as the call returns. */
    Visit seed(String reference, String target, Duration budget) {
        try (Seeding seeding = beginSeed(reference, target, budget, false)) {
            return seeding.commit();
        }
    }

    /**
     * Starts a visit and writes its expiring row and the cutoff of its wait in one transaction that then waits at its
     * commit. The returned seeding is held there, so that a lock can be queued behind it and be granted before the
     * relay can see the row.
     *
     * @param reference the label of the visit
     * @param budget    the time after admission to await a reply
     * @param undecodable whether the stored payload of the row is replaced, inside the transaction, by one the target
     *                  cannot decode
     */
    Seeding beginSeed(String reference, Duration budget, boolean undecodable) {
        return beginSeed(reference, DeadlineHandoffGraph.TRACK, budget, undecodable);
    }

    /** As {@link #beginSeed(String, Duration, boolean)}, for the given target. */
    Seeding beginSeed(String reference, String target, Duration budget, boolean undecodable) {
        WorkflowInstanceId instance = graph.start(reference);
        until("the wait of " + reference, () -> waitId(instance) != null);
        return new Seeding(reference, target, instance, waitId(instance), budget, undecodable);
    }

    /** A seed transaction held at its commit. */
    final class Seeding implements AutoCloseable {
        private final SqlConnection barrier;
        private final Promise<OutboxAdmission.Admitted> written = Promise.promise();
        private final Future<OutboxAdmission.Admitted> committed;
        private final String reference;
        private final WorkflowInstanceId instance;
        private final UUID waitId;
        private final Instant deadline;
        private boolean finished;
        private boolean closed;

        private Seeding(
                String reference,
                String target,
                WorkflowInstanceId instance,
                UUID waitId,
                Duration budget,
                boolean undecodable) {
            this.reference = reference;
            this.instance = instance;
            this.waitId = waitId;
            this.deadline = databaseNow().plus(Duration.ofHours(1));
            this.barrier = await(pool.getConnection());
            open.add(this);
            Boolean acquired = await(barrier.preparedQuery("SELECT pg_try_advisory_lock($1) AS acquired")
                            .execute(Tuple.of(SEED_KEY)))
                    .iterator()
                    .next()
                    .getBoolean("acquired");
            if (!Boolean.TRUE.equals(acquired)) {
                throw new AssertionError("Another seed holds the commit barrier");
            }
            OutboxEntry entry = OutboxEntry.builder()
                    .aggregateType("Parcel")
                    .aggregateId(reference)
                    .eventType(
                            DeadlineHandoffGraph.TRACK.equals(target)
                                    ? DeadlineHandoffGraph.TRACK_OPERATION
                                    : DeadlineHandoffGraph.UNTRACKED_OPERATION)
                    .destinationType(DestinationType.SERVICE)
                    .destination(target)
                    .payload(new DeadlineHandoffGraph.Probe(reference))
                    .reply(new OutboxReplyControl(instance.value() + ":" + waitId, false))
                    .expiresAt(deadline)
                    .timeToLive(budget)
                    .build();
            this.committed = inAmbientScope(() -> pool.<OutboxAdmission.Admitted>withTransaction(tx -> {
                try {
                    return seedTransaction(tx, instance, waitId, entry, budget, undecodable);
                } catch (RuntimeException failure) {
                    return Future.failedFuture(failure);
                }
            }));
            until("the seed transaction to wait at its commit", () -> {
                if (committed.failed()) throw new AssertionError("The seed transaction failed", committed.cause());
                return written.future().isComplete() && waitingAtSeedBarrier() > 0;
            });
        }

        private Future<OutboxAdmission.Admitted> seedTransaction(
                SqlConnection tx,
                WorkflowInstanceId instance,
                UUID waitId,
                OutboxEntry entry,
                Duration budget,
                boolean undecodable) {
            return commands.lockInstance(instance, tx)
                    .compose(locked -> outbox.publish(tx, entry))
                    .map(admission -> {
                        if (admission instanceof OutboxAdmission.Admitted admitted) return admitted;
                        throw new IllegalStateException("The visit reached its cutoff before it was admitted");
                    })
                    .compose(write -> undecodable ? corruptPayload(tx, write) : Future.succeededFuture(write))
                    .compose(write -> waits.findById(waitId, tx).compose(found -> {
                        SignalWaitRecord wait = found.orElseThrow();
                        return waits.write(
                                        new SignalWaitRecord(
                                                wait.waitId(),
                                                wait.instanceId(),
                                                wait.stepId(),
                                                wait.forkStepId(),
                                                wait.branchId(),
                                                wait.scopeKey(),
                                                wait.contractName(),
                                                wait.definitionId(),
                                                wait.signalName(),
                                                wait.correlationKey(),
                                                wait.createdAt(),
                                                write.expiresAt()),
                                        tx)
                                .map(ignored -> write);
                    }))
                    .compose(write -> {
                        written.complete(write);
                        return tx.preparedQuery("SELECT 1 AS held FROM (SELECT pg_advisory_xact_lock($1)) AS barrier")
                                .execute(Tuple.of(SEED_KEY))
                                .map(ignored -> write);
                    });
        }

        private Future<OutboxAdmission.Admitted> corruptPayload(SqlConnection tx, OutboxAdmission.Admitted write) {
            JsonObject undecodable = new JsonObject().put("reference", new JsonObject().put("secret", "x"));
            return tx.preparedQuery("UPDATE outbox SET payload = $2 WHERE id = $1")
                    .execute(Tuple.of(write.entryId(), undecodable))
                    .map(ignored -> write);
        }

        WorkflowInstanceId instance() {
            return instance;
        }

        /** Lets the transaction commit and returns the visit it wrote. */
        Visit commit() {
            await(barrier.preparedQuery("SELECT pg_advisory_unlock($1) AS released")
                    .execute(Tuple.of(SEED_KEY)));
            OutboxAdmission.Admitted write = await(committed);
            finished = true;
            return new Visit(reference, instance, waitId, write.entryId(), write.admittedAt(), write.expiresAt());
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (!finished) {
                finished = true;
                try {
                    await(barrier.preparedQuery("SELECT pg_advisory_unlock($1) AS released")
                            .execute(Tuple.of(SEED_KEY)));
                    await(committed);
                } catch (AssertionError ignored) {
                    // The seed failed or never reached its commit; the failure was reported where it happened.
                }
            }
            try {
                await(barrier.close());
            } catch (AssertionError ignored) {
                // The connection is gone with the database or the test.
            }
        }
    }

    private long waitingAtSeedBarrier() {
        return count(
                "SELECT count(*) AS n FROM pg_locks WHERE locktype = 'advisory' AND NOT granted AND objsubid = 1 AND "
                        + THIS_DATABASE + " AND classid = 0 AND objid = $1::bigint",
                SEED_KEY);
    }

    private <T> Future<T> inAmbientScope(Supplier<Future<T>> work) {
        Promise<T> result = Promise.promise();
        ContextInternal duplicate = ((ContextInternal) graph.vertx.getOrCreateContext()).duplicate();
        duplicate.runOnContext(ignored -> {
            ContextHolder.Scope ambient =
                    graph.graph.contextHolder().bind(ScopeContext.class, new ScopeContext(ScopeKey.DEFAULT));
            try {
                work.get()
                        .eventually(() -> {
                            ambient.close();
                            return Future.succeededFuture();
                        })
                        .onComplete(result);
            } catch (RuntimeException failure) {
                ambient.close();
                result.tryFail(failure);
            }
        });
        return result.future();
    }

    // --- Locks the test holds ---

    /**
     * A lock the test takes on a connection of its own. The request can be queued ahead of the relay, behind a
     * transaction that holds the lock, and is then granted when that transaction commits.
     */
    final class Gate implements AutoCloseable {
        private final SqlConnection connection;
        private final Transaction transaction;
        private final int pid;
        private final Future<?> request;
        private boolean released;
        private boolean instanceLock;

        private Gate(Function<SqlConnection, Future<?>> acquire) {
            this.connection = await(pool.getConnection());
            open.add(this);
            this.pid = await(connection.query("SELECT pg_backend_pid() AS pid").execute())
                    .iterator()
                    .next()
                    .getInteger("pid");
            this.transaction = await(connection.begin());
            this.request = acquire.apply(connection);
        }

        /** The backend that holds, or waits for, the lock. */
        int pid() {
            return pid;
        }

        /** Waits until the request is queued behind the lock holder. */
        void awaitQueued() {
            until(
                    "the lock request to queue",
                    () -> count("SELECT count(*) AS n FROM pg_locks WHERE NOT granted" + " AND pid = $1", pid) > 0);
        }

        /** Waits until the lock is held. */
        void awaitGranted() {
            await(request);
        }

        /**
         * Runs one statement in the transaction the gate holds and commits it, which gives the lock up. A statement
         * that needs the row the relay waits for runs ahead of the relay's own.
         */
        void commitWith(String sql, Object... arguments) {
            if (released) throw new IllegalStateException("The gate was released");
            released = true;
            try {
                await(connection.preparedQuery(sql).execute(Tuple.tuple(List.of(arguments))));
                await(transaction.commit());
            } finally {
                await(connection.close());
            }
        }

        /** Gives the lock up. */
        void release() {
            if (released) return;
            released = true;
            try {
                if (request.isComplete() && request.succeeded()) {
                    await(transaction.rollback());
                } else {
                    await(pool.preparedQuery("SELECT pg_terminate_backend($1) AS ended")
                            .execute(Tuple.of(pid)));
                }
            } finally {
                try {
                    await(connection.close());
                } catch (AssertionError ignored) {
                    // The backend was ended; the connection is already gone.
                }
            }
        }

        @Override
        public void close() {
            release();
        }
    }

    /** The lock that keeps the relay from reading any wait. */
    Gate waitTableGate() {
        return new Gate(connection -> connection
                .query("LOCK TABLE workflow_signal_waits IN ACCESS EXCLUSIVE MODE")
                .execute());
    }

    /** The execution lock of an instance, as the engine and the relay's permission check take it. */
    Gate instanceGate(WorkflowInstanceId instance) {
        Gate gate = new Gate(connection -> commands.lockInstance(instance, connection));
        gate.instanceLock = true;
        return gate;
    }

    /** The lock of an outbox row, as the relay's permission check takes it second. */
    Gate rowGate(long entryId) {
        return new Gate(connection -> connection
                .preparedQuery("SELECT id FROM outbox WHERE id = $1 FOR UPDATE")
                .execute(Tuple.of(entryId)));
    }

    // --- What the relay waits for ---

    /** Backends other than the holder that wait to read the workflow waits. */
    long waitingForWaitTable(Gate holder) {
        return count(
                "SELECT count(*) AS n FROM pg_locks WHERE NOT granted AND locktype = 'relation' AND " + THIS_DATABASE
                        + " AND relation = 'workflow_signal_waits'::regclass AND pid <> $1",
                holder.pid());
    }

    /**
     * Backends other than the holder that wait for the very execution lock the holder took. The holder must have been
     * granted its lock, because the key is read from it.
     */
    long waitingForInstanceLock(Gate holder) {
        if (!holder.instanceLock) throw new IllegalArgumentException("The gate is not an instance lock");
        return count(
                "SELECT count(*) AS n FROM pg_locks w WHERE NOT w.granted AND w.locktype = 'advisory'"
                        + " AND w.objsubid = 2 AND w.pid <> $1 AND w." + THIS_DATABASE
                        + " AND (w.classid, w.objid) IN (SELECT h.classid, h.objid FROM pg_locks h"
                        + " WHERE h.pid = $1 AND h.granted AND h.locktype = 'advisory' AND h.objsubid = 2)",
                holder.pid());
    }

    /**
     * Backends that wait for a row lock while the same backend already holds an instance execution lock, which for a
     * transaction-level lock means one transaction took the instance lock first and then asks for the row.
     */
    long waitingForRow(Gate row, boolean holdsInstanceLock) {
        return count(
                "SELECT count(*) AS n FROM pg_stat_activity w WHERE w.datname = current_database()"
                        + " AND $1 = ANY(pg_blocking_pids(w.pid))"
                        + " AND EXISTS (SELECT 1 FROM pg_locks a WHERE a.pid = w.pid AND a.locktype = 'advisory'"
                        + " AND a.objsubid = 2 AND a.granted) = $2",
                row.pid(),
                holdsInstanceLock);
    }

    /** Another transaction can immediately take both locks while the service invocation is still pending. */
    boolean locksFree(Visit visit) {
        return await(pool.withTransaction(
                tx -> commands.tryLockInstance(visit.instance(), tx).compose(locked -> {
                    if (!locked) return Future.succeededFuture(false);
                    return tx.preparedQuery("SELECT id FROM outbox WHERE id = $1 FOR UPDATE NOWAIT")
                            .execute(Tuple.of(visit.entryId()))
                            .map(rows -> rows.size() == 1);
                })));
    }

    // --- Reading rows ---

    Instant databaseNow() {
        return await(pool.query("SELECT clock_timestamp() AS now").execute())
                .iterator()
                .next()
                .getOffsetDateTime("now")
                .toInstant()
                .truncatedTo(ChronoUnit.MICROS);
    }

    /** Waits until the database clock has reached the instant. */
    void untilDatabaseReaches(Instant instant) {
        until("the database clock to reach " + instant, () -> !databaseNow().isBefore(instant));
    }

    Row row(Visit visit) {
        return await(pool.preparedQuery("SELECT * FROM outbox WHERE id = $1").execute(Tuple.of(visit.entryId())))
                .iterator()
                .next();
    }

    /** Whether the row was claimed strictly before its cutoff, read on the database. */
    boolean claimedBeforeExpiry(Visit visit) {
        return Boolean.TRUE.equals(
                await(pool.preparedQuery("SELECT claimed_at IS NOT NULL AND claimed_at < expires_at AS timely"
                                        + " FROM outbox WHERE id = $1")
                                .execute(Tuple.of(visit.entryId())))
                        .iterator()
                        .next()
                        .getBoolean("timely"));
    }

    String state(Visit visit) {
        return row(visit).getString("state");
    }

    /** The relay instance that holds the claim, or {@code null} when none does. */
    String claimedBy(Visit visit) {
        return row(visit).getString("claimed_by");
    }

    /** Whether the row is claimed with a generation other than the given one, which is {@code null} for any. */
    boolean claimedOtherThan(Visit visit, UUID previous) {
        Row current = row(visit);
        UUID generation = current.getUUID("claim_token");
        return "PROCESSING".equals(current.getString("state")) && generation != null && !generation.equals(previous);
    }

    UUID generation(Visit visit) {
        return row(visit).getUUID("claim_token");
    }

    UUID carrier(Visit visit) {
        return row(visit).getUUID("carrier_id");
    }

    int attempt(Visit visit) {
        return row(visit).getInteger("attempt");
    }

    List<OutboxPublishCompletedEvent> events(Visit visit) {
        return graph.graph.observed().forEntry(visit.entryId());
    }

    void awaitEvents(Visit visit, int count) {
        until(
                "the relay to report " + count + " attempt(s) of " + visit.reference(),
                () -> events(visit).size() >= count);
    }

    /** Makes a pending row due now, as an operator who shortens a retry delay would. */
    void makeAvailableNow(Visit visit) {
        await(pool.preparedQuery("UPDATE outbox SET available_at = NOW() WHERE id = $1 AND state = 'PENDING'")
                .execute(Tuple.of(visit.entryId())));
    }

    /**
     * Ends the claim of one processing row exactly as lease recovery does, in the transaction a row gate holds, so that
     * the recovery commits ahead of a settlement that waits for the row.
     */
    void recoverClaimUnder(Gate row, Visit visit) {
        row.commitWith(
                "UPDATE outbox SET state = 'PENDING', claimed_at = NULL, claimed_by = NULL, claim_token = NULL,"
                        + " updated_at = NOW() WHERE id = $1 AND state = 'PROCESSING'",
                visit.entryId());
    }

    /** Retires the expired pending rows of any destination type, as the maintenance sweep does. */
    int sweepExpired() {
        return await(graph.graph.outboxRepository().sweepExpired(100));
    }

    /** Moves the cutoff of the row and of its wait two hours back together, so that both agree it has passed. */
    void expire(Visit visit) {
        await(pool.withTransaction(tx -> tx.preparedQuery(
                        "UPDATE workflow_signal_waits SET reply_expires_at = reply_expires_at - interval '2 hours'"
                                + " WHERE wait_id = $1")
                .execute(Tuple.of(visit.waitId()))
                .compose(ignored -> tx.preparedQuery(
                                "UPDATE outbox SET expires_at = expires_at - interval '2 hours' WHERE id = $1")
                        .execute(Tuple.of(visit.entryId())))
                .<Void>mapEmpty()));
    }

    /** Ends the claims of every processing row, as lease recovery does once the lease has run out. */
    void recoverLeases() {
        await(graph.graph.outboxRepository().reclaimStale(Duration.ZERO));
    }

    private UUID waitId(WorkflowInstanceId instance) {
        var rows = await(pool.preparedQuery("SELECT wait_id FROM workflow_signal_waits WHERE instance_id = $1")
                .execute(Tuple.of(instance.value())));
        return rows.size() == 0 ? null : rows.iterator().next().getUUID("wait_id");
    }

    long openWaits(Visit visit) {
        return count(
                "SELECT count(*) AS n FROM workflow_signal_waits WHERE instance_id = $1",
                visit.instance().value());
    }

    long recordedReplies(Visit visit) {
        return count(
                "SELECT count(*) AS n FROM workflow_commands WHERE workflow_id = $1 AND kind = 'SIGNAL'",
                visit.instance().value());
    }

    String status(Visit visit) {
        return await(pool.preparedQuery("SELECT status FROM workflow_instances WHERE id = $1")
                        .execute(Tuple.of(visit.instance().value())))
                .iterator()
                .next()
                .getString("status");
    }

    String result(Visit visit) {
        Object state = await(pool.preparedQuery("SELECT state_json FROM workflow_instances WHERE id = $1")
                        .execute(Tuple.of(visit.instance().value())))
                .iterator()
                .next()
                .getValue("state_json");
        JsonObject json = state instanceof JsonObject object ? object : new JsonObject(String.valueOf(state));
        return json.getString("result");
    }

    /**
     * Keeps every signal command the instance of the visit records from becoming claimable for a day, so that the
     * engine cannot apply an answer that is recorded while the hold is open and the wait stays open.
     */
    SignalHold holdSignals(Visit visit) {
        return new SignalHold(visit);
    }

    /** The hold of the signal commands of one instance; closing it removes the trigger that keeps them back. */
    final class SignalHold implements AutoCloseable {
        private static final String TRIGGER = "deadline_handoff_hold_signal";

        private SignalHold(Visit visit) {
            try (Connection connection = ParcelFixture.connect(db);
                    Statement statement = connection.createStatement()) {
                statement.execute("""
                        CREATE OR REPLACE FUNCTION deadline_handoff_hold_signal() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            NEW.available_at := clock_timestamp() + interval '1 day';
                            RETURN NEW;
                        END $$
                        """);
                statement.execute("DROP TRIGGER IF EXISTS " + TRIGGER + " ON workflow_commands");
                statement.execute("CREATE TRIGGER " + TRIGGER + " BEFORE INSERT ON workflow_commands FOR EACH ROW"
                        + " WHEN (NEW.kind = 'SIGNAL' AND NEW.workflow_id = '"
                        + visit.instance().value() + "')"
                        + " EXECUTE FUNCTION deadline_handoff_hold_signal()");
            } catch (SQLException failure) {
                throw new AssertionError("The signal hold could not be installed", failure);
            }
            open.add(this);
        }

        @Override
        public void close() {
            try (Connection connection = ParcelFixture.connect(db);
                    Statement statement = connection.createStatement()) {
                statement.execute("DROP TRIGGER IF EXISTS " + TRIGGER + " ON workflow_commands");
                statement.execute("DROP FUNCTION IF EXISTS deadline_handoff_hold_signal()");
            } catch (SQLException failure) {
                throw new AssertionError("The signal hold could not be removed", failure);
            }
        }
    }

    /** Makes the ordinary timeout of the wait due, so that the engine takes it as it would one hour later. */
    void fireOrdinaryTimeout(Visit visit) {
        await(pool.preparedQuery(
                        "UPDATE workflow_timers SET fire_at = now() - interval '1 second'" + " WHERE workflow_id = $1")
                .execute(Tuple.of(visit.instance().value())));
        await(pool.preparedQuery("UPDATE workflow_commands SET fire_at = now() - interval '1 second',"
                        + " available_at = now() - interval '1 second' WHERE workflow_id = $1 AND kind = 'TIMER'")
                .execute(Tuple.of(visit.instance().value())));
    }

    private long count(String sql, Object... arguments) {
        return await(pool.preparedQuery(sql).execute(Tuple.tuple(List.of(arguments))))
                .iterator()
                .next()
                .getLong("n");
    }

    /** Polls a database predicate, never for a fixed time. */
    void until(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT_LIMIT_NANOS;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Timed out waiting for " + description);
    }

    @Override
    public void close() {
        RuntimeException failure = null;
        for (int index = open.size() - 1; index >= 0; index--) {
            try {
                open.get(index).close();
            } catch (Exception e) {
                if (failure == null) failure = new IllegalStateException("A test lock was not released", e);
            }
        }
        try {
            await(pool.close());
        } finally {
            graph.close();
        }
        if (failure != null) throw failure;
    }
}
