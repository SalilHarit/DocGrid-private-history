# Low-level design: vertical slice and durable jobs
Proposed, not implemented.

## Package structure
`com.codeforgelabs.docgrid.{document,storage,processing,job,identity,configuration}`; each module can have api/application/domain/infrastructure packages. Keep dependencies inward; API DTOs independent of JPA. Avoid interfaces for every class: use ports for replaceable/external boundaries.

| Component | Contract / responsibility |
|---|---|
| DocumentController | HTTP mapping, validated DTOs, principal; no domain computation |
| DocumentService | Coordinate upload, authorization, metadata and compensation |
| StoragePort | stage(stream, limit), promote(key), open(key), delete(key); close streams |
| LocalStorageAdapter | Private root, random keys, atomic rename on same filesystem where supported |
| DocumentRepository | Persist/query metadata with ownership predicate |
| DocumentProcessor | process(input, limits) -> typed result or classified failure |
| PdfTextProcessor | PDFBox native text extraction; bounded input/output |
| JobService | Submit/claim/heartbeat/finish/cancel transitions |
| JobDispatcher | Poll only available executor capacity; no unbounded in-memory queue |

## Data model (logical)
| Table | Key fields / constraints |
|---|---|
| document | id UUID PK, workspace_id, owner_id, title, created_at required. Index workspace/owner/created_at/id for owner-scoped lists. |
| document_version | id UUID PK, document_id FK NOT NULL, version_no NOT NULL and positive, object_id FK NOT NULL UNIQUE, media_type required, page_count nullable, duplicate_detected_at_upload boolean NOT NULL. Unique document_id/version_no. |
| stored_object | id UUID PK, storage_key NOT NULL UNIQUE, sha256 bytea NOT NULL with exactly 32 bytes, size_bytes bigint NOT NULL and positive, created_at required. Digest index is non-unique. |
| processing_job | id UUID PK, version_id, owner_id, type, processor_version, state, attempt_count, max_attempts, next_run_at, lease_until, lease_token, progress_done/total, result_key, error_code, version; index state/next_run_at |
| job_attempt | id UUID PK, job_id FK, attempt_no, worker_id, started_at, ended_at, outcome; unique job/attempt_no |
| idempotency_record | workspace_id, actor_id, operation, key, request_hash, job_id; composite unique scope/key |
| outbox_event | event_id PK, aggregate_id, type, payload, created_at, published_at nullable |
| inbox_event | consumer_name, event_id composite PK, processed_at |
| audit_event | id PK, actor_id, action, resource_id, outcome, occurred_at, correlation_id |

Stage 1 uses document, version and object tables plus minimum identity and audit support. Resolve the current version by selecting the highest version number for the authorized document ID. The version FK and version number uniqueness enforce membership and ordering. Map the digest to 64 lowercase hexadecimal characters in API responses. Keep shared migrations forward-only and use `timestamptz` for timestamps and integer types for exact sizes and counts.

Apply the workspace predicate through the document and version relationship for duplicate checks. Check for an existing committed match before inserting the new version, then store the result on that version. A match can come from any owner in the same workspace. Upload, list and detail responses expose only the saved boolean from the returned version. List, detail and download still enforce document ownership.

## Upload sequence and consistency
1. Authenticate and validate request limits. Stream to unique staging file while hashing/counting; validate PDF with bounded parser. Never trust filename or store under user-controlled path.
2. Promote staged file to unique immutable final key. In short DB transaction create object, document and version metadata. Return 201 only after commit.
3. If DB fails, best-effort delete known orphan; if commit outcome uncertain, query by generated ID before deletion. If process crashes between promotion and commit, reconciliation scans unreferenced objects older than a grace interval, confirms no active ingestion and quarantines before deletion. MVP manual reconciliation is acceptable; document procedure. A DB transaction cannot roll back file I/O.
4. Download checks ownership before streaming; missing object is controlled 503 and alert, not empty success. No overwrite of original.


## M02 durable upload recovery amendment

Accepted 2026-12-20 under [ADR-0003](adr/0003-durable-upload-lifecycle.md).

The upload_attempt lifecycle introduced by Flyway V3-V5
extends the original upload sequence above.

