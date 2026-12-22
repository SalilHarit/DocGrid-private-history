# Milestone plan and gates
12 weeks indicative, 18 h/week; scope or timing can be revised. Security, tests and basic metrics begin early; later milestones deepen them.

| Milestone | Deliverable / exit gate |
|---|---|
| M01 | Repository, pinned toolchain, clean local build, PostgreSQL migration smoke test, documented setup |
| M02 | Authenticated upload/list/download; checksum and failure/ownership tests T01–03 |
| M03 | Synchronous bounded text extraction; T04; baseline timing |
| M04 | Durable SQL jobs, idempotency, leasing, cancellation; T05–06 |
| M05 | Verified modular boundaries; baseline concurrency and resource contention report |
| M06 | Separate worker with object storage and isolated OCR; T07 |
| M07 | Kafka, service-owned stores, outbox/inbox, event contracts; T08 |
| M08 | Authorized lexical and semantic search, similarity comparison, Redis read cache and basic DAG pipeline; T09 and extension checks |
| M09 | OIDC, security review, retries and reconciliation; Redis rate-limit evaluation and AI privacy/isolation checks; T10 |
| M10 | Metrics, logs, tracing, CI image and deployment workflow; cache/model telemetry and dependency health; T11 partial |
| M11 | Local Kubernetes deployment and rollout, Redis and optional local embedding-model profile; T11 complete |
| M12 | Benchmarks, failure experiments, restore drill, runbooks and portfolio evidence; cache and retrieval quality/resource comparison, T12–14 |

## Implementation status — 22 December 2026 (merged into main)

