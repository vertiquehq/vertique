-- SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
-- SPDX-License-Identifier: EUPL-1.2

-- Existing executions have no recorded attribution. Leave them unknown.
SET LOCAL lock_timeout = '30s';

ALTER TABLE job_executions
    ADD COLUMN IF NOT EXISTS initiated_by JSONB,
    ADD COLUMN IF NOT EXISTS retried_by JSONB,
    ADD COLUMN IF NOT EXISTS cancelled_by JSONB;
