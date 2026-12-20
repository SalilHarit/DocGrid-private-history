ALTER TABLE docgrid.processing_job
    DROP CONSTRAINT processing_job_state_check;

ALTER TABLE docgrid.processing_job
    ADD COLUMN IF NOT EXISTS lease_token uuid,
    ADD COLUMN IF NOT EXISTS lease_until timestamptz,
    ADD COLUMN IF NOT EXISTS result_key text;

-- Remove the V6 admission-only attempt constraint.
-- Preserve unrelated integrity constraints.
ALTER TABLE docgrid.processing_job
    DROP CONSTRAINT processing_job_queued_check;

ALTER TABLE docgrid.processing_job
    ADD CONSTRAINT processing_job_state_check
        CHECK (
            state IN (
                'QUEUED',
                'RUNNING',
                'RETRY_WAIT',
                'CANCEL_REQUESTED',
                'SUCCEEDED',
                'FAILED',
                'CANCELLED'
            )
            AND (
                state NOT IN ('SUCCEEDED', 'FAILED')
                OR attempt_count > 0
            )
        ),
    ADD CONSTRAINT processing_job_lease_consistency
        CHECK (
            (
                state IN ('RUNNING', 'CANCEL_REQUESTED')
                AND lease_token IS NOT NULL
                AND lease_until IS NOT NULL
                AND attempt_count > 0
            )
            OR
            (
                state NOT IN ('RUNNING', 'CANCEL_REQUESTED')
                AND lease_token IS NULL
                AND lease_until IS NULL
            )
        ),
    ADD CONSTRAINT processing_job_result_consistency
        CHECK (
            (state = 'SUCCEEDED' AND result_key IS NOT NULL)
            OR
            (state <> 'SUCCEEDED' AND result_key IS NULL)
        );

CREATE TABLE docgrid.job_attempt (
    id uuid PRIMARY KEY,
    job_id uuid NOT NULL
        REFERENCES docgrid.processing_job(id),
    attempt_no integer NOT NULL CHECK (attempt_no > 0),
    worker_id text NOT NULL CHECK (length(worker_id) > 0),
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ended_at timestamptz,
    outcome text NOT NULL DEFAULT 'RUNNING',

    CONSTRAINT job_attempt_number_key
        UNIQUE (job_id, attempt_no),

    CONSTRAINT job_attempt_outcome_check
        CHECK (
            outcome IN (
                'RUNNING',
                'SUCCEEDED',
                'FAILED',
                'RETRY',
                'EXPIRED',
                'CANCELLED'
            )
        ),

    CONSTRAINT job_attempt_completion_check
        CHECK (
            (outcome = 'RUNNING' AND ended_at IS NULL)
            OR
            (outcome <> 'RUNNING' AND ended_at IS NOT NULL)
        ),

    CONSTRAINT job_attempt_timestamp_check
        CHECK (
            ended_at IS NULL OR ended_at >= started_at
        )
);

CREATE UNIQUE INDEX job_attempt_active_idx
    ON docgrid.job_attempt(job_id)
    WHERE outcome = 'RUNNING';

CREATE INDEX processing_job_expired_lease_idx
    ON docgrid.processing_job(lease_until, id)
    WHERE state IN ('RUNNING', 'CANCEL_REQUESTED');

GRANT UPDATE (
    state,
    attempt_count,
    next_run_at,
    lease_token,
    lease_until,
    progress_done,
    progress_total,
    result_key,
    error_code,
    updated_at
) ON docgrid.processing_job TO docgrid_app;

GRANT SELECT, INSERT
    ON docgrid.job_attempt TO docgrid_app;

GRANT UPDATE (ended_at, outcome)
    ON docgrid.job_attempt TO docgrid_app;