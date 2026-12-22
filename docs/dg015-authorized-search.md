# DG-015 S3b: authorized lexical search API

Feature gated dev-profile GET /api/v1/search?q=invoice&limit=20
(default 20, range 1-50, UTF-8 query at most 256 bytes).
Existing USER authentication required; worker/indexer identities excluded.
Owner/workspace derived from authenticated principal, never request parameters.
No-store response contains authoritative title and document/version/job IDs
plus lexical rank, not text, snippets, result keys or credential material.

V16 grants only necessary columns to docgrid_search_reader. The reader
cannot read raw indexed text or API tables, or mutate projections. Dedicated
read-only two-connection Hikari pool (not a Spring DataSource bean), distinct
password; no fall back to app identity. Search vectors still reveal terms;
the database credential is sensitive. Bootstrap role is NOLOGIN unless
explicitly provisioned using a distinct >=32-character DOCGRID_DB_SEARCH_PASSWORD.
For an existing dev database, rerun the existing non-destructive db-init
procedure with the new password before applying V16; never reset the volume.
Enable docgrid.search.enabled=true on the API and supply that password.
The patch does not change the live database or enable the endpoint.

Bounded candidate search (50 jobs), then one authoritative API-side statement
matching authenticated scope, current version, successful job and attempt,
integrity version, digest, processor and result size. Deduplicate per document
and preserve rank order. No cross-schema authorization query. A stale/duplicate
candidate can consume the bounded window; no promise of complete pages or
total counts. Dependency failure produces 503 without unverified results.
Search is eventually consistent; authorization is at the authority query
snapshot. Future permission mutation needs explicit invalidation/consistency
policy. No snippets, Redis or semantic search yet. GET query text can appear
in access logs/browser history: avoid logging URL query strings on deployment.

Tests use real HTTP and separate DB runtime identities; synthetic completed
job and projection fixtures (actual worker and Kafka recovery covered earlier).
Production auth, load, query plan and pool saturation not yet measured.

Local verification: 374/374 tests passed on 22 December 2026. Zero failures, errors or skipped tests.
