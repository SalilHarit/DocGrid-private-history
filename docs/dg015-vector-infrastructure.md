# DG-015 A2a â€” vector infrastructure

Pinned candidate pgvector/pgvector:1.0.0-pg17-trixie at
sha256:5b07d56d9dff59b4dcfa6bb385f1870c9c4a2f30389bab4444e8d361e0739061.
Isolated preflight verified PostgreSQL 17.12, pgvector 1.0.0,
768 dimensions, self cosine distance zero, and HNSW index creation.
Compose and all common Testcontainers databases share the pin.
The privileged role bootstrap installs vector in a dedicated schema,
checks owner/version/schema, and grants only USAGE to migrator/indexer.
Flyway remains non-superuser in deployment. No vector tables or search
privileges are added to the application. Extension install is not a
Flyway migration. Test bootstrap provisions the same extension separately
and an integration test exercises the actual production bootstrap twice.

Existing dev database not changed by this patch. Before applying vector
schema migrations in development, back up the database, verify the
existing Compose project and volume identity, restart with the new
same-major pinned image, rerun db-init with existing local credentials
and verify the extension and migration role. Do not run down -v.
No automatic live container recreation or deletion by this script.
Rollback after vector data exists needs a compatible image and explicit
migration/restore plan; never downgrade to an image lacking vector.

HNSW availability is not a performance guarantee; the initial retrieval
implementation should use exact bounded/scoped search until measured.
Local verification: 1/1 focused integration test and 395/395 full regression tests passed on 22 December 2026. Zero failures, errors or skipped tests.
