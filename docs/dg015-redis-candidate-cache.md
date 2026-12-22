# DG-015 R1/R2: optional Redis lexical candidate cache

Redis 8.4.10 alpine3.22 Docker Official Image pinned by resolved manifest
digest in compose.redis.yml and redis-image.txt. Dedicated disposable
Compose service; no persistence, 64 MiB Redis maxmemory/allkeys-lru,
loopback host port 56379, authenticated restricted docgrid ACL.
No shared credentials, no unauthenticated guest. The local secret is
passed via environment (visible to Docker administrators), not committed.
TLS/production secret management and vulnerability review remain deployment work.

Spring Data Redis with Lettuce, manually managed factory and string template
(no generic Redis auto-configuration, no Java native serialization).
Opt in with docgrid.search.enabled=true AND docgrid.search.cache.enabled=true.
Set distinct DOCGRID_REDIS_PASSWORD (32-128 ASCII letters/digits/_/-).
Run from repository root using the separate Compose project:
docker compose -p docgrid-redis -f infrastructure/docker/compose.redis.yml up -d
Set docgrid.redis.port=56379 (default), loopback host only.

Cache candidate records only, exact workspace/owner/limit and SHA-256
of query in versioned key. No raw text, no plaintext query or API auth
decisions. 15s fixed TTL (1-60 configurable), no cache of empty results.
Do not expose Redis or its keys to users; candidate IDs are still private.
Values revalidated and bounded before use; SQL reauthorization executes for
every hit, with exact current version and result digest. Postgres remains
authoritative. Freshly indexed documents can be absent until TTL expiry.
No eager invalidation, cache stampede coalescing or distributed rate limiting
in this increment. Cache unavailability bypasses Redis after bounded driver
timeouts, with 2s local backoff; DB failure is not swallowed or cached.
Retries may still experience driver scheduling delays; benchmark pending.

Real Redis Testcontainers: cold/warm lookup, scope, TTL, empty result,
stopped Redis, database error propagation. API test demonstrates cached
candidates remain available during index-reader permission failure but
cannot expose stale authoritative versions. No production deployment yet.
Local verification: 379/379 tests passed on 22 December 2026. Zero failures, errors or skipped tests.
