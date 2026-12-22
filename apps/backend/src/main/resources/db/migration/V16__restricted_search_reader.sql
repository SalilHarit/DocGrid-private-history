-- Restricted query identity; no raw content_text/chunk_text and no mutations.
GRANT USAGE ON SCHEMA docgrid_index TO docgrid_search_reader;
GRANT SELECT (job_id,chunk_no,lexemes) ON docgrid_index.search_chunk TO docgrid_search_reader;
GRANT SELECT (job_id,owner_id) ON docgrid_index.indexed_result TO docgrid_search_reader;
GRANT SELECT (job_id,document_id,version_id,workspace_id,processor_version,result_sha256,result_size_bytes)
    ON docgrid_index.completed_job TO docgrid_search_reader;
GRANT SELECT (job_id,state) ON docgrid_index.index_admission TO docgrid_search_reader;
-- No docgrid schema access, credentials, contents or inbox privileges.
