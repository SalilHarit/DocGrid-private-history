-- V18 requires the bootstrap-owned pgvector 1.0.0 extension from A2a.
-- One immutable semantic window per model, source job and chunk position.
CREATE TABLE docgrid_index.embedding_work (
    job_id uuid NOT NULL REFERENCES docgrid_index.indexed_result(job_id),
    model_sha256 text NOT NULL CHECK (model_sha256 ~ '^[0-9a-f]{64}$'),
    chunk_no integer NOT NULL CHECK (chunk_no BETWEEN 0 AND 3640),
    state text NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED','RUNNING','EMBEDDED','FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    queued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_token uuid,
    lease_until timestamptz,
    last_error text CHECK (last_error IN ('UNAVAILABLE','INVALID_INPUT','LEASE_EXPIRED')),
    embedding docgrid_vector.vector(768),
    PRIMARY KEY(job_id,model_sha256,chunk_no),
    CHECK ((state='RUNNING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
        OR (state<>'RUNNING' AND lease_token IS NULL AND lease_until IS NULL)),
    CHECK ((state='EMBEDDED') = (embedding IS NOT NULL)),
    CHECK (embedding IS NULL OR docgrid_vector.vector_norm(embedding) BETWEEN 0.999 AND 1.001)
);
CREATE INDEX embedding_work_queued_idx ON docgrid_index.embedding_work(model_sha256,next_attempt_at,queued_at,job_id,chunk_no)
    WHERE state='QUEUED';
CREATE INDEX embedding_work_running_idx ON docgrid_index.embedding_work(model_sha256,lease_until,job_id,chunk_no)
    WHERE state='RUNNING';
GRANT SELECT ON docgrid_index.embedding_work TO docgrid_indexer;
GRANT UPDATE (state,attempts,next_attempt_at,lease_token,lease_until,last_error,embedding)
    ON docgrid_index.embedding_work TO docgrid_indexer;

-- Windows are 320 Unicode characters, stride 288 (32 overlap).
-- UTF-8 at most 1280 bytes; the document prefix fits A1's 1536 byte cap.
-- Positions refer to the existing immutable result; do not duplicate text.
CREATE FUNCTION docgrid_index.semantic_windows(body text)
RETURNS TABLE(chunk_no integer)
LANGUAGE sql IMMUTABLE STRICT
SET search_path=pg_catalog
AS $$
    SELECT n FROM generate_series(0,(char_length(body)-1)/288) AS n
    WHERE substring(body FROM n*288+1 FOR 320) ~ '[^[:space:]]';
$$;
REVOKE ALL ON FUNCTION docgrid_index.semantic_windows(text) FROM PUBLIC;

CREATE FUNCTION docgrid_index.admit_embedding_work() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog
AS $$
BEGIN
    IF NEW.outcome='EXTRACTED' THEN
        INSERT INTO docgrid_index.embedding_work(job_id,model_sha256,chunk_no)
        SELECT NEW.job_id,'0a109f422b47e3a30ba2b10eca18548e944e8a23073ee3f3e947efcf3c45e59f',w.chunk_no
        FROM docgrid_index.semantic_windows(NEW.content_text) w;
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION docgrid_index.admit_embedding_work() FROM PUBLIC;
CREATE TRIGGER indexed_result_admit_embedding_work
AFTER INSERT ON docgrid_index.indexed_result
FOR EACH ROW EXECUTE FUNCTION docgrid_index.admit_embedding_work();

-- Trigger lock serializes historical backfill and concurrent projection insertion.
INSERT INTO docgrid_index.embedding_work(job_id,model_sha256,chunk_no)
SELECT r.job_id,'0a109f422b47e3a30ba2b10eca18548e944e8a23073ee3f3e947efcf3c45e59f',w.chunk_no
FROM docgrid_index.indexed_result r
CROSS JOIN LATERAL docgrid_index.semantic_windows(r.content_text) w
WHERE r.outcome='EXTRACTED';
