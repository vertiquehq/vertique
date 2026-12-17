-- SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
-- SPDX-License-Identifier: EUPL-1.2

-- Prepares the job schema for execution and schedule administration, and drops the attempt limit of a cron schedule:
--   * job_executions.retry_of_execution_id and retry_execution_id link an execution to the execution it replays and to
--     the one recorded replay of it. Both are nullable, existing rows read NULL, and neither is a foreign key: either
--     end of a link may be purged first.
--   * job_schedules.revision and resumed_at hold the control state of a managed cron job beside its enabled flag. Both
--     are nullable and existing rows read NULL: a NULL revision marks an unmanaged schedule, and a NULL resume time a
--     schedule that was never resumed. A revision is never negative.
--   * job_cron_owners holds the cluster-wide owner of a single-instance cron job, at most one row per job: the owning
--     execution id, the worker, and the end of its reservation, which is NULL once the run has started. It has no
--     foreign key: purging an execution must not release its job.
--   * Three indexes serve keyset reads, in either direction: executions of one scope by creation, executions of all
--     scopes by creation, and the newest logs of one execution.
--   * job_server_heartbeats.heartbeat_timeout_ms holds the heartbeat timeout of the node that writes the row, in
--     milliseconds. It is nullable and existing rows read NULL: a reader judges a NULL row by its own timeout.
--   * job_schedules.max_attempts is dropped. Cron never retries, so the limit was always 1 and nothing reads it: an
--     execution records its own limit in job_executions.max_attempts, which this migration does not touch.
--
-- Run the script in one transaction (Flyway does). The locks must last until commit, and SET LOCAL has no effect
-- otherwise. Adding the columns and dropping the column rewrite no row; the revision check reads the schedule rows once.
--
-- Every table lock is taken before the first DDL statement, with NOWAIT, and held until the script commits:
--   * job_executions is locked against every read and write.
--   * job_schedules is locked against every read and write.
--   * job_server_heartbeats is locked against every read and write. An admission or a node recovery holds a
--     heartbeat row and then needs job_executions.
--   * job_logs is locked against every write. If idx_job_logs_execution_id was left invalid it is locked against reads
--     too, because dropping that index needs the stronger lock.
-- NOWAIT is what keeps the migration out of deadlocks. No order of waiting locks is safe here: a log insert holds
-- job_logs and then needs job_executions for its foreign key check, a purge holds job_executions and then needs
-- job_logs for its cascade, and a managed admission holds job_schedules and then needs job_executions.
--
-- Operational consequences:
--   * If another session holds a conflicting lock on any of the four tables at that moment, the migration fails at
--     once with SQLSTATE 55P03, is rolled back as a whole and applies nothing. A migration run at startup aborts the
--     startup. Run it again when the other work has finished.
--   * A conflicting lock is held by any open transaction that wrote to one of the tables or read job_executions,
--     job_schedules or job_server_heartbeats, however short or idle, by a concurrent index build, and by autovacuum or
--     ANALYZE. A NOWAIT request does not make autovacuum yield. On a busy installation quiesce job processing for the
--     migration, or expect to retry.
--   * The migration never queues for a table lock, so a refused attempt does not hold up job traffic behind it.
--   * Once the locks are granted, and without prebuilt indexes, enqueue, claim, completion, logging, schedule access,
--     cron admission and node heartbeats stop for the duration of the builds, so a node can look expired when the
--     migration commits. lock_timeout is only a backstop for incidental locks and does not bound a build.
--
-- On a large installation build the indexes ahead of the upgrade, outside this transaction, one statement at a time.
-- They use only columns that already exist, and the migration then builds nothing:
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_executions_scope_created
--       ON job_executions (scope_key, created_at DESC, id DESC);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_executions_created
--       ON job_executions (created_at DESC, id DESC);
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_job_logs_execution_id
--       ON job_logs (execution_id, id DESC);
-- An index of one of these names that a cancelled concurrent build left invalid would make IF NOT EXISTS build nothing
-- and the planner never use it, so the script drops an invalid one first. Every statement is conditional, so the script
-- can be rerun after a failure.
--
-- Drain all schedulers and confirm existing work has finished or the owning processes have exited before
-- upgrade or rollback. Older schedulers ignore ownership and still reference the dropped column.
SET LOCAL lock_timeout = '30s';

-- In a block, because LOCK TABLE as a statement of its own is refused outside a transaction block.
DO $$
DECLARE
    index_name TEXT;
BEGIN
    LOCK TABLE job_executions, job_schedules, job_server_heartbeats IN ACCESS EXCLUSIVE MODE NOWAIT;
    LOCK TABLE job_logs IN SHARE MODE NOWAIT;
    -- Checked under the SHARE lock, which excludes a concurrent build that would still be completing the index.
    IF EXISTS (SELECT 1 FROM pg_index WHERE indexrelid = to_regclass('idx_job_logs_execution_id') AND NOT indisvalid) THEN
        LOCK TABLE job_logs IN ACCESS EXCLUSIVE MODE NOWAIT;
    END IF;

    FOREACH index_name IN ARRAY ARRAY[
        'idx_job_executions_scope_created', 'idx_job_executions_created', 'idx_job_logs_execution_id']
    LOOP
        IF EXISTS (SELECT 1 FROM pg_index WHERE indexrelid = to_regclass(index_name) AND NOT indisvalid) THEN
            EXECUTE format('DROP INDEX %I', index_name);
        END IF;
    END LOOP;
END
$$;

ALTER TABLE job_executions
    ADD COLUMN IF NOT EXISTS retry_of_execution_id UUID,
    ADD COLUMN IF NOT EXISTS retry_execution_id UUID;

ALTER TABLE job_schedules DROP COLUMN IF EXISTS max_attempts;

ALTER TABLE job_schedules
    ADD COLUMN IF NOT EXISTS revision BIGINT
        CONSTRAINT job_schedules_revision_check CHECK (revision >= 0),
    ADD COLUMN IF NOT EXISTS resumed_at TIMESTAMPTZ;

ALTER TABLE job_server_heartbeats
    ADD COLUMN IF NOT EXISTS heartbeat_timeout_ms BIGINT
        CONSTRAINT job_server_heartbeats_timeout_check CHECK (heartbeat_timeout_ms > 0);

CREATE TABLE IF NOT EXISTS job_cron_owners (
    job_id         VARCHAR(255) PRIMARY KEY,
    execution_id   UUID         NOT NULL,
    node_id        VARCHAR(255) NOT NULL,
    reserved_until TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_job_executions_scope_created
    ON job_executions (scope_key, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_job_executions_created
    ON job_executions (created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_job_logs_execution_id
    ON job_logs (execution_id, id DESC);
