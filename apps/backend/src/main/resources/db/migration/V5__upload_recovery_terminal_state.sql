ALTER TABLE docgrid.upload_attempt
    DROP CONSTRAINT upload_attempt_state_check;

ALTER TABLE docgrid.upload_attempt
    ADD CONSTRAINT upload_attempt_state_check
    CHECK (state IN (
        'STAGING',
        'READY',
        'PUBLISHED',
        'ABANDONED',
        'RECLAIM_PENDING',
        'RECLAIMED',
        'RECOVERY_FAILED'
    ));

ALTER TABLE docgrid.upload_attempt
    ADD COLUMN recovery_failure_reason text;

ALTER TABLE docgrid.upload_attempt
    ADD CONSTRAINT upload_attempt_failure_reason_check
    CHECK (
        (state = 'RECOVERY_FAILED'
            AND recovery_failure_reason IS NOT NULL
            AND length(trim(recovery_failure_reason)) > 0)
        OR
        (state <> 'RECOVERY_FAILED'
            AND recovery_failure_reason IS NULL)
    );

GRANT UPDATE (recovery_failure_reason)
    ON docgrid.upload_attempt TO docgrid_app;