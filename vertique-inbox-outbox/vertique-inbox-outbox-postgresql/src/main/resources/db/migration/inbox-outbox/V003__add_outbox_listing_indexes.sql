-- SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
-- SPDX-License-Identifier: EUPL-1.2

-- Adds the partial indexes that serve the outbox entry listing for the two states an operator works with, and the
-- purge of discarded entries. Also adds the nullable identifier that inbox processing can record for a message, and the
-- timing columns, integrity constraints and expiry index of outbox entries that expire, and the trigger that keeps a
-- claim without a fresh token from taking such an entry.
--
-- The listing orders by updated_at or created_at, then id. Entries enter DEAD_LETTER and DISCARDED rarely, so
-- indexing only those two states costs the relay's insert, claim and publish path nothing. PENDING and PROCESSING
-- entries are written on every message and are listed from the indexes they already have, with a sort of the
-- (normally small) set; PUBLISHED entries are the large set, are removed by the maintenance job after a short
-- retention and are not indexed for the listing at all. The state predicate of each index is the one the listing
-- writes as a literal, so the planner can use the index for either state or both.
--
-- Lock hazard. CREATE INDEX inside the migration transaction scans the whole table under a lock that blocks
-- inserts for the duration of the scan. SET LOCAL lock_timeout bounds only the wait for that lock: while the
-- statement waits, new statements on the table queue behind it for up to the timeout, then the migration fails
-- and can be rerun. It does not bound the time the index build holds its lock once it has it. A very large
-- installation can create the indexes concurrently before it applies this script, under the same names
-- (CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_outbox_listing_updated ...); the statements below then find them
-- and do nothing.
-- The ALTER TABLE statements on outbox take a lock that blocks every read and write of outbox, and the transaction
-- keeps it through the index builds and the constraint validation scan below; lock_timeout bounds only the wait.
-- Run the script in one transaction (Flyway does), or SET LOCAL has no effect.
-- Every statement is IF NOT EXISTS or guarded by a catalog check, so the script can be rerun after a failure.
SET LOCAL lock_timeout = '30s';

CREATE INDEX IF NOT EXISTS idx_outbox_listing_updated
    ON outbox (updated_at DESC, id DESC)
    WHERE state IN ('DEAD_LETTER', 'DISCARDED');

CREATE INDEX IF NOT EXISTS idx_outbox_listing_created
    ON outbox (created_at DESC, id DESC)
    WHERE state IN ('DEAD_LETTER', 'DISCARDED');

-- Serves the purge of discarded entries, which orders by nothing but filters on state and age.
CREATE INDEX IF NOT EXISTS idx_outbox_discarded
    ON outbox (updated_at ASC)
    WHERE state = 'DISCARDED';

-- Timing columns. Every column is nullable and has no default, so adding them is a catalog-only change: no row is
-- rewritten and none is scanned. An ordinary row leaves all five NULL.
--   admitted_at   database time at which the guarded write admitted an entry of the reserved destination type
--   deadline_at   the cutoff an entry of the reserved destination type was admitted against
--   expires_at    the time after which the entry is no longer delivered; any destination type may carry it
--   claim_token   token of the claim that last took the entry, stamped by a relay that knows the token
--   skip_reason   fixed reason an entry settled or was quarantined without a delivery
ALTER TABLE outbox ADD COLUMN IF NOT EXISTS admitted_at TIMESTAMPTZ;
ALTER TABLE outbox ADD COLUMN IF NOT EXISTS deadline_at TIMESTAMPTZ;
ALTER TABLE outbox ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ;
ALTER TABLE outbox ADD COLUMN IF NOT EXISTS claim_token UUID;
ALTER TABLE outbox ADD COLUMN IF NOT EXISTS skip_reason VARCHAR(24);

-- Serves the expiry sweep: pending entries that carry an expiry, in the order they expire, whatever their
-- availability. Only such rows are indexed, so the insert, claim and publish path of ordinary rows pays nothing for it.
CREATE INDEX IF NOT EXISTS idx_outbox_expiring_pending
    ON outbox (expires_at ASC, id ASC)
    WHERE state = 'PENDING' AND expires_at IS NOT NULL;

