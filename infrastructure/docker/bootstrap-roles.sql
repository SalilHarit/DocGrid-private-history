\getenv bootstrap_password PGPASSWORD
\getenv migration_password DOCGRID_DB_MIGRATION_PASSWORD
\getenv runtime_password DOCGRID_DB_RUNTIME_PASSWORD
\set relay_password ''
\getenv relay_password DOCGRID_DB_RELAY_PASSWORD
\set indexer_password ''
\getenv indexer_password DOCGRID_DB_INDEXER_PASSWORD
\set search_password ''
\getenv search_password DOCGRID_DB_SEARCH_PASSWORD

BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '10s';
-- The following statements contain password values.
SET LOCAL log_statement = 'none';
SET LOCAL log_min_error_statement = 'panic';

SELECT length(:'migration_password') = 0 OR length(:'runtime_password') = 0
       OR :'migration_password' = :'runtime_password'
       OR :'migration_password' = :'bootstrap_password'
       OR :'runtime_password' = :'bootstrap_password'
       OR (length(:'relay_password') > 0 AND
           (:'relay_password' = :'bootstrap_password'
            OR :'relay_password' = :'migration_password'
            OR :'relay_password' = :'runtime_password'))
       OR (length(:'indexer_password') > 0 AND
           (:'indexer_password' = :'bootstrap_password'
            OR :'indexer_password' = :'migration_password'
            OR :'indexer_password' = :'runtime_password'
            OR :'indexer_password' = :'relay_password'))
       OR (length(:'search_password') > 0 AND
           (length(:'search_password') < 32
            OR :'search_password' = :'bootstrap_password'
            OR :'search_password' = :'migration_password'
            OR :'search_password' = :'runtime_password'
            OR :'search_password' = :'relay_password'
            OR :'search_password' = :'indexer_password')) AS invalid_passwords
\gset

\if :invalid_passwords
DO $$ BEGIN
    RAISE EXCEPTION 'Set distinct role passwords; search password must be at least 32 characters';
END $$;
\endif

SELECT pg_advisory_xact_lock(hashtext('docgrid-role-bootstrap'));

SELECT 'CREATE ROLE docgrid_migrator'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'docgrid_migrator')
\gexec
SELECT 'CREATE ROLE docgrid_app'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'docgrid_app')
\gexec

SELECT 'CREATE ROLE docgrid_relay NOLOGIN'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'docgrid_relay')
\gexec
SELECT length(:'relay_password') > 0 AS enable_relay
\gset
\if :enable_relay
ALTER ROLE docgrid_relay WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
    NOREPLICATION NOBYPASSRLS PASSWORD :'relay_password';
\endif

SELECT 'CREATE ROLE docgrid_indexer NOLOGIN'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'docgrid_indexer')
\gexec
SELECT length(:'indexer_password') > 0 AS enable_indexer
\gset
\if :enable_indexer
ALTER ROLE docgrid_indexer WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
    NOREPLICATION NOBYPASSRLS PASSWORD :'indexer_password';
\endif

SELECT 'CREATE ROLE docgrid_search_reader NOLOGIN'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'docgrid_search_reader')
\gexec
SELECT length(:'search_password') > 0 AS enable_search
\gset
\if :enable_search
ALTER ROLE docgrid_search_reader WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
    NOREPLICATION NOBYPASSRLS PASSWORD :'search_password';
\endif

ALTER ROLE docgrid_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
    NOREPLICATION NOBYPASSRLS PASSWORD :'migration_password';
ALTER ROLE docgrid_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
    NOREPLICATION NOBYPASSRLS PASSWORD :'runtime_password';

CREATE SCHEMA IF NOT EXISTS docgrid AUTHORIZATION docgrid_migrator;
ALTER SCHEMA docgrid OWNER TO docgrid_migrator;
-- Existing M01 volumes have this table under the bootstrap role.
ALTER TABLE IF EXISTS docgrid.flyway_schema_history OWNER TO docgrid_migrator;
CREATE SCHEMA IF NOT EXISTS docgrid_index AUTHORIZATION docgrid_migrator;
ALTER SCHEMA docgrid_index OWNER TO docgrid_migrator;
REVOKE ALL ON SCHEMA docgrid_index FROM PUBLIC;
REVOKE ALL ON SCHEMA docgrid FROM PUBLIC;
GRANT USAGE ON SCHEMA docgrid TO docgrid_app, docgrid_relay;
-- Bootstrap-owned extension; no application or migration DDL rights here.
CREATE SCHEMA IF NOT EXISTS docgrid_vector;
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_namespace
        WHERE nspname = 'docgrid_vector' AND nspowner = (current_user::regrole)::oid
    ) THEN
        RAISE EXCEPTION 'Unexpected docgrid_vector schema owner';
    END IF;
END $$;
REVOKE ALL ON SCHEMA docgrid_vector FROM PUBLIC;
REVOKE ALL ON SCHEMA docgrid_vector FROM docgrid_app, docgrid_relay,
    docgrid_search_reader, docgrid_migrator, docgrid_indexer;
CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA docgrid_vector VERSION '1.0.0';
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace
        WHERE e.extname = 'vector' AND e.extversion = '1.0.0'
          AND n.nspname = 'docgrid_vector'
          AND e.extowner = (current_user::regrole)::oid
    ) THEN
        RAISE EXCEPTION 'Unexpected vector extension version, schema or owner';
    END IF;
END $$;
GRANT USAGE ON SCHEMA docgrid_vector TO docgrid_migrator, docgrid_indexer;
COMMIT;
