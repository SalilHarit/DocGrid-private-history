# Test strategy and acceptance evidence
Unit: pure rules, streaming hash, state transitions, processor selection, backoff and DAG validation. Integration: real PostgreSQL via Testcontainers, actual temporary file storage, PDFBox fixtures, migrations from empty DB. API: authentication/authorization, status codes, pagination, malformed payloads and limits. Contract: OpenAPI validation, later producer/consumer compatibility. End-to-end: upload -> extract -> job -> result -> search. Test deterministic synchronization barriers, not arbitrary sleeps; time-bound asynchronous tests and injected clock where possible. Generate synthetic fixtures only.

| Test ID | Requirement | Procedure and expected result |
|---|---|---|
| T01 | FR-001/002 | Upload valid PDF; check 201, checksum and bytes; reject malformed/oversized/non-PDF, no visible rows |
| T02 | FR-003/004 | Two users, duplicate upload, deterministic list; correct digest and denial of foreign IDs |
| T03 | FR-002 | Inject storage failure and DB failure; no visible incomplete document; reconcile orphan after grace |
| T04 | FR-005 | Native/scanned/corrupt fixture; expected text/OCR_REQUIRED/error; bound output |
| T05 | FR-006/007 | Restart after 202; same idempotency key/payload returns original, different payload 409 |
| T06 | FR-008/009 | Concurrent claims, expired lease, stale result, cancel/finish race; no conflicting terminal result |
| T07 | FR-010 | Kill worker mid-execution; API healthy; lease expires, eligible attempt recovered |
| T08 | FR-011 | Broker down after DB commit; relay recovers; replay after publish before mark; one accepted effect |
| T09 | FR-012/013/014 | Search access tests, labeled duplicate set, cyclic DAG rejection and dependency failure |
| T10 | FR-015/NFR-06 | Access matrix, hostile paths, secret/log scan, resource limits and auth tests |
| T11 | FR-016/017 | Trace a failure, check probes, rollout and termination under workload |
| T12 | NFR-03/04/10 | Fixed seeded corpus, warmup then 3 measured runs; 1/2/4/6 slots; report p95, errors, throughput and resources |
| T13 | NFR-07 | Restore DB and objects to clean environment; sample and compare hashes; measure recovery time |
| T14 | NFR-05/09 | M01 verifies the wrapper, clean local build and PostgreSQL migration test from a clean checkout. M05 verifies module dependencies. |

Release gate: all applicable acceptance tests pass; no unresolved critical/high security defects without explicit owner risk decision (critical blocks external exposure); reviewed migrations and rollback strategy; README and ADR updated. Unit coverage target is informational (suggest 80% for domain rules), not a substitute for behavior coverage. Record test ID, commit, environment, fixture version, commands, expected/observed result, artifact path and reviewer in the pull request and traceability records.
