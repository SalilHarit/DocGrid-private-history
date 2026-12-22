-- The role bootstrap must run before V11 on an existing database.
ALTER TABLE docgrid.outbox_event
    ADD COLUMN claim_token uuid,
    ADD COLUMN claim_until timestamptz,
    ADD COLUMN delivery_attempts bigint NOT NULL DEFAULT 0 CHECK (delivery_attempts >= 0),
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ADD CONSTRAINT outbox_claim_pair_check CHECK ((claim_token IS NULL) = (claim_until IS NULL)),
    ADD CONSTRAINT outbox_published_claim_check CHECK (published_at IS NULL OR claim_token IS NULL);

CREATE INDEX outbox_event_eligible_idx ON docgrid.outbox_event (next_attempt_at, created_at, event_id)
    WHERE published_at IS NULL;
GRANT USAGE ON SCHEMA docgrid TO docgrid_relay;
GRANT SELECT ON docgrid.outbox_event TO docgrid_relay;
GRANT UPDATE (claim_token, claim_until, delivery_attempts, next_attempt_at, published_at)
    ON docgrid.outbox_event TO docgrid_relay;
