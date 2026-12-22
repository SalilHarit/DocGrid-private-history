-- Cache invalidation token scoped to the owner and workspace of a committed result.
CREATE TABLE docgrid_index.search_generation (
    workspace_id uuid NOT NULL,
    owner_id uuid NOT NULL,
    generation uuid NOT NULL,
    PRIMARY KEY(workspace_id,owner_id)
);
GRANT SELECT ON docgrid_index.search_generation TO docgrid_indexer,docgrid_search_reader;

-- Fixed search_path and no dynamic SQL. No runtime mutation rights.
CREATE FUNCTION docgrid_index.advance_search_generation() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog
AS $$
BEGIN
    INSERT INTO docgrid_index.search_generation(workspace_id,owner_id,generation)
    SELECT p.workspace_id,NEW.owner_id,gen_random_uuid()
    FROM docgrid_index.completed_job p WHERE p.job_id=NEW.job_id
    ON CONFLICT (workspace_id,owner_id) DO UPDATE
       SET generation=EXCLUDED.generation;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION docgrid_index.advance_search_generation() FROM PUBLIC;
CREATE TRIGGER indexed_result_advance_search_generation
AFTER INSERT ON docgrid_index.indexed_result
FOR EACH ROW EXECUTE FUNCTION docgrid_index.advance_search_generation();

-- Backfill while the trigger creation lock serializes live result insertions.
INSERT INTO docgrid_index.search_generation(workspace_id,owner_id,generation)
SELECT p.workspace_id,r.owner_id,gen_random_uuid()
FROM docgrid_index.indexed_result r
JOIN docgrid_index.completed_job p ON p.job_id=r.job_id
GROUP BY p.workspace_id,r.owner_id;
