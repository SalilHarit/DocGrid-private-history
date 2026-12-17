CREATE TABLE docgrid.stored_object (
    id uuid PRIMARY KEY,
    storage_key text NOT NULL UNIQUE,
    sha256 bytea NOT NULL,
    size_bytes bigint NOT NULL,
    created_at timestamptz NOT NULL,
    CONSTRAINT stored_object_sha256_length CHECK (octet_length(sha256) = 32),
    CONSTRAINT stored_object_positive_size CHECK (size_bytes > 0)
);

CREATE TABLE docgrid.document (
    id uuid PRIMARY KEY,
    workspace_id uuid NOT NULL,
    owner_id uuid NOT NULL,
    title text NOT NULL,
    created_at timestamptz NOT NULL
);

CREATE TABLE docgrid.document_version (
    id uuid PRIMARY KEY,
    document_id uuid NOT NULL REFERENCES docgrid.document (id),
    version_no integer NOT NULL CHECK (version_no > 0),
    object_id uuid NOT NULL UNIQUE REFERENCES docgrid.stored_object (id),
    media_type text NOT NULL,
    page_count integer CHECK (page_count > 0),
    duplicate_detected_at_upload boolean NOT NULL,
    UNIQUE (document_id, version_no)
);

CREATE INDEX document_workspace_owner_created_idx
    ON docgrid.document (workspace_id, owner_id, created_at DESC, id DESC);

CREATE INDEX stored_object_sha256_idx ON docgrid.stored_object (sha256);

GRANT SELECT, INSERT ON docgrid.document, docgrid.document_version, docgrid.stored_object TO docgrid_app;
