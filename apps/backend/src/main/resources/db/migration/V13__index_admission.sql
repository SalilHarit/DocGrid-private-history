-- Durable admission for search work, not searchable text or an execution lease.
CREATE TABLE docgrid_index.index_admission (
    job_id uuid PRIMARY KEY REFERENCES docgrid_index.completed_job(job_id),
    queued_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX index_admission_queue_idx ON docgrid_index.index_admission(queued_at,job_id);

GRANT SELECT ON docgrid_index.index_admission TO docgrid_indexer;
GRANT INSERT (job_id) ON docgrid_index.index_admission TO docgrid_indexer;

-- Ordinary invoker privileges, not SECURITY DEFINER. Explicit schema names.
CREATE FUNCTION docgrid_index.admit_index_work() RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog
AS $$
BEGIN
    INSERT INTO docgrid_index.index_admission(job_id) VALUES (NEW.job_id);
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION docgrid_index.admit_index_work() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION docgrid_index.admit_index_work() TO docgrid_indexer;

-- Install trigger before backfill. The table lock taken by CREATE TRIGGER
-- serializes concurrent inserts until migration commit. Old consumers remain compatible.
CREATE TRIGGER completed_job_admit_index_work
AFTER INSERT ON docgrid_index.completed_job
FOR EACH ROW EXECUTE FUNCTION docgrid_index.admit_index_work();

INSERT INTO docgrid_index.index_admission(job_id)
SELECT job_id FROM docgrid_index.completed_job;
