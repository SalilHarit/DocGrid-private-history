# DG-015 R3: transactional generation and local concurrent-miss coalescing

V17 introduces durable per-workspace/owner random generation tokens in the
index-owned schema. A fixed-search-path trigger advances the scope token
on indexed-result insertion, in the same transaction as chunks and fenced
completion. Backfill groups existing V16 results by scope. Only the migration
owner writes tokens; indexer and restricted reader can read, API cannot.

An enabled cache lookup first reads the token from the restricted index DB
using a primary-key point query. Keys are v2 and include this token, plus
owner/workspace/limit/query digest. Newly committed results change the key
without a network call in a SQL transaction. Old keys expire naturally.
No global Redis scan, delete, or fragile cross-system invalidation. A request
which reads the old token before a concurrent commit may still see the old
candidate snapshot; next token lookup observes the new commit. Authority
checks on every response remain unchanged. Old token values can recur after
a database restore: discard the disposable Redis cache as part of restore.
The point query is an extra DB round trip, and concurrent publications in
one scope serialize on the token row; benchmark before making throughput
claims. No distributed lock or Redis scheduling of durable work.

Concurrent cache misses for the same versioned key share a future in one API
JVM. At most 64 distinct concurrent loads, followers wait at most 8 seconds,
leader errors propagate, and flights are removed in finally. Cache outages
still use SQL and share overlapping work, but no cross-replica coalescing.
No new DB work on follower timeout; capacity exhaustion fails with 503.
All cache hits and shared candidates still go through API authorization.
TTL remains fallback for old keys; empty results are not retained.

Tests: scoped advance, rollback, V16 backfill, concurrent real-Redis miss,
failed loader retry, immediate new-result visibility despite warm cache.
Rate limiting is planned in M09/DG-017; production load, multi-replica
stampede behavior, Redis restart/restore and benchmark are not yet measured.
Local verification: 20/20 focused tests and 384/384 full regression tests passed on 22 December 2026. Zero failures, errors or skipped tests.
