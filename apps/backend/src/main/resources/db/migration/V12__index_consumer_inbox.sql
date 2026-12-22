-- Bootstrap creates the schema as the migration owner before V12.
-- Consumer-owned logical schema; no cross-schema foreign keys.
REVOKE ALL ON SCHEMA docgrid_index FROM PUBLIC;

CREATE TABLE docgrid_index.inbox_event (
    consumer_name text NOT NULL CHECK (consumer_name = 'result-index-v1'),
    event_id uuid NOT NULL,
    envelope_sha256 bytea NOT NULL CHECK (octet_length(envelope_sha256)=32),
    processed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (consumer_name,event_id)
);

CREATE TABLE docgrid_index.completed_job (
    job_id uuid PRIMARY KEY,
    event_id uuid NOT NULL UNIQUE,
    document_id uuid NOT NULL,
    version_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    processor_version text NOT NULL CHECK (length(processor_version) BETWEEN 1 AND 128),
    result_sha256 bytea NOT NULL CHECK (octet_length(result_sha256)=32),
    result_size_bytes bigint NOT NULL CHECK (result_size_bytes BETWEEN 1 AND 8388608),
    occurred_at timestamptz NOT NULL
);
CREATE INDEX completed_job_workspace_idx ON docgrid_index.completed_job(workspace_id,document_id);
GRANT USAGE ON SCHEMA docgrid_index TO docgrid_indexer;
GRANT SELECT ON docgrid_index.inbox_event,docgrid_index.completed_job TO docgrid_indexer;
GRANT INSERT (consumer_name,event_id,envelope_sha256) ON docgrid_index.inbox_event TO docgrid_indexer;
GRANT INSERT ON docgrid_index.completed_job TO docgrid_indexer;
-- No grants to docgrid_app or docgrid_relay; no UPDATE/DELETE for indexer.
