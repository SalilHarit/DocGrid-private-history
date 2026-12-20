-- Composite references enforce consistent version ownership.

ALTER TABLE docgrid.document
    ADD CONSTRAINT document_identity_scope_key
    UNIQUE (id, workspace_id, owner_id);

ALTER TABLE docgrid.document_version
    ADD CONSTRAINT document_version_identity_document_key
    UNIQUE (id, document_id);

CREATE TABLE docgrid.processing_job (
    id uuid PRIMARY KEY,

    document_id uuid NOT NULL,
    version_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    owner_id uuid NOT NULL,

    type text NOT NULL,
    processor_version text NOT NULL,

    state text NOT NULL DEFAULT 'QUEUED',
    attempt_count integer NOT NULL DEFAULT 0,
    max_attempts integer NOT NULL DEFAULT 3,

    progress_done bigint NOT NULL DEFAULT 0,
    progress_total bigint,

    error_code text,

    next_run_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT processing_job_type_check
        CHECK (type = 'EXTRACT_TEXT'),

    CONSTRAINT processing_job_processor_version_check
        CHECK (length(trim(processor_version)) BETWEEN 1 AND 128),

    CONSTRAINT processing_job_state_check
        CHECK (state = 'QUEUED'),

    CONSTRAINT processing_job_attempt_check
        CHECK (
            attempt_count >= 0
            AND max_attempts > 0
            AND attempt_count <= max_attempts
        ),

    CONSTRAINT processing_job_progress_check
        CHECK (
            progress_done >= 0
            AND (
                progress_total IS NULL
                OR progress_total >= progress_done
            )
        ),

    CONSTRAINT processing_job_queued_check
        CHECK (
            attempt_count = 0
            AND progress_done = 0
            AND error_code IS NULL
        ),

    CONSTRAINT processing_job_timestamp_check
        CHECK (updated_at >= created_at),

    CONSTRAINT processing_job_version_fk
        FOREIGN KEY (version_id, document_id)
        REFERENCES docgrid.document_version (id, document_id),

    CONSTRAINT processing_job_document_scope_fk
        FOREIGN KEY (document_id, workspace_id, owner_id)
        REFERENCES docgrid.document (id, workspace_id, owner_id),

    CONSTRAINT processing_job_identity_scope_key
        UNIQUE (id, workspace_id, owner_id)
);

CREATE INDEX processing_job_dispatch_idx
    ON docgrid.processing_job (state, next_run_at, id);

CREATE TABLE docgrid.idempotency_record (
    workspace_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    operation text NOT NULL,
    key text NOT NULL,
    request_hash bytea NOT NULL,
    job_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT idempotency_record_pkey
        PRIMARY KEY (workspace_id, actor_id, operation, key),

    CONSTRAINT idempotency_record_operation_check
        CHECK (operation = 'SUBMIT_JOB'),

    CONSTRAINT idempotency_record_key_check
        CHECK (
            octet_length(key) BETWEEN 1 AND 128
            AND length(trim(key)) > 0
        ),

    CONSTRAINT idempotency_record_hash_check
        CHECK (octet_length(request_hash) = 32),

    CONSTRAINT idempotency_record_job_scope_fk
        FOREIGN KEY (job_id, workspace_id, actor_id)
        REFERENCES docgrid.processing_job
            (id, workspace_id, owner_id)
);

GRANT SELECT, INSERT
    ON docgrid.processing_job, docgrid.idempotency_record
    TO docgrid_app;
