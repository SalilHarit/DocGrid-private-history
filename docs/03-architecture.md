# High-level design and architecture evolution
Proposed | v0.1

## Context
Client (CLI/OpenAPI first; optional Flutter) -> authenticated HTTP API -> document/storage/processing modules -> PostgreSQL and private binary storage. External dependencies: PDFBox, later OCR executable, broker, search index, identity provider. No mandatory cloud service.

## Evolution and exit conditions
| Stage | Deployable topology | Change trigger / exit evidence |
|---|---|---|
| 1 M01–03 | One JVM, PostgreSQL, local private files | Baseline synchronous latency, correctness and storage failure tests |
| 2 M04–05 | Same JVM, durable SQL queue, bounded executor | Restart recovery, concurrent claim tests, module boundary checks; quantify API/worker contention |
| 3 M06 | API/orchestrator plus independently deployed worker(s), S3-compatible store | Process isolation and lease/fencing demonstrated; worker uses explicit claim/result HTTP contract, not shared DB credentials |
| 4 M07–09 | Document service, job service, search service, workers, Kafka, owned stores | Outbox replay, schema compatibility and eventual consistency tested; no cross-service SQL |
| 5 M10–12 | Same services deployed via Compose then local Kubernetes | Probes, resource limits, controlled rollout, recovery and comparative benchmarks |

Stage 4 split is an intentional learning experiment; evidence may show stage 3 is preferable for actual product. API gateway is optional until multiple public routes require it. Redis only after measured cache need. PostgreSQL full-text search precedes OpenSearch if warranted. Identity provider replaces local dev adapter before external deployment.

## Ownership and interfaces
Document owns logical document, version, object metadata and access policy. Job service owns jobs, attempts, leases, result references and pipeline execution. Search owns derived index; consumes version/result events, checks authoritative access before returning results. Worker owns transient execution and produces immutable result objects under attempt-specific keys; job service accepts winning result with lease token. Object store holds binaries, not job state. Kafka carries references, never raw PDFs. Each service has its own credentials and schema/database; separate PostgreSQL servers are not required for logical ownership.

## Communication
Synchronous HTTP for user queries, authorization checks and claim/result operations; asynchronous commands/events for processing and indexing. Outbox inserted in same transaction as business change. Relay may publish twice; consumer deduplication and business update committed together where possible. External side effects require idempotent keys and reconciliation. Partition by job or document ID according to required ordering, no global ordering assumption. Schema envelope: eventId, type, schemaVersion, occurredAt, producer, correlationId, aggregateId, aggregateVersion, payload. Reject unsupported versions into quarantine; replay only after remediation.

## Deployment considerations
Local profile: DB, app, private volume. Worker profile adds object storage and worker. Messaging profile adds broker. Observability profile adds metrics/traces/logs on demand. Avoid running all stacks simultaneously on 16 GB machine. Separate dev/test/prod configuration; production credentials and data never copied to dev. Scale worker slots against physical resources; bounded queues, request timeouts and quotas. Single-node lab is not HA. No sharding until measured capacity problem.

## Architecture decisions
See ADR baseline. Each service extraction, broker introduction, index choice and cache requires an ADR with observed problem, alternatives, consequences and rollback plan.
