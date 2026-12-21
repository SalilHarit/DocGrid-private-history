\getenv bootstrap_password PGPASSWORD
\getenv migration_password DOCGRID_DB_MIGRATION_PASSWORD
\getenv runtime_password DOCGRID_DB_RUNTIME_PASSWORD
\set relay_password ''
\getenv relay_password DOCGRID_DB_RELAY_PASSWORD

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
            OR :'relay_password' = :'runtime_password')) AS invalid_passwords
\gset

\if :invalid_passwords
DO $$ BEGIN
    RAISE EXCEPTION 'Set distinct passwords for bootstrap, migration, runtime and optional relay roles';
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

ALTER ROLE docgrid_migrator WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
    NOREPLICATION NOBYPASSRLS PASSWORD :'migration_password';
ALTER ROLE docgrid_app WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE
    NOREPLICATION NOBYPASSRLS PASSWORD :'runtime_password';

CREATE SCHEMA IF NOT EXISTS docgrid AUTHORIZATION docgrid_migrator;
ALTER SCHEMA docgrid OWNER TO docgrid_migrator;
-- Existing M01 volumes have this table under the bootstrap role.
ALTER TABLE IF EXISTS docgrid.flyway_schema_history OWNER TO docgrid_migrator;
REVOKE ALL ON SCHEMA docgrid FROM PUBLIC;
GRANT USAGE ON SCHEMA docgrid TO docgrid_app, docgrid_relay;
COMMIT;
