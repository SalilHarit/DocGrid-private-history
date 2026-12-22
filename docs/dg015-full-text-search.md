# DG-015 S3a: bounded lexical search projection

V15 adds immutable search chunks with generated simple-config tsvectors and
GIN index. Text is split into at most 133 windows (8192 characters, 256
overlap) with clipped whitespace-delimited edge tokens discarded. This
bounds each vector even at the existing one-MiB result cap. Chunking and
terminal indexed result publication are transactional. OCR_REQUIRED has no
search chunks. Migration backfills existing V14 indexed results.

The trigger has fixed pg_catalog search_path, no dynamic SQL and no public
execute permission; its migration owner writes chunks. The indexer may read
but not directly mutate chunks. App and relay receive no access. The migration
owner must remain trusted and distinct from runtime identities.

IndexSearchRepository is an internal candidate query, not authorization.
Explicit owner/workspace scope, parameterized plain AND query, 256 UTF-8 byte
input cap, 1-50 results, 5s JDBC query timeout, highest-ranked chunk per job,
deterministic job UUID tie-break. No raw text or snippets returned. One result
per job, not yet per current document/version. No API exposure in S3a.
Authorization against authoritative API metadata, dedicated reader role and
version/processor deduplication follow in S3b.

Limitations: simple lexical matching, no stemming/semantic retrieval; all
terms must occur within a single window. Very long unbroken text crossing
a boundary can lose tokens; PostgreSQL also omits oversized lexemes. Chunk
overlap duplicates text on disk; backfill can be expensive and blocks writes
during migration. GIN presence is verified, not planner choice or latency at
scale. Benchmark and operational reconciliation remain pending.

Local verification: 369/369 tests passed on 22 December 2026. Zero failures, errors or skipped tests.