**M08 / DG-015 remains in progress; neither T09 nor M08 has been accepted.** [PR #42](https://github.com/SalilHarit/DocGrid-private-history/pull/42) merged on 22 December 2026 (merge commit `aa5da82331bc3b54d929143e2e426c33a046792f`, source head `f31edb5cf28756506d667bba12ef6696a390cb68`). Integrated scope: authorized lexical search, comparison, Redis candidate cache, pgvector durable embedding work and independent local embedding process. This merge is an implementation checkpoint, not a milestone closure.

**Verification:** On the committed source head, `clean test embeddingDistribution --no-daemon --rerun-tasks` completed `BUILD SUCCESSFUL` on 22 December 2026 (19 Gradle tasks, about six minutes). An earlier isolated Ollama/pgvector smoke produced an `EMBEDDED` item with 768 dimensions and approximately unit norm. Earlier 401/401 regression evidence predates worker packaging; final JUnit totals and skipped-test rationale have not been recorded here.

**Open gates:** confirm skipped-test rationale and final test totals; test crash/restart recovery, stale lease fencing, concurrent claims and bounded retry on isolated data; review migration and authorization boundaries and unavailable-model fallback; separately complete DG-015/T09 acceptance and DG-016 DAG scope. Do not infer production readiness or full M08 completion from the merge.

**Current dependency note:** merged Gradle declares Spring Boot 4.2.1 and Spring AI BOM 2.1.1. The independent entry point directly constructs `LocalOllamaEmbedding`; Spring AI dependencies alone do not prove use of the `EmbeddingModel` abstraction.

## Sprint 1 (M01 only)
Goal: repeatable foundation, no business feature. DG-001 creates the repository and branch workflow. DG-002 verifies and pins the toolchain. DG-003 scaffolds Spring Boot and the dev and test profiles. DG-004 adds Compose PostgreSQL, Flyway and health checks. DG-005 adds the Testcontainers smoke test and verifies the build from a clean local checkout. DG-006 is the owner walkthrough and M02 approval. The proposed effort is 12–18 hours. Document tables follow the M02 design review. A ticket is ready when acceptance criteria are clear, dependencies are available and the owner understands the exercise. Completion requires reviewed code, passing applicable tests, updated documentation and traceability, and recorded blockers.

## Approved direction: Redis and Spring AI (22 December 2026)
Owner requested these technologies in the remaining roadmap. Implementation and release acceptance are still subject to each milestone's gates. Existing SRS requirements and test IDs remain in force; these are additional implementation and evidence checks, not completed requirements. No RAG, autonomous agents, mandatory cloud AI or production rollout is authorized by this change. The existing 16 GB lab budget remains a constraint.

### M08 — DG-015 search and comparison, DG-016 DAG
1. Establish the authorized PostgreSQL lexical search and derived index first. Preserve pending/failed indexing status and exact SHA-256 duplicate classification. Keep the index rebuildable from durable documents/results and Kafka replay.
2. Redis: use Spring Data Redis for a bounded, TTL-based cache of authorized search candidate IDs (no raw snippets, document text, credentials or global query keys). Scope keys to workspace, owner, normalized query and index generation; recheck current authorization and document version in PostgreSQL before returning results. Prefer invalidation after committed changes, TTL as fallback; bound memory, protect against stampedes and fail open to authoritative SQL on cache outage. Test cold/warm/miss/expiry, invalidation, concurrent requests, permission changes, owner isolation, outage and restart. Cache never decides ownership or job state.
3. Spring AI: use the EmbeddingModel abstraction with a pinned, small local embedding model (Ollama candidate), bounded chunking and batching; persist versioned vectors in a search-owned PostgreSQL/pgvector projection if compatibility and migration checks pass. Keep lexical retrieval available when AI is disabled or fails. Store document version, content hash, embedding model/version, dimensions and chunk identity; deduplicate replay, reindex on version changes, fence stale results, enforce owner/workspace filtering before ranking and recheck before returning. Measure semantic and lexical retrieval quality and near-duplicate precision/recall on labeled synthetic PDFs. Advisory suggestions only; never replace exact duplicate detection. Add deterministic model-adapter tests plus a real local model smoke test. No network/model calls inside authoritative database transactions.
4. DG-016: represent optional embedding as a durable, idempotent pipeline step with explicit timeout, bounded retries, failure status, and resource admission. SQL remains authoritative for DAG dependency state, jobs, leases, fencing and cancellation. Redis may cache read-only progress after authorization but must not schedule durable work or act as a lock authority. Do not implement a second job queue.
5. Optional follow-up after T09 baseline: a local Spring AI chat model may generate bounded structured metadata suggestions (for example document category/title) from owner-authorized content, with schema validation, explicit user confirmation and no automatic authoritative writes. Separate acceptance required; no RAG or agent/tool execution. Omit this extension if hardware or quality is inadequate.

### M09 — DG-017 security and reconciliation
- Redis: evaluate atomic rate limiting for expensive search/AI endpoints (server-side script or equivalent, per authenticated principal, expiring keys, bounded cardinality). Define explicit outage behavior: conservative local limit or reject expensive AI requests; never disable authorization. Test concurrent bursts, TTL, outage, isolation, and recovery. Require private networking, restricted credentials and no secrets in logs.
- AI: local-only model by default; no external provider without explicit approval. Treat documents and model output as untrusted, isolate model network access, restrict payload size, timeout and concurrency, prevent text/prompt leakage in logs, and reconcile missing/stale vectors from durable records. Negative tests for unauthorized vector results/snippets and revocation; verify disabled/unavailable model preserves baseline search. Resolve pre-existing credential remediation before non-local exposure.

### M10 — DG-018 observability and delivery
- Record cache hit/miss/eviction, fallback, lookup latency and memory; model request duration, timeout/failure, embedding throughput and indexing lag. Correlate with job/event IDs in logs; never use document IDs, query strings, text or prompts as metric labels. Distinguish readiness from liveness, show optional dependency degraded state, and keep core readiness independent of Redis/model health where SQL fallback works.
- Pin and scan dependencies/images, add reproducible local test profile and optional service image builds; no claim of hosted CI until verified.

### M11 — DG-019 Kubernetes
- Deploy a privately networked Redis cache and optional model endpoint, separate from API/worker/relay/indexer, using explicit resource requests/limits, secrets, probes and network policies. No public Redis/model endpoint. Cache may be disposable; durable vectors and metadata stay in PostgreSQL. Profile workloads so 16 GB hardware can run the lab in stages. Test rollout and termination of optional services with baseline API/search and durable job recovery intact.

### M12 — DG-020 evaluation and recovery
- Benchmark cold vs warm cache (p50/p95 latency, throughput, errors, DB queries, cache memory/hit rate) using same dataset/hardware and explicitly report concurrency and workload. Compare lexical vs semantic relevance (precision/recall or Recall@k, MRR), duplicate classification precision/recall, indexing throughput/lag, model latency and peak JVM/host memory. No fabricated improvement percentages; report measured results and limitations.
- Test Redis loss/flush, model outage/restart, repeated event replay, stale vector rebuild and restoration of PostgreSQL plus object storage; verify original checksums, authorization and no conflicting business results. Cache is not backed up as authoritative state. Versioned vector projection is restored or rebuilt with verified model identity. Record recovery times and runbooks.

### Dependency and scope gates
- The merged DG-015 backend uses Java 21, Spring Boot 4.2.1, Gradle and PostgreSQL 17.12 in the documented local lab. Verify stable Spring AI BOM compatibility against https://docs.spring.io/spring-ai/reference/upgrading/spring-ai-2-1.html (2.1 line targets Boot 4.2), actual resolved dependency graph, and clean build before pinning; do not import arbitrary latest/snapshot dependencies or downgrade the platform silently. Verify pgvector image/extension and migration permissions before changing the database; use a separate disposable lab if necessary.
- Reuse Spring Data Redis and a pinned Redis image. Prefer PostgreSQL full-text/vector persistence over a second durable vector store; Redis is a replaceable acceleration layer. Use Testcontainers for real Redis and migration tests, isolated deterministic AI adapter tests and opt-in local model smoke/evaluation. Never insert AI/Redis into the authoritative job/lease/outbox transaction.
- Proposed additional engineering effort: 18–32 hours for cache, embeddings, and associated tests/operations (excluding optional chat metadata and environment troubleshooting). Re-estimate after compatibility and resource spike. No change to earlier accepted evidence or T01–T08.
