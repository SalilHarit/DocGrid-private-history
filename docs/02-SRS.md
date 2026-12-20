# Software requirements specification (SRS)
Version 0.1 | Proposed baseline | 2026-11-30

MUST requirements below are normative for their milestone, not all for first release. P0 foundation, P1 engineering bridge, P2 future scope. IDs are stable. Acceptance evidence must record commit, configuration and test result.

## Functional requirements
| ID | Gate | Requirement | Acceptance criterion |
|---|---|---|---|
| FR-001 | M02 | Accept authenticated PDF multipart upload, bounded to configured size; verify content, not filename alone | Valid fixture returns 201; wrong type 415, malformed 422, over limit 413; rejected file leaves no visible document |
| FR-002 | M02 | Stream bytes, calculate SHA-256, assign server-generated storage key and persist metadata | Stored bytes match checksum; memory does not grow linearly with upload size in controlled test |
| FR-003 | M02 | Retrieve metadata, paginated list and authorized original download | Owner sees own records; inaccessible IDs return 404; pagination deterministic by createdAt/id |
| FR-004 | M02 | Record whether identical bytes were already committed in the same workspace when a version was uploaded. Return the boolean on that version's document responses. The flag may reflect another owner's upload in the same workspace. | Identical sequential uploads by different owners in one workspace yield separate IDs and the same digest. The second upload's flag is true and stays true on its list and detail responses. A match confined to another workspace does not affect the flag. Responses reveal no matching owner or document ID. |
| FR-005 | M03 | Extract native PDF text via replaceable processor; return bounded result | Text fixture yields expected string; scanned-only document returns empty text with explicit OCR_REQUIRED outcome; malformed file fails safely |
| FR-006 | M04 | Submit durable asynchronous job and return 202 with status URI after commit | Restart after acceptance; job remains queryable; repeated identical idempotency key returns existing job, conflicting payload 409 |
| FR-007 | M04 | Expose job state, attempt count, progress and classified failure | Progress reflects committed units, terminal success only after result commit; unauthorized status denied |
| FR-008 | M04 | Cancel queued jobs or request cooperative cancellation for running jobs | Queued job never starts after committed cancellation; running job eventually stops or finishes according to atomic terminal-state race |
| FR-009 | M04 | Bound concurrency, retry transient failure, recover expired leases | Parallel claim test shows one valid lease; stale token cannot commit; exhausted attempts become FAILED |
| FR-010 | M06 | Run independently deployed extraction/OCR workers against durable storage | Kill worker mid-job; API remains usable and eligible job recovers; result bound to document version |
| FR-011 | M07 | Publish committed events reliably and consume idempotently | Kill relay after broker publish; replay cannot create duplicate committed business effect |
| FR-012 | M08 | Search authorized indexed content and show indexing status | Known token retrieves correct document; unindexed document visibly pending; inaccessible snippets never returned |
| FR-013 | M08 | Suggest near duplicates using text similarity | Labeled fixtures report measured precision/recall; user confirms suggestions; no automatic merge |
| FR-014 | M08 | Execute finite acyclic pipelines of processing steps | Cycle rejected; dependent step starts only after prerequisite success; failure blocks downstream steps |
| FR-015 | M09 | Enforce identity, ownership, admin separation and audit sensitive actions | Negative authorization suite passes across APIs and search; audit contains actor/action/object/outcome |
| FR-016 | M10 | Expose health, metrics and correlation identifiers | Operator locates failed job in logs/metrics/traces without document text leakage |
| FR-017 | M11 | Deploy repeatably with bounded resources and safe rollout | Local cluster rollout, probe and worker termination test pass |
| FR-018 | Future | Support version creation, tenant quotas, folder watchers and retention rules | Separate design and approval required |

## Non-functional requirements
| ID | Gate | Requirement and provisional acceptance target |
|---|---|---|
| NFR-01 | M02 | Default max PDF 50 MiB; max native extraction 100 pages / 30 s / 1 MiB text in stage 1. Reject beyond configured policy; parser timeout must be enforced by isolated process before external exposure. |
| NFR-02 | M04 | Zero silently lost accepted jobs or conflicting committed results in defined crash/retry scenarios; not a global exactly-once claim. |
| NFR-03 | M12 | Metadata API p95 under 200 ms at 100 virtual clients on named dataset/hardware; record actual throughput, errors and workload; target provisional. |
| NFR-04 | M12 | Benchmark 1, 2, 4, 6 processing slots using same fixture corpus; record CPU, memory, throughput and queue age. |
| NFR-05 | M01 onward | Every change builds/tests from clean checkout; pinned versions and reproducible migrations. |
| NFR-06 | M09 | Least privilege, TLS before non-local exposure, secrets outside source, no sensitive content in logs, explicit authorization. |
| NFR-07 | M12 | Backup DB plus object data; restore into fresh environment and verify checksum/metadata consistency; provisional RPO 24h/RTO 4h for lab. |
| NFR-08 | M10 | Structured logs, request/job correlation, readiness and liveness distinct; no document IDs as unbounded metric labels. |
| NFR-09 | M05 | Module dependencies tested; service boundaries do not expose persistence entities as API contracts. |
| NFR-10 | M12 | Seed up to 10,000 synthetic documents subject to disk budget; report corpus size, page distribution and types; do not use client data. |

## Business rules
Document IDs immutable; originals immutable; content type validated; timestamps UTC; no cross-workspace lookup or global deduplication exposure. Duplicate match is advisory. Stage-1 stores one object per upload (no physical deduplication/refcount complexity). Jobs reference immutable document version and processor version. Terminal states immutable; retry creates new attempt, not new logical job. No direct worker access to other service databases after extraction. Search is derived, not authoritative. No automatic deletion of published documents or referenced originals in MVP. Automatic reclamation of unpublished upload artifacts is permitted only within an explicitly enabled development environment, using durable attempt records, expired or abandoned claims, fencing tokens, cooperative filesystem locking, authoritative metadata checks and bounded recovery attempts. Unresolved or conflicting artifacts must be preserved for operator review. Physical quarantine, retention policy and production reclamation require separate approval. Use RFC 9457-style problem details without stack traces.

## Open decisions
Exact dependency versions, supported host OS, storage provider, OCR language packs, workload mix, authentication provider, retention period and production SLO are pending owner approval. Default local-only dev credentials are not production credentials. Multi-tenant external deployment is explicitly gated on threat model and isolation review.