Register the durable attempt before creating staging bytes.
Derive the staging path from the registered object identity.
Hold the object lock across streaming, validation and promotion.
Validate the staging claim before writing and before promotion.
Release the object lock before metadata publication.
Publish the attempt and document metadata in one transaction.
Recovery reclaims registered staging and unpublished originals.

Recovery uses conditional claims with increasing fencing
tokens, database-clock leases and bounded retries.

A recovery worker must revalidate the active claim and
check authoritative stored-object metadata before deletion.

Within the explicitly enabled development recovery scope,
guarded direct reclamation of unpublished artifacts is
permitted instead of physical quarantine.

This exception does not authorize deletion of published
documents, referenced originals or arbitrary untracked files.

Synchronous compensation remains part of the development
upload failure path. Periodic recovery is separately opt-in.

Physical quarantine, production recovery and retention
remain subject to separate approval.

See [implementation and verification](m02-upload-recovery-review.md).

## Durable job algorithm (M04)
States CREATED (internal), QUEUED, RUNNING, RETRY_WAIT, CANCEL_REQUESTED, SUCCEEDED, FAILED, CANCELLED. Submit atomically writes QUEUED and idempotency record. Claim in short transaction: select eligible QUEUED/RETRY_WAIT rows ordered by next_run_at/id using FOR UPDATE SKIP LOCKED; update to RUNNING, increment attempt, assign unique lease token and expiry, insert attempt, commit. Execute outside transaction. Heartbeat extends lease conditional on current token and unexpired lease. Completion transaction conditionally updates matching RUNNING token and unexpired lease; stale completion rejected. Result bytes written under unique attempt key; accepted reference becomes authoritative; orphan attempts reconciled. Cancellation takes row lock or CAS: queued -> CANCELLED, running -> CANCEL_REQUESTED; worker checks and acknowledges; expired cancel request becomes CANCELLED. If success wins first, cancel returns conflict. Expired running jobs retry or fail based on attempts. Use database clock for leases. Default lab lease 60s, heartbeat 15s, max 3 attempts, exponential retry with jitter capped 60s; tune by workload. Permanent invalid PDF never retries.

## First slice class exercise
Implement SHA-256 streaming with InputStream and fixed buffer; explain O(n) time/O(1) auxiliary buffer memory. Define processor strategy only after first processor; compare concrete injection versus interface. Unit tests for hash and errors, integration tests for PostgreSQL and file consistency. No async job, Kafka or distributed worker in this slice. Native extraction endpoint synchronous for bounded fixture set only; production untrusted parsing requires process sandbox and enforced timeout.

## M03 native extraction implementation

DocumentExtractionController delegates to DocumentExtractionService.
The service reuses owner-scoped document access, admits work through
a bounded semaphore and copies the authorized original into a temporary
file before invoking DocumentProcessor.

PdfTextProcessor enforces page limits, UTF-8 output limits and
cooperative elapsed-time checkpoints. Processing occurs outside
database transactions.

The local extraction path does not persist results. Hard timeout
enforcement requires isolated execution before external exposure.

See dg009-pdf-text-extraction-review.md.


## DG-010 durable job submission implementation

Flyway V6 introduces processing_job and idempotency_record.
Composite foreign keys enforce document version and owner scope.

JobSubmissionService serializes identical scoped idempotency
keys through transaction-scoped PostgreSQL advisory locks.
The transaction uses READ COMMITTED isolation and a bounded
lock wait. Job insertion and idempotency insertion commit
atomically.

Request hashes use canonical client request fields rather than
raw JSON serialization. Processor version is pinned independently.

Only QUEUED jobs are currently admitted. Claims, leases,
attempt records, execution and terminal-state transitions
remain DG-011 responsibilities.

See dg010-durable-job-submission-review.md.

## M05 timestamp chronology

Persisted job update timestamps must not regress.

Job lifecycle repository updates preserve the existing
updated_at value when the database clock is earlier.

Attempt start and end timestamps preserve recorded
chronology. Existing database constraints remain enforced.

This mechanism does not make lease expiry or scheduling
monotonic across database wall-clock discontinuities.

See dg012-module-verification-review.md.
