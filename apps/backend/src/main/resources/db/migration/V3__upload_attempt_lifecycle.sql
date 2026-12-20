CREATE TABLE docgrid.upload_attempt (
    id uuid PRIMARY KEY,
    object_id uuid NOT NULL UNIQUE,
    storage_key text NOT NULL UNIQUE,

    state text NOT NULL DEFAULT 'STAGING',
    claim_token bigint NOT NULL DEFAULT 1,
    lease_expires_at timestamptz,
    cleanup_attempts integer NOT NULL DEFAULT 0,

    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_at timestamptz,

    CONSTRAINT upload_attempt_state_check
        CHECK (state IN (
            'STAGING',
            'READY',
            'PUBLISHED',
            'ABANDONED',
            'RECLAIM_PENDING',
            'RECLAIMED'
        )),

    CONSTRAINT upload_attempt_claim_token_check
        CHECK (claim_token > 0),

    CONSTRAINT upload_attempt_cleanup_attempts_check
        CHECK (cleanup_attempts >= 0),

    CONSTRAINT upload_attempt_published_at_check
        CHECK (
            (state = 'PUBLISHED' AND published_at IS NOT NULL)
            OR
            (state <> 'PUBLISHED' AND published_at IS NULL)
        ),

    CONSTRAINT upload_attempt_timestamp_check
        CHECK (updated_at >= created_at)
);

CREATE INDEX upload_attempt_recovery_idx
    ON docgrid.upload_attempt (state, lease_expires_at, created_at)
    WHERE state IN (
        'STAGING',
        'READY',
        'ABANDONED',
        'RECLAIM_PENDING'
    );

GRANT SELECT, INSERT ON docgrid.upload_attempt TO docgrid_app;

GRANT UPDATE (
    state,
    claim_token,
    lease_expires_at,
    cleanup_attempts,
    updated_at,
    published_at
) ON docgrid.upload_attempt TO docgrid_app;
