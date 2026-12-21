ALTER TABLE docgrid.processing_job
    ADD COLUMN result_sha256 bytea,
    ADD COLUMN result_size_bytes bigint,
    ADD COLUMN result_integrity_version smallint NOT NULL DEFAULT 1;

UPDATE docgrid.processing_job
SET result_integrity_version = 0
WHERE state = 'SUCCEEDED';

ALTER TABLE docgrid.processing_job
    ADD CONSTRAINT processing_job_result_integrity_check CHECK (
        (result_integrity_version = 0 AND state = 'SUCCEEDED'
            AND result_sha256 IS NULL AND result_size_bytes IS NULL)
        OR
        (result_integrity_version = 1 AND (
            (state = 'SUCCEEDED'
                AND result_sha256 IS NOT NULL
                AND octet_length(result_sha256) = 32
                AND result_size_bytes IS NOT NULL
                AND result_size_bytes BETWEEN 1 AND 8388608)
            OR
            (state <> 'SUCCEEDED'
                AND result_sha256 IS NULL AND result_size_bytes IS NULL)
        ))
    );

-- Table-level INSERT permission also permits explicit column values.
-- Prevent new legacy rows and changes to historical integrity versions.
CREATE FUNCTION docgrid.guard_result_integrity_version()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.result_integrity_version IS DISTINCT FROM 1 THEN
            RAISE EXCEPTION 'New jobs require integrity version 1'
                USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.result_integrity_version IS DISTINCT FROM OLD.result_integrity_version THEN
        RAISE EXCEPTION 'Result integrity version is immutable'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER processing_job_guard_integrity_version
BEFORE INSERT OR UPDATE OF result_integrity_version
ON docgrid.processing_job
FOR EACH ROW EXECUTE FUNCTION docgrid.guard_result_integrity_version();

GRANT UPDATE (result_sha256, result_size_bytes)
ON docgrid.processing_job TO docgrid_app;
