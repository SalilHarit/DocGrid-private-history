-- DG-014 E1: transactional, immutable job completion events.
-- No foreign key: retained events outlive mutable job retention policies.
-- No existing rows backfilled; events begin at deployment of this migration.
CREATE TABLE docgrid.outbox_event (
    event_id uuid PRIMARY KEY,
    aggregate_id uuid NOT NULL,
    aggregate_version bigint NOT NULL CHECK (aggregate_version > 0),
    type text NOT NULL CHECK (length(btrim(type)) BETWEEN 1 AND 128),
    schema_version integer NOT NULL CHECK (schema_version > 0),
    producer text NOT NULL CHECK (length(btrim(producer)) BETWEEN 1 AND 128),
    correlation_id uuid NOT NULL,
    payload jsonb NOT NULL CHECK (
        jsonb_typeof(payload) = 'object' AND octet_length(payload::text) <= 8192
    ),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_at timestamptz,
    CONSTRAINT outbox_event_aggregate_version_key UNIQUE (aggregate_id, aggregate_version),
    CONSTRAINT outbox_event_timestamp_check CHECK (
        published_at IS NULL OR published_at >= created_at
    )
);

CREATE INDEX outbox_event_pending_idx
    ON docgrid.outbox_event (created_at, event_id)
    WHERE published_at IS NULL;

GRANT SELECT ON docgrid.outbox_event TO docgrid_app;
GRANT INSERT (event_id, aggregate_id, aggregate_version, type, schema_version,
    producer, correlation_id, payload) ON docgrid.outbox_event TO docgrid_app;
-- Relay-specific publication permission and inbox are introduced in later slices.
