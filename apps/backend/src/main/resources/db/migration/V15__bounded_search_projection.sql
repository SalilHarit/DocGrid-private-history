-- Immutable derived lexical search projection; one bounded vector per chunk.
CREATE TABLE docgrid_index.search_chunk (
    job_id uuid NOT NULL REFERENCES docgrid_index.indexed_result(job_id),
    chunk_no integer NOT NULL CHECK (chunk_no BETWEEN 0 AND 132),
    chunk_text text NOT NULL CHECK (char_length(chunk_text) BETWEEN 1 AND 8192),
    lexemes tsvector GENERATED ALWAYS AS
        (to_tsvector('pg_catalog.simple'::regconfig,chunk_text)) STORED,
    PRIMARY KEY (job_id,chunk_no)
);
CREATE INDEX search_chunk_lexemes_idx ON docgrid_index.search_chunk USING gin(lexemes);
CREATE INDEX indexed_result_owner_idx ON docgrid_index.indexed_result(owner_id,job_id);
GRANT SELECT ON docgrid_index.search_chunk TO docgrid_indexer;

-- 8192 characters per window, 256 overlap. Discard clipped edge tokens
-- rather than indexing partial words. Positions are stable, gaps allowed.
CREATE FUNCTION docgrid_index.search_windows(body text)
RETURNS TABLE(chunk_no integer,chunk_text text)
LANGUAGE sql IMMUTABLE STRICT
SET search_path=pg_catalog
AS $$
    WITH windows AS (
        SELECT s AS pos, substring(body FROM s FOR 8192) AS raw
        FROM generate_series(1,greatest(1,char_length(body)-256),7936) AS s
        WHERE body<>''
    ), trimmed AS (
        SELECT (pos-1)/7936 AS n,
            CASE WHEN pos+8192<=char_length(body)
                  AND substring(body FROM pos+8192 FOR 1) !~ '[[:space:]]'
                 THEN regexp_replace(
                     CASE WHEN pos>1 AND substring(body FROM pos-1 FOR 1) !~ '[[:space:]]'
                          THEN regexp_replace(raw,'^[^[:space:]]+','') ELSE raw END,
                     '[^[:space:]]+$','')
                 ELSE CASE WHEN pos>1 AND substring(body FROM pos-1 FOR 1) !~ '[[:space:]]'
                          THEN regexp_replace(raw,'^[^[:space:]]+','') ELSE raw END
            END AS trimmed_text
        FROM windows
    )
    SELECT n,trimmed_text FROM trimmed WHERE trimmed_text<>'';
$$;
REVOKE ALL ON FUNCTION docgrid_index.search_windows(text) FROM PUBLIC;

-- Only the migration owner may write chunks. Trigger is deliberately
-- security definer: fixed search_path, no dynamic SQL, no public EXECUTE.
-- It derives chunks only from the newly inserted row and returns that row.
CREATE FUNCTION docgrid_index.publish_search_chunks() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER
SET search_path=pg_catalog
AS $$
BEGIN
    IF NEW.outcome='EXTRACTED' THEN
        INSERT INTO docgrid_index.search_chunk(job_id,chunk_no,chunk_text)
        SELECT NEW.job_id,w.chunk_no,w.chunk_text
        FROM docgrid_index.search_windows(NEW.content_text) AS w;
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION docgrid_index.publish_search_chunks() FROM PUBLIC;
CREATE TRIGGER indexed_result_publish_search_chunks
AFTER INSERT ON docgrid_index.indexed_result
FOR EACH ROW EXECUTE FUNCTION docgrid_index.publish_search_chunks();

-- Trigger creation locks indexed_result until migration commit, so the
-- backfill and live writes cannot miss or duplicate a row.
INSERT INTO docgrid_index.search_chunk(job_id,chunk_no,chunk_text)
SELECT r.job_id,w.chunk_no,w.chunk_text
FROM docgrid_index.indexed_result r
CROSS JOIN LATERAL docgrid_index.search_windows(r.content_text) w
WHERE r.outcome='EXTRACTED';