-- Integrity of the reserved type, enforced by the table so that no writer can store a row of the wrong shape. The
-- constraints check shape and timing consistency only; they cannot tell whether the guarded write admitted the row:
--   * a WF_DEADLINE_V1 row has finite admitted_at < expires_at <= deadline_at, all three set, and a reply control whose
--     handle is a non-blank string and whose completion is immediate (absent or false);
--   * every other row has no admitted_at and no deadline_at, a finite expires_at or none, and a skip_reason that is
--     NULL, CLOSED or EXPIRED; its claim_token is not constrained.
-- Each expression is tested IS TRUE, so a NULL result from a missing or mistyped JSON path refuses the row instead of
-- passing the constraint. A plain INSERT of the reserved type that carries no timing is therefore refused.
-- ADD CONSTRAINT validates the existing rows under a lock that blocks every read and write of outbox until the
-- transaction ends, and the script fails if a row of the reserved type already exists. The guards resolve the table
-- the way the ALTER does, through the search path, so a rerun finds exactly the constraint it added. A very large
-- installation can add either constraint with NOT VALID and validate it afterwards before it applies this script, under
-- the same names; the checks below then find them and do nothing.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conrelid = 'outbox'::regclass AND conname = 'outbox_deadline_timing_ck') THEN
        ALTER TABLE outbox ADD CONSTRAINT outbox_deadline_timing_ck CHECK ((
            CASE WHEN destination_type = 'WF_DEADLINE_V1' THEN
                admitted_at IS NOT NULL AND expires_at IS NOT NULL AND deadline_at IS NOT NULL
                AND isfinite(admitted_at) AND isfinite(expires_at) AND isfinite(deadline_at)
                AND admitted_at < expires_at AND expires_at <= deadline_at
                AND jsonb_typeof(metadata #> '{delivery,reply,handle}') = 'string'
                AND (metadata #>> '{delivery,reply,handle}') ~ '\S'
                AND COALESCE(metadata #> '{delivery,reply,completesLater}', 'false'::jsonb) = 'false'::jsonb
            ELSE
                admitted_at IS NULL AND deadline_at IS NULL
                AND (expires_at IS NULL OR isfinite(expires_at))
                AND (skip_reason IS NULL OR skip_reason IN ('CLOSED', 'EXPIRED'))
            END) IS TRUE);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conrelid = 'outbox'::regclass AND conname = 'outbox_skip_reason_ck') THEN
        ALTER TABLE outbox ADD CONSTRAINT outbox_skip_reason_ck CHECK (
            skip_reason IS NULL OR skip_reason IN ('CLOSED', 'EXPIRED', 'INVALID_CONTROL'));
    END IF;
END
$$;

-- Claim fence. A relay that does not know the claim token takes a pending entry with an update of state alone, which
-- leaves claim_token as it was. The trigger skips that update for an entry that carries an expiry: the entry stays
-- pending, so it is never delivered past its expiry by a relay that cannot check it. An update that stamps a token
-- different from the one the entry held, as the relay that knows the token does, passes. The WHEN clause holds the whole
-- predicate, so an entry without an expiry and every other update never enter the function, which only returns NULL to
-- skip the update. The function and the trigger resolve through the search path, as the notify trigger of the first
-- script does, so a mapped schema gets its own copies; CREATE OR REPLACE and the catalog check let the script rerun.
CREATE OR REPLACE FUNCTION skip_unfenced_expiring_claim() RETURNS trigger AS $$
BEGIN
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_trigger
                    WHERE tgrelid = 'outbox'::regclass AND tgname = 'outbox_expiring_claim_fence') THEN
        CREATE TRIGGER outbox_expiring_claim_fence
            BEFORE UPDATE OF state ON outbox
            FOR EACH ROW
            WHEN (OLD.state = 'PENDING' AND NEW.state = 'PROCESSING' AND NEW.expires_at IS NOT NULL
                  AND (NEW.claim_token IS NULL OR NEW.claim_token IS NOT DISTINCT FROM OLD.claim_token))
            EXECUTE FUNCTION skip_unfenced_expiring_claim();
    END IF;
END
$$;

-- The identifier recorded for a processed message. NULL for rows written before this script and for messages processed
-- without one. A nullable column without a default is a catalog-only change: no row is rewritten and no index is built.
-- The statement needs a lock that blocks every read and write of inbox until the transaction ends, so it comes last:
-- the lock is not held while the indexes above are built.
ALTER TABLE inbox ADD COLUMN IF NOT EXISTS result_id VARCHAR(255);
