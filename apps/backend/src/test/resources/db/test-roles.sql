-- The local Compose bootstrap provisions this role before Flyway runs.
CREATE ROLE docgrid_app NOLOGIN;
CREATE ROLE docgrid_relay NOLOGIN;
CREATE ROLE docgrid_indexer NOLOGIN;
CREATE SCHEMA docgrid_index;
REVOKE ALL ON SCHEMA docgrid_index FROM PUBLIC;
CREATE ROLE docgrid_search_reader NOLOGIN;

-- Tests provision the same extension version/schema before Flyway.
CREATE SCHEMA docgrid_vector;
REVOKE ALL ON SCHEMA docgrid_vector FROM PUBLIC;
CREATE EXTENSION vector WITH SCHEMA docgrid_vector VERSION '1.0.0';
GRANT USAGE ON SCHEMA docgrid_vector TO docgrid_indexer;
