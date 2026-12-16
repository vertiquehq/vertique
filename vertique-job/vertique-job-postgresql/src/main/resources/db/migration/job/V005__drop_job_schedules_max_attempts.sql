-- SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
-- SPDX-License-Identifier: EUPL-1.2

-- Prepares the job schema for execution and schedule administration, and drops the attempt limit of a cron schedule:
--   * job_executions.retry_of_execution_id and retry_execution_id link an execution to the execution it replays and to
--     the one recorded replay of it. Both are nullable, existing rows read NULL, and neither is a foreign key: either
--     end of a link may be purged first.
--   * job_cron_controls holds the pause state, the revision and the latest manual admission receipt of a cron job. It
--     references neither job_schedules nor job_executions, so it outlives both kinds of row. A receipt is complete or
--     absent, it moved the revision by exactly one, and it is never ahead of the revision. Later pause and resume
--     changes raise the revision and keep the receipt.
--   * Three indexes serve keyset reads, in either direction: executions of one scope by creation, executions of all
--     scopes by creation, and the newest logs of one execution.
--   * job_schedules.max_attempts is dropped. Cron never retries, so the limit was always 1 and nothing reads it: an
--     execution records its own limit in job_executions.max_attempts, which this migration does not touch.
--
-- Run the script in one transaction (Flyway does), or SET LOCAL has no effect. Adding the columns and dropping the
-- column are catalog-only and rewrite no row. All locks are taken before the first index build and held until the
-- script commits:
--   * job_executions is locked against every read and write.
--   * job_logs is locked against every write. A log insert holds job_logs while its foreign key check waits for
--     job_executions, so taking this lock only at the index build would deadlock with it.
--   * job_schedules is locked against every read and write.
-- Without prebuilt indexes, enqueue, claim, completion, logging and schedule access therefore stop for the duration of
-- the builds. Each lock is first waited for behind any open transaction that touched the table. Bound that wait: while
-- a statement waits, new statements on the table queue behind it for up to the timeout, then the migration fails,
-- before it has built anything, and can be rerun. The timeout does not bound a build.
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
-- During a rolling upgrade a node still running the earlier version reads and writes the dropped column at startup:
-- it persists its schedules, and its misfire recovery looks up the schedule of each single-instance job. After this
-- migration both fail on that node; each failure is logged and ignored, so the node skips its misfire catch-up until
-- it is upgraded, and the rows the upgraded nodes wrote stay current.
SET LOCAL lock_timeout = '30s';

ALTER TABLE job_executions
    ADD COLUMN IF NOT EXISTS retry_of_execution_id UUID,
    ADD COLUMN IF NOT EXISTS retry_execution_id UUID;

ALTER TABLE job_schedules DROP COLUMN IF EXISTS max_attempts;

DO $$
DECLARE
    index_name TEXT;
BEGIN
    -- In this block, because LOCK TABLE as a statement of its own is refused outside a transaction block.
    LOCK TABLE job_logs IN SHARE MODE;
    FOREACH index_name IN ARRAY ARRAY[
        'idx_job_executions_scope_created', 'idx_job_executions_created', 'idx_job_logs_execution_id']
    LOOP
        IF EXISTS (SELECT 1 FROM pg_index WHERE indexrelid = to_regclass(index_name) AND NOT indisvalid) THEN
            EXECUTE format('DROP INDEX %I', index_name);
        END IF;
    END LOOP;
END
$$;

CREATE INDEX IF NOT EXISTS idx_job_executions_scope_created
    ON job_executions (scope_key, created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_job_executions_created
    ON job_executions (created_at DESC, id DESC);

CREATE INDEX IF NOT EXISTS idx_job_logs_execution_id
    ON job_logs (execution_id, id DESC);

-- The receipt comparison is in NUMERIC so that the largest revision cannot overflow it.
CREATE TABLE IF NOT EXISTS job_cron_controls (
    job_id            VARCHAR(255) PRIMARY KEY,
    paused            BOOLEAN NOT NULL DEFAULT FALSE,
    revision          BIGINT NOT NULL DEFAULT 0
                      CONSTRAINT job_cron_controls_revision_check CHECK (revision >= 0),
    resumed_at        TIMESTAMPTZ,
    request_id        UUID,
    expected_revision BIGINT,
    admitted_revision BIGINT,
    execution_id      UUID,
    CONSTRAINT job_cron_controls_receipt_complete_check
        CHECK (num_nulls(request_id, expected_revision, admitted_revision, execution_id) IN (0, 4)),
    CONSTRAINT job_cron_controls_receipt_revision_check
        CHECK (expected_revision >= 0
            AND admitted_revision::NUMERIC = expected_revision::NUMERIC + 1
            AND admitted_revision <= revision)
);
