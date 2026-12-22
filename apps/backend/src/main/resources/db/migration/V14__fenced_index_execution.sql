-- Evolve durable admission into bounded state machine. Existing admissions remain QUEUED.
ALTER TABLE docgrid_index.index_admission
    ADD COLUMN state text NOT NULL DEFAULT 'QUEUED',
    ADD COLUMN attempt_count integer NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ADD COLUMN lease_token uuid,
    ADD COLUMN lease_until timestamptz,
    ADD COLUMN last_error text,
    ADD CONSTRAINT index_admission_state CHECK (state IN ('QUEUED','RUNNING','INDEXED','NO_TEXT','FAILED')),
    ADD CONSTRAINT index_admission_attempts CHECK (attempt_count BETWEEN 0 AND 3),
    ADD CONSTRAINT index_admission_lease CHECK (
        (state='RUNNING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
        OR (state<>'RUNNING' AND lease_token IS NULL AND lease_until IS NULL)),
    ADD CONSTRAINT index_admission_error CHECK (last_error IS NULL OR last_error IN
        ('UNAVAILABLE','INVALID_RESULT','ACCESS_DENIED','LEASE_EXPIRED'));
CREATE INDEX index_admission_ready_idx ON docgrid_index.index_admission(next_attempt_at,queued_at,job_id)
    WHERE state='QUEUED';
CREATE INDEX index_admission_running_idx ON docgrid_index.index_admission(lease_until,job_id)
    WHERE state='RUNNING';
GRANT UPDATE (state,attempt_count,next_attempt_at,lease_token,lease_until,last_error)
    ON docgrid_index.index_admission TO docgrid_indexer;

CREATE TABLE docgrid_index.indexed_result (
    job_id uuid PRIMARY KEY REFERENCES docgrid_index.index_admission(job_id),
    owner_id uuid NOT NULL,
    outcome text NOT NULL CHECK (outcome IN ('EXTRACTED','OCR_REQUIRED')),
    content_text text NOT NULL CHECK (octet_length(content_text)<=1048576),
    indexed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT indexed_result_content CHECK
      ((outcome='EXTRACTED' AND octet_length(content_text)>0)
       OR (outcome='OCR_REQUIRED' AND content_text=''))
);
GRANT SELECT ON docgrid_index.indexed_result TO docgrid_indexer;
GRANT INSERT (job_id,owner_id,outcome,content_text) ON docgrid_index.indexed_result TO docgrid_indexer;
-- No API or relay grants, no indexed content mutation rights, no text in events.
