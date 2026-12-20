ALTER TABLE docgrid.upload_attempt
    ADD COLUMN next_recovery_at timestamptz;

CREATE INDEX upload_attempt_retry_eligibility_idx
    ON docgrid.upload_attempt (next_recovery_at)
    WHERE state IN (
        'STAGING',
        'READY',
        'ABANDONED',
        'RECLAIM_PENDING'
    );

GRANT UPDATE (next_recovery_at)
    ON docgrid.upload_attempt TO docgrid_app;