-- The local Compose bootstrap provisions this role before Flyway runs.
CREATE ROLE docgrid_app NOLOGIN;
CREATE ROLE docgrid_relay NOLOGIN;
CREATE ROLE docgrid_indexer NOLOGIN;
CREATE SCHEMA docgrid_index;
REVOKE ALL ON SCHEMA docgrid_index FROM PUBLIC;
CREATE ROLE docgrid_search_reader NOLOGIN;
